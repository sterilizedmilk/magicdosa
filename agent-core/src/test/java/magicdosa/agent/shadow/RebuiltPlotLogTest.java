package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A plotted card stays plotted through recovery 2: plotted is a field of the card, which no snapshot shows, and the
 * rebuilt game marks it again from the record (the plot activation, then the card's move into exile). In sgen1-19-g2
 * seat 0 plots Slickshot Show-Off and casts it from exile in a later turn; seat 1's shadow, with belief samples and a
 * rebuild at every turn start (the forced-regeneration mode: every turn is a recovery 2), must find that cast
 * (audit-adapter P3, 2026-12-03).
 */
class RebuiltPlotLogTest {

    @Test
    void aPlottedCardIsCastAfterEveryTurnIsRebuilt() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("sgen1-19-g2.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 1), keys, true, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; replay: " + r.replayMismatches + "; samples: " + r.samples;
        assertTrue(r.rebuilds > 5, "rebuilds " + r.rebuilds + "; " + why);
        assertTrue(r.replayMismatches.stream().noneMatch(m -> m.contains("not found among the seat's abilities")), why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
    }
}
