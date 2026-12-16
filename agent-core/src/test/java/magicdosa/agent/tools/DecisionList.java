package magicdosa.agent.tools;

import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.LogRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Measurement only: every searched decision of an agent seat in recorded logs, one line each, to draw an unselected sample. */
public final class DecisionList {
    public static void main(String[] args) throws java.io.IOException {
        try (var out = new java.io.PrintStream(args[0], java.nio.charset.StandardCharsets.UTF_8); var s = Files.walk(Path.of(args[1]))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".pb.gz") && !BehaviorMetrics.crashedCopy(p)).sorted().toList()) {
                List<LogRecord> records = LogText.read(f);
                var h = records.get(0).getHeader();
                for (LogRecord r : records) {
                    if (!r.hasDecision() || r.getDecision().getRequest().getDecisionId() == 0
                            || r.getDecision().getResponse().getStepsCount() == 0) {
                        continue;
                    }
                    var q = r.getDecision().getRequest();
                    DecisionStep st = r.getDecision().getResponse().getSteps(0);
                    if (!h.getAgentSeatsList().contains(q.getSeat()) || !st.getMethod().hasRan() || st.getCandidatesCount() < 2) {
                        continue;
                    }
                    out.println(String.join("\t", f.toString().replace('\\', '/'), String.valueOf(q.getSeat()),
                        BehaviorMetrics.side(f, q.getSeat()), String.valueOf(q.getDecisionId()), q.getType().name().replace("DECISION_TYPE_", ""),
                        BehaviorMetrics.deck(h, q.getSeat()), BehaviorMetrics.deck(h, 1 - q.getSeat()),
                        String.valueOf(q.getObservation().getGame().getTurn()), String.valueOf(st.getCandidatesCount()),
                        String.valueOf(st.getMethod().getRan().getRootValue())));
                }
            }
        }
    }
}
