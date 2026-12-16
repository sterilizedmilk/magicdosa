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
import java.util.List;
import java.util.Map;

/**
 * Measurement only (multi-step gains, 2026-12-16): one line per own priority decision of a Yawgmoth agent seat while the
 * Samwise loop of metric 11 ({@link DeckMetrics}) is assembled, with the arms that go on with the loop marked. Reads
 * recorded logs; nothing here is used in play. Usage: ComboDecisions out.tsv log dir or file...
 */
public final class ComboDecisions {
    public static void main(String[] args) throws java.io.IOException {
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(Path.of("res/cardsfolder"));
        try (var out = new java.io.PrintStream(args[0], java.nio.charset.StandardCharsets.UTF_8)) {
            for (int i = 1; i < args.length; i++) {
                List<Path> files;
                try (var s = Files.walk(Path.of(args[i]))) {
                    files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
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
        for (var p : h.getPlayersList()) {
            int seat = p.getSeat();
            if (!DeckMetrics.yawgmoth(p.getDeckName()) || !h.getAgentSeatsList().contains(seat)) {
                continue;
            }
            String opp = h.getPlayersList().stream().filter(o -> o.getSeat() != seat).map(o -> o.getDeckName()).findFirst().orElse("?");
            Map<Integer, Integer> total = DeckMetrics.returns(records, seat, types);
            Map<Integer, Integer> soFar = new HashMap<>();
            int viewer = DeckMetrics.viewer(records, seat);
            int asked = 0; // the seat's decisions so far, all types: differences count a lap's decisions
            for (LogRecord r : records) {
                if (r.hasEvent() && r.getEvent().getViewerSeat() == viewer && r.getEvent().hasActivateAbility()) {
                    var a = r.getEvent().getActivateAbility();
                    if (a.getSeat() == seat && a.getAbility().hasPrinted()
                            && DeckMetrics.FAMILIAR.equals(types.name(a.getAbility().getPrinted().getOracleId()))) {
                        soFar.merge(r.getEvent().getTurn(), 1, Integer::sum);
                    }
                    continue;
                }
                if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat) {
                    continue;
                }
                asked++;
                DecisionRequest q = r.getDecision().getRequest();
                Observation obs = q.getObservation();
                if (q.getType() != DecisionType.DECISION_TYPE_PRIORITY || !DeckMetrics.pieces(obs, seat, types).assembled()) {
                    continue;
                }
                Map<Long, GameObject> objects = new HashMap<>();
                int familiarsOut = 0;
                int foods = 0;
                for (GameObject o : obs.getObjectsList()) {
                    objects.put(o.getId(), o);
                    if (o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat) {
                        familiarsOut += DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types)) ? 1 : 0;
                        foods += "Food".equals(DeckMetrics.name(o, types)) || o.getCharacteristics().getTypesList().contains("Food") ? 1 : 0;
                    }
                }
                DecisionStep s = r.getDecision().getResponse().getStepsCount() == 0 ? null : r.getDecision().getResponse().getSteps(0);
                if (s == null) {
                    continue;
                }
                int turn = obs.getGame().getTurn();
                StringBuilder arms = new StringBuilder();
                for (int i = 0; i < s.getCandidatesCount(); i++) {
                    int at = s.getCandidates(i).getDone() ? -1 : s.getCandidates(i).getIndex();
                    Candidate c = at < 0 ? Candidate.getDefaultInstance() : q.getCandidates(at);
                    String kind = "other";
                    if (c.hasPass()) {
                        kind = "pass";
                    } else if (c.hasActivateAbility()) {
                        GameObject src = objects.get(c.getActivateAbility().getSourceId());
                        String n = src == null ? "" : DeckMetrics.name(src, types);
                        if (DeckMetrics.FAMILIAR.equals(n) && src.getZone() == Zone.ZONE_GRAVEYARD) {
                            kind = "return";
                        } else if (familiarsOut > 0 && src != null && src.getZone() == Zone.ZONE_BATTLEFIELD
                                && (DeckMetrics.FREE_OUTLETS.contains(n) || DeckMetrics.YAWGMOTH.equals(n)
                                    && c.getActivateAbility().getAbility().hasPrinted()
                                    && c.getActivateAbility().getAbility().getPrinted().getIndex() == 1)) {
                            kind = "outlet";
                        }
                    }
                    CandidateStats x = i < s.getCandidateStatsCount() ? s.getCandidateStats(i) : CandidateStats.getDefaultInstance();
                    arms.append(at).append(',').append(kind).append(',').append(i == s.getChosen() ? 1 : 0).append(',')
                        .append(x.getVisits()).append(',').append(x.hasMeanValue() ? x.getMeanValue() : Float.NaN).append(',')
                        .append(x.hasPrior() ? x.getPrior() : Float.NaN).append(';');
                }
                var run = s.getMethod().getRan();
                out.println(String.join("\t", f.toString().replace('\\', '/'), h.getMatchId(), String.valueOf(seat), opp,
                    String.valueOf(turn), String.valueOf(q.getDecisionId()), obs.getGame().getStep().name().replace("STEP_", ""),
                    obs.getGame().getActiveSeat() == seat ? "own" : "other", String.valueOf(obs.getStackCount()),
                    String.valueOf(soFar.getOrDefault(turn, 0)), String.valueOf(total.getOrDefault(turn, 0)),
                    String.valueOf(obs.getPlayers(1 - seat).getLife()), String.valueOf(obs.getPlayers(seat).getLife()),
                    String.join("+", new java.util.TreeSet<>(DeckMetrics.pieces(obs, seat, types).outlets())),
                    String.valueOf(familiarsOut), String.valueOf(foods), String.valueOf(asked),
                    over.hasWinnerSeat() && over.getWinnerSeat() == seat ? over.getTurns() == turn ? "won-now" : "won" : "not",
                    String.valueOf(run.getRootEstimate()), String.valueOf(run.getDepthMean()), String.valueOf(run.getDepthMax()),
                    String.valueOf(run.getSimulations()), arms));
            }
        }
    }
}
