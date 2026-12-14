package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Final four-deck test 12-14, cover4 c4-6-1-g1 (Azorius mirror), the log cut before turn 54: in turn 51 seat 1's
 * Monumental Henge looked at its whole library (three cards) and put them back on the bottom in a random order, with no
 * choice recorded, and the other seat's Geier Reach Sanitarium then made seat 1 draw before seat 1's next decision.
 * Verification 1 put the libraries in the recorded order only at the viewer's decisions, so the shadow drew from its
 * own random order: Sink into Stupor where the real game drew March of Otherworldly Light (L2 critical at decision 934,
 * the recovery did not hold, search skipped). The draws the other seat's action brings now take the cards the record
 * names.
 */
class RandomOrderDrawLogTest {

    @Test
    void aDrawAfterARandomOrderTakesTheRecordedCard() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("c4-6-1-g1-t54.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 1), keys, false, false).run();
        String why = "error: " + r.error + "; end: " + r.end + "; decisions " + r.decisionsMatched + "/" + r.decisions
            + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/" + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.recoveries1 + r.recoveries2 + r.recoveries3, why); // the turn starts after the cut have no snapshot
        assertEquals(0, r.searchSkipped, why);
    }

    /**
     * The same game in verification 2 (belief samples): the drawn object goes on top too when every card it passes is
     * in a place no seat can tell from its own (GameFacts.placeKey: here all three in Henge's random-order group).
     * Before, the shadow's sampled order drew another member of the group: L2 critical at decision 934, held by the
     * memento recovery.
     */
    @Test
    void aDrawAfterARandomOrderTakesTheRecordedCardWithBeliefSamples() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("c4-6-1-g1-t54.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 1), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; decisions " + r.decisionsMatched + "/" + r.decisions
            + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/" + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.recoveries1 + r.recoveries2 + r.recoveries3, why);
        assertEquals(0, r.searchSkipped, why);
        org.junit.jupiter.api.Assertions.assertTrue(r.libraryReorders > 0, "no draw took a group member's place: " + why);
    }
}
