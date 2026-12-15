package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * gen1 round 1 holdout (12-15), hme12-gen0-61-g1 (Azorius mirror), the log cut before turn 12, seen by seat 0 with
 * belief samples. In turn 11's draw step seat 1 (an agent seat) cast Orim's Chant kicked; its recorded
 * chooseOptionalCosts names the kicker by index into the spell's optional costs, and seat 0 had no decision with the
 * spell on the stack (no later observation shows its optional costs). The replay compared Forge AI's own unkicked cast
 * by cost names, read the index-only choice as none, and cast it unkicked: one W left unspent, the IDs one behind,
 * L2 at decision 178 and the rest of the turn without search.
 */
class KickedByIndexLogTest {

    @Test
    void theOtherSeatsKickerRecordedByIndexIsReplayed() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("hme12-gen0-61-g1-t12.pb.gz").toURI());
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
}
