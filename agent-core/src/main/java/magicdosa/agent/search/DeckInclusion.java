package magicdosa.agent.search;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * The opponent's 60 in games 2 and 3 as inclusion probabilities (expected copies per card name), and integer 60s drawn
 * from them (docs/deck-inclusion.md). The shadow samples one 60 from the 75 at the game start and keeps it; with
 * {@link #SEARCH_RESAMPLE} every search deal draws the unseen part of the 60 anew from these probabilities, so a card the
 * shadow's sample left in the sideboard comes up in some simulations, as the encoder's 75-card hand prior already assumes.
 *
 * <p>Inclusion here is per card name: the expected copies of the name in the 60 ({@code e}, 0 to the copies owned). A copy
 * the observation has shown in this game (on the battlefield, in a graveyard, known in the hand, ...) is in the 60 for
 * certain; the unseen copies share what is left. Without a {@link Source} the unseen copies are equally likely (the 60
 * minus the shown copies drawn uniformly from the 75 minus the shown copies); a sideboarding model can later give
 * per-name values through {@link #SOURCE} (not connected yet).
 */
public final class DeckInclusion {
    private DeckInclusion() {}

    /** Search deals redraw the other seat's unseen 60 in games 2 and 3. Off by default. */
    public static volatile boolean SEARCH_RESAMPLE = Boolean.getBoolean("magicdosa.search.deckResample");

    /**
     * Per-name expected copies in the 60 for a seat's 75 ({@code owned}: copies owned per oracle ID, main and sideboard),
     * before anything of this game is seen; the values should sum to {@code deckSize}. Null for no opinion (uniform).
     */
    public interface Source {
        Map<String, Double> expected(Map<String, Integer> owned, int deckSize);
    }

    /** Where per-name values come from; null: uniform (the only one in use, 12-18). */
    public static volatile Source SOURCE = null;

    /**
     * The expected copies per name in the 60: the shown copies {@code shown} for certain, the {@code deckSize - shown}
     * other places shared among the unseen copies ({@code owned - shown}) by {@link #unseenProbabilities}.
     */
    public static Map<String, Double> expected(Map<String, Integer> owned, Map<String, Integer> shown, int deckSize,
                                               Source source) {
        List<String> names = new ArrayList<>();
        List<Integer> unseen = new ArrayList<>();
        int shownTotal = 0;
        for (Map.Entry<String, Integer> e : owned.entrySet()) {
            int s = Math.min(e.getValue(), shown.getOrDefault(e.getKey(), 0));
            shownTotal += s;
            for (int i = s; i < e.getValue(); i++) {
                names.add(e.getKey());
            }
        }
        double[] p = unseenProbabilities(names, owned, shown, deckSize - shownTotal, source);
        Map<String, Double> out = new TreeMap<>();
        owned.forEach((k, v) -> out.put(k, (double) Math.min(v, shown.getOrDefault(k, 0))));
        for (int i = 0; i < names.size(); i++) {
            out.merge(names.get(i), p[i], Double::sum);
        }
        return out;
    }

    /**
     * Per unseen copy ({@code copies}: one oracle ID per copy) the probability that it is in the 60, summing to
     * {@code places} (each at most 1). A source's per-name value {@code e} gives each unseen copy of the name
     * {@code (e - shown) / unseen}, then all are scaled together to fill the places; uniform without a source.
     */
    static double[] unseenProbabilities(List<String> copies, Map<String, Integer> owned, Map<String, Integer> shown,
                                        int places, Source source) {
        int n = copies.size();
        double[] p = new double[n];
        if (n == 0 || places <= 0) {
            return p;
        }
        if (places >= n) {
            Arrays.fill(p, 1);
            return p;
        }
        Map<String, Double> e = source == null ? null : source.expected(owned, places + shownTotal(owned, shown));
        if (e == null) {
            Arrays.fill(p, (double) places / n);
            return p;
        }
        Map<String, Integer> unseenOf = new TreeMap<>();
        copies.forEach(c -> unseenOf.merge(c, 1, Integer::sum));
        for (int i = 0; i < n; i++) {
            String k = copies.get(i);
            double left = e.getOrDefault(k, 0.0) - Math.min(owned.getOrDefault(k, 0), shown.getOrDefault(k, 0));
            p[i] = Math.max(0, Math.min(1, left / unseenOf.get(k)));
        }
        return fill(p, places);
    }

    private static int shownTotal(Map<String, Integer> owned, Map<String, Integer> shown) {
        int t = 0;
        for (Map.Entry<String, Integer> e : owned.entrySet()) {
            t += Math.min(e.getValue(), shown.getOrDefault(e.getKey(), 0));
        }
        return t;
    }

    /**
     * Scales {@code p} so that {@code sum min(1, s p_i) = places} (a copy at 1 stays there); when the positive values
     * cannot fill the places, they all go to 1 and the zeros share the rest equally.
     */
    static double[] fill(double[] p, int places) {
        int n = p.length;
        int positive = 0;
        for (double x : p) {
            positive += x > 0 ? 1 : 0;
        }
        double[] out = new double[n];
        if (positive <= places) {
            double rest = n == positive ? 0 : (double) (places - positive) / (n - positive);
            for (int i = 0; i < n; i++) {
                out[i] = p[i] > 0 ? 1 : rest;
            }
            return out;
        }
        double lo = 0;
        double hi = 1;
        while (sumClamped(p, hi) < places) {
            hi *= 2;
        }
        for (int it = 0; it < 100; it++) {
            double mid = (lo + hi) / 2;
            if (sumClamped(p, mid) < places) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        for (int i = 0; i < n; i++) {
            out[i] = Math.min(1, hi * p[i]);
        }
        return out;
    }

    private static double sumClamped(double[] p, double s) {
        double t = 0;
        for (double x : p) {
            t += Math.min(1, s * x);
        }
        return t;
    }

    /**
     * Draws exactly {@code places} of the copies, copy {@code i} with probability {@code p[i]} (the values sum to
     * {@code places}, each at most 1): systematic sampling over a random order of the copies, which keeps every copy's
     * inclusion probability and the size exact. Returns whether each copy is in.
     */
    static boolean[] draw(double[] p, int places, SplittableRandom rng) {
        int n = p.length;
        boolean[] in = new boolean[n];
        if (places <= 0) {
            return in;
        }
        if (places >= n) {
            Arrays.fill(in, true);
            return in;
        }
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        for (int i = n - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            int t = order[i];
            order[i] = order[j];
            order[j] = t;
        }
        double u = rng.nextDouble();
        double cum = 0;
        int taken = 0;
        for (int k = 0; k < n && taken < places; k++) {
            double next = cum + p[order[k]];
            // the copy holds the points u + j (j = 0, 1, ...) that fall in [cum, next)
            if (Math.floor(next - u) > Math.floor(cum - u) || k == n - (places - taken) ) {
                in[order[k]] = true;
                taken++;
            }
            cum = next;
        }
        return in;
    }

    /**
     * The unseen 60 drawn anew: {@code names} are the candidates (the unseen cards now in the 60, then the sideboard
     * cards that may come in), {@code shown} the copies certainly in the 60; returns which candidates are in, exactly
     * {@code places} of them.
     */
    public static boolean[] redraw(List<String> names, Map<String, Integer> shown, int places, SplittableRandom rng) {
        Map<String, Integer> owned = new TreeMap<>(shown);
        names.forEach(k -> owned.merge(k, 1, Integer::sum));
        double[] p = unseenProbabilities(names, owned, shown, places, SOURCE);
        return draw(p, places, rng);
    }
}
