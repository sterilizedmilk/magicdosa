package magicdosa.agent.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;

/** The lazy hand's probabilities and collapse (docs/search-lazy-hand.md), without Forge. */
class LazyHandTest {

    @Test
    void hypergeometricMatchesHandComputedValues() {
        // 53 unseen cards, 4 Lightning Bolts, a 7-card hand: P(no Bolt) = C(49,7) / C(53,7)
        double[] p = LazyHand.hypergeometric(53, 4, 7);
        assertEquals(5, p.length);
        assertEquals(85900584.0 / 154143080.0, p[0], 1e-12);
        double sum = 0;
        double mean = 0;
        for (int k = 0; k < p.length; k++) {
            sum += p[k];
            mean += k * p[k];
        }
        assertEquals(1, sum, 1e-12);
        assertEquals(7 * 4 / 53.0, mean, 1e-12); // E[k] = h s / n
        assertEquals(1 - p[0], LazyHand.atLeastOne(53, 4, 7), 1e-15);
        // edge cases: no special card, every card special, empty hand
        assertEquals(1, LazyHand.hypergeometric(10, 0, 3)[0], 0);
        double[] all = LazyHand.hypergeometric(5, 5, 3);
        assertEquals(1, all[3], 1e-12);
        assertEquals(1, LazyHand.hypergeometric(10, 4, 0)[0], 0);
    }

    @Test
    void stratifiedDrawsGiveEachStratumItsShare() {
        double[] p = LazyHand.hypergeometric(40, 6, 5);
        int n = 12; // a collapse point visited 12 times, the budget of one arm
        int[] got = new int[p.length];
        for (int j = 0; j < n; j++) {
            got[LazyHand.inverse(p, LazyHand.stratified(7L, "pass/pass#0", j))]++;
        }
        // a rotation by the golden ratio: every stratum within 2 of its expected count n p(k) (low discrepancy)
        for (int k = 0; k < p.length; k++) {
            assertTrue(Math.abs(got[k] - n * p[k]) <= 2, "stratum " + k + ": " + got[k] + " vs " + n * p[k]);
        }
        // and the k = 0 / k > 0 split within 1 (independent draws miss it by 1.7 on average at this n)
        assertTrue(Math.abs(got[0] - n * p[0]) <= 1.0 + 1e-9, got[0] + " vs " + n * p[0]);
    }

    /**
     * 12-13 fix: the strata's offset is random per search (its salt), so the share of k > 0 over a point's visits is
     * exact in expectation over searches, and each draw alone is uniform. Hashed from the point alone, the 17 visits of
     * the toy's point drew k = 0 eight times in every search (expected 6.8).
     */
    @Test
    void stratifiedDrawsAreExactInExpectationOverSearches() {
        double[] p = LazyHand.hypergeometric(6, 2, 2); // the toy: P(k = 0) = 0.4
        int searches = 20000;
        int n = 17;
        double shareSum = 0;
        int[] bins = new int[10];
        for (int s = 0; s < searches; s++) {
            int none = 0;
            for (int j = 0; j < n; j++) {
                double u = LazyHand.stratified(s * 0x9E3779B97F4A7C15L + 12345, "cast/target#0", j);
                none += LazyHand.inverse(p, u) == 0 ? 1 : 0;
                if (j == 5) {
                    bins[(int) (u * 10)]++;
                }
            }
            shareSum += none / (double) n;
        }
        assertEquals(p[0], shareSum / searches, 0.002, "mean share of k = 0 over searches");
        double chi = 0;
        for (int b : bins) {
            chi += (b - searches / 10.0) * (b - searches / 10.0) / (searches / 10.0);
        }
        assertTrue(chi < 27.9, "u_5 over searches not uniform: chi-square " + chi + " (9 df, p = 0.001)");
    }

    @Test
    void collapseIsExactOverManyDraws() {
        // hand of 3 undetermined filler cards, library of 9: names A (special, 2 copies) and others
        List<String> hand = List.of("x1", "x2", "A1");
        List<String> library = List.of("A2", "y1", "y2", "y3", "y4", "y5", "y6", "y7", "y8");
        double[] p = LazyHand.hypergeometric(12, 2, 3);
        SplittableRandom rng = new SplittableRandom(7);
        int trials = 60_000;
        int[] byK = new int[p.length];
        int[] byCard = new int[12];
        List<String> pool = new ArrayList<>(hand);
        pool.addAll(library);
        for (int t = 0; t < trials; t++) {
            LazyHand.Decision<String> d = LazyHand.collapse(hand, library, c -> c.startsWith("A"), rng.nextDouble(), rng);
            assertEquals(3, d.hand().size());
            assertEquals(3, new HashSet<>(d.hand()).size());
            int k = (int) d.hand().stream().filter(c -> c.startsWith("A")).count();
            assertEquals(d.k(), k);
            byK[k]++;
            for (String c : d.hand()) {
                byCard[pool.indexOf(c)]++;
            }
        }
        for (int k = 0; k < p.length; k++) {
            assertEquals(p[k], byK[k] / (double) trials, 0.01, "P(k=" + k + ")");
        }
        // a uniform hand: every card of the pool is in it with probability 3/12
        for (int i = 0; i < 12; i++) {
            assertEquals(0.25, byCard[i] / (double) trials, 0.01, pool.get(i));
        }
    }

    @Test
    void aNoAnswerIsAHandWithoutTheSpecialCards() {
        List<String> hand = List.of("A1", "x1");
        List<String> library = List.of("A2", "y1", "y2");
        Set<String> seen = new HashSet<>();
        for (int j = 0; j < 50; j++) {
            LazyHand.Decision<String> d = LazyHand.collapse(hand, library, c -> c.startsWith("A"), 0.0, new SplittableRandom(j));
            assertEquals(0, d.k()); // u = 0 is the k = 0 stratum
            assertTrue(d.hand().stream().noneMatch(c -> c.startsWith("A")), d.hand().toString());
            seen.addAll(d.hand());
        }
        assertEquals(Set.of("x1", "y1", "y2"), seen);
    }
}
