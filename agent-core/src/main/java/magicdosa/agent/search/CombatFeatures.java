package magicdosa.agent.search;

import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilCombat;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.CombatOutlook;
import magicdosa.protocol.v1.CombatSummary;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Combat numbers for the observation (protocol 21; design 관측·행동 "전투·피해 계산", decided 2026-11-16, put into the
 * observation by directive 2026-11-29): the confirmed-kill checker's least and most damage ({@link KillCheck}) for each
 * side's attack, and Forge AI's estimate of the deciding seat's damage outside combat. Read from a Forge game that holds
 * the request's state (the live shadow at a real decision, a search copy at a leaf); nothing here changes the game's
 * rules state. Which attack is described:
 * <ul>
 *   <li>The active player's attack while it is still ahead (before combat damage): at its attack declaration and before
 *       it, every creature that can attack the defending player now (a declaration in progress is not split: the
 *       summary is the request's, the same for each selection step); once attackers are declared, the ones attacking
 *       that player; at the block declaration, the defender's best blocks; once blocks are declared, the blocks made.</li>
 *   <li>Otherwise the attacker's next turn: its creatures that can attack then, against the defender's creatures that
 *       can block then.</li>
 * </ul>
 */
public final class CombatFeatures {
    private CombatFeatures() {
    }

    /**
     * The request with what agent-core derives from {@code game} for the observation: {@code combat_summary}
     * (protocol 21) and {@code available_mana} ({@link ManaFeatures}, protocol 23); each left out when it cannot be read.
     */
    public static DecisionRequest attach(DecisionRequest r, Game game) {
        CombatSummary s = summary(game, r.getSeat(), r.getType());
        magicdosa.protocol.v1.AvailableMana m = ManaFeatures.summary(game, r.getSeat());
        if (s == null && m == null) {
            return r;
        }
        DecisionRequest.Builder b = r.toBuilder();
        if (s != null) {
            b.getObservationBuilder().setCombatSummary(s);
        }
        if (m != null) {
            b.getObservationBuilder().setAvailableMana(m);
        }
        return b.build();
    }

    /** The answer records the derived fields the request carried (the logged request is the engine's, without them). */
    public static DecisionResponse record(DecisionRequest r, DecisionResponse resp) {
        if (!r.getObservation().hasCombatSummary() && !r.getObservation().hasAvailableMana()) {
            return resp;
        }
        DecisionResponse.Builder b = resp.toBuilder();
        if (r.getObservation().hasCombatSummary()) {
            b.setCombatSummary(r.getObservation().getCombatSummary());
        }
        if (r.getObservation().hasAvailableMana()) {
            b.setAvailableMana(r.getObservation().getAvailableMana());
        }
        return b.build();
    }

    /** A logged request with the derived fields its answer recorded, as agent-core encoded it. */
    public static DecisionRequest asEncoded(DecisionRequest r, DecisionResponse resp) {
        boolean combat = resp.hasCombatSummary() && !r.getObservation().hasCombatSummary();
        boolean mana = resp.hasAvailableMana() && !r.getObservation().hasAvailableMana();
        if (!combat && !mana) {
            return r;
        }
        DecisionRequest.Builder b = r.toBuilder();
        if (combat) {
            b.getObservationBuilder().setCombatSummary(resp.getCombatSummary());
        }
        if (mana) {
            b.getObservationBuilder().setAvailableMana(resp.getAvailableMana());
        }
        return b.build();
    }

    /** Failures so far (the request goes without a summary), over the JVM; measurement only. */
    private static final java.util.concurrent.atomic.AtomicLong FAILURES = new java.util.concurrent.atomic.AtomicLong();

    public static long failures() {
        return FAILURES.get();
    }

    /** The summary from {@code seat}'s view, or null when the game has no such seat or no opponent, or reading failed. */
    public static CombatSummary summary(Game game, int seat, DecisionType type) {
        try {
            List<Player> players = game.getRegisteredPlayers();
            if (seat < 0 || seat >= players.size()) {
                return null;
            }
            Player me = players.get(seat);
            Player opp = me.getWeakestOpponent();
            if (opp == null) {
                return null;
            }
            return CombatSummary.newBuilder()
                .setMyAttack(outlook(game, me, opp, type))
                .setOpponentAttack(outlook(game, opp, me, type))
                .setMyNoncombatDamage(Math.max(0, ComputerUtil.possibleNonCombatDamage(me, opp)))
                .build();
        } catch (RuntimeException e) {
            FAILURES.incrementAndGet();
            return null;
        }
    }

    static CombatOutlook outlook(Game game, Player attacker, Player defender, DecisionType type) {
        PhaseHandler ph = game.getPhaseHandler();
        PhaseType phase = ph.getPhase();
        boolean thisTurn = ph.getPlayerTurn() == attacker && phase != null
            && phase.isBefore(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE);
        Combat combat = ph.getCombat();
        List<Card> declared = combat == null ? List.of() : new ArrayList<>(combat.getAttackersOf(defender));
        boolean attacksDeclared = thisTurn && phase.isAfter(PhaseType.COMBAT_BEGIN)
            && type != DecisionType.DECISION_TYPE_DECLARE_ATTACKERS;
        if (attacksDeclared && phase == PhaseType.COMBAT_DECLARE_ATTACKERS && combat == null) {
            attacksDeclared = false; // the declaration has not begun (no combat object yet)
        }
        CombatOutlook.Builder out = CombatOutlook.newBuilder().setThisTurn(thisTurn).setDefenderLife(defender.getLife());
        if (attacksDeclared) {
            boolean blocksDeclared = phase.isAfter(PhaseType.COMBAT_DECLARE_ATTACKERS)
                && type != DecisionType.DECISION_TYPE_DECLARE_BLOCKERS;
            if (blocksDeclared) {
                // the blocks made: KillCheck's damage with them (one blocker per attacker; more is approximate)
                Map<Card, Card> blockOf = new HashMap<>();
                boolean several = false;
                for (Card a : declared) {
                    List<Card> bl = combat.getBlockers(a);
                    if (!bl.isEmpty()) {
                        blockOf.put(a, bl.get(0));
                        several |= bl.size() > 1;
                    }
                }
                KillCheck.Outcome o = KillCheck.evaluate(declared, List.of(), defender);
                int took = KillCheck.damageWith(declared, blockOf);
                return out.setMinDamage(took).setMaxDamage(took).setApproximate(several || o.approximate()).build();
            }
            KillCheck.Outcome o = KillCheck.evaluate(declared, defender);
            return out.setMinDamage(o.minDamage()).setMaxDamage(o.maxDamage()).setApproximate(o.approximate()).build();
        }
        List<Card> attackers = new ArrayList<>();
        List<Card> blockers;
        if (thisTurn) {
            for (Card c : attacker.getCreaturesInPlay()) {
                if (CombatUtil.canAttack(c, defender)) {
                    attackers.add(c);
                }
            }
            blockers = KillCheck.blockers(defender);
        } else {
            for (Card c : attacker.getCreaturesInPlay()) {
                if (ComputerUtilCombat.canAttackNextTurn(c, defender)) {
                    attackers.add(c);
                }
            }
            blockers = new ArrayList<>();
            for (Card c : defender.getCardsIn(ZoneType.Battlefield)) {
                if (c.isCreature() && CombatUtil.canBlock(c, true)) {
                    blockers.add(c);
                }
            }
        }
        KillCheck.Outcome o = KillCheck.evaluate(attackers, blockers, defender);
        return out.setMinDamage(o.minDamage()).setMaxDamage(o.maxDamage()).setApproximate(o.approximate()).build();
    }
}
