package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Measurement only: every searched decision's network value with the game's result (is the value right near 0 and 1?), and
 * the priorities where a named card was offered as a spell.
 */
public final class ValueEnds {
    public static void main(String[] args) throws java.io.IOException {
        BehaviorMetrics.Types types = args.length > 2 && !args[2].isEmpty() ? new BehaviorMetrics.CardScripts(Path.of("res/cardsfolder")) : null;
        try (var out = new java.io.PrintStream(args[0], java.nio.charset.StandardCharsets.UTF_8); var s = Files.walk(Path.of(args[1]))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".pb.gz") && !BehaviorMetrics.crashedCopy(p)).sorted().toList()) {
                List<LogRecord> records;
                try {
                    records = LogText.read(f);
                } catch (java.io.IOException e) {
                    continue; // still being written
                }
                var h = records.get(0).getHeader();
                var over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst().orElse(null);
                if (over == null) {
                    continue;
                }
                for (LogRecord r : records) {
                    if (!r.hasDecision() || r.getDecision().getRequest().getDecisionId() == 0
                            || r.getDecision().getResponse().getStepsCount() == 0) {
                        continue;
                    }
                    var q = r.getDecision().getRequest();
                    DecisionStep st = r.getDecision().getResponse().getSteps(0);
                    if (!h.getAgentSeatsList().contains(q.getSeat()) || !st.getMethod().hasRan()) {
                        continue;
                    }
                    String cast = "-";
                    if (types != null) {
                        String chosen = "";
                        for (int i = 0; i < q.getCandidatesCount(); i++) {
                            Candidate c = q.getCandidates(i);
                            for (GameObject o : c.hasCastSpell() ? q.getObservation().getObjectsList() : List.<GameObject>of()) {
                                if (o.getId() == c.getCastSpell().getCardId() && args[2].equals(DeckMetrics.name(o, types))) {
                                    cast = "offered";
                                    chosen += r.getDecision().getResponse().getChosenList().contains(i) ? "chosen" : "";
                                }
                            }
                        }
                        long theirs = q.getObservation().getObjectsList().stream().filter(o -> o.getZone() == Zone.ZONE_BATTLEFIELD
                            && o.getControllerSeat() != q.getSeat() && o.getCharacteristics().getTypesList().contains("Creature")).count();
                        cast += chosen + ":" + theirs + ":" + q.getObservation().getStackCount();
                    }
                    out.println(String.join("\t", f.toString().replace('\\', '/'), String.valueOf(q.getSeat()),
                        BehaviorMetrics.side(f, q.getSeat()), String.valueOf(q.getDecisionId()), BehaviorMetrics.deck(h, q.getSeat()),
                        BehaviorMetrics.deck(h, 1 - q.getSeat()), String.valueOf(q.getObservation().getGame().getTurn()),
                        String.valueOf(st.getMethod().getRan().getRootEstimate()),
                        String.valueOf(st.getMethod().getRan().getRootValue()), st.getMethod().getRan().getLeafModelSha256(),
                        !over.hasWinnerSeat() ? "0.5" : over.getWinnerSeat() == q.getSeat() ? "1" : "0", over.getReason().name(), cast));
                }
            }
        }
    }
}
