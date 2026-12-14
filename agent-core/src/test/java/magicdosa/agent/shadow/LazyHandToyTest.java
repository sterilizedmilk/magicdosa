package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import magicdosa.agent.search.IsMcts;
import magicdosa.agent.search.LazyHand;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import org.junit.jupiter.api.Test;

/**
 * Lazy hand against an exactly known answer (12-13 correctness check, docs/search-lazy-hand.md). Seat 1 is at 3 life with
 * one untapped Island; its six hidden cards (two in hand, four in the library) hold two Spell Pierce, so it holds at least
 * one with probability 1 - C(4,2)/C(6,2) = 0.6. Seat 0 has one Mountain and a Lightning Bolt in its upkeep: it cannot pay
 * for Pierce. Leaves are fixed: Bolt at seat 1 resolving wins (1), everything else is the flat leaf value 0.5.
 *
 * <p>Per simulation of the first search (the upkeep), the trace gives the path: cast Bolt, its target, seat 1's priority
 * with Bolt on the stack (Pierce offered or not), seat 1's action, and the backed-up value. Checked: the share of those
 * simulations in which Pierce was offered (exact 0.6), the value given the action (1 when Bolt at seat 1 is not
 * countered, 0.5 when it is), that the "offered" and "not offered" simulations go to one node of seat 1 (its public key),
 * and the arm's mean against the exact value given the node's counter share.
 */
class LazyHandToyTest {

