package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.LeafNetwork;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.LogRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Fixed-hand check of the per-match mulligan values (measurement only, 2026-12-07): for each root of a roots.tsv
 * (lands, game, seat, decision, module, teacher, log) the MULLIGAN request as agent-core encoded it live, decided by
 * {@link PregameValue} with a fresh table (each root is another match), its values and the table's time.
 * <pre>MulliganTableCheck &lt;roots.tsv&gt; &lt;out.tsv&gt;</pre> The model: {@code -Dmagicdosa.search.leafModel}. Needs no Forge.
 */
public final class MulliganTableCheck {
    private MulliganTableCheck() {
    }

    public static void main(String[] args) throws Exception {
        Evaluator net = LeafNetwork.get();
        if (net == null) {
            throw new IllegalArgumentException("set -Dmagicdosa.search.leafModel");
        }
        List<String> lines = Files.readAllLines(Path.of(args[0]));
        try (var w = new java.io.PrintWriter(Files.newBufferedWriter(Path.of(args[1])))) {
            w.println("lands\tgame\tdecision\tmodule\tteacher\ttable\tkeep\tv6\tv5\tv4\tevaluations\tms");
            for (String line : lines.subList(1, lines.size())) {
                String[] f = line.split("\t", -1);
                if (f.length < 7 || f[6].isEmpty()) {
                    continue;
                }
                long decision = Long.parseLong(f[3]);
                int seat = Integer.parseInt(f[2]);
                DecisionRecord d = null;
                for (LogRecord r : GameRecord.read(Path.of(f[6]))) {
                    if (r.hasDecision() && r.getDecision().getRequest().getDecisionId() == decision
                            && r.getDecision().getRequest().getType() == DecisionType.DECISION_TYPE_MULLIGAN
                            && r.getDecision().getRequest().getSeat() == seat) {
                        d = r.getDecision();
                        break;
                    }
                }
                if (d == null) {
                    continue;
                }
                var q = d.hasResponse() ? magicdosa.agent.search.CombatFeatures.asEncoded(d.getRequest(), d.getResponse())
                    : d.getRequest();
                MulliganTable.clear();
                long t0 = System.nanoTime();
                DecisionResponse resp = new PregameValue(net).decide(q);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                var mv = resp.getSteps(0).getDiagnostics().getMulligan();
                boolean keep = q.getCandidates(resp.getChosen(0)).getKeep();
                w.printf("%s\t%s\t%s\t%s\t%s\t%s\t%.4f\t%.4f\t%.4f\t%.4f\t%d\t%d%n", f[0], f[1], f[3], f[4], f[5],
                    keep ? "keep" : "mulligan", mv.getKeep(), mv.getV6(), mv.getV5(), mv.getV4(), mv.getEvaluations(), ms);
                w.flush();
                System.out.println(f[1] + " lands " + f[0] + " -> " + (keep ? "keep" : "mulligan") + " " + ms + " ms");
            }
        }
        System.exit(0);
    }
}
