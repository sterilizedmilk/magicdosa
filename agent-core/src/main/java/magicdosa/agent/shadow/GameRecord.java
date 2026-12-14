package magicdosa.agent.shadow;

import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.TurnStartSnapshot;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * One game's log seen from one agent seat (design: 학습 데이터 경로; Q11): that seat's event stream, turn-start
 * snapshots and decisions, and the hidden state the log keeps for it. Records keep their log order: {@code at} is the
 * position of each record in the log.
 */
public final class GameRecord {
    public record Decision(int at, DecisionRecord record) {}

    public record Snapshot(int at, TurnStartSnapshot snapshot) {}

    public final LogHeader header;
    public final int viewer;
    /** Events of the viewer's stream by sequence number. */
    public final TreeMap<Long, Event> events = new TreeMap<>();
    /**
     * The viewer's zone moves by the ID the moved object takes ({@link #addEvent}): the shadow finds the real move of an
     * object by its ID, as its own stream's sequence numbers drift from the real ones.
     */
    public final java.util.Map<Long, Event> movesTo = new java.util.HashMap<>();
    public final List<Snapshot> snapshots = new ArrayList<>();
    /**
     * Decisions agent-core answered for the viewer, in the order they were asked (decision ID). The log writes a
     * priority decision only once its action was played, after the decisions asked while playing it.
     */
    public final List<Decision> decisions = new ArrayList<>();
    /** An event of the viewer's stream, by sequence number and, for a zone move, by the moved object's new ID. */
    public void addEvent(Event e) {
        events.put(e.getSeq(), e);
        if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE) {
            movesTo.put(e.getZoneMove().getId(), e);
        }
    }

    /** The viewer's hidden-state records in log order. */
    public final List<PrivilegedRecord> privileged = new ArrayList<>();
    /** The game end of the log (winner, reason, turns), or null when the log has none. */
    public magicdosa.protocol.v1.GameOver gameOver;
    public final Path file;

    private GameRecord(Path file, LogHeader header, int viewer) {
        this.file = file;
        this.header = header;
        this.viewer = viewer;
    }

    /** Live mode: an empty record that the stream fills as the game runs (no hidden state). */
    public static GameRecord live(LogHeader header, int viewer) {
        return new GameRecord(null, header, viewer);
    }

    public static List<LogRecord> read(Path file) throws IOException {
        List<LogRecord> out = new ArrayList<>();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                out.add(r);
            }
        }
        return out;
    }

    /** The game from the point of view of {@code viewer} (an agent seat of the log). */
    public static GameRecord of(Path file, List<LogRecord> records, int viewer) {
        GameRecord g = new GameRecord(file, records.get(0).getHeader(), viewer);
        for (int i = 0; i < records.size(); i++) {
            LogRecord r = records.get(i);
            switch (r.getRecordCase()) {
                case EVENT -> {
                    if (r.getEvent().getViewerSeat() == viewer) {
                        g.addEvent(r.getEvent());
                    }
                }
                case SNAPSHOT -> {
                    if (r.getSnapshot().getSeat() == viewer) {
                        g.snapshots.add(new Snapshot(i, r.getSnapshot()));
                    }
                }
                case DECISION -> {
                    DecisionRecord d = r.getDecision();
                    if (d.hasRequest() && d.hasResponse() && d.getRequest().getSeat() == viewer) {
                        g.decisions.add(new Decision(i, d));
                    }
                }
                case PRIVILEGED -> {
                    if (r.getPrivileged().getSeat() == viewer) {
                        g.privileged.add(r.getPrivileged());
                    }
                }
                case GAME_OVER -> g.gameOver = r.getGameOver().toBuilder().clearPrivileged().build();
                default -> { }
            }
        }
        g.decisions.sort(java.util.Comparator.comparingLong(d -> d.record().getRequest().getDecisionId()));
        return g;
    }

    /** The hidden state recorded at {@code seq} (the last one with that sequence number), or null. */
    /** The first hidden-state record after {@code seq} (records are read in stream order), or null. */
    public PrivilegedRecord privilegedAfter(long seq) {
        int lo = 0;
        int hi = privileged.size() - 1;
        PrivilegedRecord out = null;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (privileged.get(mid).getSeq() > seq) {
                out = privileged.get(mid);
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return out;
    }

    public PrivilegedRecord privilegedAt(long seq) {
        PrivilegedRecord out = null;
        for (PrivilegedRecord p : privileged) {
            if (p.getSeq() == seq) {
                out = p;
            }
        }
        return out;
    }
}
