package magicdosa.agent.shadow;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request of the other seat before the root that the record does not answer is answered by the policy head, never by
 * the copy's Forge AI (2026-12-06 user decision); without a model the simulation fails. No real log has such a request
 * (0 in the gen0-c305 mixed-prior logs), so the test leaves the other seat's recorded choices out
 * ({@link ForgeSearchGame#IGNORE_OTHER_CHOICES}): mxf-42-g1 decision 84 is searched from an anchor with the other
 * seat's surveil between the anchor and the root.
 */
class UnrecordedBeforeRootTest {

    /** A network that knows nothing: uniform policy, every request worth 0.5. */
    private static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, java.util.List<Integer> candidates,
                                   java.util.List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            return new Evaluation(p, 0.5);
        }

        @Override
        public void close() {
        }
    }

    private static Map<String, Integer> searched(boolean model) throws Exception {
        String follow = System.getProperty("follow");
        String roots = System.getProperty("magicdosa.replayRoots");
        System.setProperty("follow", "true");
        System.setProperty("magicdosa.replayRoots", "84");
        ForgeSearchGame.IGNORE_OTHER_CHOICES = true;
        if (model) {
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        }
        try {
            SearchReplay.replay(Path.of(UnrecordedBeforeRootTest.class.getResource("mxf-42-g1.pb.gz").toURI()), Scenario.keys(),
                SearchConfig.fromSystemProperties(1).perCandidate(2, 1), 0);
            return SearchReplay.LAST_COUNTS;
        } finally {
            ForgeSearchGame.IGNORE_OTHER_CHOICES = false;
            ShadowGame.SEARCH_ONLY = null;
            magicdosa.agent.model.LeafNetwork.use(null, "");
            restore("follow", follow);
            restore("magicdosa.replayRoots", roots);
        }
    }

    private static void restore(String key, String was) {
        if (was == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, was);
        }
    }

    private static int sum(Map<String, Integer> counts, String prefix) {
        return counts.entrySet().stream().filter(e -> e.getKey().startsWith(prefix)).mapToInt(Map.Entry::getValue).sum();
    }

    @Test
    void thePolicyHeadAnswersWhatTheRecordDoesNot() throws Exception {
        Map<String, Integer> c = searched(true);
        String why = c.toString();
        int asked = sum(c, "before the root: ");
        assertTrue(asked > 0, why);
        assertTrue(sum(c, "before the root, not answered from the record: ") > 0, why); // the cause stays counted
        assertEquals(asked, sum(c, "before the root, answered by the policy head: "), why);
        assertEquals(0, sum(c, "before the root, no model to answer: "), why);
        assertEquals(0, sum(c, "problem: simulation"), why);
    }

    @Test
    void withoutAModelTheSimulationFails() throws Exception {
        Map<String, Integer> c = searched(false);
        String why = c.toString();
        int unanswered = sum(c, "before the root, no model to answer: ");
        assertTrue(unanswered > 0, why);
        assertEquals(0, sum(c, "before the root, answered by the policy head: "), why);
        assertTrue(c.keySet().stream().anyMatch(k -> k.startsWith("problem:") && k.contains("no model is loaded")), why);
    }
}
