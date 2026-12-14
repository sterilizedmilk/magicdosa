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

/** Shard schema 17 (encoder 12 item 4): the life labels at the next two game turns' starts and at the game's end. */
class ShardLifeLabelsTest {

    private static DecisionRequest request(long id, int turn, int life0, int life1, int seat) {
        Observation o = Observation.newBuilder().setViewerSeat(seat).setMatch(MatchContext.newBuilder().setGameNumber(1))
            .setGame(GameGlobal.newBuilder().setTurn(turn).setActiveSeat(0).setPrioritySeat(seat))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(life0))
            .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(life1)).build();
        return DecisionRequest.newBuilder().setDecisionId(id).setSeat(seat).setType(DecisionType.DECISION_TYPE_PRIORITY)
            .setObservation(o).setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1))
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance())).build();
    }

    private static DecisionResponse answer(long id) {
        return DecisionResponse.newBuilder().setDecisionId(id).addChosen(0).addSteps(DecisionStep.newBuilder()
            .setDecider(Decider.DECIDER_MODEL).setChosen(0).addCandidates(StepCandidate.newBuilder().setIndex(0))).build();
    }

    @Test
    void lifeAtTheNextTurnsAndAtTheEnd(@TempDir Path dir) throws Exception {
        Vocab v = Vocab.read(new ByteArrayInputStream("#version 1\ncard\tbolt\n".getBytes(StandardCharsets.UTF_8)));
        ShardWriter w = new ShardWriter(new Encoder(v), dir, ShardWriter.NO_MODEL, "test");
        // turn 1: 20-20 (and a later decision of turn 1 at 19-20: the turn's start is its earliest); turn 2: 18-20;
        // turn 3: 18-15, then seat 0 wins on life during turn 3
        Path file = w.write(Hello.newBuilder().setGameId("g1").setMatchId("m1").setGameNumber(1).build(), List.of(
            new ShardWriter.Decided(request(1, 1, 20, 20, 0), answer(1)),
            new ShardWriter.Decided(request(2, 1, 19, 20, 0), answer(2)),
            new ShardWriter.Decided(request(3, 2, 18, 20, 1), answer(3)),
            new ShardWriter.Decided(request(4, 3, 18, 15, 0), answer(4))),
            GameOver.newBuilder().setWinnerSeat(0).setTurns(3)
                .setReason(magicdosa.protocol.v1.GameEndReason.GAME_END_REASON_LIFE).build());
        try (RootAllocator alloc = new RootAllocator();
             ArrowFileReader r = new ArrowFileReader(FileChannel.open(file), alloc, ZstdCodec.factory(3))) {
            assertEquals(String.valueOf(ShardWriter.SHARD_SCHEMA_VERSION), r.getVectorSchemaRoot().getSchema().getCustomMetadata().get("shard_schema_version"));
            r.loadNextBatch();
            VectorSchemaRoot root = r.getVectorSchemaRoot();
            Float4Vector my1 = (Float4Vector) root.getVector("lbl_life_my_1");
            Float4Vector opp1 = (Float4Vector) root.getVector("lbl_life_opp_1");
            Float4Vector my2 = (Float4Vector) root.getVector("lbl_life_my_2");
            Float4Vector opp2 = (Float4Vector) root.getVector("lbl_life_opp_2");
            IntVector end1 = (IntVector) root.getVector("lbl_life_ended_1");
            IntVector end2 = (IntVector) root.getVector("lbl_life_ended_2");
            // row 0 (seat 0, turn 1): turn 2 starts 18-20, turn 3 starts 18-15
            assertEquals(18 / 20f, my1.get(0), 1e-6);
            assertEquals(1f, opp1.get(0), 1e-6);
            assertEquals(18 / 20f, my2.get(0), 1e-6);
            assertEquals(15 / 20f, opp2.get(0), 1e-6);
            assertEquals(0, end1.get(0));
            assertEquals(0, end2.get(0));
            // row 2 (seat 1, turn 2): turn 3 starts 15 (mine) - 18; then the game ended: I lost on life (0)
            assertEquals(15 / 20f, my1.get(2), 1e-6);
            assertEquals(18 / 20f, opp1.get(2), 1e-6);
            assertEquals(1, end2.get(2));
            assertEquals(0f, my2.get(2), 1e-6);
            assertEquals(18 / 20f, opp2.get(2), 1e-6);
            // row 3 (seat 0, turn 3): both ended
            assertEquals(1, end1.get(3));
            assertEquals(18 / 20f, my1.get(3), 1e-6);
            assertEquals(0f, opp1.get(3), 1e-6);
        }
    }

    @Test
    void aTurnWithoutAnObservationIsUnknown(@TempDir Path dir) throws Exception {
        Vocab v = Vocab.read(new ByteArrayInputStream("#version 1\ncard\tbolt\n".getBytes(StandardCharsets.UTF_8)));
        ShardWriter w = new ShardWriter(new Encoder(v), dir, ShardWriter.NO_MODEL, "test");
        Path file = w.write(Hello.newBuilder().setGameId("g2").setMatchId("m2").setGameNumber(1).build(), List.of(
            new ShardWriter.Decided(request(1, 1, 20, 20, 0), answer(1)),
            new ShardWriter.Decided(request(2, 3, 20, 20, 0), answer(2))),
            GameOver.newBuilder().setTurns(9).setReason(magicdosa.protocol.v1.GameEndReason.GAME_END_REASON_TIME).build());
        try (RootAllocator alloc = new RootAllocator();
             ArrowFileReader r = new ArrowFileReader(FileChannel.open(file), alloc, ZstdCodec.factory(3))) {
            r.loadNextBatch();
            VectorSchemaRoot root = r.getVectorSchemaRoot();
            assertTrue(Float.isNaN(((Float4Vector) root.getVector("lbl_life_my_1")).get(0)), "no turn 2 observation");
            assertEquals(1f, ((Float4Vector) root.getVector("lbl_life_my_2")).get(0), 1e-6);
        }
    }
}
