package magicdosa.agent.search;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The other seat's hidden hand drawn by learned per-name odds in place of uniformly (docs/hand-belief.md, switch
 * {@code magicdosa.search.handBelief}, default off; design 학습·평가 "Belief 모델"). A hand of {@code h} cards from the
 * unseen pool has probability proportional to its uniform (hypergeometric) probability times one weight per copy held
 * of each name. The weights are fitted once per search so that P(at least one copy in hand) is the hand head's for every
 * name; hand size, copies left and cards already seen hold by construction. Pure arithmetic: it sees pool counts and
 * the head's probabilities, never a card of the real hand.
 */
public final class HandBelief {
    /** The head's probabilities are kept this far from 0 and 1: no name is ever ruled in or out by the head alone. */
    static final double CLAMP = 1e-3;
    /** Share of deals still drawn uniformly, so one mistake or bluff cannot rule a card out (design: mixed with uniform). */
    public static volatile double UNIFORM = Double.parseDouble(System.getProperty("magicdosa.search.handBeliefUniform", "0.2"));
    private static final int ITERATIONS = 400;
    private static final double TOLERANCE = 1e-7;

    private final Map<String, Double> weights;
    /** Mean over the pool's copies of log weight (the gauge): a name the head does not know gets the average, 1. */
    private final double shift;
    private final double residual;
    private final double uniform;

    private HandBelief(Map<String, Double> weights, double shift, double residual, double uniform) {
        this.weights = weights;
        this.shift = shift;
        this.residual = residual;
        this.uniform = uniform;
    }

    /** Copies per name and P(a copy of the name is in the hidden hand). */
    public record Target(String name, int copies, double p) {
    }

