package magicdosa.agent.shadow;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.IsMcts;
import magicdosa.agent.search.SearchConfig;
import magicdosa.agent.search.SearchGame;
import magicdosa.agent.search.SearchResult;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

/**
 * Measurement only (2026-12-09 directive "중요 국면 판단" stage 0): how much a decision loses at a smaller search budget,
 * and which cheap signals predict it. Nothing here changes how agent-core plays.
 * <p>
 * {@code sample <perDeck> <seed> <list.tsv> <deck>=<run dir>...}: every agent-seat decision of the run's logs that the
 * recorded game searched (its first step's method ran a search, so at least two root candidates), drawn uniformly per
 * deck; one line per log: deck, log, decision ids.
 * <p>
 * {@code run <list.tsv> <out.tsv> [<shard> <shards>]}: replays each log as {@link SearchReplay} does with {@code follow}
 * (the shadow plays the recorded answers, the agent's own view only, no privileged block) and at each listed decision
 * <ol>
 *   <li>the shadow's own search answers at 1x (the production path, budget-per-candidate 12; its response's step
 *       statistics are the 1x result),</li>
 *   <li>on that search's root game ({@code ForgeSearchGame}, read reflectively) the tool searches again with the same
 *       seed at 0.25x (3 per candidate) and at 4x, recording every simulation's value for the root seat.</li>
 * </ol>
 * Regret of a budget = Q_4x(4x's choice) - Q_4x(that budget's choice) over the first step's arms (Q unset at 4x when the
 * arm got no 4x visit: the 4x root value stands in and the row says so). Settings come from the system properties as for
 * any search ({@code -Dmagicdosa.search.*}); run with forge-gui as the working directory.
 */
