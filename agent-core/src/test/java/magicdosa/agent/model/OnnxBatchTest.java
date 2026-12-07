package magicdosa.agent.model;

import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link OnnxEvaluator#evaluateBatch} (2026-12-07, the mulligan values) gives each input the answer one call gives, up to
 * float rounding, with inputs of different lengths padded in one batch; the same batch twice gives the same answers.
 * Needs a model: {@code -Dmagicdosa.test.model=<model.onnx>} or the environment variable MAGICDOSA_TEST_MODEL (skipped without one).
 */
class OnnxBatchTest {
    private static DecisionRequest start(int handCards, int lands, int library) {
        Observation.Builder o = Observation.newBuilder().setViewerSeat(0);
        o.setMatch(MatchContext.newBuilder().setMatchId("b").setGameNumber(1).setStartingSeat(0)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("IzzetProwess")
                .addCurrentDeck(CardCount.newBuilder().setOracleId("b23cba46-6ed2-442d-bc39-7c4933f6b083").setCount(60)))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("IzzetProwess")));
        o.addPlayers(PlayerState.newBuilder().setSeat(0).setHandSize(handCards).setLibrarySize(library));
        o.addPlayers(PlayerState.newBuilder().setSeat(1).setHandSize(7).setLibrarySize(53));
        long id = 1;
        for (int i = 0; i < handCards; i++) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(Zone.ZONE_HAND).setOwnerSeat(0).setControllerSeat(0)
                .setOracleId(i < lands ? "b23cba46-6ed2-442d-bc39-7c4933f6b083" : "4457ed35-7c10-48c8-9776-456485fdf070").setFace(1));
        }
        for (int i = 0; i < library; i++) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(Zone.ZONE_LIBRARY).setOwnerSeat(0));
        }
        return DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_MULLIGAN)
            .addCandidates(Candidate.newBuilder().setKeep(true)).addCandidates(Candidate.newBuilder().setKeep(false))
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1)).setObservation(o).build();
    }

    @Test
    void aBatchGivesEachInputItsOwnAnswer() throws Exception {
        String model = System.getProperty("magicdosa.test.model", System.getenv().getOrDefault("MAGICDOSA_TEST_MODEL", ""));
        Assumptions.assumeTrue(!model.isEmpty(), "no -Dmagicdosa.test.model");
        try (OnnxEvaluator net = new OnnxEvaluator(Path.of(model), new Encoder(Vocab.load()))) {
            List<NetworkInput> xs = new ArrayList<>();
            for (int hand = 4; hand <= 7; hand++) {
                for (int lands = 0; lands <= hand; lands += 2) {
                    xs.add(net.input(start(hand, lands, 60 - hand - (hand == 5 ? 3 : 0)), List.of(0, 1), List.of()));
                }
            }
            List<Evaluator.Evaluation> batch = net.evaluateBatch(xs);
            List<Evaluator.Evaluation> again = net.evaluateBatch(xs);
            for (int i = 0; i < xs.size(); i++) {
                Evaluator.Evaluation one = net.evaluate(xs.get(i));
                assertEquals(one.value(), batch.get(i).value(), 1e-4, "input " + i);
                assertEquals(one.priors()[0], batch.get(i).priors()[0], 1e-4, "input " + i);
                assertEquals(batch.get(i).value(), again.get(i).value(), 0, "the same batch twice");
            }
        }
    }
}
