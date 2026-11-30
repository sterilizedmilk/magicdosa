package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Logs written before the decision layer spent the chosen pool unit (76e4f88) can name one source twice in a payment:
 * tm-12-g1 (thread-mode run, 2026-11-30) recorded seat 0's Cori-Steel Cutter as paid with "R from Steam Vents 352" twice,
 * while the pool spent R from Mountain 466 and from the Steam Vents. Seat 1's shadow paid that cast with R and U, found no
 * second Steam Vents unit to trade for its U, and kept the Mountain's R where the real game kept the U (L1 mana_pool, then
 * recovery 3 for the rest of turn 8). A recorded unit whose source has none left is now matched by its color.
 */
class RecordedPaymentLogTest {

    @Test
    void aPaymentRecordNamingOneSourceTwiceIsFollowedByColor() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("tm-12-g1.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 1), keys, false, false).run();
        String why = "samples: " + r.samples;
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.searchSkipped, why);
    }
}
