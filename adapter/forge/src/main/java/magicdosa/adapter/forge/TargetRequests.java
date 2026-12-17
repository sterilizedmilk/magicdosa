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
 * Targets of a spell or ability being put on the stack (collaborator of {@link AgentPlayerController}; no state): the
 * legal targets of one targeting ability and the request that chooses among them, with Forge AI's planned targets as
 * the delegation.
 */
final class TargetRequests {
    private final AgentPlayerController owner;

    TargetRequests(AgentPlayerController owner) {
        this.owner = owner;
    }

    // ---- targets ----

    boolean chooseTargetsOf(SpellAbility s) {
        TargetRestrictions tgt = s.getTargetRestrictions();
        s.resetTargets(); // Forge may ask again for the same ability (e.g. after a cost changed it)
        if (s.isDividedAsYouChoose()) {
            // dividing damage is an option choice the protocol has no candidates for yet: Forge AI targets it
            owner.session.delegated(owner.getPlayer(), "chooseTargetsFor(divided)", DecisionType.DECISION_TYPE_TARGET, null);
            return owner.getAi().doTrigger(s, true);
        }
        List<GameObject> options = targetOptions(s);
        int min = tgt.getMinTargets(s.getHostCard(), s);
        int max = Math.min(tgt.getMaxTargets(s.getHostCard(), s), options.size());
        if (options.isEmpty() || max == 0) {
            return min == 0;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (GameObject o : options) {
            candidates.add(Candidate.newBuilder().setTarget(owner.session.ref(o)).build());
        }
        SelectionConstraints c = SelectionConstraints.newBuilder().setMin(Math.min(min, max)).setMax(max).build();
        DecisionContext ctx = DecisionContext.newBuilder().setSourceId(owner.session.ids().idOf(s.getHostCard())).build();
        ForgeGameSession.Asked asked;
        SpellAbility wasTargeting = owner.session.targeting(s); // what the request's targets are for (encoder 10 item 1)
        owner.session.askingMethod = "chooseTargetsFor"; // as Asking.decide sets it (the shadow's per-method switches)
        try {
            asked = owner.session.resolveDelegation(
                owner.session.ask(owner.decider, owner.getPlayer(), DecisionType.DECISION_TYPE_TARGET, candidates, c, ctx, List.of()),
                () -> {
                    List<GameObject> plan = owner.castPlan.plannedTargetsOf(s, options, Math.min(min, max), max);
                    if (plan != null) {
                        return Asking.indicesOf(options, plan);
                    }
                    s.resetTargets();
                    CastPlan.keepingX(s.getRootAbility(), () -> owner.forgeAi(() -> owner.getAi().doTrigger(s, true)));
                    List<Object> picked = new ArrayList<>(s.getTargets());
                    s.resetTargets();
                    return Asking.indicesOf(options, picked);
                }, "chooseTargetsFor");
        } finally {
            owner.session.targeting(wasTargeting);
            owner.session.askingMethod = "";
        }
        if (!asked.ok()) {
            owner.session.record(asked, List.of(), "chooseTargetsFor", true, asked.failure());
            return owner.getAi().doTrigger(s, true);
        }
        owner.session.record(asked, asked.response().getChosenList(), "chooseTargetsFor", false, null);
        for (int i : asked.response().getChosenList()) {
            s.getTargets().add(options.get(i));
        }
        return true;
    }

    /** What {@code s} may target now (its targets as they are taken into account by its restrictions). */
    List<GameObject> targetOptions(SpellAbility s) {
        TargetRestrictions tgt = s.getTargetRestrictions();
        List<GameObject> options = new ArrayList<>(tgt.getAllCandidates(s));
        if (tgt.getZone().contains(ZoneType.Stack)) {
            // spells and abilities on the stack are targeted as SpellAbility objects, not as cards
            options.removeIf(o -> o instanceof Card c && c.getZone() != null && c.getZone().is(ZoneType.Stack));
            for (SpellAbilityStackInstance si : owner.getPlayer().getGame().getStack()) {
                if (s.canTarget(si.getSpellAbility())) {
                    options.add(si.getSpellAbility());
                }
            }
        }
        options.removeIf(o -> o == s.getRootAbility() || o == s);
        return options;
    }
}
