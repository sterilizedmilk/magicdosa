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
 * Asking agent-core: the request and its record (decide), the option candidates and decision context a request is
 * built from, and Forge AI's answer as candidate indices for a delegated decision. Stateless.
 */
final class Asking {
    private final AgentPlayerController owner;

    Asking(AgentPlayerController owner) {
        this.owner = owner;
    }

    static final SelectionConstraints ONE = SelectionConstraints.newBuilder().setMin(1).setMax(1).build();

    // ---- asking agent-core ----

    /** Asks agent-core; when it gives no usable answer, records the unintended fallback and returns null. */
    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx) {
        return decide(type, method, candidates, c, ctx, null, null);
    }

    /**
     * {@code forgeAi}: Forge AI's answer to this decision as candidate indices, used when the client delegates the
     * decision to Forge AI (the shadow game's Forge AI: {@link DelegatingClient}); null: not mappable here.
     */
    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx, java.util.function.Supplier<List<Integer>> forgeAi) {
        return decide(type, method, candidates, c, ctx, null, forgeAi);
    }

    /** {@code bundle}: the request is a step of a step bundle (Q18). */
    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx, ForgeGameSession.Bundle bundle) {
        return decide(type, method, candidates, c, ctx, bundle, null);
    }

    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx, ForgeGameSession.Bundle bundle, java.util.function.Supplier<List<Integer>> forgeAi) {
        owner.session.askingMethod = method;
        ForgeGameSession.Asked asked;
        try {
            asked = owner.session.resolveDelegation(
                owner.session.ask(owner.decider, owner.getPlayer(), type, candidates, c, ctx, List.of(), bundle), forgeAi, method);
        } finally {
            owner.session.askingMethod = "";
        }
        if (!asked.ok()) {
            owner.session.record(asked, List.of(), method, true, asked.failure());
            return null;
        }
        owner.session.record(asked, asked.response().getChosenList(), method, false, null);
        return asked.response().getChosenList();
    }

    // ---- delegation to Forge AI: its answer as candidate indices (phase 2 shadow Forge AI policy, reused by phase 3) ----

    /** Indices of the answer's elements in {@code options} (the same object, else an equal one); null when one is missing. */
    static List<Integer> indicesOf(List<?> options, java.util.Collection<?> answer) {
        if (answer == null) {
            return List.of();
        }
        List<Integer> out = new ArrayList<>();
        for (Object a : answer) {
            int found = -1;
            for (int k = 0; k < options.size() && found < 0; k++) {
                if (options.get(k) == a && !out.contains(k)) {
                    found = k;
                }
            }
            for (int k = 0; k < options.size() && found < 0; k++) {
                if (java.util.Objects.equals(options.get(k), a) && !out.contains(k)) {
                    found = k;
                }
            }
            if (found < 0) {
                return null;
            }
            out.add(found);
        }
        return out;
    }

    /** A single answer as a list (none: empty). */
    static <T> List<T> one(T answer) {
        return answer == null ? List.of() : List.of(answer);
    }

    /** The index of a single answer in {@code options}; null when it is not there (or no answer). */
    static List<Integer> indexOf(List<?> options, Object answer) {
        return answer == null ? null : indicesOf(options, List.of(answer));
    }

    /** The index of the option holding the same elements as {@code answer} (optional cost combinations). */
    static List<Integer> sameElements(List<? extends java.util.Collection<?>> options, java.util.Collection<?> answer) {
        java.util.Collection<?> a = answer == null ? List.of() : answer;
        for (int k = 0; k < options.size(); k++) {
            if (options.get(k).size() == a.size() && options.get(k).containsAll(a)) {
                return List.of(k);
            }
        }
        return null;
    }

    static SelectionConstraints between(int min, int max) {
        return SelectionConstraints.newBuilder().setMin(min).setMax(max).build();
    }

    /** An option naming a spell or ability: its source and key (protocol 25, audit B4). */
    Candidate option(int index, String label, SpellAbility sa) {
        OptionCandidate.Builder o = option(index, label).getOption().toBuilder();
        if (sa != null && sa.getHostCard() != null) {
            o.setSourceId(owner.session.ids().idOf(sa.getHostCard()));
            if (sa.isSpell()) {
                o.setSpell(owner.session.keys().spellKey(sa));
            } else {
                AbilityKey k = owner.session.keys().abilityKey(sa);
                if (k != null) {
                    o.setAbility(k);
                }
            }
        }
        return Candidate.newBuilder().setOption(o).build();
    }

    /** An option with typed content (protocol 25, audit B4). */
    static Candidate option(int index, String label, java.util.function.Consumer<OptionCandidate.Builder> typed) {
        OptionCandidate.Builder o = option(index, label).getOption().toBuilder();
        typed.accept(o);
        return Candidate.newBuilder().setOption(o).build();
    }

    static Candidate option(int index, String label) {
        // engine text names cards with Forge's own card number, "Name (45)": not part of the label (the number
        // differs between two games of the same state, e.g. a shadow game)
        return Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(index)
            .setLabel(label.replaceAll(" \\(\\d+\\)", ""))).build();
    }

    /** What a decision made while casting or paying is about (601.2 order: modes, X and costs, targets, payment). */
    DecisionContext.Builder context(SpellAbility sa) {
        DecisionContext.Builder b = DecisionContext.newBuilder();
        if (sa == null) {
            return b;
        }
        b.setSourceId(owner.session.ids().idOf(sa.getHostCard()));
        if (sa.getHostCard().getName().isEmpty()) {
            return b; // Forge's placeholder ability for a choice no card makes (e.g. combat): no key
        }
        SpellAbility root = sa.getRootAbility(); // a resolving sub-ability is named by the spell or ability it belongs to
        if (root.isSpell()) {
            b.setSpell(owner.session.keys().spellKey(root));
        } else {
            // a replacement effect's own ability (a shock land's "enters tapped" unless its life is paid) has only its
            // stack wording: it is named by the replacement effect's paragraph
            AbilityKey k = root.isReplacementAbility() && root.getReplacementEffect() != null
                ? owner.session.keys().abilityKey(root.getReplacementEffect()) : owner.session.keys().abilityKey(root);
            if (k != null) {
                b.setAbility(k);
            }
        }
        b.addAllTargets(owner.session.targets(sa));
        b.addAllModes(owner.session.modes(sa)); // protocol 25
        if (sa.getXManaCostPaid() != null) {
            b.setX(sa.getXManaCostPaid());
        }
        for (Mana m : sa.getPayingMana()) {
            b.addPaid(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
        }
        return b;
    }
}
