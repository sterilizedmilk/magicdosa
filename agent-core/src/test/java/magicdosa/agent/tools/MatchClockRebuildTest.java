package magicdosa.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import magicdosa.adapter.forge.MatchClock;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.MatchClockState;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassPriority;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Encoder 12 item 1 re-encoding: the match clock rebuilt from a match's logs, carried across games. */
class MatchClockRebuildTest {
    private static LogRecord pass(int viewer, long seq, int turn) {
        return LogRecord.newBuilder().setEvent(Event.newBuilder().setViewerSeat(viewer).setSeq(seq).setTurn(turn)
            .setPassPriority(PassPriority.newBuilder().setSeat(0))).build();
    }

    private static DecisionRequest ask(int seat, long applied, int turn) {
        return DecisionRequest.newBuilder().setSeat(seat).setAppliedSeq(applied)
            .setObservation(Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(turn))).build();
    }

    @Test
    void chargesUpToEachRequestAndCarriesTheClockToTheNextGame() {
        MatchClockRebuild rebuild = new MatchClockRebuild(MatchClock.LIMIT_SECONDS);
        // game 1: seat 0's stream has seq 1..3 in turn 1 and 4..5 in turn 2; seat 1's stream the same passes at seq 11..
        List<LogRecord> g1 = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            g1.add(pass(0, i, i <= 3 ? 1 : 2));
            g1.add(pass(1, 10 + i, i <= 3 ? 1 : 2));
        }
        DecisionRequest a = ask(0, 2, 1);
        DecisionRequest b = ask(1, 14, 2);
        Map<DecisionRequest, MatchClockState> s1 = rebuild.game(1, g1, List.of(a, b), List.of(0, 1));
        assertEquals(2 * MatchClock.PER_DECISION_SECONDS, s1.get(a).getUsedSeconds(), 1e-9);
        assertEquals(2 * MatchClock.PER_DECISION_SECONDS, s1.get(a).getTurnSeconds(), 1e-9);
        assertEquals(4 * MatchClock.PER_DECISION_SECONDS, s1.get(b).getUsedSeconds(), 1e-9, "seat 1 by its own stream");
        assertEquals(MatchClock.PER_DECISION_SECONDS, s1.get(b).getTurnSeconds(), 1e-9);
        // game 2 starts from game 1's five charges, counted once (seat 0's stream)
        DecisionRequest c = ask(0, 0, 1);
        Map<DecisionRequest, MatchClockState> s2 = rebuild.game(2, List.of(pass(0, 1, 1)), List.of(c), List.of(0));
        assertEquals(5 * MatchClock.PER_DECISION_SECONDS, s2.get(c).getUsedSeconds(), 1e-9);
        assertEquals(0, s2.get(c).getTurnSeconds(), 1e-9, "a new game's turn starts at zero");
        assertFalse(s2.get(c).hasExpiredTurn());
        DecisionRequest stamped = MatchClockRebuild.stamped(c, s2.get(c));
        assertTrue(stamped.getObservation().getMatch().hasClock());
    }

    @Test
    void theLimitTurnIsSetInTheGameItRanOutIn() {
        MatchClockRebuild rebuild = new MatchClockRebuild(3 * MatchClock.PER_DECISION_SECONDS - 0.1);
        List<LogRecord> g = List.of(pass(0, 1, 1), pass(0, 2, 2), pass(0, 3, 3), pass(0, 4, 4));
        DecisionRequest late = ask(0, 4, 4);
        MatchClockState s = rebuild.game(1, g, List.of(late), List.of(0)).get(late);
        assertEquals(3, s.getExpiredTurn());
    }

    @Test
    void logsAreGroupedByMatchInGameOrder() {
        List<Path> files = List.of(Path.of("r", "m1-g2.pb.gz"), Path.of("r", "m1-g1.pb.gz"), Path.of("r", "m10-g1.pb.gz"),
            Path.of("s", "m1-g1.pb.gz"));
        List<List<Path>> m = ImitationShards.matches(files);
        assertEquals(3, m.size());
        for (List<Path> g : m) {
            for (int i = 0; i < g.size(); i++) {
                assertEquals(i + 1, ImitationShards.gameOf(g.get(i)));
            }
        }
        assertTrue(m.stream().anyMatch(g -> g.size() == 2 && g.get(0).getFileName().toString().equals("m1-g1.pb.gz")));
    }
}
