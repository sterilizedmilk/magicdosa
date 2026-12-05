package magicdosa.agent.search;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Prior inheritance between consecutive Gumbel searches of one seat (2026-12-05, user follow-up to the search-noise
 * study; {@code -Dmagicdosa.search.inheritPrior}, protocol 41, docs/search.md "Prior inheritance"). A Gumbel search
 * starts a fresh tree, so a decision the previous search already searched below the action the seat then played (a
 * fetch's card choice below its activation) is judged again from the network's policy alone. When the previous tree
 * holds this decision (the seat's node below the played action, matched by the tree's node key or, failing that, by the
 * decision's type and its candidates' canonical names), the previous search's improved policy at that node
 * (softmax(logits + sigma(q_tilde)), the completed-Q target's formula with the root's floor) becomes the root's prior:
 * blended into the network's policy over the actions it names ({@link #blend}), then mixed with the uniform share as
 * before. No visits are inherited: sequential halving runs its own schedule. Modes:
 * <ul>
 *   <li>{@code off}: the network's policy alone (the search before 2026-12-05);</li>
 *   <li>{@code policy} (default): the improved policy as the prior;</li>
 *   <li>{@code q}: also the previous node's visits and summed rewards in the root's sigma (the halving's and the
 *       answer's Q; the visit schedule and the recorded visits stay this search's own).</li>
 * </ul>
 * The seat's root library is no reason to start afresh: its cards are the deck list minus the known zones and their
 * order is random (a fetch shuffles it anyway), so revealing it at the choice adds nothing the earlier search lacked.
 */
public final class PriorInheritance {
    public enum Mode { OFF, POLICY, POLICY_AND_Q }

    public static volatile Mode MODE = mode(System.getProperty("magicdosa.search.inheritPrior", "policy"));

    /**
     * Measurement only (2026-12-06, re-search study, item E): find the previous tree's node even with the mode off and
     * print what it held ({@link #describe}); the search itself is unchanged when the mode is off.
     */
    public static final boolean MEASURE = Boolean.getBoolean("magicdosa.search.reuseMeasure");

    /** Whether the previous tree's node is looked up at all (the mode, or the measurement). */
    public static boolean tracking() {
        return MODE != Mode.OFF || MEASURE;
    }

    static Mode mode(String s) {
        return switch (s) {
            case "off", "false" -> Mode.OFF;
            case "policy", "true", "on" -> Mode.POLICY;
            case "q", "policy+q" -> Mode.POLICY_AND_Q;
            default -> throw new IllegalArgumentException("magicdosa.search.inheritPrior: off, policy or q, not " + s);
        };
    }

    private PriorInheritance() {
    }

    /** A seat's previous Gumbel search: its tree, its game (names), the seat and the root action it played. */
    public record Previous(IsMcts.Tree tree, ForgeSearchGame game, int seat, String played, SearchConfig.Gumbel gumbel) {
    }

    /**
     * What the next search's root takes over: the improved policy by root action, the visits of the node it came from,
     * with {@link Mode#POLICY_AND_Q} the (visits, summed reward) by root action (else null), and how the node matched
     * ("key" or "names").
     */
    public record Inherited(Map<String, Double> policy, long visits, Map<String, double[]> q, String match,
                            Map<String, Long> nodeVisits) {
    }

    /** The previous tree's node for {@code next}'s root and what it hands on; null when there is none. */
    public static Inherited inherit(Previous prev, ForgeSearchGame next) {
        if (!tracking() || prev == null || prev.played() == null) {
            return null;
        }
        IsMcts.Edge played = prev.tree().root.edges.get(prev.played());
        if (played == null) {
            return null;
        }
        String key = next.rootNodeKey();
        String signature = next.rootNodeSignature();
        Deque<Map.Entry<String, IsMcts.Node>> queue = new ArrayDeque<>();
        boolean continued = false;
        for (Map.Entry<String, IsMcts.Node> e : played.next.entrySet()) {
            IsMcts.Node n = e.getValue();
            if (n.continuation && n.seat == prev.seat()) {
                continued = true; // a multi-pick root answered with one candidate: its "done" step comes first
                IsMcts.Edge done = n.edges.get(ForgeSearchGame.DONE);
                if (done != null) {
                    queue.addAll(done.next.entrySet());
                }
            }
        }
        if (!continued) {
            queue.addAll(played.next.entrySet());
        }
        IsMcts.Node best = null;
        String bestInfo = null;
        boolean bestExact = false;
        Set<IsMcts.Node> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        while (!queue.isEmpty()) {
            Map.Entry<String, IsMcts.Node> q = queue.poll();
            IsMcts.Node n = q.getValue();
            if (!seen.add(n)) {
                continue;
            }
            if (!n.continuation && n.seat == prev.seat() && n.visits > 0) {
                String info = q.getKey().substring(q.getKey().indexOf('|') + 1);
                boolean exact = info.equals(key);
                boolean names = !exact && signature != null && signature.equals(prev.game().nodeSignature(info));
                if ((exact || names) && (best == null || (exact && !bestExact)
                        || (exact == bestExact && n.visits > best.visits))) {
                    best = n;
                    bestInfo = info;
                    bestExact = exact;
                }
            }
            for (IsMcts.Edge e : n.edges.values()) {
                queue.addAll(e.next.entrySet());
            }
        }
        if (best == null) {
            return null;
        }
        // the node's actions: those the network priced (all of them) and those visited
        Set<String> actions = new LinkedHashSet<>();
        if (best.logits != null) {
            actions.addAll(best.logits.keySet());
        }
        actions.addAll(best.edges.keySet());
        List<String> acts = new ArrayList<>(actions);
        int k = acts.size();
        long[] n = new long[k];
        double[] mean = new double[k];
        double[] lg = best.logits == null ? null : new double[k];
        for (int i = 0; i < k; i++) {
            IsMcts.Edge e = best.edges.get(acts.get(i));
            n[i] = e == null ? 0 : e.visits;
            mean[i] = e == null || e.visits == 0 ? Double.NaN : e.reward / e.visits;
            if (lg != null) {
                Double x = best.logits.get(acts.get(i));
                lg[i] = x == null ? Double.NaN : x;
            }
        }
        SearchConfig.Gumbel g = prev.gumbel();
        double[] pi = GumbelMath.improvedPolicy(lg, n, mean, best.netValue, null, g.cVisit(), g.cScale(), g.normalize(),
            g.qFloor());
        Map<String, Double> byName = new HashMap<>();
        Map<String, double[]> statsByName = new HashMap<>();
        for (int i = 0; i < k; i++) {
            byName.merge(acts.get(i), pi[i], Double::sum);
            IsMcts.Edge e = best.edges.get(acts.get(i));
            if (e != null && e.visits > 0) {
                statsByName.merge(acts.get(i), new double[] {e.visits, e.reward}, (a, b) -> new double[] {a[0] + b[0], a[1] + b[1]});
            }
        }
        // the next root's actions by canonical name; identical candidates share their name's mass
        List<String> rootActions = next.rootActions();
        Map<String, Integer> sharing = new HashMap<>();
        List<String> names = new ArrayList<>();
        for (String a : rootActions) {
            String c = next.rootNodeName(a);
            names.add(c);
            if (c != null) {
                sharing.merge(c, 1, Integer::sum);
            }
        }
        Map<String, Double> policy = new HashMap<>();
        Map<String, double[]> qs = MODE == Mode.POLICY_AND_Q ? new HashMap<>() : null;
        Map<String, Long> nodeVisits = new HashMap<>();
        for (int i = 0; i < rootActions.size(); i++) {
            String c = names.get(i);
            if (c == null || !byName.containsKey(c)) {
                continue;
            }
            policy.put(rootActions.get(i), byName.get(c) / sharing.get(c));
            if (statsByName.containsKey(c)) {
                nodeVisits.put(rootActions.get(i), (long) statsByName.get(c)[0]);
            }
            if (qs != null && statsByName.containsKey(c)) {
                qs.put(rootActions.get(i), statsByName.get(c));
            }
        }
        if (policy.isEmpty()) {
            return null;
        }
        return new Inherited(policy, best.visits, qs, bestExact ? "key" : "names", nodeVisits);
    }

    /**
     * Measurement only: the previous search's visits (its root, the played arm, the node found) and, as root candidate
     * indices, the node's most visited action and its improved policy's top action. Identical candidates share a name,
     * so the index is the first of them.
     */
    public static String describe(Previous prev, Inherited in, ForgeSearchGame next) {
        IsMcts.Edge played = prev.tree().root.edges.get(prev.played());
        StringBuilder b = new StringBuilder("prevVisits:").append(prev.tree().root.visits)
            .append(" playedVisits:").append(played == null ? 0 : played.visits);
        if (in == null) {
            return b.append(" node:none").toString();
        }
        String top = null;
        String visited = null;
        for (String a : next.rootActions()) {
            Double p = in.policy().get(a);
            if (p != null && (top == null || p > in.policy().get(top))) {
                top = a;
            }
            Long n = in.nodeVisits().get(a);
            if (n != null && (visited == null || n > in.nodeVisits().get(visited))) {
                visited = a;
            }
        }
        return b.append(" node:").append(in.match()).append(" nodeVisits:").append(in.visits())
            .append(" mapped:").append(in.policy().size()).append('/').append(next.rootActions().size())
            .append(" piTop:").append(top == null ? "-" : next.rootCandidate(top))
            .append(" mostVisited:").append(visited == null ? "-" : next.rootCandidate(visited))
            .append(" mostVisitedN:").append(visited == null ? 0 : in.nodeVisits().get(visited)).toString();
    }

    /**
     * Measurement only (exact-state reuse, 2026-12-06): every root-seat node below the played arm (the nodes
     * {@link #inherit} looks among), compared with the next root's public state: the renumbered key message (L1 basic,
     * L2 objects, plus the request's type and context, counted as L3) by {@link magicdosa.agent.shadow.Fingerprint#diff},
     * and the candidates' canonical names (L3). Classes, each with the visits of the nodes in it, how many nodes, and as
     * root candidate indices the top of the merged improved policy and the most visited action:
     * {@code strict} no difference at all; {@code critical} only minor fields differ (the shadow check's "경미");
     * {@code l12} L1 and L2 equal, whatever L3. {@code diff} lists the differing paths (indices dropped) of the most
     * visited node that is not strict, {@code ms} the time of the comparison.
     */
    public static String exact(Previous prev, ForgeSearchGame next) {
        long t0 = System.nanoTime();
        IsMcts.Edge played = prev.tree().root.edges.get(prev.played());
        if (played == null) {
            return "exact=[no-arm]";
        }
        Deque<Map.Entry<String, IsMcts.Node>> queue = new ArrayDeque<>();
        boolean continued = false;
        for (Map.Entry<String, IsMcts.Node> e : played.next.entrySet()) {
            IsMcts.Node n = e.getValue();
            if (n.continuation && n.seat == prev.seat()) {
                continued = true;
                IsMcts.Edge done = n.edges.get(ForgeSearchGame.DONE);
                if (done != null) {
                    queue.addAll(done.next.entrySet());
                }
            }
        }
        if (!continued) {
            queue.addAll(played.next.entrySet());
        }
        com.google.protobuf.Message rootMsg = derivedFree(next.rootNodeMessage());
        String rootSig = next.rootNodeSignature();
        String[] classes = {"strict", "critical", "l12"};
        List<List<IsMcts.Node>> matched = new ArrayList<>();
        for (int i = 0; i < classes.length; i++) {
            matched.add(new ArrayList<>());
        }
        Set<IsMcts.Node> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        long all = 0;
        int nodes = 0;
        IsMcts.Node worst = null;
        List<String> worstDiff = null;
        while (!queue.isEmpty()) {
            Map.Entry<String, IsMcts.Node> q = queue.poll();
            IsMcts.Node n = q.getValue();
            if (!seen.add(n)) {
                continue;
            }
            if (!n.continuation && n.seat == prev.seat() && n.visits > 0) {
                String info = q.getKey().substring(q.getKey().indexOf('|') + 1);
                com.google.protobuf.Message m = derivedFree(prev.game().nodeMessage(info));
                if (m != null) {
                    all += n.visits;
                    nodes++;
                    List<magicdosa.agent.shadow.Fingerprint.Diff> d = magicdosa.agent.shadow.Fingerprint.diff(rootMsg, m);
                    boolean names = rootSig != null && rootSig.equals(prev.game().nodeSignature(info));
                    boolean l12 = true;
                    boolean critical = false;
                    List<String> paths = new ArrayList<>();
                    for (magicdosa.agent.shadow.Fingerprint.Diff x : d) {
                        if (x.level() != magicdosa.agent.shadow.Fingerprint.Level.L3) {
                            l12 = false;
                        }
                        critical |= x.critical();
                        String path = x.level() + (x.critical() ? "!" : "~") + x.path().replaceAll("\\[[^\\]]*\\]|#-?\\d+", "");
                        if (!paths.contains(path)) {
                            paths.add(path);
                        }
                    }
                    if (!names) {
                        paths.add("L3!candidates");
                    }
                    if (d.isEmpty() && names) {
                        matched.get(0).add(n);
                    }
                    if (!critical && names) {
                        matched.get(1).add(n);
                    }
                    if (l12) {
                        matched.get(2).add(n);
                    }
                    if (!(d.isEmpty() && names) && (worst == null || n.visits > worst.visits)) {
                        worst = n;
                        worstDiff = paths;
                    }
                }
            }
            for (IsMcts.Edge e : n.edges.values()) {
                queue.addAll(e.next.entrySet());
            }
        }
        StringBuilder b = new StringBuilder("exact=[all:").append(all).append('/').append(nodes);
        for (int i = 0; i < classes.length; i++) {
            b.append(' ').append(classes[i]).append(':').append(merged(matched.get(i), prev, next));
        }
        b.append(" diff:").append(worstDiff == null ? "-" : String.join(",", worstDiff.subList(0, Math.min(8, worstDiff.size()))));
        b.append(" ms:").append(String.format(java.util.Locale.ROOT, "%.2f", (System.nanoTime() - t0) / 1e6));
        b.append(" keyMs:").append(String.format(java.util.Locale.ROOT, "%.3f", prev.game().nodeMessageCount.get() == 0 ? 0.0
            : prev.game().nodeMessageNanos.get() / 1e6 / prev.game().nodeMessageCount.get()));
        return b.append(']').toString();
    }

    /**
     * Without agent-core's own inputs derived from the state (combat summary, available mana, derived inputs, candidate
     * outlooks): the real request carries them, a tree request does not (they are computed at the leaves only).
     */
    private static com.google.protobuf.Message derivedFree(com.google.protobuf.Message m) {
        if (!(m instanceof magicdosa.protocol.v1.DecisionRequest r)) {
            return m;
        }
        return r.toBuilder().clearCandidateOutlooks().setObservation(r.getObservation().toBuilder().clearCombatSummary()
            .clearAvailableMana().clearOpponentAvailableMana().clearDerivedInputs()).build();
    }

    /** visits/nodes/piTop/mostVisited of the merged nodes (logits and value of the most visited one, edges summed). */
    private static String merged(List<IsMcts.Node> nodes, Previous prev, ForgeSearchGame next) {
        if (nodes.isEmpty()) {
            return "0/0/-/-";
        }
        IsMcts.Node head = nodes.get(0);
        long visits = 0;
        Map<String, long[]> nByAct = new java.util.LinkedHashMap<>();
        Map<String, Double> rByAct = new HashMap<>();
        for (IsMcts.Node n : nodes) {
            visits += n.visits;
            if (n.visits > head.visits) {
                head = n;
            }
            for (IsMcts.Edge e : n.edges.values()) {
                nByAct.computeIfAbsent(e.action, k -> new long[1])[0] += e.visits;
                rByAct.merge(e.action, e.reward, Double::sum);
            }
        }
        Set<String> actions = new LinkedHashSet<>();
        if (head.logits != null) {
            actions.addAll(head.logits.keySet());
        }
        actions.addAll(nByAct.keySet());
        List<String> acts = new ArrayList<>(actions);
        int k = acts.size();
        long[] n = new long[k];
        double[] mean = new double[k];
        double[] lg = head.logits == null ? null : new double[k];
        for (int i = 0; i < k; i++) {
            long[] v = nByAct.get(acts.get(i));
            n[i] = v == null ? 0 : v[0];
            mean[i] = n[i] == 0 ? Double.NaN : rByAct.get(acts.get(i)) / n[i];
            if (lg != null) {
                Double x = head.logits.get(acts.get(i));
                lg[i] = x == null ? Double.NaN : x;
            }
        }
        SearchConfig.Gumbel g = prev.gumbel();
        double[] pi = GumbelMath.improvedPolicy(lg, n, mean, head.netValue, null, g.cVisit(), g.cScale(), g.normalize(),
            g.qFloor());
        String top = null;
        String most = null;
        double best = -1;
        long mostN = -1;
        for (int i = 0; i < k; i++) {
            if (pi[i] > best) {
                best = pi[i];
                top = acts.get(i);
            }
            if (n[i] > mostN) {
                mostN = n[i];
                most = acts.get(i);
            }
        }
        return visits + "/" + nodes.size() + "/" + rootIndex(top, next) + "/" + rootIndex(most, next);
    }

    /** The root candidate index whose canonical name is {@code name} ("done" -> -1 as the answer prints it); "?" if none. */
    private static String rootIndex(String name, ForgeSearchGame next) {
        for (String a : next.rootActions()) {
            if (name != null && name.equals(next.rootNodeName(a))) {
                return String.valueOf(next.rootCandidate(a));
            }
        }
        return "?";
    }

    /**
     * The network's root policy {@code p} (by root action index) with the inherited improved policy over the actions it
     * names: those actions keep the network's total mass on them, shared in the improved policy's proportions; the
     * others keep the network's own. A total of 0 on either side leaves {@code p}.
     */
    static float[] blend(float[] p, List<String> rootActions, Map<String, Double> inherited) {
        double mass = 0;
        double total = 0;
        for (int i = 0; i < p.length; i++) {
            Double x = inherited.get(rootActions.get(i));
            if (x != null) {
                mass += p[i];
                total += x;
            }
        }
        if (!(mass > 0) || !(total > 0)) {
            return p;
        }
        float[] out = p.clone();
        for (int i = 0; i < p.length; i++) {
            Double x = inherited.get(rootActions.get(i));
            if (x != null) {
                out[i] = (float) (mass * x / total);
            }
        }
        return out;
    }
}
