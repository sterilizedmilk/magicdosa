package magicdosa.agent.search;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Common deals (2026-12-13 user decision, protocol 48): within a Gumbel halving round the i-th simulation of every arm
 * gets the same deal; off, every simulation gets its own; UCB1 never shares; the run records which.
 */
class CommonDealsTest {
    private final boolean was = IsMcts.COMMON_DEALS;

    @AfterEach
    void restore() {
        IsMcts.COMMON_DEALS = was;
    }

    /** Seat 0's root of n actions; each simulation's deal is the first long its random gives, recorded per arm. */
    private static final class Deals implements SearchGame {
        final int n;
        final Map<Integer, List<Long>> byArm = new LinkedHashMap<>();

        Deals(int n) {
            this.n = n;
        }

        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add("a" + i);
            }
            return out;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            long deal = rng.nextLong();
            return chooser -> {
                int a = chooser.choose(new Decision(0, "root", rootActions()));
                byArm.computeIfAbsent(a, k -> new ArrayList<>()).add(deal);
                return 0.4 + 0.1 * a / n + ((deal & 0xFF) / 2550.0);
            };
        }
    }

    private static SearchConfig oneX(boolean gumbel) {
        SearchConfig c = SearchConfig.of(1).perCandidate(12, 1);
        return c.withGumbel(gumbel ? new SearchConfig.Gumbel(false, 16, 50, 0.1, true) : null);
    }

    @Test
    void onTheArmsOfTheFirstRoundShareTheirDeals() {
        IsMcts.COMMON_DEALS = true;
        Deals g = new Deals(8);
        SearchResult r = new IsMcts(oneX(true)).search(g, 7);
        assertTrue(r.commonDeals);
        assertTrue(r.method().getRan().getCommonDeals());
        // round 1 (8 arms, 3 rounds over 96): floor(96 / (3 * 8)) = 4 simulations per arm, all arms in the same order
        List<Long> first = g.byArm.get(0).subList(0, 4);
        for (List<Long> deals : g.byArm.values()) {
            assertEquals(first, deals.subList(0, 4));
        }
        assertEquals(4, first.stream().distinct().count()); // the i-th simulations differ from each other
    }

    @Test
    void offEverySimulationDealsAfresh() {
        IsMcts.COMMON_DEALS = false;
        Deals g = new Deals(8);
        SearchResult r = new IsMcts(oneX(true)).search(g, 7);
        assertFalse(r.commonDeals);
        assertFalse(r.method().getRan().getCommonDeals());
        assertNotEquals(g.byArm.get(0).subList(0, 4), g.byArm.get(1).subList(0, 4));
        long all = g.byArm.values().stream().mapToLong(List::size).sum();
        assertEquals(all, g.byArm.values().stream().flatMap(List::stream).distinct().count());
    }

    @Test
    void ucb1NeverShares() {
        IsMcts.COMMON_DEALS = true;
        SearchResult r = new IsMcts(oneX(false)).search(new Deals(4), 3);
        assertFalse(r.commonDeals);
        assertFalse(r.method().getRan().getCommonDeals());
    }

    @Test
    void sameSeedSameSearchEitherWay() {
        for (boolean on : new boolean[] {false, true}) {
            IsMcts.COMMON_DEALS = on;
            SearchResult a = new IsMcts(oneX(true)).search(new Deals(6), 11);
            SearchResult b = new IsMcts(oneX(true)).search(new Deals(6), 11);
            assertEquals(a.toString(), b.toString());
            assertEquals(a.method(), b.method());
        }
    }
}
