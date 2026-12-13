package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The per-match mulligan values (2026-12-07 user decision, docs/mulligan-value.md): the backward recursion
 * V(4) -> V(5) -> V(6), the cache per seat and match, determinism by seed, and the MULLIGAN decision with them. A
 * synthetic start position: seat 0's 60 is 24 lands ("land") and 36 spells ("spell").
 */
class MulliganTableTest {
    @BeforeEach
    void clean() {
        MulliganTable.clear();
    }

    /** A MULLIGAN request of seat 0 holding {@code lands} lands of 7, its library hidden, after {@code m} mulligans. */
    static DecisionRequest request(int lands, int m, long seed, String match, int startingSeat) {
        Observation.Builder o = Observation.newBuilder().setViewerSeat(0);
        o.setMatch(MatchContext.newBuilder().setMatchId(match).setGameNumber(1).setStartingSeat(startingSeat)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("test")
                .addCurrentDeck(CardCount.newBuilder().setOracleId("land").setCount(24))
                .addCurrentDeck(CardCount.newBuilder().setOracleId("spell").setCount(36)))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("other")));
        o.addPlayers(PlayerState.newBuilder().setSeat(0).setHandSize(7 - m).setLibrarySize(53 + m).setMulligans(m));
        o.addPlayers(PlayerState.newBuilder().setSeat(1).setHandSize(7).setLibrarySize(53));
        long id = 1;
        for (int i = 0; i < 7 - m; i++) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(Zone.ZONE_HAND).setOwnerSeat(0)
                .setControllerSeat(0).setOracleId(i < lands ? "land" : "spell").setFace(1));
        }
        for (int i = 0; i < 53 + m; i++) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(Zone.ZONE_LIBRARY).setOwnerSeat(0));
        }
        return DecisionRequest.newBuilder().setGameId(match + "-g1").setDecisionId(seed).setSeat(0).setSeed(seed)
            .setType(DecisionType.DECISION_TYPE_MULLIGAN)
            .addCandidates(Candidate.newBuilder().setKeep(true)).addCandidates(Candidate.newBuilder().setKeep(false))
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1)).setObservation(o).build();
    }

    /** A value read off the start position: {@link #value} of the seat's hand. */
    private abstract static class ByHand implements Evaluator {
        abstract double value(int hand, int lands);

        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int hand = 0;
            int lands = 0;
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() == r.getSeat()) {
                    hand++;
                    lands += "land".equals(g.getOracleId()) ? 1 : 0;
                }
            }
            return new Evaluation(new float[candidates.size()], value(hand, lands));
        }

        @Override
        public void close() {
        }
    }

    /**
     * Worth {@code perCard[7 - m]} for the 7 - m cards the seat keeps after its mulligans. Every state it is asked is
     * the keep decision after a mulligan (2026-12-13): a MULLIGAN request, 7 - m cards in hand, the m bottom cards
     * known at the library bottom.
     */
    private static final class Kept implements Evaluator {
        private final double[] byHand;

        Kept(double... byHand) {
            this.byHand = byHand;
        }

        Kept() {
            this(0, 0, 0, 0, 0.4, 0.5, 0.6, 0.7);
        }

        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int m = r.getObservation().getPlayers(r.getSeat()).getMulligans();
            assertEquals(DecisionType.DECISION_TYPE_MULLIGAN, r.getType());
            assertEquals(2, r.getCandidatesCount(), "keep / mulligan");
            int hand = 0;
            int bottom = 0;
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getOwnerSeat() == r.getSeat() && g.getZone() == Zone.ZONE_HAND) {
                    hand++;
                } else if (g.getOwnerSeat() == r.getSeat() && g.hasLibraryPosition()) {
                    bottom++;
                    assertTrue(g.getLibraryPosition().hasFromBottom() && !g.getOracleId().isEmpty());
                }
            }
            assertEquals(7 - m, hand, "the hand after the bottom cards");
            assertEquals(m, bottom, "the bottom cards, known");
            assertEquals(7 - m, r.getObservation().getPlayers(r.getSeat()).getHandSize());
            return new Evaluation(new float[candidates.size()], byHand[hand]);
        }

        @Override
        public void close() {
        }
    }

    /** Best with three lands; nothing without one. */
    private static final class Lands extends ByHand {
        @Override
        double value(int hand, int lands) {
            return Math.max(0, 1 - Math.abs(lands - 3) / 3.0);
        }
    }

    @Test
    void theLevelsAreComputedBackwards() {
        MulliganTable.Values v = MulliganTable.compute(new Kept(), request(3, 0, 7, "m", 0));
        assertEquals(0.4, v.v4(), 1e-6);
        assertEquals(0.5, v.v5(), 1e-6);
        assertEquals(0.6, v.v6(), 1e-6);
        assertEquals(MulliganTable.HANDS, v.hands6());
        assertEquals(MulliganTable.HANDS5, v.hands5());
        assertEquals(MulliganTable.HANDS4, v.hands4());
        assertEquals(TABLE, v.evaluations(), "every bottom combination of every hand");
        assertEquals(0.6, v.mulligan(0), 1e-6);
        assertEquals(0.5, v.mulligan(1), 1e-6);
        assertEquals(0.4, v.mulligan(2), 1e-6);
        assertTrue(Double.isNaN(v.mulligan(3)), "at four cards the seat keeps");

        // seven cards dealt from a 24-land 60: most hold 2-4 lands
        MulliganTable.Values l = MulliganTable.compute(new Lands(), request(3, 0, 7, "m", 0));
        assertTrue(l.v6() > 0.5, l.toString());

        // a level is worth the further mulligan where that is worth more: four cards beat five and six here
        MulliganTable.Values w = MulliganTable.compute(new Kept(0, 0, 0, 0, 0.5, 0.2, 0.3, 0.7), request(3, 0, 7, "m", 0));
        assertEquals(0.5, w.v4(), 1e-6);
        assertEquals(0.5, w.v5(), 1e-6);
        assertEquals(0.5, w.v6(), 1e-6);
    }

    /** Evaluations of one table: 7, 21 and 35 bottom combinations per hand of V(6), V(5), V(4). */
    static final long TABLE = 7L * MulliganTable.HANDS + 21L * MulliganTable.HANDS5 + 35L * MulliganTable.HANDS4;

    /** The seat's cards: "land" a Land, "spell" an Instant. */
    static final java.util.Map<String, magicdosa.protocol.v1.Characteristics> CARDS = java.util.Map.of(
        "land", magicdosa.protocol.v1.Characteristics.newBuilder().setName("Land").addTypes("Land").build(),
        "spell", magicdosa.protocol.v1.Characteristics.newBuilder().setName("Spell").addTypes("Instant").build());

    /** {@code r} with the library summary the shadow attaches (DerivedFeatures.library) for a 24-land 60. */
    static DecisionRequest withLibrary(DecisionRequest r, int handLands) {
        int lib = r.getObservation().getPlayers(0).getLibrarySize();
        DecisionRequest.Builder b = r.toBuilder();
        b.getObservationBuilder().getDerivedInputsBuilder().setMyLibrary(magicdosa.protocol.v1.LibrarySummary.newBuilder()
            .setCards(lib).setLands(24 - handLands).setNonlands(lib - 24 + handLands).setLandNext((24f - handLands) / lib));
        return b.build();
    }

    /**
     * Dealt and bottomed positions show their own cards (2026-12-13): the dealt cards' characteristics, and the
     * library summary of the position, which agrees with the shadow's on the real one.
     */
    @Test
    void dealtPositionsCarryTheirOwnCardsAndLibrary() {
        DecisionRequest r = withLibrary(request(2, 0, 7, "m", 0), 2);
        // the real hand's cards carry characteristics; the dealt ones must not keep them
        DecisionRequest.Builder b = r.toBuilder();
        for (int i = 0; i < b.getObservation().getObjectsCount(); i++) {
            GameObject g = b.getObservation().getObjects(i);
            if (g.getZone() == Zone.ZONE_HAND) {
                b.getObservationBuilder().setObjects(i, g.toBuilder().setCharacteristics(CARDS.get(g.getOracleId())));
            }
        }
        r = b.build();
        assertEquals(r.getObservation(), PregameValue.library(r.getObservation(), 0, CARDS), "the real summary agrees");
        for (long seed = 1; seed <= 50; seed++) {
            Observation dealt = PregameValue.deal(r.getObservation(), 0, new java.util.SplittableRandom(seed), 1, CARDS);
            int lands = 0;
            for (GameObject g : dealt.getObjectsList()) {
                if (g.getZone() == Zone.ZONE_HAND) {
                    assertEquals(CARDS.get(g.getOracleId()), g.getCharacteristics(), "a dealt card's own characteristics");
                    lands += g.getOracleId().equals("land") ? 1 : 0;
                } else if (g.getOwnerSeat() == 0) {
                    assertFalse(g.hasCharacteristics(), "a hidden library card shows nothing");
                }
            }
            var lib = dealt.getDerivedInputs().getMyLibrary();
            assertEquals(53, lib.getCards());
            assertEquals(24 - lands, lib.getLands());
            assertEquals((24f - lands) / 53, lib.getLandNext(), 1e-6);
            // one card on the bottom: in the library, known, out of the next draw's odds
            List<Long> hand = PregameValue.handIds(dealt, 0);
            Observation after = PregameValue.bottomed(dealt, 0, List.of(hand.get(0)), CARDS);
            boolean land = "land".equals(dealt.getObjects(0).getOracleId());
            var lib2 = after.getDerivedInputs().getMyLibrary();
            assertEquals(54, lib2.getCards());
            assertEquals(24 - lands + (land ? 1 : 0), lib2.getLands());
            assertEquals((24f - lands) / 53, lib2.getLandNext(), 1e-6, "the bottom card is out of the odds");
        }
    }

    @Test
    void theTableIsComputedOncePerSeatAndKeyAndReused() {
        Evaluator net = new Lands();
        MulliganTable.Values first = MulliganTable.values(net, "model", request(0, 0, 7, "match-a", 0));
        assertFalse(first.cached());
        // the match's next game, another seed: the same table
        MulliganTable.Values again = MulliganTable.values(net, "model", request(3, 0, 99, "match-a", 0));
        assertTrue(again.cached());
        assertEquals(first.v6(), again.v6());
        // on the draw, another model, another match: computed again
        assertFalse(MulliganTable.values(net, "model", request(3, 0, 7, "match-a", 1)).cached());
        assertFalse(MulliganTable.values(net, "model2", request(3, 0, 7, "match-a", 0)).cached());
        assertFalse(MulliganTable.values(net, "model", request(3, 0, 7, "match-b", 0)).cached());
        // the first request asked again (a same-seed rerun in this JVM): the table it computed, recorded as computed
        assertFalse(MulliganTable.values(net, "model", request(0, 0, 7, "match-a", 0)).cached());
        // a sideboarded 60 is another key
        DecisionRequest r = request(3, 0, 7, "match-a", 0);
        DecisionRequest boarded = r.toBuilder().setObservation(r.getObservation().toBuilder().setMatch(
            r.getObservation().getMatch().toBuilder().setPlayers(0, r.getObservation().getMatch().getPlayers(0).toBuilder()
                .setCurrentDeck(0, CardCount.newBuilder().setOracleId("land").setCount(23))
                .addCurrentDeck(CardCount.newBuilder().setOracleId("hate").setCount(1))))).build();
        assertFalse(MulliganTable.values(net, "model", boarded).cached());
    }

    @Test
    void theSameSeedGivesTheSameValues() {
        Evaluator net = new Lands();
        MulliganTable.Values a = MulliganTable.compute(net, request(0, 0, 7, "m", 0));
        MulliganTable.Values b = MulliganTable.compute(net, request(0, 0, 7, "m", 0));
        assertEquals(a, b);
        MulliganTable.Values c = MulliganTable.compute(net, request(0, 0, 8, "m", 0));
        assertNotEquals(a.v4(), c.v4(), "another seed deals other hands");
    }

    @Test
    void aLandless7MulligansAndAGood7Keeps() {
        PregameValue pv = new PregameValue(new Lands());
        DecisionResponse landless = pv.decide(request(0, 0, 7, "m", 0));
        assertTrue(!request(0, 0, 7, "m", 0).getCandidates(landless.getChosen(0)).getKeep(), "landless 7 kept");
        var mv = landless.getSteps(0).getDiagnostics().getMulligan();
        assertEquals(0, mv.getKeep(), 1e-6);
        assertTrue(mv.getV6() > 0.5 && !mv.getCached() && mv.getHands6() == MulliganTable.HANDS, mv.toString());
        assertEquals(TABLE, mv.getEvaluations());
        DecisionResponse good = new PregameValue(new Lands()).decide(request(3, 0, 11, "m", 0));
        assertTrue(request(3, 0, 11, "m", 0).getCandidates(good.getChosen(0)).getKeep(), "3-land 7 mulliganed");
        assertTrue(good.getSteps(0).getDiagnostics().getMulligan().getCached(), "the match's table reused");
        // four cards: kept whatever the hand
        DecisionResponse four = new PregameValue(new Lands()).decide(request(0, 3, 12, "m", 0));
        assertTrue(request(0, 3, 12, "m", 0).getCandidates(four.getChosen(0)).getKeep());
    }

    /** Exploration mulligans (2026-12-08 user decision, self-play only): from the decision seed, recorded, never at 4. */
    @Test
    void anExplorationMulliganIsDrawnFromTheSeedAndRecorded() {
        Evaluator net = new Lands();
        // off by default: a good 7 keeps, not explored
        var off = new PregameValue(net).decide(request(3, 0, 11, "x", 0));
        assertTrue(request(3, 0, 11, "x", 0).getCandidates(off.getChosen(0)).getKeep());
        assertFalse(off.getSteps(0).getDiagnostics().getMulligan().getExplored());
        System.setProperty("magicdosa.pregame.exploreMulligan", "0.10");
        try {
            int explored = 0;
            int n = 2000;
            for (long seed = 1; seed <= n; seed++) {
                DecisionRequest r = request(3, 0, seed, "x", 0);
                var resp = new PregameValue(net).decide(r);
                var mv = resp.getSteps(0).getDiagnostics().getMulligan();
                boolean keep = r.getCandidates(resp.getChosen(0)).getKeep();
                assertEquals(PregameValue.explore(r), mv.getExplored(), "drawn from the decision seed");
                assertEquals(!mv.getExplored(), keep, "a good 7 keeps unless explored: seed " + seed);
                explored += mv.getExplored() ? 1 : 0;
                // the same seed again: the same draw
                assertEquals(mv.getExplored(), new PregameValue(net).decide(r).getSteps(0).getDiagnostics()
                    .getMulligan().getExplored());
                // at four cards the seat keeps, never explored
                DecisionRequest four = request(3, 3, seed, "x", 0);
                var f = new PregameValue(net).decide(four);
                assertTrue(four.getCandidates(f.getChosen(0)).getKeep());
                assertFalse(f.getSteps(0).getDiagnostics().getMulligan().getExplored());
            }
            assertTrue(explored > 0.08 * n && explored < 0.12 * n, explored + " of " + n);
        } finally {
            System.clearProperty("magicdosa.pregame.exploreMulligan");
        }
    }
}
