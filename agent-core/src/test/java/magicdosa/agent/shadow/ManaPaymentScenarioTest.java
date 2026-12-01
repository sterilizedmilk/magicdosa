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

    /**
     * Planning decision 3: Mystic Gate is no priority candidate; in a payment it is one source kind, and its own {W/U} is
     * asked next (a nested payment). Prismatic Ending (converge) gets a candidate per colour. The shadow matches.
     */
    @Test
    void mysticGateIsAPaymentSource() throws Exception {
        int gateOffered = 0;
        for (String name : new String[] {"gate-a", "gate-b", "gate-c", "gate-d"}) {
            Scenario s = new Scenario(name, 5, 0);
            s.seat(0).deck("Plains", 20).deck("Island", 20).deck("Mystic Gate", 4).deck("Supreme Verdict", 4)
                .deck("Prismatic Ending", 4).deck("Hallowed Fountain", 4)
                .library("Plains", "Island", "Supreme Verdict", "Plains", "Island")
                .hand("Supreme Verdict", "Prismatic Ending", "Prismatic Ending")
                .battlefield("Mystic Gate", "Plains", "Island", "Hallowed Fountain");
            s.seat(1).deck("Mountain", 20).deck("Monastery Swiftspear", 4).deck("Lightning Bolt", 4)
                .library("Mountain", "Lightning Bolt", "Mountain", "Mountain").hand("Mountain")
                .battlefield("Monastery Swiftspear", "Mountain");
            // seat 0 casts what it can and pays with the Gate where offered (other decisions: random)
            s.search = magicdosa.agent.search.SearchConfig.of(2);
            s.script = q -> {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    Candidate c = q.getCandidates(i);
                    boolean pick = q.getType() == DecisionType.DECISION_TYPE_PRIORITY && c.hasCastSpell()
                        || q.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT && c.hasManaSource()
                        && c.getManaSource().getSourceIdsList().stream().anyMatch(id -> nameOf(q, id).equals("Mystic Gate"));
                    if (pick) {
                        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(q.getGameId())
                            .setDecisionId(q.getDecisionId()).addChosen(i).build();
                    }
                }
                return null;
            };
            ShadowGame.Result r = s.play(3);
            String why = s.name + " samples: " + r.samples;
            assertEquals(r.decisions, r.decisionsMatched, why);
            synchronized (s.requests) {
                for (DecisionRequest q : s.requests) {
                    for (Candidate c : q.getCandidatesList()) {
                        if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY && c.hasActivateAbility()) {
                            assertTrue(!nameOf(q, c.getActivateAbility().getSourceId()).equals("Mystic Gate"),
                                s.name + ": Mystic Gate offered as a priority action");
                        }
                        if (q.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT && c.hasManaSource()
                                && c.getManaSource().getSourceIdsList().stream().anyMatch(id -> nameOf(q, id).equals("Mystic Gate"))) {
                            gateOffered++;
                        }
                    }
                }
            }
        }
        System.out.println("mysticGateIsAPaymentSource: Gate offered in " + gateOffered + " payment candidates");
        assertTrue(gateOffered > 0, "Mystic Gate was never a payment candidate");
    }

    /**
     * Planning decision 2, option (a): a source making two units of which one is left over (Mystic Gate paying Preordain's
     * {U}) is offered once per colour combination that passes the check; the Plains pays the Gate's own {W/U} first.
     */
    @Test
    void gateSpareUnitColoursAreCandidates() throws Exception {
        java.util.Set<String> combos = new java.util.TreeSet<>();
        for (String name : new String[] {"spare-a", "spare-b"}) {
            Scenario s = new Scenario(name, 5, 0);
            s.seat(0).deck("Island", 10).deck("Mystic Gate", 4).deck("Preordain", 4).deck("Plains", 40)
                .library("Plains", "Plains", "Plains", "Plains", "Plains").hand("Preordain", "Preordain")
                .battlefield("Mystic Gate", "Plains");
            s.seat(1).deck("Mountain", 20).deck("Monastery Swiftspear", 4)
                .library("Mountain", "Mountain", "Mountain", "Mountain").hand("Mountain")
                .battlefield("Monastery Swiftspear", "Mountain");
            s.search = magicdosa.agent.search.SearchConfig.of(2);
            s.script = q -> {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    Candidate c = q.getCandidates(i);
                    if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY && c.hasCastSpell()
                            || q.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT && c.hasManaSource()) {
                        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(q.getGameId())
                            .setDecisionId(q.getDecisionId()).addChosen(i).build();
                    }
                }
                return null;
            };
            ShadowGame.Result r = s.play(2);
            assertEquals(r.decisions, r.decisionsMatched, s.name + " samples: " + r.samples);
            synchronized (s.requests) {
                for (DecisionRequest q : s.requests) {
                    if (q.getType() != DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                        continue;
                    }
                    for (Candidate c : q.getCandidatesList()) {
                        if (c.hasManaSource() && c.getManaSource().getSourceIdsList().stream()
                                .anyMatch(id -> nameOf(q, id).equals("Mystic Gate"))) {
                            StringBuilder b = new StringBuilder();
                            c.getManaSource().getProducedList().forEach(u -> b.append(u.getColor().repeat(u.getAmount())));
                            combos.add(b.toString());
                        }
                    }
                }
            }
        }
        System.out.println("gateSpareUnitColoursAreCandidates: " + combos);
        assertTrue(combos.containsAll(java.util.List.of("UU", "WU")), "Gate combinations offered: " + combos);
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
