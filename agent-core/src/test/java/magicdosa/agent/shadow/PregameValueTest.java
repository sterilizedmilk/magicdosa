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
import magicdosa.protocol.v1.SearchSkipReason;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pregame decisions by the value network (2026-11-29 directive item 4), with a network that only counts lands. */
class PregameValueTest {

    /** P(win) = lands in the seat's hand / 7, plus 0.05 when the seat starts; the seat asked is seat 0. */
    private static final class LandCounter implements Evaluator {
        /** Calls, from the mulligan table's threads too. */
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            calls.incrementAndGet();
            // every start position is valued alike; the mulligan table values the states after a mulligan (BOTTOM_CARDS)
            assertTrue(r.getType() == DecisionType.DECISION_TYPE_MULLIGAN || r.getType() == DecisionType.DECISION_TYPE_BOTTOM_CARDS);
            int lands = 0;
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getOwnerSeat() == 0 && g.getZone() == Zone.ZONE_HAND && g.getOracleId().equals("land")) {
                    lands++;
                }
            }
            boolean starts = r.getObservation().getMatch().hasStartingSeat() && r.getObservation().getMatch().getStartingSeat() == 0;
            return new Evaluation(new float[candidates.size()], Math.min(1, lands / 7.0 + (starts ? 0.05 : 0)));
        }

        @Override
        public void close() {
        }
    }

    /** Seat 0's hand (oracle IDs, hand first) and 53 hidden library cards; its 60: 24 lands, 36 spells. */
    private static Observation observation(int mulligans, String... hand) {
        Observation.Builder o = Observation.newBuilder();
        long id = 1;
        for (String c : hand) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(Zone.ZONE_HAND).setOwnerSeat(0).setOracleId(c).setFace(1));
        }
        for (int i = hand.length; i < 60; i++) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(Zone.ZONE_LIBRARY).setOwnerSeat(0));
        }
        for (int i = 0; i < 60; i++) {
            o.addObjects(GameObject.newBuilder().setId(id++).setZone(i < 7 ? Zone.ZONE_HAND : Zone.ZONE_LIBRARY).setOwnerSeat(1));
        }
        o.addPlayers(PlayerState.newBuilder().setSeat(0).setHandSize(hand.length).setLibrarySize(60 - hand.length)
            .setMulligans(mulligans));
        o.addPlayers(PlayerState.newBuilder().setSeat(1).setHandSize(7).setLibrarySize(53));
        o.setMatch(MatchContext.newBuilder()
            .addPlayers(MatchPlayer.newBuilder().setSeat(0)
                .addCurrentDeck(CardCount.newBuilder().setOracleId("land").setCount(24))
                .addCurrentDeck(CardCount.newBuilder().setOracleId("spell").setCount(36)))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1)));
        return o.build();
    }

    private static DecisionRequest mulligan(Observation o, long seed) {
        return DecisionRequest.newBuilder().setSeat(0).setDecisionId(5).setSeed(seed).setType(DecisionType.DECISION_TYPE_MULLIGAN)
            .addCandidates(Candidate.newBuilder().setKeep(true)).addCandidates(Candidate.newBuilder().setKeep(false))
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1)).setObservation(o).build();
    }

    @Test
    void theBottomCardsAreTheOnesWhoseLossCostsLeast() {
        Observation o = observation(2, "land", "spell", "land", "spell", "spell", "land", "spell");
        DecisionRequest.Builder r = DecisionRequest.newBuilder().setSeat(0).setDecisionId(6).setSeed(1)
            .setType(DecisionType.DECISION_TYPE_BOTTOM_CARDS)
            .setConstraints(SelectionConstraints.newBuilder().setMin(2).setMax(2).setOrdered(true)).setObservation(o);
        for (long id = 1; id <= 7; id++) {
            r.addCandidates(Candidate.newBuilder().setCardId(id));
        }
        LandCounter net = new LandCounter();
        DecisionResponse resp = new PregameValue(net).decide(r.build());
        assertEquals(21, net.calls.get(), "every combination of 2 out of 7");
        assertEquals(2, resp.getChosenCount());
        for (int i : resp.getChosenList()) {
            assertEquals("spell", o.getObjects(i).getOracleId(), "a spell goes to the bottom: " + resp.getChosenList());
        }
        assertEquals(2, resp.getStepsCount(), "one step per card");
        assertEquals(SearchSkipReason.SEARCH_SKIP_REASON_VALUE_NETWORK, resp.getSteps(0).getMethod().getSkipped());
        assertEquals(magicdosa.protocol.v1.Prior.PRIOR_UNIFORM, resp.getSteps(0).getMethod().getPrior());
        assertEquals(magicdosa.protocol.v1.Decider.DECIDER_MODEL, resp.getSteps(1).getDecider());
        assertEquals(6, resp.getSteps(1).getCandidatesCount(), "the second step's candidates: the rest");
        assertEquals(3 / 7.0, resp.getSteps(0).getDiagnostics().getValue(), 1e-6);
    }

    /** Evaluations of a seat's mulligan table (MulliganTable): one per hand of V(6), V(5), V(4). */
    private static final long TABLE = 3L * MulliganTable.HANDS;

    @Test
    void aHandWithoutLandsIsMulliganedAndAGoodOneKept() {
        MulliganTable.clear();
        LandCounter net = new LandCounter();
        PregameValue pv = new PregameValue(net);
        DecisionResponse bad = pv.decide(mulligan(observation(0, "spell", "spell", "spell", "spell", "spell", "spell", "spell"), 3));
        assertEquals(1, bad.getChosen(0), "mulligan");
        assertEquals(1 + TABLE, net.calls.get(), "keep, and the seat's mulligan table (2026-12-07)");
        DecisionResponse good = pv.decide(mulligan(observation(0, "land", "land", "land", "land", "spell", "spell", "spell"), 3));
        assertEquals(1 + TABLE + 1, net.calls.get(), "the table is reused");
        assertEquals(0, good.getChosen(0), "keep");
        // the same request gives the same answer (from the match's table, now marked as reused)
        assertEquals(bad.getChosenList(), pv.decide(mulligan(observation(0, "spell", "spell", "spell", "spell", "spell", "spell",
            "spell"), 3)).getChosenList(), "the same request gives the same answer");
        assertTrue(pv.counts.containsKey("pregame value: mulligan 0 -> mulligan"), pv.counts.toString());
    }

    /** Forge bottoms right after a mulligan: a 6-card hand after one mulligan is kept as it is, not bottomed again. */
    @Test
    void aReducedHandIsValuedAsItIs() {
        MulliganTable.clear();
        LandCounter net = new LandCounter();
        DecisionResponse r = new PregameValue(net).decide(
            mulligan(observation(1, "land", "land", "land", "land", "spell", "spell"), 4));
        assertEquals(1 + TABLE, net.calls.get(), "keep once (not bottomed again), and the table");
        assertEquals(0, r.getChosen(0), "4 lands of 6 kept: " + r.getSteps(0).getDiagnostics());
    }

    @Test
    void playOrDrawComparesTheTwoStarts() {
        // before the game start: every card in a library
        Observation.Builder o = observation(0).toBuilder();
        for (int i = 0; i < o.getObjectsCount(); i++) {
            o.setObjects(i, o.getObjects(i).toBuilder().setZone(Zone.ZONE_LIBRARY));
        }
        DecisionRequest r = DecisionRequest.newBuilder().setSeat(0).setDecisionId(1).setSeed(9)
            .setType(DecisionType.DECISION_TYPE_PLAY_OR_DRAW)
            .addCandidates(Candidate.newBuilder().setPlay(true)).addCandidates(Candidate.newBuilder().setPlay(false))
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1)).setObservation(o).build();
        LandCounter net = new LandCounter();
        DecisionResponse resp = new PregameValue(net).decide(r);
        assertEquals(0, resp.getChosen(0), "play: starting is worth 0.05 more on the same dealt hands");
        assertEquals(2 * PregameValue.SAMPLES, net.calls.get());
        Observation dealt = PregameValue.dealBoth(o.build(), 0, new java.util.SplittableRandom(1));
        assertEquals(7, PregameValue.handIds(dealt, 0).size());
        assertEquals(7, PregameValue.handIds(dealt, 1).size());
        assertEquals(7, dealt.getPlayers(0).getHandSize());
        assertEquals(53, dealt.getPlayers(1).getLibrarySize());
    }

    /**
     * The shard row of a pregame decision is the input its recorded keep value was read from (2026-12-13 mulligan
     * calibration review, defect F): the shadow fills the request with derived fields (CombatFeatures.attach) before
     * PregameValue values it, and the shards encode the logged engine request plus the fields its answer recorded
     * (CombatFeatures.asEncoded). Before the fix the pregame answer recorded none, so the rows lacked them.
     */
    @Test
    void theShardRowIsTheInputTheKeepValueWasReadFrom() {
        MulliganTable.clear();
        Evaluator net = new Evaluator() {
            @Override
            public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
                int lands = 0;
                for (GameObject g : r.getObservation().getObjectsList()) {
                    if (g.getOwnerSeat() == 0 && g.getZone() == Zone.ZONE_HAND && g.getOracleId().equals("land")) {
                        lands++;
                    }
                }
                Observation o = r.getObservation();
                return new Evaluation(new float[candidates.size()], lands / 14.0 + (o.hasDerivedInputs() ? 0.3 : 0)
                    + (o.hasAvailableMana() ? 0.1 : 0) + (o.hasOpponentAvailableMana() ? 0.05 : 0));
            }

            @Override
            public void close() {
            }
        };
        DecisionRequest engine = mulligan(observation(0, "land", "land", "spell", "spell", "spell", "spell", "spell"), 3);
        DecisionRequest.Builder b = engine.toBuilder();
        b.getObservationBuilder()
            .setDerivedInputs(magicdosa.protocol.v1.DerivedInputs.newBuilder().setMyLibrary(
                magicdosa.protocol.v1.LibrarySummary.newBuilder().setCards(53).setLands(22).setNonlands(31).setLandNext(22f / 53)))
            .setAvailableMana(magicdosa.protocol.v1.AvailableMana.newBuilder().setTotal(0))
            .setOpponentAvailableMana(magicdosa.protocol.v1.AvailableMana.newBuilder().setTotal(0));
        DecisionRequest attached = b.build();

        DecisionResponse resp = new PregameValue(net).answer(attached);
        DecisionRequest row = magicdosa.agent.search.CombatFeatures.asEncoded(engine, resp);
        assertEquals(attached, row, "the shard row is the request PregameValue valued");
        double keep = resp.getSteps(0).getDiagnostics().getMulligan().getKeep();
        assertEquals(keep, net.evaluate(row).value(), 1e-6, "the recorded keep value is the shard row's value");

        // the old path (the answer without the record) left the derived fields out of the row
        DecisionRequest old = magicdosa.agent.search.CombatFeatures.asEncoded(engine, new PregameValue(net).decide(attached));
        assertEquals(engine, old);
        assertTrue(Math.abs(keep - net.evaluate(old).value()) > 0.4, "without the record the row's value differs");
    }
}
