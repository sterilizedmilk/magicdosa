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
 * Card and entity choices asked of agent-core (collaborator of {@link AgentPlayerController}): one request per choice
 * with Forge AI's answer as the delegation, groups of permanents, orders, numbers and names.
 */
final class CardChoices {
    private final AgentPlayerController owner;

    CardChoices(AgentPlayerController owner) {
        this.owner = owner;
    }

    // ---- choices while something resolves (Q9 multi-selects; hidden cards are shown to the chooser first) ----

    /** Cards chosen from {@code options}, {@code min}..{@code max}; null when agent-core gave no usable answer. */
    <T extends Card> List<T> chooseCards(String method, List<T> options, int min, int max, boolean ordered,
                                                 SpellAbility sa, String prompt,
                                                 java.util.function.Supplier<? extends java.util.Collection<?>> forgeAi) {
        owner.session.showTo(owner.decider, options);
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : options) {
            candidates.add(Candidate.newBuilder().setCardId(owner.session.ids().idOf(c)).build());
        }
        List<Integer> chosen = owner.session.whileShown(owner.decider, options, () -> owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, method,
            candidates, SelectionConstraints.newBuilder().setMin(min).setMax(max).setOrdered(ordered).build(),
            owner.asking.context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> forgeAi == null ? null : Asking.indicesOf(options, forgeAi.get())));
        if (chosen == null) {
            return null;
        }
        List<T> out = new ArrayList<>();
        chosen.forEach(i -> out.add(options.get(i)));
        return out;
    }

    /** Players and cards chosen from {@code options}; candidates are object references. */
    <T extends GameEntity> List<T> chooseEntities(String method, List<T> options, int min, int max,
                                                          SpellAbility sa, String prompt,
                                                          java.util.function.Supplier<? extends java.util.Collection<?>> forgeAi) {
        List<Card> cards = new ArrayList<>();
        options.forEach(o -> {
            if (o instanceof Card c) {
                cards.add(c);
            }
        });
        owner.session.showTo(owner.decider, cards);
        List<Candidate> candidates = new ArrayList<>();
        for (T o : options) {
            candidates.add(Candidate.newBuilder().setTarget(owner.session.ref(o)).build());
        }
        List<Integer> chosen = owner.session.whileShown(owner.decider, cards, () -> owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, method,
            candidates, Asking.between(min, max), owner.asking.context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> forgeAi == null ? null : Asking.indicesOf(options, forgeAi.get())));
        if (chosen == null) {
            return null;
        }
        List<T> out = new ArrayList<>();
        chosen.forEach(i -> out.add(options.get(i)));
        return out;
    }

    boolean yesNo(String method, SpellAbility sa, String prompt, java.util.function.BooleanSupplier forgeAi) {
        List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, method,
            List.of(Asking.option(0, "no"), Asking.option(1, "yes")), Asking.ONE, owner.asking.context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> List.of(forgeAi.getAsBoolean() ? 1 : 0));
        if (chosen == null) {
            throw new NoAnswer();
        }
        return chosen.get(0) == 1;
    }

    /** No usable answer from agent-core (already recorded as an unintended fallback): Forge AI answers. */
    static final class NoAnswer extends RuntimeException {
        NoAnswer() {
            super(null, null, false, false);
        }
    }

    /**
     * The seat just declined to take a card in a library search (answered "done" with none): Forge then asks "Cancel
     * search?" (ChangeZoneEffect, confirmAction ChangeZoneGeneral), and "no" only asks the same selection again, which
     * adds no outcome and let a search loop on the pair (gate 1 step 3, 2026-11-26: 168 rounds in one game). The
     * confirmation takes the seat's own answer: yes.
     */
    boolean declinedZoneChange;

    CardCollectionView chooseGroup(String method, CardCollectionView valid, int min, int max, SpellAbility sa,
                                           String prompt, java.util.function.Supplier<CardCollectionView> forgeAi) {
        List<Card> options = owner.byEntityId(valid);
        int lo = Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new CardCollection(options.subList(0, hi));
        }
        List<Card> chosen = chooseCards(method, options, lo, hi, false, sa, prompt, () -> owner.forgeAi(forgeAi));
        return chosen == null ? owner.forgeAi(forgeAi) : new CardCollection(chosen);
    }

    int numberFrom(String method, int min, int max, SpellAbility sa, String prompt,
                           java.util.function.Supplier<Integer> forgeAi) {
        if (max <= min) {
            return min;
        }
        int hi = Math.min(max, min + 30);
        List<Candidate> candidates = new ArrayList<>();
        for (int v = min; v <= hi; v++) {
            candidates.add(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(v - min).setX(v)
                .setLabel("number")).build());
        }
        List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, method, candidates, Asking.ONE,
            owner.asking.context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> { Integer v = owner.forgeAi(forgeAi); return v == null || v < min || v - min >= candidates.size() ? null : List.of(v - min); });
        return chosen == null ? owner.forgeAi(forgeAi) : min + chosen.get(0);
    }

    /** {@code cards} in the order the {@code preferred} lists give them (first list first), the rest after in their own order. */
    static List<Card> inOrderOf(List<Card> cards, java.util.Collection<Card> first, java.util.Collection<Card> second) {
        List<Card> out = new ArrayList<>();
        for (java.util.Collection<Card> list : List.of(first, second)) {
            for (Card c : list) {
                if (cards.contains(c) && !out.contains(c)) {
                    out.add(c);
                }
            }
        }
        for (Card c : cards) {
            if (!out.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    /** The order of {@code cards}, asked when there is more than one; null when agent-core gave no usable answer. */
    List<Card> order(String method, List<Card> cards,
                             java.util.function.Supplier<? extends java.util.Collection<?>> forgeAi) {
        if (cards.size() < 2) {
            return cards;
        }
        return chooseCards(method, cards, cards.size(), cards.size(), true, null, method, forgeAi);
    }

    String nameFrom(String method, Map<String, String> names, SpellAbility sa, String message,
                            java.util.function.Supplier<String> forgeAi) {
        if (names.size() <= 1) {
            return names.isEmpty() ? owner.forgeAi(forgeAi) : names.values().iterator().next();
        }
        List<String> oracles = new ArrayList<>(names.keySet());
        List<Candidate> candidates = new ArrayList<>();
        oracles.forEach(o -> candidates.add(Candidate.newBuilder().setNamedOracleId(o).build()));
        List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_NAME, method, candidates, Asking.ONE,
            owner.asking.context(sa).setEnginePrompt(message == null ? "name a card" : message).build(),
            () -> { String n = owner.forgeAi(forgeAi);
                for (int k = 0; k < oracles.size(); k++) {
                    if (names.get(oracles.get(k)).equals(n)) {
                        return List.of(k);
                    }
                }
                return null; });
        return chosen == null ? owner.forgeAi(forgeAi) : names.get(oracles.get(chosen.get(0)));
    }
}
