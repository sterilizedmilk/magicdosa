package magicdosa.adapter.forge;

import forge.LobbyPlayer;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilCost;
import forge.ai.ComputerUtilMana;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CounterType;
import forge.game.combat.AttackRequirement;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.cost.Cost;
import forge.game.cost.CostDecisionMakerBase;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPartWithList;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.player.DelayedReveal;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.trigger.WrappedAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;
import forge.game.ability.AbilityUtils;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.GameType;
import forge.item.PaperCard;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;
import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.ActivateAbilityCandidate;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CastSpellCandidate;
import magicdosa.protocol.v1.DamageAssignment;
import magicdosa.protocol.v1.DamageShare;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.FallbackReason;
import magicdosa.protocol.v1.ManaSourceCandidate;
import magicdosa.protocol.v1.ManaUnit;
import magicdosa.protocol.v1.OptionCandidate;
import magicdosa.protocol.v1.PairLimit;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.PlayLandCandidate;
import magicdosa.protocol.v1.PotentialCast;
import magicdosa.protocol.v1.Rejection;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.SideboardSwap;
import magicdosa.protocol.v1.TriggerOrderChoice;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Mana payment while a cost is being paid (collaborator of {@link AgentPlayerController}; mana payment A',
 * docs/mana-payment.md): the payment options of one step (pool mana and mana sources by kind), which colours a source
 * may make for the cost, what stays payable afterwards, activating a source while paying, and Forge AI's own payment
 * plan mapped onto the options. Holds the state of the payment under way.
 */
final class PaymentSteps {
    private final AgentPlayerController owner;

    PaymentSteps(AgentPlayerController owner) {
        this.owner = owner;
    }

    /**
     * Forge's own pick of pool mana for the next payment step: the first group that can pay the most demanding unpaid
     * shard (Forge pays the most difficult shards first); the first candidate otherwise.
     */
    private int forgePoolPick(ManaCostBeingPaid toPay, List<List<Mana>> groups, int candidates) {
        List<forge.card.mana.ManaCostShard> shards = new ArrayList<>(toPay.getUnpaidShards());
        java.util.Collections.sort(shards);
        // restricted mana first (it pays only some spells: Eldrazi Temple's), as Forge's payment spends it where it can
        for (boolean restrictedPass : new boolean[] {true, false}) {
            for (forge.card.mana.ManaCostShard shard : shards) {
                for (int g = 0; g < groups.size(); g++) {
                    Mana m = groups.get(g).get(0);
                    boolean restricted = m.getManaAbility() != null && m.getManaAbility().getManaRestrictions() != null
                        && !m.getManaAbility().getManaRestrictions().isEmpty();
                    if (restricted == restrictedPass && shard.canBePaidWithManaOfColor(m.getColor())) {
                        return g;
                    }
                }
            }
        }
        return candidates > 0 ? 0 : -1;
    }

    /**
     * Pool mana groups merged where the seat sees the same mana: ManaPayments groups by Forge's source card, but two
     * sources that are gone (two sacrificed Eldrazi Spawn) both show as source 0, which made two identical candidates
     * (audit 2026-11-29, S1). Groups keep their first appearance's place.
     */
    private List<List<Mana>> sameCandidateGroups(List<List<Mana>> groups) {
        Map<magicdosa.protocol.v1.PoolMana, List<Mana>> merged = new java.util.LinkedHashMap<>();
        for (List<Mana> g : groups) {
            magicdosa.protocol.v1.PoolMana shown = owner.observations().poolMana(g.get(0));
            merged.computeIfAbsent(shown, k -> new ArrayList<>()).addAll(g);
        }
        return new ArrayList<>(merged.values());
    }

    /** One step of a payment (mana payment A′): pool mana, a kind of mana source with the colour it makes, or 2 life. */
    record PayOption(List<Mana> pool, List<ManaSources.Source> sources, List<Integer> units, boolean life,
                             String costAfter) {
        ManaSources.Source first() {
            return sources.get(0);
        }

        /** The colour of the first unit (the ability that makes it is the one activated). */
        int color() {
            return units.get(0);
        }
    }

