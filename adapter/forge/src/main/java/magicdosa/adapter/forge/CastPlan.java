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
 * What Forge AI planned for the action being played (collaborator of {@link AgentPlayerController}): the spell or
 * ability it chose with its targets, modes and X, and the action it was making mana for. The controller's requests
 * offer these as Forge AI's answer when agent-core delegates or gives none.
 */
final class CastPlan {
    private final AgentPlayerController owner;

    CastPlan(AgentPlayerController owner) {
        this.owner = owner;
    }

    static final forge.ai.AiCardMemory.MemorySet[] HELD_MANA = {
        forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_MAIN2, forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_DECLBLK,
        forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_ENEMY_DECLBLK,
        forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_NEXT_SPELL};

    /**
     * Runs Forge AI's logic for a part of a cast in progress with the X the cast announced kept: Forge AI sets X on
     * the ability while it weighs it (ComputerUtilCost.setMaxXValue), which would change the announced X of the shadow's
     * cast (Kozilek's Command announced X=0 and was paid as X=5) where the real game's cast, answered by agent-core,
     * keeps it.
     */
    static <T> T keepingX(SpellAbility root, java.util.function.Supplier<T> forgeAi) {
        Integer x = root.getXManaCostPaid();
        try {
            return forgeAi.get();
        } finally {
            root.setXManaCostPaid(x);
        }
    }

    // Forge AI's plan for the action it chose: it sets targets, modes and X while it weighs the action; the play path
    // asks for them again (and resets them first), so the delegated answers take them from here
    SpellAbility planned;
    private final Map<SpellAbility, List<GameObject>> plannedTargets = new java.util.IdentityHashMap<>();
    List<AbilitySub> plannedModes;
    Integer plannedX;

    void rememberPlan(SpellAbility want) {
        planned = want;
        plannedTargets.clear();
        for (SpellAbility part = want; part != null; part = part.getSubAbility()) {
            if (part.usesTargeting() && !part.getTargets().isEmpty()) {
                plannedTargets.put(part, new ArrayList<>(part.getTargets()));
            }
        }
        plannedModes = want.getChosenList() == null ? null : new ArrayList<>(want.getChosenList());
        plannedX = want.getXManaCostPaid();
    }

    /** Forge AI's planned targets of {@code s} when it is a part of the planned action and they are offered. */
    List<GameObject> plannedTargetsOf(SpellAbility s, List<GameObject> options, int min, int max) {
        if (planned == null || s.getRootAbility() != planned.getRootAbility()) {
            return null;
        }
        List<GameObject> t = plannedTargets.get(s);
        return t != null && t.size() >= min && t.size() <= max && options.containsAll(t) ? t : null;
    }

    /** The action Forge AI chose and is making mana for (priority actions in the same window). */
    SpellAbility forgeAiIntent;
    private int intentTurn;
    private forge.game.phase.PhaseType intentPhase;
    private int intentStack;
    private forge.game.zone.ZoneType intentZone;

    void rememberIntent(SpellAbility want) {
        forgeAiIntent = want;
        intentTurn = owner.game().getPhaseHandler().getTurn();
        intentPhase = owner.game().getPhaseHandler().getPhase();
        intentStack = owner.game().getStack().size();
        intentZone = want.getHostCard().getZone() == null ? null : want.getHostCard().getZone().getZoneType();
    }

    /** Whether the remembered action is still the one being paid for: same window, its card where it was. */
    boolean intentStillOn() {
        if (forgeAiIntent == null) {
            return false;
        }
        Card host = owner.game().getCardState(forgeAiIntent.getHostCard());
        return intentTurn == owner.game().getPhaseHandler().getTurn() && intentPhase == owner.game().getPhaseHandler().getPhase()
            && intentStack == owner.game().getStack().size() && host != null && host.getZone() != null
            && host.getZone().getZoneType() == intentZone;
    }

    /** The combination that pays most of the remembered action's remaining cost (colored shards first); -1: none. */
    int comboForIntent(List<Map<Byte, Integer>> combos) {
        if (!intentStillOn()) {
            return -1;
        }
        ManaCostBeingPaid rest = remainingCost(forgeAiIntent);
        if (rest == null || rest.isPaid()) {
            return -1;
        }
        int best = -1;
        int bestScore = -1;
        for (int i = 0; i < combos.size(); i++) {
            List<forge.card.mana.ManaCostShard> shards = new ArrayList<>(rest.getUnpaidShards());
            int score = 0;
            for (Map.Entry<Byte, Integer> e : combos.get(i).entrySet()) {
                for (int k = 0; k < e.getValue(); k++) {
                    forge.card.mana.ManaCostShard hit = null;
                    for (forge.card.mana.ManaCostShard sh : shards) {
                        if (sh != forge.card.mana.ManaCostShard.GENERIC && sh.canBePaidWithManaOfColor(e.getKey())) {
                            hit = sh;
                            break;
                        }
                    }
                    if (hit != null) {
                        score += 10;
                    } else if (shards.contains(forge.card.mana.ManaCostShard.GENERIC)) {
                        hit = forge.card.mana.ManaCostShard.GENERIC;
                        score += 1;
                    }
                    if (hit != null) {
                        shards.remove(hit);
                    }
                }
            }
            if (score > bestScore) {
                best = i;
                bestScore = score;
            }
        }
        return best;
    }

    /** What the action still needs: its cost as Forge AI computes it less the pool mana it can use; null if unknown. */
    private ManaCostBeingPaid remainingCost(SpellAbility want) {
        ManaCostBeingPaid cost;
        try {
            cost = ComputerUtilMana.calculateManaCost(want.getPayCosts(), want, owner.getPlayer(), true, 0, false);
        } catch (RuntimeException e) {
            return null;
        }
        for (forge.game.mana.Mana m : com.google.common.collect.Lists.newArrayList(owner.getPlayer().getManaPool())) {
            if (!cost.isPaid() && m.meetsManaRestrictions(want) && cost.isNeeded(m, owner.getPlayer().getManaPool())) {
                cost.payMana(m, owner.getPlayer().getManaPool());
            }
        }
        return cost;
    }
}
