package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 10 item 4 in a real game (gen0 fill check 2026-12-03: {@code e10_castable_known} never appears in imitation
 * data, so the derived-input parity never exercised it). Seat 0 looks at the top of seat 1's library with Mishra's
 * Bauble and seat 1 draws that card: a known opponent hand card. At each of seat 0's requests the derived inputs read on
 * the real game (the imitation runner's path) must equal the live shadow's (agent-core's path), and some must list it.
 */
class OpponentCastableScenarioTest {

    @Test
    void baubleLookThenDrawGivesTheSameKnownHandCardOnBothPaths() throws Exception {
        Scenario s = new Scenario("opponent-castable", 5, 0);
        s.seat(0).deck("Island", 40).deck("Mishra's Bauble", 20)
            .library("Island", "Island", "Island")
            .hand("Island")
            // spare Baubles: seat 0 has an action, so priority requests, in seat 1's turn
            .battlefield("Mishra's Bauble", "Mishra's Bauble", "Mishra's Bauble", "Island");
        s.seat(1).deck("Mountain", 40).deck("Lightning Bolt", 20)
            .library("Lightning Bolt", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain");
        s.realReads = true;
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        String bauble = Scenario.keys().oracleIdByName("Mishra's Bauble");
        boolean[] activated = {false};
        // a scripted answer is followed (ShadowGame.FOLLOW), which skips the shadow's own reads: compare the others
        java.util.Set<Long> scripted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.function.Function<DecisionRequest, DecisionResponse> script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    var t = r.getCandidates(i).getTarget();
                    if (t.hasPlayerSeat() && t.getPlayerSeat() == 1) {
                        return answer(r, i);
                    }
                }
                return null;
            }
            if (activated[0] || r.getType() != DecisionType.DECISION_TYPE_PRIORITY
                    || r.getObservation().getGame().getActiveSeat() != 0) {
                return null;
            }
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                var c = r.getCandidates(i);
                long id = c.hasActivateAbility() ? c.getActivateAbility().getSourceId() : -1;
                if (r.getObservation().getObjectsList().stream().anyMatch(g -> g.getId() == id
                        && g.getOracleId().equals(bauble))) {
                    activated[0] = true;
                    return answer(r, i);
                }
            }
            return null;
        };
        s.script = r -> {
            DecisionResponse a = script.apply(r);
            if (a != null) {
                scripted.add(r.getDecisionId());
            }
            return a;
        };
        s.play(2);
        assertTrue(activated[0], "the scenario did not activate the Bauble");

        String bolt = Scenario.keys().oracleIdByName("Lightning Bolt");
        int compared = 0;
        int listing = 0;
        List<String> diffs = new ArrayList<>();
        synchronized (s.responses) {
            for (DecisionResponse resp : s.responses) {
                DecisionResponse real = s.realAttached.get(resp.getDecisionId());
                DecisionRequest q = s.requests.stream().filter(r -> r.getDecisionId() == resp.getDecisionId())
                    .findFirst().orElse(null);
                if (real == null || q == null || scripted.contains(resp.getDecisionId())) {
                    continue;
                }
                compared++;
                if (!real.getDerivedInputs().equals(resp.getDerivedInputs())) {
                    diffs.add("decision " + resp.getDecisionId() + " " + q.getType() + ": real "
                        + com.google.protobuf.TextFormat.shortDebugString(real.getDerivedInputs()) + " | shadow "
                        + com.google.protobuf.TextFormat.shortDebugString(resp.getDerivedInputs()));
                }
                var list = resp.getDerivedInputs().getOpponentCastableList();
                if (!list.isEmpty()) {
                    listing++;
                    for (var x : list) {
                        boolean isBolt = q.getObservation().getObjectsList().stream().anyMatch(g -> g.getId() == x.getId()
                            && g.getOracleId().equals(bolt));
                        assertTrue(isBolt, "known opponent hand card is the drawn Bolt: " + x);
                    }
                }
            }
        }
        assertTrue(compared > 0, "no request with both reads");
        assertEquals(List.of(), diffs, "derived inputs differ between the real game and the live shadow");
        assertTrue(listing > 0, "no request listed the known Bolt in hand (" + compared + " compared): look then draw "
            + "did not reach a seat 0 request");
    }

    /**
     * Encoder 13 (12-14): castable respects static cast locks through Forge's own check. Seat 1's known hand card is
     * Supreme Verdict with {1}{W}{W}{U} on its battlefield: castable, but not while seat 0 has Gaddock Teeg (noncreature
     * spells of mana value 4 or more can't be cast). Real-game and live-shadow reads agree either way.
     */
    @Test
    void gaddockTeegMakesAKnownSupremeVerdictUncastable() throws Exception {
        assertEquals(List.of(true), verdictCastable(false), "without Teeg");
        assertEquals(List.of(false), verdictCastable(true), "with Teeg");
    }

    /** The distinct castable values seat 0's requests gave seat 1's known Supreme Verdict. */
    private static List<Boolean> verdictCastable(boolean teeg) throws Exception {
        Scenario s = new Scenario("castable-lock-" + teeg, 5, 0);
        List<String> field = new ArrayList<>(List.of("Mishra's Bauble", "Mishra's Bauble", "Mishra's Bauble", "Island"));
        if (teeg) {
            field.add("Gaddock Teeg");
        }
        s.seat(0).deck("Island", 40).deck("Mishra's Bauble", 16).deck("Gaddock Teeg", 4)
            .library("Island", "Island", "Island")
            .hand("Island")
            .battlefield(field.toArray(String[]::new));
        s.seat(1).deck("Plains", 20).deck("Island", 20).deck("Supreme Verdict", 20)
            .library("Supreme Verdict", "Plains", "Plains")
            .hand("Plains")
            .battlefield("Plains", "Plains", "Island", "Island");
        s.realReads = true;
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        String bauble = Scenario.keys().oracleIdByName("Mishra's Bauble");
        boolean[] activated = {false};
        java.util.Set<Long> scripted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        s.script = r -> {
            DecisionResponse a = null;
            if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount() && a == null; i++) {
                    var t = r.getCandidates(i).getTarget();
                    if (t.hasPlayerSeat() && t.getPlayerSeat() == 1) {
                        a = answer(r, i);
                    }
                }
            } else if (!activated[0] && r.getType() == DecisionType.DECISION_TYPE_PRIORITY
                    && r.getObservation().getGame().getActiveSeat() == 0) {
                for (int i = 0; i < r.getCandidatesCount() && a == null; i++) {
                    var c = r.getCandidates(i);
                    long id = c.hasActivateAbility() ? c.getActivateAbility().getSourceId() : -1;
                    if (r.getObservation().getObjectsList().stream().anyMatch(g -> g.getId() == id
                            && g.getOracleId().equals(bauble))) {
                        activated[0] = true;
                        a = answer(r, i);
                    }
                }
            }
            if (a != null) {
                scripted.add(r.getDecisionId());
            }
            return a;
        };
        s.play(2);
        assertTrue(activated[0], "the scenario did not activate the Bauble");
        String verdict = Scenario.keys().oracleIdByName("Supreme Verdict");
        java.util.Set<Boolean> seen = new java.util.TreeSet<>();
        List<String> diffs = new ArrayList<>();
        synchronized (s.responses) {
            for (DecisionResponse resp : s.responses) {
                DecisionResponse real = s.realAttached.get(resp.getDecisionId());
                DecisionRequest q = s.requests.stream().filter(r -> r.getDecisionId() == resp.getDecisionId())
                    .findFirst().orElse(null);
                if (real == null || q == null || scripted.contains(resp.getDecisionId())) {
                    continue;
                }
                if (!real.getDerivedInputs().equals(resp.getDerivedInputs())) {
                    diffs.add("decision " + resp.getDecisionId() + ": real "
                        + com.google.protobuf.TextFormat.shortDebugString(real.getDerivedInputs()) + " | shadow "
                        + com.google.protobuf.TextFormat.shortDebugString(resp.getDerivedInputs()));
                }
                for (var x : resp.getDerivedInputs().getOpponentCastableList()) {
                    if (q.getObservation().getObjectsList().stream().anyMatch(g -> g.getId() == x.getId()
                            && g.getOracleId().equals(verdict))) {
                        seen.add(x.getCastable());
                    }
                }
            }
        }
        assertEquals(List.of(), diffs, "derived inputs differ between the real game and the live shadow");
        return new ArrayList<>(seen);
    }

    private static DecisionResponse answer(DecisionRequest r, int i) {
        return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(i).build();
    }
}
