package magicdosa.agent.search;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hand belief's arithmetic (docs/hand-belief.md): marginals, hand size, copies, the uniform share, seeds. */
class HandBeliefTest {
    private static final int[] COPIES = {20, 4, 4, 3, 2, 1, 1, 12};

    private static List<HandBelief.Target> targets(double[] p) {
        List<HandBelief.Target> out = new ArrayList<>();
        for (int i = 0; i < COPIES.length; i++) {
            out.add(new HandBelief.Target("c" + i, COPIES[i], p[i]));
        }
        return out;
    }

    private static List<String> pool() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < COPIES.length; i++) {
            for (int k = 0; k < COPIES[i]; k++) {
                out.add("c" + i + "#" + k);
            }
        }
        return out;
    }

    private static final Function<String, String> NAME = c -> c.substring(0, c.indexOf('#'));

    private static double[] weights(HandBelief b) {
        double[] w = new double[COPIES.length];
        for (int i = 0; i < w.length; i++) {
            w[i] = b.weight("c" + i);
        }
        return w;
    }

    private static double[] ones() {
        double[] w = new double[COPIES.length];
        java.util.Arrays.fill(w, 1);
        return w;
    }

    /** P per name of a hand that really has 5 cards, drawn with the given weights. */
    private static double[] consistent(double... w) {
        return HandBelief.any(COPIES, w, 5);
    }

    @Test
    void theUniformWeightsAreTheHypergeometricDistribution() {
        double[] any = HandBelief.any(COPIES, ones(), 5);
        for (int i = 0; i < COPIES.length; i++) {
            assertEquals(LazyHand.atLeastOne(47, COPIES[i], 5), any[i], 1e-12);
        }
        // a head that says what arithmetic says changes nothing
        HandBelief b = HandBelief.fit(targets(any), 5, 0);
        for (double w : weights(b)) {
            assertEquals(1, w, 1e-5);
        }
    }

    @Test
    void theMarginalsAreTheHeads() {
        double[] p = consistent(0.5, 6, 0.1, 1, 25, 0.02, 3, 1);
        HandBelief b = HandBelief.fit(targets(p), 5, 0);
        assertEquals(0, b.shift(), 1e-4);
        double[] fitted = HandBelief.any(COPIES, weights(b), 5);
        for (int i = 0; i < p.length; i++) {
            assertEquals(p[i], fitted[i], 1e-5, "name " + i);
        }
        // and so are the sampled hands', within 4 standard errors
        int n = 40_000;
        int[] held = new int[p.length];
        SplittableRandom rng = new SplittableRandom(5);
        for (int t = 0; t < n; t++) {
            int[] k = HandBelief.sample(COPIES, weights(b), 5, rng);
            for (int i = 0; i < k.length; i++) {
                held[i] += k[i] > 0 ? 1 : 0;
            }
        }
        for (int i = 0; i < p.length; i++) {
            assertEquals(p[i], held[i] / (double) n, 4 * Math.sqrt(p[i] * (1 - p[i]) / n) + 1e-4, "name " + i);
        }
    }

    @Test
    void targetsTooManyForTheHandMoveByOneCommonShiftOfTheLogOdds() {
        double[] p = {0.9, 0.8, 0.7, 0.6, 0.5, 0.4, 0.3, 0.9};
        HandBelief b = HandBelief.fit(targets(p), 3, 0);
        assertTrue(b.shift() > 0, "shift " + b.shift());
        double[] fitted = HandBelief.any(COPIES, weights(b), 3);
        for (int i = 0; i < p.length; i++) {
            assertEquals(Math.log(p[i] / (1 - p[i])) - b.shift(), Math.log(fitted[i] / (1 - fitted[i])), 1e-3, "name " + i);
        }
        assertTrue(b.residual() < 1e-4);
    }

    @Test
    void randomHeadsFitForEveryHandSize() {
        SplittableRandom rng = new SplittableRandom(11);
        for (int t = 0; t < 400; t++) {
            double[] p = new double[COPIES.length];
            for (int i = 0; i < p.length; i++) {
                p[i] = rng.nextInt(8) == 0 ? rng.nextInt(2) : rng.nextDouble(); // certain heads too (clamped)
            }
            int h = 1 + rng.nextInt(12);
            HandBelief b = HandBelief.fit(targets(p), h, 0);
            assertTrue(b.residual() < 1e-3, "hand " + h + " " + java.util.Arrays.toString(p) + ": " + b.residual());
        }
    }

    @Test
    void everyDealKeepsTheCardsAndTheHandSize() {
        HandBelief b = HandBelief.fit(targets(consistent(0.5, 6, 0.1, 1, 25, 0.02, 3, 1)), 5, 0.2);
        List<String> pool = pool();
        SplittableRandom rng = new SplittableRandom(3);
        for (int h : new int[] {0, 1, 5, 12, 46, 47}) {
            for (int t = 0; t < 50; t++) {
                List<String> d = b.deal(pool, h, NAME, rng);
                assertEquals(pool.stream().sorted().toList(), d.stream().sorted().toList());
            }
        }
    }

    @Test
    void theUniformShareMixesTheMarginals() {
        double[] p = consistent(0.5, 6, 0.1, 1, 25, 0.02, 3, 1);
        double[] u = consistent(ones());
        HandBelief b = HandBelief.fit(targets(p), 5, 0.2);
        int n = 40_000;
        int[] held = new int[p.length];
        SplittableRandom rng = new SplittableRandom(8);
        List<String> pool = pool();
        for (int t = 0; t < n; t++) {
            b.deal(pool, 5, NAME, rng).subList(0, 5).stream().map(NAME).distinct()
                .forEach(c -> held[Integer.parseInt(c.substring(1))]++);
        }
        for (int i = 0; i < p.length; i++) {
            double want = 0.8 * p[i] + 0.2 * u[i];
            assertEquals(want, held[i] / (double) n, 4 * Math.sqrt(want * (1 - want) / n), "name " + i);
        }
    }

    @Test
    void oneSeedOneDeal() {
        HandBelief b = HandBelief.fit(targets(consistent(0.5, 6, 0.1, 1, 25, 0.02, 3, 1)), 5, 0.2);
        assertEquals(b.deal(pool(), 5, NAME, new SplittableRandom(4)), b.deal(pool(), 5, NAME, new SplittableRandom(4)));
        assertNotEquals(b.deal(pool(), 5, NAME, new SplittableRandom(4)), b.deal(pool(), 5, NAME, new SplittableRandom(6)));
    }

    @Test
    void theHandProbabilitiesSumToOne() {
        Map<String, Integer> pool = new TreeMap<>(Map.of("a", 3, "b", 2, "c", 1, "d", 4));
        HandBelief b = HandBelief.fit(List.of(new HandBelief.Target("a", 3, 0.9), new HandBelief.Target("b", 2, 0.2),
            new HandBelief.Target("c", 1, 0.6), new HandBelief.Target("d", 4, 0.5)), 3, 0.2);
        double sum = 0;
        for (int a = 0; a <= 3; a++) {
            for (int bb = 0; bb <= 2; bb++) {
                for (int c = 0; c <= 1; c++) {
                    int d = 3 - a - bb - c;
                    if (d >= 0 && d <= 4) {
                        Map<String, Integer> held = new HashMap<>(Map.of("a", a, "b", bb, "c", c, "d", d));
                        sum += Math.exp(b.logProbability(pool, held));
                    }
                }
            }
        }
        assertEquals(1, sum, 1e-9);
    }
}
