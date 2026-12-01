package magicdosa.agent.search;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.CostTap;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.ColorSetMana;

import java.util.ArrayList;
import java.util.List;

/**
 * The deciding seat's available mana for the observation (protocol 25, encoder 7; design 관측·행동 "사용 가능 마나",
 * 2026-11-29): read from a Forge game that holds the request's state, like {@link CombatFeatures}. Each mana source
 * on the seat's battlefield counts once, with its best activatable mana ability; the pool counts as it is. Colour
 * combinations are given as Hall's condition ({@link AvailableMana}). Nothing here changes the game's rules state
 * (mana abilities are only asked whether they can be activated).
 */
public final class ManaFeatures {
    private ManaFeatures() {
    }

    /** WUBRG, the colour order of {@link ColorSetMana#getColors()}. */
    static final String COLORS = "WUBRG";

    /** One source: the colours it can make (bits in WUBRG order), how much, and whether that is exact. */
    record Source(int colors, int amount, boolean approximate) {}

    /** The seat's available mana, or null when the game has no such seat or reading failed. */
    public static AvailableMana summary(Game game, int seat) {
        try {
            List<Player> players = game.getRegisteredPlayers();
            if (seat < 0 || seat >= players.size()) {
                return null;
            }
            Player me = players.get(seat);
            List<Source> sources = sources(me, null);
            for (Mana m : me.getManaPool()) {
                sources.add(poolUnit(m));
            }
            return of(sources);
        } catch (RuntimeException e) {
            FAILURES.incrementAndGet();
            return null;
        }
    }

