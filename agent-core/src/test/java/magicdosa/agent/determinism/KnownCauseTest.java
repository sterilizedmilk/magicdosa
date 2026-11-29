package magicdosa.agent.determinism;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** Which game log differences the determinism harness puts down to upstream candidate 23 (forced attacker order). */
class KnownCauseTest {
    private static final String BEFORE = "=== game 1\nTurn 3 (A)\n";
    private static final String AFTER_A = "Combat: B didn't block Dragon's Rage Channeler (12).\n";
    private static final String AFTER_B = "Combat: B didn't block Dragon's Rage Channeler (11).\n";

    @Test
    void sameAttackersInAnotherOrderAreTheKnownCause() { // seed 5008 on the rebased build, 2026-11-30
        String a = BEFORE + "Combat: A assigned Dragon's Rage Channeler (12), Dragon's Rage Channeler (11), Slickshot Show-Off (51)"
            + " and Slickshot Show-Off (49) to attack B.\n" + AFTER_A;
        String b = BEFORE + "Combat: A assigned Dragon's Rage Channeler (11), Dragon's Rage Channeler (12), Slickshot Show-Off (51)"
            + " and Slickshot Show-Off (49) to attack B.\n" + AFTER_B;
        assertEquals("candidate 23", ParallelDeterminismHarness.knownCause(a, b));
    }

    @Test
    void otherAttackersOrDefendersAreNotTheKnownCause() {
        String a = BEFORE + "Combat: A assigned Ragavan, Nimble Pilferer (7) and Goblin Guide (8) to attack B.\n";
        assertNull(ParallelDeterminismHarness.knownCause(a,
            BEFORE + "Combat: A assigned Goblin Guide (8) to attack B.\n"));
        assertNull(ParallelDeterminismHarness.knownCause(a,
            BEFORE + "Combat: A assigned Goblin Guide (8) and Ragavan, Nimble Pilferer (7) to attack Teferi (30).\n"));
    }

    @Test
    void aDifferenceElsewhereIsNotTheKnownCause() {
        assertNull(ParallelDeterminismHarness.knownCause(BEFORE + AFTER_A, BEFORE + AFTER_B));
        assertNull(ParallelDeterminismHarness.knownCause(BEFORE, BEFORE + AFTER_A));
    }

    @Test
    void reorderedAttackersCountEvenWithCommasInNames() {
        String a = BEFORE + "Combat: A assigned Ragavan, Nimble Pilferer (7) and Goblin Guide (8) to attack B.\n";
        String b = BEFORE + "Combat: A assigned Goblin Guide (8) and Ragavan, Nimble Pilferer (7) to attack B.\n";
        assertEquals("candidate 23", ParallelDeterminismHarness.knownCause(a, b));
    }
}
