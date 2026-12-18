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
 * {@code <log.pb.gz> <seat> <decision id>,<decision id>,...}; a variant is {@code <name>:<cap>:<mode>:<seed salt>}
 * (mode any, quiet, resolve-policy (D1), resolve-pass (D2), quiet+pass (P), quiet+floor (S)),
 * comma separated. The mode may carry {@code *<n>} (budget times n), {@code ~<x>} (root qFloor times x), {@code ^<c>}
 * (root floor at least c standard errors of the arm gap, IsMcts.NOISE_FLOOR) and
 * {@code line-<deals>-<turns>} plays every root arm on the same deals with the policy head for both seats, valuing each
 * walk at the cap 1 cut and at every turn start ({@code @line} lines; {@code @leaf} lines give a search's leaves per arm
 * and kind). One output line per root, variant and root candidate, and one {@code #} line per search with its
 * cost and counts. Run with forge-gui as the working directory and the search's properties, carry off.
 */
public final class PlayoutCutCompare {
    record Variant(String name, int cap, String mode, long salt) {
        static Variant of(String s) {
            String[] p = s.split(":");
            return new Variant(p[0], Integer.parseInt(p[1]), p[2], Long.parseLong(p[3]));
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
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

    /** The number after {@code mark} in a mode, 1 when absent. */
    private static double number(String mode, char mark) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(String.valueOf(mark))
            + "([0-9.]+)").matcher(mode);
        return m.find() ? Double.parseDouble(m.group(1)) : 1;
    }

    /** Answers the root's first step with one arm, then leaves the tree. */
    private static final class Forced implements magicdosa.agent.search.SearchGame.Chooser {
        private final String arm;
        private boolean started;
        private boolean out;

        Forced(String arm) {
            this.arm = arm;
        }

        @Override
        public int choose(magicdosa.agent.search.SearchGame.Decision d) {
            if (!started) {
                started = true;
                int i = d.actions().indexOf(arm);
                if (i < 0) {
                    throw new IllegalStateException("the copy's root does not offer " + arm);
                }
                return i;
            }
            out = true;
            return ROLLOUT;
        }

        @Override
        public boolean outOfTree() {
            return out;
        }
    }

    private static void line(StringBuilder b, String head, magicdosa.agent.search.SearchGame g, List<String> arms, long seed,
            int deals, int turns) {
        for (int i = 0; i < g.rootActions().size(); i++) { // the keys of the candidate lines' rows
            String k = g.rootActions().get(i);
            b.append(head.replace("@line", "@arm")).append(i).append('\t').append(k).append('\t')
                .append(g.rootArms().getOrDefault(k, k)).append('\n');
        }
        for (String arm : arms) {
            for (int i = 0; i < deals; i++) {
                ForgeSearchGame.Line l = new ForgeSearchGame.Line(turns);
                b.append(head).append(arm).append('\t').append(i).append('\t');
                long t = System.nanoTime();
                try {
                    var sim = g.determinize(new java.util.SplittableRandom(seed ^ 0x4C494E45L ^ i * 0x9E3779B97F4A7C15L));
                    if (sim == null) {
                        b.append("NODEAL\n");
                        continue;
                    }
                    ForgeSearchGame.LINE.set(l);
                    sim.play(new Forced(arm));
                } catch (RuntimeException e) {
                    b.append("FAILED ").append(String.valueOf(e).replace('\n', ' ').replace('\t', ' ')).append('\n');
                    continue;
                } finally {
                    ForgeSearchGame.LINE.remove();
                }
                b.append(l.cutAny).append('\t').append(l.cutAnyAt).append('\t').append(l.cutQuiet).append('\t').append(l.cutQuietAt)
                    .append('\t').append(l.landPlayed ? 1 : 0).append('\t').append(l.result).append('\t').append(l.requests)
                    .append('\t').append((System.nanoTime() - t) / 1_000_000).append('\t');
                for (double x : l.starts) {
                    b.append(String.format(java.util.Locale.ROOT, "%.5f,", x));
                }
                b.append('\n');
            }
        }
    }

    /** Plays the assembled loop on (LoopScript) and, on the same deals, a pass: values per lap, then under policy play. */
    private static void loop(StringBuilder b, String head, magicdosa.agent.search.SearchGame g, DecisionRequest real, long seed,
            int deals, int laps, boolean thenPass) {
        int go = magicdosa.agent.tools.LoopScript.continues(real);
        int pass = -1;
        for (int i = 0; i < real.getCandidatesCount(); i++) {
            pass = real.getCandidates(i).hasPass() ? i : pass;
        }
        for (int arm : new int[] {go, pass}) {
            for (int i = 0; i < deals && arm >= 0; i++) {
                ForgeSearchGame.Line l = new ForgeSearchGame.Line(2);
                magicdosa.agent.tools.LoopScript script = new magicdosa.agent.tools.LoopScript(real.getSeat(), arm == pass ? 0 : laps, l);
                script.thenPass = thenPass;
                if (arm == go || thenPass) {
                    l.script = script;
                }
                b.append(head).append(arm == go ? "loop" : "pass").append('\t').append(i).append('\t');
                try {
                    var sim = g.determinize(new java.util.SplittableRandom(seed ^ 0x4C494E45L ^ i * 0x9E3779B97F4A7C15L));
                    if (sim == null) {
                        b.append("NODEAL\n");
                        continue;
                    }
                    ForgeSearchGame.LINE.set(l);
                    sim.play(new Forced(g.rootActions().get(arm)));
                } catch (RuntimeException e) {
                    b.append("FAILED ").append(String.valueOf(e).replace('\n', ' ').replace('\t', ' ')).append('\n');
                    continue;
                } finally {
                    ForgeSearchGame.LINE.remove();
                }
                b.append(script.returns).append('\t').append(script.asked).append('\t').append(script.ended).append('\t')
                    .append(l.result).append('\t').append(l.starts).append('\t').append(l.states).append('\n');
            }
        }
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
            StringBuilder state = new StringBuilder("@state\t" + game + "\t" + real.getDecisionId() + "\t" + seat);
            for (var p : real.getObservation().getPlayersList()) { // seat:cards in hand:life
                state.append('\t').append(p.getSeat()).append(':').append(p.getHandSize()).append(':').append(p.getLife());
            }
            write(out, state.append('\n').toString());
            for (Variant v : variants) {
                ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = v.cap();
                ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET = v.mode().startsWith("quiet");
                ForgeSearchGame.TURN_PLAYOUT_RESOLVE = v.mode().startsWith("resolve-") ? v.mode().substring(8) : "";
                magicdosa.agent.search.IsMcts.KEEP_PASS = v.mode().endsWith("+pass");
                magicdosa.agent.search.IsMcts.FLOOR_BY_VALUE = v.mode().endsWith("+floor");
                magicdosa.agent.search.IsMcts.BUDGET_TIMES = (int) number(v.mode(), '*');
                magicdosa.agent.search.IsMcts.TREE_DEPTH = v.mode().contains("@") ? (int) number(v.mode(), '@') : 0;
                magicdosa.agent.search.IsMcts.LOGIT_ROOT = v.mode().contains("+logit");
                magicdosa.agent.search.IsMcts.LOGIT_TREE = v.mode().contains("+logittree");
                magicdosa.agent.search.IsMcts.LOGIT_CLIP = v.mode().contains("%") ? number(v.mode(), '%') : 0.002;
                magicdosa.agent.search.IsMcts.FLOOR_TIMES = number(v.mode(), '~');
                magicdosa.agent.search.IsMcts.NOISE_FLOOR = v.mode().contains("^") ? number(v.mode(), (char) 94) : 0;
                magicdosa.agent.search.IsMcts.subChoiceQ(v.mode().contains("+sub"));
                magicdosa.agent.search.IsMcts.NEAR_TIE = v.mode().contains("+ext") ? 2 : 0; // always goes on: cut later
                if (v.mode().contains("+play")) { // the position played on to the end of the turn, a search at every decision
                    magicdosa.agent.search.SearchGame[] at = new magicdosa.agent.search.SearchGame[1];
                    int times = magicdosa.agent.search.IsMcts.BUDGET_TIMES;
                    magicdosa.agent.search.IsMcts.BUDGET_TIMES = 1;
                    magicdosa.agent.search.IsMcts.PROBE = (g, arms, seed) -> at[0] = g;
                    played = search.apply(real);
                    magicdosa.agent.search.IsMcts.PROBE = null;
                    magicdosa.agent.search.IsMcts.BUDGET_TIMES = times;
                    write(out, "@play\t" + game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t" + PlayOn.run(at[0], seat, keys,
                        config, 0x504C41594F4EL ^ real.getDecisionId() ^ v.salt(), Integer.getInteger("playon.maxSearches", 400),
                        Integer.getInteger("playon.maxSeconds", 3600)) + "\n");
                    continue;
                }
                StringBuilder extra = new StringBuilder();
                String head = game + "\t" + real.getDecisionId() + "\t" + v.name() + "\t";
                if (v.mode().startsWith("line-")) {
                    String[] l = v.mode().split("-");
                    magicdosa.agent.search.IsMcts.PROBE = (g, arms, seed) ->
                        line(extra, "@line\t" + head, g, arms, seed, Integer.parseInt(l[1]), Integer.parseInt(l[2]));
                }
                if (v.mode().startsWith("loop-")) {
                    String[] l = v.mode().split("-");
                    magicdosa.agent.search.IsMcts.PROBE = (g, arms, seed) ->
                        loop(extra, "@loop\t" + head, g, real, seed, Integer.parseInt(l[1]), Integer.parseInt(l[2]), l.length > 3);
                }
                Map<String, double[]> subs = new java.util.TreeMap<>();
                magicdosa.agent.search.IsMcts.SUB_TRACE = (a, x) -> extra.append("@q\t").append(head).append(a).append('\t')
                    .append((long) x[0]).append('\t').append(x[1]).append('\t').append(x[2]).append('\n');
                Map<String, double[]> leaves = new java.util.TreeMap<>();
                Map<String, List<Integer>> depths = new java.util.TreeMap<>();
                // measurement (loop-find 12-18): one @sim row per simulation, the loop's laps and where the walk left it
                magicdosa.agent.tools.LoopTrace loops = Boolean.getBoolean("loopTrace") ? new magicdosa.agent.tools.LoopTrace(seat) : null;
                // measurement (lazy draws 12-18): one @draw row per simulation, a @drawsum row per search
                magicdosa.agent.tools.DrawTrace draws = Boolean.getBoolean("drawTrace") ? new magicdosa.agent.tools.DrawTrace(seat) : null;
                ForgeSearchGame.COPY_DECISION_TRACE = draws != null ? draws : loops;
                magicdosa.agent.search.IsMcts.SIM_TRACE = t -> {
                    String sim = loops == null || draws != null ? null : loops.end(t.value(), t.actions().size());
                    if (sim != null) {
                        extra.append("@sim\t").append(head).append(sim).append('\n');
                    }
                    if (draws != null) {
                        extra.append("@draw\t").append(head).append(t.actions().get(0)).append('\t')
                            .append(draws.end(t.actions().size())).append('\n');
                    }
                    depths.computeIfAbsent(t.actions().get(0), k -> new ArrayList<>()).add(t.actions().size());
                    ForgeSearchGame.LeafAt at = ForgeSearchGame.LAST_LEAF.get();
                    String kind = at.kind() + "\t" + (at.kind().equals("mid") ? at.phase() : "-") + "\t" + (at.landPlayed() ? 1 : 0);
                    double[] x = leaves.computeIfAbsent(t.actions().get(0) + "\t" + kind, k -> new double[2]);
                    x[0]++;
                    x[1] += t.value();
                    if (t.actions().size() > 1) { // the first two tree steps: what a compound action's mean is made of
                        double[] y = subs.computeIfAbsent(t.actions().get(0) + "\t" + t.actions().get(1), k -> new double[2]);
                        y[0]++;
                        y[1] += t.value();
                    }
                };
                Map<String, Integer> before = new HashMap<>(shadow.stats().search);
                ShadowGame.FOLLOW_OWN = null;
                long c0 = cpu();
                played = search.apply(v.salt() == 0 ? real : real.toBuilder().setSeed(real.getSeed() ^ v.salt()).build());
                long ms = (cpu() - c0) / 1_000_000;
                DecisionResponse own = ShadowGame.FOLLOW_OWN;
                magicdosa.agent.search.IsMcts.PROBE = null;
                magicdosa.agent.search.IsMcts.SIM_TRACE = null;
                ForgeSearchGame.COPY_DECISION_TRACE = null;
                magicdosa.agent.search.IsMcts.SUB_TRACE = null;
                if (draws != null) {
                    extra.append("@drawsum\t").append(head).append(draws.summary()).append('\n');
                }
                leaves.forEach((k, x) -> extra.append("@leaf\t").append(head).append(k).append('\t').append((long) x[0])
                    .append('\t').append(x[1] / x[0]).append('\n'));
                // per root action, the tree decisions of every simulation in order (the root's own action counts as one)
                depths.forEach((k, x) -> extra.append("@depth\t").append(head).append(k).append('\t').append(x).append('\n'));
                subs.forEach((k, x) -> extra.append("@sub\t").append(head).append(k).append('\t').append((long) x[0])
                    .append('\t').append(x[1] / x[0]).append('\n'));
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
