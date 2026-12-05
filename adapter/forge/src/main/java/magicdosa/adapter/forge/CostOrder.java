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
 * Costs other than paying mana (collaborator of {@link AgentPlayerController}): the order in which cost-changing
 * static abilities apply to a spell (planned by probing each order's final cost), and the cards a cost part uses,
 * asked as a card choice.
 */
final class CostOrder {
    private final AgentPlayerController owner;

    CostOrder(AgentPlayerController owner) {
        this.owner = owner;
    }

    // ---- costs (2026-11-06: costs are paid from the pool; the cards a cost uses are chosen by agent-core) ----

    /** Cards for a non-mana cost, asked by {@link AgentCostDecision}; null when agent-core gave no usable answer. */
    List<Card> chooseCostCards(String costPart, CardCollectionView options, int amount, SpellAbility sa) {
        return chooseCostCards(costPart, options, amount, sa, null);
    }

    List<Card> chooseCostCards(String costPart, CardCollectionView options, int amount, SpellAbility sa,
                               java.util.function.Supplier<? extends java.util.Collection<Card>> forgeAiCards) {
        List<Card> cards = owner.byEntityId(options);
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : cards) {
            candidates.add(Candidate.newBuilder().setCardId(owner.session.ids().idOf(c)).build());
        }
        List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, "cost:" + costPart, candidates,
            Asking.between(amount, amount), owner.asking.context(sa).setEnginePrompt(costPart).build(),
            () -> forgeAiCards == null ? null : Asking.indicesOf(cards, forgeAiCards.get()));
        if (chosen == null) {
            return null;
        }
        List<Card> out = new ArrayList<>();
        chosen.forEach(i -> out.add(cards.get(i)));
        return out;
    }

    void costDelegated(String costPart) {
        owner.session.delegated(owner.getPlayer(), "cost:" + costPart, DecisionType.DECISION_TYPE_CHOOSE_CARDS, null);
    }

    // ---- the order cost reductions apply in (601.2f; 2026-11-10 decision) ----

    /** Set while Forge adjusts the mana cost of a real payment (PlaySpellAbility.payManaCost, before the payment). */
    boolean realCostAdjust;
    /** The order the reductions of the current real payment apply in; null when no order was planned. */
    List<StaticAbility> costOrderPlan;
    /** While probing the final cost of one apply order: the order, and the reductions the first call listed. */
    List<StaticAbility> probeOrder;
    List<StaticAbility> probeSeen;

    /**
     * Before a real payment: the final mana cost of every order the reductions can apply in (Forge's own cost
     * adjustment in test mode, the order scripted here). One reduction, or all orders with the same final cost: no
     * choice. Different final costs: CHOOSE_OPTION over the distinct final costs (orders with the same result are one
     * candidate); Forge is then answered with an order that gives the chosen cost.
     */
    void planCostOrder(ManaCost realCost, CostPartMana mc, SpellAbility ability, boolean effect) {
        costOrderPlan = null;
        if (effect) {
            return; // Forge applies no reductions to a cost paid while resolving
        }
        List<StaticAbility> all = probe(realCost, mc, ability, List.of());
        if (all == null || all.size() < 2) {
            return;
        }
        owner.session.stats().costOrderMulti++;
        if (all.size() > 6) {
            costOrderPlan = null; // 720+ orders: not planned (none in the decks); Forge AI orders, recorded
            return;
        }
        Map<String, List<StaticAbility>> byCost = new java.util.LinkedHashMap<>();
        for (List<StaticAbility> order : permutations(all)) {
            String cost = finalCost(realCost, mc, ability, order);
            byCost.putIfAbsent(cost, order);
        }
        List<String> costs = new ArrayList<>(byCost.keySet());
        if (costs.size() == 1) {
            costOrderPlan = byCost.get(costs.get(0));
            return;
        }
        owner.session.stats().costOrderDiffered++;
        owner.session.stats().note("cost change order changes the cost: " + ability.getHostCard().getName() + " " + costs);
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < costs.size(); i++) {
            candidates.add(Asking.option(i, costs.get(i)));
        }
        List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSingleStaticAbility", candidates, Asking.ONE,
            owner.asking.context(ability).setEnginePrompt("cost change order: final cost").build(),
            () -> List.of(0) /* Forge applies the reductions in its own order: the first one listed */);
        costOrderPlan = chosen == null ? null : byCost.get(costs.get(chosen.get(0)));
    }

    /** Runs Forge's cost adjustment in test mode with the reductions applied in {@code order}; the reductions seen. */
    private List<StaticAbility> probe(ManaCost realCost, CostPartMana mc, SpellAbility ability, List<StaticAbility> order) {
        probeOrder = order;
        probeSeen = null;
        boolean wasChecking = owner.checkingCosts;
        owner.checkingCosts = true;
        try {
            forge.game.cost.CostAdjustment.adjust(toPayLike(realCost, mc, ability), ability, owner.getPlayer(), new CardCollection(),
                true, false);
            return probeSeen;
        } finally {
            probeOrder = null;
            owner.checkingCosts = wasChecking;
        }
    }

    private String finalCost(ManaCost realCost, CostPartMana mc, SpellAbility ability, List<StaticAbility> order) {
        probeOrder = order;
        probeSeen = null;
        boolean wasChecking = owner.checkingCosts;
        owner.checkingCosts = true;
        try {
            ManaCostBeingPaid m = toPayLike(realCost, mc, ability);
            forge.game.cost.CostAdjustment.adjust(m, ability, owner.getPlayer(), new CardCollection(), true, false);
            return m.toString();
        } finally {
            probeOrder = null;
            owner.checkingCosts = wasChecking;
        }
    }

    /** The cost PlaySpellAbility.payManaCost adjusts: the real cost with the announced or computed X. */
    private static ManaCostBeingPaid toPayLike(ManaCost realCost, CostPartMana mc, SpellAbility ability) {
        ManaCostBeingPaid toPay = new ManaCostBeingPaid(realCost);
        String xInCard = ability.getParamOrDefault("XAlternative", ability.getSVar("X"));
        if (mc != null && mc.getAmountOfX() > 0 && !"Count$xPaid".equals(xInCard)) {
            toPay.setXManaCostPaid(AbilityUtils.calculateAmount(ability.getHostCard(), xInCard, ability), ability.getXColor());
        } else if (ability.getXManaCostPaid() != null) {
            toPay.setXManaCostPaid(ability.getXManaCostPaid(), ability.getXColor());
        }
        return toPay;
    }

    private static List<List<StaticAbility>> permutations(List<StaticAbility> items) {
        List<List<StaticAbility>> out = new ArrayList<>();
        if (items.size() <= 1) {
            out.add(new ArrayList<>(items));
            return out;
        }
        for (int i = 0; i < items.size(); i++) {
            List<StaticAbility> rest = new ArrayList<>(items);
            StaticAbility first = rest.remove(i);
            for (List<StaticAbility> p : permutations(rest)) {
                p.add(0, first);
                out.add(p);
            }
        }
        return out;
    }
}
