package magicdosa.adapter.forge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Exact "can these sources still pay this cost" check for mana payment A′ (2026-12-01 directive; docs/mana-payment.md).
 * A pure model, without Forge objects: a cost is a list of {@link Need}s (one per mana symbol), the sources are kinds
 * with a count and the ways one of them can be used ({@link Option}). The search pays the most restrictive symbol first
 * and tries every kind of unit that pays it (identical sources are one branch), so it is complete for the symbol types
 * the decks use: coloured, hybrid, generic, colourless ({C}), Phyrexian (colour or 2 life) and 2/colour (colour or two
 * generic). Snow and leftover X are not modelled (the adapter treats them as generic and X as 0).
 *
 * <p>Colour bits follow Forge's ManaAtom: W 1, U 2, B 4, R 8, G 16, C 32.
 */
public final class ManaSolver {
    public static final int W = 1, U = 2, B = 4, R = 8, G = 16, C = 32, ANY = 63;

    /** One mana symbol to pay: the colours that pay it; Phyrexian also with 2 life; 2/colour also with two generic. */
    public record Need(int colors, boolean phyrexian, boolean or2Generic, int release) implements Comparable<Need> {
        public Need(int colors, boolean phyrexian, boolean or2Generic) {
            this(colors, phyrexian, or2Generic, 0);
        }

        public static Need generic() {
            return new Need(ANY, false, false);
        }

        /** Not a symbol: once reached, a filter's {@code amount} units of {@code colors} float (its own cost is paid). */
        static Need release(int colors, int amount) {
            return new Need(colors, false, false, amount);
        }

        /** Most restrictive first: fewest paying colours, then the ones without an alternative payment. */
        @Override
        public int compareTo(Need o) {
            int a = Integer.bitCount(colors) + (phyrexian || or2Generic ? 6 : 0);
            int b = Integer.bitCount(o.colors) + (o.phyrexian || o.or2Generic ? 6 : 0);
            if (a != b) {
                return Integer.compare(a, b);
            }
            int k = Integer.compare(colors, o.colors);
            if (k != 0) {
                return k;
            }
            return Boolean.compare(phyrexian, o.phyrexian) != 0 ? Boolean.compare(phyrexian, o.phyrexian)
                : Boolean.compare(or2Generic, o.or2Generic);
        }
    }

    /**
     * One way to use a source: it adds {@code amount} mana, each unit one of {@code colors} (a fixed single colour, a
     * choice of colours, any colour), and costs {@code life} life. Units not spent float (they may pay other symbols).
     * {@code input}: mana the source itself costs (a filter: Mystic Gate's {W/U}), paid from the other sources.
     */
    public record Option(int colors, int amount, int life, List<Need> input) {
        public Option(int colors, int amount, int life) {
            this(colors, amount, life, List.of());
        }
    }

    /** {@code count} interchangeable sources, each used at most once, by one of its options. */
    public record Kind(List<Option> options, int count) {}

    private final List<Kind> kinds;
    private final Set<String> failed = new HashSet<>();
    private int steps;
    /** Search steps over all calls of this solver (a measure; the search is small for real boards). */
    public int steps() {
        return steps;
    }

    private ManaSolver(List<Kind> kinds) {
        this.kinds = kinds;
    }

    /**
     * Whether {@code needs} can be paid with the {@code pool} units (colour masks, one unit each: a pool unit has one
     * colour, so one bit), the sources and at most {@code life} life.
     */
    public static boolean payable(List<Need> needs, List<Integer> pool, List<Kind> sources, int life) {
        return new ManaSolver(merged(sources)).solve(needs, pool, life);
    }

    /** As {@link #payable}, reusing this solver's memo (the same sources); for repeated checks on one board. */
    public static ManaSolver of(List<Kind> sources) {
        return new ManaSolver(merged(sources));
    }

    public boolean solve(List<Need> needs, List<Integer> pool, int life) {
        int[] counts = new int[kinds.size()];
        for (int i = 0; i < counts.length; i++) {
            counts[i] = kinds.get(i).count();
        }
        List<Need> sorted = phased(needs);
        int[] free = new int[64];
        for (int m : pool) {
            free[m & ANY]++;
        }
        return dfs(sorted, counts, free, life);
    }

    /** Kinds with the same options are one kind (the search does not tell them apart). */
    private static List<Kind> merged(List<Kind> sources) {
        Map<List<Option>, Integer> by = new LinkedHashMap<>();
        for (Kind k : sources) {
            if (k.count() > 0 && !k.options().isEmpty()) {
                by.merge(List.copyOf(k.options()), k.count(), Integer::sum);
            }
        }
        List<Kind> out = new ArrayList<>();
        by.forEach((o, n) -> out.add(new Kind(o, n)));
        return out;
    }