    /** The mana sources {@code me} controls, one each, without {@code gone} (a source a cost uses up), or all. */
    static List<Source> sources(Player me, Card gone) {
        List<Source> out = new ArrayList<>();
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c == gone) {
                continue;
            }
            Source s = source(c, me);
            if (s != null) {
                out.add(s);
            }
        }
        return out;
    }

    static Source poolUnit(Mana m) {
        boolean restricted = m.getManaAbility() != null && !m.getManaAbility().getManaRestrictions().isEmpty();
        return new Source(colorBits(m.getColor()), 1, restricted);
    }

    /**
     * protocol 28 (encoder 8), redefined in protocol 30 (mana payment A′, docs/mana-payment.md "protocol 28 재정의"):
     * {@code me}'s available mana once {@code sa} is paid, each entry at its best over the ways to pay it. The total is
     * the most mana the seat can still make after some payment of the cost, and each colour set's amount the most mana
     * of a colour in the set it can still make after some payment (entries may come from different payments: the cast
     * candidate does not fix the payment any more, the payment steps after it do). Computed exactly with the payment
     * check ({@code ManaSources}, {@code ManaSolver}): the cost plus k more symbols of the set must still be payable.
     * A source the action taps or sacrifices as a cost is gone. Approximate for X (counted at its least) and for costs
     * other than mana, tapping or sacrificing the source, life, discarding and exiling. Null when reading failed.
     */
    public static AvailableMana after(Player me, SpellAbility sa) {
        try {
            forge.game.mana.ManaCostBeingPaid cost = magicdosa.adapter.forge.ManaPayments.costNow(me, sa);
            if (cost == null) {
                cost = new forge.game.mana.ManaCostBeingPaid(forge.card.mana.ManaCost.ZERO);
            }
            boolean approximate = cost.getXcounter() > 0;
            if (sa.getPayCosts() != null) {
                for (forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
                    if (!(part instanceof CostTap || part instanceof forge.game.cost.CostSacrifice
                            || part instanceof forge.game.cost.CostPartMana || part instanceof forge.game.cost.CostPayLife
                            || part instanceof forge.game.cost.CostDiscard || part instanceof forge.game.cost.CostExile)) {
                        approximate = true;
                    }
                }
            }
            var uses = magicdosa.adapter.forge.ManaSources.uses(me, sa);
            List<Integer> pool = magicdosa.adapter.forge.ManaSources.poolUnits(me, null, List.of());
            return widest(me, cost, pool, uses, magicdosa.adapter.forge.ManaSources.lifeBudget(me, sa, false), approximate);
        } catch (RuntimeException e) {
            FAILURES.incrementAndGet();
            return null;
        }
    }

    /**
     * Planning decision 5 (12-01): the same feature for a MANA_PAYMENT candidate, "the mana left if this step is taken":
     * the widest mana left over the ways to finish the payment once the candidate's unit, source or 2 life is spent and
     * {@code Candidate.cost_after} is what is still to pay. Restrictions of the paid-for spell are not applied, and a
     * source making more than one unit is approximate (the units it adds beyond the payment are not counted). Null when
     * the candidate is no payment step or reading failed.
     */
    public static AvailableMana afterStep(Player me, magicdosa.protocol.v1.Candidate c,
                                          java.util.function.LongFunction<Card> cardOf) {
        try {
            if (!c.hasPoolMana() && !c.hasManaSource() && !c.hasPayLife()) {
                return null;
            }
            forge.game.mana.ManaCostBeingPaid cost = parse(c.getCostAfter());
            List<Integer> pool = magicdosa.adapter.forge.ManaSources.poolUnits(me, null, List.of());
            var uses = magicdosa.adapter.forge.ManaSources.uses(me, null);
            int life = magicdosa.adapter.forge.ManaSources.lifeBudget(me, null, false);
            boolean approximate = false;
            if (c.hasPoolMana()) {
                Integer unit = poolUnitColor(c.getPoolMana().getColor());
                pool.remove(unit);
            } else if (c.hasManaSource()) {
                Card used = c.getManaSource().getSourceIdsCount() == 0 ? null : cardOf.apply(c.getManaSource().getSourceIds(0));
                if (used != null) {
                    uses = magicdosa.adapter.forge.ManaSources.without(uses, used);
                }
                life -= c.getManaSource().getLife();
                approximate = c.getManaSource().getProducedList().stream().mapToInt(u -> u.getAmount()).sum() > 1;
            } else {
                life -= 2;
            }
            return widest(me, cost, pool, uses, Math.max(0, life), approximate);
        } catch (RuntimeException e) {
            FAILURES.incrementAndGet();
            return null;
        }
    }

    /** A printed cost ("{1}{R}{W/U}"; "" = nothing) as Forge's cost being paid. */
    static forge.game.mana.ManaCostBeingPaid parse(String printed) {
        String s = printed.replace("}{", " ").replace("{", "").replace("}", "").trim();
        forge.card.mana.ManaCost m = s.isEmpty() ? forge.card.mana.ManaCost.ZERO
            : new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser(s));
        return new forge.game.mana.ManaCostBeingPaid(m);
    }

    private static Integer poolUnitColor(String letter) {
        int i = "WUBRGC".indexOf(letter);
        return i < 0 ? -1 : 1 << i;
    }

    /** Per colour set the most mana left over the ways to pay {@code cost} (and the total), exact with the checker. */
    private static AvailableMana widest(Player me, forge.game.mana.ManaCostBeingPaid cost, List<Integer> pool,
                                        List<magicdosa.adapter.forge.ManaSources.Use> uses, int life, boolean approximate) {
        List<magicdosa.adapter.forge.ManaSolver.Need> needs = magicdosa.adapter.forge.ManaSources.needs(cost, me.getManaPool());
        magicdosa.adapter.forge.ManaSolver solver = magicdosa.adapter.forge.ManaSolver.of(magicdosa.adapter.forge.ManaSources.kinds(uses));
        int units = pool.size();
        for (var u : uses) {
            units += u.amount;
        }
        AvailableMana.Builder b = AvailableMana.newBuilder().setApproximate(approximate);
        b.setTotal(most(solver, needs, pool, life, magicdosa.adapter.forge.ManaSolver.ANY, units));
        for (int set = 1; set < 32; set++) {
            int bound = 0;
            for (Integer m : pool) {
                bound += (m & set) != 0 ? 1 : 0;
            }
            for (var u : uses) {
                bound += (u.colors & set) != 0 ? u.amount : 0;
            }
            int amount = bound == 0 ? 0 : most(solver, needs, pool, life, set, bound);
            if (amount > 0) {
                b.addColorSets(ColorSetMana.newBuilder().setColors(letters(set)).setAmount(amount));
            }
        }
        return b.build();
    }

    /** The largest k at most {@code bound} with the cost plus k symbols payable by {@code colors} still payable; 0 if none. */
    private static int most(magicdosa.adapter.forge.ManaSolver solver, List<magicdosa.adapter.forge.ManaSolver.Need> needs,
                            List<Integer> pool, int life, int colors, int bound) {
        // payable for k means payable for every smaller k: count up to the first failure
        List<magicdosa.adapter.forge.ManaSolver.Need> more = new ArrayList<>(needs);
        int k = 0;
        while (k < bound) {
            more.add(new magicdosa.adapter.forge.ManaSolver.Need(colors, false, false));
            if (!solver.solve(more, pool, life)) {
                break;
            }
            k++;
        }
        return k;
    }

    /** Takes {@code cost} out of {@code pool} (one mana per unit); true when the result is approximate. */
    static boolean pay(List<Source> pool, forge.card.mana.ManaCost cost) {
        boolean approximate = false;
        int generic = cost.getGenericCost();
        for (forge.card.mana.ManaCostShard s : cost) {
            if (s.isGeneric() && !s.isOr2Generic()) {
                generic += s.getCmc(); // snow; {X} counts 0 (X at its least is in the generic part already)
                approximate |= s.isSnow();
                continue;
            }
            int colors = 0;
            for (int i = 0; i < COLORS.length(); i++) {
                if (s.canBePaidWithManaOfColor(FORGE_COLORS[i])) {
                    colors |= 1 << i;
                }
            }
            approximate |= s.isHybrid() || s.isPhyrexian() || s.isOr2Generic();
            boolean colorless = s.isColorless() && colors == 0;
            Source used = null;
            for (Source u : pool) {
                boolean fits = colorless ? u.colors() == 0 : (u.colors() & colors) != 0;
                if (fits && (used == null || Integer.bitCount(u.colors()) < Integer.bitCount(used.colors()))) {
                    used = u;
                }
            }
            if (used != null) {
                pool.remove(used);
            } else if (s.isOr2Generic()) {
                generic += 2;
            } else if (!s.isPhyrexian()) { // Phyrexian without the colour: paid with life
                approximate = true; // the pool could not cover it
            }
        }
        for (int k = 0; k < generic; k++) {
            if (pool.isEmpty()) {
                return true;
            }
            Source pick = null;
            for (Source u : pool) {
                if (u.colors() == 0) {
                    pick = u;
                    break;
                }
            }
            if (pick == null) {
                java.util.Map<Integer, Integer> count = new java.util.TreeMap<>();
                for (Source u : pool) {
                    count.merge(u.colors(), 1, Integer::sum);
                }
                int best = -1;
                for (var e : count.entrySet()) {
                    if (best < 0 || e.getValue() > count.get(best)) {
                        best = e.getKey();
                    }
                }
                approximate |= count.size() > 1;
                for (Source u : pool) {
                    if (u.colors() == best) {
                        pick = u;
                        break;
                    }
                }
            }
            pool.remove(pick);
        }
        return approximate;
    }

    /** Forge's colour codes in WUBRG order. */
    private static final byte[] FORGE_COLORS = {forge.card.MagicColor.WHITE, forge.card.MagicColor.BLUE,
        forge.card.MagicColor.BLACK, forge.card.MagicColor.RED, forge.card.MagicColor.GREEN};

    private static final java.util.concurrent.atomic.AtomicLong FAILURES = new java.util.concurrent.atomic.AtomicLong();

    /** Failures so far (the request goes without available mana), over the JVM; measurement only. */
    public static long failures() {
        return FAILURES.get();
    }

    /** The source {@code c} is for {@code me}: its activatable mana abilities merged, or null when it has none. */
    static Source source(Card c, Player me) {
        int colors = 0;
        int amount = 0;
        boolean approximate = false;
        int abilities = 0;
        for (SpellAbility ma : c.getManaAbilities()) {
            ma.setActivatingPlayer(me);
            if (!ma.canPlay()) {
                continue;
            }
            AbilityManaPart part = ma.getManaPart();
            if (part == null) {
                continue;
            }
            abilities++;
            int made = Math.max(0, ma.amountOfManaGenerated(true));
            for (int i = 0; i < COLORS.length(); i++) {
                if (part.canProduce(String.valueOf(COLORS.charAt(i)), ma)) {
                    colors |= 1 << i;
                }
            }
            if (abilities > 1 && made != amount) {
                approximate = true;
            }
            amount = Math.max(amount, made);
            boolean onlyTap = ma.getPayCosts() == null || ma.getPayCosts().hasOnlySpecificCostType(CostTap.class);
            approximate |= made != 1 || !onlyTap || !part.getManaRestrictions().isEmpty() || part.isComboMana()
                || ma.getSubAbility() != null;
        }
        return abilities == 0 ? null : new Source(colors, amount, approximate);
    }

    /** Totals over the sources: everything, and for each non-empty colour set the mana whose colour is in the set. */
    static AvailableMana of(List<Source> sources) {
        AvailableMana.Builder b = AvailableMana.newBuilder();
        int total = 0;
        boolean approximate = false;
        for (Source s : sources) {
            total += s.amount();
            approximate |= s.approximate();
        }
        b.setTotal(total).setApproximate(approximate);
        for (int set = 1; set < 32; set++) {
            int amount = 0;
            for (Source s : sources) {
                if ((s.colors() & set) != 0) {
                    amount += s.amount();
                }
            }
            if (amount > 0) {
                b.addColorSets(ColorSetMana.newBuilder().setColors(letters(set)).setAmount(amount));
            }
        }
        return b.build();
    }

    /** The letters of a WUBRG bit set, in WUBRG order. */
    public static String letters(int set) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < COLORS.length(); i++) {
            if ((set & (1 << i)) != 0) {
                sb.append(COLORS.charAt(i));
            }
        }
        return sb.toString();
    }

    /** Forge's colour mask as WUBRG bits (colourless: none). */
    static int colorBits(byte forgeColor) {
        int out = 0;
        byte[] order = {forge.card.MagicColor.WHITE, forge.card.MagicColor.BLUE, forge.card.MagicColor.BLACK,
            forge.card.MagicColor.RED, forge.card.MagicColor.GREEN};
        for (int i = 0; i < order.length; i++) {
            if ((forgeColor & order[i]) != 0) {
                out |= 1 << i;
            }
        }
        return out;
    }
}
