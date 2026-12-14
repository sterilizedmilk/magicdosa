package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Final four-deck test 12-14, cover3 (Azorius Control): Day's Undoing shuffles both hands and graveyards into the
 * libraries and each player draws seven. Verification 2 (belief samples) of the viewer's stream, the logs cut after the
 * turns concerned.
 */
class DaysUndoingLogTest {

    /**
     * c3-6-3-g1 seat 1 (8 decisions without search in turn 17): the cards the viewer draws take their identities as the
     * shadow makes them, and the shadow looked up the real move by its own sequence number. Its stream had drifted from
     * the real one (other mana payments and passes), so at Day's Undoing's draws, and at a draw in turn 17, the same
     * number was another event: the drawn card kept its sampled identity, the identity was taken only at the next
     * decision, after the request had offered the sampled spell (L3 candidates, and the recovery did not hold). The real
     * move is now found by the object's ID.
     */
    @Test
    void theCardsDrawnTakeTheirIdentitiesAsTheyMove() throws Exception {
        ShadowGame.Result r = run("c3-6-3-g1-t18.pb.gz", 1);
        String why = why(r);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.searchSkipped, why);
    }

    /**
     * c3-9-0-g1 seat 0 (2 decisions without search in turn 30): at the decision after Day's Undoing, the viewer's hand
     * holds the seven cards as the real observation shows them. Every shown object was locked before the identities
     * were taken, so 977 could not take Theorist's Sanctum from 978, which held it as a sample and is shown as another
     * card ("identity swap failed"). Shown objects held as another card may now trade with each other.
     */
    @Test
    void handCardsHoldingEachOthersIdentityTrade() throws Exception {
        ShadowGame.Result r = run("c3-9-0-g1-t31.pb.gz", 0);
        String why = why(r);
        assertEquals(0, r.identitySwapFailures, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.searchSkipped, why);
    }

    private ShadowGame.Result run(String name, int seat) throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource(name).toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, seat), keys, false, true).run();
        assertNull(r.error, why(r));
        return r;
    }

    private static String why(ShadowGame.Result r) {
        return "error: " + r.error + "; end: " + r.end + "; decisions " + r.decisionsMatched + "/" + r.decisions
            + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/" + r.recoveries3 + "; samples: " + r.samples;
    }
}
