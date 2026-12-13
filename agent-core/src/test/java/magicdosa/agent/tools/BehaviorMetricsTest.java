package magicdosa.agent.tools;

import magicdosa.agent.tools.BehaviorMetrics.SeatResult;
import magicdosa.agent.tools.BehaviorMetrics.Tally;
import magicdosa.protocol.v1.ActivateAbilityCandidate;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CardFaceKey;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.KillCheckOutcome;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.PlayLand;
import magicdosa.protocol.v1.PlayLandCandidate;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.SearchRun;
import magicdosa.protocol.v1.SearchSkipReason;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BehaviorMetricsTest {
    private static final BehaviorMetrics.Types TYPES = o -> o.getCharacteristics().getTypesList().contains("Creature");
    private static final Candidate PASS = Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()).build();
    private static final Candidate LAND = Candidate.newBuilder().setPlayLand(PlayLandCandidate.newBuilder().setCardId(5)).build();
    private static final Candidate MANA = Candidate.newBuilder()
        .setActivateAbility(ActivateAbilityCandidate.newBuilder().setSourceId(6).setManaAbility(true)).build();
    private static final Candidate ATTACK = Candidate.newBuilder().setAttack(Attack.newBuilder().setAttackerId(7)
        .setDefender(ObjectRef.newBuilder().setPlayerSeat(1))).build();

    private long id = 1;

    private LogRecord decision(int turn, int active, DecisionType type, List<GameObject> objects, List<Candidate> cands,
                               List<Integer> applied, DecisionStep step, KillCheckOutcome kill) {
        Observation obs = Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(turn).setActiveSeat(active))
            .addAllObjects(objects).build();
        return LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
            .setRequest(DecisionRequest.newBuilder().setDecisionId(id++).setSeat(0).setType(type).setObservation(obs)
                .addAllCandidates(cands))
            .setResponse(DecisionResponse.newBuilder().addSteps(step).setKillCheck(kill))
            .addAllApplied(applied)).build();
    }

    private static DecisionStep search(float root) {
        return DecisionStep.newBuilder().setMethod(Method.newBuilder().setRan(SearchRun.newBuilder().setRootValue(root))).build();
    }

    private static GameObject creature(int controller, boolean tapped) {
        return GameObject.newBuilder().setId(90 + controller).setZone(Zone.ZONE_BATTLEFIELD).setControllerSeat(controller)
            .setTapped(tapped).setCharacteristics(Characteristics.newBuilder().addTypes("Creature")).build();
    }

    private List<LogRecord> game(int protocol) {
        DecisionStep net = DecisionStep.newBuilder().setMethod(Method.newBuilder().setPrior(Prior.PRIOR_LEARNED_HEAD)
            .setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE)).build();
        KillCheckOutcome none = KillCheckOutcome.KILL_CHECK_OUTCOME_NONE;
        KillCheckOutcome kill = KillCheckOutcome.KILL_CHECK_OUTCOME_KILL;
        List<LogRecord> r = new ArrayList<>();
        r.add(LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setProtocolVersion(protocol).addAgentSeats(0)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("A"))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("B"))).build());
        // turn 1: land offered and played; a real choice answered with pass; a mana-only choice does not count
        r.add(decision(1, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, LAND), List.of(1), net, none));
        r.add(LogRecord.newBuilder().setEvent(Event.newBuilder().setTurn(1).setPlayLand(PlayLand.newBuilder().setSeat(0))).build());
        r.add(decision(1, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, LAND), List.of(0), net, none));
        r.add(decision(1, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, MANA), List.of(0), net, none));
        // turn 3: land offered, never played -> missed; opponent's creature is tapped -> free combat, no attack -> missed
        r.add(decision(3, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, LAND), List.of(0), search(0.95f), none));
        r.add(decision(3, 0, DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, List.of(creature(1, true), creature(0, false)),
            List.of(ATTACK), List.of(), search(0.5f), kill));
        // turn 5: an untapped blocker -> not free; kill verdict, attack, game won this turn -> closed
        r.add(decision(5, 0, DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, List.of(creature(1, false)),
            List.of(ATTACK), List.of(0), search(0.99f), kill));
        // turn 5 is the last turn: a land left in hand then does not count
        r.add(decision(5, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, LAND), List.of(0), search(0.99f), none));
        r.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(0).setTurns(5)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());
        return r;
    }

    @Test
    void definitions() {
        List<SeatResult> seats = BehaviorMetrics.game(game(17), TYPES);
        assertEquals(1, seats.size());
        SeatResult s = seats.get(0);
        assertEquals("A vs B", s.matchup());
        assertEquals("search", s.mode());
        Tally t = s.tally();
        assertEquals(1, t.wins);
        assertEquals(2, t.killTurns);          // turns 3 and 5
        assertEquals(1, t.killNotClosed);      // turn 3
        assertEquals(1, t.freeCombats);
        assertEquals(1, t.freeMissed);
        assertEquals(2, t.landTurns);          // turns 1 and 3 (5 is the last turn)
        assertEquals(1, t.landMissed);         // turn 3
        assertEquals(4, t.priorityChoices);    // the mana-only one left out
        assertEquals(3, t.passed);
        assertEquals(5, t.turns);
        assertEquals(1, t.confidentGames);
        assertEquals(2, t.confidentTurnsToEnd); // first root value >= 0.9 on turn 3, game ends turn 5
        assertEquals("| A vs B | search | 1 | 100.0 | 50.0% (1/2) | 100.0% (1/1) | 50.0% (1/2) | 75.0% (3/4) | 5.0 | 2.0 (1, 100%) | 0.000 (0.00/game) | n/a (protocol < 25) | - | - | n/a (no win-condition list) | n/a (not Yawgmoth) | n/a (not Rakdos) | n/a (not Rakdos) | - |",
            BehaviorMetrics.row("A vs B", "search", t));
    }

    /** The random policy and the network alone both skip search; the prior tells them apart. */
    @Test
    void seatModes() {
        assertEquals("search", BehaviorMetrics.mode(true, true, true));
        assertEquals("network", BehaviorMetrics.mode(false, true, true));
        assertEquals("random", BehaviorMetrics.mode(false, false, true));
        assertEquals("delegated", BehaviorMetrics.mode(false, false, false));
        DecisionStep random = DecisionStep.newBuilder().setMethod(Method.newBuilder().setPrior(Prior.PRIOR_UNIFORM)
            .setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE)).build();
        List<LogRecord> g = new ArrayList<>(game(17).stream()
            .filter(r -> !r.hasDecision() || r.getDecision().getRequest().getObservation().getGame().getTurn() == 1).toList());
        List<LogRecord> randomGame = g.stream().map(r -> !r.hasDecision() ? r : r.toBuilder().setDecision(r.getDecision()
            .toBuilder().setResponse(r.getDecision().getResponse().toBuilder().setSteps(0, random))).build()).toList();
        assertEquals("network", BehaviorMetrics.game(g, TYPES).get(0).mode());
        assertEquals("random", BehaviorMetrics.game(randomGame, TYPES).get(0).mode());
    }

    @Test
    void killCheckNotAvailableBeforeProtocol17() {
        Tally t = BehaviorMetrics.game(game(16), TYPES).get(0).tally();
        assertEquals("| x | search | 1 | 100.0 | n/a (protocol < 17) | 100.0% (1/1) | 50.0% (1/2) | 75.0% (3/4) | 5.0 | 2.0 (1, 100%) | 0.000 (0.00/game) | n/a (protocol < 25) | - | - | n/a (no win-condition list) | n/a (not Yawgmoth) | n/a (not Rakdos) | n/a (not Rakdos) | - |",
            BehaviorMetrics.row("x", "search", t));
    }

    /** ⑨ (search-noise 2026-12-05): a search of the own library that offered cards, answered with nothing. */
    @Test
    void librarySearchFoundNothing() {
        List<LogRecord> g = new ArrayList<>(game(17));
        DecisionStep step = search(0.5f);
        Candidate card = Candidate.newBuilder().setCardId(8).build();
        for (int found = 0; found < 3; found++) {
            LogRecord r = decision(2, 0, DecisionType.DECISION_TYPE_CHOOSE_CARDS, List.of(), List.of(card, card),
                found == 0 ? List.of() : List.of(found - 1), step, KillCheckOutcome.KILL_CHECK_OUTCOME_NONE);
            g.add(1, r.toBuilder().setDecision(r.getDecision().toBuilder().setRequest(r.getDecision().getRequest()
                .toBuilder().setContext(magicdosa.protocol.v1.DecisionContext.newBuilder()
                    .setEnginePrompt("Select a card from your library")))).build());
        }
        Tally t = BehaviorMetrics.game(g, TYPES).get(0).tally();
        assertEquals(3, t.librarySearches);
        assertEquals(1, t.librarySearchNothing);
        assertEquals(0, BehaviorMetrics.game(game(17), TYPES).get(0).tally().librarySearches);
    }

    /**
     * ⑩ (2026-12-08): Solitude cast for its evoke cost while no other win condition (another Solitude in hand, library
     * or on the battlefield; Kaheera in the command zone, hand, library or on the battlefield) remains.
     */
    @Test
    void lastWinConditionPitched() {
        BehaviorMetrics.Types names = new BehaviorMetrics.Types() {
            @Override
            public boolean isCreature(GameObject o) {
                return false;
            }

            @Override
            public String name(String oracleId) {
                return switch (oracleId) {
                    case "sol" -> "Solitude";
                    case "kah" -> "Kaheera, the Orphanguard";
                    case "isl" -> "Island";
                    default -> null;
                };
            }
        };
        magicdosa.protocol.v1.MatchContext match = magicdosa.protocol.v1.MatchContext.newBuilder()
            .addPlayers(MatchPlayer.newBuilder().setSeat(0)
                .addCurrentDeck(magicdosa.protocol.v1.CardCount.newBuilder().setOracleId("sol").setCount(4))
                .addCurrentDeck(magicdosa.protocol.v1.CardCount.newBuilder().setOracleId("isl").setCount(56)))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1)).build();
        DecisionStep step = search(0.5f);
        List<LogRecord> g = new ArrayList<>();
        g.add(LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setProtocolVersion(41).addAgentSeats(0)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("Azorius Control (Kaheera)"))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("Izzet Prowess"))).build());
        // 1: Kaheera still in the command zone -> not the last; 2: Kaheera in the graveyard, the other three Solitudes
        // exiled -> the last; 3: the same, hard cast -> not a pitch; 4: one Solitude still in the library -> not the last
        g.add(cast(match, List.of(own(20, "sol", Zone.ZONE_HAND), own(21, "sol", Zone.ZONE_EXILE),
            own(22, "sol", Zone.ZONE_EXILE), own(23, "sol", Zone.ZONE_GRAVEYARD), own(30, "kah", Zone.ZONE_COMMAND)), 20, true, step));
        g.add(cast(match, List.of(own(24, "sol", Zone.ZONE_HAND), own(21, "sol", Zone.ZONE_EXILE),
            own(22, "sol", Zone.ZONE_EXILE), own(25, "sol", Zone.ZONE_EXILE), own(31, "kah", Zone.ZONE_GRAVEYARD)), 24, true, step));
        g.add(cast(match, List.of(own(24, "sol", Zone.ZONE_HAND), own(21, "sol", Zone.ZONE_EXILE),
            own(22, "sol", Zone.ZONE_EXILE), own(25, "sol", Zone.ZONE_EXILE)), 24, false, step));
        g.add(cast(match, List.of(own(26, "sol", Zone.ZONE_HAND), own(21, "sol", Zone.ZONE_EXILE),
            own(31, "kah", Zone.ZONE_GRAVEYARD)), 26, true, step));
        // 5: Kaheera (the companion, seen in the command zone in 1) was shuffled into the library: not the last
        g.add(cast(match, List.of(own(27, "sol", Zone.ZONE_HAND), own(21, "sol", Zone.ZONE_EXILE),
            own(22, "sol", Zone.ZONE_EXILE), own(25, "sol", Zone.ZONE_EXILE)), 27, true, step));
        g.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(1).setTurns(40)
            .setReason(GameEndReason.GAME_END_REASON_DECKED)).build());
        Tally t = BehaviorMetrics.game(g, names).get(0).tally();
        assertEquals(4, t.winconPitches);
        assertEquals(1, t.winconLast);
        assertEquals(1, t.winconLastDecked);
        assertEquals("25.0% (1/4); after: won 0, lost decked 1, lost otherwise 0, draw 0", BehaviorMetrics.winconCell(t));
        assertEquals(java.util.Set.of("Solitude", "Kaheera, the Orphanguard"), BehaviorMetrics.winConditions("AzoriousControl.dck"));
        assertEquals(null, BehaviorMetrics.winConditions("Izzet Prowess"));
    }

    private static GameObject own(long id, String oracle, Zone zone) {
        return GameObject.newBuilder().setId(id).setOracleId(oracle).setZone(zone).setOwnerSeat(0).setControllerSeat(0).build();
    }

    private LogRecord cast(magicdosa.protocol.v1.MatchContext match, List<GameObject> objects, long card, boolean evoke,
                           DecisionStep step) {
        magicdosa.protocol.v1.SpellKey.Builder spell = magicdosa.protocol.v1.SpellKey.newBuilder()
            .setCard(magicdosa.protocol.v1.CardFaceKey.newBuilder().setOracleId("sol").setFace(1));
        if (evoke) {
            spell.setCastMethod(magicdosa.protocol.v1.AbilityKey.newBuilder()
                .setKeyword(magicdosa.protocol.v1.KeywordAbility.newBuilder().setName("evoke")));
        }
        Candidate c = Candidate.newBuilder().setCastSpell(magicdosa.protocol.v1.CastSpellCandidate.newBuilder()
            .setCardId(card).setSpell(spell)).build();
        LogRecord r = decision(30, 0, DecisionType.DECISION_TYPE_PRIORITY, objects, List.of(PASS, c), List.of(1), step,
            KillCheckOutcome.KILL_CHECK_OUTCOME_NONE);
        return r.toBuilder().setDecision(r.getDecision().toBuilder().setRequest(r.getDecision().getRequest().toBuilder()
            .setObservation(r.getDecision().getRequest().getObservation().toBuilder().setMatch(match)))).build();
    }

    // ---- ⑪–⑬ deck metrics (2026-12-08)

    private static final BehaviorMetrics.Types DECK_NAMES = new BehaviorMetrics.Types() {
        @Override
        public boolean isCreature(GameObject o) {
            return false;
        }

        @Override
        public String name(String oracleId) {
            return switch (oracleId) {
                case "sam" -> "Samwise Gamgee";
                case "gob" -> "Goblin Bombardment";
                case "fam" -> "Cauldron Familiar";
                case "chord" -> "Chord of Calling";
                case "seer" -> "Viscera Seer";
                case "yawg" -> "Yawgmoth, Thran Physician";
                case "moon" -> "Blood Moon";
                case "goyf" -> "Nethergoyf";
                case "swamp" -> "Swamp";
                case "flats" -> "Marsh Flats";
                case "wraith" -> "Street Wraith";
                default -> null;
            };
        }

        @Override
        public ManaWaste.Face face(String oracleId, int face) {
            return switch (oracleId) {
                case "goyf" -> new ManaWaste.Face("Creature Lhurgoyf", "B", false);
                case "moon" -> new ManaWaste.Face("Enchantment", "2 R", false);
                default -> null;
            };
        }
    };

    private static GameObject obj(long id, String oracle, Zone zone) {
        return GameObject.newBuilder().setId(id).setOracleId(oracle).setZone(zone).setOwnerSeat(0).setControllerSeat(0).build();
    }

    private static GameObject food(long id) {
        return GameObject.newBuilder().setId(id).setZone(Zone.ZONE_BATTLEFIELD).setControllerSeat(0)
            .setCharacteristics(Characteristics.newBuilder().setName("Food").addTypes("Artifact").addTypes("Food")).build();
    }

    private LogRecord priority(int turn, List<GameObject> objects, List<Candidate> cands, List<Integer> applied,
                               magicdosa.protocol.v1.MatchContext match) {
        LogRecord r = decision(turn, 0, DecisionType.DECISION_TYPE_PRIORITY, objects, cands, applied, search(0.5f),
            KillCheckOutcome.KILL_CHECK_OUTCOME_NONE);
        return r.toBuilder().setDecision(r.getDecision().toBuilder().setRequest(r.getDecision().getRequest().toBuilder()
            .setObservation(r.getDecision().getRequest().getObservation().toBuilder().setMatch(match)))).build();
    }

    private static LogRecord header(String deck) {
        return LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setProtocolVersion(41).addAgentSeats(0)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName(deck))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("Izzet Prowess"))).build();
    }

    private static LogRecord event(int turn, Event.Builder e) {
        return LogRecord.newBuilder().setEvent(e.setViewerSeat(0).setTurn(turn)).build();
    }

    private static magicdosa.protocol.v1.MatchContext deck(String oracle, int count) {
        return magicdosa.protocol.v1.MatchContext.newBuilder().addPlayers(MatchPlayer.newBuilder().setSeat(0)
            .addCurrentDeck(magicdosa.protocol.v1.CardCount.newBuilder().setOracleId(oracle).setCount(count))).build();
    }

    /** ⑪: assembled on turns 10 and 12; started on 10 (three Familiar returns) and stopped; won on 12; turn 8 a tutor chance. */
    @Test
    void yawgmothComboAssembledNotFinished() {
        var m = deck("sam", 4);
        var loop = List.of(obj(1, "sam", Zone.ZONE_BATTLEFIELD), obj(2, "gob", Zone.ZONE_BATTLEFIELD),
            obj(3, "fam", Zone.ZONE_GRAVEYARD), food(4));
        List<LogRecord> g = new ArrayList<>();
        g.add(header("Yawgmoth (Samwise Gamgee Combo)"));
        g.add(priority(8, List.of(obj(2, "gob", Zone.ZONE_BATTLEFIELD), obj(3, "fam", Zone.ZONE_BATTLEFIELD),
            obj(5, "chord", Zone.ZONE_HAND)), List.of(PASS), List.of(0), m));
        g.add(priority(9, List.of(obj(1, "sam", Zone.ZONE_BATTLEFIELD), obj(2, "gob", Zone.ZONE_BATTLEFIELD)),
            List.of(PASS), List.of(0), m));
        g.add(priority(10, loop, List.of(PASS), List.of(0), m));
        for (int k = 0; k < 3; k++) {
            g.add(event(10, Event.newBuilder().setActivateAbility(magicdosa.protocol.v1.ActivateAbility.newBuilder().setSeat(0)
                .setAbility(magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(magicdosa.protocol.v1.PrintedAbility
                    .newBuilder().setOracleId("fam").setFace(1).setIndex(2))))));
        }
        g.add(priority(12, loop, List.of(PASS), List.of(0), m));
        g.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(0).setTurns(12)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());
        Tally t = BehaviorMetrics.game(g, DECK_NAMES).get(0).tally();
        assertEquals(2, t.comboTurns);
        assertEquals(1, t.comboNotFinished);
        assertEquals("50.0% (1/2) (with Bombardment 2); started 1 turns (3.0 returns/turn, 0 with >= 5), stopped 1;"
            + " most returns in a turn 3; tutor chances 1, piece fetched 1", DeckMetrics.comboCell(t));
        assertEquals("n/a (not Yawgmoth)", DeckMetrics.comboCell(new Tally()));
    }

    /**
     * ⑪ without Goblin Bombardment (coordinator 2026-12-08: Forge AI drains with Viscera Seer or Yawgmoth): Viscera Seer
     * is an outlet; Yawgmoth is one only at 2 life or more; no Food, no loop. A seat with no decisions (engine) is read
     * from the other seat's view, its returns from the public events.
     */
    @Test
    void yawgmothLoopWithAnyOutlet() {
        var m = deck("sam", 4);
        var seer = List.of(obj(1, "sam", Zone.ZONE_BATTLEFIELD), obj(2, "seer", Zone.ZONE_BATTLEFIELD),
            obj(3, "fam", Zone.ZONE_BATTLEFIELD), food(4));
        var yawgNoFood = List.of(obj(1, "sam", Zone.ZONE_BATTLEFIELD), obj(2, "yawg", Zone.ZONE_BATTLEFIELD),
            obj(3, "fam", Zone.ZONE_GRAVEYARD));
        var yawg = List.of(obj(1, "sam", Zone.ZONE_BATTLEFIELD), obj(2, "yawg", Zone.ZONE_BATTLEFIELD),
            obj(3, "fam", Zone.ZONE_GRAVEYARD), food(4));
        List<LogRecord> g = new ArrayList<>();
        g.add(header("Yawgmoth (Samwise Gamgee Combo)"));
        g.add(priority(4, seer, List.of(PASS), List.of(0), m));
        g.add(priority(5, yawgNoFood, List.of(PASS), List.of(0), m));
        g.add(withLife(priority(6, yawg, List.of(PASS), List.of(0), m), 1));   // Yawgmoth at 1 life: no loop
        g.add(withLife(priority(7, yawg, List.of(PASS), List.of(0), m), 5));
        for (int k = 0; k < 6; k++) {
            g.add(event(7, Event.newBuilder().setActivateAbility(magicdosa.protocol.v1.ActivateAbility.newBuilder().setSeat(0)
                .setAbility(magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(magicdosa.protocol.v1.PrintedAbility
                    .newBuilder().setOracleId("fam").setFace(1).setIndex(2))))));
        }
        g.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(0).setTurns(7)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());
        Tally t = BehaviorMetrics.game(g, DECK_NAMES).get(0).tally();
        assertEquals("50.0% (1/2) (with Bombardment 0); started 1 turns (6.0 returns/turn, 1 with >= 5), stopped 0;"
            + " most returns in a turn 6; tutor chances 0, piece fetched 0", DeckMetrics.comboCell(t));
        // the same game read for a seat with no decisions of its own: every decision's view counts, the events of
        // the lowest viewer (seat 0 here) give the returns
        // and two returns on turn 3 with no decision there: the loop ran, so the turn counts as assembled
        for (int k = 0; k < 2; k++) {
            g.add(event(3, Event.newBuilder().setActivateAbility(magicdosa.protocol.v1.ActivateAbility.newBuilder().setSeat(0)
                .setAbility(magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(magicdosa.protocol.v1.PrintedAbility
                    .newBuilder().setOracleId("fam").setFace(1).setIndex(2))))));
        }
        Tally engine = new Tally();
        DeckMetrics.yawgmoth(engine, g, 0, g.stream().filter(LogRecord::hasGameOver).findFirst().orElseThrow().getGameOver(),
            DECK_NAMES, false);
        assertEquals(3, engine.comboTurns);
        assertEquals(1, engine.comboLong);
        assertEquals(0, DeckMetrics.viewer(g, 1));
    }

    private static LogRecord withLife(LogRecord r, int life) {
        var q = r.getDecision().getRequest();
        var obs = q.getObservation().toBuilder().clearPlayers()
            .addPlayers(magicdosa.protocol.v1.PlayerState.newBuilder().setSeat(0).setLife(life))
            .addPlayers(magicdosa.protocol.v1.PlayerState.newBuilder().setSeat(1).setLife(20));
        return r.toBuilder().setDecision(r.getDecision().toBuilder().setRequest(q.toBuilder().setObservation(obs))).build();
    }

    /** ⑫: Blood Moon with a {B} spell in hand and no Swamp is self-harm; with a Swamp it is not. */
    @Test
    void rakdosBloodMoonSelfHarm() {
        var m = deck("moon", 1);
        Candidate moon = Candidate.newBuilder().setCastSpell(magicdosa.protocol.v1.CastSpellCandidate.newBuilder().setCardId(9)
            .setSpell(magicdosa.protocol.v1.SpellKey.newBuilder().setCard(magicdosa.protocol.v1.CardFaceKey.newBuilder()
                .setOracleId("moon").setFace(1)))).build();
        List<LogRecord> g = new ArrayList<>();
        g.add(header("Rakdos Midrange"));
        g.add(priority(5, List.of(obj(9, "moon", Zone.ZONE_HAND), obj(10, "goyf", Zone.ZONE_HAND)), List.of(PASS, moon),
            List.of(1), m));
        g.add(priority(7, List.of(obj(9, "moon", Zone.ZONE_HAND), obj(10, "goyf", Zone.ZONE_HAND),
            obj(11, "swamp", Zone.ZONE_BATTLEFIELD)), List.of(PASS, moon), List.of(1), m));
        g.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(1).setTurns(9)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());
        Tally t = BehaviorMetrics.game(g, DECK_NAMES).get(0).tally();
        assertEquals("50.0% (1/2); after: won 0, lost 1, draw 0", DeckMetrics.moonCell(t));
        assertEquals(2, DeckMetrics.blackPips("1 B B"));
        assertEquals(0, DeckMetrics.blackPips("B/P R"));
    }

    /** ⑬: a fetch at 8 life and Street Wraith cycling at 4 count; damage and a fetch at 20 do not. */
    @Test
    void rakdosLifePaidWhenLow() {
        List<LogRecord> g = new ArrayList<>();
        g.add(header("Rakdos Midrange"));
        var flats = magicdosa.protocol.v1.ActivateAbility.newBuilder().setSeat(0).setAbility(magicdosa.protocol.v1.AbilityKey
            .newBuilder().setPrinted(magicdosa.protocol.v1.PrintedAbility.newBuilder().setOracleId("flats").setFace(1).setIndex(1)));
        g.add(event(3, Event.newBuilder().setActivateAbility(flats)));
        g.add(event(3, Event.newBuilder().setLife(magicdosa.protocol.v1.LifeChanged.newBuilder().setSeat(0).setDelta(-1).setLife(19))));
        g.add(event(6, Event.newBuilder().setActivateAbility(flats)));
        g.add(event(6, Event.newBuilder().setLife(magicdosa.protocol.v1.LifeChanged.newBuilder().setSeat(0).setDelta(-1).setLife(7))));
        g.add(event(6, Event.newBuilder().setDamage(magicdosa.protocol.v1.DamageDealt.newBuilder().setAmount(3)
            .setTarget(ObjectRef.newBuilder().setPlayerSeat(0)))));
        g.add(event(6, Event.newBuilder().setLife(magicdosa.protocol.v1.LifeChanged.newBuilder().setSeat(0).setDelta(-3).setLife(4))));
        g.add(event(7, Event.newBuilder().setZoneMove(magicdosa.protocol.v1.ZoneMove.newBuilder().setId(50).setOracleId("wraith")
            .setTo(Zone.ZONE_HAND))));
        g.add(event(7, Event.newBuilder().setActivateAbility(magicdosa.protocol.v1.ActivateAbility.newBuilder().setSeat(0)
            .setSourceId(50).setAbility(magicdosa.protocol.v1.AbilityKey.newBuilder().setKeyword(
                magicdosa.protocol.v1.KeywordAbility.newBuilder().setName("cycling").addParams("PayLife<2>"))))));
        g.add(event(7, Event.newBuilder().setLife(magicdosa.protocol.v1.LifeChanged.newBuilder().setSeat(0).setDelta(-2).setLife(2))));
        g.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(1).setTurns(8)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());
        Tally t = BehaviorMetrics.game(g, DECK_NAMES).get(0).tally();
        assertEquals("2 payments (3 life) at life <= 8 in 1 of 1 games; those lost by damage 100.0% (1/1)",
            DeckMetrics.lifeCell(t));
    }

    /**
     * humanlike-1213: a modal spell's land back alone (Sink into Stupor) and a land used from the hand by its own
     * ability (Otawara's channel) leave no land drop to miss; a free combat in a lost or crack-back position is counted
     * apart.
     */
    @Test
    void noLandDropToMissAndLostPositionsApart() {
        DecisionStep net = DecisionStep.newBuilder().setMethod(Method.newBuilder().setPrior(Prior.PRIOR_LEARNED_HEAD)
            .setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE)).build();
        KillCheckOutcome none = KillCheckOutcome.KILL_CHECK_OUTCOME_NONE;
        Candidate back = Candidate.newBuilder().setPlayLand(PlayLandCandidate.newBuilder().setCardId(11)
            .setLand(CardFaceKey.newBuilder().setOracleId("sink").setFace(2))).build();
        Candidate otawara = Candidate.newBuilder().setPlayLand(PlayLandCandidate.newBuilder().setCardId(12)
            .setLand(CardFaceKey.newBuilder().setOracleId("otawara").setFace(1))).build();
        Candidate channel = Candidate.newBuilder()
            .setActivateAbility(ActivateAbilityCandidate.newBuilder().setSourceId(12)).build();
        List<LogRecord> r = new ArrayList<>();
        r.add(LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setProtocolVersion(17).addAgentSeats(0)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("A"))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("B"))).build());
        // turn 1: only the back face offered, not played -> not counted
        r.add(decision(1, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, back), List.of(0), net, none));
        // turn 3: Otawara offered, channelled -> not counted
        r.add(decision(3, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, otawara, channel), List.of(2), net, none));
        // turn 5: the back face and a front-face land offered, nothing played -> missed
        r.add(decision(5, 0, DecisionType.DECISION_TYPE_PRIORITY, List.of(), List.of(PASS, back, LAND), List.of(0), net, none));
        // turn 7: free combat, root value 0.02 -> lost; turn 9: tapped 5-power creature against life 4 -> crack-back
        r.add(decision(7, 0, DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, List.of(creature(1, true)), List.of(ATTACK),
            List.of(), search(0.02f), none));
        LogRecord crack = decision(9, 0, DecisionType.DECISION_TYPE_DECLARE_ATTACKERS,
            List.of(creature(1, true).toBuilder().setPower(5).build()), List.of(ATTACK), List.of(), search(0.4f), none);
        crack = crack.toBuilder().setDecision(crack.getDecision().toBuilder().setRequest(crack.getDecision().getRequest()
            .toBuilder().setObservation(crack.getDecision().getRequest().getObservation().toBuilder()
                .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(4))
                .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(20))))).build();
        r.add(crack);
        // turn 11: free combat at an even position, attacked
        r.add(decision(11, 0, DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, List.of(creature(1, true)), List.of(ATTACK),
            List.of(0), search(0.5f), none));
        r.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(0).setTurns(13)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());
        Tally t = BehaviorMetrics.game(r, TYPES).get(0).tally();
        assertEquals(1, t.landTurns);
        assertEquals(1, t.landMissed);
        assertEquals(1, t.freeCombats);
        assertEquals(0, t.freeMissed);
        assertEquals(2, t.freeLostCombats);
        assertEquals(2, t.freeLostMissed);
    }
    @Test
    void crashedChunkCopiesAreReadLastSoTheRerunIsKept() {
        // audit-1214 L10: c6.crashed.1 holds four games c6 played again; counted twice the metrics read 223 games for 219
        java.nio.file.Path run = java.nio.file.Path.of("run");
        java.nio.file.Path crashed = run.resolve("c6.crashed.1").resolve("lane0").resolve("ns-7-g1.pb.gz");
        java.nio.file.Path rerun = run.resolve("c6").resolve("lane0").resolve("ns-7-g1.pb.gz");
        java.nio.file.Path other = run.resolve("c12").resolve("ns-13-g1.pb.gz");
        java.nio.file.Path unfinished = java.nio.file.Path.of("run.unfinished").resolve("c18").resolve("ns-19-g1.pb.gz");
        assertEquals(true, BehaviorMetrics.crashedCopy(crashed));
        assertEquals(true, BehaviorMetrics.crashedCopy(unfinished));
        assertEquals(false, BehaviorMetrics.crashedCopy(rerun));
        List<java.nio.file.Path> order = BehaviorMetrics.readingOrder(List.of(crashed, unfinished, rerun, other));
        assertEquals(List.of(other, rerun), order.subList(0, 2));
        assertEquals(java.util.Set.of(crashed, unfinished), java.util.Set.copyOf(order.subList(2, 4)));
        assertEquals("ns-7-g1", BehaviorMetrics.gameId(List.of(
            LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setGameId("ns-7-g1")).build())));
        assertEquals("", BehaviorMetrics.gameId(List.of()));
    }
}
