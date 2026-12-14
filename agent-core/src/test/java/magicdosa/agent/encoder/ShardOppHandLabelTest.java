package magicdosa.agent.encoder;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HiddenIdentity;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.StepCandidate;
import magicdosa.protocol.v1.Zone;
import org.apache.arrow.memory.RootAllocator;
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

/**
 * Shard schema 19 (opponent heads, docs/opponent-heads.md): lbl_opp_hand_hidden names the opponent's hand cards the row
 * seat cannot see, by the privileged identities, in a sideboarded game too (a card only in the opponent's sideboard is
 * labelled by its own card index, never "not in the vocabulary"); a revealed hand card is not hidden; a row without a
 * privileged record is not valid.
 */
class ShardOppHandLabelTest {
    private static final String BOLT = "bolt";
    private static final String NOON = "noon"; // stands for a sideboard-only card brought in for game 2

    private static DecisionRequest request(long id) {
        Observation o = Observation.newBuilder().setViewerSeat(0).setMatch(MatchContext.newBuilder().setGameNumber(2))
            .setGame(GameGlobal.newBuilder().setTurn(3).setActiveSeat(0).setPrioritySeat(0))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(20))
            .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(20))
            // the opponent's hand: 10 hidden, 11 revealed (Bolt), 12 hidden; the row seat's own hand card 13
            .addObjects(GameObject.newBuilder().setId(10).setZone(Zone.ZONE_HAND).setOwnerSeat(1))
            .addObjects(GameObject.newBuilder().setId(11).setZone(Zone.ZONE_HAND).setOwnerSeat(1).setOracleId(BOLT))
            .addObjects(GameObject.newBuilder().setId(12).setZone(Zone.ZONE_HAND).setOwnerSeat(1))
            .addObjects(GameObject.newBuilder().setId(13).setZone(Zone.ZONE_HAND).setOwnerSeat(0).setOracleId(BOLT))
            .build();
        return DecisionRequest.newBuilder().setDecisionId(id).setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY)
            .setObservation(o).setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1))
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance())).build();
    }

    private static DecisionResponse answer(long id) {
        return DecisionResponse.newBuilder().setDecisionId(id).addChosen(0).addSteps(DecisionStep.newBuilder()
            .setDecider(Decider.DECIDER_MODEL).setChosen(0).addCandidates(StepCandidate.newBuilder().setIndex(0))).build();
    }

    @Test
    void hiddenHandCardsByTheirPrivilegedIdentityInGameTwo(@TempDir Path dir) throws Exception {
        Vocab v = Vocab.read(new ByteArrayInputStream("#version 1\ncard\tbolt\ncard\tnoon\n".getBytes(StandardCharsets.UTF_8)));
        ShardWriter w = new ShardWriter(new Encoder(v), dir, ShardWriter.NO_MODEL, "test");
        PrivilegedRecord priv = PrivilegedRecord.newBuilder().setSeat(0).setDecisionId(1).setPrivileged(Privileged.newBuilder()
            .addIdentities(HiddenIdentity.newBuilder().setId(10).setOracleId(NOON))
            .addIdentities(HiddenIdentity.newBuilder().setId(11).setOracleId(BOLT))
            .addIdentities(HiddenIdentity.newBuilder().setId(12).setOracleId(BOLT))).build();
        Path file = w.write(Hello.newBuilder().setGameId("g2").setMatchId("m1").setGameNumber(2).build(), List.of(
                new ShardWriter.Decided(request(1), answer(1)), new ShardWriter.Decided(request(2), answer(2))),
            GameOver.newBuilder().setWinnerSeat(0).setTurns(3).addPrivileged(priv).build());
        try (RootAllocator alloc = new RootAllocator();
             ArrowFileReader r = new ArrowFileReader(FileChannel.open(file), alloc, ZstdCodec.factory(3))) {
            r.loadNextBatch();
            VectorSchemaRoot root = r.getVectorSchemaRoot();
            assertEquals(2, root.getRowCount());
            ListVector hidden = (ListVector) root.getVector("lbl_opp_hand_hidden");
            IntVector valid = (IntVector) root.getVector("lbl_opp_hand_valid");
            // decision 1 has the privileged record: the two hidden cards by identity, the revealed Bolt left out
            assertEquals(1, valid.get(0));
            assertEquals(List.of(v.card(NOON), v.card(BOLT)), hidden.getObject(0));
            assertEquals(List.of(v.card(NOON), v.card(BOLT), v.card(BOLT)),
                ((ListVector) root.getVector("priv_opp_hand")).getObject(0));
            // decision 2 has none: no label
            assertEquals(0, valid.get(1));
            assertEquals(List.of(), hidden.getObject(1));
        }
    }
}
