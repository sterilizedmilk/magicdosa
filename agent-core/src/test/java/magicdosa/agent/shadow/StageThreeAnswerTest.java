package magicdosa.agent.shadow;

import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * audit-adapter S1 (2026-12-03): a real answer that does not answer the shadow's request. In recovery 3 the shadow
 * pairs its requests with the real decisions in order, without the fingerprint, and the decision that brought recovery
 * 3 reaches the answer mapping too; an empty real answer passes the candidate mapping as it is. Against the shadow's
 * PRIORITY (choose 1) the decision layer refused it ("breaks the request's constraints") and the shadow ended in an
 * error for the rest of the game (gen0-c4). Here one recorded decision of seat 1 in nk-0-g2 is made a card choice
 * answered with nothing where the shadow asks for priority: recovery 1, 2, then the rest of the turn without the
 * shadow, and the shadow goes on from the next turn.
 */
class StageThreeAnswerTest {

    @Test
    void anEmptyRealAnswerToAnotherRequestGivesUpTheTurnNotTheGame() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("nk-0-g2.pb.gz").toURI());
        List<LogRecord> records = new ArrayList<>(GameRecord.read(log));
        int doctored = -1;
        for (int i = 0; i < records.size() && doctored < 0; i++) {
            LogRecord r = records.get(i);
            if (r.hasDecision() && r.getDecision().getRequest().getSeat() == 1
                    && r.getDecision().getRequest().getType() == DecisionType.DECISION_TYPE_PRIORITY
                    && r.getDecision().getRequest().getObservation().getGame().getTurn() >= 4) {
                var d = r.getDecision().toBuilder();
                d.getRequestBuilder().setType(DecisionType.DECISION_TYPE_CHOOSE_CARDS)
                    .setConstraints(d.getRequest().getConstraints().toBuilder().setMin(0));
                d.getResponseBuilder().clearChosen().clearSteps();
                records.set(i, r.toBuilder().setDecision(d).build());
                doctored = i;
            }
        }
        assertTrue(doctored >= 0, "a priority decision of seat 1 from turn 4");
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 1), keys, false, true).run();
        String why = "error: " + r.error + "; end: " + r.end + "; recoveries " + r.recoveries1 + "/" + r.recoveries2 + "/"
            + r.recoveries3 + "; samples: " + r.samples;
        assertNull(r.error, why);
        assertTrue(r.recoveries3 > 0, "the doctored decision brings recovery 3: " + why);
        assertEquals("game over", r.end, why);
    }
}
