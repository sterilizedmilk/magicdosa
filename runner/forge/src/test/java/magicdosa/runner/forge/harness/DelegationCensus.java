package magicdosa.runner.forge.harness;

import magicdosa.protocol.v1.*;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * Measurement (2026-12-01 directive "remove every strength-affecting Forge AI delegation"): the intended delegations
 * of the logged games, by decision type and engine method, with the likely cause read from the request alone and
 * whether the choice could change the game at all. Reads logs only, decides nothing.
 *
 * <ul>
 *   <li>cause: {@code pregame} (mulligan, bottom cards, play or draw, sideboard), {@code always} (types the search never
 *       takes: mana payment, damage assignment, trigger order), {@code stack} (a triggered ability or a copy on the
 *       stack: a search copy cannot hold it), {@code inner} (a decision inside an action, no anchor or no search
 *       root), {@code priority} (a priority or declaration request with a copyable stack: should not occur with
 *       search), {@code root} (the same in a log without any search: a shadow-Forge-AI-only run, where search would
 *       take it).</li>
 *   <li>outcome: {@code forced} when the request leaves one possible answer (one candidate and min = max, or every
 *       candidate must be chosen in an unordered selection); such a delegation cannot affect play.</li>
 * </ul>
 *
 * <pre>DelegationCensus &lt;log folder&gt; [max games]</pre>
 */
public final class DelegationCensus {
    private DelegationCensus() {
    }

    private static final java.util.Set<DecisionType> PREGAME = java.util.Set.of(DecisionType.DECISION_TYPE_MULLIGAN,
        DecisionType.DECISION_TYPE_BOTTOM_CARDS, DecisionType.DECISION_TYPE_PLAY_OR_DRAW, DecisionType.DECISION_TYPE_SIDEBOARD);
    private static final java.util.Set<DecisionType> ALWAYS = java.util.Set.of(DecisionType.DECISION_TYPE_MANA_PAYMENT,
        DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT, DecisionType.DECISION_TYPE_TRIGGER_ORDER);
    private static final java.util.Set<DecisionType> ROOTS = java.util.Set.of(DecisionType.DECISION_TYPE_PRIORITY,
        DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, DecisionType.DECISION_TYPE_DECLARE_BLOCKERS);

    public static void main(String[] a) throws Exception {
        int maxGames = a.length > 1 ? Integer.parseInt(a[1]) : Integer.MAX_VALUE;
        List<Path> files = new ArrayList<>();
        try (var w = Files.walk(Path.of(a[0]))) {
            w.filter(p -> p.toString().endsWith(".pb.gz")).sorted().limit(maxGames).forEach(files::add);
        }
        long searchedGames = 0;
        long games = 0, decisions = 0, delegated = 0, forcedAll = 0;
        Map<String, long[]> byKey = new TreeMap<>();     // type | method | cause -> {count, forced, candidates sum}
        Map<String, Long> byStep = new TreeMap<>();      // type | method | step -> count
        Map<String, Long> stackTop = new TreeMap<>();    // stack cause: kind of the uncopyable item
        Map<String, Long> stackAbility = new TreeMap<>(); // stack cause: the uncopyable item's ability key
        for (Path f : files) {
            games++;
            List<DecisionRecord> recs = new ArrayList<>();
            boolean anySearch = false;
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(f)))) {
                LogRecord r;
                while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                    if (!r.hasDecision() || !r.getDecision().hasRequest()) {
                        continue;
                    }
                    DecisionRecord d = r.getDecision();
                    recs.add(d);
                    for (DecisionStep s : d.getResponse().getStepsList()) {
                        anySearch |= s.getMethod().hasRan();
                    }
                }
            }
            searchedGames += anySearch ? 1 : 0;
            for (DecisionRecord d : recs) {
                decisions++;
                if (d.getDecider() != Decider.DECIDER_INTENDED_DELEGATION) {
                    continue;
                }
                delegated++;
                DecisionRequest q = d.getRequest();
                DecisionType t = q.getType();
                String cause;
                String stackKind = null;
                for (StackItem s : q.getObservation().getStackList()) {
                    if (s.getKind() == StackItemKind.STACK_ITEM_KIND_TRIGGERED || s.getCopyOfId() != 0) {
                        stackKind = s.getCopyOfId() != 0 ? "copy" : "triggered";
                        if (!PREGAME.contains(q.getType()) && !ALWAYS.contains(q.getType())) {
                            stackAbility.merge(com.google.protobuf.TextFormat.shortDebugString(s.getAbility()), 1L, Long::sum);
                        }
                        break;
                    }
                }
                if (PREGAME.contains(t)) {
                    cause = "pregame";
                } else if (ALWAYS.contains(t)) {
                    cause = "always";
                } else if (stackKind != null) {
                    cause = "stack";
                    stackTop.merge(t.name().replace("DECISION_TYPE_", "") + " " + stackKind, 1L, Long::sum);
                } else if (ROOTS.contains(t)) {
                    cause = anySearch ? "priority" : "root";
                } else {
                    cause = "inner";
                }
                boolean forced = forced(q);
                forcedAll += forced ? 1 : 0;
                String method = d.getEngineDecision().replaceAll("\\(.*", "");
                long[] v = byKey.computeIfAbsent(t.name().replace("DECISION_TYPE_", "") + " | " + method + " | " + cause,
                    k -> new long[3]);
                v[0]++;
                v[1] += forced ? 1 : 0;
                v[2] += q.getCandidatesCount();
                byStep.merge(t.name().replace("DECISION_TYPE_", "") + " | " + method + " | "
                    + q.getObservation().getGame().getStep().name().replace("STEP_", ""), 1L, Long::sum);
            }
        }
        System.out.printf("games=%d decisions=%d intended delegations=%d (%.2f%%, %.2f per game), forced=%d, games with a search=%d%n",
            games, decisions, delegated, 100.0 * delegated / Math.max(1, decisions), delegated / (double) Math.max(1, games), forcedAll, searchedGames);
        final long g = games;
        System.out.println("type | method | cause: count  per-game  forced  mean candidates");
        byKey.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0])).forEach(e -> {
            long[] v = e.getValue();
            System.out.printf("  %-70s %7d %7.3f %7d %6.1f%n", e.getKey(), v[0], v[0] / (double) g, v[1], v[2] / (double) v[0]);
        });
        System.out.println("stack cause, by type and item kind:");
        stackTop.forEach((k, v) -> System.out.printf("  %-40s %7d%n", k, v));
        System.out.println("stack cause, by the first uncopyable item's ability key (top 15):");
        stackAbility.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(15)
            .forEach(e -> System.out.printf("  %7d  %s%n", e.getValue(), e.getKey()));
        System.out.println("type | method | step:");
        byStep.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue()))
            .forEach(e -> System.out.printf("  %-70s %7d%n", e.getKey(), e.getValue()));
    }

    /** One possible answer: a single candidate that must be taken, or an unordered selection that must take them all. */
    static boolean forced(DecisionRequest q) {
        int n = q.getCandidatesCount();
        SelectionConstraints c = q.getConstraints();
        if (n == 0) {
            return true;
        }
        if (q.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT || q.getType() == DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT
                || q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
            return n == 1;
        }
        return c.getMin() >= n && !c.getOrdered() || n == 1 && c.getMin() == 1 && !c.getOrdered();
    }
}
