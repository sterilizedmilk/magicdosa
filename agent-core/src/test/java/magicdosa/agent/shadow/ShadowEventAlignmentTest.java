package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShadowCheck's event comparison (diagnostic) compares like with like. Before, it compared the shadow's event with the
 * record's of the same number, so one event more or less in the record put the rest of the stream out of step
 * (f1u-0-g1: 883 and 181 of 895 and 864); and the other seat's passes, replayed by ReplayAiController, never carried the
 * record's engine_handled. Now the shadow's events are found in order in the record, the other seat's engine passes
 * are told as recorded, and the record events the shadow cannot tell (the other seat's looks, the game start before
 * the shadow's snapshot) are counted by kind.
 */
class ShadowEventAlignmentTest {

    @Test
    void theShadowsEventsAreFoundInOrderInTheRecord() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("f1u-0-g1.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        for (int seat = 0; seat < 2; seat++) {
            ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, seat), keys, false).run();
            String why = "seat " + seat + ": events " + r.eventsMatched + "/" + r.events + ", record unmatched "
                + r.recordEventsUnmatched + " of " + r.recordEvents + "; samples " + r.eventSamples;
            assertNull(r.error, why);
            assertTrue(r.eventsMatched >= 0.95 * r.events, why);
            assertFalse(r.recordEventsUnmatched.containsKey("pass_priority"), "every pass as recorded: " + why);
            assertTrue(r.recordEventsUnmatched.getOrDefault("before the shadow's start", 0) > 0, why);
        }
    }

    /**
     * A rebuild numbers the shadow's events from the real snapshot's number, so the alignment does not rewind by
     * itself as after a restore (audit 12-07 M1). A recovery ③ that skipped more record events than the search window
     * left the cursor before them: nothing matched for the rest of the game. Forced regeneration rebuilds every turn.
     */
    @Test
    void theAlignmentStartsAgainAtARebuild() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("f1u-0-g1.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        GameRecord rec = GameRecord.of(log, records, 0);
        long skipped = rec.events.values().stream().filter(e -> e.getTurn() >= 3 && e.getTurn() < 8).count();
        assertTrue(skipped > 64, "the skipped turns hold more record events than the search window: " + skipped);
        ShadowGame skip = new ShadowGame(rec, keys, false);
        skip.skipTurnsForTest(3, 8);
        check("skip 3 to 8", skip, skip.run());
        ShadowGame regen = new ShadowGame(GameRecord.of(log, records, 0), keys, true);
        check("forced regeneration", regen, regen.run());
    }

    private static void check(String what, ShadowGame g, ShadowGame.Result r) {
        String why = what + ": events " + r.eventsMatched + "/" + r.events + ", rebuilds " + r.rebuilds + ", record unmatched "
            + r.recordEventsUnmatched + " of " + r.recordEvents + "; samples " + r.eventSamples;
        assertNull(r.error, why);
        assertTrue(r.rebuilds > 1, why);
        assertTrue(r.eventsMatched >= 0.95 * r.events, why);
        int last = Integer.MIN_VALUE;
        for (var e : g.shadowEvents) { // the abandoned attempts' events are gone: one stream, turn by turn
            assertTrue(e.getTurn() >= last, why + "; shadow event of turn " + e.getTurn() + " after " + last);
            last = e.getTurn();
        }
    }
}
