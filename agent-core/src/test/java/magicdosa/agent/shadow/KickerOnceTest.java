package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Step;
import org.junit.jupiter.api.Test;

/**
 * 2026-12-04 audit R2: the real game sometimes charged a kicker twice (Orim's Chant paid {W}{W}{W}, Consult the Star
 * Charts {3}{U}{U}{U}). The decision layer's candidate listing (Forge's getOriginalAndAltCostAbilities) asked
 * chooseOptionalCosts itself and listed the kicked ability; cast, it was asked again and the kicker added again. Here the
 * seat answers "kick" every time it is asked and casts both spells: each cast asks once, and pays base plus one kicker.
 */
class KickerOnceTest {

    private static DecisionResponse pick(DecisionRequest r, int i) {
        return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(i).build();
    }

    private static int castOf(DecisionRequest r, String name) {
        String oracle = Scenario.keys().oracleIdByName(name);
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            Candidate c = r.getCandidates(i);
            if (c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(oracle)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void aKickerIsChargedOnce() throws Exception {
        Scenario s = new Scenario("kicker-once", 5, 0);
        s.seat(0).deck("Island", 26).deck("Plains", 26).deck("Consult the Star Charts", 4).deck("Orim's Chant", 4)
            .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
            .hand("Consult the Star Charts", "Orim's Chant")
            .battlefield("Island", "Island", "Island", "Island", "Plains", "Plains");
        s.seat(1).deck("Mountain", 60)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain");
        List<String> casts = Collections.synchronizedList(new ArrayList<>());
        List<DecisionRequest> asked = Collections.synchronizedList(new ArrayList<>());
        s.script = r -> {
            asked.add(r);
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                if (r.getObservation().getGame().getStep() == Step.STEP_MAIN1 && r.getObservation().getGame().getActiveSeat() == 0) {
                    // Orim's Chant first (the two Plains), then Consult (the four Islands)
                    for (String name : List.of("Orim's Chant", "Consult the Star Charts")) {
                        int c = castOf(r, name);
                        if (c >= 0 && !casts.contains(name)) {
                            casts.add(name);
                            return pick(r, c);
                        }
                    }
                }
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getCandidates(i).hasPass()) {
                        return pick(r, i); // nothing else: no land play, no other cast
                    }
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION
                    && r.getContext().getEnginePrompt().equals("optional costs")) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getCandidates(i).getOption().getOptionalCostsCount() > 0) {
                        return pick(r, i); // kick
                    }
                }
            }
            return null; // the policy's own answer
        };
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.play(1);
        assertEquals(List.of("Orim's Chant", "Consult the Star Charts"), casts, "both spells cast");
        List<DecisionRequest> optional = asked.stream().filter(r -> r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION
            && r.getContext().getEnginePrompt().equals("optional costs")).toList();
        assertEquals(2, optional.size(), "one optional-cost question per cast, none while listing");
        // paid base plus one kicker each: Orim's Chant {W}{W} (the 2 Plains), Consult {2}{U}{U} (the 4 Islands), so after
        // both every land is tapped; twice the kicker could not be paid with these 6 lands (the cast would be refused)
        DecisionRequest after = null;
        for (DecisionRequest r : asked) {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getGame().getStep() == Step.STEP_MAIN1
                    && r.getObservation().getStackCount() == 0) {
                after = r;
            }
        }
        long tapped = after.getObservation().getObjectsList().stream().filter(g -> g.getZone() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
            && g.getOwnerSeat() == 0 && g.getTapped()).count();
        assertEquals(6, tapped, "lands tapped after both kicked casts");
    }
}
