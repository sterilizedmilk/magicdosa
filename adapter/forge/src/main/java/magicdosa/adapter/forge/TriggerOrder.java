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
 * The order simultaneous triggers go on the stack: the TRIGGER_ORDER request, copies nothing tells apart, and putting
 * the ordered list on the stack. Stateless.
 */
final class TriggerOrder {
    private final AgentPlayerController owner;

    TriggerOrder(AgentPlayerController owner) {
        this.owner = owner;
    }

    /**
     * Whether every entry is a copy of the same spell or ability with the same choices so far (targets, X, modes, the
     * permission to choose new targets): nothing tells the copies apart, so their order is no choice.
     */
    static boolean sameCopies(ForgeGameSession session, List<SpellAbility> entries) {
        Object first = null;
        for (SpellAbility sa : entries) {
            if (!sa.isCopied()) {
                return false;
            }
            List<Object> shown = new ArrayList<>();
            shown.add(sa.isSpell() ? session.keys().spellKey(sa) : session.keys().abilityKey(sa));
            shown.add(session.targets(sa));
            shown.add(sa.getXManaCostPaid());
            shown.add(sa.isMayChooseNewTargets());
            List<String> modes = new ArrayList<>();
            for (SpellAbility sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
                modes.add(sub.getDescription());
            }
            shown.add(modes);
            if (first == null) {
                first = shown;
            } else if (!first.equals(shown)) {
                return false;
            }
        }
        return first != null;
    }

    /**
     * The order simultaneous triggers go on the stack (TRIGGER_ORDER, Q9 ordered selection): candidates are the IDs
     * issued when they triggered; the first one picked resolves first. Copies that nothing tells apart are put on in
     * Forge's order (no choice); other lists with an entry that has no trigger ID are left to Forge AI (an intended
     * delegation, watched by AllPairings).
     */
    List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (activePlayerSAs.size() < 2) {
            return activePlayerSAs;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (SpellAbility sa : activePlayerSAs) {
            long id = owner.session.triggerId(sa);
            if (!sa.isTrigger() || id == 0) {
                if (sameCopies(owner.session, activePlayerSAs)) {
                    // copies of one spell or ability that do not differ yet (replicate: Consign to Memory's copies get
                    // their new targets after they are on the stack): every order is the same (audit 2026-11-29, S3)
                    return activePlayerSAs;
                }
                // intended delegation, watched by AllPairings; reported as stacked (last to first)
                List<SpellAbility> r = owner.forgeAiOrderSimultaneousSa(activePlayerSAs);
                owner.reportTriggerOrder(r, true);
                return r;
            }
            magicdosa.protocol.v1.TriggerSource.Builder src = magicdosa.protocol.v1.TriggerSource.newBuilder()
                .setSourceId(owner.session.ids().idOf(sa.getHostCard())); // protocol 25
            AbilityKey key = owner.session.keys().abilityKey(sa);
            if (key != null) {
                src.setAbility(key);
            }
            candidates.add(Candidate.newBuilder().setTriggeredAbilityId(id).setTriggerSource(src).build());
        }
        int n = activePlayerSAs.size();
        List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_TRIGGER_ORDER, "orderSimultaneousSa", candidates,
            SelectionConstraints.newBuilder().setMin(n).setMax(n).setOrdered(true).build(), null,
            () -> Asking.indicesOf(activePlayerSAs, owner.forgeAi(() -> owner.forgeAiOrderSimultaneousSa(new ArrayList<>(activePlayerSAs)))));
        if (chosen == null) {
            // AiController.orderPlaySa removes entries from the list it is given (upstream candidate): a copy
            List<SpellAbility> r = owner.forgeAi(() -> owner.forgeAiOrderSimultaneousSa(new ArrayList<>(activePlayerSAs)));
            owner.reportTriggerOrder(r, true); // stacked last to first below (no event before 2026-12-02)
            return r;
        }
        List<SpellAbility> out = new ArrayList<>();
        for (int i : chosen) {
            out.add(activePlayerSAs.get(i));
        }
        // the event lists them in the order they go on the stack (TriggerOrderChoice: first = put on the stack first);
        // orderAndPlaySimultaneousSa puts this list on the stack from its last entry to its first (the first chosen ends
        // on top), so the event is the chosen order reversed (it was the chosen order: a shadow replaying this seat as
        // the other seat stacked them the other way round, gate 1 step 3 n30-g1)
        TriggerOrderChoice.Builder t = TriggerOrderChoice.newBuilder().setSeat(owner.session.seat(owner.getPlayer()));
        for (int k = chosen.size() - 1; k >= 0; k--) {
            t.addAbilityIds(candidates.get(chosen.get(k)).getTriggeredAbilityId());
        }
        owner.session.reportAction(b -> b.setTriggerOrder(t));
        return out;
    }

    /** Puts the seat's simultaneous triggers on the stack as a human player would: ordered, then each one set up. */
    void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        List<SpellAbility> entries = List.copyOf(activePlayerSAs);
        owner.session.beginStacking(entries);
        try {
            List<SpellAbility> ordered = owner.orderSimultaneousSa(activePlayerSAs);
            for (int i = ordered.size() - 1; i >= 0; i--) {
                SpellAbility next = ordered.get(i);
                if (next.isTrigger() && !next.isCopied()) {
                    PlaySpellAbility.playSpellAbility(owner, owner.getPlayer(), next);
                } else {
                    if (next.isCopied()) {
                        if (next.isSpell()) {
                            if (!next.getHostCard().isInZone(ZoneType.Stack)) {
                                next.setHostCard(owner.getPlayer().getGame().getAction().moveToStack(next.getHostCard(), next));
                            } else {
                                owner.getPlayer().getGame().getStackZone().add(next.getHostCard());
                            }
                        }
                        if (next.isMayChooseNewTargets()) {
                            next.setupNewTargets(owner.getPlayer());
                        }
                    }
                    owner.getPlayer().getGame().getStack().add(next);
                }
            }
        } finally {
            owner.session.endStacking(entries);
        }
    }
}
