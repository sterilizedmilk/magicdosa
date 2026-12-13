package magicdosa.adapter.forge;

import forge.ai.AiCostDecision;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.cost.CostCollectEvidence;
import forge.game.cost.CostDiscard;
import forge.game.cost.CostExile;
import forge.game.cost.CostPart;
import forge.game.cost.CostReturn;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTapType;
import forge.game.cost.PaymentDecision;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Non-mana costs of an agent seat's spells and abilities (2026-11-06 decision, deck item 2: the cards a cost uses are
 * chosen by agent-core). Covers the plain forms of sacrifice, discard, exile, tap and return costs with a number of
 * cards; a choice with only one outcome (the source itself, exactly as many valid cards as needed) is made without
 * asking. Other forms and other cost parts are answered by Forge AI; the uncommon forms are recorded as intended
 * delegations.
 */
final class AgentCostDecision extends AiCostDecision {
    private final AgentPlayerController agent;

    AgentCostDecision(AgentPlayerController agent, Player player, SpellAbility sa, boolean effect) {
        super(player, sa, effect);
        this.agent = agent;
    }

    /** Asks for {@code amount} of {@code options}; forced choices are made without asking. */
    private PaymentDecision choose(CostPart cost, CardCollectionView options, int amount, Supplier<PaymentDecision> forgeAi) {
        if (amount == 0) {
            return PaymentDecision.number(0);
        }
        if (options.size() < amount) {
            return null;
        }
        if (options.size() == amount) {
            return PaymentDecision.card(options);
        }
        List<Card> chosen = agent.costOrder.chooseCostCards(cost.getClass().getSimpleName(), options, amount, ability, () -> {
            PaymentDecision d = forgeAi.get(); // Forge AI's payment, when the decision is delegated to it
            return d == null ? null : d.cards;
        });
        return chosen == null ? forgeAi.get() : PaymentDecision.card(new CardCollection(chosen));
    }

    private PaymentDecision delegated(CostPart cost, Supplier<PaymentDecision> forgeAi) {
        agent.costOrder.costDelegated(cost.getClass().getSimpleName() + "(" + cost.getType() + ")");
        return forgeAi.get();
    }

    private static boolean plainType(String type) {
        return !type.contains("+") && !type.equals("All") && !type.equals("OriginalHost");
    }

    /**
     * A card type with at most a color and "other than this card" (2026-11-10: Card.White+Other for March of
     * Otherworldly Light and Solitude's evoke, Card.Blue+Other for Force of Negation): CardLists.getValidCards reads it,
     * and the spell itself is on the stack while its costs are paid, so it is not among the hand cards anyway.
     */
    private static boolean plainOrOther(String type) {
        return plainType(type) || type.matches("[A-Za-z]+(\\.[A-Za-z]+)?\\+Other");
    }

    @Override
    public PaymentDecision visit(CostSacrifice cost) {
        if (cost.payCostFromSource()) {
            return super.visit(cost);
        }
        if (!plainType(cost.getType()) || cost.getAmount().equals("All")) {
            return delegated(cost, () -> super.visit(cost));
        }
        CardCollectionView list = CardLists.filter(player.getCardsIn(ZoneType.Battlefield),
            CardPredicates.canBeSacrificedBy(ability, isEffect()));
        list = CardLists.getValidCards(list, cost.getType().split(";"), player, source, ability);
        return choose(cost, list, cost.getAbilityAmount(ability), () -> super.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDiscard cost) {
        String type = cost.getType();
        if (cost.payCostFromSource() || type.equals("Hand") || type.equals("LastDrawn") || type.equals("Random")) {
            return super.visit(cost); // no choice
        }
        if (!plainType(type)) {
            return delegated(cost, () -> super.visit(cost));
        }
        CardCollectionView hand = CardLists.getValidCards(player.getCardsIn(ZoneType.Hand), type.split(";"), player, source, ability);
        return choose(cost, hand, cost.getAbilityAmount(ability), () -> super.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExile cost) {
        String type = cost.getType();
        if (cost.payCostFromSource() || type.equals("All")
                || (cost.from.size() == 1 && cost.from.get(0) == ZoneType.Library)) {
            return super.visit(cost); // no choice
        }
        if (ExileWithTypes.typesNeeded(cost) >= 0) {
            return agentChooses("ExileWithTypes") ? exileWithTypesByAgent(cost) : delegated(cost, () -> exileWithTypes(cost));
        }
        if (!plainOrOther(type) || type.contains("FromTopGrave")) {
            return delegated(cost, () -> super.visit(cost));
        }
        CardCollection list = cost.zoneRestriction != 1
            ? new CardCollection(player.getGame().getCardsIn(cost.from)) : new CardCollection(player.getCardsIn(cost.from));
        list = CardLists.getValidCards(list, type.split(";"), player, source, ability);
        list = CardLists.filter(list, CardPredicates.canExiledBy(ability, isEffect()));
        return choose(cost, list, cost.getAbilityAmount(ability), () -> super.visit(cost));
    }

    /**
     * The agent's answer to an exile cost with N or more card types among the cards (12-14 delegation removal, switch
     * {@code ExileWithTypes}): one card at a time, each from the cards that still leave the types reachable with the
     * picks left ({@link ExileWithTypes#feasible}).
     */
    private PaymentDecision exileWithTypesByAgent(CostExile cost) {
        int amount = cost.getAbilityAmount(ability);
        int needed = ExileWithTypes.typesNeeded(cost);
        List<Card> left = new ArrayList<>(ExileWithTypes.candidates(cost, ability, player, isEffect()));
        List<Card> chosen = new ArrayList<>();
        Supplier<List<Card>> forgeAi = forgeAiOrder(() -> exileWithTypes(cost));
        while (chosen.size() < amount) {
            CardCollection options = new CardCollection(ExileWithTypes.feasible(chosen, left, needed, amount));
            if (options.isEmpty()) {
                return null;
            }
            List<Card> pick = options.size() == 1 ? List.of(options.get(0))
                : agent.costOrder.chooseCostCards("CostExile", options, 1, ability, () -> nextOf(forgeAi.get(), options));
            if (pick == null || pick.size() != 1) {
                return null;
            }
            chosen.add(pick.get(0));
            left.remove(pick.get(0));
        }
        return PaymentDecision.card(new CardCollection(chosen));
    }

    /**
     * The delegated answer to an exile cost with N or more card types among the cards (Nethergoyf's escape). Forge AI
     * cannot pay it ({@link ExileWithTypes}), so this takes the cards in Forge AI's order of preference for exiling
     * ({@code ComputerUtil.chooseExileFromList}) and keeps the ones that leave the types reachable. Still Forge AI's
     * choice in kind, recorded as the intended delegation it was; moving it to agent-core is audit-adapter D2.
     */
    private PaymentDecision exileWithTypes(CostExile cost) {
        int amount = cost.getAbilityAmount(ability);
        CardCollection list = ExileWithTypes.candidates(cost, ability, player, isEffect());
        CardCollection preferred = forge.ai.ComputerUtil.chooseExileFromList(player, new CardCollection(list), source,
            list.size(), ability, isEffect());
        List<Card> chosen = ExileWithTypes.choose(preferred == null ? list : preferred, ExileWithTypes.typesNeeded(cost), amount);
        return chosen == null ? null : PaymentDecision.card(new CardCollection(chosen));
    }

    @Override
    public PaymentDecision visit(CostTapType cost) {
        String type = cost.getType();
        if (!plainType(type) || type.contains("sharesCreatureTypeWith") || cost.getAmount().equals("Any")) {
            return delegated(cost, () -> super.visit(cost));
        }
        CardCollection list = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), type.split(";"), player, source, ability);
        list = CardLists.filter(list, ability.isCrew() ? CardPredicates.CAN_CREW : CardPredicates.CAN_TAP);
        return choose(cost, list, cost.getAbilityAmount(ability), () -> super.visit(cost));
    }

