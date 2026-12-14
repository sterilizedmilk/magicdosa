package magicdosa.agent.search;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.Predicate;

/**
 * Lazy determinization of the other seat's hand inside the search tree (docs/search-lazy-hand.md, prototype behind
 * {@code -Dmagicdosa.search.lazyHand=true}, default off). The copy holds real cards, dealt as {@code ForgeSearchGame.deal}
 * deals them; the ledger marks which hand cards are still undetermined filler, and at each in-tree priority of the other
 * seat the cards it could use now are decided with exact hypergeometric probability ({@link #collapse}).
 *
 * <p>The rule that keeps every simulation a sample of the right distribution: a card is only re-decided while nothing
 * has read it. The ledger fixes the whole hand at the first event that may have read it.
 */
public final class LazyHand {
    /** The prototype's switch (default off: main's search). */
    public static volatile boolean ON = Boolean.getBoolean("magicdosa.search.lazyHand");
    /**
     * Measurement (open decision D4): with the switch on, false keeps the other seat's public node keys but never
     * collapses (eager deals, plain SO-ISMCTS keys), to tell which part carries a difference.
     */
    public static volatile boolean COLLAPSE = Boolean.parseBoolean(System.getProperty("magicdosa.search.lazyHand.collapse", "true"));
    /** Stratified draws at a collapse point (false: an independent uniform u per collapse; measurement). */
    public static volatile boolean STRATIFY = Boolean.parseBoolean(System.getProperty("magicdosa.search.lazyHand.stratify", "true"));

    private static final double GOLDEN = 0.6180339887498949;

    private LazyHand() {
    }

    /** One simulation's ledger of the other seat's hand. */
    public static final class Ledger {
        /** The whole hand is determined for the rest of the simulation (something may have read it). */
        public boolean fixed;
        /**
         * Names the undetermined slots cannot hold: every usable-now name of an earlier collapse (k = 0: none held;
         * k > 0: its held copies are in {@link #decided}, so the other slots hold none).
         */
        public final Set<String> excluded = new HashSet<>();
        /**
         * Forge card numbers of hand cards decided individually (12-13): the usable cards a collapse put in the hand (their
         * names' counts are then known: the names go to {@link #excluded} for the other slots) and cards the hand gained
         * since (a draw, uniform from the library as dealt). The other hidden slots stay undetermined.
         */
        public final Set<Integer> decided = new HashSet<>();
        /** Forge card numbers of the hand at the last collapse (null before the first): a card not among them was added. */
        public Set<Integer> handAtLastCollapse;
        /** Collapses done in this simulation (part of a collapse point's key). */
        public int collapses;

        public void fix() {
            fixed = true;
        }
    }

    /** log C(n, k). */
    static double logChoose(int n, int k) {
        if (k < 0 || k > n) {
            return Double.NEGATIVE_INFINITY;
        }
        double s = 0;
        for (int i = 1; i <= k; i++) {
            s += Math.log(n - k + i) - Math.log(i);
        }
        return s;
    }

    /**
     * The hypergeometric distribution of the number of "special" cards in a hand of {@code h} drawn without replacement
     * from {@code n} cards of which {@code s} are special: index k holds P(k), k = 0..min(h, s).
     */
    public static double[] hypergeometric(int n, int s, int h) {
        if (n < 0 || s < 0 || h < 0 || s > n || h > n) {
            throw new IllegalArgumentException("hypergeometric(" + n + ", " + s + ", " + h + ")");
        }
        int kmax = Math.min(h, s);
        double[] p = new double[kmax + 1];
        double total = logChoose(n, h);
        double sum = 0;
        for (int k = 0; k <= kmax; k++) {
            double lp = logChoose(s, k) + logChoose(n - s, h - k) - total;
            p[k] = lp == Double.NEGATIVE_INFINITY ? 0 : Math.exp(lp);
            sum += p[k];
        }
        for (int k = 0; k <= kmax; k++) {
            p[k] /= sum; // rounding only
        }
        return p;
    }

    /** P(at least one special card) of {@link #hypergeometric}. */
    public static double atLeastOne(int n, int s, int h) {
        return 1 - hypergeometric(n, s, h)[0];
    }

    /** The k whose CDF interval holds {@code u} in [0, 1). */
    public static int inverse(double[] p, double u) {
        double c = 0;
        for (int k = 0; k < p.length; k++) {
            c += p[k];
            if (u < c) {
                return k;
            }
        }
        for (int k = p.length - 1; k >= 0; k--) {
            if (p[k] > 0) {
                return k; // u at the top edge (rounding)
            }
        }
        return 0;
    }

    /**
     * The j-th draw of a collapse point: a low-discrepancy sequence (golden-ratio rotation) started at an offset hashed
     * from the search's salt and the point, so the strata of k come in near their exact proportions over the point's
     * visits. The salt (12-13 fix) makes the offset random per search (randomized quasi-Monte Carlo): every draw is then
     * uniform on its own, so each collapse is exact in law. Hashed from the point alone, every search meeting a point got
     * the same sequence, and its rounding error (a stratum over-drawn in 17 visits) repeated in every search.
     */
    public static double stratified(long salt, String point, long j) {
        long h = ForgeSearchGameKeys.mix(ForgeSearchGameKeys.mix(salt) ^ (point.hashCode() * 0x9E3779B97F4A7C15L + 0x632BE59BD9B4E019L));
        double offset = (h >>> 11) * 0x1.0p-53;
        double u = offset + j * GOLDEN;
        return u - Math.floor(u);
    }

    /** What a collapse decided: the cards that go to the hand slots, the k drawn and P(k = 0). */
    public record Decision<C>(List<C> hand, int k, double pNone, int special) {
    }

    /**
     * Decides the undetermined hand slots: {@code hand} (h cards now in them) and {@code library} (the unseen library cards
     * that may come to the hand) form the pool; {@code special} names the cards the seat could use now (S_new). The
     * number k of special cards is drawn by inverting the hypergeometric CDF at {@code u}; which special and which other
     * cards are chosen uniformly with {@code rng}. Returns the h cards the slots should hold (a sample of the pool
     * conditioned on the drawn k), whatever the order.
     */
    public static <C> Decision<C> collapse(List<C> hand, List<C> library, Predicate<C> special, double u,
                                           SplittableRandom rng) {
        List<C> pool = new ArrayList<>(hand);
        pool.addAll(library);
        List<C> sp = new ArrayList<>();
        List<C> other = new ArrayList<>();
        for (C c : pool) {
            (special.test(c) ? sp : other).add(c);
        }
        int h = hand.size();
        double[] p = hypergeometric(pool.size(), sp.size(), h);
        int k = inverse(p, u);
        List<C> out = new ArrayList<>(h);
        out.addAll(pick(sp, k, rng));
        out.addAll(pick(other, h - k, rng));
        return new Decision<>(out, k, p[0], sp.size());
    }

    /** {@code n} distinct elements of {@code from}, uniformly (a partial Fisher-Yates on a copy). */
    static <C> List<C> pick(List<C> from, int n, SplittableRandom rng) {
        List<C> a = new ArrayList<>(from);
        if (n > a.size()) {
            throw new IllegalStateException("cannot pick " + n + " of " + a.size());
        }
        for (int i = 0; i < n; i++) {
            int j = i + rng.nextInt(a.size() - i);
            C t = a.get(i);
            a.set(i, a.get(j));
            a.set(j, t);
        }
        return new ArrayList<>(a.subList(0, n));
    }

    /** Small helpers shared with the game binding. */
    static final class ForgeSearchGameKeys {
        private ForgeSearchGameKeys() {
        }

        static long mix(long z) {
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }
    }
}
