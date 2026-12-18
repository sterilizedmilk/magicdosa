package magicdosa.agent.model;

import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.SelectionConstraints;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Model 5 (docs/match-value.md): a model exported with the match-result head answers match_value, single and batched
 * alike; a model without it answers NaN and says so. Needs the two exported files, else skipped
 * (-Dmagicdosa.test.matchModel, -Dmagicdosa.test.gen0Leaf).
 */
class MatchHeadTest {

    private static OnnxEvaluator load(String property, String fallback) throws Exception {
        Path model = Path.of(System.getProperty(property, fallback));
        Assumptions.assumeTrue(Files.exists(model), "no model at " + model + " (-D" + property + ")");
        return new OnnxEvaluator(model, new Encoder(Vocab.load()));
    }

    private static DecisionRequest request(int n) {
        DecisionRequest.Builder r = DecisionRequest.newBuilder().setGameId("g").setDecisionId(7)
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1));
        for (int i = 0; i < n; i++) {
            r.addCandidates(Candidate.newBuilder().setCardId(100 + i));
        }
        return r.build();
    }

    @Test
    void theHeadIsReadSingleAndBatched() throws Exception {
        OnnxEvaluator net = load("magicdosa.test.matchModel", "E:/magicdosa-runs/encoder14-1218/aux-last-e14-m6.onnx");
        assertTrue(net.hasMatchValue());
        List<Integer> c = List.of(0, 1, 2);
        Evaluator.Evaluation one = net.evaluate(request(3), c, List.of());
        assertTrue(one.matchValue() >= 0 && one.matchValue() <= 1, String.valueOf(one.matchValue()));
        List<Evaluator.Evaluation> batch = net.evaluateBatch(List.of(net.input(request(3), c, List.of()),
            net.input(request(2), List.of(0, 1), List.of())));
        assertEquals(one.matchValue(), batch.get(0).matchValue(), 1e-5);
        assertEquals(one.value(), batch.get(0).value(), 1e-5);
        assertFalse(Double.isNaN(batch.get(1).matchValue()));
        // the cache keeps it
        NetworkCache cached = new NetworkCache(net, NetworkCache.Mode.ON);
        assertTrue(cached.view("test").hasMatchValue());
    }

    @Test
    void aModelWithoutTheHeadSaysSo() throws Exception {
        OnnxEvaluator net = load("magicdosa.test.gen0Leaf", "E:/magicdosa-runs/encoder14-1218/gen0-c305-e14-v8-m6.onnx");
        assertFalse(net.hasMatchValue());
        assertTrue(Double.isNaN(net.evaluate(request(2), List.of(0, 1), List.of()).matchValue()));
    }
}
