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
 * Combat requests: declaring attackers and blockers (asked again after an engine refusal, up to the rejection limit)
 * and dividing combat damage. Stateless.
 */
final class CombatDeclarations {
    private final AgentPlayerController owner;

    CombatDeclarations(AgentPlayerController owner) {
        this.owner = owner;
    }

    /**
     * Records a refused answer (Q15) and adds it to {@code rejections}; false when the refusals are used up, after
     * recording the unintended fallback.
     */
    private boolean rejected(ForgeGameSession.Asked asked, String method, String reason, List<Rejection> rejections,
                             DecisionStats.RejectionKind kind) {
        owner.session.stats().note(method + " refused by Forge: "
            + reason.replaceAll(" \\(\\d+\\)", "").replaceAll("\\d+ creatures", "N creatures"));
        if (rejections.size() + 1 >= AgentPlayerController.MAX_REJECTIONS) {
            owner.session.record(asked, List.of(), method, true, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
            return false;
        }
        owner.session.recordRejected(asked, method, reason, kind);
        rejections.add(Rejection.newBuilder().setDecisionId(asked.request().getDecisionId())
            .addAllChosen(asked.response().getChosenList()).setReason(reason).build());
        return true;
    }

    /**
     * Why a pair selection was refused (deck item 1): breaking a stated rule is agent-core's fault (an ignored
     * constraint); otherwise the request lacked the rule (a missing constraint).
     */
    private static DecisionStats.RejectionKind kind(SelectionConstraints c, List<Candidate> candidates, List<Integer> chosen) {
        Map<Long, Integer> uses = new java.util.HashMap<>();
        for (int i : chosen) {
            Candidate cand = candidates.get(i);
            List<Long> ids = cand.hasAttack() ? List.of(cand.getAttack().getAttackerId())
                : List.of(cand.getBlock().getBlockerId(), cand.getBlock().getAttackerId());
            ids.forEach(id -> uses.merge(id, 1, Integer::sum));
        }
        for (long id : c.getRequiredIdsList()) {
            if (!uses.containsKey(id)) {
                return DecisionStats.RejectionKind.IGNORED_CONSTRAINT;
            }
        }
        for (PairLimit l : c.getPairLimitsList()) {
            int n = uses.getOrDefault(l.getId(), 0);
            if ((l.getMax() > 0 && n > l.getMax()) || (n > 0 && n < l.getMinIfAny())) {
                return DecisionStats.RejectionKind.IGNORED_CONSTRAINT;
            }
        }
        return DecisionStats.RejectionKind.MISSING_CONSTRAINT;
    }

    void declareAttackers(Player attacker, Combat combat) {
        owner.session.syncZones();
        List<Card> creatures = new ArrayList<>();
        List<GameEntity> defenders = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : attacker.getCreaturesInPlay()) {
            if (!CombatUtil.canAttack(c)) {
                continue;
            }
            for (GameEntity d : combat.getDefenders()) {
                if (CombatUtil.canAttack(c, d)) {
                    creatures.add(c);
                    defenders.add(d);
                    candidates.add(Candidate.newBuilder().setAttack(Attack.newBuilder()
                        .setAttackerId(owner.session.ids().idOf(c)).setDefender(owner.session.ref(d))).build());
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        // Q15: the combination rules single pairs cannot show
        SelectionConstraints.Builder c = SelectionConstraints.newBuilder().setMin(0).setMax(candidates.size());
        Map<Card, AttackRequirement> requirements = combat.getAttackConstraints().getRequirements();
        for (Card a : new LinkedHashSet<>(creatures)) {
            long id = owner.session.ids().idOf(a);
            AttackRequirement req = requirements.get(a);
            if (req != null && req.hasRequirement()) {
                c.addRequiredIds(id);
            }
            c.addPairLimits(PairLimit.newBuilder().setId(id).setMax(1));
        }
        List<Rejection> rejections = new ArrayList<>();
        while (true) {
            ForgeGameSession.Asked asked = owner.session.resolveDelegation(
                owner.session.ask(owner.decider, owner.getPlayer(), DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, candidates, c.build(), null, rejections),
                () -> {
                    owner.forgeAi(() -> {
                        owner.forgeAiDeclareAttackers(attacker, combat);
                        return null;
                    });
                    List<Integer> pairs = new ArrayList<>();
                    for (Card a : new ArrayList<>(combat.getAttackers())) {
                        GameEntity d = combat.getDefenderByAttacker(a);
                        int k = -1;
                        for (int i = 0; i < creatures.size() && k < 0; i++) {
                            if (creatures.get(i) == a && defenders.get(i) == d) {
                                k = i;
                            }
                        }
                        combat.removeFromCombat(a);
                        if (k < 0) {
                            return null;
                        }
                        pairs.add(k);
                    }
                    return pairs;
                }, "declareAttackers");
            if (!asked.ok()) {
                owner.session.record(asked, List.of(), "declareAttackers", true, asked.failure());
                break;
            }
            List<Integer> chosen = asked.response().getChosenList();
            String refused = null;
            Set<Card> used = new HashSet<>();
            for (int i : chosen) {
                if (!used.add(creatures.get(i))) {
                    refused = creatures.get(i) + " attacks twice";
                    break;
                }
                combat.addAttacker(creatures.get(i), defenders.get(i));
            }
            if (refused == null && !CombatUtil.validateAttackers(combat)) {
                refused = "attack requirements not met";
            }
            if (refused == null) {
                owner.session.record(asked, chosen, "declareAttackers", false, null);
                return;
            }
            for (Card a : new ArrayList<>(combat.getAttackers())) {
                combat.removeFromCombat(a);
            }
            if (!rejected(asked, "declareAttackers", refused, rejections, kind(c.build(), candidates, chosen))) {
                break;
            }
        }
        owner.forgeAiDeclareAttackers(attacker, combat);
    }

    void declareBlockers(Player defender, Combat combat) {
        owner.session.syncZones();
        List<Card> blockers = new ArrayList<>();
        List<Card> attackers = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        for (Card b : defender.getCreaturesInPlay()) {
            if (!CombatUtil.canBlock(b, combat)) {
                continue;
            }
            for (Card a : combat.getAttackers()) {
                if (CombatUtil.canBlock(a, b, combat)) {
                    blockers.add(b);
                    attackers.add(a);
                    candidates.add(Candidate.newBuilder().setBlock(Block.newBuilder()
                        .setBlockerId(owner.session.ids().idOf(b)).setAttackerId(owner.session.ids().idOf(a))).build());
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        // Q15: blocks per blocker and blockers per attacker (menace and the like)
        SelectionConstraints.Builder c = SelectionConstraints.newBuilder().setMin(0).setMax(candidates.size());
        for (Card b : new LinkedHashSet<>(blockers)) {
            c.addPairLimits(PairLimit.newBuilder().setId(owner.session.ids().idOf(b))
                .setMax(b.canBlockAny() ? 0 : 1 + b.canBlockAdditional()));
        }
        for (Card a : new LinkedHashSet<>(attackers)) {
            Pair<Integer, Integer> minMax = StaticAbilityCantAttackBlock.getMinMaxBlocker(a, defender);
            int min = minMax.getLeft() > 1 ? minMax.getLeft() : 0;
            int max = minMax.getRight() == Integer.MAX_VALUE ? 0 : minMax.getRight();
            if (min > 0 || max > 0) {
                c.addPairLimits(PairLimit.newBuilder().setId(owner.session.ids().idOf(a)).setMinIfAny(min).setMax(max));
            }
        }
        List<Rejection> rejections = new ArrayList<>();
        while (true) {
            ForgeGameSession.Asked asked = owner.session.resolveDelegation(
                owner.session.ask(owner.decider, owner.getPlayer(), DecisionType.DECISION_TYPE_DECLARE_BLOCKERS, candidates, c.build(), null, rejections),
                () -> {
                    owner.forgeAi(() -> {
                        owner.forgeAiDeclareBlockers(defender, combat);
                        return null;
                    });
                    List<Integer> pairs = new ArrayList<>();
                    boolean ok = true;
                    for (Card a : new ArrayList<>(combat.getAttackers())) {
                        for (Card b : new ArrayList<>(combat.getBlockers(a))) {
                            int k = -1;
                            for (int i = 0; i < attackers.size() && k < 0; i++) {
                                if (attackers.get(i) == a && blockers.get(i) == b) {
                                    k = i;
                                }
                            }
                            combat.removeBlockAssignment(a, b);
                            if (k < 0) {
                                ok = false;
                            } else {
                                pairs.add(k);
                            }
                        }
                    }
                    return ok ? pairs : null;
                }, "declareBlockers");
            if (!asked.ok()) {
                owner.session.record(asked, List.of(), "declareBlockers", true, asked.failure());
                break;
            }
            List<Integer> chosen = asked.response().getChosenList();
            for (int i : chosen) {
                combat.addBlocker(attackers.get(i), blockers.get(i));
            }
            String invalid = CombatUtil.validateBlocks(combat, defender);
            if (invalid == null) {
                owner.session.record(asked, chosen, "declareBlockers", false, null);
                return;
            }
            for (int i : chosen) {
                combat.removeBlockAssignment(attackers.get(i), blockers.get(i));
            }
            if (!rejected(asked, "declareBlockers", invalid, rejections, kind(c.build(), candidates, chosen))) {
                break;
            }
        }
        owner.forgeAiDeclareBlockers(defender, combat);
    }

    /**
     * Divides a source's combat damage among several recipients (DAMAGE_ASSIGNMENT): one request per recipient in
     * entity ID order, 0 .. min(lethal, left); what is left goes to the defending player or planeswalker for a
     * trampler once every recipient has lethal damage, otherwise to the last recipient. A single recipient without
     * trample takes everything without asking.
     */
    Map<Card, Integer> answerAssignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
                                                 int damageDealt, GameEntity defender, boolean overrideOrder) {
        boolean trample = attacker.hasKeyword(Keyword.TRAMPLE) && defender != null;
        List<Card> recipients = AgentPlayerController.toList(blockers);
        recipients.sort(java.util.Comparator.comparingLong(c -> owner.session.ids().idOf(c)));
        Map<Card, Integer> out = new java.util.LinkedHashMap<>();
        if (recipients.isEmpty()) {
            return out;
        }
        if (recipients.size() == 1 && !trample) {
            out.put(recipients.get(0), damageDealt);
            return out;
        }
        Map<Card, Integer> lethal = new java.util.LinkedHashMap<>();
        for (Card c : recipients) {
            int l = Math.max(0, c.getLethalDamage());
            lethal.put(c, attacker.hasKeyword(Keyword.DEATHTOUCH) ? Math.min(1, l) : l);
        }
        Map<Card, Integer> engine = owner.forgeAi(() -> owner.forgeAiAnswerAssignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder));
        DamageAssignment.Builder base = DamageAssignment.newBuilder().setTotal(damageDealt).setTrample(trample);
        lethal.forEach((c, l) -> base.addLethal(DamageShare.newBuilder().setTo(owner.session.ref(c)).setAmount(l)));
        if (engine != null) {
            // Forge AI's split is a hash map keyed by Forge's own card numbers: put in entity-ID order (the
            // recipients' order), the defender last
            for (Card c : recipients) {
                if (engine.containsKey(c)) {
                    base.addEngineDefault(DamageShare.newBuilder().setTo(owner.session.ref(c)).setAmount(engine.get(c)));
                }
            }
            engine.forEach((c, n) -> {
                if (c == null || !recipients.contains(c)) {
                    base.addEngineDefault(DamageShare.newBuilder()
                        .setTo(c == null ? owner.session.ref(defender) : owner.session.ref(c)).setAmount(n));
                }
            });
        }
        int left = damageDealt;
        for (Card c : recipients) {
            int cap = Math.min(lethal.get(c), left);
            int amount = 0;
            if (cap > 0) {
                List<Candidate> candidates = new ArrayList<>();
                for (int v = 0; v <= cap; v++) {
                    candidates.add(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(v).setX(v)
                        .setLabel("damage")).build());
                }
                DecisionContext ctx = owner.asking.context(null).setSourceId(owner.session.ids().idOf(attacker))
                    .setDamage(base.clone().setRecipient(owner.session.ref(c)).setRemaining(left)).build();
                List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT, "assignCombatDamage", candidates, Asking.ONE, ctx,
            () -> {
                if (engine == null) {
                    return null;
                }
                int v = engine.getOrDefault(c, 0);
                if (v >= candidates.size()) {
                    // Forge AI gives this blocker more than lethal damage; the protocol offers up to lethal (the rest
                    // goes on by 510.1c): the most offered (noted)
                    owner.session.stats().note("assignCombatDamage(shadow Forge AI): more than lethal capped to lethal");
                    v = candidates.size() - 1;
                }
                return List.of(v);
            });
                if (chosen == null) {
                    return engine;
                }
                amount = chosen.get(0);
            }
            out.merge(c, amount, Integer::sum);
            left -= amount;
        }
        if (left > 0) {
            boolean allLethal = recipients.stream().allMatch(c -> out.getOrDefault(c, 0) >= lethal.get(c));
            if (trample && allLethal) {
                out.put(null, left);
            } else {
                Card to = recipients.get(recipients.size() - 1);
                for (Card c : recipients) {
                    if (out.getOrDefault(c, 0) < lethal.get(c)) {
                        to = c; // 510.1c: lethal damage to each before more to a later one or the player
                        break;
                    }
                }
                out.merge(to, left, Integer::sum);
            }
        }
        return out;
    }
}