    private boolean dfs(List<Need> needs, int[] counts, int[] free, int life) {
        steps++;
        if (needs.isEmpty()) {
            return true;
        }
        Need head = needs.get(0);
        if (head.release() > 0) {
            // a filter's own cost is paid: what it makes floats now
            List<Need> rest = phased(needs.subList(1, needs.size()));
            free[head.colors() & ANY] += head.release();
            boolean ok = dfs(rest, counts, free, life);
            free[head.colors() & ANY] -= head.release();
            return ok;
        }
        // not enough mana and life left for the symbols at all: stop early
        int units = 0;
        for (int f : free) {
            units += f;
        }
        int symbols = 0;
        for (Need x : needs) {
            if (x.release() > 0) {
                units += x.release();
            } else {
                symbols++;
            }
        }
        for (int i = 0; i < counts.length; i++) {
            int most = 0;
            for (Option o : kinds.get(i).options()) {
                most = Math.max(most, o.amount() - o.input().size());
            }
            units += counts[i] * most;
        }
        int lifeSymbols = 0;
        for (Need n : needs) {
            if (n.phyrexian()) {
                lifeSymbols++;
            }
        }
        if (units + Math.min(lifeSymbols, life / 2) < symbols) {
            return false;
        }
        String key = key(needs, counts, free, life);
        if (failed.contains(key)) {
            return false;
        }
        Need n = needs.get(0);
        List<Need> rest = needs.subList(1, needs.size());
        // floating units first (no source spent)
        for (int m = 1; m < 64; m++) {
            if (free[m] > 0 && (m & n.colors()) != 0) {
                free[m]--;
                boolean ok = dfs(rest, counts, free, life);
                free[m]++;
                if (ok) {
                    return true;
                }
            }
        }
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] == 0) {
                continue;
            }
            for (Option o : kinds.get(i).options()) {
                if ((o.colors() & n.colors()) == 0 || o.life() > life) {
                    continue;
                }
                counts[i]--;
                boolean ok;
                if (o.input().isEmpty()) {
                    free[o.colors() & ANY] += o.amount() - 1;
                    ok = dfs(rest, counts, free, life - o.life());
                    free[o.colors() & ANY] -= o.amount() - 1;
                } else {
                    // a filter: its own cost is paid first from the other resources, then what it makes floats (one of
                    // it pays this symbol); the release marker keeps that order
                    List<Need> more = phased(o.input());
                    more.add(Need.release(o.colors(), o.amount()));
                    more.addAll(needs);
                    ok = dfs(more, counts, free, life - o.life());
                }
                counts[i]++;
                if (ok) {
                    return true;
                }
            }
        }
        if (n.phyrexian() && life >= 2 && dfs(rest, counts, free, life - 2)) {
            return true;
        }
        if (n.or2Generic()) {
            List<Need> two = new ArrayList<>(List.of(Need.generic(), Need.generic()));
            two.addAll(rest);
            two = phased(two);
            if (dfs(two, counts, free, life)) {
                return true;
            }
        }
        failed.add(key);
        return false;
    }

    /**
     * The needs with each phase sorted most restrictive first; release markers stay where they are and end a phase (what
     * a phase pays must be paid before the units the marker releases float: a filter's own cost, a nested payment).
     */
    public static List<Need> phased(List<Need> needs) {
        List<Need> out = new ArrayList<>(needs.size());
        List<Need> phase = new ArrayList<>();
        for (Need n : needs) {
            if (n.release() > 0) {
                phase.sort(null);
                out.addAll(phase);
                phase.clear();
                out.add(n);
            } else {
                phase.add(n);
            }
        }
        phase.sort(null);
        out.addAll(phase);
        return out;
    }

    /** A marker: {@code amount} units of {@code colors} float from here on. */
    public static Need released(int colors, int amount) {
        return Need.release(colors, amount);
    }

    private static String key(List<Need> needs, int[] counts, int[] free, int life) {
        StringBuilder b = new StringBuilder();
        for (Need n : needs) {
            b.append(n.colors()).append(n.phyrexian() ? 'p' : '.').append(n.or2Generic() ? 'o' : '.').append(n.release()).append(',');
        }
        b.append('|').append(Arrays.toString(counts)).append('|');
        for (int m = 0; m < 64; m++) {
            if (free[m] > 0) {
                b.append(m).append(':').append(free[m]).append(',');
            }
        }
        return b.append('|').append(life).toString();
    }
}
