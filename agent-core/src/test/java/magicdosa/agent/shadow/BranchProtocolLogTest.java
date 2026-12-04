package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A record whose protocol number was taken on a branch. gen0-c305's F1 diagnostics ran an encoder-10 measurement
 * build (6c3e075) that wrote protocol 37 for its leaf view; main numbered encoder 11's observation fields 36 first, so
 * main read these records as carrying them. Every decision then differed (extra_combats_pending,
 * library_top_known_to_owner unset in the record, 0 in the shadow): ShadowCheck matched 0 of 192 and SearchReplay
 * skipped every search. The record's encoder decides it ({@link Fingerprint#recordProtocol}).
 */
class BranchProtocolLogTest {

    @Test
    void anEncoderTenRecordNumberedThirtySevenReplaysAsBeforeThirtySix() {
        assertEquals(35, Fingerprint.recordProtocol(37, 10), "the F1 build's header");
        assertEquals(37, Fingerprint.recordProtocol(37, 11), "main's protocol 37");
        assertEquals(34, Fingerprint.recordProtocol(34, 10), "a main-line record before 36 keeps its protocol");
        assertEquals(40, Fingerprint.recordProtocol(40, 0), "a header without an encoder (a test's)");
    }

    @Test
    void theF1RecordIsFollowedDecisionByDecision() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("f1u-0-g1.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        assertEquals(37, records.get(0).getHeader().getProtocolVersion(), "the record's protocol");
        assertEquals(10, records.get(0).getHeader().getEncoderVersion(), "the record's encoder");
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false).run();
        String why = "error: " + r.error + "; end: " + r.end + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/"
            + r.recoveries3;
        assertNull(r.error, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(192, r.decisions, why);
    }
}
