package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Final four-deck test 12-14, cover3 c3-3-3-g1 (Rakdos against Izzet), verification 2 of seat 0: its last decision was
 * in turn 9, and the reveals taken ahead after it ran to the end of the record. In turn 10's main phase the other seat
 * showed seat 0 two cards of its hand (Detective's Phoenix, Moonshadow), so the shadow saw them at turn 10 start, where
 * the real game did not yet (L2 oracle_id, a rebuild, search skipped). The reveals ahead stop at the next turn start.
 */
class RevealsAheadTurnStartLogTest {

    @Test
    void cardsShownAfterTheNextTurnStartAreNotSeenThere() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("c3-3-3-g1.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/"
            + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.searchSkipped, why);
    }
}
