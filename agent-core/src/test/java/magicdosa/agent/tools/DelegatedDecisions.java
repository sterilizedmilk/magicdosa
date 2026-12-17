package magicdosa.agent.tools;

import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.OnnxEvaluator;
import magicdosa.agent.policy.NetworkPolicy;
import magicdosa.agent.search.CombatFeatures;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The decisions of an agent seat the shadow's Forge AI answered (intended delegations), from existing logs only: why no
 * search answered them (read off the record: the decision type, and the seat's last asked decision in the same turn and
 * step), and what a model's policy head would have answered there (argmax, as P4' does), against Forge AI's answer. The
 * searched decisions of the same types are the control: the head against the search's answer, and the head's
 * probabilities computed here against the prior the search recorded (the same only when the logs' model is the one given).
 *
 * <p>Equal picks are compared by what they name (a card's oracle ID, zone and tapped state), so two copies of one card
 * count as the same answer. Requests are the logged ones with the derived inputs the response kept
 * ({@link CombatFeatures#asEncoded}).
 *
 * <p>Usage: {@code DelegatedDecisions <model.onnx or -> <mana payment: every Nth step, 0 none> <cardsfolder> <log dir>...}
 */
public final class DelegatedDecisions {
    private DelegatedDecisions() {}

    static final class Tally {
        int n;
        int forced;
        int agree;
        double chance;
        double entropy;
        double pForge;
        double topProb;
        int confidentOther; // the head gives another answer more than 0.9
        int judged;
        int steps;
        int differ;         // control: recorded prior not the one computed here
        int compared;
    }

    public static void main(String[] args) throws IOException {
        Evaluator net = args[0].equals("-") ? null : new OnnxEvaluator(Path.of(args[0]), new Encoder(Vocab.load()));
        int manaEvery = Integer.parseInt(args[1]);
        Map<String, Integer> causes = new TreeMap<>();
        Map<String, Integer> byDeck = new TreeMap<>();
        Map<String, Tally> head = new TreeMap<>();
        Map<String, Integer> games = new TreeMap<>();
        int mana = 0;
        ManaPaymentSurvey.Scripts scripts = new ManaPaymentSurvey.Scripts(Path.of(args[2]));
        Map<String, Integer> picks = new TreeMap<>();
        for (int a = 3; a < args.length; a++) {
            List<Path> files;
            try (Stream<Path> s = Files.walk(Path.of(args[a]))) {
                files = s.filter(p -> p.getFileName().toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path f : files) {
                List<LogRecord> records = magicdosa.agent.shadow.GameRecord.read(f);
                LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElseThrow();
                for (var p : h.getPlayersList()) {
                    games.merge(deck(h, p.getSeat()), 1, Integer::sum);
                }
                List<DecisionRecord> ds = new ArrayList<>();
                for (LogRecord r : records) {
                    if (r.getRecordCase() == LogRecord.RecordCase.DECISION && r.getDecision().hasRequest()) {
                        ds.add(r.getDecision());
                    }
                }
                ds.sort(java.util.Comparator.comparingLong(d -> d.getRequest().getDecisionId()));
                for (int i = 0; i < ds.size(); i++) {
                    DecisionRecord d = ds.get(i);
                    DecisionRequest r = d.getRequest();
                    boolean delegated = d.getDecider() == Decider.DECIDER_INTENDED_DELEGATION;
                    DecisionType t = r.getType();
                    String type = t.name().replace("DECISION_TYPE_", "");
                    String method = d.getEngineDecision();
                    if (delegated) {
                        String cause = cause(ds, i);
                        causes.merge(type + " | " + method + " | " + cause, 1, Integer::sum);
                        byDeck.merge(type + " | " + method + " | " + deck(h, r.getSeat()), 1, Integer::sum);
                    }
                    if (net == null) {
                        continue;
                    }
                    if (t == DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                        if (!delegated || manaEvery == 0 || mana++ % manaEvery != 0) {
                            continue;
                        }
                    } else if (!delegated && (!ForgeSearchGame.INNER_ROOTS.contains(t) || d.getResponse().getStepsCount() == 0
                            || !d.getResponse().getSteps(0).getMethod().hasRan())) {
                        continue;
                    }
                    String key = (delegated ? "delegated " : "searched ") + type;
                    judge(net, d, head.computeIfAbsent(key + " | " + (delegated ? method : "all"), k -> new Tally()));
                    if (delegated && t != DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                        judge(net, d, head.computeIfAbsent("by card " + type + " " + method + " | " + source(r, scripts), k -> new Tally()));
                        DecisionRequest q = CombatFeatures.asEncoded(r, d.getResponse());
                        if (!ForgeSearchGame.nothingFits(q)) {
                            picks.merge(type + " " + method + " | " + source(r, scripts) + " | Forge AI " + shown(q, d.getAppliedList(), scripts)
                                + " | head " + shown(q, new NetworkPolicy(net, "head").decide(q).getChosenList(), scripts), 1, Integer::sum);
                        }
                    }
                    if (delegated) {
                        judge(net, d, head.computeIfAbsent(key + " | deck " + deck(h, r.getSeat()), k -> new Tally()));
                    }
                }
            }
        }
        System.out.println("seats by deck " + games);
        System.out.println("\ndelegated decisions: type | method | cause");
        causes.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue())
            .forEach(e -> System.out.printf("%7d  %s%n", e.getValue(), e.getKey()));
        System.out.println("\ndelegated decisions: type | method | deck");
        byDeck.forEach((k, v) -> System.out.printf("%7d  %s%n", v, k));
        System.out.println("\nmost frequent answers: decision | source | Forge AI's | the head's");
        picks.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(70)
            .forEach(e -> System.out.printf("%6d  %s%n", e.getValue(), e.getKey()));
        System.out.println("\npolicy head: n, forced (one answer), judged, agree with the recorded answer, by chance,"
            + " entropy/uniform, mean P(recorded first pick), mean top P, top P > 0.9 on another answer, prior differs/compared");
        head.forEach((k, t) -> System.out.printf(Locale.ROOT,
            "%-60s n=%d forced=%d judged=%d agree=%.1f%% chance=%.1f%% entropy=%.2f pRecorded=%.2f top=%.2f confidentOther=%.1f%% prior=%d/%d%n",
            k, t.n, t.forced, t.judged, 100.0 * t.agree / Math.max(1, t.judged), 100 * t.chance / Math.max(1, t.judged),
            t.entropy / Math.max(1, t.steps), t.pForge / Math.max(1, t.steps), t.topProb / Math.max(1, t.steps),
            100.0 * t.confidentOther / Math.max(1, t.steps), t.differ, t.compared));
    }

    static String source(DecisionRequest r, ManaPaymentSurvey.Scripts scripts) {
        var c = r.getContext();
        String id = c.hasSpell() ? c.getSpell().getCard().getOracleId() : "";
        if (id.isEmpty()) {
            id = r.getObservation().getObjectsList().stream().filter(g -> g.getId() == c.getSourceId()).map(GameObject::getOracleId)
                .findFirst().orElse("");
        }
        return id.isEmpty() ? "-" : scripts.name(id);
    }

    static String objectName(DecisionRequest r, long id, ManaPaymentSurvey.Scripts scripts) {
        return r.getObservation().getObjectsList().stream().filter(g -> g.getId() == id)
            .map(g -> String.valueOf(ManaPaymentSurvey.nameOf(g, scripts))).findFirst().orElse("?");
    }

    /** The picks by card name or option label. */
    static String shown(DecisionRequest r, List<Integer> chosen, ManaPaymentSurvey.Scripts scripts) {
        List<String> out = new ArrayList<>();
        for (int i : chosen) {
            Candidate c = r.getCandidates(i);
            long id = c.hasCardId() ? c.getCardId() : c.hasTarget() ? c.getTarget().getEntityId() : 0;
            String n = r.getObservation().getObjectsList().stream().filter(g -> g.getId() == id)
                .map(g -> ManaPaymentSurvey.nameOf(g, scripts)).findFirst().orElse(null);
            out.add(n != null ? n : c.hasOption() ? "option " + c.getOption().getIndex() + " " + c.getOption().getLabel()
                : c.hasTriggerSource() ? objectName(r, c.getTriggerSource().getSourceId(), scripts)
                    + " " + c.getTriggerSource().getAbility().toString().replaceAll("oracle_id: \\S+|\\s+", " ").trim() : c.getActionCase().toString());
        }
        return out.toString();
    }

    static String deck(LogHeader h, int seat) {
        return h.getPlayersList().stream().filter(p -> p.getSeat() == seat).map(p -> p.getDeckName()).findFirst().orElse("?");
    }

    /** Why the search had no root here, read off the log. */
    static String cause(List<DecisionRecord> ds, int i) {
        DecisionRequest r = ds.get(i).getRequest();
        if (!ForgeSearchGame.INNER_ROOTS.contains(r.getType()) && !ForgeSearchGame.rootWithoutAnchor(r)) {
            return "not a search root";
        }
        var g = r.getObservation().getGame();
        if (g.getTurn() == 0) {
            return "before the first turn";
        }
        String whose = g.getActiveSeat() == r.getSeat() ? "own" : "opponent's";
        boolean combat = false;
        for (int k = i - 1; k >= 0; k--) {
            DecisionRequest q = ds.get(k).getRequest();
            var at = q.getObservation().getGame();
            if (at.getTurn() != g.getTurn() || at.getStep() != g.getStep()) {
                break;
            }
            if (q.getSeat() != r.getSeat()) {
                continue;
            }
            if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                return "asked priority in this step (stack not copyable or anchor lost)";
            }
            combat |= q.getType() == DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
                || q.getType() == DecisionType.DECISION_TYPE_DECLARE_BLOCKERS;
        }
        return combat ? "no asked priority since the combat declaration" : "no asked priority in this step, " + whose + " turn";
    }

    private static void judge(Evaluator net, DecisionRecord d, Tally t) {
        t.n++;
        DecisionRequest r = CombatFeatures.asEncoded(d.getRequest(), d.getResponse());
        List<Integer> recorded = new ArrayList<>(d.getAppliedList());
        if (ForgeSearchGame.nothingFits(r) || ForgeSearchGame.forced(r)) {
            t.forced++;
            return;
        }
        // the first step: the head's distribution
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            all.add(i);
        }
        List<Integer> step = new ArrayList<>(ForgeSearchGame.fits(r, all, List.of()));
        if (ForgeSearchGame.mayStop(r, List.of()) && !(r.getConstraints().getMin() == 1 && r.getConstraints().getMax() == 1)) {
            step.add(-1);
        }
        if (step.size() < 2) {
            t.forced++;
            return;
        }
        t.judged++;
        var resp = new NetworkPolicy(net, "head").decide(r);
        boolean ordered = r.getConstraints().getOrdered();
        t.agree += names(r, recorded, ordered).equals(names(r, resp.getChosenList(), ordered)) ? 1 : 0;
        float[] p = net.evaluate(r, step, List.of()).priors();
        t.steps++;
        double h = 0;
        double top = 0;
        double rec = 0;
        String first = recorded.isEmpty() ? "done" : name(r, recorded.get(0));
        double same = 0;
        Map<String, Double> byName = new TreeMap<>();
        for (int k = 0; k < p.length; k++) {
            h -= p[k] > 0 ? p[k] * Math.log(p[k]) : 0;
            byName.merge(step.get(k) < 0 ? "done" : name(r, step.get(k)), (double) p[k], Double::sum);
            boolean is = first.equals(step.get(k) < 0 ? "done" : name(r, step.get(k)));
            same += is ? 1 : 0;
            rec += is ? p[k] : 0;
        }
        for (double v : byName.values()) {
            top = Math.max(top, v);
        }
        t.entropy += h / Math.log(p.length);
        t.topProb += top;
        t.pForge += rec;
        t.chance += same / p.length;
        t.confidentOther += byName.entrySet().stream().anyMatch(e -> e.getValue() > 0.9 && !e.getKey().equals(first)) ? 1 : 0;
        if (d.getResponse().getStepsCount() > 0) {
            DecisionStep s = d.getResponse().getSteps(0);
            if (s.getCandidateStatsCount() == p.length && s.getCandidateStats(0).hasPrior()) {
                // recorded: the prior's logits; compared after a softmax
                double max = s.getCandidateStatsList().stream().mapToDouble(x -> x.getPrior()).max().orElse(0);
                double sum = s.getCandidateStatsList().stream().mapToDouble(x -> Math.exp(x.getPrior() - max)).sum();
                double diff = 0;
                // recorded: (1 - mix) x the policy + mix x uniform; candidates merged into one arm share a logit (left out)
                if (s.getCandidateStatsList().stream().map(x -> x.getPrior()).distinct().count() < p.length) {
                    return;
                }
                double mix = s.getMethod().getRan().getPriorMix();
                for (int k = 0; k < p.length; k++) {
                    diff = Math.max(diff, Math.abs((1 - mix) * p[k] + mix / p.length - Math.exp(s.getCandidateStats(k).getPrior() - max) / sum));
                }
                t.compared++;
                t.differ += diff > 0.02 ? 1 : 0;
            }
        }
    }

    private static List<String> names(DecisionRequest r, List<Integer> chosen, boolean ordered) {
        List<String> out = new ArrayList<>();
        chosen.forEach(i -> out.add(name(r, i)));
        if (!ordered && r.getType() != DecisionType.DECISION_TYPE_TRIGGER_ORDER) {
            out.sort(null);
        }
        return out;
    }

    /** What a candidate names, without entity IDs (two copies of a card in the same state are one answer). */
    static String name(DecisionRequest r, int i) {
        Candidate c = r.getCandidates(i);
        long id = c.hasCardId() ? c.getCardId() : c.hasTarget() && c.getTarget().hasEntityId() ? c.getTarget().getEntityId() : 0;
        if (id != 0) {
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getId() == id) {
                    return g.getOracleId() + (g.getOracleId().isEmpty() ? "#" + id : "") + " " + g.getZone() + " " + g.getControllerSeat()
                        + " " + g.getTapped() + " " + g.getCountersList();
                }
            }
        }
        if (c.hasTriggeredAbilityId()) {
            return "trigger " + c.getTriggerSource().getAbility() + " of " + c.getTriggerSource().getSourceId();
        }
        return c.toString();
    }
}
