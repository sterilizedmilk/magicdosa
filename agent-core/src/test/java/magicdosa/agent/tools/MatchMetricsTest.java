package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Diagnostics;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.SearchRun;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchMetricsTest {

    private static LogRecord decision(int seat, DecisionType type, List<Candidate> cands, int chosen, Double root, Double net) {
        Method.Builder m = Method.newBuilder();
        if (root != null) {
            m.setRan(SearchRun.newBuilder().setRootValue(root.floatValue()));
        }
        DecisionStep.Builder st = DecisionStep.newBuilder().setMethod(m);
        if (net != null) {
            st.setDiagnostics(Diagnostics.newBuilder().setValue(net.floatValue()));
        }
        return LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
            .setRequest(DecisionRequest.newBuilder().setSeat(seat).setType(type).setDecisionId(1).addAllCandidates(cands))
            .setResponse(DecisionResponse.newBuilder().addChosen(chosen).addSteps(st))).build();
    }

    private static LogHeader header(int game, int... forced) {
        LogHeader.Builder h = LogHeader.newBuilder().setMatchId("m-3").setGameId("m-3-g" + game).setGameNumber(game)
            .addPlayers(MatchPlayer.newBuilder().setSeat(0).setDeckName("Izzet"))
            .addPlayers(MatchPlayer.newBuilder().setSeat(1).setDeckName("Azorius"))
            .addAgentSeats(0).addAgentSeats(1);
        for (int f : forced) {
            h.addForcedMulligans(f);
        }
        return h.build();
    }

    @Test
    void leadAveragesBothViews() {
        assertEquals("ahead", MatchMetrics.lead(new double[] {0.8, 0.3}, 0));
        assertEquals("behind", MatchMetrics.lead(new double[] {0.8, 0.3}, 1));
        assertEquals("even", MatchMetrics.lead(new double[] {0.6, 0.6}, 0));     // both think they lead: (0.6 + 0.4) / 2
        assertEquals("behind", MatchMetrics.lead(new double[] {Double.NaN, 0.9}, 0));
        assertEquals("unknown", MatchMetrics.lead(new double[] {Double.NaN, Double.NaN}, 0));
    }

    @Test
    void lastValuesPreferSearchElseValueHead() {
        List<LogRecord> g = List.of(
            decision(0, DecisionType.DECISION_TYPE_PRIORITY, List.of(Candidate.getDefaultInstance()), 0, 0.2, null),
            decision(0, DecisionType.DECISION_TYPE_PRIORITY, List.of(Candidate.getDefaultInstance()), 0, 0.7, null),
            decision(1, DecisionType.DECISION_TYPE_PRIORITY, List.of(Candidate.getDefaultInstance()), 0, null, 0.4));
        double[] v = MatchMetrics.lastValues(g);
        assertEquals(0.7, v[0], 1e-6);
        assertEquals(0.4, v[1], 1e-6);
    }

    @Test
    void timeLimitGameMulligansPlayDrawAndClosing() {
        List<LogRecord> g = new ArrayList<>();
        g.add(LogRecord.newBuilder().setHeader(header(2, 0, 2)).build());
        g.add(decision(1, DecisionType.DECISION_TYPE_PLAY_OR_DRAW,
            List.of(Candidate.newBuilder().setPlay(true).build(), Candidate.newBuilder().setPlay(false).build()), 1, null, null));
        g.add(decision(0, DecisionType.DECISION_TYPE_MULLIGAN,
            List.of(Candidate.newBuilder().setKeep(true).build(), Candidate.newBuilder().setKeep(false).build()), 1, null, 0.5));
        g.add(decision(0, DecisionType.DECISION_TYPE_PRIORITY, List.of(Candidate.getDefaultInstance()), 0, 0.93, null));
        g.add(decision(1, DecisionType.DECISION_TYPE_PRIORITY, List.of(Candidate.getDefaultInstance()), 0, 0.2, null));
        g.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setReason(GameEndReason.GAME_END_REASON_TIME)).build());
        List<MatchMetrics.SeatGame> s = MatchMetrics.game(g, Path.of("x-3-g2.pb.gz"), false,
            Map.of(0, MatchMetrics.Result.WIN, 1, MatchMetrics.Result.LOSS));
        assertEquals(2, s.size());
        MatchMetrics.SeatGame a = s.get(0);
        MatchMetrics.SeatGame b = s.get(1);
        assertEquals(MatchMetrics.Result.DRAW, a.result());
        assertEquals("ahead", a.timeLimitLead());
        assertEquals("behind", b.timeLimitLead());
        assertEquals(1, a.mulligans());            // one voluntary
        assertEquals(2, b.mulligans());            // two forced
        assertTrue(a.confident());
        assertFalse(b.confident());
        assertNull(a.choseToPlay());
        assertEquals(Boolean.FALSE, b.choseToPlay());
        assertEquals(MatchMetrics.Result.LOSS, b.previous());
        assertEquals("Azorius", b.deck());
        assertEquals("B", a.side());               // match 3: side A in seat 1
        List<String> r = MatchMetrics.report("t", s, true);
        assertTrue(r.stream().anyMatch(l -> l.startsWith("| Izzet | side B | 1 | 100.0% (1/1) | 1 | 0 | 0 |")), String.join("\n", r));
    }

    @Test
    void fixedSeatsPutSideAInSeatZero() {
        assertEquals("B", BehaviorMetrics.side(Path.of("hn3-3-g1.pb.gz"), 0, false));
        assertEquals("A", BehaviorMetrics.side(Path.of("hn3-3-g1.pb.gz"), 0, true));
        assertEquals("B", BehaviorMetrics.side(Path.of("hn3-3-g1.pb.gz"), 1, true));
    }
}