    /** The source of a chosen kind that is activated: the one {@link #sourceInKind} names, else the kind's first. */
    ManaSources.Source activated(PayOption pick) {
        List<Card> cards = new ArrayList<>();
        for (ManaSources.Source u : pick.sources()) {
            cards.add(u.card);
        }
        Card c = owner.sourceInKind(cards);
        if (c != null) {
            for (ManaSources.Source u : pick.sources()) {
                if (u.card == c) {
                    return u;
                }
            }
        }
        return pick.first();
    }

    void noteSource(List<Long> paid, Card source) {
        long id = source == null ? 0 : owner.session.ids().idOf(source);
        if (id != 0 && !paid.contains(id)) {
            paid.add(id);
        }
    }

    /**
     * Outer payments a nested payment is made inside (decision 2, point 3): a filter's own cost is paid while the filter
     * is activated for an outer payment, so the nested steps are judged together with what the outer payments still need
     * (their phases), and the filters being activated are no sources (no self-payment, no loop between two filters).
     */
    private final java.util.ArrayDeque<ManaSources.Phase> outerPhases = new java.util.ArrayDeque<>();
    private final java.util.Set<Card> activating = new java.util.HashSet<>();

    /** The outer phases, innermost first. */
    private List<ManaSources.Phase> later() {
        return new ArrayList<>(outerPhases);
    }

    /** Whether, after this step, {@code after} (and the outer payments) can still be paid. */
    private boolean restPayable(ManaCostBeingPaid after, SpellAbility ability, List<Mana> spent, List<Integer> extra,
                                List<ManaSources.Use> uses, int life) {
        return ManaSources.payablePhased(owner.getPlayer(), ManaSources.needs(after, owner.getPlayer().getManaPool()), ability, spent, extra,
            uses, life, later());
    }

    /**
     * The steps that leave a payable rest: pool mana groups (as the seat tells them apart), each kind of mana source
     * (docs/mana-payment.md: sources that leave the same state are one kind; exceptions never merge with ordinary
     * sources), and Phyrexian life. Inside a nested payment (a filter's own cost) the outer payments' needs count too.
     */
    List<PayOption> payOptions(ManaCostBeingPaid toPay, SpellAbility ability, int budget) {
        ManaPool pool = owner.getPlayer().getManaPool();
        List<ManaSources.Use> uses;
        boolean was = owner.checkingCosts;
        owner.checkingCosts = true;
        try {
            uses = new ArrayList<>(ManaSources.uses(owner.getPlayer(), ability));
        } finally {
            owner.checkingCosts = was;
        }
        uses.removeIf(u -> activating.contains(u.card));
        List<PayOption> out = new ArrayList<>();
        List<List<Mana>> payable = new ArrayList<>();
        for (List<Mana> g : ManaPayments.groups(ManaPayments.usable(owner.getPlayer(), toPay, ability)).values()) {
            ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
            if (after.payMana(g.get(0), pool) && restPayable(after, ability, List.of(g.get(0)), List.of(), uses, budget)) {
                payable.add(g);
            }
        }
        for (List<Mana> g : sameCandidateGroups(payable)) {
            ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
            after.payMana(g.get(0), pool);
            out.add(new PayOption(g, null, List.of(), false, after.isPaid() ? "" : after.toString()));
        }
        boolean tracks = ability.tracksManaSpent();
        Map<String, List<ManaSources.Source>> kinds = new java.util.LinkedHashMap<>();
        List<ManaSources.Source> sorted = ManaSources.sources(uses);
        sorted.sort(java.util.Comparator.comparingLong(u -> owner.session.ids().idOf(u.card)));
        for (ManaSources.Source u : sorted) {
            kinds.computeIfAbsent(kindKey(u), k -> new ArrayList<>()).add(u);
        }
        for (List<ManaSources.Source> kind : kinds.values()) {
            ManaSources.Source u = kind.get(0);
            List<ManaSources.Use> rest = ManaSources.without(uses, u.card);
            for (List<Integer> units : paymentColors(u, toPay, ability, rest, budget, tracks)) {
                ManaCostBeingPaid after = afterUnits(toPay, units);
                out.add(new PayOption(null, kind, units, false, after.isPaid() ? "" : after.toString()));
            }
        }
        if (toPay.containsPhyrexianMana() && budget >= 2) {
            ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
            if (after.payPhyrexian() && restPayable(after, ability, List.of(), List.of(), uses, budget - 2)) {
                out.add(new PayOption(null, null, List.of(), true, after.isPaid() ? "" : after.toString()));
            }
        }
        return out;
    }

