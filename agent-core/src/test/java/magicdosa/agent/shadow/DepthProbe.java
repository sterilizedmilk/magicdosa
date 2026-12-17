package magicdosa.agent.shadow;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.IsMcts;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.SearchHorizon;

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
 * Measurement only (depth study 2026-12-15): searches recorded roots from the same shadow state under several settings and
 * writes every simulation's tree levels ({@link IsMcts#LEVEL_TRACE}), while the shadow follows the log.
 * <p>
 * {@code DepthProbe <perCandidate> <multiplier> <variants> <roots file> <out.tsv>}: a roots line is
 * {@code <log.pb.gz> <seat> <decision id>,...}; a variant is
 * {@code <name>:<pass threshold, 0 off>:<sub 0|1>:<horizon|->:<k, 0 default>:<budget multiplier>:<seed salt>}, comma
 * separated. Lines: {@code #} one per search (cost, counts), {@code C} one per root candidate, {@code S} one per
 * simulation. Run with forge-gui as the working directory and the search's properties, carry off.
 */
public final class DepthProbe {
    record Variant(String name, double pass, boolean sub, SearchHorizon horizon, int k, double mult, long salt) {
        static Variant of(String s) {
            String[] p = s.split(":");
            return new Variant(p[0], Double.parseDouble(p[1]), p[2].equals("1"),
                p[3].equals("-") ? null : SearchConfig.horizonNamed(p[3]), Integer.parseInt(p[4]), Double.parseDouble(p[5]),
                Long.parseLong(p[6]));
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
                String pause = pause();
                if (pause != null) {
                    System.out.println("paused: " + pause);
                    System.exit(3);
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
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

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
            int gate = Integer.getInteger("drawGate", 0); // > 0: go on past the first setting only with this many drawing simulations
            if (gate > 0) {
                order = variants;
            }
            ForgeSearchGame.DRAW_NOTES = gate > 0;
            int[] drawing = new int[1];
            for (Variant v : order) {
                if (gate > 0 && v != variants.get(0) && drawing[0] < gate) {
                    break;
                }
                IsMcts.LEVELS = true;
                IsMcts.THROUGH_PASS = v.pass();
                IsMcts.THROUGH_SUB = v.sub();
                IsMcts.K_PROBE = v.k();
                IsMcts.BUDGET_PROBE = v.mult();
                ForgeSearchGame.HORIZON_PROBE = v.horizon();
                StringBuilder sims = new StringBuilder();
                String head = "S" + game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t";
                IsMcts.LEVEL_TRACE = t -> {
                    sims.append(head).append(sim(t));
                    if (gate > 0) {
                        sims.append("\t=").append(ForgeSearchGame.drawNote);
                        drawing[0] += ForgeSearchGame.drawNote.startsWith("0/") ? 0 : 1;
                    }
                    sims.append('\n');
                };
                Map<String, Integer> before = new HashMap<>(shadow.stats().search);
                ShadowGame.FOLLOW_OWN = null;
                long c0 = cpu();
                played = search.apply(v.salt() == 0 ? real : real.toBuilder().setSeed(real.getSeed() ^ v.salt()).build());
                long ms = (cpu() - c0) / 1_000_000;
                DecisionResponse own = ShadowGame.FOLLOW_OWN;
                write(out, lines(game, real, v, own, before, shadow.stats().search, ms) + sims);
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

    /** value, root arm, round, root net value, then the levels and the exit node: type/step/turn/seat/mine/stack/flags/offered/pass/top/visits/pick. */
    private static String sim(IsMcts.LevelTrace t) {
        StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT, "%.5f\t%d\t%d\t%.5f", t.value(), t.arm(), t.round(), t.rootNet()));
        for (IsMcts.TraceLevel l : t.levels()) {
            b.append('\t').append(one(l, t.rootSeat()));
        }
        return b.append("\t>").append(t.exit() == null ? "END" : one(t.exit(), t.rootSeat())).toString();
    }

    private static String one(IsMcts.TraceLevel l, int root) {
        return String.format(java.util.Locale.ROOT, "%s/%s/%d/%s/%s/%d/%s%s%s/%d/%.4f/%.4f/%d/%s", l.at().type(), l.at().step(),
            l.at().turn(), l.seat() == root ? "me" : "opp", l.at().rootSeatsTurn() ? "mine" : "theirs", l.at().stack(),
            l.continuation() ? "c" : "", l.pickedPass() ? "p" : "", l.through() ? "t" : "", l.offered(), l.passPrior(),
            l.topPrior(), l.visits(), l.picked().replace('\t', ' ').replace('\n', ' ').replace('/', '|'));
    }

    private static String lines(String game, DecisionRequest real, Variant v, DecisionResponse own,
            Map<String, Integer> before, Map<String, Integer> after, long ms) {
        String head = "C" + game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t";
        StringBuilder b = new StringBuilder("#" + head.substring(1) + ms + "\t");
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
