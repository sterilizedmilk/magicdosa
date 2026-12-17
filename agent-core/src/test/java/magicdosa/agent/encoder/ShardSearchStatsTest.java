package magicdosa.agent.encoder;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.SearchRun;
import magicdosa.protocol.v1.SearchSkipReason;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.StepCandidate;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.ArrowFileReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shard schema 2 (protocol 17): a searched step's per-candidate N, Q (NaN when N = 0) and prior (NaN: uniform), the root
 * estimate, and each step's search status reach the shard.
 */
class ShardSearchStatsTest {

    private static DecisionRequest request(long id) {
        Observation o = Observation.newBuilder().setViewerSeat(0).setMatch(MatchContext.newBuilder().setGameNumber(1))
            .setGame(GameGlobal.newBuilder().setTurn(2).setActiveSeat(0).setPrioritySeat(0))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(20))
            .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(20)).build();
        return DecisionRequest.newBuilder().setDecisionId(id).setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY)
            .setObservation(o).setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1))
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()))
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance())).build();
    }

    private static DecisionResponse answer(long id, Method method, List<CandidateStats> stats) {
        DecisionStep.Builder s = DecisionStep.newBuilder().setDecider(Decider.DECIDER_MODEL).setMethod(method).setChosen(1)
            .addCandidates(StepCandidate.newBuilder().setIndex(0)).addCandidates(StepCandidate.newBuilder().setIndex(1))
            .addAllCandidateStats(stats);
        if (!stats.isEmpty()) {
            s.addVisitRatio(0f).addVisitRatio(1f);
        }
        return DecisionResponse.newBuilder().setDecisionId(id).addChosen(1).addSteps(s)
            .setKillCheck(stats.isEmpty() ? magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_DEATH
                : magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_NONE).build();
    }

    /** Shard schema 14/15: a step with mulligan values, an exploration mulligan. */
    private static DecisionResponse withMulligan(DecisionResponse a) {
        DecisionResponse.Builder b = a.toBuilder();
        b.setSteps(0, b.getSteps(0).toBuilder().setDiagnostics(magicdosa.protocol.v1.Diagnostics.newBuilder()
            .setMulligan(magicdosa.protocol.v1.MulliganValues.newBuilder().setKeep(0.5f).setV6(0.4f).setHands6(2000)
                .setExplored(true))));
        return b.build();
    }

    /** Shard schema 21 (protocol 56): what the search spent, on the first step's diagnostics. */
    private static DecisionResponse withCost(DecisionResponse a) {
        DecisionResponse.Builder b = a.toBuilder();
        b.setSteps(0, b.getSteps(0).toBuilder().setDiagnostics(magicdosa.protocol.v1.Diagnostics.newBuilder()
            .setSearchCost(magicdosa.protocol.v1.SearchCost.newBuilder().setTreeDecisions(15).setPlayoutDecisions(40)
                .setLeafEvaluations(5).setNetworkRuns(30).setNetworkCalls(52).setCpuMs(12.5f))));
        return b.build();
    }

    @Test
    void searchStatisticsAndStatusAreWritten(@TempDir Path dir) throws Exception {
        Vocab v = Vocab.read(new ByteArrayInputStream("#version 1\ncard\tbolt\n".getBytes(StandardCharsets.UTF_8)));
        ShardWriter w = new ShardWriter(new Encoder(v), dir, ShardWriter.NO_MODEL, "search");
        Method ran = Method.newBuilder().setRan(SearchRun.newBuilder().setBudget(5).setSimulations(6).setFailed(1).setRootEstimate(0.625f)
            .setGumbelK(2).setCVisit(50).setCScale(0.1f).setQNormalize(true)
            .setCombatLeaf(magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_FORGE_AI).setRootArms(true).setCopyKnowledge(true).setCommonDeals(true)
            .setDealValues(magicdosa.protocol.v1.DealValues.newBuilder().setCount(5).setMean(0.6f).setVariance(0.24f)
                .setBelowHalf(0.4f).setAboveHalf(0.6f).setExtreme(1f))
            .setNodeKey(magicdosa.protocol.v1.SearchNodeKey.SEARCH_NODE_KEY_CANONICAL).setDepthMean(2.5f).setDepthMax(4)
            .setTurnPlayout(magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_POLICY).setTurnPlayoutMaxRequests(1)
            .setTurnPlayoutCutQuiet(true)
            .setLeafModel("m.onnx").setLeafModelSha256("0123456789abcdef")).build();
        Method stopped = Method.newBuilder().setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_SHADOW_STOPPED).build();
        Path file = w.write(Hello.newBuilder().setGameId("g1").setMatchId("m1").setGameNumber(1).build(), List.of(
            new ShardWriter.Decided(request(1), withCost(answer(1, ran, List.of(CandidateStats.newBuilder().setVisits(0).build(),
                CandidateStats.newBuilder().setVisits(5).setMeanValue(0.75f).setDealValues(magicdosa.protocol.v1.DealValues
                    .newBuilder().setCount(5).setMean(0.75f).setVariance(0.1875f)).build())))),
            new ShardWriter.Decided(request(2), withMulligan(answer(2, stopped, List.of())))),
            GameOver.newBuilder().setWinnerSeat(0).build());
        try (RootAllocator alloc = new RootAllocator();
             ArrowFileReader r = new ArrowFileReader(FileChannel.open(file), alloc, ZstdCodec.factory(3))) {
            assertEquals(String.valueOf(ShardWriter.SHARD_SCHEMA_VERSION), r.getVectorSchemaRoot().getSchema()
                .getCustomMetadata().get("shard_schema_version"));
            // the pregame settings the agent-core ran with (2026-12-13; read by the league's exploration-mulligan check)
            assertEquals("false", r.getVectorSchemaRoot().getSchema().getCustomMetadata().get("pregame_value_network"));
            assertEquals("0", r.getVectorSchemaRoot().getSchema().getCustomMetadata().get("pregame_explore_mulligan"));
            r.loadNextBatch();
            VectorSchemaRoot root = r.getVectorSchemaRoot();
            assertEquals(2, root.getRowCount());
            IntVector status = (IntVector) root.getVector("search_status");
            assertEquals(ShardWriter.STATUS_COMPLETED, status.get(0));
            assertEquals(ShardWriter.STATUS_ABORTED, status.get(1));
            Float4Vector rootValue = (Float4Vector) root.getVector("search_root_value");
            assertEquals(0.625f, rootValue.get(0), 1e-6);
            assertTrue(Float.isNaN(rootValue.get(1)));
            assertEquals(List.of(0, 5), ((ListVector) root.getVector("cand_visits")).getObject(0));
            List<?> q = ((ListVector) root.getVector("cand_q")).getObject(0);
            assertTrue(Float.isNaN((Float) q.get(0)));
            assertEquals(0.75f, (Float) q.get(1), 1e-6);
            assertTrue(Float.isNaN((Float) ((ListVector) root.getVector("cand_prior")).getObject(0).get(1)));
            assertEquals(List.of(), ((ListVector) root.getVector("cand_visits")).getObject(1));
            IntVector kill = (IntVector) root.getVector("kill_check");
            assertEquals(magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_NONE_VALUE, kill.get(0));
            assertEquals(magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_DEATH_VALUE, kill.get(1));
            // shard schema 5: the search settings that change the targets, unknown (0, NaN, empty) without search
            assertEquals(2, ((IntVector) root.getVector("search_gumbel_k")).get(0));
            assertEquals(50f, ((Float4Vector) root.getVector("search_c_visit")).get(0), 1e-6);
            assertEquals(0.1f, ((Float4Vector) root.getVector("search_c_scale")).get(0), 1e-6);
            assertTrue(Float.isNaN(((Float4Vector) root.getVector("search_c_scale")).get(1)));
            assertEquals(1, ((IntVector) root.getVector("search_q_normalize")).get(0));
            assertEquals(magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_FORGE_AI_VALUE,
                ((IntVector) root.getVector("search_combat_leaf")).get(0));
            assertEquals(0, ((IntVector) root.getVector("search_combat_leaf")).get(1));
            assertEquals(1, ((IntVector) root.getVector("search_root_arms")).get(0));
            assertEquals(1, ((IntVector) root.getVector("search_copy_knowledge")).get(0));
            assertEquals(0, ((IntVector) root.getVector("search_copy_knowledge")).get(1));
            assertEquals(1, ((IntVector) root.getVector("search_common_deals")).get(0)); // shard schema 16
            // shard schema 20 (protocol 52): the turn playout's cap and where it cuts, -1 / 0 without search
            assertEquals(1, ((IntVector) root.getVector("search_playout_max_requests")).get(0));
            assertEquals(-1, ((IntVector) root.getVector("search_playout_max_requests")).get(1));
            assertEquals(1, ((IntVector) root.getVector("search_playout_cut_quiet")).get(0));
            assertEquals(0, ((IntVector) root.getVector("search_playout_cut_quiet")).get(1));
            // shard schema 19 (docs/value-shape.md): the per-deal value spread, 0 / NaN without search or record
            assertEquals(5, ((IntVector) root.getVector("search_deals_n")).get(0));
            assertEquals(0, ((IntVector) root.getVector("search_deals_n")).get(1));
            // shard schema 21 (protocol 56): the search's cost, -1 / NaN where none was recorded
            assertEquals(15L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_tree_decisions")).get(0));
            assertEquals(40L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_playout_decisions")).get(0));
            assertEquals(5L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_leaf_evaluations")).get(0));
            assertEquals(30L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_network_runs")).get(0));
            assertEquals(52L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_network_calls")).get(0));
            assertEquals(12.5f, ((Float4Vector) root.getVector("search_cpu_ms")).get(0), 1e-6);
            assertEquals(-1L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_playout_decisions")).get(1));
            assertTrue(Float.isNaN(((Float4Vector) root.getVector("search_cpu_ms")).get(1)));
            assertEquals(0.24f, ((Float4Vector) root.getVector("search_deals_var")).get(0), 1e-6);
            assertEquals(1f, ((Float4Vector) root.getVector("search_deals_extreme")).get(0), 1e-6);
            assertTrue(Float.isNaN(((Float4Vector) root.getVector("search_deals_mean")).get(1)));
            assertEquals(List.of(0, 5), ((ListVector) root.getVector("cand_deals_n")).getObject(0));
            List<?> dealVar = ((ListVector) root.getVector("cand_deals_var")).getObject(0);
            assertTrue(Float.isNaN((Float) dealVar.get(0)));
            assertEquals(0.1875f, (Float) dealVar.get(1), 1e-6);
            assertEquals(0, ((IntVector) root.getVector("search_common_deals")).get(1));
            assertEquals(magicdosa.protocol.v1.SearchNodeKey.SEARCH_NODE_KEY_CANONICAL_VALUE,
                ((IntVector) root.getVector("search_node_key")).get(0));
            assertEquals(0, ((IntVector) root.getVector("search_node_key")).get(1));
            assertEquals(4, ((IntVector) root.getVector("search_depth_max")).get(0));
            assertEquals(6L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_simulations")).get(0));
            assertEquals(1L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_failed_sims")).get(0));
            assertEquals(0L, ((org.apache.arrow.vector.BigIntVector) root.getVector("search_failed_sims")).get(1));
            assertEquals(2.5f, ((org.apache.arrow.vector.Float4Vector) root.getVector("search_depth_mean")).get(0));
            assertTrue(Float.isNaN(((org.apache.arrow.vector.Float4Vector) root.getVector("search_depth_mean")).get(1)));
            assertEquals("m.onnx", root.getVector("search_leaf_model").getObject(0).toString());
            assertEquals("0123456789abcdef", root.getVector("search_leaf_model_sha256").getObject(0).toString());
            assertEquals("", root.getVector("search_leaf_model").getObject(1).toString());
            // shard schema 15 (protocol 44): an exploration mulligan; shard schema 14: its values
            assertEquals(0, ((IntVector) root.getVector("mull_explored")).get(0));
            assertEquals(1, ((IntVector) root.getVector("mull_explored")).get(1));
            assertTrue(Float.isNaN(((Float4Vector) root.getVector("mull_v6")).get(0)));
            assertEquals(0.4f, ((Float4Vector) root.getVector("mull_v6")).get(1), 1e-6);
            assertEquals(1, ((IntVector) root.getVector("mull_cached")).get(1));
        }
    }
}