    /**
     * The colour seam of mana payment A′ (planning decision 2, settled 12-01; docs/mana-payment.md "Colour"): the colour
     * of each unit a source kind is offered with in this step, one list per candidate, each passing the check on the cost
     * Forge leaves after placing the units (a copy of the cost is paid, ai_payMana) and, for a filter, with its own cost
     * paid first from the other resources. Empty: the kind is not offered.
     * <ul>
     * <li>One unit: one colour, automatic (it pays a coloured symbol, then the one the fewest other sources make); every
     * usable colour for a spell whose effect counts the colours spent ({@code tracksManaSpent}).</li>
     * <li>Several units (Mystic Gate's two): when some unit is left over (a spare), every usable colour combination is
     * its own candidate (option (a)); when all are spent, one combination, automatic (most coloured symbols paid);
     * every combination for {@code tracksManaSpent}.</li>
     * </ul>
     */
    private List<List<Integer>> paymentColors(ManaSources.Source u, ManaCostBeingPaid toPay, SpellAbility ability,
                                              List<ManaSources.Use> rest, int budget, boolean tracks) {
        ManaPool pool = owner.getPlayer().getManaPool();
        List<List<Integer>> usable = new ArrayList<>();
        List<int[]> rank = new ArrayList<>(); // {pays coloured symbols, scarcity, spare}
        for (ManaSources.Use by : u.uses) {
            if (by.life > budget) {
                continue;
            }
            for (List<Integer> units : combos(ManaSources.colorsOf(by.colors), by.amount)) {
                if (usable.contains(units) || u.useFor(units.get(0)) != by) {
                    continue;
                }
                ManaCostBeingPaid after = afterUnits(toPay, units);
                List<Integer> spare = spareUnits(toPay, units);
                if (spare.size() == units.size()) {
                    continue; // pays nothing here
                }
                boolean ok = by.input.isEmpty()
                    ? restPayable(after, ability, List.of(), spare, rest, budget - by.life)
                    // a filter: its own cost first from the other resources, then its spare units float for the rest
                    : ManaSources.payablePhased(owner.getPlayer(), by.input, ability, List.of(), List.of(), rest, budget - by.life,
                        concat(new ManaSources.Phase(spare, ManaSources.needs(after, pool)), later()));
                if (!ok) {
                    continue;
                }
                int colored = 0;
                int scarce = 0;
                for (int c : units) {
                    colored += toPay.needsColor((byte) c, pool) ? 1 : 0;
                    for (ManaSources.Use o : rest) {
                        scarce += (o.colors & c) != 0 ? 1 : 0;
                    }
                }
                usable.add(units);
                rank.add(new int[] {colored, scarce, spare.size()});
            }
        }
        if (usable.size() <= 1 || tracks) {
            return usable;
        }
        boolean anySpare = rank.stream().anyMatch(r -> r[2] > 0);
        if (anySpare && u.amount > 1) {
            return usable; // option (a): a spare unit's colour is the player's choice
        }
        int best = 0;
        for (int i = 1; i < usable.size(); i++) {
            int[] a = rank.get(i);
            int[] b = rank.get(best);
            if (a[0] > b[0] || a[0] == b[0] && a[1] < b[1]) {
                best = i;
            }
        }
        return List.of(usable.get(best));
    }

    private static List<ManaSources.Phase> concat(ManaSources.Phase first, List<ManaSources.Phase> more) {
        List<ManaSources.Phase> out = new ArrayList<>();
        out.add(first);
        out.addAll(more);
        return out;
    }

    /** Every multiset of {@code amount} colours from {@code colors}, as colour lists in WUBRGC order. */
    static List<List<Integer>> combos(List<Integer> colors, int amount) {
        List<List<Integer>> out = new ArrayList<>();
        combo(colors, 0, amount, new ArrayList<>(), out);
        return out;
    }

    private static void combo(List<Integer> colors, int from, int left, List<Integer> cur, List<List<Integer>> out) {
        if (left == 0) {
            out.add(List.copyOf(cur));
            return;
        }
        for (int i = from; i < colors.size(); i++) {
            cur.add(colors.get(i));
            combo(colors, i, left - 1, cur, out);
            cur.remove(cur.size() - 1);
        }
    }

