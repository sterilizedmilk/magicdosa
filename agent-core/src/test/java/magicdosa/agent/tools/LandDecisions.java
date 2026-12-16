package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Measurement only (missed land drops, 2026-12-16): one line per own-turn priority that offered a land's front face, with
 * the recorded prior, Q and visits of every arm, for the turns metric 3 of {@link BehaviorMetrics} judges (same rule).
 * Reads recorded logs; nothing here is used in play. Usage: LandDecisions out.tsv log dir or file...
 */
public final class LandDecisions {
    public static void main(String[] args) throws java.io.IOException {
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(Path.of("res/cardsfolder"));
        try (var out = new java.io.PrintStream(args[0], java.nio.charset.StandardCharsets.UTF_8)) {
            for (int i = 1; i < args.length; i++) {
                List<Path> files;
                try (var s = Files.walk(Path.of(args[i]))) {
                    files = s.filter(p -> p.toString().endsWith(".pb.gz") && !BehaviorMetrics.crashedCopy(p)).sorted().toList();
                }
                for (Path f : files) {
                    try {
                        game(out, f, types);
                    } catch (Exception e) {
                        System.out.println("FAILED " + f + " " + e);
                    }
                }
            }
        }
    }

    private static void game(java.io.PrintStream out, Path f, BehaviorMetrics.Types types) throws java.io.IOException {
        List<LogRecord> records = LogText.read(f);
        var h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElse(null);
        GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst().orElse(null);
        if (h == null || over == null) {
            return;
        }
        for (int seat : h.getAgentSeatsList()) {
            Set<Integer> played = new HashSet<>();
            Map<Integer, Set<Long>> front = new HashMap<>();
            Map<Integer, Set<Long>> used = new HashMap<>();
            Map<Integer, StringBuilder> lines = new java.util.TreeMap<>();
            for (LogRecord r : records) {
                if (r.hasEvent() && r.getEvent().hasPlayLand() && r.getEvent().getPlayLand().getSeat() == seat) {
                    played.add(r.getEvent().getTurn());
                }
            }
            String own = BehaviorMetrics.deck(h, seat);
            String opp = BehaviorMetrics.deck(h, 1 - seat);
            for (LogRecord r : records) {
                if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat
                        || r.getDecision().getRequest().getDecisionId() == 0
                        || r.getDecision().getRequest().getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                    continue;
                }
                DecisionRequest q = r.getDecision().getRequest();
                Observation obs = q.getObservation();
                if (obs.getGame().getActiveSeat() != seat || q.getCandidatesList().stream().noneMatch(Candidate::hasPlayLand)) {
                    continue;
                }
                int turn = obs.getGame().getTurn();
                Set<Long> lands = front.computeIfAbsent(turn, k -> new HashSet<>());
                for (Candidate c : q.getCandidatesList()) {
                    if (c.hasPlayLand() && c.getPlayLand().getLand().getFace() <= 1) {
                        lands.add(c.getPlayLand().getCardId());
                    }
                }
                for (int i : r.getDecision().getAppliedList()) {
                    if (i < q.getCandidatesCount() && q.getCandidates(i).hasActivateAbility()
                            && lands.contains(q.getCandidates(i).getActivateAbility().getSourceId())) {
                        used.computeIfAbsent(turn, k -> new HashSet<>()).add(q.getCandidates(i).getActivateAbility().getSourceId());
                    }
                }
                if (r.getDecision().getResponse().getStepsCount() == 0) {
                    continue;
                }
                DecisionStep s = r.getDecision().getResponse().getSteps(0);
                int hand = 0;
                int handLands = 0;
                for (GameObject o : obs.getObjectsList()) {
                    if (o.getZone() == Zone.ZONE_HAND && o.getOwnerSeat() == seat) {
                        hand++;
                        handLands += ManaWaste.isLand(o, types) ? 1 : 0;
                    }
                }
                StringBuilder arms = new StringBuilder();
                for (int i = 0; i < s.getCandidatesCount(); i++) {
                    int at = s.getCandidates(i).getDone() ? -1 : s.getCandidates(i).getIndex();
                    Candidate c = at < 0 ? Candidate.getDefaultInstance() : q.getCandidates(at);
                    String kind = c.hasPass() ? "pass" : c.hasPlayLand() ? c.getPlayLand().getLand().getFace() <= 1 ? "land" : "back" : "other";
                    CandidateStats x = i < s.getCandidateStatsCount() ? s.getCandidateStats(i) : CandidateStats.getDefaultInstance();
                    arms.append(at).append(',').append(kind).append(',').append(i == s.getChosen() ? 1 : 0).append(',')
                        .append(x.getVisits()).append(',').append(x.hasMeanValue() ? x.getMeanValue() : Float.NaN).append(',')
                        .append(x.hasPrior() ? x.getPrior() : Float.NaN).append(',')
                        .append(i < s.getVisitRatioCount() ? s.getVisitRatio(i) : Float.NaN).append(';');
                }
                var run = s.getMethod().getRan();
                lines.computeIfAbsent(turn, k -> new StringBuilder()).append(String.join("\t",
                    f.toString().replace('\\', '/'), h.getMatchId(), String.valueOf(seat), BehaviorMetrics.side(f, seat), own, opp,
                    String.valueOf(turn), String.valueOf(q.getDecisionId()), obs.getGame().getStep().name().replace("STEP_", ""),
                    String.valueOf(obs.getStackCount()), String.valueOf(ManaWaste.lands(obs, seat, types)), String.valueOf(hand),
                    String.valueOf(handLands), String.valueOf(obs.getPlayers(seat).getLife()),
                    String.valueOf(obs.getPlayers(1 - seat).getLife()), played.contains(turn) ? "played" : "missed",
                    over.hasWinnerSeat() ? over.getWinnerSeat() == seat ? "won" : "lost" : "draw",
                    String.valueOf(run.getRootValue()), String.valueOf(run.getRootEstimate()),
                    run.getLeafModelSha256().length() > 8 ? run.getLeafModelSha256().substring(0, 8) : "-", arms)).append('\n');
            }
            lines.forEach((turn, b) -> {
                Set<Long> lands = front.get(turn);
                if (turn != over.getTurns() && !lands.isEmpty() && !used.getOrDefault(turn, Set.of()).containsAll(lands)) {
                    out.print(b);
                }
            });
        }
    }
}
