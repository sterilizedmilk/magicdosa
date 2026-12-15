package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * gen1 round 1 holdout (12-15), hme12-gen0-89-g1 (Azorius Control seat 0 vs Rakdos Midrange seat 1), the log cut before
 * turn 8, seen by seat 0 with belief samples. In turn 6 seat 1 fetched a land (its library shuffled: new IDs), the
 * land's surveil 1 put the top card into the graveyard (the record names it there), and seat 1 then cast a sorcery.
 * The shadow surveilled its own sampled card, a permanent card that set off Moonshadow's trigger, and the recorded
 * cast could not apply with the trigger on the stack (the rest of the turn and three more turns without search).
 */
class SurveilAfterShuffleLogTest {

    @Test
    void theOtherSeatsSurveilMovesTheRecordedCard() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("hme12-gen0-89-g1-t8.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; decisions " + r.decisionsMatched + "/" + r.decisions
            + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/" + r.recoveries3 + "; mismatches: "
            + r.replayMismatches + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.recoveries1 + r.recoveries2 + r.recoveries3, why);
        assertEquals(0, r.searchSkipped, why);
    }

    /**
     * The same log rebuilt at every turn start (verification 1): from turn 5 Detective's Phoenix is bestowed on seat 1's
     * creature. The builder made it an unattached creature (L2 attached_to_id and attacked_this_turn; before:
     * decisions 6/14, turn starts 9/17): when the surveil above went wrong, recovery 2 rebuilt the turn start and
     * still differed, and the next four turns ran without search.
     */
    @Test
    void aBestowedCreatureIsRebuiltAsAnAura() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("hme12-gen0-89-g1-t8.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, true, false).run();
        String why = "error: " + r.error + "; decisions " + r.decisionsMatched + "/" + r.decisions + "; turn starts " + r.snapshotsMatched + "/" + r.snapshots + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        // every rebuilt turn start matches but the one after the cut (no snapshot for it)
        assertEquals(r.snapshots - 1, r.snapshotsMatched, why);
    }
}