    /** {@code toPay} after the units pay what they can, in order (Forge's own placement on a copy: ai_payMana). */
    private ManaCostBeingPaid afterUnits(ManaCostBeingPaid toPay, List<Integer> units) {
        ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
        for (int c : units) {
            if (!after.isPaid() && after.isAnyPartPayableWith((byte) c, owner.getPlayer().getManaPool())) {
                after.ai_payMana(ManaSources.letter(c), owner.getPlayer().getManaPool());
            }
        }
        return after;
    }

    /** The units the cost does not take (they float). */
    private List<Integer> spareUnits(ManaCostBeingPaid toPay, List<Integer> units) {
        ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
        List<Integer> spare = new ArrayList<>();
        for (int c : units) {
            if (!after.isPaid() && after.isAnyPartPayableWith((byte) c, owner.getPlayer().getManaPool())
                    && after.ai_payMana(ManaSources.letter(c), owner.getPlayer().getManaPool())) {
                continue;
            }
            spare.add(c);
        }
        return spare;
    }

    /**
     * The A′ kind of a source (docs/mana-payment.md): an exception (a mana ability that changes something else) by card
     * name and ability; a creature or a source with other abilities (tapping it changes what it can still do) by card
     * name; any other land by the colours it makes, the amount and its restrictions; always with the same observed
     * state (planning decision 4: sources the observation can tell apart are not merged).
     */
    private String kindKey(ManaSources.Source u) {
        // what it makes, its life and its own mana cost (a filter), and what the seat sees of it (planning decision 4)
        String made = u.colors + "x" + u.amount + "l" + u.life + "a" + u.uses.size() + "i" + u.uses.get(0).input
            + "|" + ManaSources.observedState(u.card);
        if (u.exception) {
            AbilityKey k = owner.session.keys().abilityKey(u.uses.get(0).ability);
            return "exception|" + u.card.getName() + "|" + (k == null ? "" : com.google.protobuf.TextFormat.shortDebugString(k)) + "|" + made;
        }
        boolean plain = u.card.isLand() && !u.card.isCreature();
        if (plain) {
            for (SpellAbility other : u.card.getSpellAbilities()) {
                if (!other.isManaAbility() && !other.isLandAbility() && other.isAbility()) {
                    plain = false;
                }
            }
        }
        StringBuilder restriction = new StringBuilder();
        for (ManaSources.Use a : u.uses) {
            restriction.append(a.ability.getManaPart() == null ? "" : a.ability.getManaPart().getManaRestrictions()).append(';');
        }
        return (plain ? "land" : "named|" + u.card.getName()) + "|" + made + "|" + restriction;
    }

    Candidate payCandidate(PayOption o) {
        Candidate.Builder c = Candidate.newBuilder();
        if (o.life()) {
            c.setPayLife(true);
        } else if (o.pool() != null) {
            c.setPoolMana(owner.observations().poolMana(o.pool().get(0)).toBuilder().setAmount(o.pool().size()));
        } else {
            ManaSourceCandidate.Builder ms = ManaSourceCandidate.newBuilder();
            for (ManaSources.Source u : o.sources()) {
                ms.addSourceIds(owner.session.ids().idOf(u.card));
            }
            ManaSources.Use by = o.first().useFor(o.color());
            AbilityKey k = owner.session.keys().abilityKey(by.ability);
            if (k != null) {
                ms.setAbility(k);
            }
            Map<Integer, Integer> byColor = new java.util.TreeMap<>();
            o.units().forEach(u -> byColor.merge(u, 1, Integer::sum));
            byColor.forEach((col, n) -> ms.addProduced(ManaUnit.newBuilder().setColor(ManaSources.letter(col)).setAmount(n)));
            ms.setLife(by.life);
            c.setManaSource(ms);
        }
        return c.setCostAfter(o.costAfter()).setSpendsMana(!o.life()).build();
    }

    /** While a source is activated inside a payment: the colours of its units (its colour choice is not asked). */
    List<Integer> paymentUnits = List.of();

