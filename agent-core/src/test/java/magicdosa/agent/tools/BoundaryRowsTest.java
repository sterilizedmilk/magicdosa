package magicdosa.agent.tools;

import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.ShardWriter;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.shadow.GameRecord;
import magicdosa.agent.shadow.ShadowGame;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Step;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.ArrowFileReader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shard schema 11 (2026-12-04 F4): the shadow builds one turn-boundary header per turn for its viewer, the search's
 * horizon request (upkeep, priority with the active seat, a single pass candidate, the viewer's own observation), and
 * the converter writes them as value-only rows after the decision rows.
 */
class BoundaryRowsTest {
    private static final String LOG = "e11p1-1-g2.pb.gz";

    @BeforeAll
    static void forge() {
        magicdosa.agent.ForgeTestSetup.keys();
    }

    private static Path log(Path dir) throws Exception {
        Path p = dir.resolve(LOG);
        try (var in = BoundaryRowsTest.class.getResourceAsStream("/magicdosa/agent/shadow/" + LOG)) {
            Files.copy(in, p);
        }
        return p;
    }

    @Test
    void theShadowBuildsOneHeaderPerTurnForItsViewer(@TempDir Path dir) throws Exception {
        Path log = log(dir);
        List<LogRecord> records = GameRecord.read(log);
        int turns = 0;
        for (LogRecord r : records) {
            if (r.hasGameOver()) {
                turns = r.getGameOver().getTurns();
            }
        }
        CardKeys keys = magicdosa.agent.ForgeTestSetup.keys();
        // the other seat's hand cards each seat's own logged requests name (public: revealed, a companion)
        Map<Integer, java.util.Set<String>> named = new TreeMap<>();
        for (LogRecord r : records) {
            if (r.hasDecision() && r.getDecision().hasRequest()) {
                DecisionRequest q = r.getDecision().getRequest();
                for (var g : q.getObservation().getObjectsList()) {
                    if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_HAND && g.getOwnerSeat() != q.getSeat()
                            && !g.getOracleId().isEmpty()) {
                        named.computeIfAbsent(q.getSeat(), k -> new java.util.HashSet<>()).add(g.getOracleId());
                    }
                }
            }
        }
        for (int seat : records.get(0).getHeader().getAgentSeatsList()) {
            ShadowGame.Result res = new ShadowGame(GameRecord.of(log, records, seat), keys, false, false).run();
            assertNull(res.error, res.error);
            assertTrue(res.boundaryHeaders.size() >= turns - 1 && res.boundaryHeaders.size() <= turns,
                "seat " + seat + ": " + res.boundaryHeaders.keySet() + " of " + turns + " turns");
            for (Map.Entry<Integer, byte[]> e : res.boundaryHeaders.entrySet()) {
                DecisionRequest h = DecisionRequest.parseFrom(e.getValue());
                assertEquals(seat, h.getSeat());
                assertEquals(seat, h.getObservation().getViewerSeat());
                assertEquals(DecisionType.DECISION_TYPE_PRIORITY, h.getType());
                assertEquals(1, h.getCandidatesCount());
                assertTrue(h.getCandidates(0).hasPass());
                assertEquals((int) e.getKey(), h.getObservation().getGame().getTurn());
                assertEquals(Step.STEP_UPKEEP, h.getObservation().getGame().getStep());
                assertEquals(h.getObservation().getGame().getActiveSeat(), h.getObservation().getGame().getPrioritySeat());
                // the viewer's information set: an other seat's hand card is named only if the viewer's own requests
                // name it somewhere in the game (public)
                for (var g : h.getObservation().getObjectsList()) {
                    if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_HAND && g.getOwnerSeat() != seat
                            && !g.getOracleId().isEmpty()) {
                        assertTrue(named.getOrDefault(seat, java.util.Set.of()).contains(g.getOracleId()),
                            "hidden card named in the header: " + g.getOracleId());
                    }
                }
            }
        }
    }

    @Test
    void theConverterWritesThemAsValueOnlyRows(@TempDir Path dir) throws Exception {
        Path log = log(dir);
        Path out = dir.resolve("shards");
        long[] r = ImitationShards.convert(log, out, new ShardWriter(new Encoder(Vocab.load()), out, ShardWriter.NO_MODEL,
            "test"), magicdosa.agent.ForgeTestSetup.keys());
        assertEquals(0, r[4], "no shadow replay stopped early");
        assertTrue(r[3] > 0);
        Path shard;
        try (var s = Files.list(out)) {
            shard = s.filter(p -> p.toString().endsWith(".arrow")).findFirst().orElseThrow();
        }
        try (RootAllocator a = new RootAllocator(); FileChannel ch = FileChannel.open(shard);
             ArrowFileReader reader = new ArrowFileReader(ch, a, magicdosa.agent.encoder.ZstdCodec.factory(3))) {
            assertEquals(String.valueOf(ShardWriter.SHARD_SCHEMA_VERSION),
                reader.getVectorSchemaRoot().getSchema().getCustomMetadata().get("shard_schema_version"));
            assertTrue(reader.loadNextBatch());
            VectorSchemaRoot root = reader.getVectorSchemaRoot();
            IntVector kind = (IntVector) root.getVector("row_kind");
            IntVector turn = (IntVector) root.getVector("game_turn");
            IntVector seat = (IntVector) root.getVector("seat");
            IntVector decider = (IntVector) root.getVector("decider");
            ListVector cands = (ListVector) root.getVector("cand_kind");
            int boundary = 0;
            boolean afterDecisions = false;
            Map<Integer, List<Integer>> turnsBySeat = new TreeMap<>();
            for (int i = 0; i < root.getRowCount(); i++) {
                if (kind.get(i) == ShardWriter.ROW_BOUNDARY) {
                    boundary++;
                    afterDecisions = true;
                    assertEquals(0, decider.get(i), "no decider: never a policy target");
                    assertEquals(1, ((List<?>) cands.getObject(i)).size(), "the pass candidate only");
                    turnsBySeat.computeIfAbsent(seat.get(i), k -> new ArrayList<>()).add(turn.get(i));
                } else {
                    assertEquals(ShardWriter.ROW_DECISION, kind.get(i));
                    assertTrue(!afterDecisions, "decision rows come first");
                    assertTrue(turn.get(i) >= 0);
                }
            }
            assertEquals(r[3], boundary);
            turnsBySeat.values().forEach(t -> {
                for (int i = 1; i < t.size(); i++) {
                    assertEquals(t.get(i - 1) + 1, (int) t.get(i), "one row per turn, in order: " + t);
                }
            });
        }
    }
}
