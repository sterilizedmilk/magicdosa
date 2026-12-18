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
 * Measurement only: searches recorded roots again under several turn playout settings, from the same shadow state, with
 * the same seed (so the same deals), while the shadow follows the log.
 * <p>
 * {@code PlayoutCutCompare <perCandidate> <multiplier> <variants> <roots file> <out.tsv>}: a roots line is
 * {@code <log.pb.gz> <seat> <decision id>,<decision id>,...}; a variant is {@code <name>:<cap>:<any|quiet>:<seed salt>},
 * comma separated. One output line per root, variant and root candidate, and one {@code #} line per search with its
 * cost and counts. Run with forge-gui as the working directory and the search's properties, carry off.
 */
public final class PlayoutCutCompare {
    record Variant(String name, int cap, boolean quiet, long salt, String flags) {
        static Variant of(String s) {
            String[] p = s.split(":");
            return new Variant(p[0], Integer.parseInt(p[1]), p[2].equals("quiet"), Long.parseLong(p[3]), p.length > 4 ? p[4] : "");
        }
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
                System.out.printf("done %s %s %.1f s%n", Path.of(p[0]).getFileName(), roots, (System.nanoTime() - t0) / 1e9);
            }
            if (magicdosa.agent.search.SimCost.ON) {
                System.out.print(magicdosa.agent.search.SimCost.lines());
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
            for (Variant v : variants) {
                magicdosa.agent.search.SimCost.label = v.name(); // measurement only (-Dmagicdosa.simCost)
                // branch-cost prototypes (measurement switches): f = one-action decisions walked through, s = symmetric
                // candidates folded in the tree
                magicdosa.agent.search.IsMcts.FORCED_THROUGH = v.flags().contains("f");
                ForgeSearchGame.SYMMETRIC_IN_TREE = v.flags().contains("s");
                // branch cost §4.1 prototype: g<k> = an arm's simulations share a deal k at a time, p = resume from snapshots
                java.util.regex.Matcher gm = java.util.regex.Pattern.compile("g(\\d+)").matcher(v.flags());
                magicdosa.agent.search.IsMcts.SNAPSHOT_GROUP = gm.find() ? Integer.parseInt(gm.group(1)) : 0;
                magicdosa.agent.search.IsMcts.SNAPSHOTS = v.flags().contains("p");
                ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = v.cap();
                ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET = v.quiet();
                Map<String, Integer> before = new HashMap<>(shadow.stats().search);
                ShadowGame.FOLLOW_OWN = null;
                // measurement (loop-find 12-18, ported): one @sim row per simulation, the loop's laps and where the walk left it
                StringBuilder extra = new StringBuilder();
                String head = game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t";
                magicdosa.agent.tools.LoopTrace loops = Boolean.getBoolean("loopTrace") ? new magicdosa.agent.tools.LoopTrace(seat) : null;
                ForgeSearchGame.COPY_DECISION_TRACE = loops;
                if (loops != null) {
                    magicdosa.agent.search.IsMcts.SIM_TRACE = t -> {
                        String sim = loops.end(t.value(), t.actions().size());
                        if (sim != null) {
                            extra.append("@sim\t").append(head).append(sim).append('\n');
                        }
                    };
                }
                long c0 = cpu();
                played = search.apply(v.salt() == 0 ? real : real.toBuilder().setSeed(real.getSeed() ^ v.salt()).build());
                long ms = (cpu() - c0) / 1_000_000;
                DecisionResponse own = ShadowGame.FOLLOW_OWN;
                ForgeSearchGame.COPY_DECISION_TRACE = null;
                magicdosa.agent.search.IsMcts.SIM_TRACE = null;
                write(out, lines(game, real, v, own, before, shadow.stats().search, ms) + extra);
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