    /**
     * Activates {@code u} for the payment with the colours {@code units} chosen (as Forge's own payment input does:
     * express choice, play, then pay with what it made) and pays with its mana; the activation is one of the payment's
     * mana abilities, so a payment that is not made undoes it. A filter's own cost is paid inside the activation (a nested
     * payment), judged with what this payment still needs once the filter's units are placed.
     */
    boolean activateWhilePaying(ManaCostBeingPaid toPay, SpellAbility ability, ManaSources.Source u, List<Integer> units) {
        ManaSources.Use by = u.useFor(units.get(0));
        SpellAbility ma = by.ability;
        ma.setActivatingPlayer(owner.getPlayer());
        int mask = 0;
        for (int c : units) {
            mask |= c;
        }
        ma.setManaExpressChoice(forge.card.ColorSet.fromMask(mask & 31));
        List<Integer> outer = paymentUnits; // a filter's own cost is paid inside this activation (a nested payment)
        paymentUnits = units;
        boolean nested = !by.input.isEmpty();
        if (nested) {
            outerPhases.push(new ManaSources.Phase(spareUnits(toPay, units),
                ManaSources.needs(afterUnits(toPay, units), owner.getPlayer().getManaPool())));
            activating.add(u.card);
        }
        boolean played;
        try {
            played = PlaySpellAbility.playSpellAbility(owner, owner.getPlayer(), ma);
        } finally {
            paymentUnits = outer;
            if (nested) {
                outerPhases.pop();
                activating.remove(u.card);
            }
        }
        if (!played) {
            return false;
        }
        ability.getPayingManaAbilities().add(ma);
        for (forge.game.spellability.AbilityManaPart mp : ma.getAllManaParts()) {
            for (Mana m : new ArrayList<>(mp.getLastManaProduced())) {
                if (!toPay.isPaid() && mp.meetsManaRestrictions(ability) && ability.allowsPayingWithShard(m.getSourceCard(), m.getColor())) {
                    payWith(toPay, ability, m);
                }
            }
        }
        return true;
    }

