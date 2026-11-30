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
     * protocol 28 (encoder 8): {@code me}'s available mana once {@code sa}'s mana cost is paid from the pool (priority
     * candidates are payable from the pool: mana is made in advance) and a mana source its cost taps or sacrifices is
     * gone. Coloured symbols take pool mana of their colour, {C} colourless, generic colourless first and then the colour
     * the pool has most of; approximate where that choice was not forced (several colours left for the generic part),
     * for hybrid, Phyrexian and X symbols, for costs other than mana, tapping or sacrificing the source, life, discarding
     * and exiling, or when the pool could not cover the cost. Null when reading failed.
     */
    public static AvailableMana after(Player me, SpellAbility sa) {
        try {
            forge.game.mana.ManaCostBeingPaid cost = magicdosa.adapter.forge.ManaPayments.costNow(me, sa);
            boolean approximate = false;
            Card host = sa.getHostCard();
            Card gone = null;
            if (sa.getPayCosts() != null) {
                for (forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
                    if (part instanceof CostTap
                            || part instanceof forge.game.cost.CostSacrifice sac && sac.payCostFromSource()) {
                        gone = host;
                    } else if (!(part instanceof forge.game.cost.CostPartMana || part instanceof forge.game.cost.CostPayLife
                            || part instanceof forge.game.cost.CostDiscard || part instanceof forge.game.cost.CostExile)) {
                        approximate = true;
                    }
                }
            }
            List<Source> pool = new ArrayList<>();
            for (Mana m : me.getManaPool()) {
                pool.add(poolUnit(m));
            }
            approximate |= cost != null && cost.getXcounter() > 0;
            approximate |= pay(pool, cost == null ? forge.card.mana.ManaCost.ZERO : cost.toManaCost());
            List<Source> all = sources(me, gone);
            all.addAll(pool);
            AvailableMana a = of(all);
            return approximate ? a.toBuilder().setApproximate(true).build() : a;
        } catch (RuntimeException e) {
            FAILURES.incrementAndGet();
            return null;
        }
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
