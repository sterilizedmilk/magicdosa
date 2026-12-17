package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * gen1 round 1 self-play (12-15): the other seat activated Yawgmoth, Thran Physician ("Pay 1 life, Sacrifice another
 * creature: put a -1/-1 counter on up to one target creature and draw a card") targeting the token it sacrificed. The
 * token has no ID once the cost is paid, so the record names the target 0. The replay read that as no target: in
 * se12-gen1a-418-g1 the ability on the stack showed no target (seat 0, turn 20, 7 decisions without search), in
 * se12-gen1a-125-g2 it resolved and drew a card where the real one, its only target gone, did nothing (seat 0, turn 18:
 * hand 5 instead of 4, 22 decisions without search).
 */
class CostTokenTargetLogTest {

    @Test
    void theAbilityOnTheStackTargetsTheSacrificedToken() throws Exception {
        followed("se12-gen1a-418-g1-t21.pb.gz", 0);
    }

    @Test
    void theAbilityThatLostItsTokenTargetDrawsNothing() throws Exception {
        followed("se12-gen1a-125-g2-t19.pb.gz", 0);
    }

    /** The log, seen by {@code viewer} with belief samples, is followed to its end without a difference. */
    static void followed(String resource, int viewer) throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(CostTokenTargetLogTest.class.getResource(resource).toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, viewer), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; decisions " + r.decisionsMatched + "/" + r.decisions
            + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/" + r.recoveries3 + "; mismatches: "
            + r.replayMismatches + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.recoveries1 + r.recoveries2 + r.recoveries3, why);
        assertEquals(0, r.searchSkipped, why);
    }
}
