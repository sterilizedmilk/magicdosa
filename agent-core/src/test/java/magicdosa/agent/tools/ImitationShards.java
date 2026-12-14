package magicdosa.agent.tools;

import magicdosa.adapter.forge.MatchClock;
import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.ShardWriter;
import magicdosa.agent.encoder.Vocab;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.StepCandidate;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

/**
 * Offline converter (2026-11-25 planning decision, phase-4 generation-0 initialisation only): game logs of the decision
 * layer gates (Forge AI answering the agent seat's requests: fin3-layer, fin4-layer) to Arrow shards in the encoder's
 * current schema, tagged {@code source=imitation:forge-ai} so they can be kept apart from search data. No game is
 * played again: a log holds every request (observation and candidates), every answer, the privileged records and the
 * game end, which is what {@link ShardWriter} takes. An answer the log recorded as Forge AI's (an intended delegation)
 * carries no steps of its own; its steps are rebuilt from the chosen candidates (one per pick, then "done" where the
 * selection may stop, the order the random policy uses), with the delegation as the decider, so a loader takes the
 * label from it and never mistakes it for a search target. Requests without a request body (delegations noted inside
 * another answer) are left out.
 *
 * <p>{@code --boundary} (shard schema 12, 2026-12-04 F4): each game is also replayed in a shadow game per agent seat
 * (verification ①: {@link magicdosa.agent.shadow.ShadowGame}, the log's own hidden cards, nothing searched), and the
 * seat's turn-boundary headers it builds at every turn start are written as value-only rows after the decision rows,
 * the rows live shards get from the live shadow. Metadata {@code boundary_rows} (per seat) and
 * {@code boundary_shadow_error} (a replay that stopped early: its rows up to there are kept).
 *
 * <p>Encoder 12 re-encoding (2026-12-13): {@code --source TAG} tags shards of other logs (self-play, benches; default
 * {@value #SOURCE}); with another tag the shard's policy and model metadata come from the log header. The logs are
 * converted per match ({@code <match>-g<n>} in one folder, games in order) so that the match clock of protocol 46-48
 * logs, which ran but was not in the observation, is rebuilt into each request ({@link MatchClockRebuild};
 * {@code --clock auto}, the default). {@code --clock check} rebuilds it for protocol 49+ logs too and counts requests
 * whose logged clock differs (no shard is written); {@code --clock off} leaves requests as logged. A match with a
 * missing game, or a log older than protocol 46 (no clock ran), keeps no clock (known 0); metadata {@code clock}
 * says which: logged, rebuilt, none, gap. {@code --clock-limit-minutes} (default 50) as the run's
 * {@code magicdosa.matchClock.limitMinutes}.
 *
 * <pre>ImitationShards &lt;log root&gt; &lt;out dir&gt; [processes-in-parallel, default 1] [--boundary] [--source TAG]
 *     [--clock auto|check|off] [--clock-limit-minutes 50]</pre>
 */
public final class ImitationShards {
    public static final String SOURCE = "imitation:forge-ai";

    private ImitationShards() {
    }

    /** First protocol whose runner charged the match clock (it reached the observation in 49). */
    static final int CLOCK_FIRST_PROTOCOL = 46;
    static final int CLOCK_IN_OBSERVATION = 49;

