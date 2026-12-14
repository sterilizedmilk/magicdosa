package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Final four-deck test 12-14, cover3 c3-9-1-g1 (Azorius mirror), verification 2 of seat 1, the log cut after turn 46:
 * in turn 39 a Narset dig put three looked-at cards (1295, 1292, 1277) on the bottom of seat 1's library in a random
 * order; in turn 45, with fifteen cards left, a dig of five reached that group, and the real fifth card was 1295. The
 * shadow's sampled order had 1277 there: the identities were set right by swaps, but the dig's new bottom group held
 * 1277 and the old one 1295 (L2 bottom_group, recoveries failed, 8 decisions without search). The cards the real game
 * looks at next now take the places of their unknown order before the effect here looks.
 */
class LibraryGroupOrderLogTest {

    @Test
    void aDigReachingARandomOrderGroupFindsTheCardTheRealGameFound() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("c3-9-1-g1-t46.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 1), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; decisions " + r.decisionsMatched + "/" + r.decisions
            + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/" + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.recoveries2, why); // the cut log has no turn 47 snapshot: turn starts are not counted
        assertEquals(0, r.searchSkipped, why);
        assertTrue(r.libraryReorders > 0, "no card took another's place: the log did not test the class; " + why);
    }
}
