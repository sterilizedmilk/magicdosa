package magicdosa.runner.forge.tools;

import magicdosa.adapter.forge.MatchClock;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Offline match clock scan (user decision 2026-12-09; protocol 46): for every game log (*.pb.gz) under the given
 * folders one TSV row with the game's identity, result and, per turn, the decision events of both seats that the match
 * clock charges ({@link MatchClock#counts}), split into non-pass actions and priority passes. The clock for any costs
 * is computed from these rows by {@code match_clock.py} (E:\magicdosa-runs\metrics\tools\clock), so costs can be tried
 * without reading the logs again; {@link #clockSeconds} is the runner's own rule on the same rows.
 *
 * Events are read from one stream (the lowest agent seat's); every seat's public actions are in every stream.
 *
 * Usage: MatchClockScan out.tsv folder...
 */
public final class MatchClockScan {
    private MatchClockScan() {
    }

    public static void main(String[] args) throws IOException {
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(Path.of(args[0]), StandardCharsets.UTF_8))) {
            w.println("file\tmatch_id\tgame_number\tagent_seats\tdecks\tkinds\twinner\treason\tturns\tend\tactions0\tactions1"
                + "\tpasses0\tpasses1\tper_turn");
            for (int i = 1; i < args.length; i++) {
                List<Path> files;
                try (Stream<Path> s = Files.walk(Path.of(args[i]))) {
                    files = s.filter(p -> p.getFileName().toString().endsWith(".pb.gz")).sorted().collect(Collectors.toList());
                }
                for (Path f : files) {
                    try {
                        w.println(row(f));
                    } catch (RuntimeException e) {
                        System.err.println("skip " + f + ": " + e);
                    }
                }
                System.err.println(args[i] + ": " + files.size() + " logs");
            }
        }
    }

    /** A game log's records; a log cut off while being written yields the records before the cut. */
    public static List<LogRecord> read(Path f) throws IOException {
        List<LogRecord> out = new ArrayList<>();
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(f));
             InputStream in = f.toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                out.add(r);
            }
        } catch (EOFException | com.google.protobuf.InvalidProtocolBufferException e) {
            // truncated: keep what was read
        }
        return out;
    }

    /** Per turn {non-pass actions, passes} of both seats, the events the clock charges. */
    public static TreeMap<Integer, int[]> perTurn(List<LogRecord> records) {
        LogHeader h = header(records);
        int viewer = h.getAgentSeatsList().stream().mapToInt(Integer::intValue).min().orElse(0);
        TreeMap<Integer, int[]> perTurn = new TreeMap<>();
        for (LogRecord r : records) {
            if (!r.hasEvent() || r.getEvent().getViewerSeat() != viewer || !MatchClock.counts(r.getEvent())) {
                continue;
            }
            Event e = r.getEvent();
            int[] c = perTurn.computeIfAbsent(e.getTurn(), k -> new int[2]);
            c[e.getBodyCase() == Event.BodyCase.PASS_PRIORITY ? 1 : 0]++;
        }
        return perTurn;
    }

    /** The match clock's charge for one game: per turn min(cap, per decision x decisions), as match_clock.py computes it. */
    public static double clockSeconds(Map<Integer, int[]> perTurn, double perDecision, double turnCap) {
        double s = 0;
        for (int[] c : perTurn.values()) {
            s += Math.min(turnCap, perDecision * (c[0] + c[1]));
        }
        return s;
    }

    private static LogHeader header(List<LogRecord> records) {
        return records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst()
            .orElse(LogHeader.getDefaultInstance());
    }

    private static int seatOf(Event e) {
        return switch (e.getBodyCase()) {
            case PASS_PRIORITY -> e.getPassPriority().getSeat();
            case PLAY_LAND -> e.getPlayLand().getSeat();
            case CAST_SPELL -> e.getCastSpell().getSeat();
            case ACTIVATE_ABILITY -> e.getActivateAbility().getSeat();
            case DECLARE_ATTACKERS -> e.getDeclareAttackers().getSeat();
            case DECLARE_BLOCKERS -> e.getDeclareBlockers().getSeat();
            case RESOLUTION_CHOICE -> e.getResolutionChoice().getSeat();
            case TRIGGER_ORDER -> e.getTriggerOrder().getSeat();
            case MULLIGAN -> e.getMulligan().getSeat();
            case BOTTOM_CARDS -> e.getBottomCards().getSeat();
            case PLAY_OR_DRAW -> e.getPlayOrDraw().getSeat();
            default -> 0;
        };
    }

    static String row(Path f) throws IOException {
        List<LogRecord> records = read(f);
        LogHeader h = header(records);
        GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst().orElse(null);
        boolean aborted = records.stream().anyMatch(LogRecord::hasAborted);
        int viewer = h.getAgentSeatsList().stream().mapToInt(Integer::intValue).min().orElse(0);
        int[] actions = new int[2];
        int[] passes = new int[2];
        int maxTurn = 0;
        for (LogRecord r : records) {
            if (r.hasEvent() && r.getEvent().getViewerSeat() == viewer) {
                Event e = r.getEvent();
                maxTurn = Math.max(maxTurn, e.getTurn());
                if (MatchClock.counts(e)) {
                    int s = Math.min(1, seatOf(e));
                    if (e.getBodyCase() == Event.BodyCase.PASS_PRIORITY) {
                        passes[s]++;
                    } else {
                        actions[s]++;
                    }
                }
            }
        }
        String end = over != null ? "over" : aborted ? "aborted" : "cut";
        String winner = over == null ? "" : over.hasWinnerSeat() ? Integer.toString(over.getWinnerSeat()) : "draw";
        String reason = over == null ? "" : over.getReason().name().replace("GAME_END_REASON_", "");
        int turns = over != null && over.getTurns() > 0 ? over.getTurns() : maxTurn;
        String pt = perTurn(records).entrySet().stream().map(x -> x.getKey() + ":" + x.getValue()[0] + "/" + x.getValue()[1])
            .collect(Collectors.joining(";"));
        String seats = h.getAgentSeatsList().stream().map(String::valueOf).collect(Collectors.joining(","));
        String decks = h.getPlayersList().stream().sorted(java.util.Comparator.comparingInt(p -> p.getSeat()))
            .map(p -> p.getDeckName()).collect(Collectors.joining(" | "));
        return String.join("\t", f.toString(), h.getMatchId(), Integer.toString(h.getGameNumber()), seats, decks,
            String.join(" | ", h.getPlayerKindsList()), winner, reason, Integer.toString(turns), end,
            Integer.toString(actions[0]), Integer.toString(actions[1]), Integer.toString(passes[0]),
            Integer.toString(passes[1]), pt);
    }
}
