package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import magicdosa.adapter.forge.MatchClock;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.DeclareAttackers;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.TapChanged;
import org.junit.jupiter.api.Test;

/** The match clock's arithmetic (protocol 46, user decision 2026-12-09). */
class MatchClockTest {
    private static MatchClock clock(double limitSeconds) {
        return new MatchClock(limitSeconds, MatchClock.PER_DECISION_SECONDS, MatchClock.TURN_CAP_SECONDS, MatchClock.EXTRA_TURNS);
    }

    @Test
    void everyDecisionCostsOnePointFiveSecondsAcrossTheGamesOfAMatch() {
        MatchClock c = clock(MatchClock.LIMIT_SECONDS);
        for (int i = 0; i < 10; i++) {
            c.charge(1, 3);
        }
        c.charge(2, 1); // the next game keeps the match's clock
        assertEquals(16.5, c.usedSeconds(), 1e-9);
        assertFalse(c.expired());
    }

    @Test
    void oneTurnChargesAtMostThreeMinutes() {
        MatchClock c = clock(MatchClock.LIMIT_SECONDS);
        for (int i = 0; i < 1000; i++) { // a combo turn
            c.charge(1, 7);
        }
        assertEquals(180, c.usedSeconds(), 1e-9);
        c.charge(1, 8); // the next turn charges again
        assertEquals(181.5, c.usedSeconds(), 1e-9);
    }

    @Test
    void theLimitTurnAndFiveMoreArePlayedThenTheGameIsADraw() {
        MatchClock c = clock(30); // 20 decisions
        for (int i = 0; i < 20; i++) {
            c.charge(2, 4);
        }
        assertFalse(c.expired(), "exactly at the limit is not past it");
        c.charge(2, 4);
        assertTrue(c.expired());
        assertEquals("game 2 turn 4", c.limitAt());
        for (int t = 5; t <= 9; t++) {
            assertFalse(c.drawDue(2, t), "turn " + t + " is played");
        }
        assertTrue(c.drawDue(2, 10));
        assertFalse(c.drawDue(3, 10), "only the game the clock ran out in");
        assertEquals(9, c.lastTurn());
    }

    @Test
    void decisionEventsAreCountedOtherEventsAreNot() {
        assertTrue(MatchClock.counts(Event.newBuilder().setPassPriority(PassPriority.newBuilder().setSeat(1)).build()));
        assertTrue(MatchClock.counts(Event.newBuilder().setDeclareAttackers(DeclareAttackers.newBuilder()
            .addAttacks(Attack.getDefaultInstance())).build()));
        assertFalse(MatchClock.counts(Event.newBuilder().setDeclareAttackers(DeclareAttackers.getDefaultInstance()).build()),
            "no attack declared");
        assertFalse(MatchClock.counts(Event.newBuilder().setTap(TapChanged.getDefaultInstance()).build()));
    }
}
