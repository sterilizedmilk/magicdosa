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
 * <p>A payment source is a mana ability on the battlefield that can be activated now, makes mana the paid-for spell or
 * ability may spend, and has no mana cost of its own. Mana abilities with a mana cost (filters: Mystic Gate) are not
 * payment sources: they stay priority actions, and a cost they help pay is paid from the pool they filled. A source the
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

        Use(Card card, SpellAbility ability, int colors, int amount, int life, boolean exception) {
            this.card = card;
            this.ability = ability;
            this.colors = colors;
            this.amount = amount;
            this.life = life;
            this.exception = exception;
        }

        ManaSolver.Option option() {
            return new ManaSolver.Option(colors, amount, life);
        }
    }

    /**
     * The sources {@code p} may pay {@code paidFor} with now: per card, its usable mana abilities (a card is used once,
     * by one of them). {@code paidFor} null: for no particular payment (restrictions not applied).
     */
    public static List<Use> uses(Player p, SpellAbility paidFor) {
        List<Use> out = new ArrayList<>();
        Card own = paidFor == null ? null : paidFor.getHostCard();
        boolean ownUsed = paidFor != null && paidFor.getPayCosts() != null && (paidFor.getPayCosts().hasTapCost()
            || paidFor.getPayCosts().getCostParts().stream().anyMatch(c -> c instanceof forge.game.cost.CostSacrifice s
                && s.payCostFromSource()));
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
        return out;
    }

    /** Whether {@code ma} has a mana cost of its own (a filter: Mystic Gate). Such abilities are not payment sources. */
    public static boolean filter(SpellAbility ma) {
        return ma.getPayCosts() != null && ma.getPayCosts().hasManaCost();
    }

    private static Use use(Player p, Card c, SpellAbility ma, SpellAbility paidFor) {
        ma.setActivatingPlayer(p);
        if (filter(ma) || !ma.canPlay()) {
            return null;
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
        int amount = Math.max(1, ma.amountOfManaGenerated(true));
        int life = 0;
        if (ma.getPayCosts() != null) {
            for (CostPart part : ma.getPayCosts().getCostParts()) {
                if (part instanceof CostPayLife pl) {
                    life += Math.max(1, pl.getAbilityAmount(ma));
                }
            }
        }
        return new Use(c, ma, colors, amount, life, !AgentPlayerController.manaOnly(ma));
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
        int budget = 0;
        while (budget < 40 && p.canPayLife(budget + 1, effect, sa)) {
            budget++;
        }
        return budget;
    }

    /**
     * Whether {@code cost} can be paid for {@code sa} with the pool (less {@code spent}), {@code extra} floating units,
     * the {@code uses} and {@code life} life.
     */
    public static boolean payable(Player p, ManaCostBeingPaid cost, SpellAbility sa, List<Mana> spent, List<Integer> extra,
                                  List<Use> uses, int life) {
        if (cost.isPaid()) {
            return true;
        }
        List<Integer> pool = poolUnits(p, sa, spent);
        pool.addAll(extra);
        return ManaSolver.payable(needs(cost, p.getManaPool()), pool, kinds(uses), life);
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
