package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Step;

import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Casts of the four decks' cards that Forge refused although the candidate check offered them (12-02, no-delegation
 * session's Forge AI runs on build 1448ff8, Yawgmoth vs Rakdos): each offered cast must be playable.
 */
class FourDeckCastTest {

    private static String oracle(String name) {
        return Scenario.keys().oracleIdByName(name);
    }

    private static DecisionResponse pick(DecisionRequest r, int i) {
        return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(i).build();
    }

    private static int find(DecisionRequest r, Predicate<Candidate> p) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (p.test(r.getCandidates(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isCard(DecisionRequest r, long id, String name) {
        GameObject g = r.getObservation().getObjectsList().stream().filter(o -> o.getId() == id).findFirst().orElse(null);
        return g != null && g.getOracleId().equals(oracle(name));
    }

    /** Seat 0 can pay Phoenix's bestow ({R}) and has a creature to bestow it on; its graveyard as given. */
    private static Scenario phoenix(String name, String... graveyard) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 40).deck("Detective's Phoenix", 4).deck("Lightning Bolt", 8).deck("Young Wolf", 8)
            .library("Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Mountain", "Young Wolf")
            .graveyard(graveyard);
        s.seat(1).deck("Swamp", 60).library("Swamp", "Swamp", "Swamp").hand("Swamp");
        return s;
    }

    /** Plays seat 0's main phase: casts Phoenix from the graveyard when it is offered; returns whether it was. */
    private static boolean castPhoenix(Scenario s) throws Exception {
        boolean[] offered = {false};
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && !offered[0]
                && r.getObservation().getGame().getActiveSeat() == 0
                && r.getObservation().getGame().getStep() == Step.STEP_MAIN1) {
                int c = find(r, x -> x.hasCastSpell() && isCard(r, x.getCastSpell().getCardId(), "Detective's Phoenix")
                    && x.getCastSpell().getSpell().hasCastMethod());
                if (c >= 0) {
                    offered[0] = true;
                    return pick(r, c);
                }
            }
            return null;
        };
        s.play(1);
        assertEquals(0, s.sessionStats.rejected().size(), "refusals: " + s.sessionStats.rejected() + " notes: " + s.sessionStats.notes());
        assertEquals(0, s.sessionStats.fallbacks().size(), "fallbacks: " + s.sessionStats.fallbacks());
        return offered[0];
    }

    /**
     * ywrak7-0-g2 decision 176 (12-02, 1448ff8): Phoenix's bestow from the graveyard was offered with evidence 6 only when
     * Phoenix counted itself (Forge's canPay counts the whole graveyard); on the stack it is not evidence, so Forge AI's
     * choice found too little and Forge refused the cast (9 refusals, 3 unintended fallbacks in 20 games).
     */
    @Test
    void phoenixIsNotOfferedWhenOnlyItselfMakesTheEvidence() throws Exception {
        Scenario s = phoenix("fourdeck-phoenix-short-0", "Detective's Phoenix", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt");
        assertTrue(!castPhoenix(s), "offered with 3 evidence besides itself");
    }

    @Test
    void phoenixIsCastWithEnoughOtherEvidence() throws Exception {
        Scenario s = phoenix("fourdeck-phoenix-enough-0", "Detective's Phoenix", "Lightning Bolt", "Lightning Bolt",
            "Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt");
        assertTrue(castPhoenix(s), "not offered with 6 evidence besides itself");
        // the evidence cards are Forge AI's choice until the protocol can state a total mana value: recorded, not silent
        assertEquals(1, s.sessionStats.delegated().getOrDefault("cost:CostCollectEvidence", 0),
            "evidence choice not recorded as an intended delegation: " + s.sessionStats.delegated());
    }

    /** Seat 0 can pay Nethergoyf's escape ({2}{B}); its graveyard as given. */
    private static Scenario nethergoyf(String name, String... graveyard) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Swamp", 40).deck("Nethergoyf", 4).deck("Lightning Bolt", 8).deck("Mishra's Bauble", 4)
            .deck("Fear of Missing Out", 4)
            .library("Swamp", "Swamp", "Swamp")
            .hand("Swamp")
            .battlefield("Swamp", "Swamp", "Swamp")
            .graveyard(graveyard);
        s.seat(1).deck("Swamp", 60).library("Swamp", "Swamp", "Swamp").hand("Swamp");
        return s;
    }

    /**
     * league gen1 benchmark, Rakdos deck cell (2026-12-07, ldgen1-11-g2 decisions 70-72): Nethergoyf's escape offered X
     * from 0 to the graveyard's size (Forge checks "four or more card types among them" over the whole graveyard), and
     * the exile choice went to Forge AI, which cannot pay it (it filters cards by "withTypesGE4" as a keyword): Forge
     * refused the cast every time (28 unintended fallbacks, 56 refusals in 33 matches). Now X is offered only from the
     * fewest cards that reach four types, and the delegated choice exiles cards that do.
     */
    @Test
    void nethergoyfEscapeOffersOnlyXThatReachFourTypesAndIsCast() throws Exception {
        // other cards: land, artifact, enchantment creature, instant: four types take three cards (FOMO gives two)
        Scenario s = nethergoyf("fourdeck-nethergoyf-0", "Nethergoyf", "Swamp", "Mishra's Bauble", "Fear of Missing Out",
            "Lightning Bolt");
        boolean[] offered = {false};
        java.util.List<Long> xs = new java.util.ArrayList<>();
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && !offered[0]
                && r.getObservation().getGame().getActiveSeat() == 0
                && r.getObservation().getGame().getStep() == Step.STEP_MAIN1) {
                int c = find(r, x -> x.hasCastSpell() && isCard(r, x.getCastSpell().getCardId(), "Nethergoyf")
                    && x.getCastSpell().getSpell().hasCastMethod());
                if (c >= 0) {
                    offered[0] = true;
                    return pick(r, c);
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION && r.getContext().getChoiceKind().equals("x")
                && xs.isEmpty()) {
                r.getCandidatesList().forEach(c -> xs.add(c.getOption().getX()));
                return pick(r, 0); // the smallest X offered
            }
            return null;
        };
        s.play(1);
        assertTrue(offered[0], "escape not offered");
        assertEquals(java.util.List.of(3L, 4L), xs, "X offered");
        assertEquals(0, s.sessionStats.rejected().size(), "refusals: " + s.sessionStats.rejected() + " notes: " + s.sessionStats.notes());
        assertEquals(0, s.sessionStats.fallbacks().size(), "fallbacks: " + s.sessionStats.fallbacks());
        assertEquals(1, s.sessionStats.delegated().getOrDefault("cost:CostExile(Card.Other+withTypesGE4)", 0),
            "exile choice not recorded as an intended delegation: " + s.sessionStats.delegated());
        long exiled = s.events.stream().filter(e -> e.hasZoneMove() && e.getViewerSeat() == 0
            && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
            && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_EXILE).count();
        assertEquals(3, exiled, "cards exiled for the escape");
    }

    /**
     * Random-sideboard coverage 12-14 (cov8-3-g2, Rakdos): Ob Nixilis, the Adversary cast with no creature in play was
     * offered "pay casualty" (sacrifice a creature), the engine refused the cast three times and the next request fell
     * back on Forge AI. Casualty is offered only when it can be paid; without a creature Ob Nixilis is cast without it.
     */
    @Test
    void obNixilisCasualtyIsNotOfferedWithoutACreature() throws Exception {
        Scenario s = new Scenario("fourdeck-obnixilis-0", 5, 0);
        s.seat(0).deck("Mountain", 28).deck("Swamp", 28).deck("Ob Nixilis, the Adversary", 4)
            .library("Swamp", "Swamp", "Swamp")
            .hand("Ob Nixilis, the Adversary")
            .battlefield("Swamp", "Swamp", "Mountain");
        s.seat(1).deck("Swamp", 60).library("Swamp", "Swamp", "Swamp").hand("Swamp");
        boolean[] offered = {false};
        java.util.List<Integer> casualty = new java.util.ArrayList<>();
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && !offered[0]
                && r.getObservation().getGame().getActiveSeat() == 0
                && r.getObservation().getGame().getStep() == Step.STEP_MAIN1) {
                int c = find(r, x -> x.hasCastSpell() && isCard(r, x.getCastSpell().getCardId(), "Ob Nixilis, the Adversary"));
                if (c >= 0) {
                    offered[0] = true;
                    return pick(r, c);
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION && r.getContext().getEnginePrompt().contains("Casualty")) {
                casualty.add(r.getCandidatesCount());
                return pick(r, r.getCandidatesCount() - 1); // the most casualty offered
            }
            return null;
        };
        s.play(1);
        assertTrue(offered[0], "Ob Nixilis not offered");
        assertEquals(java.util.List.of(), casualty, "casualty asked with no creature to sacrifice");
        assertEquals(0, s.sessionStats.rejected().size(), "refusals: " + s.sessionStats.rejected() + " notes: " + s.sessionStats.notes());
        assertEquals(0, s.sessionStats.fallbacks().size(), "fallbacks: " + s.sessionStats.fallbacks());
        assertTrue(s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getViewerSeat() == 0
            && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
            && e.getZoneMove().getOracleId().equals(Scenario.keys().oracleIdByName("Ob Nixilis, the Adversary"))),
            "Ob Nixilis did not enter");
    }
}
