package magicdosa.adapter.forge;

import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.cost.CostPart;
import forge.game.cost.CostPayLife;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The mana sources a payment may use and the exact payability check over them (mana payment A′, 2026-12-01 directive;
 * docs/mana-payment.md). Read-only: nothing here activates an ability or changes the pool.
 *
 * <p>A payment source is a mana ability on the battlefield that can be activated now and makes mana the paid-for spell
 * or ability may spend. A filter (a mana cost of its own and nothing else: Mystic Gate, planning decision 3) is a
 * source whose own cost the other sources pay; a mana ability with a mana cost and another change stays a priority
 * action only. A source the
 * paid-for action taps or sacrifices as a cost (Monumental Henge's own {T}) is left out. Extension points, not
 * implemented (docs/mana-payment.md "확장 지점"): convoke and improvise (creatures tapped for a cost: Forge's cost
 * adjustment before the payment), a source competing with another cost of the action (tapping an untapped creature),
 * the same Food or other permanent consumed by two sources' costs, alternative costs that choose cards.
 */
public final class ManaSources {
    private ManaSources() {}

    private static final byte[] TYPES = ManaAtom.MANATYPES; // W U B R G C
    private static final String LETTERS = "WUBRGC";

    /** One usable mana ability of a source for one payment. */
    public static final class Use {
        public final Card card;
        public final SpellAbility ability;
        /** Colours one unit can be (ManaSolver bits). */
        public final int colors;
        public final int amount;
        public final int life;
        /** Not mana-only (the ability changes something besides the mana: Fiery Islet's life). */
        public final boolean exception;
        /** The mana the ability itself costs (a filter, Mystic Gate's {W/U}: paid from the other sources); empty if none. */
        public final List<ManaSolver.Need> input;

        Use(Card card, SpellAbility ability, int colors, int amount, int life, boolean exception, List<ManaSolver.Need> input) {
            this.card = card;
            this.ability = ability;
            this.colors = colors;
            this.amount = amount;
            this.life = life;
            this.exception = exception;
            this.input = input;
        }

        ManaSolver.Option option() {
            return new ManaSolver.Option(colors, amount, life, input);
        }
    }

    /**
     * The sources {@code p} may pay {@code paidFor} with now: per card, its usable mana abilities (a card is used once,
     * by one of them). {@code paidFor} null: for no particular payment (restrictions not applied).
     */
    public static List<Use> uses(Player p, SpellAbility paidFor) {
        Snapshot snap = SNAPSHOT.get();
        if (snap != null && snap.player == p) {
            List<Use> cached = snap.uses(paidFor);
            if (CHECK_CACHE) {
                List<Use> full = usesUncached(p, paidFor);
                CACHE_CHECKS.increment();
                if (!useKeys(full).equals(useKeys(cached))) {
                    CACHE_MISMATCHES.increment();
                    System.out.println("mana uses cache check: different for " + paidFor + ": full " + useKeys(full)
                        + " / cached " + useKeys(cached));
                }
                return full;
            }
            return cached;
        }
        return usesUncached(p, paidFor);
    }

    private static List<Use> usesUncached(Player p, SpellAbility paidFor) {
        List<Use> out = new ArrayList<>();
        Card own = paidFor == null ? null : paidFor.getHostCard();
        boolean ownUsed = ownUsed(paidFor);
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (ownUsed && own != null && c.getId() == own.getId()) {
                continue;
            }
            for (SpellAbility ma : c.getManaAbilities()) {
                Use u = use(p, c, ma, paidFor);
                if (u != null) {
                    out.add(u);
                }
            }
        }
        return sharedSacrifices(p, paidFor, ownUsed ? own : null, out);
    }

    /**
     * Sources that sacrifice another permanent (Gilded Goose: {T}, Sacrifice a Food) share the permanents they may
     * sacrifice: as many cards keep such a use as there are permanents left to sacrifice, after the ones the paid-for
     * action itself sacrifices (a Food's own "{2}, {T}, Sacrifice this"). Counting each Goose on its own offered payments
     * Forge refused (convoke-1207 M: two Geese, one Food; cvm-0-g3 D531, cvm-4-g1 D1147 Food Token, cvm-0-g1 D253
     * Birthing Ritual). Kept: the first cards in battlefield order; the others' uses of that cost are left out.
     */
    static List<Use> sharedSacrifices(Player p, SpellAbility paidFor, Card ownSacrificed, List<Use> uses) {
        Map<String, Integer> left = new LinkedHashMap<>();
        Map<String, java.util.Set<Integer>> cards = new LinkedHashMap<>();
        List<Use> out = new ArrayList<>();
        for (Use u : uses) {
            forge.game.cost.CostSacrifice sac = sacrificeOther(u.ability);
            if (sac == null) {
                out.add(u);
                continue;
            }
            String key = sac.getType() + "/" + sac.getAbilityAmount(u.ability);
            int amount = Math.max(1, sac.getAbilityAmount(u.ability));
            left.computeIfAbsent(key, k -> available(p, sac, u, paidFor, ownSacrificed) / amount);
            java.util.Set<Integer> admitted = cards.computeIfAbsent(key, k -> new java.util.HashSet<>());
            if (admitted.contains(u.card.getId()) || admitted.size() < left.get(key)) {
                admitted.add(u.card.getId());
                out.add(u);
            }
        }
        return out;
    }

    /** The sacrifice of another permanent among {@code ma}'s costs, or null. */
    private static forge.game.cost.CostSacrifice sacrificeOther(SpellAbility ma) {
        if (ma.getPayCosts() == null) {
            return null;
        }
        for (CostPart part : ma.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice s && !s.payCostFromSource()) {
                return s;
            }
        }
        return null;
    }

    /** Permanents {@code u}'s sacrifice may take, less those the paid-for action sacrifices itself. */
    private static int available(Player p, forge.game.cost.CostSacrifice sac, Use u, SpellAbility paidFor, Card ownSacrificed) {
        forge.game.card.CardCollection valid = forge.game.card.CardLists.getValidCards(p.getCardsIn(ZoneType.Battlefield),
            sac.getType().split(";"), p, u.card, u.ability);
        if (ownSacrificed != null && paidFor.getPayCosts().getCostParts().stream()
                .anyMatch(c -> c instanceof forge.game.cost.CostSacrifice s && s.payCostFromSource())) {
            valid.remove(ownSacrificed);
        }
        int n = valid.size();
        if (paidFor != null && paidFor.getPayCosts() != null) {
            for (CostPart part : paidFor.getPayCosts().getCostParts()) {
                if (part instanceof forge.game.cost.CostSacrifice s && !s.payCostFromSource()) {
                    // the action's own sacrifice may take the same permanents (Cauldron Familiar's Food)
                    forge.game.card.CardCollection theirs = forge.game.card.CardLists.getValidCards(valid,
                        s.getType().split(";"), p, paidFor.getHostCard(), paidFor);
                    if (!theirs.isEmpty()) {
                        n -= Math.max(1, s.getAbilityAmount(paidFor));
                    }
                }
            }
        }
        return Math.max(0, n);
    }

    /** Whether {@code ma} has a mana cost of its own (a filter: Mystic Gate). */
    public static boolean filter(SpellAbility ma) {
        return ma.getPayCosts() != null && ma.getPayCosts().hasManaCost();
    }

    /**
     * A filter that does nothing but turn mana into other mana (planning decision 3, 12-01: Mystic Gate): costs {T} and
     * mana only, no other effect, no tap trigger. Not a priority action; a payment source whose own mana cost is asked
     * next in the payment.
     */
    public static boolean filterOnly(SpellAbility ma) {
        if (!ma.isManaAbility() || !filter(ma)) {
            return false;
        }
        for (CostPart part : ma.getPayCosts().getCostParts()) {
            if (!(part instanceof forge.game.cost.CostTap || part instanceof forge.game.cost.CostPartMana)) {
                return false;
            }
        }
        return AgentPlayerController.onlyMana(ma);
    }

    private static Use use(Player p, Card c, SpellAbility ma, SpellAbility paidFor) {
        ma.setActivatingPlayer(p);
        if (filter(ma) && !filterOnly(ma) || !ma.canPlay()) {
            return null; // a filter with another change or cost stays a priority action only
        }
        int colors = 0;
        for (int i = 0; i < TYPES.length; i++) {
            if (produces(ma, String.valueOf(LETTERS.charAt(i)), paidFor, c, TYPES[i])) {
                colors |= TYPES[i];
            }
        }
        if (colors == 0) {
            return null;
        }
        return finish(p, c, ma, colors);
    }

    /** A usable mana ability's {@link Use} once its colours are known: amount, life, own mana cost, exception. */
    private static Use finish(Player p, Card c, SpellAbility ma, int colors) {
        int amount = Math.max(1, ma.amountOfManaGenerated(true));
        int life = 0;
        if (ma.getPayCosts() != null) {
            for (CostPart part : ma.getPayCosts().getCostParts()) {
                if (part instanceof CostPayLife pl) {
                    life += Math.max(1, pl.getAbilityAmount(ma));
                }
            }
        }
        List<ManaSolver.Need> input = List.of();
        if (filter(ma)) {
            forge.game.cost.CostPartMana part = ma.getPayCosts().getCostMana();
            input = part == null ? List.of() : needs(new ManaCostBeingPaid(part.getManaCostFor(ma)), p.getManaPool());
        }
        return new Use(c, ma, colors, amount, life, !AgentPlayerController.manaOnly(ma) && !filterOnly(ma), input);
    }

    /** Whether some part of the mana ability makes {@code letter} now that {@code paidFor} may spend. */
    private static boolean produces(SpellAbility ma, String letter, SpellAbility paidFor, Card host, byte color) {
        for (SpellAbility part = ma; part != null; part = part.getSubAbility()) {
            if (part.getManaPart() != null && part.metConditions() && part.getManaPart().canProduce(letter, part)
                    && (paidFor == null || (part.getManaPart().meetsManaRestrictions(paidFor)
                        && paidFor.allowsPayingWithShard(host, color)))) {
                return true;
            }
        }
        return false;
    }

    /**
     * One source of a payment step (mana payment A′): a card's usable mana-only abilities together (a dual land has one
     * ability per colour: Steam Vents' {U} and {R}), or one exception ability of it on its own (it changes something
     * else, so it is never one source with the card's plain abilities).
     */
    public static final class Source {
        public final Card card;
        public final List<Use> uses;
        public final int colors;
        public final int amount;
        public final int life;
        public final boolean exception;

        Source(Card card, List<Use> uses) {
            this.card = card;
            this.uses = uses;
            int c = 0;
            int a = 0;
            int l = Integer.MAX_VALUE;
            for (Use u : uses) {
                c |= u.colors;
                a = Math.max(a, u.amount);
                l = Math.min(l, u.life);
            }
            this.colors = c;
            this.amount = a;
            this.life = l;
            this.exception = uses.get(0).exception;
        }

        /** The ability that makes {@code color}: the most mana, then the least life. */
        public Use useFor(int color) {
            Use best = null;
            for (Use u : uses) {
                if ((u.colors & color) != 0 && (best == null || u.amount > best.amount
                        || u.amount == best.amount && u.life < best.life)) {
                    best = u;
                }
            }
            return best;
        }
    }

    /** The step sources: per card its mana-only abilities as one source, and each exception ability alone. */
    public static List<Source> sources(List<Use> uses) {
        Map<Card, List<Use>> plain = new LinkedHashMap<>();
        List<Source> out = new ArrayList<>();
        for (Use u : uses) {
            if (u.exception) {
                out.add(new Source(u.card, List.of(u)));
            } else {
                plain.computeIfAbsent(u.card, k -> new ArrayList<>()).add(u);
            }
        }
        plain.forEach((c, l) -> out.add(new Source(c, l)));
        return out;
    }

    /** The solver's kinds: one per card (its abilities are the options), merged where the options are equal. */
    public static List<ManaSolver.Kind> kinds(List<Use> uses) {
        Map<Card, List<ManaSolver.Option>> byCard = new LinkedHashMap<>();
        for (Use u : uses) {
            byCard.computeIfAbsent(u.card, k -> new ArrayList<>()).add(u.option());
        }
        List<ManaSolver.Kind> out = new ArrayList<>();
        byCard.values().forEach(o -> out.add(new ManaSolver.Kind(o, 1)));
        return out;
    }

    /** The remaining symbols of {@code cost} as solver needs (X left unannounced counts 0, snow as generic). */
    public static List<ManaSolver.Need> needs(ManaCostBeingPaid cost, ManaPool pool) {
        List<ManaSolver.Need> out = new ArrayList<>();
        for (ManaCostShard s : cost.getUnpaidShards()) {
            if (s == ManaCostShard.X) {
                continue;
            }
            if (s.isOr2Generic()) {
                out.add(new ManaSolver.Need(s.getColorMask() & ManaSolver.ANY, false, true));
                continue;
            }
            int colors = 0;
            for (byte t : TYPES) {
                if (pool.canPayForShardWithColor(s, t)) {
                    colors |= t;
                }
            }
            out.add(new ManaSolver.Need(colors, s.isPhyrexian(), false));
        }
        return out;
    }

    /** The pool units {@code sa} may spend on {@code cost}, as solver units, without {@code spent}. */
    public static List<Integer> poolUnits(Player p, SpellAbility sa, List<Mana> spent) {
        List<Integer> out = new ArrayList<>();
        List<Mana> left = new ArrayList<>();
        p.getManaPool().forEach(left::add);
        for (Mana w : spent) {
            for (int i = 0; i < left.size(); i++) {
                if (left.get(i) == w) {
                    left.remove(i);
                    break;
                }
            }
        }
        for (Mana m : left) {
            if (sa == null || (m.meetsManaRestrictions(sa) && sa.allowsPayingWithShard(m.getSourceCard(), m.getColor()))) {
                out.add(m.getColor() & ManaSolver.ANY);
            }
        }
        return out;
    }

    /** The life {@code p} may still pay for {@code sa} (Phyrexian symbols, a source's life cost), at most 40. */
    public static int lifeBudget(Player p, SpellAbility sa, boolean effect) {
        if (!FAST_LIFE_BUDGET || CHECK_CACHE) {
            int budget = 0;
            while (budget < 40 && p.canPayLife(budget + 1, effect, sa)) {
                budget++;
            }
            if (CHECK_CACHE) {
                int fast = lifeBudgetFast(p, sa, effect);
                LIFE_CHECKS.increment();
                if (fast != budget) {
                    LIFE_MISMATCHES.increment();
                    System.out.println("life budget check: different for " + sa + ": loop " + budget + " / fast " + fast);
                }
            }
            return budget;
        }
        return lifeBudgetFast(p, sa, effect);
    }

    /**
     * {@link #lifeBudget} in one call (12-15 perf): Forge's {@code Player.canPayLife(n, effect, cause)} (final) is, for
     * n > 0, {@code life >= n} and a check that does not depend on n, so the loop's answer is 0 when paying 1 is refused
     * and otherwise min(40, life).
     */
    private static int lifeBudgetFast(Player p, SpellAbility sa, boolean effect) {
        if (p.getLife() < 1 || !p.canPayLife(1, effect, sa)) {
            return 0;
        }
        return Math.min(40, p.getLife());
    }

    static final boolean FAST_LIFE_BUDGET = Boolean.parseBoolean(System.getProperty("magicdosa.mana.fastLifeBudget", "true"));
    /** Payability cache (12-15 perf): one battlefield scan per legal-action enumeration ({@link #scope}). */
    static final boolean CACHE_USES = Boolean.parseBoolean(System.getProperty("magicdosa.mana.cacheUses", "true"));
    /** Computes both the cached and the full answers and counts differences ({@link #cacheCheckLine}); the full one is used. */
    static final boolean CHECK_CACHE = Boolean.getBoolean("magicdosa.check.manaUsesCache");
    private static final java.util.concurrent.atomic.LongAdder CACHE_CHECKS = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder CACHE_MISMATCHES = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder LIFE_CHECKS = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder LIFE_MISMATCHES = new java.util.concurrent.atomic.LongAdder();
    private static final ThreadLocal<Snapshot> SNAPSHOT = new ThreadLocal<>();

    /** "mana uses cache check: ..." (empty unless the check is on). */
    public static String cacheCheckLine() {
        return !CHECK_CACHE ? "" : "mana uses cache check: " + CACHE_CHECKS.sum() + " requests, " + CACHE_MISMATCHES.sum()
            + " different; life budget check: " + LIFE_CHECKS.sum() + " requests, " + LIFE_MISMATCHES.sum() + " different";
    }

    /**
     * Opens a cache scope for {@code p}'s payability checks on one unchanged game state (a legal-action enumeration):
     * the battlefield's mana abilities, whether each can be activated and what each may make are read once; what depends
     * on the paid-for action (its own source, mana restrictions, shard limits, shared sacrifices) is still computed per
     * action. Closing ends it; scopes do not nest (an inner one is a no-op).
     */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static Scope scope(Player p) {
        if (!CACHE_USES || SNAPSHOT.get() != null) {
            return () -> {};
        }
        SNAPSHOT.set(new Snapshot(p));
        return SNAPSHOT::remove;
    }

    private static boolean ownUsed(SpellAbility paidFor) {
        return paidFor != null && paidFor.getPayCosts() != null && (paidFor.getPayCosts().hasTapCost()
            || paidFor.getPayCosts().getCostParts().stream().anyMatch(c -> c instanceof forge.game.cost.CostSacrifice s
                && s.payCostFromSource()));
    }

    private static List<String> useKeys(List<Use> uses) {
        List<String> out = new ArrayList<>();
        for (Use u : uses) {
            out.add(u.card.getId() + ":" + System.identityHashCode(u.ability) + ":" + u.colors + ":" + u.amount + ":" + u.life
                + ":" + u.exception + ":" + u.input);
        }
        return out;
    }

    /** One mana ability that can be activated now, with what does not depend on the paid-for action. */
    private record Entry(Card card, SpellAbility ability, List<List<SpellAbility>> parts, int amount, int life,
                         boolean exception, List<ManaSolver.Need> input) {}

    private static final class Snapshot {
        final Player player;
        List<Entry> entries;

        Snapshot(Player player) {
            this.player = player;
        }

        List<Use> uses(SpellAbility paidFor) {
            if (entries == null) {
                entries = build(player);
            }
            Card own = paidFor == null ? null : paidFor.getHostCard();
            boolean ownUsed = ownUsed(paidFor);
            List<Use> out = new ArrayList<>();
            for (Entry e : entries) {
                if (ownUsed && own != null && e.card.getId() == own.getId()) {
                    continue;
                }
                int colors = 0;
                for (int i = 0; i < TYPES.length; i++) {
                    for (SpellAbility part : e.parts.get(i)) {
                        if (paidFor == null || (part.getManaPart().meetsManaRestrictions(paidFor)
                                && paidFor.allowsPayingWithShard(e.card, TYPES[i]))) {
                            colors |= TYPES[i];
                            break;
                        }
                    }
                }
                if (colors != 0) {
                    out.add(new Use(e.card, e.ability, colors, e.amount, e.life, e.exception, e.input));
                }
            }
            return sharedSacrifices(player, paidFor, ownUsed ? own : null, out);
        }

        private static List<Entry> build(Player p) {
            List<Entry> out = new ArrayList<>();
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                for (SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(p);
                    if (filter(ma) && !filterOnly(ma) || !ma.canPlay()) {
                        continue;
                    }
                    List<List<SpellAbility>> parts = new ArrayList<>();
                    boolean any = false;
                    for (int i = 0; i < TYPES.length; i++) {
                        List<SpellAbility> makers = new ArrayList<>();
                        String letter = String.valueOf(LETTERS.charAt(i));
                        for (SpellAbility part = ma; part != null; part = part.getSubAbility()) {
                            if (part.getManaPart() != null && part.metConditions() && part.getManaPart().canProduce(letter, part)) {
                                makers.add(part);
                            }
                        }
                        any |= !makers.isEmpty();
                        parts.add(makers);
                    }
                    if (!any) {
                        continue;
                    }
                    Use u = finish(p, c, ma, 1);
                    out.add(new Entry(c, ma, parts, u.amount, u.life, u.exception, u.input));
                }
            }
            return out;
        }
    }

    /**
     * Whether {@code cost} can be paid for {@code sa} with the pool (less {@code spent}), {@code extra} floating units,
     * the {@code uses} and {@code life} life.
     */
    public static boolean payable(Player p, ManaCostBeingPaid cost, SpellAbility sa, List<Mana> spent, List<Integer> extra,
                                  List<Use> uses, int life) {
        return payable(p, cost, List.of(), sa, spent, extra, uses, life);
    }

    /**
     * Later phases of a payment check (decision 2, point 3): what a nested payment's outer payments still need once it is
     * made. {@code release}: the units that float before {@code needs} (a filter's spare units), each a colour bit.
     */
    public record Phase(List<Integer> release, List<ManaSolver.Need> needs) {}

    /**
     * Whether {@code head} can be paid first and then each of {@code later} in order, with the pool (less
     * {@code spent}), the {@code extra} floating units, the {@code uses} and {@code life} life. The units a phase releases
     * pay only the phases after it, so a filter never pays its own cost.
     */
    public static boolean payablePhased(Player p, List<ManaSolver.Need> head, SpellAbility sa, List<Mana> spent,
                                        List<Integer> extra, List<Use> uses, int life, List<Phase> later) {
        List<ManaSolver.Need> needs = new ArrayList<>(head);
        for (Phase ph : later) {
            for (int c : ph.release()) {
                needs.add(ManaSolver.released(c, 1));
            }
            needs.addAll(ManaSolver.phased(ph.needs()));
        }
        if (needs.stream().noneMatch(n -> n.release() == 0)) {
            return true;
        }
        List<Integer> pool = poolUnits(p, sa, spent);
        pool.addAll(extra);
        return ManaSolver.of(kinds(uses)).solve(needs, pool, life);
    }

    /** As above, with {@code more} symbols to pay too (a filter's own cost). */
    public static boolean payable(Player p, ManaCostBeingPaid cost, List<ManaSolver.Need> more, SpellAbility sa,
                                  List<Mana> spent, List<Integer> extra, List<Use> uses, int life) {
        if (cost.isPaid() && more.isEmpty()) {
            return true;
        }
        List<Integer> pool = poolUnits(p, sa, spent);
        pool.addAll(extra);
        List<ManaSolver.Need> needs = new ArrayList<>(needs(cost, p.getManaPool()));
        needs.addAll(more);
        return ManaSolver.payable(needs, pool, kinds(uses), life);
    }

    /**
     * What the seat sees of a source's state (planning decision 4, 12-01: same-name sources merge only when the
     * observation cannot tell them apart): tapped, summoning sickness, counters, attachments, damage marked, face down,
     * token, and a creature's power and toughness.
     */
    public static String observedState(Card c) {
        StringBuilder b = new StringBuilder();
        b.append(c.isTapped() ? 'T' : '-').append(c.isSick() ? 'S' : '-').append(c.isFaceDown() ? 'F' : '-')
            .append(c.isToken() ? 'K' : '-').append('|');
        java.util.TreeMap<String, String> counters = new java.util.TreeMap<>();
        for (var e : c.getCounters().entrySet()) {
            counters.put(String.valueOf(e.getElement()), String.valueOf(e.getCount()));
        }
        b.append(counters).append('|').append(c.getDamage()).append('|');
        List<String> attached = new ArrayList<>();
        c.getAttachedCards().forEach(a -> attached.add(a.getName()));
        java.util.Collections.sort(attached);
        b.append(attached);
        if (c.isCreature()) {
            b.append('|').append(c.getNetPower()).append('/').append(c.getNetToughness());
        }
        return b.toString();
    }

    /** The uses without the card {@code card} (it is spent). */
    public static List<Use> without(List<Use> uses, Card card) {
        List<Use> out = new ArrayList<>();
        for (Use u : uses) {
            if (u.card != card) {
                out.add(u);
            }
        }
        return out;
    }

    public static String letter(int color) {
        for (int i = 0; i < TYPES.length; i++) {
            if (TYPES[i] == color) {
                return String.valueOf(LETTERS.charAt(i));
            }
        }
        return "?";
    }

    /** The single colours in {@code colors}, WUBRG then C. */
    public static List<Integer> colorsOf(int colors) {
        List<Integer> out = new ArrayList<>();
        for (byte t : TYPES) {
            if ((colors & t) != 0) {
                out.add((int) t);
            }
        }
        return out;
    }
}
