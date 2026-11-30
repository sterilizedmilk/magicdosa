package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaWaste.Burn;
import magicdosa.agent.tools.ManaWaste.Face;
import magicdosa.agent.tools.ManaWaste.Tally;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CastSpell;
import magicdosa.protocol.v1.CastSpellCandidate;
import magicdosa.protocol.v1.ColorSetMana;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ManaAdded;
import magicdosa.protocol.v1.ManaPoolEmptied;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.PotentialCast;
import magicdosa.protocol.v1.SearchAlgorithm;
import magicdosa.protocol.v1.SearchRun;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.StepCandidate;
import magicdosa.protocol.v1.TurnStartSnapshot;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManaWasteTest {
    /** Faces by oracle id: "land", "bolt" (R instant), "counter" (U instant), "shock" (1R sorcery), "flash" (2U flash). */
    private static final Map<String, Face> FACES = Map.of(
        "land", new Face("Basic Land Mountain", "no cost", false),
        "bolt", new Face("Instant", "R", false),
        "counter", new Face("Instant", "U", false),
        "shock", new Face("Sorcery", "1 R", false),
        "flash", new Face("Creature Faerie", "2 U", true));
    private static final BehaviorMetrics.Types CARDS = new BehaviorMetrics.Types() {
        @Override
        public boolean isCreature(GameObject o) {
            return false;
        }

        @Override
        public String name(String oracleId) {
            return FACES.containsKey(oracleId) ? oracleId : null;
        }

        @Override
        public Face face(String oracleId, int face) {
            return FACES.get(oracleId);
        }
    };

    /**
     * The 11-30 directive's validation cases, from gate1-search-vs-net g0-0-g1 (turns 7-14, P1's records): a Mountain
     * tapped in the upkeep (D44 -> D45 pass) and in the draw step (D60 -> D61 pass) burns {R}; tapped and then spent at
     * once on a cast (D55 -> D56 Unholy Heat, D66 -> D67 Lightning Bolt) does not.
     */
    @Test
    void sampleLogCases() throws Exception {
        Path log = Path.of(getClass().getResource("mana-burn-g0-0-g1-turns7-14.pb.gz").toURI());
        List<LogRecord> records = LogText.read(log);
        LogHeader h = records.get(0).getHeader();
        GameOver over = records.stream().filter(LogRecord::hasGameOver).findFirst().orElseThrow().getGameOver();
        List<Burn> burns = new ArrayList<>();
        Tally t = ManaWaste.seat(records, h, over, 1, CARDS, burns);
        assertEquals(List.of(45L, 61L), burns.stream().map(Burn::decisionId).toList());
        assertEquals(List.of(Step.STEP_UPKEEP, Step.STEP_DRAW), burns.stream().map(Burn::step).toList());
        assertEquals(List.of(7, 11), burns.stream().map(Burn::turn).toList());
        assertEquals(List.of("1R", "1R"), burns.stream().map(Burn::mana).toList());
        // D45: Unholy Heat castable (cast candidate) and nothing cast later in turn 7 -> harmful;
        // D61: Lightning Bolt castable, nothing cast later in turn 11 -> harmful
        assertEquals(List.of(true, true), burns.stream().map(Burn::harmfulStrict).toList());
        // the tapping decisions D44 and D60 (protocol 15: no candidate_stats, so no Q)
        assertEquals(List.of(44L, 60L), burns.stream().map(b -> b.taps().get(0).decisionId()).toList());
        assertNull(burns.get(0).taps().get(0).qGap());
        assertTrue(burns.get(0).sources().endsWith("#198"));        // Mountain#198
        assertEquals(2, t.burned);
        assertEquals(2, t.burnedByColor[ManaWaste.COLORS.indexOf('R')]);
        assertEquals(0, t.screwKnownGames);                          // protocol 15: ⑦ not measurable
    }

    // --- synthetic games --------------------------------------------------------------------------------------------

    private static LogRecord event(int turn, Step step, Event.Builder e) {
        return LogRecord.newBuilder().setEvent(e.setViewerSeat(0).setTurn(turn).setStep(step)).build();
    }

    private static PoolMana pool(String color, int amount, boolean persists) {
        return PoolMana.newBuilder().setColor(color).setAmount(amount).setSourceId(50).setPersists(persists).build();
    }

    private static GameObject obj(long id, Zone zone, String oracle, boolean tapped) {
        return GameObject.newBuilder().setId(id).setZone(zone).setControllerSeat(0).setOwnerSeat(0).setOracleId(oracle)
            .setFace(1).setTapped(tapped).build();
    }

    private static LogRecord snapshot(int turn, int active, GameObject... objects) {
        return LogRecord.newBuilder().setSnapshot(TurnStartSnapshot.newBuilder().setSeat(0).setObservation(
            Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(turn).setActiveSeat(active))
                .addAllObjects(List.of(objects)))).build();
    }

    private static long nextId = 1;

    private static LogRecord priority(int turn, int active, boolean potential) {
        Observation.Builder o = Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(turn).setActiveSeat(active)
            .setStep(Step.STEP_MAIN1));
        if (potential) {
            o.addPotentialCasts(PotentialCast.newBuilder().setSourceId(9));
        }
        return LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder().setRequest(DecisionRequest.newBuilder()
            .setDecisionId(nextId++).setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY).setObservation(o)
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance())))).build();
    }

    private static LogHeader header(int protocol) {
        return LogHeader.newBuilder().setProtocolVersion(protocol).setGameId("g").addAgentSeats(0)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("A"))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("B")).build();
    }

    /** A ManaPoolEmptied (should the adapter emit one) burns what the tracked pool held, persisting mana excepted. */
    @Test
    void poolEmptiedBurnsTrackedPool() {
        List<LogRecord> r = List.of(
            event(1, Step.STEP_MAIN1, Event.newBuilder().setManaAdded(ManaAdded.newBuilder().setSeat(0)
                .addMana(pool("G", 2, false)).addMana(pool("C", 1, true)))),
            event(1, Step.STEP_MAIN1, Event.newBuilder().setManaPoolEmptied(ManaPoolEmptied.newBuilder().setSeat(0))),
            event(1, Step.STEP_MAIN1, Event.newBuilder().setManaPoolEmptied(ManaPoolEmptied.newBuilder().setSeat(1))));
        List<Burn> burns = new ArrayList<>();
        Tally t = ManaWaste.seat(r, header(17), GameOver.newBuilder().setTurns(1).build(), 0, CARDS, burns);
        assertEquals(2, t.burned);
        assertEquals("2G", burns.get(0).mana());
    }

    /** A step-end ManaSpent after the last pass burns; one in the same step after a pass (a resolution payment) does not. */
    @Test
    void stepEndSpendBurnsOnlyWhenTheStepEnds() {
        Event.Builder spend = Event.newBuilder().setManaSpent(magicdosa.protocol.v1.ManaSpent.newBuilder().setSeat(0)
            .addMana(pool("U", 1, false)));
        Event.Builder pass = Event.newBuilder().setPassPriority(PassPriority.newBuilder().setSeat(0));
        Event.Builder add = Event.newBuilder().setManaAdded(ManaAdded.newBuilder().setSeat(0).addMana(pool("U", 1, false)));
        List<LogRecord> r = List.of(
            event(1, Step.STEP_UPKEEP, add), event(1, Step.STEP_UPKEEP, pass), event(1, Step.STEP_UPKEEP, spend),
            event(1, Step.STEP_UPKEEP, pass),                       // same step continues: not a burn
            event(1, Step.STEP_UPKEEP, add), event(1, Step.STEP_UPKEEP, pass), event(1, Step.STEP_UPKEEP, spend),
            event(1, Step.STEP_DRAW, pass));                        // next step: a burn
        List<Burn> burns = new ArrayList<>();
        Tally t = ManaWaste.seat(r, header(17), GameOver.newBuilder().setTurns(1).build(), 0, CARDS, burns);
        assertEquals(1, t.burned);
        assertEquals(1, t.burnedByColor[ManaWaste.COLORS.indexOf('U')]);
        assertEquals(2, t.produced);            // burn rate 1/2
        assertEquals(1, t.burnedByTurn[0]);     // turn 1: bucket 1-4
    }

    /** Harmful needs a castable spell at the pass and no cast later that turn. */
    @Test
    void harmfulRule() {
        Event.Builder spend = Event.newBuilder().setManaSpent(magicdosa.protocol.v1.ManaSpent.newBuilder().setSeat(0)
            .addMana(pool("R", 1, false)));
        Event.Builder pass = Event.newBuilder().setPassPriority(PassPriority.newBuilder().setSeat(0));
        Event.Builder add = Event.newBuilder().setManaAdded(ManaAdded.newBuilder().setSeat(0).addMana(pool("R", 1, false)));
        Event.Builder cast = Event.newBuilder().setCastSpell(CastSpell.newBuilder().setSeat(0).setCardId(2));
        List<LogRecord> r = List.of(
            priority(1, 0, true), event(1, Step.STEP_UPKEEP, add), event(1, Step.STEP_UPKEEP, pass),
            event(1, Step.STEP_UPKEEP, spend), event(1, Step.STEP_DRAW, pass),
            event(1, Step.STEP_MAIN1, cast),                                        // cast later: harmless
            priority(3, 0, true), event(3, Step.STEP_UPKEEP, add), event(3, Step.STEP_UPKEEP, pass),
            event(3, Step.STEP_UPKEEP, spend), event(3, Step.STEP_DRAW, pass),     // nothing cast: harmful (broad)
            priority(5, 0, false), event(5, Step.STEP_UPKEEP, add), event(5, Step.STEP_UPKEEP, pass),
            event(5, Step.STEP_UPKEEP, spend), event(5, Step.STEP_DRAW, pass));    // nothing castable: harmless
        List<Burn> burns = new ArrayList<>();
        Tally t = ManaWaste.seat(r, header(17), GameOver.newBuilder().setTurns(5).build(), 0, CARDS, burns);
        assertEquals(List.of(false, true, false), burns.stream().map(Burn::harmful).toList());
        assertEquals(List.of(false, false, false), burns.stream().map(Burn::harmfulStrict).toList()); // potential casts only
        assertEquals(1, t.harmful);
        assertEquals(1, t.harmfulEvents);
        assertEquals(3, t.burnEvents);
    }

    /** The Q gap at a tapping decision: Q(chosen mana ability) - Q(pass), from candidate_stats. */
    @Test
    void tapQGap() {
        DecisionRequest q = DecisionRequest.newBuilder().setDecisionId(7).setType(DecisionType.DECISION_TYPE_PRIORITY)
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()))
            .addCandidates(Candidate.newBuilder().setActivateAbility(magicdosa.protocol.v1.ActivateAbilityCandidate
                .newBuilder().setSourceId(50).setManaAbility(true))).build();
        DecisionStep st = DecisionStep.newBuilder().setChosen(1)
            .addCandidates(StepCandidate.newBuilder().setIndex(0)).addCandidates(StepCandidate.newBuilder().setIndex(1))
            .addCandidateStats(magicdosa.protocol.v1.CandidateStats.newBuilder().setVisits(10).setMeanValue(0.50f))
            .addCandidateStats(magicdosa.protocol.v1.CandidateStats.newBuilder().setVisits(14).setMeanValue(0.53f)).build();
        DecisionRecord d = DecisionRecord.newBuilder().setRequest(q).setResponse(DecisionResponse.newBuilder().addSteps(st)).build();
        ManaWaste.Tap tp = ManaWaste.tap(d, java.util.Set.of(50L));
        assertEquals(0.03, tp.qGap(), 1e-6);
        assertEquals(14, tp.visitsChosen());
        assertEquals(10, tp.visitsPass());
        assertNull(ManaWaste.tap(d, java.util.Set.of(51L)));   // another source's mana was lost
    }

    /** ⑥ by lands: burns and production fall in the bucket of the seat's lands at the turn's start. */
    @Test
    void burnsByLandCount() {
        Event.Builder spend = Event.newBuilder().setManaSpent(magicdosa.protocol.v1.ManaSpent.newBuilder().setSeat(0)
            .addMana(pool("R", 1, false)));
        Event.Builder pass = Event.newBuilder().setPassPriority(PassPriority.newBuilder().setSeat(0));
        Event.Builder add = Event.newBuilder().setManaAdded(ManaAdded.newBuilder().setSeat(0).addMana(pool("R", 1, false)));
        List<LogRecord> r = List.of(
            snapshot(1, 0, obj(1, Zone.ZONE_BATTLEFIELD, "land", false)),
            snapshot(2, 1, obj(1, Zone.ZONE_BATTLEFIELD, "land", false), obj(2, Zone.ZONE_BATTLEFIELD, "land", false),
                obj(3, Zone.ZONE_BATTLEFIELD, "land", false), obj(4, Zone.ZONE_HAND, "land", false)),
            event(2, Step.STEP_UPKEEP, add), event(2, Step.STEP_UPKEEP, pass), event(2, Step.STEP_UPKEEP, spend),
            event(2, Step.STEP_DRAW, pass));
        Tally t = ManaWaste.seat(r, header(17), GameOver.newBuilder().setTurns(2).build(), 0, CARDS, new ArrayList<>());
        assertEquals(1, t.turnsByLands[0]);     // turn 1: one land
        assertEquals(1, t.turnsByLands[1]);     // turn 2: three lands (the one in hand not counted)
        assertEquals(1, t.burnedByLands[1]);
        assertEquals(1, t.producedByLands[1]);
        assertEquals("2-3", ManaWaste.bucketName(ManaWaste.LAND_BUCKETS, 1));
        assertEquals("6+", ManaWaste.bucketName(ManaWaste.LAND_BUCKETS, 3));
        assertEquals(4, ManaWaste.bucket(ManaWaste.TURN_BUCKETS, 30));
    }

    /** ⑧: own turns with a castable spell offered, judged at the next turn-start snapshot. */
    @Test
    void manaLeftSplit() {
        List<LogRecord> r = new ArrayList<>();
        // turn 1: castable offered, an untapped land and an instant left, cast on turn 2 -> (a)
        r.add(priority(1, 0, true));
        r.add(snapshot(2, 1, obj(1, Zone.ZONE_BATTLEFIELD, "land", false), obj(2, Zone.ZONE_HAND, "bolt", false)));
        r.add(event(2, Step.STEP_END, Event.newBuilder().setCastSpell(CastSpell.newBuilder().setSeat(0).setCardId(2))));
        // turn 3: the same, nothing cast on turn 4 -> (b)
        r.add(priority(3, 0, true));
        r.add(snapshot(4, 1, obj(1, Zone.ZONE_BATTLEFIELD, "land", false), obj(3, Zone.ZONE_HAND, "flash", false)));
        // turn 5: no instant-speed spell in hand -> (c); two lands untapped, one tapped
        r.add(priority(5, 0, true));
        r.add(snapshot(6, 1, obj(1, Zone.ZONE_BATTLEFIELD, "land", false), obj(4, Zone.ZONE_BATTLEFIELD, "land", false),
            obj(5, Zone.ZONE_BATTLEFIELD, "land", true), obj(6, Zone.ZONE_HAND, "shock", false)));
        // turn 7: every land tapped -> counted, no part
        r.add(priority(7, 0, true));
        r.add(snapshot(8, 1, obj(1, Zone.ZONE_BATTLEFIELD, "land", true)));
        // turn 9: nothing castable offered -> not counted
        r.add(priority(9, 0, false));
        r.add(snapshot(10, 1, obj(1, Zone.ZONE_BATTLEFIELD, "land", false)));
        // turn 11: the game's last turn -> not counted
        r.add(priority(11, 0, true));
        Tally t = ManaWaste.seat(r, header(17), GameOver.newBuilder().setTurns(11).build(), 0, CARDS, new ArrayList<>());
        assertEquals(4, t.leftTurns);
        assertEquals(1, t.leftHeld);
        assertEquals(1, t.leftUnused);
        assertEquals(1, t.leftNoInstant);
        assertEquals(4, t.leftLands);
        assertEquals("50.0% (b 25.0%, c 25.0%, a 25.0% of 4 turns; 1.00 lands)", ManaWaste.leftCell(t));
    }

    // --- ⑦ colour screw -----------------------------------------------------------------------------------------------

    @Test
    void costsAndHall() {
        assertEquals(2, ManaWaste.cost("1 R").manaValue());
        assertEquals(2, ManaWaste.cost("X U U").manaValue());
        assertNull(ManaWaste.cost("no cost"));
        assertNull(ManaWaste.cost("1 GW GW"));   // hybrid: not judged
        assertNull(ManaWaste.cost("RP"));        // Phyrexian: not judged
        assertNull(ManaWaste.cost("3"));         // colourless: never a colour screw
        AvailableMana twoRed = redOnly(2);
        assertTrue(ManaWaste.makeable(Map.of('R', 2), twoRed));
        assertFalse(ManaWaste.makeable(Map.of('U', 1), twoRed));
        assertFalse(ManaWaste.makeable(Map.of('R', 3), twoRed));
    }

    /** Two Mountains: an uncastable {U} instant is a colour screw; a {1}{R} sorcery outside the main phase is not judged. */
    @Test
    void colourScrewNeedsTimingTotalAndColours() {
        AvailableMana twoRed = redOnly(2);
        assertTrue(ManaWaste.colourScrewed(request(Step.STEP_UPKEEP, "counter"), twoRed, 0, CARDS));
        assertFalse(ManaWaste.colourScrewed(request(Step.STEP_UPKEEP, "shock"), twoRed, 0, CARDS));
        assertFalse(ManaWaste.colourScrewed(request(Step.STEP_MAIN1, "shock"), twoRed, 0, CARDS));   // colours fit
        assertFalse(ManaWaste.colourScrewed(request(Step.STEP_MAIN1, "flash"), twoRed, 0, CARDS));   // total too small
        DecisionRequest offered = request(Step.STEP_UPKEEP, "counter").toBuilder().addCandidates(Candidate.newBuilder()
            .setCastSpell(CastSpellCandidate.newBuilder().setCardId(7))).build();
        assertFalse(ManaWaste.colourScrewed(offered, twoRed, 0, CARDS));                             // castable
    }

    private static AvailableMana redOnly(int n) {
        AvailableMana.Builder a = AvailableMana.newBuilder().setTotal(n);
        String wubrg = "WUBRG";
        for (int mask = 1; mask < 32; mask++) {
            StringBuilder k = new StringBuilder();
            for (int b = 0; b < 5; b++) {
                if ((mask & (1 << b)) != 0) {
                    k.append(wubrg.charAt(b));
                }
            }
            if (k.indexOf("R") >= 0) {
                a.addColorSets(ColorSetMana.newBuilder().setColors(k.toString()).setAmount(n));
            }
        }
        return a.build();
    }

    private static DecisionRequest request(Step step, String handCard) {
        return DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY)
            .setObservation(Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(1).setActiveSeat(0).setStep(step))
                .addObjects(obj(7, Zone.ZONE_HAND, handCard, false))).build();
    }

    /** ⑦ counts priority decisions with available_mana in protocol 25+ logs. */
    @Test
    void colourScrewShareFromLog() {
        LogRecord d = LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
            .setRequest(request(Step.STEP_UPKEEP, "counter").toBuilder().setDecisionId(1))
            .setResponse(DecisionResponse.newBuilder().setAvailableMana(redOnly(2)))).build();
        LogRecord d2 = LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
            .setRequest(request(Step.STEP_UPKEEP, "bolt").toBuilder().setDecisionId(2))
            .setResponse(DecisionResponse.newBuilder().setAvailableMana(redOnly(2)))).build();
        GameOver over = GameOver.newBuilder().setTurns(1).build();
        Tally t = ManaWaste.seat(List.of(d, d2), header(25), over, 0, CARDS, new ArrayList<>());
        assertEquals("50.0% (1/2)", ManaWaste.screwCell(t, 1));
        Tally old = ManaWaste.seat(List.of(d, d2), header(24), over, 0, CARDS, new ArrayList<>());
        assertEquals("n/a (protocol < 25)", ManaWaste.screwCell(old, 1));
    }

    @Test
    void burnedCellAndCases() {
        Tally t = new Tally();
        t.burned = 6;
        t.burnedByColor[ManaWaste.COLORS.indexOf('R')] = 4;
        t.burnedByColor[ManaWaste.COLORS.indexOf('U')] = 2;
        assertEquals("0.100 (3.00/game; U 1.00 R 2.00)", ManaWaste.burnedCell(t, 2, 60));
        List<Burn> burns = List.of(new Burn("g", 0, 4, 2, Step.STEP_UPKEEP, 1, "1R", "Mountain#5", "", 0, false, false, List.of()),
            new Burn("g", 0, 9, 3, Step.STEP_END, 2, "2U", "Island#6", "bolt", 1, true, false, List.of()),
            new Burn("g", 0, 8, 3, Step.STEP_MAIN1, 1, "1R", "Mountain#5", "bolt", 2, true, true, List.of()));
        List<String> rows = ManaWaste.cases(burns, 2);
        assertEquals(4, rows.size());
        assertTrue(rows.get(2).startsWith("| 1 | g | P0 | D9 | 3 | end | 2U |"));
        assertTrue(rows.get(3).startsWith("| 2 | g | P0 | D8 |"));
    }

    /** The one-step value-greedy policy: UCB1 with one simulation per candidate. */
    @Test
    void valueGreedySteps() {
        DecisionStep.Builder st = DecisionStep.newBuilder().addCandidates(StepCandidate.getDefaultInstance())
            .addCandidates(StepCandidate.getDefaultInstance());
        assertTrue(BehaviorMetrics.oneSimulationPerCandidate(st.setMethod(Method.newBuilder()
            .setRan(SearchRun.newBuilder().setBudget(2).setAlgorithm(SearchAlgorithm.SEARCH_ALGORITHM_UCB1))).build(), 2));
        // a later step of a multi-pick: fewer step candidates, the budget follows the request's
        assertTrue(BehaviorMetrics.oneSimulationPerCandidate(st.setMethod(Method.newBuilder()
            .setRan(SearchRun.newBuilder().setBudget(4))).build(), 4));
        assertFalse(BehaviorMetrics.oneSimulationPerCandidate(st.setMethod(Method.newBuilder()
            .setRan(SearchRun.newBuilder().setBudget(24))).build(), 2));
        assertFalse(BehaviorMetrics.oneSimulationPerCandidate(st.setMethod(Method.newBuilder()
            .setRan(SearchRun.newBuilder().setBudget(2).setAlgorithm(SearchAlgorithm.SEARCH_ALGORITHM_GUMBEL))).build(), 2));
    }
}