    private static final double P_HOLD = 1 - (6.0 / 15.0);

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
        Scenario s = new Scenario("lazy-toy-" + i, 5, 0);
        s.seat(0).deck("Mountain", 5).deck("Lightning Bolt", 1) // the deck is exactly the cards placed
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Mountain");
        s.seat(1).deck("Island", 5).deck("Spell Pierce", 2) // the unseen pool is exactly the six hidden cards
            .library("Island", "Spell Pierce", "Island", "Island")
            .hand("Island", "Spell Pierce")
            .battlefield("Island");
        s.seat(1).life = 3;
        return s;
    }

    /** The first search's simulations of one scenario run. */
    private static List<IsMcts.SimTrace> firstSearch(int i, boolean lazy, boolean collapse, int perCandidate) throws Exception {
        List<IsMcts.SimTrace> all = Collections.synchronizedList(new ArrayList<>());
        boolean was = LazyHand.ON;
        boolean wasC = LazyHand.COLLAPSE;
        LazyHand.ON = lazy;
        LazyHand.COLLAPSE = collapse;
        IsMcts.SIM_TRACE = all::add;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            Scenario s = scenario(i);
            s.search = SearchConfig.of(1).perCandidate(perCandidate, 1)
                .withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));
            s.play(1);
            if (i == 0) {
                System.out.println("toy counts " + (lazy ? collapse ? "lazy" : "nocollapse" : "eager") + ": "
                    + s.stats.search.entrySet().stream().filter(e -> e.getKey().contains("lazy") || e.getKey().contains("problem")).toList());
            }
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            IsMcts.SIM_TRACE = null;
            LazyHand.ON = was;
            LazyHand.COLLAPSE = wasC;
        }
        Object first = all.isEmpty() ? null : all.get(0).search();
        List<IsMcts.SimTrace> out = new ArrayList<>();
        for (IsMcts.SimTrace t : all) {
            if (t.search() == first) {
                out.add(t);
            }
        }
        return out;
    }

    /** Totals over the simulations of one mode (one row of the printed table). */
    private static final class Tally {
        int bolt; // simulations that cast Bolt at seat 1 and reached seat 1's priority
        int offered; // ... in which Pierce was offered
        int countered; // ... in which seat 1 cast Pierce
        double sum; // values of those simulations
        int wrongValue; // a value other than the exact one for its path
        final List<Double> shares = new ArrayList<>(); // per search: offered / bolt
        final List<Double> means = new ArrayList<>(); // per search: arm mean (Bolt at seat 1)
        final List<Double> exact = new ArrayList<>(); // per search: 1 - 0.5 * countered / bolt
        final Map<String, Integer> seat1Keys = new LinkedHashMap<>(); // seat 1's node keys there, by "offered n"
        int maxKeysPerSearch; // distinct seat 1 node keys there within one search
        int maxAdded; // the most nodes one simulation added (one at most)
    }

    private static Tally tally(List<List<IsMcts.SimTrace>> searches) {
        Tally t = new Tally();
        for (List<IsMcts.SimTrace> sims : searches) {
            int b = 0, o = 0, c = 0;
            double sum = 0;
            java.util.Set<String> keysHere = new java.util.HashSet<>();
            for (IsMcts.SimTrace s : sims) {
                t.maxAdded = Math.max(t.maxAdded, s.nodesAdded());
                int at = seat1AfterBolt(s);
                if (at < 0) {
                    continue;
                }
                b++;
                boolean pierce = s.actions().get(at).contains("cast_spell");
                if (s.offered().get(at) > 1) {
                    o++;
                }
                if (pierce) {
                    c++;
                }
                double want = pierce ? 0.5 : 1.0;
                if (Math.abs(s.value() - want) > 1e-9) {
                    t.wrongValue++;
                }
                sum += s.value();
                keysHere.add(s.nodeKeys().get(at));
                t.seat1Keys.merge(s.nodeKeys().get(at).substring(0, Math.min(14, s.nodeKeys().get(at).length()))
                    + " offered " + s.offered().get(at), 1, Integer::sum);
            }
            t.maxKeysPerSearch = Math.max(t.maxKeysPerSearch, keysHere.size());
            if (b > 0) {
                t.shares.add(o / (double) b);
                t.means.add(sum / b);
                t.exact.add(1 - 0.5 * c / b);
            }
            t.bolt += b;
            t.offered += o;
            t.countered += c;
            t.sum += sum;
        }
        return t;
    }

    /**
     * The index of seat 1's decision right after Bolt targeted seat 1 (cast at the root, target step by seat 0), or -1.
     * Bolt's target at seat 1 is the target action whose simulations can reach value 1.
     */
    private static int seat1AfterBolt(IsMcts.SimTrace s) {
        if (s.actions().isEmpty() || !s.actions().get(0).contains("cast_spell")) {
            return -1;
        }
        for (int i = 1; i < s.nodeKeys().size(); i++) {
            if (s.nodeKeys().get(i).startsWith("1|")) {
                return TARGET_SEAT1.contains(s.actions().get(i - 1)) || i == 1 ? i : -1;
            }
        }
        return -1;
    }

    /** Target actions found to be "seat 1" (the target step whose simulations reach value 1). */
    private static final java.util.Set<String> TARGET_SEAT1 = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void learnTargets(List<List<IsMcts.SimTrace>> searches) {
        for (List<IsMcts.SimTrace> sims : searches) {
            for (IsMcts.SimTrace s : sims) {
                if (s.value() > 0.99 && s.actions().size() > 1 && s.actions().get(0).contains("cast_spell")) {
                    TARGET_SEAT1.add(s.actions().get(1));
                }
            }
        }
    }

    private static double mean(List<Double> x) {
        return x.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
    }

    private static double sd(List<Double> x) {
        double m = mean(x);
        return Math.sqrt(x.stream().mapToDouble(v -> (v - m) * (v - m)).sum() / Math.max(1, x.size() - 1));
    }

    @Test
    void lazyHandMatchesTheExactHoldProbabilityAndBacksUpOnTheSharedNode() throws Exception {
        int seeds = Integer.getInteger("magicdosa.test.toySeeds", 12);
        int perCandidate = Integer.getInteger("magicdosa.test.toyPerCandidate", 60);
        Map<String, List<List<IsMcts.SimTrace>>> runs = new LinkedHashMap<>();
        for (String mode : List.of("lazy", "nocollapse")) {
            List<List<IsMcts.SimTrace>> list = new ArrayList<>();
            for (int i = 0; i < seeds; i++) {
                list.add(firstSearch(i, true, mode.equals("lazy"), perCandidate));
            }
            runs.put(mode, list);
        }
        runs.values().forEach(LazyHandToyTest::learnTargets);
        System.out.println("toy: target actions at seat 1: " + TARGET_SEAT1.size());
        Map<String, Tally> tallies = new LinkedHashMap<>();
        runs.forEach((m, r) -> tallies.put(m, tally(r)));
        tallies.forEach((m, t) -> System.out.printf(
            "toy %-10s: Bolt-at-seat-1 sims %d, Pierce offered %.4f (exact %.4f; per search mean %.4f sd %.4f), countered %.4f,"
                + " arm mean %.4f (per search mean %.4f sd %.4f), exact given the node's counter share %.4f, wrong values %d,"
                + " seat 1 keys %s%n",
            m, t.bolt, t.offered / (double) t.bolt, P_HOLD, mean(t.shares), sd(t.shares), t.countered / (double) t.bolt,
            t.sum / t.bolt, mean(t.means), sd(t.means), mean(t.exact), t.wrongValue, t.seat1Keys));
        // an example of each kind from the lazy run: where the value went
        int shown = 0;
        for (IsMcts.SimTrace s : runs.get("lazy").get(0)) {
            int at = seat1AfterBolt(s);
            if (at >= 0 && shown < 4) {
                System.out.printf("toy example: keys %s actions %s offered %s value %.2f%n", s.nodeKeys(), s.actions(),
                    s.offered(), s.value());
                shown++;
            }
        }

        Tally lazy = tallies.get("lazy");
        Tally eager = tallies.get("nocollapse");
        assertTrue(lazy.bolt > Integer.getInteger("magicdosa.test.toyMinSims", 100) && eager.bolt > Integer.getInteger("magicdosa.test.toyMinSims", 100), lazy.bolt + " / " + eager.bolt);
        assertEquals(0, lazy.wrongValue, "lazy: a value differs from the exact one for its path");
        assertEquals(0, eager.wrongValue, "no collapse: a value differs from the exact one for its path");
        // the hold probability: lazy within a stratification rounding of exact, no collapse binomial around it
        double sl = lazy.offered / (double) lazy.bolt;
        double se = eager.offered / (double) eager.bolt;
        assertEquals(P_HOLD, sl, 0.05, "lazy offered share");
        assertEquals(P_HOLD, se, 4 * Math.sqrt(P_HOLD * (1 - P_HOLD) / eager.bolt) + 0.02, "no-collapse offered share");
        // one node of seat 1 for both (offered or not): its key does not depend on the hand
        assertEquals(1, lazy.maxKeysPerSearch, "seat 1's node after Bolt: " + lazy.seat1Keys);
        assertEquals(1, eager.maxKeysPerSearch, "seat 1's node after Bolt: " + eager.seat1Keys);
        assertTrue(lazy.maxAdded <= 1 && eager.maxAdded <= 1, "a simulation added " + Math.max(lazy.maxAdded, eager.maxAdded) + " nodes");
    }
}
