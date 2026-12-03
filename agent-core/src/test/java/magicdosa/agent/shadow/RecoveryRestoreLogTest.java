package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Recovery 1 restores the turn-start checkpoint, our own state included (ForgeGameSession.checkpoint, StateCopy). With
 * belief samples, as the live shadow plays, seat 0 of the cut sgen1-101-g3 log needs it in turn 8 (a cast from exile
 * the shadow cannot find, then a refused attack). Since 9cd95f69 kept the agent seats in Collections.unmodifiableSet,
 * every such restore threw UnsupportedOperationException and the live shadow stopped for the rest of the game
 * (hgen0-47-g1, gen1 84-g2, 180-g2, 184-g2); offline checks with the hidden cards known did not recover, so did not
 * see it. No other test restored a memento.
 */
class RecoveryRestoreLogTest {

    @Test
    void recoveryOneRestoresTheCheckpointAndTheShadowGoesOn() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("sgen1-101-g3-cut.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/"
            + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertTrue(r.recoveries1 > 0, "a recovery 1 ran: " + why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }
}
