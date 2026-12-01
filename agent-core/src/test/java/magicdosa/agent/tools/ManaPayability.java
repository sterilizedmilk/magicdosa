package magicdosa.agent.tools;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Prototype of the payability checker for A′ mana payment (user addendum 2026-12-01 "마나 지불 A′: 구현 전 확인(결정 2
 * 근거)"; upstream candidate 24). Engine-neutral and exact for the cost symbols of the four decks: coloured, {C},
 * generic, two-colour hybrid, Phyrexian, X (announced, so generic or coloured symbols by the time mana is paid).
 *
 * <p>Model. Colours are bits W U B R G, {C} is bit 5. A source group holds {@code n} identical sources, each with one or
 * more {@link Opt options} (one ability): the colours each unit may be, units made, and for a filter (Mystic Gate) the
 * symbol it adds to the cost. The remaining cost is a list of {@link Sym symbols} plus a generic count.
 *
 * <p>{@link #payable} answers "can the rest be paid in full" (some choice of option per source, some Phyrexian symbols
 * paid with life within the budget, and a matching of units to the other symbols, leftover units on the generic part).
 * {@link #place} applies one unit of a chosen colour the way Forge does ({@code ManaCostBeingPaid.payMana}: the unpaid
 * symbol of highest {@code getPayPriority}, ties in {@code ManaCostShard} enum order), so a candidate check can be
 * made on the cost Forge actually leaves. {@link #explore} walks every A′ path for one payment and counts dead ends.
 *
 * <p>Test-scope tool only; the A′ implementation (mana-payment-a) is separate.
 */
public final class ManaPayability {
    static final String LETTERS = "WUBRGC";
    static final int ANY = 0b11111;
    static final int C = 1 << 5;

    private ManaPayability() {}

    // --- model ------------------------------------------------------------------------------------------------------

    enum Kind { MONO, COLORLESS, HYBRID, PHYREXIAN }

    /** A cost symbol other than generic: {W} (MONO), {C} (COLORLESS), {G/W} (HYBRID), {B/P} (PHYREXIAN). */
    record Sym(Kind kind, int mask) implements Comparable<Sym> {
        static Sym mono(char c) {
            return new Sym(Kind.MONO, bits(String.valueOf(c)));
        }

        static Sym hybrid(String two) {
            return new Sym(Kind.HYBRID, bits(two));
        }

        static Sym phyrexian(char c) {
            return new Sym(Kind.PHYREXIAN, bits(String.valueOf(c)));
        }

        static Sym colorless() {
            return new Sym(Kind.COLORLESS, C);
        }

        boolean accepts(int colour) {
            return (mask & colour) != 0;
        }

        /** Forge {@code ManaCostBeingPaid.getPayPriority}: mono 10, Phyrexian 8, hybrid and {C} 5 (generic 2). */
        int forgePriority() {
            return switch (kind) {
                case MONO -> 10;
                case PHYREXIAN -> 8;
                case HYBRID, COLORLESS -> 5;
            };
        }

        /** Position in {@code ManaCostShard}'s enum order (EnumMap iteration: the tie break of Forge's pick). */
        int forgeOrder() {
            return switch (kind) {
                case MONO -> Integer.numberOfTrailingZeros(mask);
                case COLORLESS -> 5;
                case HYBRID -> 6 + HYBRID_ORDER.indexOf(maskName(mask));
                case PHYREXIAN -> 40 + Integer.numberOfTrailingZeros(mask);
            };
        }

        @Override
        public int compareTo(Sym o) {
            return Integer.compare(forgeOrder(), o.forgeOrder());
        }

        @Override
        public String toString() {
            return "{" + switch (kind) {
                case MONO, COLORLESS -> maskName(mask);
                case HYBRID -> maskName(mask).charAt(0) + "/" + maskName(mask).charAt(1);
                case PHYREXIAN -> maskName(mask) + "/P";
            } + "}";
        }
    }

    /** ManaCostShard hybrid order, as mask names (letters in WUBRG order). */
    static final List<String> HYBRID_ORDER = List.of("WU", "WB", "UB", "UR", "BR", "BG", "WR", "RG", "WG", "UG");

    /** One way a source makes mana: each of {@code amount} units is one colour of {@code mask}; a filter adds {@code feed}. */
    record Opt(int mask, int amount, int feed, String tag) {
        Opt(int mask, int amount, int feed) {
            this(mask, amount, feed, "");
        }

        Opt(int mask) {
            this(mask, 1, 0, "");
        }

        /** The kind A′ offers: colours, amount, filter, and a tag for sources never merged with plain ones (exceptions). */
        String type() {
            return (tag.isEmpty() ? "" : "!" + tag + ":") + (feed != 0 ? "filter:" : "") + maskName(mask)
                + (amount > 1 ? "x" + amount : "");
        }
    }

    /** {@code n} identical sources. */
    record Src(String label, List<Opt> opts, int n) {
        int union() {
            int m = 0;
            for (Opt o : opts) {
                m |= o.mask();
            }
            return m;
        }

        boolean simple() {
            for (Opt o : opts) {
                if (o.amount() != 1 || o.feed() != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    /** A remaining cost: symbols (sorted in Forge's order) and the generic part. */
    record Cost(List<Sym> syms, int generic) {
        Cost {
            List<Sym> s = new ArrayList<>(syms);
            s.sort(null);
            syms = List.copyOf(s);
        }

        boolean paid() {
            return syms.isEmpty() && generic <= 0;
        }

        Cost add(Sym s) {
            List<Sym> l = new ArrayList<>(syms);
            l.add(s);
            return new Cost(l, generic);
        }

        Cost without(int i) {
            List<Sym> l = new ArrayList<>(syms);
            l.remove(i);
            return new Cost(l, generic);
        }

        int phyrexian() {
            return (int) syms.stream().filter(s -> s.kind() == Kind.PHYREXIAN).count();
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            if (generic > 0) {
                sb.append("{").append(generic).append("}");
            }
            syms.forEach(sb::append);
            return sb.length() == 0 ? "{0}" : sb.toString();
        }
    }

    /** Parses Forge cost notation as the four decks use it ("1 GW GW", "X W" with X already announced, "BP", "C"). */
    static Cost parse(String forge, int x) {
        List<Sym> syms = new ArrayList<>();
        int generic = 0;
        for (String t : forge.trim().split("\\s+")) {
            if (t.isEmpty()) {
                continue;
            }
            if (t.matches("[0-9]+")) {
                generic += Integer.parseInt(t);
            } else if (t.equals("X")) {
                generic += x;
            } else if (t.equals("C")) {
                syms.add(Sym.colorless());
            } else if (t.matches("[WUBRG]")) {
                syms.add(Sym.mono(t.charAt(0)));
            } else if (t.matches("[WUBRG]/?P")) {
                syms.add(Sym.phyrexian(t.charAt(0)));
            } else if (t.matches("[WUBRG]/?[WUBRG]")) {
                syms.add(Sym.hybrid(t.replace("/", "")));
            } else {
                throw new IllegalArgumentException("symbol not modelled: " + t);
            }
        }
        return new Cost(syms, generic);
    }

    // --- exact check ------------------------------------------------------------------------------------------------

    /**
     * Whether the sources left ({@code left[g]} of group g, plus {@code extra} units already made) pay {@code cost} in
     * full, with at most {@code life} life for Phyrexian symbols (2 each).
     */
    static boolean payable(List<Src> srcs, int[] left, List<Integer> extra, Cost cost, int life) {
        if (cost.paid()) {
            return true;
        }
        List<Integer> units = new ArrayList<>(extra);
        List<Integer> complex = new ArrayList<>();
        for (int g = 0; g < srcs.size(); g++) {
            if (left[g] == 0) {
                continue;
            }
            if (srcs.get(g).simple()) {
                // options of one unit each, no filter: a source is one unit of any colour of the union (exact)
                for (int i = 0; i < left[g]; i++) {
                    units.add(srcs.get(g).union());
                }
            } else {
                complex.add(g);
            }
        }
        return withComplex(srcs, left, complex, 0, units, new ArrayList<>(), cost, life);
    }

    /** Units carry the activation that made them above bit 8 (0: none), so a filter never pays its own cost. */
    private static final int OWNER_SHIFT = 8;

    /** Sources whose options differ in amount or filter: how many use each option (or none) is enumerated. */
    private static boolean withComplex(List<Src> srcs, int[] left, List<Integer> complex, int i, List<Integer> units,
                                       List<Sym> feeds, Cost cost, int life) {
        if (i == complex.size()) {
            return withLife(units, feeds, cost, life);
        }
        Src s = srcs.get(complex.get(i));
        return compose(s, 0, left[complex.get(i)], srcs, left, complex, i, units, feeds, cost, life);
    }

    private static boolean compose(Src s, int o, int remaining, List<Src> srcs, int[] left, List<Integer> complex, int i,
                                   List<Integer> units, List<Sym> feeds, Cost cost, int life) {
        if (o == s.opts().size()) {
            return withComplex(srcs, left, complex, i + 1, units, feeds, cost, life);
        }
        Opt opt = s.opts().get(o);
        for (int k = 0; k <= remaining; k++) {
            List<Integer> u = new ArrayList<>(units);
            List<Sym> f = new ArrayList<>(feeds);
            for (int j = 0; j < k; j++) {
                // a filter's units and its own cost share an owner id (the matching keeps them apart)
                int owner = opt.feed() != 0 ? 1 + u.size() : 0;
                for (int a = 0; a < opt.amount(); a++) {
                    u.add(opt.mask() | (owner << OWNER_SHIFT));
                }
                if (opt.feed() != 0) {
                    f.add(new Sym(Kind.HYBRID, opt.feed() | (owner << OWNER_SHIFT)));
                }
            }
            if (compose(s, o + 1, remaining - k, srcs, left, complex, i, u, f, cost, life)) {
                return true;
            }
        }
        return false;
    }

    /** Each way of paying some Phyrexian symbols with life (by distinct symbol), then the matching. */
    private static boolean withLife(List<Integer> units, List<Sym> feeds, Cost cost, int life) {
        List<Sym> phy = new ArrayList<>();
        List<Sym> rest = new ArrayList<>();
        for (Sym s : cost.syms()) {
            (s.kind() == Kind.PHYREXIAN ? phy : rest).add(s);
        }
        int maxLife = Math.min(phy.size(), life / 2);
        // which ones: subsets of the Phyrexian list (at most a few)
        for (int subset = 0; subset < (1 << phy.size()); subset++) {
            if (Integer.bitCount(subset) > maxLife) {
                continue;
            }
            List<Sym> spec = new ArrayList<>(rest);
            spec.addAll(feeds);
            for (int j = 0; j < phy.size(); j++) {
                if ((subset & (1 << j)) == 0) {
                    spec.add(phy.get(j));
                }
            }
            if (matches(units, spec, cost.generic())) {
                return true;
            }
        }
        return false;
    }

    /** A matching of units to every symbol, then enough units left for the generic part. */
    static boolean matches(List<Integer> units, List<Sym> spec, int generic) {
        if (units.size() < spec.size() + Math.max(0, generic)) {
            return false;
        }
        int[] matchOfUnit = new int[units.size()];
        Arrays.fill(matchOfUnit, -1);
        for (int s = 0; s < spec.size(); s++) {
            if (!augment(s, units, spec, matchOfUnit, new boolean[units.size()])) {
                return false;
            }
        }
        return true;
    }

    private static boolean augment(int s, List<Integer> units, List<Sym> spec, int[] matchOfUnit, boolean[] seen) {
        for (int u = 0; u < units.size(); u++) {
            int unit = units.get(u);
            int sym = spec.get(s).mask();
            boolean own = (sym >>> OWNER_SHIFT) != 0 && (sym >>> OWNER_SHIFT) == (unit >>> OWNER_SHIFT);
            if (!seen[u] && (sym & unit & 0xFF) != 0 && !own) {
                seen[u] = true;
                if (matchOfUnit[u] < 0 || augment(matchOfUnit[u], units, spec, matchOfUnit, seen)) {
                    matchOfUnit[u] = s;
                    return true;
                }
            }
        }
        return false;
    }

    // --- Forge's placement ------------------------------------------------------------------------------------------

    /** Where Forge puts one unit of {@code colour}: the cost after it, or null when nothing needs it (it stays in the pool). */
    static Cost place(Cost cost, int colour) {
        int best = -1;
        int bestPriority = Integer.MIN_VALUE;
        for (int i = 0; i < cost.syms().size(); i++) { // syms are in enum order: the first of a priority wins
            Sym s = cost.syms().get(i);
            if (s.accepts(colour) && s.forgePriority() > bestPriority) {
                best = i;
                bestPriority = s.forgePriority();
            }
        }
        if (best >= 0) {
            return cost.without(best);
        }
        return cost.generic() > 0 ? new Cost(cost.syms(), cost.generic() - 1) : null;
    }

    /** Whether Forge's pick for {@code colour} ties between two different symbols of the same priority. */
    static boolean placeTies(Cost cost, int colour) {
        int bestPriority = Integer.MIN_VALUE;
        Sym first = null;
        boolean tie = false;
        for (Sym s : cost.syms()) {
            if (!s.accepts(colour)) {
                continue;
            }
            if (s.forgePriority() > bestPriority) {
                bestPriority = s.forgePriority();
                first = s;
                tie = false;
            } else if (s.forgePriority() == bestPriority && !s.equals(first)) {
                tie = true;
            }
        }
        return tie;
    }

    // --- A′ walk ----------------------------------------------------------------------------------------------------

    /** Counts over every A′ path of one payment. */
    static final class Walk {
        int states;
        int steps;            // (state, candidate) pairs offered
        int maxCandidates;
        int deadM;            // proposal: kind offered, colour from the matching, Forge placement -> unpayable
        int deadNaive;        // a kind the matching alone offers whose every colour leaves Forge's cost unpayable
        int mPlacedElsewhere; // Forge put the matching's colour on another symbol than the matching meant (no harm)
        int ties;             // Forge's pick tied between two different symbols
        int stuck;            // unpaid state with no candidate at all
        boolean capped;       // the walk stopped at the state cap
        int cap = Integer.MAX_VALUE;
        final List<String> examples = new ArrayList<>();

        void note(String s) {
            if (examples.size() < 5) {
                examples.add(s);
            }
        }
    }

    /**
     * Walks every A′ path: at each state the candidates are the distinct source kinds (an option type; the group with
     * the fewest options stands for it) that can still pay something and leave the rest payable, plus 2 life per
     * distinct Phyrexian symbol. With {@code bySpentColour} (the spell tracks mana spent, e.g. converge) each colour of
     * a kind is its own candidate; otherwise the colour is assigned by the matching (narrowest symbol first) and placed
     * as Forge places it.
     */
    static Walk explore(List<Src> srcs, Cost cost, int life, boolean bySpentColour) {
        return explore(srcs, cost, life, bySpentColour, Integer.MAX_VALUE);
    }

    /** As {@link #explore(List, Cost, int, boolean)}, stopping after {@code cap} states ({@link Walk#capped}). */
    static Walk explore(List<Src> srcs, Cost cost, int life, boolean bySpentColour, int cap) {
        Walk w = new Walk();
        w.cap = cap;
        int[] left = new int[srcs.size()];
        for (int g = 0; g < srcs.size(); g++) {
            left[g] = srcs.get(g).n();
        }
        if (!payable(srcs, left, List.of(), cost, life)) {
            return null;
        }
        walk(srcs, left, cost, life, bySpentColour, w, new java.util.HashSet<>());
        return w;
    }

    private static void walk(List<Src> srcs, int[] left, Cost cost, int life, boolean bySpentColour, Walk w,
                             java.util.Set<String> seen) {
        if (cost.paid()) {
            return;
        }
        String key = Arrays.toString(left) + cost + "|" + life;
        if (!seen.add(key)) {
            return;
        }
        if (w.states >= w.cap) {
            w.capped = true;
            return;
        }
        w.states++;
        List<Object[]> next = new ArrayList<>(); // {left, cost, life}
        for (Object[] v : variants(srcs, left)) {
            String label = (String) v[0];
            Opt opt = (Opt) v[1];
            int[] l2 = (int[]) v[2];
            Cost fed = cost;
            List<int[]> combos = colourCombos(opt);
            List<Cost> good = new ArrayList<>();
            for (int[] combo : combos) {
                Cost after = placeAll(fed, combo);
                if (after != null && !after.equals(fed) && payable(srcs, l2, List.of(), after, life)) {
                    good.add(after);
                }
            }
            int[] m = matchingColours(srcs, l2, opt, fed, life); // null: the matching cannot use this kind
            if (good.isEmpty()) {
                if (m != null) {
                    w.deadNaive++;
                    w.note("naive " + label + " on " + cost + " srcs " + describe(srcs, left));
                }
                continue;
            }
            if (bySpentColour) {
                java.util.Set<Cost> distinct = new java.util.LinkedHashSet<>(good);
                for (Cost after : distinct) {
                    w.steps++;
                    next.add(new Object[] {l2, after, life});
                }
                continue;
            }
            w.steps++;
            Cost afterM = m == null ? null : placeAll(fed, m);
            if (m != null) {
                for (int c : m) {
                    if (placeTies(fed, c)) {
                        w.ties++;
                    }
                }
            }
            if (afterM == null || afterM.equals(fed) || !payable(srcs, l2, List.of(), afterM, life)) {
                w.deadM++;
                w.note("deadM " + label + " colours " + (m == null ? "none" : maskNames(m)) + " on " + cost
                    + " srcs " + describe(srcs, left));
                next.add(new Object[] {l2, good.get(0), life}); // carry on along a colour that works
            } else {
                if (!afterM.equals(intendedAfter(srcs, l2, opt, fed, life))) {
                    w.mPlacedElsewhere++;
                }
                next.add(new Object[] {l2, afterM, life});
            }
        }
        // 2 life for a Phyrexian symbol (one candidate per distinct symbol)
        java.util.Set<Sym> phy = new java.util.LinkedHashSet<>();
        for (Sym s : cost.syms()) {
            if (s.kind() == Kind.PHYREXIAN) {
                phy.add(s);
            }
        }
        if (life >= 2) {
            for (Sym s : phy) {
                Cost after = cost.without(cost.syms().indexOf(s));
                if (payable(srcs, left, List.of(), after, life - 2)) {
                    w.steps++;
                    next.add(new Object[] {left, after, life - 2});
                }
            }
        }
        if (next.isEmpty()) {
            w.stuck++;
            w.note("stuck on " + cost + " srcs " + describe(srcs, left));
            return;
        }
        w.maxCandidates = Math.max(w.maxCandidates, next.size());
        for (Object[] n : next) {
            walk(srcs, (int[]) n[0], (Cost) n[1], (Integer) n[2], bySpentColour, w, seen);
        }
    }

    /**
     * The candidates of one A′ step before the cost check: {label, option, sources left after it}. A filter's own cost
     * (Mystic Gate's {W/U}) is a nested payment made before the filter makes mana, so it is not a symbol of the outer
     * cost: each kind that can pay it is a separate variant (the nested question), and the filter's units then go on
     * the outer cost.
     */
    static List<Object[]> variants(List<Src> srcs, int[] left) {
        List<Object[]> out = new ArrayList<>();
        for (Map.Entry<String, int[]> e : kinds(srcs, left).entrySet()) {
            int g = e.getValue()[0];
            Opt opt = srcs.get(g).opts().get(e.getValue()[1]);
            int[] l2 = left.clone();
            l2[g]--;
            if (opt.feed() == 0) {
                out.add(new Object[] {e.getKey(), opt, l2});
                continue;
            }
            for (Map.Entry<String, int[]> p : kinds(srcs, l2).entrySet()) {
                Opt payer = srcs.get(p.getValue()[0]).opts().get(p.getValue()[1]);
                if ((payer.mask() & opt.feed()) != 0 && payer.feed() == 0) {
                    int[] l3 = l2.clone();
                    l3[p.getValue()[0]]--;
                    out.add(new Object[] {e.getKey() + "<-" + p.getKey(), opt, l3});
                }
            }
        }
        return out;
    }

    /** Distinct option types among the sources left; the group with the fewest options stands for each. */
    static Map<String, int[]> kinds(List<Src> srcs, int[] left) {
        Map<String, int[]> out = new LinkedHashMap<>();
        for (int g = 0; g < srcs.size(); g++) {
            if (left[g] == 0) {
                continue;
            }
            for (int o = 0; o < srcs.get(g).opts().size(); o++) {
                String t = srcs.get(g).opts().get(o).type();
                int[] have = out.get(t);
                if (have == null || srcs.get(have[0]).opts().size() > srcs.get(g).opts().size()) {
                    out.put(t, new int[] {g, o});
                }
            }
        }
        return out;
    }

    /** Every colour choice for the units of {@code opt} (one bit per unit). */
    static List<int[]> colourCombos(Opt opt) {
        List<int[]> out = new ArrayList<>();
        out.add(new int[0]);
        for (int a = 0; a < opt.amount(); a++) {
            List<int[]> grown = new ArrayList<>();
            for (int[] base : out) {
                for (int b = 0; b < 6; b++) {
                    if ((opt.mask() & (1 << b)) != 0) {
                        int[] c = Arrays.copyOf(base, base.length + 1);
                        c[base.length] = 1 << b;
                        grown.add(c);
                    }
                }
            }
            out = grown;
        }
        return out;
    }

    /** Forge's placement of each unit in turn; a unit nothing needs stays in the pool. */
    static Cost placeAll(Cost cost, int[] colours) {
        Cost c = cost;
        for (int colour : colours) {
            Cost after = place(c, colour);
            if (after != null) {
                c = after;
            }
        }
        return c;
    }

    /**
     * The proposal's assignment: for each unit in turn, the narrowest symbol it can pay (mono and {C}, then Phyrexian,
     * then hybrid, then generic) such that the rest is still payable; its colour is the lowest one in both (WUBRG order).
     */
    static int[] matchingColours(List<Src> srcs, int[] l2, Opt opt, Cost fed, int life) {
        int[] out = new int[opt.amount()];
        Cost c = fed;
        for (int a = 0; a < opt.amount(); a++) {
            List<Integer> extra = new ArrayList<>();
            for (int r = a + 1; r < opt.amount(); r++) {
                extra.add(opt.mask());
            }
            Integer[] order = new Integer[c.syms().size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            final Cost cc = c;
            Arrays.sort(order, (x, y) -> Integer.compare(narrowness(cc.syms().get(x)), narrowness(cc.syms().get(y))));
            int colour = 0;
            for (int i : order) {
                Sym s = c.syms().get(i);
                if ((s.mask() & opt.mask()) != 0 && payable(srcs, l2, extra, c.without(i), life)) {
                    colour = Integer.lowestOneBit(s.mask() & opt.mask());
                    c = c.without(i);
                    break;
                }
            }
            if (colour == 0 && c.generic() > 0) {
                Cost g = new Cost(c.syms(), c.generic() - 1);
                if (payable(srcs, l2, extra, g, life)) {
                    colour = Integer.lowestOneBit(opt.mask());
                    c = g;
                }
            }
            if (colour == 0) {
                return a == 0 ? null : Arrays.copyOf(out, a);
            }
            out[a] = colour;
        }
        return out;
    }

    /** The cost the matching meant to leave (for counting where Forge placed it elsewhere). */
    private static Cost intendedAfter(List<Src> srcs, int[] l2, Opt opt, Cost fed, int life) {
        Cost c = fed;
        for (int a = 0; a < opt.amount(); a++) {
            List<Integer> extra = new ArrayList<>();
            for (int r = a + 1; r < opt.amount(); r++) {
                extra.add(opt.mask());
            }
            Integer[] order = new Integer[c.syms().size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            final Cost cc = c;
            Arrays.sort(order, (x, y) -> Integer.compare(narrowness(cc.syms().get(x)), narrowness(cc.syms().get(y))));
            boolean done = false;
            for (int i : order) {
                Sym s = c.syms().get(i);
                if ((s.mask() & opt.mask()) != 0 && payable(srcs, l2, extra, c.without(i), life)) {
                    c = c.without(i);
                    done = true;
                    break;
                }
            }
            if (!done && c.generic() > 0) {
                c = new Cost(c.syms(), c.generic() - 1);
            }
        }
        return c;
    }

    private static int narrowness(Sym s) {
        return switch (s.kind()) {
            case MONO, COLORLESS -> 0;
            case PHYREXIAN -> 1;
            case HYBRID -> 2;
        };
    }

    // --- text -------------------------------------------------------------------------------------------------------

    static int bits(String letters) {
        int m = 0;
        for (char ch : letters.toCharArray()) {
            int i = LETTERS.indexOf(ch);
            if (i >= 0) {
                m |= 1 << i;
            }
        }
        return m;
    }

    static String maskName(int mask) {
        if (mask == ANY) {
            return "any";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < LETTERS.length(); i++) {
            if ((mask & (1 << i)) != 0) {
                sb.append(LETTERS.charAt(i));
            }
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    static String maskNames(int[] colours) {
        StringBuilder sb = new StringBuilder();
        for (int c : colours) {
            sb.append(maskName(c));
        }
        return sb.toString();
    }

    static String describe(List<Src> srcs, int[] left) {
        StringBuilder sb = new StringBuilder();
        for (int g = 0; g < srcs.size(); g++) {
            if (left[g] > 0) {
                StringBuilder o = new StringBuilder();
                for (Opt opt : srcs.get(g).opts()) {
                    o.append(o.length() > 0 ? "|" : "").append(opt.type());
                }
                sb.append(sb.length() > 0 ? " " : "").append(left[g]).append("x").append(o);
            }
        }
        return sb.toString();
    }

    /** Convenience for tests: {@code n} sources of one option each. */
    static Src src(String label, int n, Opt... opts) {
        return new Src(label, List.of(opts), n);
    }
}
