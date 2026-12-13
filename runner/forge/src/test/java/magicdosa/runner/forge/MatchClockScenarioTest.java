package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.MatchClock;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.runner.forge.harness.LogCheck;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * The match clock in a real match (protocol 46, user decision 2026-12-09): the clock runs out mid-game, the turn and 5
 * more are played, the game ends as a draw on time, no later game is played and the match is scored by games won.
 * Random agents in both seats (long games), reproducible mode, so a match replays the same with the same seed.
 */
class MatchClockScenarioTest {
    private static Deck deck;
    private static CardKeys keys;

    @BeforeAll
    static void forge() throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        deck = DeckFiles.load(new File(System.getProperty("magicdosa.repo"), "decks/IzzetProwess.dck"));
        keys = CardKeys.load();
    }

    private static ForgeMatchRunner runner(MatchClock clock) {
        return new ForgeMatchRunner(new LocalDecisionClient(new RandomPolicy()), keys, Mode.MODE_TRAINING, "test", true)
            .matchClock(() -> clock);
    }

    private static MatchClock clock(double limitSeconds) {
        return new MatchClock(limitSeconds, MatchClock.PER_DECISION_SECONDS, MatchClock.TURN_CAP_SECONDS, MatchClock.EXTRA_TURNS);
    }

    private static List<LogRecord> read(Path log) throws Exception {
        List<LogRecord> out = new ArrayList<>();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(log)))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                out.add(r);
            }
        }
        return out;
    }

    private static void assertDrawnOnTime(GameOver over, MatchClock clock, List<LogRecord> log) {
        assertFalse(over.hasWinnerSeat(), "a draw: " + over);
        assertEquals(GameEndReason.GAME_END_REASON_TIME, over.getReason());
        assertEquals(clock.lastTurn(), over.getTurns(), clock.toString());
        LogRecord last = log.get(log.size() - 1);
        assertTrue(last.hasGameOver(), "the log ends with the game over");
        assertEquals(GameEndReason.GAME_END_REASON_TIME, last.getGameOver().getReason());
        for (LogRecord r : log) {
            if (r.hasDecision()) {
                assertTrue(r.getDecision().getRequest().getObservation().getGame().getTurn() <= clock.lastTurn(),
                    "no decision after the last extra turn");
            }
        }
    }

    /**
     * The runner's clock equals the offline count from the logs (MatchClockScan, the rows match_clock.py reads), and it
     * charges both seats: the Forge AI seat's passes and actions are in the agent seat's stream. The logs stay in
     * the temp folder magicdosa-match-clock-test for a check with match_clock.py.
     */
    @Test
    void runnerClockEqualsTheOfflineCountOfItsLogsForBothSeats() throws Exception {
        Path dir = Path.of(System.getProperty("java.io.tmpdir"), "magicdosa-match-clock-test"); // tests run in forge/forge-gui
        if (Files.exists(dir)) {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        MatchClock clock = clock(1e9);
        ForgeMatchRunner.Result r = runner(clock).playMatch("c", deck, deck, Set.of(0), 92_003, dir);
        double offline = 0;
        int forgeAiPasses = 0;
        int forgeAiActions = 0;
        for (int g = 1; g <= r.games(); g++) {
            List<LogRecord> log = magicdosa.runner.forge.tools.MatchClockScan.read(dir.resolve("c-g" + g + ".pb.gz"));
            offline += magicdosa.runner.forge.tools.MatchClockScan.clockSeconds(
                magicdosa.runner.forge.tools.MatchClockScan.perTurn(log), MatchClock.PER_DECISION_SECONDS, MatchClock.TURN_CAP_SECONDS);
            for (LogRecord rec : log) {
                if (rec.hasEvent() && MatchClock.counts(rec.getEvent())) {
                    var e = rec.getEvent();
                    if (e.hasPassPriority() && e.getPassPriority().getSeat() == 1) {
                        forgeAiPasses++;
                    } else if (e.hasCastSpell() && e.getCastSpell().getSeat() == 1 || e.hasPlayLand() && e.getPlayLand().getSeat() == 1) {
                        forgeAiActions++;
                    }
                }
            }
        }
        System.out.println("match clock test: runner " + clock.usedSeconds() + " s, offline " + offline + " s, logs " + dir.toAbsolutePath());
        assertEquals(offline, clock.usedSeconds(), 1e-6, "runner clock vs the offline count of the same logs");
        assertTrue(forgeAiPasses > 0 && forgeAiActions > 0, "the Forge AI seat is charged: passes " + forgeAiPasses
            + ", lands and spells " + forgeAiActions);
        assertFalse(clock.expired());
        // protocol 49: every logged request carries the clock as counted up to the events it is asked against
        // (applied_seq; the log writes a decision once answered, after events published while it was pending)
        MatchClock replay = clock(1e9);
        int requests = 0;
        for (int g = 1; g <= r.games(); g++) {
            List<LogRecord> log = magicdosa.runner.forge.tools.MatchClockScan.read(dir.resolve("c-g" + g + ".pb.gz"));
            List<magicdosa.protocol.v1.Event> counted = new ArrayList<>();
            List<magicdosa.protocol.v1.DecisionRequest> asked = new ArrayList<>();
            for (LogRecord rec : log) {
                if (rec.hasEvent() && MatchClock.counts(rec.getEvent())) {
                    counted.add(rec.getEvent());
                } else if (rec.hasDecision() && rec.getDecision().getRequest().getSeat() == 0
                    && rec.getDecision().getRequest().getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_UNSPECIFIED) {
                    asked.add(rec.getDecision().getRequest());
                }
            }
            asked.sort(java.util.Comparator.comparingLong(magicdosa.protocol.v1.DecisionRequest::getAppliedSeq));
            int next = 0;
            for (var q : asked) {
                while (next < counted.size() && counted.get(next).getSeq() <= q.getAppliedSeq()) {
                    replay.charge(g, counted.get(next++).getTurn());
                }
                var o = q.getObservation();
                assertTrue(o.getMatch().hasClock(), "request without the clock: game " + g + " " + q.getType() + " turn " + o.getGame().getTurn());
                assertEquals(replay.state(g, o.getGame().getTurn()), o.getMatch().getClock(),
                    "game " + g + " turn " + o.getGame().getTurn() + " applied_seq " + q.getAppliedSeq());
                requests++;
            }
            while (next < counted.size()) {
                replay.charge(g, counted.get(next++).getTurn());
            }
        }
        assertTrue(requests > 0);
    }

    /** A match with no agent seat (Forge AI vs Forge AI, no event stream) plays by the same clock. */
    @Test
    void forgeAiAgainstForgeAiIsClockedToo(@TempDir Path dir) throws Exception {
        MatchClock clock = clock(60);
        // no agent seat: nothing is asked; a client that accepts the game and drops the (empty) stream
        magicdosa.adapter.forge.DecisionClient none = new magicdosa.adapter.forge.DecisionClient() {
            @Override
            public magicdosa.protocol.v1.HelloReply hello(magicdosa.protocol.v1.Hello hello) {
                return magicdosa.protocol.v1.HelloReply.newBuilder().setAccepted(true)
                    .setProtocolVersion(hello.getProtocolVersion()).build();
            }

            @Override
            public void send(magicdosa.protocol.v1.AdapterMessage message) {
            }

            @Override
            public magicdosa.protocol.v1.DecisionResponse decide(magicdosa.protocol.v1.DecisionRequest request) {
                throw new IllegalStateException("no agent seat is asked");
            }
        };
        ForgeMatchRunner.Result r = new ForgeMatchRunner(none, keys, Mode.MODE_TRAINING, "test", true).matchClock(() -> clock)
            .playMatch("f", deck, deck, Set.of(), 92_004, dir);
        assertTrue(clock.expired(), clock.toString());
        assertEquals(1, r.games(), "no game after the clock ran out");
        GameOver over = r.overs().get(0);
        assertFalse(over.hasWinnerSeat(), over.toString());
        assertEquals(GameEndReason.GAME_END_REASON_TIME, over.getReason());
        assertEquals(clock.lastTurn(), over.getTurns());
    }

    @Test
    void clockRunningOutInGameOneDrawsItAndEndsTheMatch(@TempDir Path dir) throws Exception {
        MatchClock clock = clock(60); // 40 decisions: early in game 1
        ForgeMatchRunner.Result r = runner(clock).playMatch("t", deck, deck, Set.of(0, 1), 92_001, dir);
        assertEquals(1, r.games(), "no game after the clock ran out");
        assertTrue(clock.limitAt().startsWith("game 1 "), clock.toString());
        assertDrawnOnTime(r.overs().get(0), clock, read(dir.resolve("t-g1.pb.gz")));
        assertEquals(0, r.gamesWon()[0] + r.gamesWon()[1], "0-0: a drawn match");
        assertEquals(List.of(), LogCheck.check(dir));
    }

    @Test
    void clockRunningOutInGameTwoLeavesTheMatchToTheGameOneWinner(@TempDir Path dir) throws Exception {
        // game 1's charge, from the same match with a clock that never runs out
        MatchClock probe = clock(1e9);
        double[] atGameTwo = {Double.NaN};
        ForgeMatchRunner first = runner(probe).onGame((game, session) -> {
            if (Double.isNaN(atGameTwo[0]) && game.getMatch().getOutcomes().size() == 1) {
                atGameTwo[0] = probe.usedSeconds();
            }
        });
        ForgeMatchRunner.Result full = first.playMatch("p", deck, deck, Set.of(0, 1), 92_002, dir.resolve("probe"));
        assertTrue(full.games() >= 2 && full.overs().get(0).hasWinnerSeat(), () -> "seed gives a decided game 1: " + full.overs());
        int winner = full.overs().get(0).getWinnerSeat();

        MatchClock clock = clock(atGameTwo[0] + 30); // runs out 20 decisions into game 2
        ForgeMatchRunner.Result r = runner(clock).playMatch("p", deck, deck, Set.of(0, 1), 92_002, dir.resolve("timed"));
        assertEquals(full.overs().get(0), r.overs().get(0), "game 1 as without the clock");
        assertEquals(2, r.games());
        assertTrue(clock.limitAt().startsWith("game 2 "), clock.toString());
        assertDrawnOnTime(r.overs().get(1), clock, read(dir.resolve("timed").resolve("p-g2.pb.gz")));
        assertEquals(1, r.gamesWon()[winner], "1-0: the match goes to game 1's winner");
        assertEquals(0, r.gamesWon()[1 - winner]);
        assertEquals(List.of(), LogCheck.check(dir.resolve("timed")));
    }
}