    /**
     * Collect evidence N (12-02, Detective's Phoenix's bestow): the cards are chosen by a total mana value, which the
     * protocol's card choices cannot state yet (a "total MV >= N" constraint is a stage-2 design change, with convoke).
     * Until then Forge AI chooses them as a recorded intended delegation, never a silent answer.
     */
    @Override
    public PaymentDecision visit(CostCollectEvidence cost) {
        int needed = cost.getAbilityAmount(ability);
        if (needed <= 0) {
            return super.visit(cost);
        }
        if (!agentChooses("CostCollectEvidence")) {
            agent.costOrder.costDelegated("CostCollectEvidence");
            return super.visit(cost);
        }
        // 12-14 delegation removal (switch, off by default): one card at a time, until the total mana value reaches N
        // (the protocol has no "total mana value at least N" constraint; one pick per request states it exactly)
        CardCollection left = CardLists.filter(player.getCardsIn(ZoneType.Graveyard), CardPredicates.canExiledBy(ability, isEffect()));
        CardCollection chosen = new CardCollection();
        Supplier<List<Card>> forgeAi = forgeAiOrder(() -> super.visit(cost));
        int total = 0;
        while (total < needed) {
            if (left.isEmpty()) {
                return null;
            }
            CardCollection options = left;
            List<Card> pick = agent.costOrder.chooseCostCards("CostCollectEvidence", left, 1, ability,
                () -> nextOf(forgeAi.get(), options));
            if (pick == null || pick.size() != 1) {
                return null;
            }
            chosen.add(pick.get(0));
            left.remove(pick.get(0));
            total += pick.get(0).getCMC();
        }
        return PaymentDecision.card(chosen);
    }

    /**
     * Forge AI's whole answer to a cost, computed once when first needed: the answer a one-card-at-a-time request takes
     * its next card from when it is delegated (a seat whose policy is Forge AI).
     */
    private static Supplier<List<Card>> forgeAiOrder(Supplier<PaymentDecision> forgeAi) {
        List<List<Card>> once = new ArrayList<>();
        return () -> {
            if (once.isEmpty()) {
                PaymentDecision d = forgeAi.get();
                once.add(d == null || d.cards == null ? List.of() : new ArrayList<>(d.cards));
            }
            return once.get(0);
        };
    }

    /** The first card of {@code forgeAi} among {@code options}, as a one-card answer (none: Forge AI's answer does not fit). */
    private static List<Card> nextOf(List<Card> forgeAi, java.util.Collection<Card> options) {
        for (Card c : forgeAi) {
            if (options.contains(c)) {
                return List.of(c);
            }
        }
        return List.of();
    }

    /**
     * 12-14 delegation removal (user decision, from generation 2): whether the agent chooses this cost's cards, which
     * Forge AI chose before as an intended delegation. One switch per cost, {@code -Dmagicdosa.delegation.cost.<cost>=true}
     * (CostCollectEvidence, ExileWithTypes), default off; the runner passes it to agent-core, so the real game and the
     * shadow ask alike.
     */
    static boolean agentChooses(String cost) {
        return Boolean.getBoolean("magicdosa.delegation.cost." + cost);
    }

    @Override
    public PaymentDecision visit(CostReturn cost) {
        if (cost.payCostFromSource()) {
            return super.visit(cost);
        }
        if (!plainType(cost.getType())) {
            return delegated(cost, () -> super.visit(cost));
        }
        CardCollection list = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), cost.getType().split(";"), player, source, ability);
        return choose(cost, list, cost.getAbilityAmount(ability), () -> super.visit(cost));
    }
}
