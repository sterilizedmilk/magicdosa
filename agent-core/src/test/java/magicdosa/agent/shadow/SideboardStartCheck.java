package magicdosa.agent.shadow;

import magicdosa.agent.encoder.HandPrior;
import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.LeafNetwork;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Offline check (measurement only, 2026-12-18 coordinator: does the value network already see taking lands out as bad?):
 * for game-start MULLIGAN requests of game-1 logs (one per deck and opponent deck), the value network's game-start value
 * ({@link SideboardStart#values}, the mulligan table's way) of the registered 60 against 60s with k = 1..3 main lands
 * taken out and k sideboard nonland cards put in, and, as the control, the same sideboard cards in for k main nonland
 * cards out. Each on the play and on the draw, every variant dealt from the same hand seeds as the registered 60, so the
 * differences are paired. The match context is set to game 2 after the seat lost game 1.
 *
 * <pre>SideboardStartCheck &lt;out dir&gt; [--hands 300] [--variants 8] [--harvest 400] &lt;log dir&gt;...</pre>
 * The model: {@code -Dmagicdosa.search.leafModel}. Card characteristics are those seen in the first {@code --harvest} logs
 * (others: the land flag only, for the library summary). Needs no Forge.
 */
public final class SideboardStartCheck {
    private SideboardStartCheck() {
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        int hands = 300;
        int variants = 8;
        int harvest = 400;
        List<Path> roots = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--hands" -> hands = Integer.parseInt(args[++i]);
                case "--variants" -> variants = Integer.parseInt(args[++i]);
                case "--harvest" -> harvest = Integer.parseInt(args[++i]);
                default -> roots.add(Path.of(args[i]));
            }
        }
        Evaluator net = LeafNetwork.get();
        if (net == null) {
            throw new IllegalArgumentException("set -Dmagicdosa.search.leafModel");
        }
        List<Path> logs = new ArrayList<>();
        for (Path r : roots) {
            try (Stream<Path> s = Files.walk(r)) {
                s.filter(p -> p.getFileName().toString().endsWith(".pb.gz")).sorted().forEach(logs::add);
            }
        }
        Files.createDirectories(out);
        // bases: the first game-start MULLIGAN per (deck, opponent deck) in game-1 logs; characteristics from the
        // first logs read (every seat)
        Map<String, DecisionRequest> bases = new TreeMap<>();
        int read = 0;
        for (Path log : logs) {
            boolean g1 = log.getFileName().toString().endsWith("-g1.pb.gz");
            if (!(read < harvest || g1 && bases.size() < 16)) {
                continue;
            }
            read++;
            for (DecisionRequest q : requests(log)) {
                SideboardStart.remember(q.toBuilder().setObservation(q.getObservation().toBuilder().setMatch(
                    q.getObservation().getMatch().toBuilder().setMatchId("all"))).build());
                if (g1 && q.getType() == DecisionType.DECISION_TYPE_MULLIGAN
                        && PregameValue.mulligans(q.getObservation(), q.getSeat()) == 0) {
                    MatchContext m = q.getObservation().getMatch();
                    String k = player(m, q.getSeat()).getDeckName() + " v " + player(m, 1 - q.getSeat()).getDeckName();
                    bases.putIfAbsent(k, q);
                }
            }
        }
        System.out.println("bases " + bases.keySet() + " from " + read + " logs");
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("variants.tsv")))) {
            w.println("deck\topp\tside\tkind\tk\tvariant\tbase_value\tdelta\tse");
            for (Map.Entry<String, DecisionRequest> e : bases.entrySet()) {
                long t0 = System.nanoTime();
                DecisionRequest q = e.getValue();
                int seat = q.getSeat();
                // the characteristics gathered under the match ID "all"
                DecisionRequest base = q.toBuilder().setObservation(q.getObservation().toBuilder().setMatch(
                    q.getObservation().getMatch().toBuilder().setMatchId("all"))).build();
                MatchContext match = game2(base.getObservation().getMatch(), seat);
                Map<String, Integer> main = SideboardModelCounts.map(player(match, seat).getMainList());
                List<String> lands = new ArrayList<>(), nonlands = new ArrayList<>(), side = new ArrayList<>();
                main.forEach((c, n) -> {
                    for (int i = 0; i < n; i++) {
                        (Boolean.TRUE.equals(HandPrior.isLand(c)) ? lands : nonlands).add(c);
                    }
                });
                for (CardCount c : player(match, seat).getSideboardList()) {
                    if (Boolean.FALSE.equals(HandPrior.isLand(c.getOracleId()))) {
                        for (int i = 0; i < c.getCount(); i++) {
                            side.add(c.getOracleId());
                        }
                    }
                }
                List<Map<String, Integer>> vs = new ArrayList<>();
                List<String[]> labels = new ArrayList<>();
                vs.add(main);
                labels.add(new String[] {"registered", "0", "0"});
                SplittableRandom rnd = new SplittableRandom(e.getKey().hashCode());
                for (int k = 1; k <= 3; k++) {
                    for (int v = 0; v < variants; v++) {
                        List<String> ins = pick(side, k, rnd);
                        vs.add(swap(main, ins, pick(lands, k, rnd)));
                        labels.add(new String[] {"lands", String.valueOf(k), String.valueOf(v)});
                        vs.add(swap(main, ins, pick(nonlands, k, rnd)));
                        labels.add(new String[] {"nonlands", String.valueOf(k), String.valueOf(v)});
                    }
                }
                double[][] vals = SideboardStart.values(net, base, match, seat, vs, SideboardStart.seen(base), hands,
                    e.getKey().hashCode());
                String[] dk = e.getKey().split(" v ");
                for (int side2 = 0; side2 < 2; side2++) {
                    double[] b = slice(vals[0], side2, hands);
                    double bm = mean(b);
                    for (int i = 1; i < vs.size(); i++) {
                        double[] d = SideboardStart.paired(slice(vals[i], side2, hands), b);
                        w.printf(Locale.ROOT, "%s\t%s\t%s\t%s\t%s\t%s\t%.5f\t%.5f\t%.5f%n", dk[0], dk[1],
                            side2 == 0 ? "play" : "draw", labels.get(i)[0], labels.get(i)[1], labels.get(i)[2], bm, d[0], d[1]);
                    }
                }
                w.flush();
                System.out.printf(Locale.ROOT, "%s: %d variants x %d hands x 2 sides, %.0f s%n", e.getKey(), vs.size(), hands,
                    (System.nanoTime() - t0) / 1e9);
            }
        }
        System.exit(0);
    }

    /** The game-start requests of a log as agent-core encoded them live. */
    static List<DecisionRequest> requests(Path log) throws IOException {
        List<DecisionRequest> out = new ArrayList<>();
        for (LogRecord r : GameRecord.read(log)) {
            if (!r.hasDecision()) {
                continue;
            }
            DecisionRecord d = r.getDecision();
            DecisionRequest q = d.hasResponse()
                ? magicdosa.agent.search.CombatFeatures.asEncoded(d.getRequest(), d.getResponse()) : d.getRequest();
            out.add(q);
        }
        return out;
    }

    static MatchPlayer player(MatchContext m, int seat) {
        for (MatchPlayer p : m.getPlayersList()) {
            if (p.getSeat() == seat) {
                return p;
            }
        }
        throw new IllegalStateException("no seat " + seat);
    }

    /** Game 2, the seat lost game 1. */
    static MatchContext game2(MatchContext m, int seat) {
        MatchContext.Builder b = m.toBuilder().setGameNumber(2);
        for (int i = 0; i < b.getPlayersCount(); i++) {
            b.getPlayersBuilder(i).setGamesWon(b.getPlayers(i).getSeat() == seat ? 0 : 1);
        }
        return b.build();
    }

    static List<String> pick(List<String> cards, int k, SplittableRandom rnd) {
        List<String> a = new ArrayList<>(cards);
        for (int i = 0; i < k; i++) {
            Collections.swap(a, i, i + rnd.nextInt(a.size() - i));
        }
        return new ArrayList<>(a.subList(0, k));
    }

    static Map<String, Integer> swap(Map<String, Integer> main, List<String> ins, List<String> outs) {
        Map<String, Integer> v = new TreeMap<>(main);
        ins.forEach(c -> v.merge(c, 1, Integer::sum));
        outs.forEach(c -> {
            if (v.merge(c, -1, Integer::sum) == 0) {
                v.remove(c);
            }
        });
        return v;
    }

    static double[] slice(double[] row, int side, int hands) {
        return java.util.Arrays.copyOfRange(row, side * hands, (side + 1) * hands);
    }

    static double mean(double[] a) {
        double s = 0;
        for (double x : a) {
            s += x;
        }
        return s / a.length;
    }

    /** CardCount lists as maps (SideboardModel.map without loading a model). */
    static final class SideboardModelCounts {
        static Map<String, Integer> map(List<CardCount> counts) {
            return magicdosa.agent.model.SideboardModel.map(counts);
        }
    }
}
