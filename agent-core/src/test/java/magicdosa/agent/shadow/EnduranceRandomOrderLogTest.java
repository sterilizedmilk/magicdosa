package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Final four-deck test 12-14, c3-3-1-g3 (Yawgmoth against Rakdos): in turn 9's combat seat 0's Endurance put seat 1's
 * graveyard (Dark Matter Manipulator, Moonshadow, Bloodstained Mire) on the bottom of its library in a random order.
 * The shadow's own random order gave the new IDs to other cards of the group, and seat 0 had no decision before turn
 * 10, so verification 1 first compared at the turn start, where the group's identities were not taken (only at
 * decisions): L2 oracle_id at turn 10 start, a rebuild, and the rest of the game without search (44% first try). The
 * group's identities are taken at a turn start too.
 */
class EnduranceRandomOrderLogTest {

    @Test
    void shownCardsPutIntoALibraryInARandomOrderMatchAtTheNextTurnStart() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("c3-3-1-g3.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, false).run();
        String why = "error: " + r.error + "; end: " + r.end + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/"
            + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.searchSkipped, why);
        assertEquals(0, r.recoveries2, why);
    }
}
