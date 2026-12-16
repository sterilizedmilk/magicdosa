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
     * Worth a tenth per card the seat keeps after its mulligans (7 - m): V(6) .6, V(5) .5, V(4) .4. Every state it is
     * asked is the decision state after a mulligan: BOTTOM_CARDS, seven cards, m to pick.
     */
    private static final class Kept implements Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int m = r.getObservation().getPlayers(r.getSeat()).getMulligans();
            assertEquals(DecisionType.DECISION_TYPE_BOTTOM_CARDS, r.getType());
            assertEquals(7, r.getCandidatesCount(), "seven cards before the bottom ones");
            assertEquals(m, r.getConstraints().getMin());
            return new Evaluation(new float[candidates.size()], (7 - m) / 10.0);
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
        assertEquals(MulliganTable.HANDS, v.hands5());
        assertEquals(MulliganTable.HANDS, v.hands4());
        assertEquals(3L * MulliganTable.HANDS, v.evaluations(), "one evaluation per hand");
        assertEquals(0.6, v.mulligan(0), 1e-6);
        assertEquals(0.5, v.mulligan(1), 1e-6);
        assertEquals(0.4, v.mulligan(2), 1e-6);
        assertTrue(Double.isNaN(v.mulligan(3)), "at four cards the seat keeps");

        // seven cards dealt from a 24-land 60: most hold 2-4 lands
        MulliganTable.Values l = MulliganTable.compute(new Lands(), request(3, 0, 7, "m", 0));
        assertTrue(l.v6() > 0.5, l.toString());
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

    /** Handicap mulligans (2026-12-17): the seat takes the owed mulligans, also at four cards, recorded as explored. */
    @Test
    void aForcedMulliganIsTakenWhateverTheValuesAndRecordedAsExplored() {
        Evaluator net = new Lands();
        for (int forced = 0; forced <= 4; forced++) {
            for (int taken = 0; taken <= 3; taken++) {
                DecisionRequest r = request(3, taken, 5, "x", 0);
                PregameValue pv = new PregameValue(net);
                pv.forcedMulligans(forced);
                var resp = pv.decide(r);
                boolean keep = r.getCandidates(resp.getChosen(0)).getKeep();
                var mv = resp.getSteps(0).getDiagnostics().getMulligan();
                assertEquals(taken >= forced, keep, "forced " + forced + ", taken " + taken);
                assertEquals(taken < forced, mv.getExplored(), "a forced mulligan is recorded as explored");
                assertFalse(Double.isNaN(resp.getSteps(0).getDiagnostics().getValue()), "forced " + forced + ", taken " + taken);
            }
        }
    }

    /** The two cards' characteristics, as the shadow game's cards give them (PregameValue.cardsOf). */
    static final java.util.Map<String, magicdosa.protocol.v1.Characteristics> CARDS = java.util.Map.of(
        "land", magicdosa.protocol.v1.Characteristics.newBuilder().setName("Land").addTypes("Land").build(),
        "spell", magicdosa.protocol.v1.Characteristics.newBuilder().setName("Spell").addTypes("Instant").build());

    /** {@code r} with the real hand's library summary ({@code handLands} lands in hand) and its hand's characteristics. */
    static DecisionRequest withLibrary(DecisionRequest r, int handLands) {
        int lib = r.getObservation().getPlayers(0).getLibrarySize();
        DecisionRequest.Builder b = r.toBuilder();
        b.getObservationBuilder().getDerivedInputsBuilder().setMyLibrary(magicdosa.protocol.v1.LibrarySummary.newBuilder()
            .setCards(lib).setLands(24 - handLands).setNonlands(lib - 24 + handLands).setLandNext((24f - handLands) / lib));
        for (int i = 0; i < b.getObservation().getObjectsCount(); i++) {
            GameObject g = b.getObservation().getObjects(i);
            if (g.getZone() == Zone.ZONE_HAND) {
                b.getObservationBuilder().setObjects(i, g.toBuilder().setCharacteristics(CARDS.get(g.getOracleId())));
            }
        }
        return b.build();
    }

    /**
     * 2026-12-13 (mulligan calibration review): every state the table values shows the dealt cards' own characteristics
     * and the dealt position's own library summary. Before, a dealt card kept the characteristics of the real hand card
     * in its slot and every dealt position the real hand's library summary (here: 2 lands in hand, 22 in the library).
     */
    @Test
    void dealtStatesCarryTheirOwnCardsAndLibrary() {
        DecisionRequest r = withLibrary(request(2, 0, 7, "m", 0), 2);
        assertEquals(r.getObservation(), PregameValue.library(r.getObservation(), 0, CARDS), "the real summary agrees");
        java.util.concurrent.atomic.AtomicInteger states = new java.util.concurrent.atomic.AtomicInteger();
        java.util.Set<Integer> landCounts = java.util.concurrent.ConcurrentHashMap.newKeySet();
        Evaluator check = new Evaluator() {
            @Override
            public Evaluation evaluate(DecisionRequest q, List<Integer> candidates, List<Integer> chosen) {
                assertEquals(DecisionType.DECISION_TYPE_BOTTOM_CARDS, q.getType());
                int lands = 0;
                for (GameObject g : q.getObservation().getObjectsList()) {
                    if (g.getZone() == Zone.ZONE_HAND) {
                        assertEquals(CARDS.get(g.getOracleId()), g.getCharacteristics(), "a dealt card's own characteristics");
                        lands += "land".equals(g.getOracleId()) ? 1 : 0;
                    } else if (g.getOwnerSeat() == 0) {
                        assertFalse(g.hasCharacteristics(), "a hidden library card shows nothing");
                    }
                }
                var lib = q.getObservation().getDerivedInputs().getMyLibrary();
                assertEquals(53, lib.getCards());
                assertEquals(24 - lands, lib.getLands());
                assertEquals((24f - lands) / 53, lib.getLandNext(), 1e-6);
                states.incrementAndGet();
                landCounts.add(lands);
                return new Evaluation(new float[candidates.size()], 0.5);
            }

            @Override
            public void close() {
            }
        };
        MulliganTable.compute(new PregameValue(check, CARDS), r);
        assertEquals(3 * MulliganTable.HANDS, states.get());
        assertTrue(landCounts.size() > 4, "dealt hands differ from the real one: " + landCounts);
        // a bottomed position (the BOTTOM_CARDS answer's keep value): the bottom card is in the library, known, out of
        // the next draw's odds
        Observation dealt = PregameValue.deal(r.getObservation(), 0, new java.util.SplittableRandom(3), 1, CARDS);
        int lands = (int) dealt.getObjectsList().stream()
            .filter(g -> g.getZone() == Zone.ZONE_HAND && "land".equals(g.getOracleId())).count();
        List<Long> hand = PregameValue.handIds(dealt, 0);
        boolean land = "land".equals(dealt.getObjectsList().stream().filter(g -> g.getId() == hand.get(0)).findFirst()
            .orElseThrow().getOracleId());
        var lib = PregameValue.bottomed(dealt, 0, List.of(hand.get(0)), CARDS).getDerivedInputs().getMyLibrary();
        assertEquals(54, lib.getCards());
        assertEquals(24 - lands + (land ? 1 : 0), lib.getLands());
        assertEquals((24f - lands) / 53, lib.getLandNext(), 1e-6, "the bottom card is out of the odds");
    }
}
