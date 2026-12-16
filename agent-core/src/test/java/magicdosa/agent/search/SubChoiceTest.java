package magicdosa.agent.search;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The two prototypes of 2026-12-17: the value of compound root actions, and more budget for near ties. Both off by default. */
class SubChoiceTest {
    private static final SearchConfig.Gumbel EVAL = new SearchConfig.Gumbel(false, 16, 50, 0.1, true);

    /** Root: "safe" (worth 0.5) or "act", which is completed by one of the choices; every value has noise added. */
    private record Compound(double[] choices, double noise) implements SearchGame {
        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            return List.of("safe", "act");
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            return chooser -> {
                double n = (rng.nextDouble() - 0.5) * 2 * noise;
                if (chooser.choose(new Decision(0, "root", rootActions())) == 0) {
                    return 0.5 + n;
                }
                List<String> c = new java.util.ArrayList<>();
                for (int i = 0; i < choices.length; i++) {
                    c.add("c" + i);
                }
                int pick = chooser.choose(new Decision(0, "choice", c, false, null, true));
                return choices[pick < 0 ? 0 : pick] + n;
            };
        }
    }

    @AfterEach
    void off() {
        SubChoice.ON = false;
        IsMcts.NEAR_TIE = 0;
    }

    private static SearchResult run(SearchGame g, long seed) {
        return new IsMcts(SearchConfig.of(1).perCandidate(12, 1).withGumbel(EVAL)).search(g, seed);
    }

    @Test
    void aGoodChoiceIsNotDilutedByTheBadOnes() {
        SearchGame g = new Compound(new double[] {0.3, 0.3, 0.52, 0.3}, 0);
        assertEquals(0, run(g, 7).chosen(), "the mean over the choices is below the safe action");
        SubChoice.ON = true;
        assertEquals(1, run(g, 7).chosen(), "the choice that would be made is above it");
    }

    @Test
    void equalChoicesAreNotInflatedByNoise() {
        double[] same = {0.5, 0.5, 0.5, 0.5, 0.5, 0.5};
        double sum = 0;
        double top = 0;
        int runs = 4000;
        SplittableRandom r = new SplittableRandom(3);
        for (int i = 0; i < runs; i++) {
            IsMcts.Node node = new IsMcts.Node(0);
            List<SubChoice.Sim> sims = new java.util.ArrayList<>();
            double[] s = new double[same.length];
            for (int k = 0; k < 24; k++) {
                int a = k % same.length;
                double v = 0.5 + (r.nextDouble() - 0.5) * 0.4;
                s[a] += v / 4;
                sims.add(new SubChoice.Sim(List.of(node), List.of(new IsMcts.Edge("c" + a, 0)), v));
            }
            sum += SubChoice.value(sims, 0, EVAL, 1);
            top += java.util.Arrays.stream(s).max().orElseThrow();
        }
        assertEquals(0.5, sum / runs, 0.004, "cross-fitted");
        assertTrue(top / runs > 0.55, "the plain maximum is inflated: " + top / runs);
    }

    @Test
    void nearTiesGetMoreBudgetAndClearOnesDoNot() {
        IsMcts.NEAR_TIE = 0.02;
        SearchResult near = run(new Compound(new double[] {0.5, 0.5}, 0), 5);
        SearchResult clear = run(new Compound(new double[] {0.9, 0.9}, 0), 5);
        assertEquals(96, near.visits(0) + near.visits(1));
        assertEquals(24, clear.visits(0) + clear.visits(1));
    }

    @Test
    void theLogitScaleWidensGapsNearTheEndsOnly() {
        IsMcts.LOGIT_CLIP = 0.002;
        double mid = IsMcts.scale(0.505, true) - IsMcts.scale(0.495, true);
        assertEquals(0.01 * 4, mid, 1e-4, "the floor's factor: the same share of it at one half");
        assertTrue(IsMcts.scale(0.9975, true) - IsMcts.scale(0.9875, true) > 30 * mid);
        assertEquals(IsMcts.scale(1, true), IsMcts.scale(0.999, true), "cut");
        assertEquals(0.3, IsMcts.scale(0.3, false));
        assertTrue(Double.isNaN(IsMcts.scale(Double.NaN, true)));
    }

    @Test
    void offIsTheSameSearch() {
        SearchGame g = new Compound(new double[] {0.3, 0.6, 0.5}, 0.1);
        String a = run(g, 9).toString();
        SubChoice.ON = true;
        run(g, 9);
        SubChoice.ON = false;
        assertEquals(a, run(g, 9).toString());
    }
}
