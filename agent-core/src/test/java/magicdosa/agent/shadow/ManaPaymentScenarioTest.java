package magicdosa.agent.shadow;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mana payment A′ (2026-12-01 directive, docs/mana-payment.md): seat 0 (random policy) pays while casting by choosing kinds
 * of mana source; mana-only abilities are no priority candidates; Fiery Islet (an exception: 1 life) stays a priority
 * candidate and is its own payment kind; the shadow game asks the same payment questions (every decision matches).
 */
class ManaPaymentScenarioTest {
    @Test
    void paymentStepsMatchInTheShadow() throws Exception {
        int asked = 0;
        int sourceCandidates = 0;
        for (String name : new String[] {"pay-a", "pay-b", "pay-c", "pay-d"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 0);
            s.seat(0).deck("Mountain", 20).deck("Steam Vents", 4).deck("Fiery Islet", 2).deck("Expressive Iteration", 4)
                .deck("Cori-Steel Cutter", 4).deck("Lightning Bolt", 4).deck("Preordain", 4).deck("Slickshot Show-Off", 4)
                .deck("Thundering Falls", 1).deck("Mutagenic Growth", 3)
                .library("Mountain", "Expressive Iteration", "Steam Vents", "Lightning Bolt", "Preordain", "Mountain")
                .hand("Expressive Iteration", "Cori-Steel Cutter", "Lightning Bolt", "Preordain", "Mutagenic Growth")
                .battlefield("Fiery Islet", "Steam Vents", "Thundering Falls", "Mountain", "Mountain");
            s.seat(1).deck("Mountain", 20).deck("Monastery Swiftspear", 4).deck("Lightning Bolt", 4).deck("Steam Vents", 4)
                .library("Mountain", "Lightning Bolt", "Mountain", "Mountain").hand("Mountain")
                .battlefield("Monastery Swiftspear", "Mountain", "Steam Vents");
            ShadowGame.Result r = s.play(3);
            String why = s.name + " samples: " + r.samples;
            assertEquals(r.decisions, r.decisionsMatched, why);
            assertEquals(0, r.searchSkipped, why);
            synchronized (s.requests) {
                for (DecisionRequest q : s.requests) {
                    if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                        for (Candidate c : q.getCandidatesList()) {
                            if (c.hasActivateAbility() && c.getActivateAbility().getManaAbility()) {
                                long id = c.getActivateAbility().getSourceId();
                                assertTrue(nameOf(q, id).equals("Fiery Islet"), s.name + ": mana ability candidate "
                                    + nameOf(q, id));
                            }
                        }
                    }
                    if (q.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                        asked++;
                        assertTrue(q.getCandidatesCount() >= 2, s.name + ": a payment step with one candidate was asked");
                        for (Candidate c : q.getCandidatesList()) {
                            if (c.hasManaSource()) {
                                sourceCandidates++;
                                List<Long> ids = c.getManaSource().getSourceIdsList();
                                boolean islet = ids.stream().anyMatch(id -> nameOf(q, id).equals("Fiery Islet"));
                                if (islet) {
                                    assertTrue(ids.stream().allMatch(id -> nameOf(q, id).equals("Fiery Islet")),
                                        s.name + ": Fiery Islet merged with another source " + c);
                                    assertEquals(1, c.getManaSource().getLife(), c.toString());
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(asked > 0, "no payment step was asked");
        assertTrue(sourceCandidates > 0, "no mana source candidate");
    }

    private static String nameOf(DecisionRequest q, long id) {
        for (var g : q.getObservation().getObjectsList()) {
            if (g.getId() == id) {
                String oracle = g.getOracleId();
                return oracle.isEmpty() ? "?" : Scenario.keys().forgeName(oracle);
            }
        }
        return "?";
    }
}
