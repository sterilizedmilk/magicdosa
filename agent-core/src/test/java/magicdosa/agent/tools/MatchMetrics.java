package magicdosa.agent.tools;

import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Match-level metrics over game logs (2026-12-17 coordinator request, user-approved). <b>Observation only: never a
 * training signal or reward.</b> Every seat is counted under its own deck, read from each game's log header (the seat
 * the deck sat in), so runs that mix matchups or switch seats (special training, handicap measurements) count right.
 *
 * <pre>MatchMetrics --label NAME [--sides] [--fixed-seats] [--out report.md] &lt;log dir or file&gt;...</pre>
 *
 * <ol>
 *   <li><b>Time-limit games</b> (end reason TIME, the match clock; TIMEOUT, the engine's step limit, apart): counted on
 *       their own, never as a loss of both. Each gets the side that was ahead: the seats' last valued decisions (search
 *       root value, else the logged value head), each in its own view, averaged into seat 0's chance
 *       ({@code (v0 + 1 - v1) / 2}, one seat's value alone when the other has none); ahead above 0.55, behind below
 *       0.45, else even.</li>
 *   <li><b>Game number</b>: win rate in games 1, 2 and 3 of a Bo3 match (decided games; time-limit games apart).</li>
 *   <li><b>Play or draw</b>: the PLAY_OR_DRAW decisions by game number, whether the chooser lost the previous game, the
 *       choice and the chooser's result.</li>
 *   <li><b>Mulligans</b>: win rate by the seat's mulligans in the game (voluntary, from its MULLIGAN decisions, plus the
 *       handicap's forced ones from the header).</li>
 *   <li><b>Sideboarding</b>: games 2–3 against game 1, and games 2–3 with and without a swap (SIDEBOARD decisions
 *       answered with a swap).</li>
 *   <li><b>Closing failure</b>: seat-games whose search root value reached 0.9 at least once, and the share of them the
 *       seat lost or drew.</li>
 * </ol>
 */
public final class MatchMetrics {
    public static final double CONFIDENT = 0.9;
    public static final double AHEAD = 0.55;

    private MatchMetrics() {}

    /** One seat in one game. */
    public record SeatGame(String matchId, int gameNumber, int seat, String deck, String opponent, String side,
                           Result result, GameEndReason reason, String timeLimitLead, int mulligans, int swaps,
                           boolean confident, Boolean choseToPlay, Result previous) {}

    public enum Result { WIN, LOSS, DRAW }

    /** The value a decision step logged for its seat: the search's root value, else the value head's, else NaN. */
    public static double value(DecisionStep st) {
        if (st.getMethod().hasRan()) {
            return st.getMethod().getRan().getRootValue();
        }
        return st.getDiagnostics().hasValue() ? st.getDiagnostics().getValue() : Double.NaN;
    }

    /** Each seat's last logged value in its own view (NaN when it logged none). */
    public static double[] lastValues(List<LogRecord> records) {
        double[] last = {Double.NaN, Double.NaN};
        for (LogRecord r : records) {
            if (!r.hasDecision()) {
                continue;
            }
            int seat = r.getDecision().getRequest().getSeat();
            for (DecisionStep st : r.getDecision().getResponse().getStepsList()) {
                double v = value(st);
                if (!Double.isNaN(v) && seat < 2) {
                    last[seat] = v;
                }
            }
        }
        return last;
    }

    /** "ahead", "behind" or "even" for {@code seat} from both seats' last values; "unknown" without any. */
    public static String lead(double[] last, int seat) {
        double v0 = last[0];
        double v1 = last[1];
        double p0;
        if (!Double.isNaN(v0) && !Double.isNaN(v1)) {
            p0 = (v0 + 1 - v1) / 2;
        } else if (!Double.isNaN(v0)) {
            p0 = v0;
        } else if (!Double.isNaN(v1)) {
            p0 = 1 - v1;
        } else {
            return "unknown";
        }
        double p = seat == 0 ? p0 : 1 - p0;
        return p > AHEAD ? "ahead" : p < 1 - AHEAD ? "behind" : "even";
    }

    public static boolean timeLimit(GameEndReason r) {
        return r == GameEndReason.GAME_END_REASON_TIME;
    }

    /** The seats of one game; empty without a game-over record. {@code previous}: seat -> its result in game n-1. */
    public static List<SeatGame> game(List<LogRecord> records, Path file, boolean fixedSeats, Map<Integer, Result> previous) {
        LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst()
            .orElse(LogHeader.getDefaultInstance());
        GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst().orElse(null);
        if (over == null) {
            return List.of();
        }
        double[] last = lastValues(records);
        Map<Integer, Integer> mulligans = new HashMap<>();
        Map<Integer, Integer> swaps = new HashMap<>();
        Map<Integer, Boolean> play = new HashMap<>();
        Set<Integer> confident = new HashSet<>();
        for (LogRecord r : records) {
            if (!r.hasDecision() || r.getDecision().getResponse().getChosenCount() == 0) {
                continue;
            }
            DecisionRecord d = r.getDecision();
            DecisionRequest q = d.getRequest();
            int seat = q.getSeat();
            int chosen = d.getResponse().getChosen(0);
            if (chosen < q.getCandidatesCount()) {
                var c = q.getCandidates(chosen);
                if (q.getType() == DecisionType.DECISION_TYPE_MULLIGAN && !c.getKeep()) {
                    mulligans.merge(seat, 1, Integer::sum);
                } else if (q.getType() == DecisionType.DECISION_TYPE_SIDEBOARD && c.hasSideboardSwap()) {
                    swaps.merge(seat, 1, Integer::sum);
                } else if (q.getType() == DecisionType.DECISION_TYPE_PLAY_OR_DRAW) {
                    play.put(seat, c.getPlay());
                }
            }
            for (DecisionStep st : d.getResponse().getStepsList()) {
                if (st.getMethod().hasRan() && st.getMethod().getRan().getRootValue() >= CONFIDENT) {
                    confident.add(seat);
                }
            }
        }
        List<SeatGame> out = new ArrayList<>();
        for (int seat : h.getAgentSeatsList()) {
            Result res = !over.hasWinnerSeat() ? Result.DRAW : over.getWinnerSeat() == seat ? Result.WIN : Result.LOSS;
            int forced = seat < h.getForcedMulligansCount() ? h.getForcedMulligans(seat) : 0;
            out.add(new SeatGame(h.getMatchId(), h.getGameNumber(), seat, deck(h, seat), deck(h, 1 - seat),
                file == null ? "?" : BehaviorMetrics.side(file, seat, fixedSeats), res, over.getReason(),
                timeLimit(over.getReason()) ? lead(last, seat) : "", mulligans.getOrDefault(seat, 0) + forced,
                swaps.getOrDefault(seat, 0), confident.contains(seat), play.get(seat), previous.get(seat)));
        }
        return out;
    }

    static String deck(LogHeader h, int seat) {
        return h.getPlayersList().stream().filter(p -> p.getSeat() == seat).map(p -> p.getDeckName()).findFirst().orElse("?");
    }

    // --- tables ---------------------------------------------------------------------------------------------------

    /** W / L / D counts. */
    static final class Wld {
        int w, l, d;

        void add(Result r) {
            switch (r) {
                case WIN -> w++;
                case LOSS -> l++;
                case DRAW -> d++;
            }
        }

        int n() {
            return w + l + d;
        }

        String cell() {
            return n() == 0 ? "-" : String.format(Locale.ROOT, "%.1f%% (%d-%d-%d)", 100.0 * w / n(), w, l, d);
        }
    }

    static String pct(int k, int n) {
        return n == 0 ? "-" : String.format(Locale.ROOT, "%.1f%% (%d/%d)", 100.0 * k / n, k, n);
    }

    /** The report's sections, grouped by {@code key} (deck, or deck and side). */
    public static List<String> report(String label, List<SeatGame> seats, boolean bySide) {
        java.util.function.Function<SeatGame, String> key = s -> bySide ? s.deck() + " | side " + s.side() : s.deck();
        String head = bySide ? "| deck | side " : "| deck ";
        String sep = bySide ? "| --- | --- " : "| --- ";
        List<String> out = new ArrayList<>();
        out.add("## " + label);
        out.add("");
        out.add("Seat-games " + seats.size() + ". Every seat under its own deck (log header). W-L-D counts; win % over all"
            + " counted games. Observation only. Definitions: MatchMetrics.java.");

        // 1. time limit
        out.add("");
        out.add("### Time-limit games (end reason TIME)");
        out.add("");
        out.add(head + "| seat-games | time limit | ahead | even | behind | unknown | other results W-L-D (decided only) |");
        out.add(sep + "| ---: | ---: | ---: | ---: | ---: | ---: | ---: |");
        Map<String, List<SeatGame>> byKey = group(seats, key);
        byKey.put(bySide ? "all | all" : "all", seats);
        byKey.forEach((k, list) -> {
            List<SeatGame> tl = list.stream().filter(s -> timeLimit(s.reason())).toList();
            Wld other = new Wld();
            list.stream().filter(s -> !timeLimit(s.reason())).forEach(s -> other.add(s.result()));
            out.add("| " + k + " | " + list.size() + " | " + pct(tl.size(), list.size()) + " | "
                + count(tl, "ahead") + " | " + count(tl, "even") + " | " + count(tl, "behind") + " | "
                + count(tl, "unknown") + " | " + other.cell() + " |");
        });

        // 2. game number
        out.add("");
        out.add("### Win rate by game number (time-limit games left out)");
        out.add("");
        out.add(head + "| game 1 | game 2 | game 3 |");
        out.add(sep + "| ---: | ---: | ---: |");
        byKey.forEach((k, list) -> {
            Wld[] g = {new Wld(), new Wld(), new Wld()};
            list.stream().filter(s -> !timeLimit(s.reason()) && s.gameNumber() >= 1 && s.gameNumber() <= 3)
                .forEach(s -> g[s.gameNumber() - 1].add(s.result()));
            out.add("| " + k + " | " + g[0].cell() + " | " + g[1].cell() + " | " + g[2].cell() + " |");
        });
        Map<String, List<SeatGame>> byMatchup = group(seats, s -> s.deck() + " vs " + s.opponent());
        out.add("");
        out.add("| matchup | game 1 | game 2 | game 3 |");
        out.add("| --- | ---: | ---: | ---: |");
        byMatchup.forEach((k, list) -> {
            Wld[] g = {new Wld(), new Wld(), new Wld()};
            list.stream().filter(s -> !timeLimit(s.reason()) && s.gameNumber() >= 1 && s.gameNumber() <= 3)
                .forEach(s -> g[s.gameNumber() - 1].add(s.result()));
            out.add("| " + k + " | " + g[0].cell() + " | " + g[1].cell() + " | " + g[2].cell() + " |");
        });

        // 3. play or draw
        out.add("");
        out.add("### Play or draw (the seat's PLAY_OR_DRAW decisions; its result in that game)");
        out.add("");
        out.add(head + "| game 1: play | game 1: draw | games 2–3, lost the last game: play | ... draw | games 2–3, other: play | ... draw |");
        out.add(sep + "| ---: | ---: | ---: | ---: | ---: | ---: |");
        byKey.forEach((k, list) -> {
            Wld[] c = new Wld[6];
            for (int i = 0; i < 6; i++) {
                c[i] = new Wld();
            }
            for (SeatGame s : list) {
                if (s.choseToPlay() == null) {
                    continue;
                }
                int base = s.gameNumber() <= 1 ? 0 : s.previous() == Result.LOSS ? 2 : 4;
                c[base + (s.choseToPlay() ? 0 : 1)].add(s.result());
            }
            StringBuilder b = new StringBuilder("| " + k);
            for (Wld w : c) {
                b.append(" | ").append(w.n() == 0 ? "-" : w.n() + ": " + w.cell());
            }
            out.add(b + " |");
        });

        // 4. mulligans
        out.add("");
        out.add("### Win rate by mulligans taken (voluntary + forced)");
        out.add("");
        out.add(head + "| 0 | 1 | 2 | 3+ |");
        out.add(sep + "| ---: | ---: | ---: | ---: |");
        byKey.forEach((k, list) -> {
            Wld[] m = {new Wld(), new Wld(), new Wld(), new Wld()};
            list.stream().filter(s -> !timeLimit(s.reason())).forEach(s -> m[Math.min(3, s.mulligans())].add(s.result()));
            out.add("| " + k + " | " + m[0].cell() + " | " + m[1].cell() + " | " + m[2].cell() + " | " + m[3].cell() + " |");
        });

        // 5. sideboarding
        out.add("");
        out.add("### Sideboarding (time-limit games left out)");
        out.add("");
        out.add(head + "| game 1 | games 2–3 | games 2–3 with a swap | games 2–3 without | mean swaps (games 2–3) |");
        out.add(sep + "| ---: | ---: | ---: | ---: | ---: |");
        byKey.forEach((k, list) -> {
            Wld g1 = new Wld();
            Wld later = new Wld();
            Wld swapped = new Wld();
            Wld kept = new Wld();
            int swaps = 0;
            for (SeatGame s : list) {
                if (timeLimit(s.reason())) {
                    continue;
                }
                if (s.gameNumber() <= 1) {
                    g1.add(s.result());
                } else {
                    later.add(s.result());
                    (s.swaps() > 0 ? swapped : kept).add(s.result());
                    swaps += s.swaps();
                }
            }
            out.add("| " + k + " | " + g1.cell() + " | " + later.cell() + " | " + swapped.cell() + " | " + kept.cell()
                + " | " + (later.n() == 0 ? "-" : String.format(Locale.ROOT, "%.2f", (double) swaps / later.n())) + " |");
        });

        // 6. closing failure
        out.add("");
        out.add("### Closing failure (search root value reached " + CONFIDENT + "; lost or drawn)");
        out.add("");
        out.add(head + "| seat-games | reached 0.9 | of those lost | drawn | of which time limit | closing failure |");
        out.add(sep + "| ---: | ---: | ---: | ---: | ---: | ---: |");
        byKey.forEach((k, list) -> {
            List<SeatGame> c = list.stream().filter(SeatGame::confident).toList();
            int lost = (int) c.stream().filter(s -> s.result() == Result.LOSS).count();
            int drawn = (int) c.stream().filter(s -> s.result() == Result.DRAW).count();
            int time = (int) c.stream().filter(s -> s.result() != Result.WIN && timeLimit(s.reason())).count();
            out.add("| " + k + " | " + list.size() + " | " + pct(c.size(), list.size()) + " | " + lost + " | " + drawn
                + " | " + time + " | " + pct(lost + drawn, c.size()) + " |");
        });
        return out;
    }

    private static String count(List<SeatGame> list, String lead) {
        return String.valueOf(list.stream().filter(s -> s.timeLimitLead().equals(lead)).count());
    }

    private static Map<String, List<SeatGame>> group(List<SeatGame> seats, java.util.function.Function<SeatGame, String> key) {
        Map<String, List<SeatGame>> m = new TreeMap<>();
        for (SeatGame s : seats) {
            m.computeIfAbsent(key.apply(s), k -> new ArrayList<>()).add(s);
        }
        return m;
    }

    // --- main -----------------------------------------------------------------------------------------------------

    public static void main(String[] args) throws IOException {
        String label = "run";
        Path out = null;
        boolean sides = false;
        boolean fixedSeats = false;
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--label" -> label = args[++i];
                case "--out" -> out = Path.of(args[++i]);
                case "--sides" -> sides = true;
                case "--fixed-seats" -> fixedSeats = true;
                default -> inputs.add(Path.of(args[i]));
            }
        }
        if (inputs.isEmpty()) {
            System.err.println("usage: MatchMetrics --label NAME [--sides] [--fixed-seats] [--out report.md] <log dir or file>...");
            System.exit(2);
        }
        List<Path> files = new ArrayList<>();
        for (Path in : inputs) {
            try (Stream<Path> s = Files.isDirectory(in) ? Files.walk(in) : Stream.of(in)) {
                s.filter(p -> p.toString().endsWith(".pb.gz")).forEach(files::add);
            }
        }
        // games of a match in game order, one log per game id (a crashed chunk's copy loses to the rerun's)
        Map<String, TreeMap<Integer, Path>> matches = new TreeMap<>();
        Set<String> ids = new HashSet<>();
        for (Path f : BehaviorMetrics.readingOrder(files)) {
            List<LogRecord> records = LogText.read(f);
            LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst()
                .orElse(LogHeader.getDefaultInstance());
            if (!h.getGameId().isEmpty() && !ids.add(h.getGameId())) {
                continue;
            }
            matches.computeIfAbsent(h.getMatchId(), k -> new TreeMap<>()).putIfAbsent(h.getGameNumber(), f);
        }
        List<SeatGame> seats = new ArrayList<>();
        for (var m : matches.values()) {
            Map<Integer, Result> previous = new HashMap<>();
            for (Path f : m.values()) {
                List<SeatGame> g = game(LogText.read(f), f, fixedSeats, previous);
                seats.addAll(g);
                previous = new HashMap<>();
                for (SeatGame s : g) {
                    previous.put(s.seat(), s.result());
                }
            }
        }
        List<String> lines = new ArrayList<>(report(label, seats, false));
        if (sides) {
            lines.add("");
            lines.addAll(report(label + " by side" + (fixedSeats ? " (fixed seats: side A in seat 0)" : " (side A in seat match % 2)"),
                seats, true));
        }
        lines.forEach(System.out::println);
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.write(out, lines, StandardCharsets.UTF_8);
        }
    }
}
