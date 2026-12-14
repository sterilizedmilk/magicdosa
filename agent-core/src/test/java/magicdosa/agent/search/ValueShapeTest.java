package magicdosa.agent.search;

import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DealValues;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Value shape across deals (docs/value-shape.md): a toy root with known per-deal values. "decisive" is worth 1 or 0
 * depending on the deal, "grind" 0.5 in every deal, "lean" 0.1 or 0.3; the recorded statistics are the ones computed
 * from the values the simulations returned.
 */
class ValueShapeTest {
    private static final double EPS = 1e-6;

    private static final class Toy implements SearchGame {
        final List<String> actions = List.of("decisive", "grind", "lean");
        final Map<String, List<Double>> seen = new HashMap<>();
        final List<Double> all = new ArrayList<>();

        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            return actions;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            boolean good = rng.nextBoolean(); // the deal: the hidden card is there or not
            return chooser -> {
                String a = actions.get(chooser.choose(new Decision(0, "root", actions)));
                double v = switch (a) {
                    case "decisive" -> good ? 1 : 0;
                    case "grind" -> 0.5;
                    default -> good ? 0.3 : 0.1;
                };
                seen.computeIfAbsent(a, x -> new ArrayList<>()).add(v);
                all.add(v);
                return v;
            };
        }
    }

    private static void assertShape(List<Double> values, DealValues d) {
        int n = values.size();
        double mean = 0;
        for (double v : values) {
            mean += v;
        }
        mean /= n;
        double var = 0;
        int below = 0;
        int above = 0;
        int extreme = 0;
        for (double v : values) {
            var += (v - mean) * (v - mean);
            below += v < 0.5 ? 1 : 0;
            above += v > 0.5 ? 1 : 0;
            extreme += v <= 0.15 || v >= 0.85 ? 1 : 0;
        }
        assertEquals(n, d.getCount());
        assertEquals(mean, d.getMean(), EPS);
        assertEquals(var / n, d.getVariance(), EPS);
        assertEquals((double) below / n, d.getBelowHalf(), EPS);
        assertEquals((double) above / n, d.getAboveHalf(), EPS);
        assertEquals((double) extreme / n, d.getExtreme(), EPS);
    }

    private static void check(SearchConfig c) {
        for (long seed = 1; seed <= 10; seed++) {
            Toy toy = new Toy();
            SearchResult r = new IsMcts(c).search(toy, seed);
            assertEquals(toy.all.size(), r.determinizations);
            assertShape(toy.all, r.method().getRan().getDealValues());
            List<CandidateStats> stats = r.stepCandidateStats(r.steps.get(0));
            for (int i = 0; i < toy.actions.size(); i++) {
                List<Double> arm = toy.seen.get(r.steps.get(0).actions().get(i));
                if (arm == null) {
                    assertFalse(stats.get(i).hasDealValues());
                } else {
                    assertShape(arm, stats.get(i).getDealValues());
                }
            }
            DealValues grind = stats.get(r.steps.get(0).actions().indexOf("grind")).getDealValues();
            if (grind.getCount() > 0) {
                assertEquals(0, grind.getVariance(), EPS);
                assertEquals(0, grind.getExtreme(), EPS);
            }
            DealValues decisive = stats.get(r.steps.get(0).actions().indexOf("decisive")).getDealValues();
            assertTrue(decisive.getCount() > 0);
            assertEquals(1, decisive.getExtreme(), EPS);
            assertEquals(1, decisive.getBelowHalf() + decisive.getAboveHalf(), EPS);
        }
    }

    @Test
    void gumbelRecordsTheDealValues() {
        check(SearchConfig.of(1).perCandidate(12, 1).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true)));
    }

    @Test
    void ucb1RecordsTheDealValues() {
        check(SearchConfig.of(1).perCandidate(12, 1));
    }
    /** A root offering the same move several times, or one move only (a pass-only root). */
    private static final class Narrow implements SearchGame {
        final List<String> actions;
        final Map<String, String> arms;
        final List<Double> all = new ArrayList<>();

        Narrow(List<String> actions, Map<String, String> arms) {
            this.actions = actions;
            this.arms = arms;
        }

        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            return actions;
        }

        @Override
        public Map<String, String> rootArms() {
            return arms;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            double v = rng.nextBoolean() ? 0.9 : 0.2;
            return chooser -> {
                chooser.choose(new Decision(0, "root", actions));
                all.add(v);
                return v;
            };
        }
    }

    private static final SearchConfig GUMBEL =
        SearchConfig.of(1).perCandidate(12, 1).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));

    @Test
    void aPassOnlyRootRecordsEverySimulationOnItsOneArm() {
        for (SearchConfig c : List.of(GUMBEL, SearchConfig.of(1).perCandidate(12, 1))) {
            Narrow g = new Narrow(List.of("pass"), Map.of());
            SearchResult r = new IsMcts(c).search(g, 7);
            assertTrue(r.determinizations > 0);
            assertShape(g.all, r.method().getRan().getDealValues());
            List<CandidateStats> stats = r.stepCandidateStats(r.steps.get(0));
            assertEquals(1, stats.size());
            assertShape(g.all, stats.get(0).getDealValues());
        }
    }

    @Test
    void identicalCandidatesShareTheirArmsDealValues() {
        for (SearchConfig c : List.of(GUMBEL, SearchConfig.of(1).perCandidate(12, 1))) {
            // "b" and "c" are the same move as "a" (SearchGame.rootArms: member -> representative)
            Narrow g = new Narrow(List.of("a", "b", "c"), Map.of("b", "a", "c", "a"));
            SearchResult r = new IsMcts(c).search(g, 11);
            assertTrue(r.determinizations > 0);
            assertShape(g.all, r.method().getRan().getDealValues());
            List<CandidateStats> stats = r.stepCandidateStats(r.steps.get(0));
            assertEquals(r.steps.get(0).actions().size(), stats.size());
            for (CandidateStats s : stats) {
                assertShape(g.all, s.getDealValues()); // every member reports the one arm's statistics
            }
        }
    }
}
