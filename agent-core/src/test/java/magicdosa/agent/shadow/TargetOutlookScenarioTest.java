package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import magicdosa.protocol.v1.CandidateOutlook;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 10 item 1 in a real game (audit 2026-12-03, finding 1: no TARGET candidate of any live shard had a target
 * outcome). Seat 0's Lightning Bolt is cast for real, so its TARGET request comes from the decision layer mid-cast and
 * the live shadow attaches the outlooks through {@code ForgeGameSession.abilityOf} (no activating player set by hand).
 */
class TargetOutlookScenarioTest {

    @Test
    void boltTargetsGetOutcomesInALiveGame() throws Exception {
        Scenario s = new Scenario("target-outlook", 5, 0);
        s.seat(0).deck("Mountain", 40).deck("Lightning Bolt", 20)
            .library("Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt")
            .battlefield("Mountain", "Mountain");
        s.seat(1).deck("Mountain", 40).deck("Young Wolf", 20)
            .library("Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Young Wolf");
        // seat 0 casts a Bolt in its main phase (Forge AI may hold it); its targets are then answered as usual
        boolean[] cast = {false};
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (cast[0] || r.getType() != DecisionType.DECISION_TYPE_PRIORITY
                    || r.getObservation().getGame().getActiveSeat() != 0
                    || r.getObservation().getGame().getStep() != magicdosa.protocol.v1.Step.STEP_MAIN1) {
                return null;
            }
            String bolt = Scenario.keys().oracleIdByName("Lightning Bolt");
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                var c = r.getCandidates(i);
                long id = c.hasCastSpell() ? c.getCastSpell().getCardId() : -1;
                if (r.getObservation().getObjectsList().stream().anyMatch(g -> g.getId() == id
                        && g.getOracleId().equals(bolt))) {
                    cast[0] = true;
                    return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId())
                        .addChosen(i).build();
                }
            }
            return null;
        };
        s.play(1);
        List<String> seen = new ArrayList<>();
        boolean any = false;
        boolean players = true;
        boolean creatures = true;
        int targets = 0;
        synchronized (s.responses) {
            for (DecisionResponse resp : s.responses) {
                DecisionRequest q = s.requests.stream().filter(r -> r.getDecisionId() == resp.getDecisionId())
                    .findFirst().orElse(null);
                if (q == null || q.getType() != DecisionType.DECISION_TYPE_TARGET) {
                    continue;
                }
                targets++;
                for (CandidateOutlook o : resp.getCandidateOutlooksList()) {
                    seen.add(o.getIndex() + ":" + o.getTarget());
                    if (!o.hasTarget()) {
                        continue;
                    }
                    any = true;
                    var t = o.getTarget();
                    if (q.getCandidates(o.getIndex()).getTarget().hasPlayerSeat()) {
                        players &= t.getKnown() && t.getLifeChange() == -3 && !t.getRemoved(); // 3 to a player
                    } else {
                        creatures &= t.getKnown() && t.getRemoved() && t.getDamage() == 3; // Young Wolf (1/1) dies
                    }
                }
            }
        }
        String what = targets + " TARGET requests, outlooks " + seen + "; CandidateFeatures failures "
            + magicdosa.agent.search.CandidateFeatures.failures();
        assertTrue(targets > 0, "no TARGET request: the scenario did not cast the Bolt");
        assertTrue(any, what);
        assertTrue(players, what);
        assertTrue(creatures, what);
    }
}
