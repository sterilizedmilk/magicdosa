package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import magicdosa.agent.search.LazyHand;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import org.junit.jupiter.api.Test;

/**
 * Lazy hand, review 12-13 finding 3 (the user: lands must not decide the whole hand). Seat 1's turn: in its main phase
 * with a land drop left every land name is usable, so a collapse there almost always finds a land. Only the usable cards
 * held are decided; the rest of the hand (Spell Pierce, Lightning Bolt, which seat 1 cannot cast in its main phase with
 * one Island) stays undetermined, and a later collapse (Pierce, when seat 0 casts Bolt) still decides it.
 */
class LazyHandLandsTest {

    private static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            return new Evaluation(p, 0.5);
        }

        @Override
        public void close() {
        }
    }

    private static Scenario scenario() {
        Scenario s = new Scenario("lazy-lands", 6, 1);
        s.seat(0).deck("Mountain", 5).deck("Lightning Bolt", 2)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt")
            .battlefield("Mountain");
        // seat 1: one Island on the battlefield; seven hidden cards: three in hand, four in the library
        s.seat(1).deck("Island", 4).deck("Mountain", 2).deck("Spell Pierce", 1).deck("Lightning Bolt", 1)
            .library("Island", "Mountain", "Island", "Spell Pierce")
            .hand("Mountain", "Lightning Bolt", "Island")
            .battlefield("Island");
        return s;
    }

    @Test
    void aCollapseThatFindsLandsLeavesTheSpellsUndetermined() throws Exception {
        boolean was = LazyHand.ON;
        LazyHand.ON = true;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        Map<String, Integer> counts;
        try {
            Scenario s = scenario();
            s.search = SearchConfig.of(1).perCandidate(40, 1).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));
            s.play(1);
            counts = s.stats.search;
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            LazyHand.ON = was;
        }
        System.out.println("lands: " + counts.entrySet().stream().filter(e -> e.getKey().contains("lazy")).toList());
        for (String k : counts.keySet()) {
            assertTrue(!k.startsWith("problem: lazy hand"), k + ": " + counts);
        }
        assertTrue(counts.getOrDefault("lazy hand: collapse beside decided cards", 0) > 0,
            "no collapse after a partly decided hand: " + counts);
        assertEquals(0, counts.getOrDefault("lazy hand: fixed, a held usable card's cost reads the hand", 0), counts.toString());
    }
}
