package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import magicdosa.agent.search.LazyHand;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import org.junit.jupiter.api.Test;

/**
 * Lazy hand, 12-13 offline check (Yawgmoth, Endurance): the usable-now names of a collapse point were cached as one set
 * from the point's first simulation. A card the other seat draws inside the tree is decided and leaves the pool, so when
 * the first simulation at a point drew the only Spell Pierce, later simulations that still had it undetermined in the
 * hand were offered Pierce outside S (the "problem" counter; the hand was then fixed). Here seat 1 draws in the tree
 * (Street Wraith's cycling) before seat 0's Bolt meets its priority; the pool holds one Pierce among eight hidden cards.
 */
class LazyHandDrawTest {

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

    private static Scenario scenario(int i) {
        Scenario s = new Scenario("lazy-draw-" + i, 6, 1);
        s.seat(0).deck("Mountain", 6).deck("Lightning Bolt", 2)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt")
            .battlefield("Mountain", "Mountain");
        // seat 1 can draw inside the tree (Street Wraith's cycling), so the pool at a later point differs between simulations
        s.seat(1).deck("Island", 7).deck("Spell Pierce", 1).deck("Street Wraith", 1)
            .library("Island", "Spell Pierce", "Island", "Island")
            .hand("Island", "Street Wraith", "Island", "Island")
            .battlefield("Island");
        s.seat(1).life = 5;
        return s;
    }

    @Test
    void aNameTheFirstSimulationAtAPointDidNotHaveIsAskedLater() throws Exception {
        int runs = Integer.getInteger("magicdosa.test.drawRuns", 8);
        boolean was = LazyHand.ON;
        LazyHand.ON = true;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        Map<String, Integer> total = new TreeMap<>();
        try {
            for (int i = 0; i < runs; i++) {
                Scenario s = scenario(i);
                s.search = SearchConfig.of(1).perCandidate(40, 1).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));
                s.play(1);
                s.stats.search.forEach((k, v) -> {
                    if (k.contains("lazy hand")) {
                        total.merge(k, v, Integer::sum);
                    }
                });
            }
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            LazyHand.ON = was;
        }
        System.out.println("draw: " + total);
        assertTrue(total.getOrDefault("lazy hand: a card the hand gained is decided as dealt", 0) > 0, total.toString());
        assertTrue(total.keySet().stream().anyMatch(k -> k.startsWith("lazy hand: collapse, usable cards held")), total.toString());
        assertEquals(0, total.getOrDefault("problem: lazy hand: a priority candidate names a hand card the collapse did not decide", 0),
            total.toString());
    }
}
