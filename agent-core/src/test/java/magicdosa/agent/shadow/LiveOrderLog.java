package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

/**
 * A recorded game given to a seat's live shadow in the order agent-core received it, every decision answered as
 * recorded and none searched. Some differences only come this way: ShadowCheck has the whole record from the start, the
 * live shadow only what has arrived.
 */
final class LiveOrderLog {
    private LiveOrderLog() {}

    /** The seat's shadow follows the log to its end with no decision left without search. */
    static ShadowGame.Result followedWithoutSkips(String resource, int seat) throws Exception {
        List<LogRecord> records = GameRecord.read(Path.of(LiveOrderLog.class.getResource(resource).toURI()));
        LogHeader h = records.get(0).getHeader();
        Hello hello = Hello.newBuilder().setGameId(h.getGameId()).setMatchId(h.getMatchId()).setGameNumber(h.getGameNumber())
            .setMode(h.getMode()).addAgentSeats(seat).setProtocolVersion(Fingerprint.recordProtocol(h)).build();
        List<Object[]> stream = new ArrayList<>(); // seq, kind, decision, record
        for (LogRecord r : records) {
            switch (r.getRecordCase()) {
                case EVENT -> {
                    if (r.getEvent().getViewerSeat() == seat) {
                        stream.add(new Object[] {r.getEvent().getSeq(), 0, 0L, r});
                    }
                }
                case SNAPSHOT -> {
                    if (r.getSnapshot().getSeat() == seat) {
                        stream.add(new Object[] {r.getSnapshot().getSeq(), 1, 0L, r});
                    }
                }
                case DECISION -> {
                    var q = r.getDecision().getRequest();
                    if (r.getDecision().hasResponse() && q.getSeat() == seat) {
                        stream.add(new Object[] {q.getAppliedSeq(), 2, q.getDecisionId(), r});
                    }
                }
                default -> { }
            }
        }
        stream.sort(Comparator.<Object[]>comparingLong(o -> (Long) o[0]).thenComparingInt(o -> (Integer) o[1])
            .thenComparingLong(o -> (Long) o[2]));
        ShadowGame.SEARCH_ONLY = Set.of(-1L); // no root is searched
        List<Long> skipped = new ArrayList<>();
        try {
            LiveShadow shadow = new LiveShadow(hello, seat, Scenario.keys(), new RandomPolicy(), SearchConfig.of(12));
            for (Object[] o : stream) {
                LogRecord r = (LogRecord) o[3];
                switch (r.getRecordCase()) {
                    case EVENT -> shadow.event(r.getEvent());
                    case SNAPSHOT -> shadow.snapshot(r.getSnapshot());
                    case DECISION -> {
                        long before = shadow.stats().searchSkipped;
                        ShadowGame.FOLLOW = r.getDecision().getResponse();
                        shadow.decide(r.getDecision().getRequest());
                        if (shadow.stats().searchSkipped > before) {
                            skipped.add(r.getDecision().getRequest().getDecisionId());
                        }
                    }
                    default -> { }
                }
            }
            ShadowGame.Result result = shadow.stopAndResult();
            assertEquals(0, shadow.stats().shadowErrors, "shadow errors; first: " + shadow.shadowErrorLine());
            assertEquals(List.of(), skipped, "decisions without search; samples: " + (result == null ? "none" : result.samples));
            return result;
        } finally {
            ShadowGame.FOLLOW = null;
            ShadowGame.SEARCH_ONLY = null;
        }
    }
}
