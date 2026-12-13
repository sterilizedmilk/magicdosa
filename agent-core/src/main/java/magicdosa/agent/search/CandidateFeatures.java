package magicdosa.agent.search;

import forge.ai.ComputerUtilCombat;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.player.Player;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateOutlook;
import magicdosa.protocol.v1.CombatPairing;
import magicdosa.protocol.v1.DecisionRequest;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-candidate numbers for the network (protocol 28, encoder 8; directive 2026-11-30 "입력 추가" items 3 and 5), read
 * from a Forge game that holds the request's state, like {@link CombatFeatures}; nothing here changes the game's rules
 * state.
 * <ul>
 *   <li>ATTACK and BLOCK candidates: the pairing's outcome by Forge AI's combat rules on the board as it is
 *       ({@code ComputerUtilCombat.canDestroyAttacker/canDestroyBlocker} without activated abilities: first strike,
 *       double strike, deathtouch, indestructible, ...). An attack is paired with the defending player's best blocker
 *       ({@link CombatPairing}).</li>
 *   <li>CAST_SPELL and non-mana ACTIVATE_ABILITY candidates: the available mana once the cost is paid
 *       ({@link ManaFeatures#after}).</li>
 * </ul>
 * Entity IDs are read through the session that names the game's objects (the shadow's, a search copy's).
 */
public final class CandidateFeatures {
    private CandidateFeatures() {
    }

    private static final java.util.concurrent.atomic.AtomicLong FAILURES = new java.util.concurrent.atomic.AtomicLong();

    /** Failures so far (a candidate goes without its numbers), over the JVM; measurement only. */
    public static long failures() {
        return FAILURES.get();
    }

    /** The outlooks of the request's candidates that have any, in candidate order. */
    public static List<CandidateOutlook> outlooks(DecisionRequest r, Game game, ForgeGameSession session) {
        List<CandidateOutlook> out = new ArrayList<>();
        List<Player> players = game.getRegisteredPlayers();
        int seat = r.hasActingSeat() ? r.getActingSeat() : r.getSeat();
        if (session == null || seat < 0 || seat >= players.size()) {
            return out;
        }
        Player me = players.get(seat);
        // encoder 12 item 2b: the seat's available mana, read once when a bound needs it
        AvailableMana[] read = {null};
        java.util.function.Supplier<AvailableMana> mana = () -> read[0] != null ? read[0]
            : (read[0] = r.getObservation().hasAvailableMana() ? r.getObservation().getAvailableMana()
                : ManaFeatures.summary(game, seat));
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            Candidate c = r.getCandidates(i);
            try {
                CandidateOutlook.Builder b = null;
                switch (c.getActionCase()) {
                    case ATTACK -> {
                        Card attacker = session.cardOf(c.getAttack().getAttackerId());
                        Player defender = defender(c, session, me);
                        if (attacker != null && defender != null) {
                            b = CandidateOutlook.newBuilder().setCombat(attack(game, attacker, defender));
                        }
                    }
                    case BLOCK -> {
                        Card blocker = session.cardOf(c.getBlock().getBlockerId());
                        Card attacker = session.cardOf(c.getBlock().getAttackerId());
                        if (blocker != null && attacker != null) {
                            b = CandidateOutlook.newBuilder().setCombat(block(game, attacker, blocker));
                        }
                    }
                    case CAST_SPELL, ACTIVATE_ABILITY -> {
                        if (c.hasActivateAbility() && c.getActivateAbility().getManaAbility()) {
                            break;
                        }
                        long t = magicdosa.agent.Timing.start();
                        AvailableMana after = AgentPlayerController.withActionFor(session, me, c,
                            sa -> ManaFeatures.after(me, sa));
                        magicdosa.agent.Timing.add("features.manaAfter", t);
                        if (after != null) {
                            b = CandidateOutlook.newBuilder().setManaAfter(after);
                        }
                    }
                    case TARGET -> {
                        // encoder 10 item 1: what the spell or ability being cast does to this target
                        long t = magicdosa.agent.Timing.start();
                        try {
                            var ref = c.getTarget();
                            forge.game.GameEntity e = ref.hasPlayerSeat()
                                ? (ref.getPlayerSeat() < players.size() ? players.get(ref.getPlayerSeat()) : null)
                                : session.cardOf(ref.getEntityId());
                            // the ability being targeted (a TARGET context names only its source card, no key)
                            forge.game.spellability.SpellAbility sa = session.targetingAbility(r.getContext());
                            if (sa == null || e == null) {
                                FAILURES.incrementAndGet(); // a target without its outcome is a failure, not silence
                            } else {
                                var o = TargetFeatures.outcome(sa.getRootAbility(), e);
                                if (o != null) {
                                    b = CandidateOutlook.newBuilder().setTarget(o);
                                } else {
                                    FAILURES.incrementAndGet(); // no part of the ability takes this offered target
                                }
                            }
                        } finally {
                            magicdosa.agent.Timing.add("features.target", t);
                        }
                    }
                    case POOL_MANA, MANA_SOURCE, PAY_LIFE -> {
                        // planning decision 5 (12-01): mana left if this payment step is taken
                        AvailableMana after = timedAfterStep(me, c, session);
                        if (after != null) {
                            b = CandidateOutlook.newBuilder().setManaAfter(after);
                        }
                    }
                    default -> { }
                }
                // encoder 12 item 2b: a later step's bound this choice sets or meets
                magicdosa.protocol.v1.ChoiceBound bound = ChoiceBounds.bound(r, i, session, me, mana);
                if (bound != null) {
                    b = (b == null ? CandidateOutlook.newBuilder() : b).setBound(bound);
                }
                if (b != null) {
                    out.add(b.setIndex(i).build());
                }
            } catch (RuntimeException e) {
                FAILURES.incrementAndGet();
            }
        }
        return out;
    }

    private static AvailableMana timedAfterStep(Player me, Candidate c, ForgeGameSession session) {
        long t = magicdosa.agent.Timing.start();
        try {
            return ManaFeatures.afterStep(me, c, session::cardOf);
        } finally {
            magicdosa.agent.Timing.add("features.manaAfterStep", t);
        }
    }

    /** The player an attack candidate attacks (a planeswalker's or battle's controller), else the opponent. */
    private static Player defender(Candidate c, ForgeGameSession session, Player me) {
        var d = c.getAttack().getDefender();
        if (d.hasPlayerSeat()) {
            List<Player> ps = me.getGame().getRegisteredPlayers();
            return d.getPlayerSeat() < ps.size() ? ps.get(d.getPlayerSeat()) : null;
        }
        if (d.hasEntityId()) {
            Card pw = session.cardOf(d.getEntityId());
            return pw == null ? null : pw.getController();
        }
        return me.getWeakestOpponent();
    }

    /** A block of {@code attacker} by {@code blocker} alone. */
    static CombatPairing block(Game game, Card attacker, Card blocker) {
        Combat combat = game.getPhaseHandler().getCombat();
        return CombatPairing.newBuilder().setBlockable(true)
            .setAttackerDies(ComputerUtilCombat.canDestroyAttacker(blocker.getController(), attacker, blocker, combat, true))
            .setBlockerDies(ComputerUtilCombat.canDestroyBlocker(blocker.getController(), blocker, attacker, combat, true))
            .setApproximate(approximate(attacker) || combat != null && combat.getBlockers(attacker).size() > 1)
            .build();
    }

    /** {@code attacker} attacking {@code defender}, against its best blocker. */
    static CombatPairing attack(Game game, Card attacker, Player defender) {
        Combat combat = game.getPhaseHandler().getCombat();
        boolean approximate = approximate(attacker);
        int bestRank = -1;
        boolean attackerDies = false;
        boolean blockerDies = false;
        boolean blockable = false;
        for (Card b : KillCheck.blockers(defender)) {
            if (!CombatUtil.canBlock(attacker, b)) {
                continue;
            }
            blockable = true;
            boolean kills = ComputerUtilCombat.canDestroyAttacker(defender, attacker, b, combat, true);
            boolean dies = ComputerUtilCombat.canDestroyBlocker(defender, b, attacker, combat, true);
            int rank = (kills ? 2 : 0) + (dies ? 0 : 1); // destroys and survives > destroys > survives > neither
            if (rank > bestRank) {
                bestRank = rank;
                attackerDies = kills;
                blockerDies = dies;
            }
        }
        // a creature only several blockers may block (menace): one blocker is not a legal block on its own
        return CombatPairing.newBuilder().setBlockable(blockable).setAttackerDies(attackerDies).setBlockerDies(blockerDies)
            .setApproximate(approximate || attacker.hasKeyword(forge.game.keyword.Keyword.MENACE)).build();
    }

    /** Combat triggers the rules check leaves out. */
    private static boolean approximate(Card c) {
        for (var t : c.getTriggers()) {
            if (KillCheck.COMBAT_TRIGGERS.contains(t.getMode())) {
                return true;
            }
        }
        return false;
    }
}
