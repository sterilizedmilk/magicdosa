package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.LeafNetwork;
import magicdosa.agent.tools.LogText;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Calibration of the value network's start-position values before {@code -Dmagicdosa.pregame.valueNetwork} goes on
 * (docs/pregame-value.md "Before the switch goes on: calibration"; design 보정 검증). Reads game logs of runs with the
 * module off (imitation: Forge AI decides both seats through the decision layer) and, at every MULLIGAN, BOTTOM_CARDS
 * and PLAY_OR_DRAW request, writes one TSV row with what {@link PregameValue} would compute there next to what the
 * teacher did and the seat's game result:
 *
 * <ul>
 *   <li>{@code v_here}: the value of the start position as it is (the module's valuation, no edit), on the request as
 *       agent-core encoded it live (with the summaries recorded on the answer, as the shards have them);</li>
 *   <li>MULLIGAN: {@code keep_best} / {@code keep_mean} (cards still owed bottomed the best way / mean over the ways),
 *       {@code mull_best} (the module's mulligan value: the mean over the dealt hands of each hand's best bottom cards,
 *       the same samples as the module) and {@code mull_mean} (each dealt hand's mean over its bottom combinations
 *       instead: the best-of-combinations bias is mull_best - mull_mean), {@code module} keep or mulligan;</li>
 *   <li>BOTTOM_CARDS: {@code teacher_value} (after the teacher's bottom cards), {@code best_value}, {@code mean_value};</li>
 *   <li>PLAY_OR_DRAW: {@code play} and {@code draw} (the module's means), {@code module} play or draw.</li>
 * </ul>
 *
 * <pre>PregameCalibration &lt;out.tsv&gt; [--threads N] [--games list.txt] &lt;log root&gt;...</pre>
 *
 * {@code --games}: shard paths (one per line, a pretrain split's {@code held_out} list): only those games, the log
 * {@code <set>/logs/u<i>/<name>.pb.gz} of the shard {@code <set>/shards/<name>.arrow}. The model:
 * {@code -Dmagicdosa.search.leafModel}. Needs no Forge.
 */
public final class PregameCalibration {
    private PregameCalibration() {
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        int threads = 4;
        Path games = null;
        List<Path> roots = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--threads" -> threads = Integer.parseInt(args[++i]);
                case "--games" -> games = Path.of(args[++i]);
                default -> roots.add(Path.of(args[i]));
            }
        }
        Evaluator net = LeafNetwork.get();
        if (net == null) {
            throw new IllegalArgumentException("set -Dmagicdosa.search.leafModel");
        }
        List<Path> logs = games != null ? fromShards(games) : fromRoots(roots);
        System.out.println("PREGAME logs: " + logs.size() + ", model " + LeafNetwork.fileName());
        PregameValue pv = new PregameValue(net);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<List<String>>> rows = new ArrayList<>();
        AtomicInteger done = new AtomicInteger();
        for (Path log : logs) {
            rows.add(pool.submit(() -> {
                List<String> r = game(pv, log);
                int n = done.incrementAndGet();
                if (n % 100 == 0) {
                    System.out.println("PREGAME " + n + " of " + logs.size());
                }
                return r;
            }));
        }
        int n = 0;
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8))) {
            w.println(String.join("\t", "game", "seat", "starting_seat", "type", "decision", "mulligans", "hand_size",
                "hand", "teacher", "v_here", "keep_best", "keep_mean", "mull_best", "mull_mean", "teacher_value",
                "best_value", "mean_value", "play", "draw", "module", "result"));
            for (Future<List<String>> f : rows) {
                for (String line : f.get()) {
                    w.println(line);
                    n++;
                }
            }
        }
        pool.shutdown();
        System.out.println("PREGAME rows: " + n + " -> " + out);
    }

    static List<Path> fromShards(Path list) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String line : Files.readAllLines(list)) {
            line = line.strip();
            if (line.isEmpty()) {
                continue;
            }
            Path shard = Path.of(line);
            String name = shard.getFileName().toString().replaceFirst("\\.arrow$", "");
            String unit = "u" + name.substring(2, name.indexOf('-'));   // im<i>-<match>-g<k>
            Path log = shard.getParent().getParent().resolve("logs").resolve(unit).resolve(name + ".pb.gz");
            if (!Files.exists(log)) {
                throw new IOException("no log for " + shard + " at " + log);
            }
            out.add(log);
        }
        return out;
    }

    static List<Path> fromRoots(List<Path> roots) throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path root : roots) {
            try (Stream<Path> s = Files.walk(root)) {
                s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().forEach(out::add);
            }
        }
        return out;
    }

    /** The rows of one game: its pregame requests in log order. */
    static List<String> game(PregameValue pv, Path log) throws IOException {
        List<LogRecord> records = LogText.read(log);
        GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst()
            .orElse(null);
        String name = log.getFileName().toString().replaceFirst("\\.pb\\.gz$", "");
        List<String> out = new ArrayList<>();
        for (LogRecord r : records) {
            if (!r.hasDecision()) {
                continue;
            }
            DecisionRecord d = r.getDecision();
            DecisionRequest q = d.getRequest();
            DecisionType t = q.getType();
            if (t != DecisionType.DECISION_TYPE_MULLIGAN && t != DecisionType.DECISION_TYPE_BOTTOM_CARDS
                && t != DecisionType.DECISION_TYPE_PLAY_OR_DRAW) {
                continue;
            }
            out.add(row(pv, name, d, over));
        }
        return out;
    }

    static String row(PregameValue pv, String game, DecisionRecord d, GameOver over) {
        // the request as agent-core encoded it live: the combat summary, available mana and derived inputs agent-core
        // attached (ShadowGame, before PregameValue answers) are recorded on the answer, not on the logged request
        // (ShardWriter reads them the same way). Without this the values miss inputs the network was trained with
        // (2026-12-07: gen0's 5c-1 first run, ECE 0.055, was mostly that)
        DecisionRequest q = d.hasResponse() ? magicdosa.agent.search.CombatFeatures.asEncoded(d.getRequest(), d.getResponse())
            : d.getRequest();
        Observation o = q.getObservation();
        int seat = q.getSeat();
        int m = PregameValue.mulligans(o, seat);
        List<Long> hand = PregameValue.handIds(o, seat);
        List<String> handOracles = new ArrayList<>();
        for (long id : hand) {
            handOracles.add(oracle(o, id));
        }
        String result = over == null || !over.hasWinnerSeat() ? "" : over.getWinnerSeat() == seat ? "1" : "0";
        double here = pv.value(q, o);
        String[] f = new String[21];
        java.util.Arrays.fill(f, "");
        f[0] = game;
        f[1] = Integer.toString(seat);
        f[2] = o.getMatch().hasStartingSeat() ? Integer.toString(o.getMatch().getStartingSeat()) : "";
        f[3] = q.getType().name().replace("DECISION_TYPE_", "");
        f[4] = Long.toString(q.getDecisionId());
        f[5] = Integer.toString(m);
        f[6] = Integer.toString(hand.size());
        f[7] = String.join(",", handOracles);
        f[9] = num(here);
        f[20] = result;
        List<Integer> applied = d.getAppliedCount() > 0 ? d.getAppliedList()
            : d.hasResponse() ? d.getResponse().getChosenList() : List.of();
        SplittableRandom rng = new SplittableRandom(q.getSeed() ^ 0x6D756C6C6967616EL);   // the module's samples
        switch (q.getType()) {
            case DECISION_TYPE_MULLIGAN -> {
                f[8] = applied.isEmpty() ? "" : q.getCandidates(applied.get(0)).getKeep() ? "keep" : "mulligan";
                int owed = Math.max(0, hand.size() - (PregameValue.HAND - m));
                double[] keep = bestAndMean(pv, q, o, seat, hand, owed);
                double mullBest = 0;
                double mullMean = 0;
                for (int i = 0; i < PregameValue.SAMPLES; i++) {
                    Observation dealt = PregameValue.deal(o, seat, rng, m + 1);
                    double[] v = bestAndMean(pv, q, dealt, seat, PregameValue.handIds(dealt, seat),
                        Math.min(PregameValue.HAND, m + 1));
                    mullBest += v[0];
                    mullMean += v[1];
                }
                mullBest /= PregameValue.SAMPLES;
                mullMean /= PregameValue.SAMPLES;
                f[10] = num(keep[0]);
                f[11] = num(keep[1]);
                f[12] = num(mullBest);
                f[13] = num(mullMean);
                f[19] = keep[0] >= mullBest ? "keep" : "mulligan";
            }
            case DECISION_TYPE_BOTTOM_CARDS -> {
                int k = q.getConstraints().getMin();
                List<Long> cands = new ArrayList<>();
                for (Candidate c : q.getCandidatesList()) {
                    cands.add(c.getCardId());
                }
                List<Long> teacher = new ArrayList<>();
                List<String> names = new ArrayList<>();
                for (int i : applied) {
                    teacher.add(cands.get(i));
                    names.add(oracle(o, cands.get(i)));
                }
                f[8] = String.join(",", names);
                if (teacher.size() == k) {
                    f[14] = num(pv.value(q, PregameValue.bottomed(o, seat, teacher)));
                }
                double[] v = bestAndMean(pv, q, o, seat, cands, k);
                f[15] = num(v[0]);
                f[16] = num(v[1]);
            }
            case DECISION_TYPE_PLAY_OR_DRAW -> {
                f[8] = applied.isEmpty() ? "" : q.getCandidates(applied.get(0)).getPlay() ? "play" : "draw";
                int other = PregameValue.otherSeat(o, seat);
                double play = 0;
                double draw = 0;
                for (int i = 0; i < PregameValue.SAMPLES; i++) {
                    Observation dealt = PregameValue.dealBoth(o, seat, rng);
                    play += pv.value(q, PregameValue.starting(dealt, seat));
                    draw += pv.value(q, PregameValue.starting(dealt, other));
                }
                f[17] = num(play / PregameValue.SAMPLES);
                f[18] = num(draw / PregameValue.SAMPLES);
                f[19] = play >= draw ? "play" : "draw";
            }
            default -> throw new IllegalStateException();
        }
        return String.join("\t", f);
    }

    /** The best and the mean value over the ways of putting {@code k} of {@code hand} on the bottom. */
    static double[] bestAndMean(PregameValue pv, DecisionRequest q, Observation o, int seat, List<Long> hand, int k) {
        if (k <= 0) {
            double v = pv.value(q, o);
            return new double[] {v, v};
        }
        int[] idx = new int[k];
        for (int i = 0; i < k; i++) {
            idx[i] = i;
        }
        double best = -1;
        double sum = 0;
        int n = 0;
        while (true) {
            List<Long> bottom = new ArrayList<>();
            for (int i : idx) {
                bottom.add(hand.get(i));
            }
            double v = pv.value(q, PregameValue.bottomed(o, seat, bottom));
            best = Math.max(best, v);
            sum += v;
            n++;
            int i = k - 1;
            while (i >= 0 && idx[i] == hand.size() - k + i) {
                i--;
            }
            if (i < 0) {
                break;
            }
            idx[i]++;
            for (int j = i + 1; j < k; j++) {
                idx[j] = idx[j - 1] + 1;
            }
        }
        return new double[] {best, sum / n};
    }

    private static String oracle(Observation o, long id) {
        for (GameObject g : o.getObjectsList()) {
            if (g.getId() == id) {
                return g.getOracleId();
            }
        }
        return "?";
    }

    private static String num(double v) {
        return String.format(Locale.ROOT, "%.5f", v);
    }
}
