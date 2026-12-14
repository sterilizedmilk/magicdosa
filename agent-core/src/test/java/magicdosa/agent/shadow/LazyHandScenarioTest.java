package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.LazyHand;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import org.junit.jupiter.api.Test;

/**
 * Lazy hand (docs/search-lazy-hand.md) on a real search: seat 1 holds three cards seat 0 has not seen, an untapped
 * Mountain and a deck with eight Lightning Bolts. At each in-tree priority of seat 1 the Bolts it could hold are decided
 * with exact probability (stratified), the session sees no card move, and seat 1's nodes are the same in every deal.
 */
class LazyHandScenarioTest {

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
        Scenario s = new Scenario("lazy-hand", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 20).deck("Monastery Swiftspear", 10)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Monastery Swiftspear")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Island", 51).deck("Mountain", 1).deck("Lightning Bolt", 8)
            .library("Island", "Island", "Island", "Island")
            .hand("Island", "Lightning Bolt", "Island")
            .battlefield("Mountain", "Island");
        return s;
    }

    private record Run(Map<String, Integer> counts, List<String> keys, long collapses, double pNone) {
    }

    private static Run run(boolean lazy) throws Exception {
        List<String> keys = Collections.synchronizedList(new ArrayList<>());
        boolean was = LazyHand.ON;
        LazyHand.ON = lazy;
        ForgeSearchGame.KEY_TRACE = keys::add;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        long c0 = ForgeSearchGame.LAZY_COLLAPSES.sum();
        double p0 = ForgeSearchGame.LAZY_P_NONE.sum();
        try {
            Scenario s = scenario();
            s.search = SearchConfig.of(24);
            s.play(1);
            return new Run(s.stats.search, new ArrayList<>(keys), ForgeSearchGame.LAZY_COLLAPSES.sum() - c0,
                ForgeSearchGame.LAZY_P_NONE.sum() - p0);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            ForgeSearchGame.KEY_TRACE = null;
            LazyHand.ON = was;
        }
    }

    /** Seat 1's tree decisions: occurrences and distinct keys. */
    private static int[] seatOne(List<String> keys) {
        List<String> one = keys.stream().filter(k -> k.startsWith("1|")).map(k -> k.substring(0, k.indexOf(" -> "))).toList();
        return new int[] {one.size(), new HashSet<>(one).size()};
    }

    @Test
    void theOtherSeatsAnswersAreDecidedWhenItCouldUseThemAndItsNodesAreShared() throws Exception {
        Run on = run(true);
        Run off = run(false);
        System.out.println("lazy on: " + on.counts.entrySet().stream().filter(e -> e.getKey().contains("lazy hand")).toList());
        int[] a = seatOne(on.keys);
        int[] b = seatOne(off.keys);
        System.out.printf("seat 1 tree decisions: lazy %d (%d keys), eager %d (%d keys); collapses %d, mean P(no Bolt) %.3f%n",
            a[0], a[1], b[0], b[1], on.collapses, on.collapses == 0 ? Double.NaN : on.pNone / on.collapses);

        assertTrue(on.collapses > 0, "no collapse: " + on.counts);
        for (String k : on.counts.keySet()) {
            assertTrue(!k.startsWith("problem: lazy hand"), k + ": " + on.counts);
        }
        assertEquals(0, off.collapses);
        // seat 1's nodes no longer depend on its dealt hand: far fewer keys per decision met
        assertTrue(a[0] > 0 && b[0] > 0, a[0] + " / " + b[0]);
        double sharedOn = a[1] / (double) a[0];
        double sharedOff = b[1] / (double) b[0];
        assertTrue(sharedOn < sharedOff, "keys per decision: lazy " + sharedOn + ", eager " + sharedOff);
        // the strata: the share of collapses that decided "no Bolt" is the mean of P(no Bolt) up to the stratification's
        // rounding (each collapse point visited a few times)
        int none = on.counts.getOrDefault("lazy hand: collapse, usable cards held 0", 0);
        assertEquals(on.pNone / on.collapses, none / (double) on.collapses, 0.15, on.counts.toString());
    }
}
