package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forge asks for attackers again until the declaration is legal. When the other seat's record holds no attack that
 * fits (here: sgen1-101-g3 cut at the start of turn 10, whose active player has a Dragon's Rage Channeler with
 * delirium, which must attack, and no record left), the replay answered "nobody attacks" again and again: the shadow
 * spun in Forge's declare-attackers loop (live, 2026-12-03: every later decision of the game hit the 10-minute hang
 * guard; offline, seat 0's check ran into its timeout). A refused declaration is now a critical mismatch: the shadow
 * recovers (1, 2, then the rest of the turn) instead of answering again.
 */
class InvalidAttackReplayTest {

    @Test
    void aRefusedAttackIsRecoveredInsteadOfAnsweredAgain() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("sgen1-101-g3-cut.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, false).run();
        String why = "error: " + r.error + "; end: " + r.end + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/"
            + r.recoveries3 + "; replay: " + r.replayMismatches + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertTrue(r.replayMismatches.stream().anyMatch(m -> m.contains("the recorded attack is not legal here")), why);
        assertTrue(r.recoveries1 > 0, why);
    }
}