    /**
     * Forge AI's own sources for this payment (its payment plan, as it would tap them), for the delegated answer and
     * the imitation label (docs/mana-payment.md "모방 라벨"). Empty when it has none.
     */
    List<Card> forgeAiPaymentPlan(ManaCostBeingPaid toPay, SpellAbility ability, boolean effect) {
        try {
            CardCollection plan = ComputerUtilMana.getManaSourcesToPayCost(new ManaCostBeingPaid(toPay), ability, owner.getPlayer(), effect);
            return plan == null ? List.of() : new ArrayList<>(plan);
        } catch (RuntimeException e) {
            owner.session.stats().note("mana payment: Forge AI's payment plan failed: " + e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * Forge AI's step (the delegated answer and the imitation label): pool mana first, as Forge AI's payment spends the
     * pool before it taps (the most demanding symbol first); then the kind holding the first source of its plan not
     * used yet; then Phyrexian life where Forge AI pays life (no planned source left); else the first kind (counted).
     */
    int forgeAiPaymentStep(ManaCostBeingPaid toPay, List<PayOption> options, List<Card> plan) {
        List<List<Mana>> pools = new ArrayList<>();
        List<Integer> poolAt = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).pool() != null) {
                pools.add(options.get(i).pool());
                poolAt.add(i);
            }
        }
        if (!pools.isEmpty()) {
            int g = forgePoolPick(toPay, pools, pools.size());
            return poolAt.get(Math.max(0, g));
        }
        for (Card planned : plan) {
            if (planned.isTapped()) {
                continue;
            }
            for (int i = 0; i < options.size(); i++) {
                PayOption o = options.get(i);
                if (o.sources() != null && o.sources().stream().anyMatch(u -> u.card.getId() == planned.getId())) {
                    return i;
                }
            }
        }
        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).life()) {
                return i;
            }
        }
        owner.session.stats().note("mana payment (Forge AI): no planned source offered, first kind taken");
        return 0;
    }

    void payWith(ManaCostBeingPaid toPay, SpellAbility ability, Mana mana) {
        // ManaPool.tryPayCostWithMana, except that the chosen unit itself leaves the pool: the pool removes the first
        // unit equal to the one given, and Mana.equals ignores the source of a basic land's mana, so with R from two
        // Mountains it could spend the other Mountain's R while the payment recorded this one (the record named one
        // source twice, and the other seat's shadow kept another unit than the real game; 2026-11-30, tm-12-g1)
        forge.game.mana.ManaPool pool = owner.getPlayer().getManaPool();
        if (!toPay.isNeeded(mana, pool)) {
            return;
        }
        boolean removed = false;
        for (java.util.Iterator<Mana> it = pool.iterator(); it.hasNext(); ) {
            if (it.next() == mana) {
                it.remove();
                removed = true;
                break;
            }
        }
        if (!removed) {
            return;
        }
        owner.getPlayer().updateManaForView();
        owner.getPlayer().getGame().fireEvent(new forge.game.event.GameEventManaPool(owner.getPlayer(), forge.game.event.EventValueChangeType.Removed,
            java.util.EnumSet.of(forge.card.MagicColor.Color.fromByte(mana.getColor()))));
        toPay.payMana(mana, pool);
        ability.getPayingMana().add(mana);
    }

    /**
     * Set while an unless cost asked "payUnlessCost" is paid: its mana part (applyManaToCost, effect) is then paid without
     * asking "payOrNot" again, and a part's confirmPayment is not asked either.
     */
    boolean unlessCostDecided;

    /** Every multiset of {@code left} mana over {@code colors} (each color at most once when {@code different}). */
    static void combos(List<Byte> colors, int from, int left, boolean different, java.util.TreeMap<Byte, Integer> cur,
                               List<Map<Byte, Integer>> out) {
        if (left == 0) {
            out.add(new java.util.TreeMap<>(cur));
            return;
        }
        for (int i = from; i < colors.size(); i++) {
            byte c = colors.get(i);
            cur.merge(c, 1, Integer::sum);
            combos(colors, different ? i + 1 : i, left - 1, different, cur, out);
            cur.merge(c, -1, Integer::sum);
            if (cur.get(c) == 0) {
                cur.remove(c);
            }
        }
    }

    /**
     * Pays {@code toPay} one step at a time (Q6; mana payment A′, 2026-12-01 directive, docs/mana-payment.md). Each step
     * offers the pool mana, the kinds of mana source and Phyrexian life that leave a cost the rest can still pay
     * ({@link ManaSources}); a source is activated while paying (601.2g) and its mana pays at once. A step with one
     * candidate is made without asking. A cost paid while something resolves (605.3a: "unless its controller pays",
     * ward) is first asked "pay or not" (CHOOSE_OPTION, planning decision 8), then paid with the same steps.
     */
    boolean applyManaToCost(ManaCostBeingPaid toPay, SpellAbility ability, String prompt,
                                   ManaConversionMatrix matrix, boolean effect) {
        owner.costOrder.realCostAdjust = false; // the cost is adjusted; what follows is the payment itself
        owner.getPlayer().pushPaidForSA(ability);
        ability.setManaCostBeingPaid(toPay);
        int lifeToPay = 0;
        ForgeGameSession.Bundle bundle = new ForgeGameSession.Bundle();
        boolean completed = false;
        List<Card> forgeAiPlan = null;
        List<Long> paidSources = new ArrayList<>();
        int lifePaidBySources = 0;
        int refusals = 0;
        try {
            boolean decided = unlessCostDecided;
            unlessCostDecided = false;
            if (effect && !toPay.isPaid() && !decided) {
                // 605.3a (planning decision 8, 12-01): "pay or not" is its own decision, asked only when the cost can be
                // paid; the sources are then chosen with the same steps as while casting
                int budget = ManaSources.lifeBudget(owner.getPlayer(), ability, true);
                if (payOptions(toPay, ability, budget).isEmpty()) {
                    completed = true;
                    return false; // nothing can pay it: not paid, nothing asked
                }
                List<Integer> pay = owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "payOrNot",
                    List.of(Asking.option(0, "do not pay"), Asking.option(1, "pay")), Asking.ONE,
                    owner.asking.context(ability).setManaCost(toPay.toString()).setEnginePrompt(prompt == null ? "pay" : prompt).build(),
                    () -> List.of(1) /* Forge AI pays a cost it can pay (ComputerUtilMana.payManaCost while resolving) */);
                if (pay == null) {
                    return ComputerUtilMana.payManaCost(toPay, ability, owner.getPlayer(), effect);
                }
                // public (protocol 50): whether the cost was paid shows. A trigger's own cost (Nihil Spellbomb's "you may
                // pay {B}. If you do, draw a card") has no other record of it, and a replay's Forge AI paid what the
                // seat declined (random-sideboard coverage 12-14)
                owner.reportFlag("payOrNot", pay.get(0) == 1);
                if (pay.get(0) == 0) {
                    completed = true;
                    return false;
                }
            }
            while (!toPay.isPaid()) {
                int budget = ManaSources.lifeBudget(owner.getPlayer(), ability, effect) - lifeToPay;
                List<PaymentSteps.PayOption> options = payOptions(toPay, ability, budget);
                if (options.isEmpty()) {
                    if (!effect) {
                        StringBuilder why = new StringBuilder();
                        for (Mana m : owner.getPlayer().getManaPool()) {
                            why.append(" ").append(ObservationBuilder.colorLetter(m.getColor()));
                        }
                        owner.session.stats().note("cannot pay " + toPay + " for " + ability.getHostCard().getName() + " ("
                            + ability.getClass().getSimpleName() + "), pool" + why);
                    }
                    // during resolution nothing left can pay: the cost is not paid (the bundle ends by its rule); while
                    // casting the castability check rules this out, so a bundle ending here was cut short
                    completed = effect;
                    return false;
                }
                PaymentSteps.PayOption pick;
                if (options.size() == 1) {
                    pick = options.get(0); // one possible step: not asked
                } else {
                    List<Candidate> candidates = new ArrayList<>();
                    for (PaymentSteps.PayOption o : options) {
                        candidates.add(payCandidate(o));
                    }
                    if (forgeAiPlan == null) {
                        forgeAiPlan = forgeAiPaymentPlan(toPay, ability, effect);
                    }
                    List<Card> plan = forgeAiPlan;
                    List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_MANA_PAYMENT, "applyManaToCost", candidates, Asking.ONE,
                        owner.asking.context(ability).setManaCost(toPay.toString()).addAllPaidSourceIds(paidSources)
                            .setPaidManaUnits(ability.getPayingMana().size()).setPaidLife(lifeToPay + lifePaidBySources)
                            .setPaidConvoke(owner.convoke.paid)
                            .setEnginePrompt(prompt == null ? "" : prompt).build(),
                        bundle, () -> List.of(forgeAiPaymentStep(toPay, options, plan)));
                    if (chosen == null) {
                        return ComputerUtilMana.payManaCost(toPay, ability, owner.getPlayer(), effect);
                    }
                    pick = options.get(chosen.get(0));
                }
                // the source of a chosen kind, decided once for the step (sourceInKind may answer only its first call:
                // a search copy's recorded card; audit-adapter G1)
                ManaSources.Source source = pick.life() || pick.pool() != null ? null : activated(pick);
                if (pick.life()) {
                    toPay.payPhyrexian();
                    ability.setSpendPhyrexianMana(true);
                    lifeToPay += 2;
                } else if (pick.pool() != null) {
                    Mana m = pick.pool().get(0);
                    payWith(toPay, ability, m);
                    noteSource(paidSources, m.getSourceCard());
                } else if (activateWhilePaying(toPay, ability, source, pick.units())) {
                    noteSource(paidSources, source.card);
                    lifePaidBySources += source.useFor(pick.color()).life;
                } else {
                    // Forge refused the activation the check allowed: counted as a refusal (target 0), asked again
                    owner.session.stats().rejected("applyManaToCost", DecisionType.DECISION_TYPE_MANA_PAYMENT,
                        DecisionStats.RejectionKind.MISSING_CONSTRAINT);
                    owner.session.stats().note("mana payment: source activation refused: " + source.card.getName());
                    if (++refusals >= AgentPlayerController.MAX_REJECTIONS) {
                        return ComputerUtilMana.payManaCost(toPay, ability, owner.getPlayer(), effect);
                    }
                }
            }
            if (lifeToPay > 0) {
                owner.getPlayer().payLife(lifeToPay, ability, effect);
            }
            completed = true;
            return true;
        } finally {
            owner.session.endBundle(bundle, completed);
            ability.setManaCostBeingPaid(null);
            owner.getPlayer().popPaidForSA();
        }
    }
}