public final class BudgetRegret {
    static final int PER_CANDIDATE = Integer.getInteger("magicdosa.regret.perCandidate", 12);

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        int code = 0;
        try {
            if (args[0].equals("sample")) {
                sample(Integer.parseInt(args[1]), Long.parseLong(args[2]), Path.of(args[3]),
                    java.util.Arrays.copyOfRange(args, 4, args.length));
            } else {
                forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
                forge.model.FModel.initialize(null, null);
                int shard = args.length > 3 ? Integer.parseInt(args[3]) : 0;
                int shards = args.length > 4 ? Integer.parseInt(args[4]) : 1;
                run(Path.of(args[1]), Path.of(args[2]), shard, shards);
            }
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

    // ------------------------------------------------------------------------------------------------------------ sample

    static void sample(int perDeck, long seed, Path out, String[] decks) throws Exception {
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8))) {
            for (String d : decks) {
                String deck = d.substring(0, d.indexOf('='));
                Path dir = Path.of(d.substring(d.indexOf('=') + 1));
                List<Path> logs;
                try (var s = Files.walk(dir)) {
                    logs = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
                }
                List<Object[]> eligible = new ArrayList<>();
                Map<String, Integer> skipped = new java.util.TreeMap<>();
                for (Path log : logs) {
                    List<LogRecord> records;
                    try {
                        records = GameRecord.read(log);
                    } catch (java.io.IOException e) {
                        skipped.merge("unreadable log (" + e.getClass().getSimpleName() + ")", 1, Integer::sum);
                        continue;
                    }
                    int seat = records.get(0).getHeader().getAgentSeats(0);
                    for (LogRecord r : records) {
                        if (r.getRecordCase() != LogRecord.RecordCase.DECISION || !r.getDecision().hasResponse()
                                || r.getDecision().getRequest().getSeat() != seat) {
                            continue;
                        }
                        DecisionRequest q = r.getDecision().getRequest();
                        DecisionResponse a = r.getDecision().getResponse();
                        if (q.getCandidatesCount() < 2) {
                            skipped.merge("one candidate", 1, Integer::sum);
                        } else if (a.getStepsCount() == 0 || !a.getSteps(0).getMethod().hasRan()) {
                            skipped.merge("not searched in the log: " + (a.getStepsCount() == 0 ? "no steps"
                                : a.getSteps(0).getMethod().hasSkipped() ? a.getSteps(0).getMethod().getSkipped().name()
                                : a.getSteps(0).getDecider().name()), 1, Integer::sum);
                        } else {
                            eligible.add(new Object[] {log, q.getDecisionId()});
                        }
                    }
                }
                java.util.Collections.shuffle(eligible, new Random(seed ^ deck.hashCode()));
                Map<Path, TreeSet<Long>> picked = new LinkedHashMap<>();
                for (Object[] e : eligible.subList(0, Math.min(perDeck, eligible.size()))) {
                    picked.computeIfAbsent((Path) e[0], k -> new TreeSet<>()).add((Long) e[1]);
                }
                System.out.printf("%s: %d logs, %d searched decisions with 2+ candidates, picked %d in %d logs; excluded %s%n",
                    deck, logs.size(), eligible.size(), Math.min(perDeck, eligible.size()), picked.size(), skipped);
                for (var e : picked.entrySet()) {
                    w.println(deck + "\t" + e.getKey() + "\t" + String.join(",", e.getValue().stream().map(String::valueOf).toList()));
                }
            }
        }
    }

    // --------------------------------------------------------------------------------------------------------------- run

    /** A search game that records the root seat's value of every simulation played. */
    static final class Recording implements SearchGame {
        final SearchGame g;
        final List<Double> values = new ArrayList<>();

        Recording(SearchGame g) {
            this.g = g;
        }

        @Override public int rootSeat() { return g.rootSeat(); }
        @Override public List<String> rootActions() { return g.rootActions(); }
        @Override public double rootValue() { return g.rootValue(); }
        @Override public float[] rootPriors() { return g.rootPriors(); }
        @Override public Map<String, String> rootArms() { return g.rootArms(); }
        @Override public boolean leafIsNetwork() { return g.leafIsNetwork(); }
        @Override public int rootTurn() { return g.rootTurn(); }

        @Override
        public Simulation determinize(java.util.SplittableRandom rng) {
            Simulation s = g.determinize(rng);
            if (s == null) {
                return null;
            }
            return chooser -> {
                double v = s.play(chooser);
                values.add(v);
                return v;
            };
        }
    }

    /** One search's first step: arms (request candidate index, -1 for "done"), N, Q (NaN when N = 0), prior logits. */
    record Arms(int[] idx, long[] n, double[] q, double[] logit, int chosen) {
        static Arms of(DecisionStep s) {
            int k = s.getCandidatesCount();
            int[] idx = new int[k];
            long[] n = new long[k];
            double[] q = new double[k];
            double[] l = new double[k];
            for (int i = 0; i < k; i++) {
                idx[i] = s.getCandidates(i).hasIndex() ? s.getCandidates(i).getIndex() : -1;
                CandidateStats c = i < s.getCandidateStatsCount() ? s.getCandidateStats(i) : CandidateStats.getDefaultInstance();
                n[i] = c.getVisits();
                q[i] = c.hasMeanValue() ? c.getMeanValue() : Double.NaN;
                l[i] = c.hasPrior() ? c.getPrior() : 0;
            }
            return new Arms(idx, n, q, l, s.getChosen());
        }

        static Arms of(SearchResult.Step s, magicdosa.agent.search.ForgeSearchGame g) {
            int k = s.actions().size();
            int[] idx = new int[k];
            for (int i = 0; i < k; i++) {
                idx[i] = g.rootCandidate(s.actions().get(i));
            }
            double[] q = new double[k];
            double[] l = new double[k];
            for (int i = 0; i < k; i++) {
                q[i] = s.visits()[i] > 0 ? s.mean()[i] : Double.NaN;
                l[i] = s.logits() == null || Double.isNaN(s.logits()[i]) ? 0 : s.logits()[i];
            }
            return new Arms(idx, s.visits().clone(), q, l, s.chosen());
        }

        int chosenIndex() {
            return idx[chosen];
        }

        int pos(int candidate) {
            for (int i = 0; i < idx.length; i++) {
                if (idx[i] == candidate) {
                    return i;
                }
            }
            return -1;
        }

        String join(java.util.function.IntFunction<String> f) {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < idx.length; i++) {
                out.add(f.apply(i));
            }
            return String.join(",", out);
        }
    }

    static Object field(Object o, String name) throws ReflectiveOperationException {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                var f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    static final String HEADER = String.join("\t", "deck", "log", "decision", "status", "type", "turn", "candidates",
        "arms", "budget1", "sims1", "ms1", "budget025", "ms025", "budget4", "ms4", "choice025", "choice1", "choice4",
        "q4_choice025", "q4_choice1", "q4_best", "unvisited4_025", "unvisited4_1", "regret025", "regret1",
        "root_value1", "root_estimate", "root_value025", "root_value4", "c_visit", "c_scale",
        "idx", "n1", "q1", "logit1", "n025", "q025", "n4", "q4", "var025", "mean025", "sims025", "var4", "sims4",
        "result", "logged_root_value");

    static void run(Path list, Path out, int shard, int shards) throws Exception {
        magicdosa.adapter.forge.CardKeys keys = magicdosa.adapter.forge.CardKeys.load();
        SearchConfig c1 = SearchConfig.fromSystemProperties(1).perCandidate(PER_CANDIDATE, 1);
        SearchConfig c4 = SearchConfig.fromSystemProperties(1).perCandidate(PER_CANDIDATE, 4);
        SearchConfig cq = SearchConfig.fromSystemProperties(1).perCandidate(Math.max(1, PER_CANDIDATE / 4), 1);
        boolean header = !Files.exists(out) || Files.size(out) == 0;
        List<String> lines = Files.readAllLines(list, StandardCharsets.UTF_8);
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND))) {
            if (header) {
                w.println(HEADER);
                w.flush();
            }
            for (int li = 0; li < lines.size(); li++) {
                if (li % shards != shard || lines.get(li).isBlank()) {
                    continue;
                }
                String[] f = lines.get(li).split("\t");
                long t0 = System.nanoTime();
                try {
                    replay(f[0], Path.of(f[1]), f[2], keys, c1, cq, c4, w);
                } catch (Throwable t) {
                    // the log as a whole failed: every listed decision is reported unrestored with the cause
                    for (String id : f[2].split(",")) {
                        w.println(f[0] + "\t" + Path.of(f[1]).getFileName() + "\t" + id + "\tlog failed: "
                            + t.getClass().getSimpleName() + " " + String.valueOf(t.getMessage()).replace('\t', ' ').replace('\n', ' '));
                    }
                    w.flush();
                    t.printStackTrace();
                }
                System.out.printf("%s %s: %.1f s%n", f[0], Path.of(f[1]).getFileName(), (System.nanoTime() - t0) / 1e9);
            }
        }
    }

    static void replay(String deck, Path file, String ids, magicdosa.adapter.forge.CardKeys keys, SearchConfig c1,
                       SearchConfig cq, SearchConfig c4, PrintWriter w) throws Exception {
        List<LogRecord> records = GameRecord.read(file);
        LogHeader h = records.get(0).getHeader();
        java.util.Set<Long> roots = new TreeSet<>();
        for (String x : ids.split(",")) {
            roots.add(Long.parseLong(x.trim()));
        }
        int seat = h.getAgentSeats(0);
        // the deciding seat's game result: 1 win, 0 loss, 0.5 draw, nan when the game did not end
        double result = Double.NaN;
        for (LogRecord r : records) {
            if (r.getRecordCase() == LogRecord.RecordCase.GAME_OVER) {
                result = r.getGameOver().hasWinnerSeat() ? (r.getGameOver().getWinnerSeat() == seat ? 1 : 0) : 0.5;
            }
        }
        ShadowGame.SEARCH_ONLY = roots;
        Hello hello = Hello.newBuilder().setGameId(h.getGameId()).setMatchId(h.getMatchId())
            .setGameNumber(h.getGameNumber()).setMode(h.getMode()).addAgentSeats(seat)
            .setProtocolVersion(Fingerprint.recordProtocol(h)).build();
        LiveShadow shadow = new LiveShadow(hello, seat, keys, new RandomPolicy(), c1);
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
                    if (r.getDecision().hasRequest() && r.getDecision().hasResponse() && r.getDecision().getRequest().getSeat() == seat) {
                        stream.add(new Object[] {r.getDecision().getRequest().getAppliedSeq(), 2,
                            r.getDecision().getRequest().getDecisionId(), r});
                    }
                }
                default -> { }
            }
        }
        stream.sort(Comparator.<Object[]>comparingLong(o -> (Long) o[0]).thenComparingInt(o -> (Integer) o[1])
            .thenComparingLong(o -> (Long) o[2]));
        java.util.Set<Long> left = new TreeSet<>(roots);
        for (Object[] o : stream) {
            if (left.isEmpty()) {
                break;
            }
            LogRecord r = (LogRecord) o[3];
            switch (r.getRecordCase()) {
                case EVENT -> shadow.event(r.getEvent());
                case SNAPSHOT -> shadow.snapshot(r.getSnapshot());
                case DECISION -> {
                    DecisionRequest q = r.getDecision().getRequest();
                    ShadowGame.FOLLOW = r.getDecision().getResponse();
                    ShadowGame.FOLLOW_OWN = null;
                    boolean root = left.remove(q.getDecisionId());
                    Map<String, Integer> before = root ? new java.util.HashMap<>(shadow.stats().search) : null;
                    long s1 = System.nanoTime();
                    shadow.decide(q);
                    long ms1 = (System.nanoTime() - s1) / 1_000_000;
                    if (root) {
                        String row = measure(deck, file, q, shadow, before, ms1, cq, c4);
                        if (row.contains("	ok	")) {
                            DecisionResponse logged = r.getDecision().getResponse();
                            row += "	" + f(result) + "	" + (logged.getStepsCount() > 0 && logged.getSteps(0).getMethod().hasRan()
                                ? f(logged.getSteps(0).getMethod().getRan().getRootValue()) : "nan");
                        }
                        w.println(row);
                        w.flush();
                    }
                }
                default -> { }
            }
        }
        for (long id : left) {
            w.println(deck + "\t" + file.getFileName() + "\t" + id + "\tnot reached (the replay ended before it)");
        }
        shadow.stopAndResult();
    }

    static String measure(String deck, Path file, DecisionRequest q, LiveShadow shadow, Map<String, Integer> before,
                          long ms1, SearchConfig cq, SearchConfig c4) throws Exception {
        String head = deck + "\t" + file.getFileName() + "\t" + q.getDecisionId() + "\t";
        DecisionResponse own = ShadowGame.FOLLOW_OWN;
        if (own == null || own.getDecisionId() != q.getDecisionId() || own.getStepsCount() == 0
                || !own.getSteps(0).getMethod().hasRan() || own.getSteps(0).getCandidateStatsCount() == 0) {
            // why the shadow did not search: what its counters gained at this decision
            List<String> why = new ArrayList<>();
            shadow.stats().search.forEach((k, v) -> {
                if (v > before.getOrDefault(k, 0)) {
                    why.add(k);
                }
            });
            return head + "not searched: " + (why.isEmpty() ? "no search answer" : String.join("; ", why)).replace('\t', ' ');
        }
        Object sg = field(shadow, "shadow");
        Object bridge = field(sg, "searchBridge");
        var g = (magicdosa.agent.search.ForgeSearchGame) field(bridge, "justSearchedGame");
        long seq = (Long) field(bridge, "justSearchedSeq");
        if (g == null || seq != q.getAppliedSeq()) {
            return head + "not searched: no root game for this decision";
        }
        Arms a1 = Arms.of(own.getSteps(0));
        var ran = own.getSteps(0).getMethod().getRan();
        long seed = q.getSeed() ^ ShadowGame.SEED_SALT;

        Recording rq = new Recording(g);
        long t = System.nanoTime();
        SearchResult resQ = new IsMcts(cq).search(rq, seed);
        long msQ = (System.nanoTime() - t) / 1_000_000;
        Recording r4 = new Recording(g);
        t = System.nanoTime();
        SearchResult res4 = new IsMcts(c4).search(r4, seed);
        long ms4 = (System.nanoTime() - t) / 1_000_000;
        if (!resQ.searched() || !res4.searched() || resQ.steps.isEmpty() || res4.steps.isEmpty()) {
            return head + "not searched: re-search failed (0.25x " + resQ + " / 4x " + res4 + ")".replace('\t', ' ');
        }
        Arms aq = Arms.of(resQ.steps.get(0), g);
        Arms a4 = Arms.of(res4.steps.get(0), g);
        double best = a4.q[a4.chosen];
        int p1 = a4.pos(a1.chosenIndex());
        int pq = a4.pos(aq.chosenIndex());
        boolean un1 = p1 < 0 || Double.isNaN(a4.q[p1]);
        boolean unq = pq < 0 || Double.isNaN(a4.q[pq]);
        double q41 = un1 ? res4.rootValue : a4.q[p1];
        double q4q = unq ? res4.rootValue : a4.q[pq];
        int[] idx = a4.idx;
        // the 1x and 0.25x arms in the 4x order (the same root game, so the same arms; -1 marks one missing there)
        java.util.function.BiFunction<Arms, Integer, String> nAt = (a, i) -> {
            int p = a.pos(idx[i]);
            return p < 0 ? "-1" : String.valueOf(a.n[p]);
        };
        java.util.function.BiFunction<Arms, Integer, String> qAt = (a, i) -> {
            int p = a.pos(idx[i]);
            return p < 0 || Double.isNaN(a.q[p]) ? "nan" : String.format("%.4f", a.q[p]);
        };
        java.util.function.BiFunction<Arms, Integer, String> lAt = (a, i) -> {
            int p = a.pos(idx[i]);
            return p < 0 ? "nan" : String.format("%.4f", a.logit[p]);
        };
        double[] vq = stats(rq.values);
        double[] v4 = stats(r4.values);
        List<String> row = List.of("ok", q.getType().name().replace("DECISION_TYPE_", ""),
            String.valueOf(q.getObservation().getGame().getTurn()), String.valueOf(q.getCandidatesCount()),
            String.valueOf(a4.idx.length), String.valueOf(ran.getBudget()), String.valueOf(ran.getSimulations()),
            String.valueOf(ms1), String.valueOf(resQ.budget), String.valueOf(msQ), String.valueOf(res4.budget),
            String.valueOf(ms4), String.valueOf(aq.chosenIndex()), String.valueOf(a1.chosenIndex()),
            String.valueOf(a4.chosenIndex()), f(q4q), f(q41), f(best), String.valueOf(unq), String.valueOf(un1),
            f(best - q4q), f(best - q41), f(ran.getRootValue()), f(ran.getRootEstimate()), f(resQ.rootValue),
            f(res4.rootValue), f(ran.getCVisit()), f(ran.getCScale()),
            a4.join(i -> String.valueOf(idx[i])), a4.join(i -> nAt.apply(a1, i)), a4.join(i -> qAt.apply(a1, i)),
            a4.join(i -> lAt.apply(a1, i)), a4.join(i -> nAt.apply(aq, i)), a4.join(i -> qAt.apply(aq, i)),
            a4.join(i -> String.valueOf(a4.n[i])), a4.join(i -> Double.isNaN(a4.q[i]) ? "nan" : String.format("%.4f", a4.q[i])),
            f(vq[1]), f(vq[0]), String.valueOf(rq.values.size()), f(v4[1]), String.valueOf(r4.values.size()));
        return head + String.join("\t", row);
    }

    static String f(double v) {
        return Double.isNaN(v) ? "nan" : String.format("%.5f", v);
    }

    /** Mean and (population) variance. */
    static double[] stats(List<Double> v) {
        if (v.isEmpty()) {
            return new double[] {Double.NaN, Double.NaN};
        }
        double m = 0;
        for (double x : v) {
            m += x;
        }
        m /= v.size();
        double s = 0;
        for (double x : v) {
            s += (x - m) * (x - m);
        }
        return new double[] {m, s / v.size()};
    }
}
