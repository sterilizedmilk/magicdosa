package magicdosa.agent.tools;

import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.model.OnnxEvaluator;
import magicdosa.agent.search.CombatFeatures;
import magicdosa.agent.search.ScryTop;
import magicdosa.agent.shadow.GameRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline measurement of {@link ScryTop} (docs/scry-top.md, step 4): for each scry or surveil of the 12-18 report, the
 * seat's last priority request before it (where it chose the scry), the next draw's land chance before and after the
 * scry as {@link ScryTop} computes it, the cards' keep chances, and the time per decision (measurement only).
 * <p>
 * {@code ScryTopMeasure <model.onnx> <rows.tsv> <out.tsv> [every k-th not-short row, default 1] [temperature] [mix]};
 * rows.tsv as for {@link ScryTopProbe}. Card templates (identity and characteristics) are the first objects with a
 * known identity of each card in the logs read.
 */
public final class ScryTopMeasure {
    public static void main(String[] args) throws Exception {
        int every = args.length > 3 ? Integer.parseInt(args[3]) : 1;
        double temperature = args.length > 4 ? Double.parseDouble(args[4]) : ScryTop.TEMPERATURE;
        double mix = args.length > 5 ? Double.parseDouble(args[5]) : ScryTop.MIX;
        Map<String, List<String[]>> byLog = new LinkedHashMap<>();
        int notShort = 0;
        for (String line : Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8)) {
            String[] f = line.split("\t");
            if (!f[7].equals("1") && notShort++ % every != 0) {
                continue;
            }
            byLog.computeIfAbsent(f[0], k -> new ArrayList<>()).add(f);
        }
        Map<String, GameObject> templates = new HashMap<>();
        Map<String, List<LogRecord>> logs = new LinkedHashMap<>();
        for (String log : byLog.keySet()) {
            List<LogRecord> recs = GameRecord.read(Path.of(log));
            logs.put(log, recs);
            for (LogRecord r : recs) {
                if (r.hasDecision() && r.getDecision().hasRequest()) {
                    for (GameObject g : r.getDecision().getRequest().getObservation().getObjectsList()) {
                        if (!g.getOracleId().isEmpty() && g.hasCharacteristics() && !g.getToken()) {
                            templates.putIfAbsent(g.getOracleId(), GameObject.newBuilder().setOracleId(g.getOracleId())
                                .setFace(g.getFace()).setCharacteristics(g.getCharacteristics()).build());
                        }
                    }
                }
            }
        }
        System.out.println("logs " + logs.size() + ", card templates " + templates.size());
        int done = 0;
        long nanos = 0;
        int evaluations = 0;
        try (OnnxEvaluator net = new OnnxEvaluator(Path.of(args[0]), new Encoder(Vocab.load()));
             PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8))) {
            out.println("log\tdecision\tseat\tdeck\tcard\tis_land\tkept\tshort\tlands_bf\tlands_hand\town_turns\tkind"
                + "\tpriority_decision\tunknown\tland_before\tland_after\tkeep_land\tkeep_nonland\tevaluations\tms\tmissing_templates");
            for (var e : byLog.entrySet()) {
                List<LogRecord> recs = logs.get(e.getKey());
                for (String[] f : e.getValue()) {
                    long scry = Long.parseLong(f[1]);
                    int seat = Integer.parseInt(f[2]);
                    DecisionRequest before = null;
                    for (LogRecord r : recs) {
                        if (!r.hasDecision() || !r.getDecision().hasRequest()) {
                            continue;
                        }
                        DecisionRequest q = r.getDecision().getRequest();
                        if (q.getDecisionId() == scry) {
                            break;
                        }
                        if (q.getSeat() == seat && q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                            before = CombatFeatures.asEncoded(q, r.getDecision().getResponse());
                        }
                    }
                    if (before == null) {
                        continue;
                    }
                    boolean surveil = f[11].equals("surveil");
                    int[] missing = {0};
                    long t0 = System.nanoTime();
                    ScryTop.Result res = ScryTop.compute(before, seat, 1, surveil, id -> {
                        GameObject t = templates.get(id);
                        if (t == null) {
                            missing[0]++;
                        }
                        return t;
                    }, net, temperature, mix);
                    long dt = System.nanoTime() - t0;
                    if (res == null) {
                        continue;
                    }
                    nanos += dt;
                    evaluations += res.evaluations();
                    double kl = 0, kn = 0, pl = 0, pn = 0;
                    for (ScryTop.CardOdds c : res.cards()) {
                        if (c.land()) {
                            kl += c.p() * c.keep();
                            pl += c.p();
                        } else {
                            kn += c.p() * c.keep();
                            pn += c.p();
                        }
                    }
                    out.printf("%s\t%.6f\t%.6f\t%.4f\t%.4f\t%d\t%.2f\t%d%n", String.join("\t", e.getKey(), f[1], f[2], f[3], f[4], f[5], f[6],
                        f[7], f[8], f[9], f[10], f[11], String.valueOf(before.getDecisionId()), String.valueOf(res.unknown())),
                        res.landBefore(), res.landAfter(), pl == 0 ? Double.NaN : kl / pl, pn == 0 ? Double.NaN : kn / pn,
                        res.evaluations(), dt / 1e6, missing[0]);
                    done++;
                }
            }
        }
        System.out.printf("decisions %d, network evaluations %d (%.1f per decision), %.1f ms per decision%n", done, evaluations,
            evaluations / Math.max(1.0, done), nanos / 1e6 / Math.max(1, done));
    }
}
