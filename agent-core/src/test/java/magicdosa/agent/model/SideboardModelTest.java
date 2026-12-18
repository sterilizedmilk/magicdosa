package magicdosa.agent.model;

import magicdosa.agent.encoder.Vocab;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The matchup model's metadata check (docs/sideboard-learning.md): a model that does not fit is refused, never used. */
class SideboardModelTest {
    private static Map<String, String> meta() {
        Map<String, String> m = new HashMap<>();
        m.put("model_kind", SideboardModel.KIND);
        m.put("sideboard_model_version", String.valueOf(SideboardModel.VERSION));
        m.put("vocab_version", "8");
        m.put("card_count", "161");
        return m;
    }

    @Test
    void aFittingModelPasses() {
        SideboardModel.check(meta(), 8, 161);
    }

    @Test
    void anotherKindVersionVocabularyOrCardTableIsRefused() {
        for (String[] bad : new String[][] {{"model_kind", "play"}, {"sideboard_model_version", "0"},
            {"vocab_version", "7"}, {"card_count", "160"}}) {
            Map<String, String> m = meta();
            m.put(bad[0], bad[1]);
            assertThrows(OnnxEvaluator.ModelMismatch.class, () -> SideboardModel.check(m, 8, 161), bad[0]);
        }
        Map<String, String> m = meta();
        m.remove("model_kind");
        assertThrows(OnnxEvaluator.ModelMismatch.class, () -> SideboardModel.check(m, 8, 161));
    }

    @Test
    void modelModeWithoutAFileRefusesToStart() {
        String old = System.getProperty("magicdosa.sideboard.model");
        System.clearProperty("magicdosa.sideboard.model");
        try {
            assertThrows(IllegalArgumentException.class, SideboardModel::get);
        } finally {
            if (old != null) {
                System.setProperty("magicdosa.sideboard.model", old);
            }
        }
    }

    /** Oracle IDs of the first cards of agent-core's card-costs.tsv (cards the vocabulary has). */
    private static List<String> oracles() throws Exception {
        List<String> out = new ArrayList<>();
        try (InputStream in = Vocab.class.getResourceAsStream("/magicdosa/agent/encoder/card-costs.tsv")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    out.add(line.split("\t")[0]);
                }
            }
        }
        return out;
    }

    /** The model python exported from the e12 gen1 sideboarding table (sideboard_model train), as a fixture. */
    @Test
    void theExportedModelLoadsAndScoresPlays() throws Exception {
        Path file = Path.of(SideboardModelTest.class.getResource("sideboard-match-test.onnx").toURI());
        List<String> o = oracles();
        Map<String, Integer> main = new TreeMap<>(), opp = new TreeMap<>();
        for (int i = 0; i < 15; i++) {
            main.put(o.get(i), 4);
            opp.put(o.get(20 + i), 4);
        }
        Map<String, Integer> swapped = new TreeMap<>(main);
        swapped.merge(o.get(0), -1, Integer::sum);
        swapped.merge(o.get(40), 1, Integer::sum);
        try (SideboardModel m = new SideboardModel(file, Vocab.load())) {
            float[] ctx = {1, 0, 0, 1, 0.5f};
            float[] v = m.matchValues(main, List.of(main, swapped), opp, ctx);
            assertEquals(2, v.length);
            for (float x : v) {
                assertTrue(x > 0 && x < 1, "value " + x);
            }
            assertArrayEquals(v, m.matchValues(main, List.of(main, swapped), opp, ctx));
            Map<String, Integer> oov = new TreeMap<>(main);
            oov.put("not-a-card", 1);
            assertThrows(IllegalArgumentException.class, () -> m.matchValues(main, List.of(oov), opp, ctx));
        }
    }
}
