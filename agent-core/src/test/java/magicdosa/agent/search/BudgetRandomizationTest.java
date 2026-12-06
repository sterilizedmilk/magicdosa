package magicdosa.agent.search;

import magicdosa.agent.encoder.ShardWriter;
import magicdosa.protocol.v1.DecisionStep;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Budget randomization (2026-11-30 directive "처리량" item 3): the assignment is a function of the decision's seed, the
 * full share is about p, the reduced budget never goes below what sequential halving needs, a confirmed kill forces the
 * full budget, and the record says reduced vs full.
 */
class BudgetRandomizationTest {
    private static final SearchConfig.Gumbel EVAL = new SearchConfig.Gumbel(false, 16, 50, 0.1, true);
    private static final BudgetRandomization START = new BudgetRandomization(0.25, 0.25);

    /** One decision of seat 0 with n actions worth value[i]. */
    private record Values(double[] value) implements SearchGame {
        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < value.length; i++) {
                out.add("a" + i);
            }
            return out;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            return chooser -> value[chooser.choose(new Decision(0, "root", rootActions()))];
        }
    }

    private static double[] values(int n) {
        double[] v = new double[n];
        for (int i = 0; i < n; i++) {
            v[i] = 0.3 + 0.4 * i / Math.max(1, n - 1);
        }
        return v;
    }

    private static SearchConfig oneX() {
        return SearchConfig.of(1).perCandidate(12, 1).withGumbel(EVAL);
    }

    @Test
    void offByDefault() {
        assertNull(System.getProperty("magicdosa.search.fullBudgetP"));
        assertNull(BudgetRandomization.fromSystemProperties());
        SearchResult r = new IsMcts(oneX()).search(new Values(values(5)), 3);
        assertEquals(60, r.budget);
        assertEquals(60, r.fullBudget);
        assertFalse(r.reducedBudget());
        assertEquals(0f, r.method().getRan().getFullBudgetP());
        assertEquals(60, r.method().getRan().getFullBudget());
        // the same search as an instance without randomization: nothing else changes
        assertEquals(new IsMcts(oneX(), null).search(new Values(values(5)), 3).toString(), r.toString());
    }

    /**
     * A seat whose deck is off (2026-12-07: per deck and seat) runs an agent-core without the setting: whatever the seed
     * and the number of candidates, its searches use the full budget and never record search_status 4 (reduced).
     */
    @Test
    void anOffSeatNeverRecordsAReducedBudget() {
        assertNull(BudgetRandomization.SETTING);
        for (int arms = 1; arms <= 24; arms++) {
            for (long seed = 0; seed < 60; seed++) {
                for (IsMcts search : new IsMcts[] {new IsMcts(oneX()), new IsMcts(oneX(), null)}) {
                    SearchResult r = search.search(new Values(values(arms)), seed);
                    assertFalse(r.reducedBudget(), arms + " arms, seed " + seed);
                    assertEquals(r.fullBudget, r.budget);
                    assertTrue(ShardWriter.searchStatus(DecisionStep.newBuilder().setMethod(r.method()).build())
                        != ShardWriter.STATUS_REDUCED_BUDGET, arms + " arms, seed " + seed);
                }
            }
        }
    }

    @Test
    void assignmentIsAFunctionOfTheSeed() {
        for (long seed = 0; seed < 200; seed++) {
            SearchResult a = new IsMcts(oneX(), START).search(new Values(values(6)), seed);
            SearchResult b = new IsMcts(oneX(), START).search(new Values(values(6)), seed);
            assertEquals(a.budget, b.budget);
            assertEquals(a.toString(), b.toString());
            assertEquals(START.drawsFull(seed), !a.reducedBudget());
        }
    }

    @Test
    void fullShareIsAboutP() {
        for (double p : new double[] {0.1, 0.25, 0.5, 0.9}) {
            BudgetRandomization r = new BudgetRandomization(p, 0.25);
            int full = 0, n = 20000;
            SplittableRandom seeds = new SplittableRandom(7);
            for (int i = 0; i < n; i++) {
                if (r.drawsFull(seeds.nextLong())) {
                    full++;
                }
            }
            double sd = Math.sqrt(p * (1 - p) / n); // 5 standard deviations of a binomial share
            assertEquals(p, (double) full / n, 5 * sd, "p " + p);
        }
        // consecutive seeds too (search seeds are request seeds, not uniform longs)
        int full = 0;
        for (long seed = 0; seed < 20000; seed++) {
            if (START.drawsFull(seed)) {
                full++;
            }
        }
        assertEquals(0.25, full / 20000.0, 0.02);
    }

    @Test
    void floorIsSequentialHalvingsNeed() {
        assertEquals(1, BudgetRandomization.floor(1, EVAL));
        assertEquals(2, BudgetRandomization.floor(2, EVAL));       // 1 phase of 2
        assertEquals(5, BudgetRandomization.floor(3, EVAL));       // 3 + 2
        assertEquals(6, BudgetRandomization.floor(4, EVAL));       // 4 + 2
        assertEquals(10, BudgetRandomization.floor(5, EVAL));      // 5 + 3 + 2
        assertEquals(30, BudgetRandomization.floor(16, EVAL));     // 16 + 8 + 4 + 2
        assertEquals(30, BudgetRandomization.floor(40, EVAL));     // the k cap: 16 enter
        assertEquals(7, BudgetRandomization.floor(7, null));       // UCB1: one per arm
        for (int arms = 1; arms <= 40; arms++) {
            long full = (long) arms * 12;
            long reduced = START.reduced(full, arms, EVAL);
            assertTrue(reduced >= BudgetRandomization.floor(arms, EVAL), "arms " + arms);
            assertTrue(reduced <= full);
            assertEquals(Math.max((long) Math.ceil(0.25 * full), BudgetRandomization.floor(arms, EVAL)), reduced);
        }
        // a tiny fraction stops at the floor
        assertEquals(30, new BudgetRandomization(0.25, 0.01).reduced(16 * 12, 16, EVAL));
    }

    /** At the floor budget, every phase of sequential halving gives every remaining candidate at least one simulation. */
    @Test
    void floorGivesEveryPhaseOneSimulationPerCandidate() {
        for (int arms = 1; arms <= 40; arms++) {
            List<String> actions = new ArrayList<>();
            IsMcts.Node root = new IsMcts.Node(0);
            for (int i = 0; i < arms; i++) {
                actions.add("a" + i);
                root.edges.put("a" + i, new IsMcts.Edge("a" + i, i));
            }
            long floor = BudgetRandomization.floor(arms, EVAL);
            IsMcts.Halving h = new IsMcts.Halving(actions, EVAL, floor, 5, Double.NaN, null);
            Map<Integer, Map<String, Integer>> byRound = new HashMap<>();
            Map<Integer, Integer> remainingAt = new HashMap<>();
            long spent = 0;
            String a;
            while ((a = h.next(root)) != null) {
                spent++;
                IsMcts.Edge e = root.edges.get(a);
                e.visits++;
                e.reward += 0.5 + 0.01 * Integer.parseInt(a.substring(1));
                root.visits++;
                byRound.computeIfAbsent(h.round, x -> new HashMap<>()).merge(a, 1, Integer::sum);
                remainingAt.put(h.round, h.remaining.size());
            }
            assertEquals(floor, spent, "arms " + arms);
            assertEquals(h.rounds, byRound.size(), "arms " + arms + ": every phase ran");
            for (Map.Entry<Integer, Map<String, Integer>> r : byRound.entrySet()) {
                assertEquals(remainingAt.get(r.getKey()), r.getValue().size(),
                    "arms " + arms + " phase " + r.getKey() + ": every remaining candidate simulated");
            }
        }
    }

    @Test
    void killForcesTheFullBudget() {
        BudgetRandomization never = new BudgetRandomization(0, 0.25);
        SearchResult reduced = new IsMcts(oneX(), never).search(new Values(values(8)), 1, null, false);
        assertTrue(reduced.reducedBudget());
        assertEquals(24, reduced.budget);          // ceil(0.25 x 96) = 24 >= floor 8 + 4 + 2 = 14
        assertEquals(96, reduced.fullBudget);
        assertEquals(24, reduced.iterations);
        SearchResult kill = new IsMcts(oneX(), never).search(new Values(values(8)), 1, null, true);
        assertFalse(kill.reducedBudget());
        assertEquals(96, kill.budget);
        assertEquals(96, kill.iterations);
    }

    @Test
    void recordSaysReducedAndTheBudgetUsed() {
        SearchResult r = new IsMcts(oneX(), new BudgetRandomization(0, 0.5)).search(new Values(values(4)), 2);
        var run = r.method().getRan();
        assertTrue(run.getReducedBudget());
        assertEquals(24, run.getBudget());
        assertEquals(48, run.getFullBudget());
        assertEquals(0f, run.getFullBudgetP());
        assertEquals(0.5f, run.getReducedBudgetFraction());
        assertEquals(ShardWriter.STATUS_REDUCED_BUDGET,
            ShardWriter.searchStatus(DecisionStep.newBuilder().setMethod(r.method()).build()));
        SearchResult f = new IsMcts(oneX(), new BudgetRandomization(1, 0.5)).search(new Values(values(4)), 2);
        assertFalse(f.method().getRan().getReducedBudget());
        assertEquals(ShardWriter.STATUS_COMPLETED,
            ShardWriter.searchStatus(DecisionStep.newBuilder().setMethod(f.method()).build()));
    }

    @Test
    void badSettingsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new BudgetRandomization(1.5, 0.25));
        assertThrows(IllegalArgumentException.class, () -> new BudgetRandomization(0.25, 0));
        assertThrows(IllegalArgumentException.class, () -> new BudgetRandomization(Double.NaN, 0.25));
    }
}
