package magicdosa.agent.tools;

import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ManaPayment;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.Zone;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Pre-implementation survey (2026-11-30 user directive "마나 능력의 지불 이관: 사전 조사와 후보 수 측정"): how many
 * payment candidates would a cast have if mana sources were chosen during cost payment (601.2g) instead of being
 * tapped in advance as priority actions. Reads existing logs only; changes nothing.
 *
 * <p>For each spell cast and ability activated by a seat with a mana cost paid, the seat's sources are taken from the
 * observation of its last priority decision before the cast: its untapped mana sources, plus the sources whose mana sits
 * in its pool (they were tapped for this cast in advance; put back untapped), plus pool mana of no such source as is.
 * The cost is the card script's (face cost, kicker, warp, plot, equip or the ability's mana cost) with its generic part
 * set so that the total is the mana actually paid (X, reductions). Then:
 * <ul>
 *   <li><b>B</b> (whole combination at once): every minimal way of paying (no activated source could be left out) is
 *       enumerated; ways that leave the same available mana (total and the 31 colour-set amounts, as {@code
 *       AvailableMana}) and the same life paid are one candidate. A way using an exception ability (a mana ability that
 *       also does something else: sacrifice, life, damage, tapping another permanent) is never merged with one that
 *       does not: its key also holds the exception abilities used, by signature (identical tokens merge with each other;
 *       {@code strict} counts them by object instead).</li>
 *   <li><b>A′</b> (one source per colour type, step by step): each step offers the distinct source types (the colours
 *       an option makes, its amount, exception or not; exceptions never merged with plain sources) whose use still
 *       leaves the cost payable, plus 2 life for a Phyrexian symbol. Steps with one candidate are not asked. Values are
 *       expectations over a uniformly random path.</li>
 * </ul>
 * Observation only, approximate where marked ({@link Payment#approximate}).
 */
public final class ManaPaymentSurvey {
    /** Colour bits: W U B R G, then C (colourless) as bit 5. */
    static final String LETTERS = "WUBRGC";
    static final int ANY = 0b11111;
    static final int C = 1 << 5;

    private ManaPaymentSurvey() {}

    // --- model ------------------------------------------------------------------------------------------------------

    /**
     * One way a source can make mana: the colours one unit may be (bits), units made, whether the ability does more than
     * make mana (exception), its signature (for exceptions), and whether the spell may spend it (restriction met).
     */
    record Opt(int mask, int amount, boolean exception, String sig, int feed) {
        Opt(int mask, int amount, boolean exception, String sig) {
            this(mask, amount, exception, sig, 0);
        }

        /** A filter (Mystic Gate): using it adds a symbol of colours {@code feed} to pay, from other sources. */
        boolean filter() {
            return feed != 0;
        }

        String type() {
            return (exception ? "!" + sig + ":" : "") + (filter() ? "filter:" : "") + maskName(mask)
                + (amount > 1 ? "x" + amount : "");
        }
    }

    /** Sources with the same options. {@code ids} are the objects, for the strict count. */
    record Group(String label, List<Opt> opts, List<Long> ids) {
        int n() {
            return ids.size();
        }

        int capability() {
            int m = 0;
            for (Opt o : opts) {
                m |= o.mask();
            }
            return m;
        }

        int maxAmount() {
            int a = 0;
            for (Opt o : opts) {
                a = Math.max(a, o.amount());
            }
            return a;
        }
    }

    /** A mana cost: symbols that need a colour (bit masks; C for {C}), Phyrexian symbols (mask, or 2 life), generic. */
    record Cost(List<Integer> specific, List<Integer> phyrexian, int generic) {
        int total() {
            return specific.size() + phyrexian.size() + generic;
        }

        String text() {
            StringBuilder sb = new StringBuilder();
            if (generic > 0) {
                sb.append("{").append(generic).append("}");
            }
            for (int m : specific) {
                sb.append("{").append(maskName(m)).append("}");
            }
            for (int m : phyrexian) {
                sb.append("{").append(maskName(m)).append("/P}");
            }
            return sb.length() == 0 ? "{0}" : sb.toString();
        }
    }

    /** One measured payment. */
    public record Payment(String dataset, String deck, String gameId, int turn, String what, String cost, int costSize,
                          String sources, int merged, int strict, long raw, long physical, double aSteps,
                          double aAsked, double aCandidates, boolean approximate, boolean exceptionAvailable) {}

    // --- enumeration (B) --------------------------------------------------------------------------------------------

    /** Result of the B enumeration. */
    record Ways(int merged, int strict, long raw, long physical) {}

    static Ways enumerate(List<Group> groups, Cost cost) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        Map<String, Long> strictKeys = new HashMap<>();
        long[] raw = {0};
        long[] physical = {0};
        for (int life = 0; life <= cost.phyrexian().size(); life++) {
            List<Integer> spec = new ArrayList<>(cost.specific());
            spec.addAll(cost.phyrexian().subList(life, cost.phyrexian().size()));
            Cost c = new Cost(spec, List.of(), cost.generic());
            int need = c.total();
            int lifePaid = 2 * life;
            int[][] counts = new int[groups.size()][];
            for (int g = 0; g < groups.size(); g++) {
                counts[g] = new int[groups.get(g).opts().size()];
            }
            dfs(groups, c, need, 0, 0, counts, (cnt) -> {
                raw[0]++;
                long phys = 1;
                StringBuilder exc = new StringBuilder();
                long excWays = 1;
                List<int[]> remaining = new ArrayList<>();   // {mask, amount, count}
                int leftover = 0;
                int leftoverMask = 0;
                int units = 0;
                for (int g = 0; g < groups.size(); g++) {
                    Group gr = groups.get(g);
                    int used = 0;
                    List<Integer> parts = new ArrayList<>();
                    for (int o = 0; o < gr.opts().size(); o++) {
                        int k = cnt[g][o];
                        if (k == 0) {
                            continue;
                        }
                        Opt opt = gr.opts().get(o);
                        used += k;
                        parts.add(k);
                        units += k * opt.amount();
                        if (opt.amount() > 1) {
                            leftoverMask |= opt.mask();
                        }
                        if (opt.exception()) {
                            exc.append(opt.sig()).append("x").append(k).append(";");
                            excWays *= binomial(gr.n(), k); // which of the identical exception objects
                        }
                    }
                    phys *= multinomial(gr.n(), parts);
                    if (gr.n() - used > 0) {
                        remaining.add(new int[] {gr.capability(), gr.maxAmount(), gr.n() - used});
                    }
                }
                int fed = 0;
                for (int g = 0; g < groups.size(); g++) {
                    for (int o = 0; o < groups.get(g).opts().size(); o++) {
                        if (groups.get(g).opts().get(o).filter()) {
                            fed += cnt[g][o];
                        }
                    }
                }
                leftover = units - need - fed;
                if (leftover > 0) {
                    remaining.add(new int[] {leftoverMask, 1, leftover});
                }
                physical[0] += phys;
                String avail = availability(remaining);
                String key = avail + "|life" + lifePaid + "|" + exc;
                keys.add(key);
                // strict: exception objects told apart (identical tokens are not merged); plain sources still merge
                strictKeys.merge(key, excWays, Math::max);
            });
        }
        long strict = 0;
        for (long v : strictKeys.values()) {
            strict += v;
        }
        return new Ways(keys.size(), (int) strict, raw[0], physical[0]);
    }

    interface Sink {
        void accept(int[][] counts);
    }

    private static void dfs(List<Group> groups, Cost cost, int need, int g, int units, int[][] counts, Sink sink) {
        if (g == groups.size()) {
            if (units >= need && minimal(groups, cost, counts)) {
                sink.accept(counts);
            }
            return;
        }
        Group gr = groups.get(g);
        choose(gr, 0, gr.n(), groups, cost, need, g, units, counts, sink);
    }

    private static void choose(Group gr, int o, int left, List<Group> groups, Cost cost, int need, int g, int units,
                               int[][] counts, Sink sink) {
        if (o == gr.opts().size()) {
            dfs(groups, cost, need, g + 1, units, counts, sink);
            return;
        }
        Opt opt = gr.opts().get(o);
        for (int k = 0; k <= left; k++) {
            // more units than the cost plus one spare multi-unit source is never minimal
            if (units + k * opt.amount() > need + maxAmount(groups) && k > 0) {
                break;
            }
            counts[g][o] = k;
            choose(gr, o + 1, left - k, groups, cost, need, g, units + k * opt.amount(), counts, sink);
        }
        counts[g][o] = 0;
    }

    private static int maxAmount(List<Group> groups) {
        int a = 1;
        for (Group g : groups) {
            a = Math.max(a, g.maxAmount());
        }
        return a;
    }

    /** Whether the chosen sources pay {@code cost} and none of them could be left out. */
    static boolean minimal(List<Group> groups, Cost cost, int[][] counts) {
        if (!pays(groups, cost, counts)) {
            return false;
        }
        for (int g = 0; g < counts.length; g++) {
            for (int o = 0; o < counts[g].length; o++) {
                if (counts[g][o] > 0) {
                    counts[g][o]--;
                    boolean still = pays(groups, cost, counts);
                    counts[g][o]++;
                    if (still) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static boolean pays(List<Group> groups, Cost cost, int[][] counts) {
        List<Integer> units = new ArrayList<>();
        for (int g = 0; g < counts.length; g++) {
            for (int o = 0; o < counts[g].length; o++) {
                Opt opt = groups.get(g).opts().get(o);
                for (int i = 0; i < counts[g][o] * opt.amount(); i++) {
                    units.add(opt.mask());
                }
            }
        }
        List<Integer> spec = new ArrayList<>(cost.specific());
        for (int g = 0; g < counts.length; g++) {
            for (int o = 0; o < counts[g].length; o++) {
                Opt opt = groups.get(g).opts().get(o);
                for (int i = 0; i < counts[g][o] && opt.filter(); i++) {
                    spec.add(opt.feed());
                }
            }
        }
        return pays(units, spec, cost.generic());
    }

    /** Whether units (colour masks) pay the specific symbols (a matching) and then the generic part. */
    static boolean pays(List<Integer> units, List<Integer> specific, int generic) {
        if (units.size() < specific.size() + generic) {
            return false;
        }
        int[] matchOfUnit = new int[units.size()];
        Arrays.fill(matchOfUnit, -1);
        for (int s = 0; s < specific.size(); s++) {
            if (!augment(s, units, specific, matchOfUnit, new boolean[units.size()])) {
                return false;
            }
        }
        return true;
    }

    private static boolean augment(int s, List<Integer> units, List<Integer> specific, int[] matchOfUnit, boolean[] seen) {
        for (int u = 0; u < units.size(); u++) {
            if (!seen[u] && (units.get(u) & specific.get(s)) != 0) {
                seen[u] = true;
                if (matchOfUnit[u] < 0 || augment(matchOfUnit[u], units, specific, matchOfUnit, seen)) {
                    matchOfUnit[u] = s;
                    return true;
                }
            }
        }
        return false;
    }

    /** Available mana as {@code AvailableMana} has it: total and the 31 WUBRG colour-set amounts. */
    static String availability(List<int[]> remaining) {
        int total = 0;
        StringBuilder sb = new StringBuilder();
        for (int[] r : remaining) {
            total += r[1] * r[2];
        }
        sb.append(total);
        for (int set = 1; set < 32; set++) {
            int a = 0;
            for (int[] r : remaining) {
                if ((r[0] & set) != 0) {
                    a += r[1] * r[2];
                }
            }
            sb.append(",").append(a);
        }
        return sb.toString();
    }

    static long multinomial(int n, List<Integer> parts) {
        long out = 1;
        int left = n;
        for (int k : parts) {
            out *= binomial(left, k);
            left -= k;
        }
        return out;
    }

    static long binomial(int n, int k) {
        long r = 1;
        for (int i = 1; i <= k; i++) {
            r = r * (n - k + i) / i;
        }
        return r;
    }

    // --- A′ (one source per colour type, step by step) -------------------------------------------------------------

    /** Expected values over a uniformly random path: total steps, asked steps, candidates summed over asked steps. */
    record Path3(double steps, double asked, double candidates) {}

    static Path3 stepwise(List<Group> groups, Cost cost) {
        int[] left = new int[groups.size()];
        for (int g = 0; g < groups.size(); g++) {
            left[g] = groups.get(g).n();
        }
        return step(groups, left, new ArrayList<>(cost.specific()), new ArrayList<>(cost.phyrexian()), cost.generic(),
            new HashMap<>());
    }

    private static Path3 step(List<Group> groups, int[] left, List<Integer> spec, List<Integer> phy, int generic,
                              Map<String, Path3> memo) {
        if (spec.isEmpty() && phy.isEmpty() && generic <= 0) {
            return new Path3(0, 0, 0);
        }
        String key = Arrays.toString(left) + spec + phy + generic;
        Path3 known = memo.get(key);
        if (known != null) {
            return known;
        }
        // candidates: distinct option types (one group per type: the one with the fewest options), and 2 life
        Map<String, int[]> types = new LinkedHashMap<>(); // type -> {group, option}
        for (int g = 0; g < groups.size(); g++) {
            if (left[g] == 0) {
                continue;
            }
            List<Opt> opts = groups.get(g).opts();
            for (int o = 0; o < opts.size(); o++) {
                String t = opts.get(o).type();
                int[] have = types.get(t);
                if (have == null || groups.get(have[0]).opts().size() > opts.size()) {
                    types.put(t, new int[] {g, o});
                }
            }
        }
        List<Object[]> next = new ArrayList<>(); // {left, spec, phy, generic}
        for (int[] go : types.values()) {
            Opt opt = groups.get(go[0]).opts().get(go[1]);
            int[] l2 = left.clone();
            l2[go[0]]--;
            Object[] applied = apply(opt, spec, phy, generic, groups, l2);
            if (applied != null) {
                next.add(new Object[] {l2, applied[0], applied[1], applied[2]});
            }
        }
        if (!phy.isEmpty()) {
            List<Integer> p2 = new ArrayList<>(phy);
            p2.remove(0);
            if (completable(groups, left, spec, p2, generic)) {
                next.add(new Object[] {left.clone(), spec, p2, generic});
            }
        }
        if (next.isEmpty()) {
            Path3 none = new Path3(0, 0, 0); // cannot happen when the start was payable
            memo.put(key, none);
            return none;
        }
        double steps = 0;
        double asked = 0;
        double cands = 0;
        for (Object[] n : next) {
            @SuppressWarnings("unchecked")
            Path3 p = step(groups, (int[]) n[0], (List<Integer>) n[1], (List<Integer>) n[2], (Integer) n[3], memo);
            steps += p.steps();
            asked += p.asked();
            cands += p.candidates();
        }
        int k = next.size();
        Path3 out = new Path3(1 + steps / k, (k > 1 ? 1 : 0) + asked / k, (k > 1 ? k : 0) + cands / k);
        memo.put(key, out);
        return out;
    }

    /**
     * Applies the units of {@code opt} to the cost (each unit to the narrowest specific symbol it can pay that keeps the
     * rest payable, else to the generic part); null when the option pays nothing or leaves the cost unpayable.
     */
    private static Object[] apply(Opt opt, List<Integer> spec, List<Integer> phy, int generic, List<Group> groups,
                                  int[] leftAfter) {
        List<Integer> s = new ArrayList<>(spec);
        List<Integer> p = new ArrayList<>(phy);
        int gen = generic;
        boolean paid = false;
        if (opt.filter()) {
            s.add(opt.feed()); // the filter's own {W/U}, paid by a later step
        }
        for (int u = 0; u < opt.amount(); u++) {
            boolean done = false;
            // narrowest specific symbol first (fewest colours), then Phyrexian, then generic
            List<int[]> order = new ArrayList<>(); // {kind, index, width}
            for (int i = 0; i < s.size(); i++) {
                if ((s.get(i) & opt.mask()) != 0) {
                    order.add(new int[] {0, i, Integer.bitCount(s.get(i))});
                }
            }
            for (int i = 0; i < p.size(); i++) {
                if ((p.get(i) & opt.mask()) != 0) {
                    order.add(new int[] {1, i, 10 + Integer.bitCount(p.get(i))});
                }
            }
            order.sort((a, b) -> Integer.compare(a[2], b[2]));
            for (int[] o : order) {
                List<Integer> s2 = new ArrayList<>(s);
                List<Integer> p2 = new ArrayList<>(p);
                if (o[0] == 0) {
                    s2.remove(o[1]);
                } else {
                    p2.remove(o[1]);
                }
                if (completableWithExtra(groups, leftAfter, s2, p2, gen, opt, opt.amount() - u - 1)) {
                    s = s2;
                    p = p2;
                    done = true;
                    break;
                }
            }
            if (!done && gen > 0) {
                if (completableWithExtra(groups, leftAfter, s, p, gen - 1, opt, opt.amount() - u - 1)) {
                    gen--;
                    done = true;
                }
            }
            if (done) {
                paid = true;
            } else if (u == 0) {
                return null;
            }
            // a later unit that pays nothing is left in the pool
        }
        return paid ? new Object[] {s, p, gen} : null;
    }

    private static boolean completableWithExtra(List<Group> groups, int[] left, List<Integer> spec, List<Integer> phy,
                                                int generic, Opt opt, int extraUnits) {
        List<Integer> units = unitsOf(groups, left);
        for (int i = 0; i < extraUnits; i++) {
            units.add(opt.mask());
        }
        return completable(units, spec, phy, generic);
    }

    private static boolean completable(List<Group> groups, int[] left, List<Integer> spec, List<Integer> phy, int generic) {
        return completable(unitsOf(groups, left), spec, phy, generic);
    }

    /** Some sources left pay the rest; Phyrexian symbols may also take 2 life. */
    private static boolean completable(List<Integer> units, List<Integer> spec, List<Integer> phy, int generic) {
        for (int life = 0; life <= phy.size(); life++) {
            List<Integer> s = new ArrayList<>(spec);
            s.addAll(phy.subList(life, phy.size()));
            if (pays(units, s, generic)) {
                return true;
            }
        }
        return false;
    }

    /** Every unit the sources left could make, each source with its best option (most units, union of colours). */
    private static List<Integer> unitsOf(List<Group> groups, int[] left) {
        List<Integer> units = new ArrayList<>();
        for (int g = 0; g < groups.size(); g++) {
            for (int i = 0; i < left[g]; i++) {
                // a source makes one option: take each option's units as alternatives is a choice; the union of colours
                // at the largest amount is an upper bound, exact for the sources of the four decks except Talisman
                // ({C} or {B}/{G}) and Eldrazi Temple ({C} or {C}{C}), where it is also exact (C only adds C).
                units.addAll(java.util.Collections.nCopies(groups.get(g).maxAmount(), groups.get(g).capability()));
            }
        }
        return units;
    }

    // --- sources from an observation --------------------------------------------------------------------------------

    /**
     * What a seat controls and what it pays for, for conditions: Verges (a Plains, an Island, a Swamp), River of Tears
     * (a land played), Eldrazi Temple's {C}{C} (a colourless Eldrazi spell or ability of one), Cavern of Souls (a
     * creature spell), Springleaf Drum (an untapped creature), Mystic Gate's filter (another source of W or U),
     * Delighted Halfling's any colour (a legendary spell), convoke (the spell has it: each untapped creature pays {1} or
     * one mana of its colour), Gilded Goose (a Food to sacrifice).
     */
    record Ctx(java.util.Set<String> landTypes, int landsPlayed, boolean creatureSpell, boolean colorlessEldrazi,
               boolean untappedCreature, boolean whiteOrBlueSource, boolean legendarySpell, boolean convoke, int foods) {
        Ctx(java.util.Set<String> landTypes, int landsPlayed, boolean creatureSpell, boolean colorlessEldrazi,
            boolean untappedCreature, boolean whiteOrBlueSource) {
            this(landTypes, landsPlayed, creatureSpell, colorlessEldrazi, untappedCreature, whiteOrBlueSource, false, false,
                0);
        }
    }

    /**
     * The options of one battlefield object for this payment, or null when it is not a mana source (by the Forge card
     * scripts of the four decks; see the report's exception list). {@code tapped} sources make nothing unless the
     * ability does not tap them (Eldrazi Spawn / Scion).
     */
    static List<Opt> options(String name, String types, GameObject g, Ctx ctx, Map<Long, Integer> labyrinth) {
        boolean tapped = g.getTapped();
        List<Opt> out = new ArrayList<>();
        if (name == null) {
            name = "";
        }
        if (g.getToken() && (name.startsWith("Eldrazi Spawn") || name.startsWith("Eldrazi Scion"))) {
            out.add(new Opt(C, 1, true, "sac-token"));
            return out;
        }
        if (tapped) {
            return null;
        }
        boolean creature = types != null && Arrays.asList(types.split(" ")).contains("Creature");
        if (creature && ctx.convoke()) {
            // convoke (702.51): tapping the creature pays {1} or one mana of its colour; summoning sickness does not
            // matter. Not a mana ability; the tapped creature cannot attack or block, so it is never merged with a land
            int m = 0;
            for (String c : g.getCharacteristics().getColorsList()) {
                m |= bits(c);
            }
            out.add(new Opt(m == 0 ? C : m, 1, true, "convoke:" + shortName(name)));
        }
        if (creature && g.getSummoningSick()) {
            return out.isEmpty() ? null : out; // {T} mana abilities of a creature need it to be free of summoning sickness
        }
        switch (name) {
            case "City of Brass" -> out.add(new Opt(ANY, 1, true, "City of Brass(damage)"));
            case "Blackcleave Cliffs" -> out.add(new Opt(bits("BR"), 1, false, ""));
            case "Gilded Goose" -> {
                if (ctx.foods() > 0) {
                    out.add(new Opt(ANY, 1, true, "Gilded Goose(sac Food)"));
                }
            }
            case "Delighted Halfling" -> {
                out.add(new Opt(C, 1, false, ""));
                if (ctx.legendarySpell()) {
                    // any colour, only for a legendary spell, which then can't be countered: a change to the spell
                    out.add(new Opt(ANY, 1, true, "Halfling(legendary, uncounterable)"));
                }
            }
            case "Fiery Islet" -> out.add(new Opt(bits("UR"), 1, true, "Fiery Islet(life)"));
            case "Bleachbone Verge" -> out.add(new Opt(bits("B") | (ctx.landTypes().contains("Plains")
                || ctx.landTypes().contains("Swamp") ? bits("W") : 0), 1, false, ""));
            case "Floodfarm Verge" -> out.add(new Opt(bits("W") | (ctx.landTypes().contains("Plains")
                || ctx.landTypes().contains("Island") ? bits("U") : 0), 1, false, ""));
            case "Gloomlake Verge" -> out.add(new Opt(bits("U") | (ctx.landTypes().contains("Island")
                || ctx.landTypes().contains("Swamp") ? bits("B") : 0), 1, false, ""));
            case "River of Tears" -> out.add(new Opt(ctx.landsPlayed() > 0 ? bits("B") : bits("U"), 1, false, ""));
            case "Otawara, Soaring City" -> out.add(new Opt(bits("U"), 1, false, ""));
            case "Boseiju, Who Endures", "Shifting Woodland" -> out.add(new Opt(bits("G"), 1, false, ""));
            case "Monumental Henge" -> out.add(new Opt(bits("W"), 1, false, ""));
            case "Geier Reach Sanitarium", "Urza's Saga" -> out.add(new Opt(C, 1, false, ""));
            case "Mystic Gate" -> {
                out.add(new Opt(C, 1, false, ""));
                if (ctx.whiteOrBlueSource()) {
                    // filter: {W/U} from another source and {T} make two of W/U, one more W/U unit than without it
                    out.add(new Opt(bits("WU"), 2, false, "", bits("WU")));
                }
            }
            case "Eldrazi Temple" -> {
                out.add(new Opt(C, 1, false, ""));
                if (ctx.colorlessEldrazi()) {
                    out.add(new Opt(C, 2, false, ""));
                }
            }
            case "Ugin's Labyrinth" -> out.add(new Opt(C, labyrinth.getOrDefault(g.getId(), 1), false, ""));
            case "Cavern of Souls" -> {
                out.add(new Opt(C, 1, false, ""));
                if (ctx.creatureSpell()) {
                    out.add(new Opt(ANY, 1, false, ""));
                }
            }
            case "Gemstone Caverns" -> out.add(new Opt(g.getCountersList().stream()
                .anyMatch(k -> k.getKind().equals("luck") && k.getCount() > 0) ? ANY : C, 1, false, ""));
            case "Talisman of Resilience" -> {
                out.add(new Opt(C, 1, false, ""));
                out.add(new Opt(bits("BG"), 1, true, "Talisman(damage)"));
            }
            case "Springleaf Drum" -> {
                if (ctx.untappedCreature()) {
                    out.add(new Opt(ANY, 1, true, "Springleaf Drum(tap creature)"));
                }
            }
            // back face Soporific Springs: named by the face since protocol 25, by the card before
            case "Sink into Stupor", "Soporific Springs" -> out.add(new Opt(bits("U"), 1, false, ""));
            default -> {
                int m = 0;
                if (types != null && types.contains("Land")) {
                    for (String t : types.split(" ")) {
                        m |= switch (t) {
                            case "Plains" -> bits("W");
                            case "Island" -> bits("U");
                            case "Swamp" -> bits("B");
                            case "Mountain" -> bits("R");
                            case "Forest" -> bits("G");
                            default -> 0;
                        };
                    }
                }
                if (m != 0) {
                    out.add(new Opt(m, 1, false, ""));
                }
            }
        }
        return out.isEmpty() ? null : out;
    }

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

    // --- costs from the card scripts --------------------------------------------------------------------------------

    /** A cost read from a script: symbols (Forge notation) and whether paying it taps or uses up the source itself. */
    record ScriptCost(List<String> shards, boolean usesSource) {
        int minTotal() {
            int n = 0;
            for (String s : shards) {
                if (s.equals("X")) {
                    continue;
                }
                n += s.matches("[0-9]+") ? Integer.parseInt(s) : 1;
            }
            return n;
        }

        boolean hasX() {
            return shards.contains("X");
        }

        int phyrexian() {
            return (int) shards.stream().filter(s -> s.length() == 2 && s.endsWith("P")).count();
        }
    }

    /** Mana costs a card's script names, by card name: spell costs (per face) and activated / keyword costs. */
    static final class Scripts {
        private final Path dir;
        private final Map<String, String> forgeName = new HashMap<>();
        private final Map<String, List<String>> lines = new java.util.concurrent.ConcurrentHashMap<>();

        Scripts(Path cardsfolder) {
            this.dir = cardsfolder;
            try (InputStream in = magicdosa.adapter.forge.CardKeys.class.getResourceAsStream("oracle-ids.tsv")) {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String l;
                while ((l = r.readLine()) != null) {
                    String[] f = l.split("\t");
                    if (!l.startsWith("#") && f.length >= 3 && f[0].equals("card")) {
                        forgeName.putIfAbsent(f[2], f[1]);
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String name(String oracleId) {
            return forgeName.get(oracleId);
        }

        /** The script lines of a card (all faces), or empty. */
        List<String> script(String name) {
            return lines.computeIfAbsent(name, n -> {
                Path sub = dir.resolve(String.valueOf(Character.toLowerCase(n.charAt(0))));
                String file = n.toLowerCase(Locale.ROOT).replaceAll("[',]", "").replaceAll("[^a-z0-9]+", "_") + ".txt";
                try {
                    Path p = sub.resolve(file);
                    if (Files.exists(p)) {
                        return Files.readAllLines(p, StandardCharsets.UTF_8);
                    }
                    if (Files.isDirectory(sub)) {
                        try (Stream<Path> files = Files.list(sub)) {
                            for (Path f : (Iterable<Path>) files::iterator) {
                                List<String> ls = Files.readAllLines(f, StandardCharsets.UTF_8);
                                if (!ls.isEmpty() && ls.stream().anyMatch(x -> x.equals("Name:" + n))) {
                                    return ls;
                                }
                            }
                        }
                    }
                    Path tokens = dir.resolveSibling("tokenscripts"); // tokens (Food Token) by their Name line
                    if (n.endsWith(" Token") && Files.isDirectory(tokens)) {
                        try (Stream<Path> files = Files.list(tokens)) {
                            for (Path f : (Iterable<Path>) files::iterator) {
                                List<String> ls = Files.readAllLines(f, StandardCharsets.UTF_8);
                                if (ls.stream().anyMatch(x -> x.equals("Name:" + n))) {
                                    return ls;
                                }
                            }
                        }
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                return List.of();
            });
        }

        /** Face {@code face} (1-based) lines. */
        List<String> face(String name, int face) {
            List<String> all = script(name);
            List<List<String>> faces = new ArrayList<>();
            faces.add(new ArrayList<>());
            for (String l : all) {
                if (l.startsWith("ALTERNATE")) {
                    faces.add(new ArrayList<>());
                } else {
                    faces.get(faces.size() - 1).add(l);
                }
            }
            return faces.get(face >= 1 && face <= faces.size() ? face - 1 : 0);
        }

        /** A colourless Eldrazi: Eldrazi with devoid or no coloured symbol in its cost (for Eldrazi Temple). */
        boolean colorlessEldrazi(String name) {
            String t = types(name, 1);
            if (t == null || !Arrays.asList(t.split(" ")).contains("Eldrazi")) {
                return false;
            }
            boolean devoid = false;
            String cost = "";
            for (String l : face(name, 1)) {
                devoid |= l.equals("K:Devoid");
                if (l.startsWith("ManaCost:")) {
                    cost = l.substring(9);
                }
            }
            return devoid || !cost.matches(".*[WUBRG].*");
        }

        String types(String name, int face) {
            for (String l : face(name, face)) {
                if (l.startsWith("Types:")) {
                    return l.substring(6).trim();
                }
            }
            return null;
        }

        /** Spell costs: the face's mana cost, with kicker added, and the warp cost. */
        List<ScriptCost> spellCosts(String name, int face) {
            List<ScriptCost> out = new ArrayList<>();
            List<String> f = face(name, face);
            String base = null;
            for (String l : f) {
                if (l.startsWith("ManaCost:")) {
                    base = l.substring(9).trim();
                }
            }
            if (base != null && !base.equals("no cost")) {
                out.add(new ScriptCost(shards(base), false));
            }
            for (String l : f) {
                if (l.startsWith("K:Kicker:") && base != null && !base.equals("no cost")) {
                    List<String> k = new ArrayList<>(shards(base));
                    k.addAll(shards(l.substring(9)));
                    out.add(new ScriptCost(k, false));
                } else if (l.startsWith("K:Warp:")) {
                    out.add(new ScriptCost(shards(l.substring(7)), false));
                }
            }
            return out;
        }

        /** Activated ability costs: keyword costs (equip, plot) and each non-mana AB's mana part. */
        List<ScriptCost> abilityCosts(String name) {
            List<ScriptCost> out = new ArrayList<>();
            for (String l : script(name)) {
                if (l.startsWith("K:Companion")) {
                    out.add(new ScriptCost(List.of("3"), false)); // the companion special action (CR 702.139c)
                }
                if (l.startsWith("K:Equip:") || l.startsWith("K:Plot:")) {
                    out.add(new ScriptCost(shards(l.substring(l.indexOf(':', 2) + 1)), false));
                }
                String ab = null;
                if (l.startsWith("A:AB$") || l.contains(":AB$")) {
                    ab = l;
                }
                if (ab != null && !ab.matches(".*AB\\$ ?Mana\\b.*")) {
                    int i = ab.indexOf("Cost$");
                    if (i >= 0) {
                        String c = ab.substring(i + 5).split("\\|")[0].trim();
                        List<String> sh = shards(c);
                        boolean uses = Arrays.asList(c.split(" ")).contains("T") || c.contains("<1/CARDNAME>");
                        if (!sh.isEmpty()) {
                            out.add(new ScriptCost(sh, uses));
                        }
                    }
                }
            }
            return out;
        }
    }

    /** Mana symbols of a Forge cost string ("1 U U", "X W", "BP", "GW"); other parts (T, Sac<..>) are skipped. */
    static List<String> shards(String cost) {
        List<String> out = new ArrayList<>();
        for (String t : cost.trim().split("\\s+")) {
            if (t.matches("[0-9]+|X|[WUBRGC]|[WUBRG]P|[WUBRG]{2}|[WUBRG]/[WUBRG]|[WUBRG]/P")) {
                out.add(t.replace("/", ""));
            }
        }
        return out;
    }

    /**
     * The cost to enumerate for a payment of {@code paid} mana: the script cost that matches the amount (exactly, or with
     * X), with the generic part set so the total is what was paid; Phyrexian symbols paid with life in the log stay
     * Phyrexian (the new payment would offer both). Null when nothing fits ({@code approx[0]} set when the generic part
     * was adjusted for a reduction or a raise).
     */
    static Cost cost(List<ScriptCost> candidates, int paid, List<String> paidColors, boolean[] approx) {
        ScriptCost pick = null;
        for (ScriptCost c : candidates) {
            int min = c.minTotal();
            boolean fits = c.hasX() ? min - c.phyrexian() <= paid : (min - c.phyrexian() <= paid && paid <= min);
            if (fits && (pick == null || (!c.hasX() && pick.hasX()))) {
                pick = c;
            }
        }
        boolean adjusted = false;
        if (pick == null) {
            if (candidates.isEmpty()) {
                return null;
            }
            pick = candidates.get(0);
            adjusted = true;
        }
        List<Integer> specific = new ArrayList<>();
        List<Integer> phy = new ArrayList<>();
        int printedGeneric = 0;
        for (String s : pick.shards()) {
            if (s.matches("[0-9]+")) {
                printedGeneric += Integer.parseInt(s);
            } else if (s.equals("X")) {
                // X: in the generic part below
            } else if (s.length() == 2 && s.endsWith("P")) {
                phy.add(bits(s.substring(0, 1)));
            } else {
                specific.add(bits(s));
            }
        }
        int generic;
        if (adjusted) {
            if (specific.size() > paid) { // an alternative cost: only what was paid
                specific.clear();
                for (String c : paidColors) {
                    specific.add(bits(c));
                }
            }
            generic = Math.max(0, paid - specific.size());
            phy.clear();
            approx[0] = true;
        } else if (pick.hasX()) {
            generic = paid - specific.size(); // Phyrexian with X does not occur in the four decks
            approx[0] |= !phy.isEmpty();
        } else {
            generic = printedGeneric;
        }
        return new Cost(specific, phy, generic);
    }

    // --- logs -------------------------------------------------------------------------------------------------------

    /** Casts and activations not measured, by reason, over the run. */
    static final Map<String, java.util.concurrent.atomic.AtomicLong> SKIPPED = new java.util.concurrent.ConcurrentHashMap<>();

    static final boolean DETAIL = Boolean.getBoolean("survey.detail");

    static void skip(String why, String what) {
        if (DETAIL) {
            skip(why + ": " + what);
        }
        skip(why);
    }

    static void skip(String why) {
        SKIPPED.computeIfAbsent(why, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    }

    /** The payments of one game, both agent seats. */
    static List<Payment> game(List<LogRecord> records, String dataset, Scripts scripts) {
        return game(records, dataset, scripts, null);
    }

    /** What one measured payment was computed from: its sources and cost (for other tools on the same reading). */
    interface PaymentSink {
        void accept(Payment payment, List<Group> groups, Cost cost, String card);
    }

    /** As {@link #game(List, String, Scripts)}; {@code sink}, when given, also gets each payment's sources and cost. */
    static List<Payment> game(List<LogRecord> records, String dataset, Scripts scripts, PaymentSink sink) {
        List<Payment> out = new ArrayList<>();
        LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElse(null);
        if (h == null) {
            return out;
        }
        Map<Integer, String> decks = new HashMap<>();
        for (MatchPlayer p : h.getPlayersList()) {
            decks.put(p.getSeat(), p.getDeckName());
        }
        for (int seat : h.getAgentSeatsList()) {
            Observation last = null;
            Map<Long, GameObject> seen = new HashMap<>();   // objects by id, last seen
            Map<Long, Integer> labyrinth = new HashMap<>(); // Ugin's Labyrinth: most mana one activation made
            java.util.Set<Long> activated = new java.util.LinkedHashSet<>(); // mana abilities used since the last cast
            String window = "";
            for (LogRecord r : records) {
                if (r.hasDecision() && r.getDecision().getRequest().getSeat() == seat
                        && r.getDecision().getRequest().getDecisionId() != 0) {
                    DecisionRecord d = r.getDecision();
                    Observation o = d.getRequest().getObservation();
                    for (GameObject g : o.getObjectsList()) {
                        seen.put(g.getId(), g);
                    }
                    if (d.getRequest().getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                        last = o;
                    }
                } else if (r.hasEvent() && r.getEvent().getViewerSeat() == seat) {
                    Event e = r.getEvent();
                    String now = e.getTurn() + "/" + e.getStep();
                    if (!now.equals(window)) {
                        activated.clear(); // mana empties between steps: an earlier step's taps are not for this cast
                        window = now;
                    }
                    if (e.hasActivateManaAbility() && e.getActivateManaAbility().getSeat() == seat) {
                        activated.add(e.getActivateManaAbility().getSourceId());
                        int made = e.getActivateManaAbility().getProducedList().stream().mapToInt(u -> u.getAmount()).sum();
                        labyrinth.merge(e.getActivateManaAbility().getSourceId(), made, Math::max);
                    }
                    List<ManaPayment> payment = null;
                    String what = null;
                    List<ScriptCost> costs = null;
                    long usedSource = 0;
                    boolean creature = false;
                    boolean legendary = false;
                    boolean convoke = false;
                    Long xAnnounced = null;
                    if (e.hasCastSpell() && e.getCastSpell().getSeat() == seat) {
                        var c = e.getCastSpell();
                        payment = c.getPaymentList();
                        String name = scripts.name(c.getSpell().getCard().getOracleId());
                        int face = Math.max(1, c.getSpell().getCard().getFace());
                        if (name != null) {
                            what = name + (face > 1 ? " (face " + face + ")" : "");
                            costs = scripts.spellCosts(name, face);
                            if (c.getSpell().getCastMethod().hasKeyword()) {
                                var kw = c.getSpell().getCastMethod().getKeyword();
                                if (!kw.getParamsList().isEmpty() && kw.getParams(0).startsWith("{")) {
                                    // the keyword's cost first; the face's costs stay (a card cast later from exile after warp
                                    // keeps the warp key but pays its mana cost)
                                    List<ScriptCost> both = new ArrayList<>();
                                    both.add(new ScriptCost(braces(kw.getParams(0)), false));
                                    both.addAll(costs);
                                    costs = both;
                                    what += " [" + kw.getName() + "]";
                                }
                            }
                            String t = scripts.types(name, face);
                            creature = t != null && t.contains("Creature");
                            legendary = t != null && t.contains("Legendary");
                            convoke = scripts.face(name, face).contains("K:Convoke");
                            xAnnounced = c.hasX() ? c.getX() : null;
                        }
                    } else if (e.hasActivateAbility() && e.getActivateAbility().getSeat() == seat) {
                        var a = e.getActivateAbility();
                        payment = a.getPaymentList();
                        AbilityKey k = a.getAbility();
                        GameObject src = seen.get(a.getSourceId());
                        String name = src == null ? null : nameOf(src, scripts); // tokens: by their name
                        String kwCost = !k.hasKeyword() ? null : k.getKeyword().getParamsList().stream()
                            .filter(x -> x.startsWith("{")).findFirst().orElse(null); // typecycling: [Swamp, {1}]
                        if (kwCost != null) {
                            costs = List.of(new ScriptCost(braces(kwCost), false));
                            what = (name == null ? "?" : name) + " [" + k.getKeyword().getName() + "]";
                        } else {
                            if (k.hasPrinted() && scripts.name(k.getPrinted().getOracleId()) != null) {
                                name = scripts.name(k.getPrinted().getOracleId());
                            }
                            if (name != null) {
                                costs = scripts.abilityCosts(name);
                                what = name + " (ability)";
                            }
                        }
                        usedSource = a.getSourceId();
                    }
                    if (payment == null) {
                        continue;
                    }
                    java.util.Set<Long> tappedForIt = new java.util.HashSet<>(activated);
                    activated.clear();
                    int paid = 0;
                    List<String> paidColors = new ArrayList<>();
                    for (ManaPayment m : payment) {
                        if (m.hasPool()) {
                            paid += m.getPool().getAmount();
                            for (int i = 0; i < m.getPool().getAmount(); i++) {
                                paidColors.add(m.getPool().getColor());
                            }
                        } else if (m.hasAbility()) {
                            for (var u : m.getAbility().getProducedList()) {
                                paid += u.getAmount();
                                for (int i = 0; i < u.getAmount(); i++) {
                                    paidColors.add(u.getColor());
                                }
                            }
                        }
                    }
                    if (paid == 0 && !convoke) {
                        skip("no mana paid", what);
                        continue;
                    }
                    if (last == null || what == null) {
                        skip(last == null ? "no priority decision before it" : "card or ability not found");
                        continue;
                    }
                    boolean[] approx = {false};
                    int total = paid;
                    if (convoke && xAnnounced != null && costs != null) {
                        // the cost with the announced X (convoke pays part of it by tapping creatures, not with mana;
                        // other spells use the mana paid: March of Otherworldly Light pays part of X by exiling cards)
                        final long xv = xAnnounced;
                        total = costs.stream().filter(ScriptCost::hasX).findFirst()
                            .map(c -> c.minTotal() + (int) xv).orElse(paid);
                    }
                    Cost cost = cost(costs == null ? List.of() : costs, total, paidColors, approx);
                    if (cost == null) {
                        skip("no mana cost in the script", what);
                        continue;
                    }
                    if (costs.stream().anyMatch(ScriptCost::usesSource)) {
                        // the ability taps or uses up its own source: it cannot pay for itself
                        usedSource = usedSource == 0 ? -1 : usedSource;
                    } else {
                        usedSource = 0;
                    }
                    String cardName = what.replaceAll(" \\(.*|\\s\\[.*", "");
                    List<Group> groups = groups(last, seat, scripts, scripts.colorlessEldrazi(cardName), creature, legendary,
                        convoke, seen, labyrinth, usedSource, tappedForIt, approx);
                    Ways w = enumerate(groups, cost);
                    if (w.raw() == 0) {
                        // the sources read from the observation do not pay it (e.g. mana from a source that left)
                        approx[0] = true;
                        skip("measured, but the sources read do not pay it (approximate)", what + " " + cost.text());
                        if (DETAIL) {
                            System.err.println("UNPAYABLE " + h.getGameId() + " t" + e.getTurn() + " " + what + " " + cost.text()
                                + " paid " + paidColors + " sources " + describe(groups) + " pool "
                                + last.getPlayersList().stream().filter(x -> x.getSeat() == seat).findFirst()
                                    .map(x -> x.getManaPoolList().toString().replace('\n', ' ')).orElse(""));
                        }
                    }
                    Path3 a = stepwise(groups, cost);
                    boolean exc = groups.stream().anyMatch(g -> g.opts().stream().anyMatch(Opt::exception));
                    Payment measured = new Payment(dataset, decks.getOrDefault(seat, "?"), h.getGameId(), e.getTurn(),
                        what, cost.text(), cost.total(), describe(groups), w.merged(), w.strict(), w.raw(), w.physical(),
                        a.steps(), a.asked(), a.candidates(), approx[0], exc);
                    out.add(measured);
                    if (sink != null) {
                        sink.accept(measured, groups, cost, cardName);
                    }
                }
            }
        }
        return out;
    }

    /** "{1}{U}" -> ["1", "U"]; hybrid / Phyrexian "{G/P}" -> "GP". */
    static List<String> braces(String text) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^}]*)\\}").matcher(text);
        while (m.find()) {
            out.add(m.group(1).replace("/", ""));
        }
        return out;
    }

    /**
     * The seat's sources at the cast, grouped by identical options: untapped sources, plus the sources of the pool's
     * mana (tapped for this cast in advance, put back), plus pool mana of no such source.
     */
    static List<Group> groups(Observation o, int seat, Scripts scripts, boolean colorlessEldrazi, boolean creatureSpell,
                              boolean legendarySpell, boolean convoke, Map<Long, GameObject> seen, Map<Long, Integer> labyrinth, long usedSource,
                              java.util.Set<Long> tappedForIt, boolean[] approx) {
        java.util.Set<String> landTypes = new java.util.HashSet<>();
        boolean untappedCreature = false;
        int foods = 0;
        Map<Long, GameObject> mine = new LinkedHashMap<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == seat) {
                mine.put(g.getId(), g);
                String t = typesOf(g, scripts);
                if (t != null) {
                    if (t.contains("Land")) {
                        landTypes.addAll(Arrays.asList(t.split(" ")));
                    }
                    if (t.contains("Creature") && !g.getTapped()) {
                        untappedCreature = true;
                    }
                    if (Arrays.asList(t.split(" ")).contains("Food")) {
                        foods++;
                    }
                }
            }
        }
        PlayerState me = null;
        for (PlayerState p : o.getPlayersList()) {
            if (p.getSeat() == seat) {
                me = p;
            }
        }
        boolean wu = false;
        for (GameObject g : mine.values()) {
            String n = nameOf(g, scripts);
            List<Opt> os = "Mystic Gate".equals(n) ? null : options(n, typesOf(g, scripts), g.toBuilder().setTapped(false)
                .build(), new Ctx(landTypes, 0, false, false, false, false), labyrinth);
            if (os != null && os.stream().anyMatch(x -> (x.mask() & bits("WU")) != 0 && !x.exception())) {
                wu = true;
            }
        }
        Ctx ctx = new Ctx(landTypes, me == null ? 0 : me.getLandsPlayedThisTurn(), creatureSpell, colorlessEldrazi,
            untappedCreature, wu, legendarySpell, convoke, foods);
        int geese = 0; // Gilded Geese past the number of Foods have nothing to sacrifice
        Map<String, Group> byLabel = new TreeMap<>();
        Map<String, Map<String, Integer>> names = new TreeMap<>();
        // put back: the sources whose mana abilities the seat used in this step since its last cast (including one
        // that fed a filter, whose mana is not in the pool), and the sources of pool mana that are tapped now
        java.util.Set<Long> putBack = new java.util.HashSet<>();
        java.util.Set<Long> candidates = new java.util.LinkedHashSet<>(tappedForIt);
        if (me != null) {
            for (PoolMana m : me.getManaPoolList()) {
                candidates.add(m.getSourceId());
            }
        }
        for (long id : candidates) {
            GameObject src = mine.get(id);
            if (id == usedSource || id == 0) {
                continue;
            }
            if (src != null && src.getTapped()) {
                putBack.add(id);
            } else if (src == null && seen.containsKey(id) && seen.get(id).getToken()
                    && options(nameOf(seen.get(id), scripts), null, seen.get(id), ctx, labyrinth) != null) {
                putBack.add(id); // a sacrificed Eldrazi Spawn / Scion: put back
                mine.putIfAbsent(id, seen.get(id));
            }
        }
        // a Gilded Goose put back sacrificed a Food for that mana: the Food is back too
        int foodsBack = (int) putBack.stream().filter(id -> mine.containsKey(id)
            && "Gilded Goose".equals(nameOf(mine.get(id), scripts))).count();
        if (foodsBack > 0) {
            ctx = new Ctx(ctx.landTypes(), ctx.landsPlayed(), ctx.creatureSpell(), ctx.colorlessEldrazi(),
                ctx.untappedCreature(), ctx.whiteOrBlueSource(), ctx.legendarySpell(), ctx.convoke(), foods + foodsBack);
            foods += foodsBack;
        }
        List<PoolMana> fixed = new ArrayList<>();
        if (me != null) {
            for (PoolMana m : me.getManaPoolList()) {
                if (!putBack.contains(m.getSourceId())) {
                    fixed.add(m);
                }
            }
        }
        for (GameObject g : mine.values()) {
            if (g.getId() == usedSource) {
                continue;
            }
            GameObject view = putBack.contains(g.getId()) ? g.toBuilder().setTapped(false).build() : g;
            String name = underBloodMoon(nameOf(g, scripts), typesOf(g, scripts), scripts);
            Ctx own = ctx;
            if ("Gilded Goose".equals(name) && !view.getTapped() && !view.getSummoningSick() && ++geese > foods) {
                own = new Ctx(ctx.landTypes(), ctx.landsPlayed(), ctx.creatureSpell(), ctx.colorlessEldrazi(),
                    ctx.untappedCreature(), ctx.whiteOrBlueSource(), ctx.legendarySpell(), ctx.convoke(), 0);
            }
            List<Opt> opts = options(name, typesOf(g, scripts), view, own, labyrinth);
            if (opts == null) {
                continue;
            }
            String key = optsLabel(opts);
            byLabel.computeIfAbsent(key, k -> new Group(k, opts, new ArrayList<>())).ids().add(g.getId());
            names.computeIfAbsent(key, k -> new TreeMap<>()).merge(shortName(name), 1, Integer::sum);
        }
        for (PoolMana m : fixed) {
            int mask = bits(m.getColor());
            for (int i = 0; i < m.getAmount(); i++) {
                String key = "pool " + m.getColor() + m.getRestriction();
                byLabel.computeIfAbsent(key, k -> new Group(k, List.of(new Opt(mask, 1, false, "")), new ArrayList<>()))
                    .ids().add(-1L);
                names.computeIfAbsent(key, k -> new TreeMap<>()).merge("pool " + m.getColor(), 1, Integer::sum);
            }
        }
        List<Group> out = new ArrayList<>();
        for (var e : byLabel.entrySet()) {
            StringBuilder label = new StringBuilder();
            for (var n : names.get(e.getKey()).entrySet()) {
                if (label.length() > 0) {
                    label.append(" + ");
                }
                label.append(n.getKey()).append(n.getValue() > 1 ? "×" + n.getValue() : "");
            }
            out.add(new Group(label.toString(), e.getValue().opts(), e.getValue().ids()));
        }
        return out;
    }

    /**
     * Blood Moon (Rakdos Midrange): a nonbasic land whose current types gained Mountain lost its printed abilities and
     * taps for {R} only, so it is read by its types, not by its name (City of Brass, Blackcleave Cliffs, Verges...).
     */
    static String underBloodMoon(String name, String nowTypes, Scripts scripts) {
        if (name == null || nowTypes == null) {
            return name;
        }
        List<String> now = Arrays.asList(nowTypes.split(" "));
        String printed = scripts == null ? null : scripts.types(name, 1);
        return blooded(now, printed == null ? null : Arrays.asList(printed.split(" "))) ? "" : name;
    }

    static boolean blooded(List<String> now, List<String> printed) {
        return now.contains("Land") && now.contains("Mountain") && !now.contains("Basic") && printed != null
            && !printed.contains("Mountain");
    }

    private static String optsLabel(List<Opt> opts) {
        StringBuilder sb = new StringBuilder();
        for (Opt o : opts) {
            sb.append("|").append(o.type());
        }
        return sb.toString();
    }

    private static String shortName(String name) {
        return name == null || name.isEmpty() ? "?" : name.replaceAll(",.*", "");
    }

    static String nameOf(GameObject g, Scripts scripts) {
        if (g.hasCharacteristics() && !g.getCharacteristics().getName().isEmpty()) {
            return g.getCharacteristics().getName();
        }
        return g.getOracleId().isEmpty() ? null : scripts.name(g.getOracleId());
    }

    static String typesOf(GameObject g, Scripts scripts) {
        if (g.hasCharacteristics() && g.getCharacteristics().getTypesCount() > 0) {
            return String.join(" ", g.getCharacteristics().getTypesList());
        }
        String n = g.getOracleId().isEmpty() ? null : scripts.name(g.getOracleId());
        return n == null ? null : scripts.types(n, Math.max(1, g.getFace()));
    }

    static String describe(List<Group> groups) {
        StringBuilder sb = new StringBuilder();
        for (Group g : groups) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(g.label()).append(" [").append(optsLabel(g.opts()).substring(1)).append("]");
        }
        return sb.toString();
    }

    // --- report -----------------------------------------------------------------------------------------------------

    record Dist(int n, double mean, double median, double p99, double max, double asked) {}

    static Dist dist(List<Double> values) {
        if (values.isEmpty()) {
            return new Dist(0, 0, 0, 0, 0, 0);
        }
        List<Double> v = new ArrayList<>(values);
        v.sort(Double::compare);
        double sum = 0;
        int asked = 0;
        for (double x : v) {
            sum += x;
            if (x >= 2) {
                asked++;
            }
        }
        return new Dist(v.size(), sum / v.size(), quantile(v, 0.5), quantile(v, 0.99), v.get(v.size() - 1),
            (double) asked / v.size());
    }

    static double quantile(List<Double> sorted, double q) {
        int i = (int) Math.ceil(q * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, i)));
    }

    static String costBucket(int size) {
        return size >= 5 ? "5+" : String.valueOf(size);
    }

    static List<String> tables(List<Payment> all) {
        List<String> out = new ArrayList<>();
        Map<String, List<Payment>> byGroup = new TreeMap<>();
        for (Payment p : all) {
            byGroup.computeIfAbsent(p.dataset() + "\t" + p.deck(), k -> new ArrayList<>()).add(p);
            byGroup.computeIfAbsent(p.dataset() + "\t" + p.deck() + "\tcost " + costBucket(p.costSize()),
                k -> new ArrayList<>()).add(p);
        }
        out.add("| set | deck | cost | payments | B merged mean | median | p99 | max | B asked | B strict mean / max"
            + " | ways (minimal, by option group) mean / max | ways (by object) mean / max | A′ steps | A′ asked steps"
            + " | A′ candidates / asked step | approx |");
        out.add("| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |");
        for (var e : byGroup.entrySet()) {
            String[] k = e.getKey().split("\t");
            List<Payment> ps = e.getValue();
            Dist b = dist(ps.stream().map(p -> (double) p.merged()).toList());
            Dist s = dist(ps.stream().map(p -> (double) p.strict()).toList());
            Dist raw = dist(ps.stream().map(p -> (double) p.raw()).toList());
            Dist phys = dist(ps.stream().map(p -> (double) p.physical()).toList());
            double steps = ps.stream().mapToDouble(Payment::aSteps).average().orElse(0);
            double asked = ps.stream().mapToDouble(Payment::aAsked).average().orElse(0);
            double cands = ps.stream().mapToDouble(Payment::aCandidates).sum();
            double askedSum = ps.stream().mapToDouble(Payment::aAsked).sum();
            long approx = ps.stream().filter(Payment::approximate).count();
            out.add(String.format(Locale.ROOT,
                "| %s | %s | %s | %d | %.2f | %.0f | %.0f | %.0f | %.1f%% | %.2f / %.0f | %.2f / %.0f | %.2f / %.0f | %.2f | %.2f | %.2f | %d |",
                k[0], k[1], k.length > 2 ? k[2].substring(5) : "all", ps.size(), b.mean(), b.median(), b.p99(), b.max(),
                100 * b.asked(), s.mean(), s.max(), raw.mean(), raw.max(), phys.mean(), phys.max(), steps, asked,
                askedSum == 0 ? 0 : cands / askedSum, approx));
        }
        return out;
    }

    static List<String> top(List<Payment> all, int n) {
        List<Payment> sorted = new ArrayList<>(all);
        sorted.sort((a, b) -> a.merged() != b.merged() ? Integer.compare(b.merged(), a.merged())
            : Long.compare(b.physical(), a.physical()));
        List<String> out = new ArrayList<>();
        out.add("| # | set | deck | game | turn | spell / ability | cost | sources (untapped, before paying) | B merged"
            + " | B strict | ways by type / by object | A′ asked steps | A′ cand. / asked step |");
        out.add("| ---: | --- | --- | --- | ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: |");
        java.util.Set<String> shown = new java.util.HashSet<>();
        int i = 0;
        for (Payment p : sorted) {
            String sig = p.deck() + p.what() + p.cost() + p.sources();
            if (!shown.add(sig)) {
                continue; // the same configuration once
            }
            out.add(String.format(Locale.ROOT, "| %d | %s | %s | %s | %d | %s | %s | %s | %d | %d | %d / %d | %.2f | %.2f |",
                ++i, p.dataset(), p.deck(), p.gameId(), p.turn(), p.what(), p.cost(), p.sources(), p.merged(),
                p.strict(), p.raw(), p.physical(), p.aAsked(), p.aAsked() == 0 ? 0 : p.aCandidates() / p.aAsked()));
            if (i == n) {
                break;
            }
        }
        return out;
    }

    public static void main(String[] args) throws IOException {
        Path cards = Path.of("res/cardsfolder");
        Path out = null;
        Path csv = null;
        int top = 10;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        List<String[]> inputs = new ArrayList<>(); // {label, path}
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--cards" -> cards = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--csv" -> csv = Path.of(args[++i]);
                case "--top" -> top = Integer.parseInt(args[++i]);
                case "--threads" -> threads = Integer.parseInt(args[++i]);
                default -> {
                    String a = args[i];
                    int eq = a.indexOf('=');
                    inputs.add(eq > 1 ? new String[] {a.substring(0, eq), a.substring(eq + 1)} : new String[] {"run", a});
                }
            }
        }
        if (inputs.isEmpty() || !Files.isDirectory(cards)) {
            System.err.println("usage: ManaPaymentSurvey --cards res/cardsfolder [--out report.md] [--csv rows.tsv]"
                + " [--top N] [--threads N] label=<log dir>...");
            System.exit(2);
        }
        Scripts scripts = new Scripts(cards);
        List<Payment> all = java.util.Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> logs = new TreeMap<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (String[] in : inputs) {
            List<Path> files;
            try (Stream<Path> s = Files.walk(Path.of(in[1]))) {
                files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
            }
            logs.merge(in[0], files.size(), Integer::sum);
            for (Path f : files) {
                futures.add(pool.submit(() -> {
                    try {
                        List<Payment> ps = game(LogText.read(f), in[0], scripts);
                        all.addAll(ps);
                    } catch (IOException e) {
                        System.err.println("unreadable " + f + ": " + e);
                    }
                }));
            }
        }
        for (var fu : futures) {
            try {
                fu.get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        pool.shutdown();
        List<String> lines = new ArrayList<>();
        lines.add("Logs: " + logs + ". Payments: " + all.size() + ". Not measured / notes: " + SKIPPED + ".");
        lines.add("");
        lines.addAll(tables(all));
        lines.add("");
        lines.add("Top " + top + " by B merged candidates (one row per deck, spell, cost and source configuration):");
        lines.add("");
        lines.addAll(top(all, top));
        lines.forEach(System.out::println);
        if (out != null) {
            Files.write(out, lines, StandardCharsets.UTF_8);
        }
        if (csv != null) {
            List<String> rows = new ArrayList<>();
            rows.add("set\tdeck\tgame\tturn\twhat\tcost\tsize\tsources\tmerged\tstrict\traw\tphysical\taSteps\taAsked"
                + "\taCandidates\tapprox\texceptionAvailable");
            for (Payment p : all) {
                rows.add(String.join("\t", p.dataset(), p.deck(), p.gameId(), String.valueOf(p.turn()), p.what(),
                    p.cost(), String.valueOf(p.costSize()), p.sources(), String.valueOf(p.merged()),
                    String.valueOf(p.strict()), String.valueOf(p.raw()), String.valueOf(p.physical()),
                    String.format(Locale.ROOT, "%.3f", p.aSteps()), String.format(Locale.ROOT, "%.3f", p.aAsked()),
                    String.format(Locale.ROOT, "%.3f", p.aCandidates()), String.valueOf(p.approximate()),
                    String.valueOf(p.exceptionAvailable())));
            }
            Files.write(csv, rows, StandardCharsets.UTF_8);
        }
    }
}