    /**
     * The belief over a hidden hand of {@code hidden} cards from the pool {@code targets} lists. The head's P are
     * judged name by name and need not fit one hand size: the fit moves them all by one common amount of log-odds
     * ({@link #shift()}) until they do. {@code uniform}: the share of deals drawn uniformly all the same.
     */
    public static HandBelief fit(List<Target> targets, int hidden, double uniform) {
        if (!(uniform >= 0 && uniform <= 1)) {
            throw new IllegalArgumentException("uniform share " + uniform + " outside [0, 1]");
        }
        int n = targets.size();
        int[] copies = new int[n];
        double[] goal = new double[n];
        int pool = 0;
        for (int i = 0; i < n; i++) {
            Target t = targets.get(i);
            if (t.copies() <= 0 || !(t.p() >= 0 && t.p() <= 1)) {
                throw new IllegalArgumentException("bad target " + t);
            }
            copies[i] = t.copies();
            pool += t.copies();
            goal[i] = logit(Math.min(1 - CLAMP, Math.max(CLAMP, t.p())));
        }
        double[] lw = new double[n];
        double shift = 0;
        double residual = 0;
        if (hidden > 0 && hidden < pool) {
            for (int it = 0; it < ITERATIONS; it++) {
                double[] any = any(copies, exp(lw), hidden);
                // one common shift of the log-odds is free: hand size fixes it
                double sum = 0;
                int free = 0;
                for (int i = 0; i < n; i++) {
                    if (pool - copies[i] >= hidden) { // else the name is in every hand
                        sum += goal[i] - logit(any[i]);
                        free++;
                    }
                }
                if (free == 0) {
                    break;
                }
                shift = sum / free;
                residual = 0;
                for (int i = 0; i < n; i++) {
                    if (pool - copies[i] < hidden) {
                        continue;
                    }
                    double d = goal[i] - shift - logit(any[i]);
                    residual = Math.max(residual, Math.abs(sigmoid(goal[i] - shift) - any[i]));
                    lw[i] += d / elasticity(copies[i], any[i]);
                }
                double mean = 0;
                for (int i = 0; i < n; i++) {
                    mean += lw[i] * copies[i] / pool;
                }
                for (int i = 0; i < n; i++) {
                    lw[i] = Math.max(-30, Math.min(30, lw[i] - mean));
                }
                if (residual < TOLERANCE) {
                    break;
                }
            }
        }
        Map<String, Double> w = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            w.put(targets.get(i).name(), Math.exp(lw[i]));
        }
        return new HandBelief(w, shift, residual, uniform);
    }

    /** d log-odds(at least one of r) / d log w of independent copies: 1 for one copy, up to r for likely ones. */
    private static double elasticity(int r, double any) {
        if (r <= 1) {
            return 1;
        }
        double q = Math.pow(1 - any, 1.0 / r); // P(one copy absent)
        double x = 1 / q - 1;
        return Math.max(1, r * x * Math.pow(1 + x, r - 1) / (Math.pow(1 + x, r) - 1));
    }

    /** The weight of one copy of {@code name} (1: as the uniform deal). */
    public double weight(String name) {
        return weights.getOrDefault(name, 1.0);
    }

    /** The log-odds by which the head's P together were too many for the hand size (positive) or too few. */
    public double shift() {
        return shift;
    }

    /** The largest |fitted - shifted target| over the names: the fit's error. */
    public double residual() {
        return residual;
    }

    public double uniform() {
        return uniform;
    }

    /**
     * Orders {@code pool} so that its first {@code h} cards are the hand, the rest the library, both in random order.
     * With probability {@link #uniform()} a uniform deal. Deterministic in {@code rng} and the pool's order.
     */
    public <C> List<C> deal(List<C> pool, int h, Function<C, String> name, SplittableRandom rng) {
        boolean uniformDeal = rng.nextDouble() < uniform;
        List<C> cards = new ArrayList<>(pool);
        shuffle(cards, 0, cards.size(), rng);
        if (uniformDeal || h <= 0 || h >= cards.size()) {
            return cards;
        }
        Map<String, List<C>> byName = new TreeMap<>();
        for (C c : cards) {
            byName.computeIfAbsent(name.apply(c), k -> new ArrayList<>()).add(c);
        }
        int n = byName.size();
        int[] copies = new int[n];
        double[] w = new double[n];
        int i = 0;
        for (Map.Entry<String, List<C>> e : byName.entrySet()) {
            copies[i] = e.getValue().size();
            w[i++] = weight(e.getKey());
        }
        int[] held = sample(copies, w, h, rng);
        List<C> out = new ArrayList<>(cards.size());
        List<C> rest = new ArrayList<>();
        i = 0;
        for (List<C> of : byName.values()) { // a name's copies are already in random order
            out.addAll(of.subList(0, held[i]));
            rest.addAll(of.subList(held[i++], of.size()));
        }
        shuffle(out, 0, h, rng);
        shuffle(rest, 0, rest.size(), rng);
        out.addAll(rest);
        return out;
    }

    /** Copies held per name of a hand of {@code h}: P proportional to the product of C(copies, k) w^k. */
    static int[] sample(int[] copies, double[] w, int h, SplittableRandom rng) {
        double[][] suffix = suffixes(copies, w, h);
        int[] out = new int[copies.length];
        int left = h;
        for (int i = 0; i < copies.length; i++) {
            double total = suffix[i][left];
            double u = rng.nextDouble() * total;
            int k = 0;
            double c = 0;
            int last = -1;
            for (; k <= Math.min(copies[i], left); k++) {
                double p = term(copies[i], k, w[i]) * suffix[i + 1][left - k];
                if (p > 0) {
                    last = k;
                    c += p;
                    if (u < c) {
                        break;
                    }
                }
            }
            if (last < 0) {
                throw new IllegalStateException("no hand of " + h + " from " + Arrays.toString(copies));
            }
            out[i] = Math.min(k, last);
            left -= out[i];
        }
        return out;
    }

    /** P(at least one copy in a hand of {@code h}) per name. */
    static double[] any(int[] copies, double[] w, int h) {
        double[][] suffix = suffixes(copies, w, h);
        double[] prefix = new double[h + 1];
        prefix[0] = 1;
        double total = suffix[0][h];
        double[] out = new double[copies.length];
        for (int i = 0; i < copies.length; i++) {
            double none = 0;
            for (int a = 0; a <= h; a++) {
                none += prefix[a] * suffix[i + 1][h - a];
            }
            out[i] = 1 - none / total;
            double[] next = new double[h + 1];
            for (int a = 0; a <= h; a++) {
                for (int k = 0; k <= Math.min(copies[i], h - a); k++) {
                    next[a + k] += prefix[a] * term(copies[i], k, w[i]);
                }
            }
            prefix = next;
        }
        return out;
    }

    /**
     * Log probability of holding exactly {@code held} copies per name under this belief, the uniform share included
     * (measurement: docs/hand-belief.md).
     */
    public double logProbability(Map<String, Integer> pool, Map<String, Integer> held) {
        int n = pool.size();
        int[] copies = new int[n];
        int[] k = new int[n];
        double[] w = new double[n];
        double[] one = new double[n];
        Arrays.fill(one, 1);
        int i = 0;
        int h = 0;
        for (Map.Entry<String, Integer> e : new TreeMap<>(pool).entrySet()) {
            copies[i] = e.getValue();
            w[i] = weight(e.getKey());
            k[i] = held.getOrDefault(e.getKey(), 0);
            h += k[i++];
        }
        double p = (1 - uniform) * Math.exp(logHand(copies, w, k, h)) + uniform * Math.exp(logHand(copies, one, k, h));
        return Math.log(p);
    }

    private static double logHand(int[] copies, double[] w, int[] k, int h) {
        double s = -Math.log(suffixes(copies, w, h)[0][h]);
        for (int i = 0; i < copies.length; i++) {
            s += Math.log(term(copies[i], k[i], w[i]));
        }
        return s;
    }

    /** suffix[i][a]: the weight of all ways to hold a cards of the names from i on. */
    private static double[][] suffixes(int[] copies, double[] w, int h) {
        int n = copies.length;
        double[][] s = new double[n + 1][h + 1];
        s[n][0] = 1;
        for (int i = n - 1; i >= 0; i--) {
            for (int a = 0; a <= h; a++) {
                for (int k = 0; k <= Math.min(copies[i], a); k++) {
                    s[i][a] += term(copies[i], k, w[i]) * s[i + 1][a - k];
                }
            }
        }
        return s;
    }

    /** C(r, k) w^k. */
    private static double term(int r, int k, double w) {
        double t = 1;
        for (int j = 1; j <= k; j++) {
            t *= (double) (r - k + j) / j * w;
        }
        return k > r ? 0 : t;
    }

    private static <C> void shuffle(List<C> a, int from, int to, SplittableRandom rng) {
        for (int i = to - 1; i > from; i--) {
            int j = from + rng.nextInt(i - from + 1);
            C t = a.get(i);
            a.set(i, a.get(j));
            a.set(j, t);
        }
    }

    private static double[] exp(double[] a) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = Math.exp(a[i]);
        }
        return out;
    }

    private static double logit(double p) {
        double q = Math.min(1 - 1e-12, Math.max(1e-12, p));
        return Math.log(q / (1 - q));
    }

    private static double sigmoid(double x) {
        return 1 / (1 + Math.exp(-x));
    }
}