    private static String option(String[] args, String name, String fallback) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (args[i].equals(name)) {
                return args[i + 1];
            }
        }
        return fallback;
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path out = Path.of(args[1]);
        int threads = args.length > 2 && !args[2].startsWith("--") ? Integer.parseInt(args[2]) : 1;
        boolean boundary = java.util.Arrays.asList(args).contains("--boundary");
        String source = option(args, "--source", SOURCE);
        String clockMode = option(args, "--clock", "auto");
        if (!List.of("auto", "check", "off").contains(clockMode)) {
            throw new IllegalArgumentException("--clock auto|check|off: " + clockMode);
        }
        double limit = Double.parseDouble(option(args, "--clock-limit-minutes", "50")) * 60;
        magicdosa.adapter.forge.CardKeys keys = null;
        if (boundary) {
            System.setProperty("java.awt.headless", "true");
            System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
            forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
            forge.model.FModel.initialize(null, null);
            keys = magicdosa.adapter.forge.CardKeys.load();
        }
        magicdosa.adapter.forge.CardKeys shadowKeys = keys;
        List<Path> files;
        try (var s = Files.walk(root)) {
            files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().collect(Collectors.toList());
        }
        Vocab vocab = Vocab.load();
        long t0 = System.nanoTime(); // measurement only
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<List<long[]>>> results = new ArrayList<>();
        Options options = new Options(source, clockMode, limit);
        for (List<Path> match : matches(files)) {
            results.add(pool.submit(() -> convertMatch(match, out, vocab, shadowKeys, options)));
        }
        long games = 0, decisions = 0, rebuilt = 0, skipped = 0, failed = 0, boundaryRows = 0, shadowErrors = 0;
        long clockStamped = 0, clockDiffer = 0;
        Map<String, Integer> errors = new TreeMap<>();
        for (int i = 0; i < results.size(); i++) {
            try {
                for (long[] r : results.get(i).get()) {
                    if (r == null) {
                        failed++;
                        continue;
                    }
                    games++;
                    decisions += r[0];
                    rebuilt += r[1];
                    skipped += r[2];
                    boundaryRows += r[3];
                    shadowErrors += r[4];
                    clockStamped += r[5];
                    clockDiffer += r[6];
                }
            } catch (Exception e) {
                failed++;
                errors.merge(String.valueOf(e.getCause()), 1, Integer::sum);
            }
        }
        pool.shutdown();
        System.out.printf("IMITATION shards: games %d, failed %d, decisions %d (steps rebuilt for %d), skipped %d, %.1f s, oov %d%n",
            games, failed, decisions, rebuilt, skipped, (System.nanoTime() - t0) / 1e9, vocab.oovCount());
        if (boundary) {
            System.out.printf("IMITATION boundary rows: %d (%.1f per game), shadow replays stopped early: %d%n",
                boundaryRows, boundaryRows / (double) Math.max(games, 1), shadowErrors);
        }
        System.out.printf("IMITATION match clock (%s): requests stamped %d, logged clock differs %d%n", clockMode,
            clockStamped, clockDiffer);
        errors.forEach((k, v) -> System.out.println("  error " + v + "x " + k));
    }

    /** Re-encoding options: shard source tag, clock mode (auto, check, off), clock limit in seconds. */
    record Options(String source, String clock, double limitSeconds) {
        static final Options IMITATION = new Options(SOURCE, "off", MatchClock.LIMIT_SECONDS);
    }

    /** The match key of a log: its folder and its file name without {@code -g<n>.pb.gz}. */
    static String matchKey(Path log) {
        String name = log.getFileName().toString().replaceFirst("\\.pb\\.gz$", "");
        int g = name.lastIndexOf("-g");
        return log.getParent() + "/" + (g > 0 ? name.substring(0, g) : name);
    }

    /** The game number of a log from its file name ({@code -g<n>}); 0 when it has none. */
    static int gameOf(Path log) {
        String name = log.getFileName().toString().replaceFirst("\\.pb\\.gz$", "");
        int g = name.lastIndexOf("-g");
        try {
            return g > 0 ? Integer.parseInt(name.substring(g + 2)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The logs grouped by match, each group in game order. */
    static List<List<Path>> matches(List<Path> files) {
        Map<String, List<Path>> by = new TreeMap<>();
        for (Path f : files) {
            by.computeIfAbsent(matchKey(f), k -> new ArrayList<>()).add(f);
        }
        List<List<Path>> out = new ArrayList<>();
        for (List<Path> g : by.values()) {
            g.sort(java.util.Comparator.comparingInt(ImitationShards::gameOf));
            out.add(g);
        }
        return out;
    }

    /**
     * One match's logs in game order; per game the result of {@link #convert} (null for a game that failed). The match
     * clock is carried across the games (Options.clock auto / check).
     */
    static List<long[]> convertMatch(List<Path> logs, Path out, Vocab vocab, magicdosa.adapter.forge.CardKeys shadowKeys,
                                     Options options) {
        List<long[]> res = new ArrayList<>();
        MatchClockRebuild clock = options.clock().equals("off") ? null : new MatchClockRebuild(options.limitSeconds());
        boolean gap = false;
        for (int i = 0; i < logs.size(); i++) {
            gap |= gameOf(logs.get(i)) != i + 1;
            try {
                res.add(convert(logs.get(i), out, vocab, shadowKeys, options, gap ? null : clock));
            } catch (Exception e) {
                System.err.println("failed " + logs.get(i) + ": " + e);
                res.add(null);
                gap = true; // the later games' clock would miss this game's charges
            }
        }
        return res;
    }

    /** One game: {decisions, decisions whose steps were rebuilt, records left out}. */
    static long[] convert(Path log, Path out, ShardWriter writer) throws Exception {
        return convert(log, out, writer, null);
    }

    static long[] convert(Path log, Path out, ShardWriter writer, magicdosa.adapter.forge.CardKeys shadowKeys)
            throws Exception {
        return convert(log, out, null, writer, shadowKeys, Options.IMITATION, null);
    }

    private static long[] convert(Path log, Path out, Vocab vocab, magicdosa.adapter.forge.CardKeys shadowKeys,
                                  Options options, MatchClockRebuild clock) throws Exception {
        return convert(log, out, vocab, null, shadowKeys, options, clock);
    }

    /**
     * One game: {decisions, decisions whose steps were rebuilt, records left out, boundary rows, shadow replays stopped
     * early, requests stamped with a rebuilt clock, requests whose logged clock differs from the rebuilt one};
     * {@code shadowKeys} non-null: with the agent seats' turn-boundary rows (shard schema 12). {@code writer} null: one
     * is made from {@code vocab} and the log header. {@code clock} null: no clock is rebuilt (off, or a gap in the match).
     */
    private static long[] convert(Path log, Path out, Vocab vocab, ShardWriter writer,
                                  magicdosa.adapter.forge.CardKeys shadowKeys, Options options, MatchClockRebuild clock)
            throws Exception {
        List<LogRecord> all = new ArrayList<>();
        LogHeader header = null;
        List<ShardWriter.Decided> decided = new ArrayList<>();
        List<PrivilegedRecord> privileged = new ArrayList<>();
        GameOver over = null;
        long rebuilt = 0, skipped = 0;
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(log)))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                all.add(r);
                switch (r.getRecordCase()) {
                    case HEADER -> header = r.getHeader();
                    case DECISION -> {
                        DecisionRecord d = r.getDecision();
                        if (!d.hasRequest() || d.getRequest().getCandidatesCount() == 0 || !d.hasResponse()) {
                            skipped++;
                            continue;
                        }
                        DecisionResponse resp = d.getResponse();
                        if (needsSteps(resp)) {
                            resp = withSteps(d.getRequest(), resp, d.getDecider());
                            rebuilt++;
                        }
                        decided.add(new ShardWriter.Decided(d.getRequest(), resp));
                    }
                    case PRIVILEGED -> privileged.add(r.getPrivileged());
                    case GAME_OVER -> over = r.getGameOver();
                    default -> { }
                }
            }
        }
        if (header == null || over == null) {
            throw new IllegalStateException(log + ": no header or no game end");
        }
        long stamped = 0, differ = 0;
        String clockMeta = "off";
        if (!options.clock().equals("off")) {
            int protocol = header.getProtocolVersion();
            if (protocol < CLOCK_FIRST_PROTOCOL) {
                clockMeta = "none";
            } else if (clock == null) {
                clockMeta = "gap";
            } else {
                List<DecisionRequest> asked = new ArrayList<>();
                for (ShardWriter.Decided d : decided) {
                    asked.add(d.request());
                }
                Map<DecisionRequest, magicdosa.protocol.v1.MatchClockState> states = clock.game(header.getGameNumber(), all,
                    asked, header.getAgentSeatsList());
                boolean logged = protocol >= CLOCK_IN_OBSERVATION;
                clockMeta = logged ? "logged" : "rebuilt";
                List<ShardWriter.Decided> stampedList = new ArrayList<>();
                for (ShardWriter.Decided d : decided) {
                    magicdosa.protocol.v1.MatchClockState st = states.get(d.request());
                    if (logged) {
                        if (st != null && !st.equals(d.request().getObservation().getMatch().getClock())) {
                            differ++;
                        }
                        stampedList.add(d);
                    } else {
                        stamped += st != null ? 1 : 0;
                        stampedList.add(st == null ? d : new ShardWriter.Decided(MatchClockRebuild.stamped(d.request(), st),
                            d.response()));
                    }
                }
                decided = stampedList;
            }
            if (options.clock().equals("check")) {
                return new long[] {decided.size(), rebuilt, skipped, 0, 0, stamped, differ};
            }
        }
        if (writer == null) {
            boolean imitation = options.source().equals(SOURCE);
            writer = new ShardWriter(new Encoder(vocab), out, imitation ? ShardWriter.NO_MODEL : header.getModelVersion(),
                imitation ? "forge-ai (decision layer)" : String.join(" | ", header.getPlayerKindsList()));
        }
        Hello hello = Hello.newBuilder().setProtocolVersion(header.getProtocolVersion()).setAdapter(header.getAdapter())
            .setEngineVersion(header.getEngineVersion()).setGameId(header.getGameId()).setMode(header.getMode())
            .addAllAgentSeats(header.getAgentSeatsList()).setMatchId(header.getMatchId())
            .setGameNumber(header.getGameNumber()).build();
        GameOver withPrivileged = over.toBuilder().clearPrivileged().addAllPrivileged(privileged).build();
        Map<String, String> meta = new TreeMap<>(Map.of("source", options.source(), "teacher", header.getModelVersion(),
            "clock", clockMeta,
            "log_protocol_version", String.valueOf(header.getProtocolVersion()),
            "log_encoder_version", String.valueOf(header.getEncoderVersion()), "log", log.getFileName().toString()));
        List<DecisionRequest> boundaries = new ArrayList<>();
        long errors = 0;
        if (shadowKeys != null) {
            List<LogRecord> records = magicdosa.agent.shadow.GameRecord.read(log);
            List<String> perSeat = new ArrayList<>();
            List<String> stopped = new ArrayList<>();
            for (int seat : header.getAgentSeatsList()) {
                magicdosa.agent.shadow.ShadowGame.Result res = new magicdosa.agent.shadow.ShadowGame(
                    magicdosa.agent.shadow.GameRecord.of(log, records, seat), shadowKeys, false, false).run();
                for (byte[] b : res.boundaryHeaders.values()) {
                    boundaries.add(DecisionRequest.parseFrom(b));
                }
                perSeat.add(seat + ":" + res.boundaryHeaders.size());
                if (res.error != null) {
                    errors++;
                    stopped.add(seat + ":" + (res.error.length() > 120 ? res.error.substring(0, 120) : res.error));
                }
            }
            meta.put("boundary_rows", String.join(",", perSeat));
            meta.put("boundary_shadow_error", String.join(" | ", stopped));
        }
        // shard schema 19: the opponent next-action labels from each agent seat's logged event stream
        Map<Integer, List<ShardWriter.OppAction>> oppActions = new java.util.HashMap<>();
        for (int seat : header.getAgentSeatsList()) {
            oppActions.put(seat, new ArrayList<>());
        }
        for (LogRecord r : all) {
            if (r.hasEvent() && oppActions.containsKey(r.getEvent().getViewerSeat())) {
                ShardWriter.OppAction a = writer.oppAction(r.getEvent());
                if (a != null) {
                    oppActions.get(r.getEvent().getViewerSeat()).add(a);
                }
            }
        }
        writer.write(hello, decided, boundaries, withPrivileged, meta, oppActions);
        return new long[] {decided.size(), rebuilt, skipped, boundaries.size(), errors, stamped, differ};
    }

    /** {@link ShardWriter#needsSteps}. */
    static boolean needsSteps(DecisionResponse r) {
        return ShardWriter.needsSteps(r);
    }

    /** {@link ShardWriter#withSteps}, with the log record's decider when the response names none. */
    static DecisionResponse withSteps(DecisionRequest q, DecisionResponse r, Decider decider) {
        DecisionResponse in = r;
        if ((r.getStepsCount() == 0 || r.getSteps(0).getDecider() == Decider.DECIDER_UNSPECIFIED)
                && decider != Decider.DECIDER_UNSPECIFIED) {
            in = r.toBuilder().clearSteps().addSteps(DecisionStep.newBuilder().setDecider(decider)
                .setSubstituted(r.getStepsCount() > 0 && r.getSteps(0).getSubstituted())).build(); // audit S4 marker kept
        }
        return ShardWriter.withSteps(q, in);
    }
}
