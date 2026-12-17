package magicdosa.agent.shadow;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Measurement only (docs/stop-net.md): searches recorded roots again, from the same shadow state, under several turn
 * playout settings, and with {@code trace} writes the stop net's training rows ({@link ForgeSearchGame#STOP_TRACE}).
 * <p>
 * {@code StopProbe <perCandidate> <multiplier> <variants> <roots file> <out.tsv>}: a roots line is
 * {@code <log.pb.gz> <seat> <decision id>,...}; a variant is
 * {@code <name>:<cap, 0 none>:<any|quiet>:<stop net .onnx beside -DstopNets|trace|->:<threshold>:<budget multiplier>:<seed salt>},
 * comma separated. Lines: {@code #} per search (CPU ms, counts), {@code C} per root candidate, {@code T} per request of a
 * traced simulation (simulation, request, end value, value here, features, the state in thousandths where asked), {@code P}
 * per simulation (its T number or -1, value, then node/actions offered/action of its tree path). A game's lines are written when it is done.
 */
public final class StopProbe {
    record Variant(String name, int cap, boolean quiet, boolean trace, magicdosa.agent.model.Stopper stop, double mult, long salt) {
        static Variant of(String s) {
            String[] p = s.split(":");
            magicdosa.agent.model.Stopper net = p[3].equals("trace") || p[3].equals("-") ? null
                : new At(new magicdosa.agent.model.StopNet(Path.of(System.getProperty("stopNets"), p[3])), Double.parseDouble(p[4]));
            return new Variant(p[0], Integer.parseInt(p[1]), p[2].equals("quiet"), p[3].equals("trace"), net,
                Double.parseDouble(p[5]), Long.parseLong(p[6]));
        }
    }

    record At(magicdosa.agent.model.Stopper net, double threshold) implements magicdosa.agent.model.Stopper {
        @Override
        public double change(float[] x) {
            return net.change(x);
        }
    }

    private static final StringBuilder LINES = new StringBuilder();

    /** Between games: why the run should stop for now (commit below {@code -DminFreeMb}, or an entry in a {@code -DyieldTo} folder), or null. */
    private static String pause() throws java.io.IOException {
        long free = ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean())
            .getFreeSwapSpaceSize() >> 20; // on Windows the commit still available
        if (free < Long.getLong("minFreeMb", 0)) {
            return free + " MB commit free";
        }
        for (String dir : System.getProperty("yieldTo", "").split(";")) {
            if (!dir.isEmpty() && Files.isDirectory(Path.of(dir))) {
                try (var entries = Files.list(Path.of(dir))) {
                    if (entries.findAny().isPresent()) {
                        return dir + " has an entry";
                    }
                }
            }
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        int code = 0;
        try {
            forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
            forge.model.FModel.initialize(null, null);
            magicdosa.adapter.forge.CardKeys keys = magicdosa.adapter.forge.CardKeys.load();
            SearchConfig config = SearchConfig.fromSystemProperties(1)
                .perCandidate(Integer.parseInt(args[0]), Integer.parseInt(args[1]));
            List<Variant> variants = new ArrayList<>();
            for (String v : args[2].split(",")) {
                variants.add(Variant.of(v));
            }
            Path out = Path.of(args[4]);
            for (String line : Files.readAllLines(Path.of(args[3]))) {
                if (line.isBlank()) {
                    continue;
                }
                String pause = pause();
                if (pause != null) {
                    System.out.println("paused: " + pause);
                    System.exit(3);
                }
                LINES.setLength(0);
                String[] p = line.trim().split("\\s+");
                TreeSet<Long> roots = new TreeSet<>();
                for (String d : p[2].split(",")) {
                    roots.add(Long.parseLong(d));
                }
                long t0 = System.nanoTime();
                try {
                    game(Path.of(p[0]), Integer.parseInt(p[1]), roots, keys, config, variants, out);
                } catch (Exception e) {
                    System.out.println("FAILED " + line + ": " + e);
                    e.printStackTrace(System.out);
                }
                write(out, LINES.toString());
                System.out.printf("done %s %s %.1f s%n", Path.of(p[0]).getFileName(), roots, (System.nanoTime() - t0) / 1e9);
            }
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

    private static void write(Path out, String lines) {
        try {
            Files.writeString(out, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static long cpu() {
        return ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean())
            .getProcessCpuTime();
    }

    private static void game(Path file, int seat, TreeSet<Long> roots, magicdosa.adapter.forge.CardKeys keys,
            SearchConfig config, List<Variant> variants, Path out) throws Exception {
        List<LogRecord> records = GameRecord.read(file);
        LogHeader h = records.get(0).getHeader();
        Hello hello = Hello.newBuilder().setGameId(h.getGameId()).setMatchId(h.getMatchId())
            .setGameNumber(h.getGameNumber()).setMode(h.getMode()).addAgentSeats(seat)
            .setProtocolVersion(Fingerprint.recordProtocol(h)).build();
        LiveShadow shadow = new LiveShadow(hello, seat, keys, new RandomPolicy(), config);
        String game = file.getFileName().toString().replace(".pb.gz", "");
        ShadowGame.SEARCH_ONLY = roots;
        ShadowGame.SEARCHES = (real, search) -> {
            if (!roots.contains(real.getDecisionId())) {
                return search.apply(real);
            }
            DecisionResponse played = null;
            List<Variant> order = new ArrayList<>(variants); // rotated per root, so no setting always runs first
            java.util.Collections.rotate(order, (int) Long.remainderUnsigned(real.getSeed(), variants.size()));
            for (Variant v : order) {
                ForgeSearchGame.STOP_TRACE = null;
                magicdosa.agent.search.IsMcts.SIM_TRACE = null;
                if (v.trace()) {
                    int[] sim = new int[1];
                    String head = "T" + game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t";
                    ForgeSearchGame.STOP_TRACE = t -> {
                        for (int i = 0; i < t.features().size(); i++) {
                            LINES.append(head).append(sim[0]).append('\t').append(i).append('\t').append((float) t.end())
                                .append('\t').append((float) (double) t.values().get(i));
                            for (float f : t.features().get(i)) {
                                LINES.append('\t').append(f == Math.rint(f) ? Integer.toString((int) f) : Float.toString(f));
                            }
                            if (t.states().get(i) != null) {
                                LINES.append('\t');
                                for (float f : t.states().get(i)) {
                                    LINES.append(Math.round(f * 1000)).append(' ');
                                }
                            }
                            LINES.append('\n');
                        }
                        sim[0]++;
                    };
                    // what each simulation tried: depth, breadth and repetition are judged apart (docs/stop-net.md)
                    int[] seen = new int[1];
                    magicdosa.agent.search.IsMcts.SIM_TRACE = t -> {
                        LINES.append('P').append(head.substring(1)).append(sim[0] > seen[0] ? sim[0] - 1 : -1).append('\t')
                            .append((float) t.value());
                        for (int i = 0; i < t.actions().size(); i++) {
                            LINES.append('\t').append(Integer.toHexString(t.nodeKeys().get(i).hashCode())).append('/')
                                .append(t.offered().get(i)).append('/').append(i == 0
                                    ? t.actions().get(0).replace('\t', ' ').replace('\n', ' ').replace('/', '|')
                                    : Integer.toHexString(t.actions().get(i).hashCode()));
                        }
                        LINES.append('\n');
                        seen[0] = sim[0];
                    };
                }
                magicdosa.agent.model.StopNet.use(v.stop(), v.name(), "");
                magicdosa.agent.search.IsMcts.BUDGET_PROBE = v.mult();
                ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = v.cap();
                ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET = v.quiet();
                Map<String, Integer> before = new HashMap<>(shadow.stats().search);
                ShadowGame.FOLLOW_OWN = null;
                long c0 = cpu();
                played = search.apply(v.salt() == 0 ? real : real.toBuilder().setSeed(real.getSeed() ^ v.salt()).build());
                long ms = (cpu() - c0) / 1_000_000;
                DecisionResponse own = ShadowGame.FOLLOW_OWN;
                LINES.append(lines(game, real, v, own, before, shadow.stats().search, ms));
            }
            return played;
        };
        List<Object[]> stream = new ArrayList<>();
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
                    if (r.getDecision().hasRequest() && r.getDecision().hasResponse()
                            && r.getDecision().getRequest().getSeat() == seat) {
                        stream.add(new Object[] {r.getDecision().getRequest().getAppliedSeq(), 2,
                            r.getDecision().getRequest().getDecisionId(), r});
                    }
                }
                default -> { }
            }
        }
        stream.sort(Comparator.<Object[]>comparingLong(o -> (Long) o[0]).thenComparingInt(o -> (Integer) o[1])
            .thenComparingLong(o -> (Long) o[2]));
        for (Object[] o : stream) {
            LogRecord r = (LogRecord) o[3];
            switch (r.getRecordCase()) {
                case EVENT -> shadow.event(r.getEvent());
                case SNAPSHOT -> shadow.snapshot(r.getSnapshot());
                default -> {
                    ShadowGame.FOLLOW = r.getDecision().getResponse();
                    shadow.decide(r.getDecision().getRequest());
                }
            }
            if (r.getRecordCase() == LogRecord.RecordCase.DECISION
                    && r.getDecision().getRequest().getDecisionId() >= roots.last()) {
                break;
            }
        }
        var result = shadow.stopAndResult();
        if (result != null && (result.searchSkipped > 0 || result.decisionsMatchedAfterRecovery != result.decisions)) {
            System.out.println("shadow " + game + " decisions " + result.decisions + " after recovery "
                + result.decisionsMatchedAfterRecovery + " skipped " + result.searchSkipped);
        }
    }

    private static String lines(String game, DecisionRequest real, Variant v, DecisionResponse own,
            Map<String, Integer> before, Map<String, Integer> after, long ms) {
        String head = game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t";
        StringBuilder b = new StringBuilder("#" + head + ms + "\t");
        after.forEach((k, n) -> {
            int d = n - before.getOrDefault(k, 0);
            if (d != 0) {
                b.append(k.replace('\t', ' ')).append('=').append(d).append(';');
            }
        });
        b.append('\n');
        if (own == null || own.getStepsCount() == 0) {
            return b.append(head).append("NONE\n").toString();
        }
        DecisionStep s = own.getSteps(0);
        for (int i = 0; i < s.getCandidatesCount(); i++) {
            CandidateStats c = i < s.getCandidateStatsCount() ? s.getCandidateStats(i) : CandidateStats.getDefaultInstance();
            b.append(head).append(s.getCandidates(i).getDone() ? -1 : s.getCandidates(i).getIndex()).append('\t')
                .append(i == s.getChosen() ? 1 : 0).append('\t').append(c.getVisits()).append('\t')
                .append(c.hasMeanValue() ? c.getMeanValue() : Float.NaN).append('\t')
                .append(c.hasPrior() ? c.getPrior() : Float.NaN).append('\n');
        }
        return b.toString();
    }
}
