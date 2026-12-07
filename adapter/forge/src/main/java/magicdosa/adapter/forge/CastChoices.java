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
 * Checks behind the choices made while casting (collaborator of {@link AgentPlayerController}; no state): which
 * announced numbers (X and the like) leave the cost payable given the later announcements, which mode lists fit what
 * was offered, and whether a set of optional costs is payable.
 */
final class CastChoices {
    private final AgentPlayerController owner;

    CastChoices(AgentPlayerController owner) {
        this.owner = owner;
    }

    /** Upper end of an announced value worth offering: the pool and the hand bound what a cost can use. */
    int cap(int min, int max) {
        long c = (long) min + owner.getPlayer().getManaPool().totalMana() + owner.getPlayer().getCardsIn(ZoneType.Hand).size() + 20;
        return (int) Math.min(max, c);
    }

    /** X, or a name of the Announce list, of a spell or ability being cast or activated (not a number while resolving). */
    static boolean castingAnnouncement(SpellAbility ability, String announce) {
        return "X".equals(announce) || announceList(ability).contains(announce);
    }

    private static List<String> announceList(SpellAbility ability) {
        List<String> out = new ArrayList<>();
        String a = ability.getParam("Announce");
        if (a != null) {
            for (String v : a.split(",")) {
                out.add(v.trim());
            }
        }
        return out;
    }

    /** What Forge announces after {@code announce} for this cast: later names of the Announce list, then X. */
    static List<String> laterAnnouncements(SpellAbility ability, String announce) {
        List<String> list = announceList(ability);
        List<String> out = new ArrayList<>();
        int i = list.indexOf(announce);
        if (i >= 0) {
            out.addAll(list.subList(i + 1, list.size()));
        }
        boolean xInList = list.stream().anyMatch("X"::equalsIgnoreCase);
        Cost cost = ability.getPayCosts();
        if (!"X".equals(announce) && !xInList && cost != null && cost.hasXInAnyCostPart()
                && "Count$xPaid".equals(ability.getParamOrDefault("XAlternative", ability.getSVar("X")))) {
            out.add("X");
        }
        return out;
    }

    /** With {@code var} = {@code value}: can some values of the {@code later} announcements make the cost payable? */
    boolean feasible(SpellAbility ability, String var, int value, List<String> later) {
        Card host = ability.getHostCard();
        Integer oldX = ability.getXManaCostPaid();
        String oldSa = ability.hasSVar(var) ? ability.getSVar(var) : null;
        String oldCard = host.hasSVar(var) ? host.getSVar(var) : null;
        try {
            if ("X".equals(var)) {
                ability.setXManaCostPaid(value);
            } else {
                ability.setSVar(var, Integer.toString(value));
                host.setSVar(var, Integer.toString(value));
            }
            if (later.isEmpty()) {
                return costPayable(ability);
            }
            String next = later.get(0);
            org.apache.commons.lang3.Range<Integer> r = AbilityUtils.getAnnouncementBounds(ability, next);
            for (int v = r.getMinimum(); v <= cap(r.getMinimum(), r.getMaximum()); v++) {
                if (feasible(ability, next, v, later.subList(1, later.size()))) {
                    return true;
                }
            }
            return false;
        } finally {
            if ("X".equals(var)) {
                ability.setXManaCostPaid(oldX);
            } else {
                if (oldSa == null) {
                    ability.removeSVar(var);
                } else {
                    ability.setSVar(var, oldSa);
                }
                if (oldCard == null) {
                    host.removeSVar(var);
                } else {
                    host.setSVar(var, oldCard);
                }
            }
        }
    }

    /** The context without modes when {@code ability} is a charm: its modes are chosen after its announcements. */
    static DecisionContext.Builder withoutCharmModes(DecisionContext.Builder b, SpellAbility ability) {
        return ability.getRootAbility().getApi() == forge.game.ability.ApiType.Charm ? b.clearModes() : b;
    }

    /** The whole cost with the values announced now: non-mana parts payable, the adjusted mana cost by pool and sources. */
    private boolean costPayable(SpellAbility ability) {
        Cost cost = ability.getPayCosts();
        if (cost == null) {
            return true;
        }
        Cost adjusted = forge.game.cost.CostAdjustment.adjust(cost, ability, false);
        if (!forge.game.cost.CostPayment.canPayAdditionalCosts(adjusted, ability, false)) {
            return false;
        }
        for (forge.game.cost.CostPart p : adjusted.getCostParts()) {
            // Forge checks "N or more card types among them" over all the cards, not the number to exile (escape's X)
            if (p instanceof forge.game.cost.CostExile ex
                    && !ExileWithTypes.payable(ex, ability, ability.getActivatingPlayer(), ex.getAbilityAmount(ability))) {
                return false;
            }
        }
        CostPartMana part = adjusted.getCostMana();
        if (part == null) {
            return true;
        }
        ManaCostBeingPaid m = new ManaCostBeingPaid(part.getManaCostFor(ability));
        if (m.getXcounter() > 0) {
            Integer x = ability.getXManaCostPaid();
            m.setXManaCostPaid(x == null ? 0 : x, ability.getXColor());
        }
        forge.game.cost.CostAdjustment.adjust(m, ability, owner.getPlayer(), null, true, false);
        return ManaPayments.payableWithSources(owner.getPlayer(), m, ability);
    }

    /** Forge AI's modes as the offered objects (its own list may hold copies): the same object, else the same text. */
    static List<AbilitySub> asOffered(List<AbilitySub> possible, List<AbilitySub> chosen) {
        if (chosen == null) {
            return null;
        }
        List<AbilitySub> out = new ArrayList<>();
        for (AbilitySub c : chosen) {
            AbilitySub match = possible.contains(c) ? c : null;
            for (int i = 0; i < possible.size() && match == null; i++) {
                if (!out.contains(possible.get(i)) && possible.get(i).getDescription().equals(c.getDescription())) {
                    match = possible.get(i);
                }
            }
            out.add(match == null ? c : match);
        }
        return out;
    }

    static boolean fits(List<AbilitySub> modes, List<AbilitySub> possible, int min, int num) {
        return modes != null && modes.size() >= min && modes.size() <= num && possible.containsAll(modes)
            && new java.util.HashSet<>(modes).size() == modes.size();
    }

    boolean payableWith(SpellAbility sa, List<OptionalCostValue> costs) {
        owner.checkingCosts = true;
        try {
            return ManaPayments.payableNow(owner.getPlayer(), GameActionUtil.addOptionalCosts(sa, costs));
        } finally {
            owner.checkingCosts = false;
        }
    }
}
