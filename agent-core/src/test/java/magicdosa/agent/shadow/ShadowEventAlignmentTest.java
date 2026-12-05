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
}
