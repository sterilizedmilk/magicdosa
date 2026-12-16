package magicdosa.agent.search;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Prototype (2026-12-17, default off; {@code magicdosa.search.subChoiceQ}): the value of a root action that is completed
 * by further choices of the same seat (what to sacrifice, the target, the mode). The visit-weighted mean counts the
 * choices the seat would not make. This one is the value of the choice the search would answer with, cross-fitted: the
 * simulations are split in two halves, each half names the choice (prior + sigma(q_tilde), the answer's own rule) and the
 * other half values it, and the two are averaged. The values a choice was picked for are never the ones it is valued by,
 * so a lucky choice does not inflate the result (a plain maximum over few samples does). A choice seen once can't be
 * split and is not named; with none left the plain mean stands. Not recorded in SearchRun.
 */
final class SubChoice {
    static volatile boolean ON = Boolean.getBoolean("magicdosa.search.subChoiceQ");

    private SubChoice() {}

    /** One backed-up simulation below a root action: the choices that complete it, and the root seat's value. */
    record Sim(List<IsMcts.Node> nodes, List<IsMcts.Edge> edges, double value) {
    }

    static double q(IsMcts.Edge e, SearchConfig.Gumbel gm, double floorScale) {
        return !ON || e.sims == null || e.sims.isEmpty() ? e.reward / e.visits : value(e.sims, 0, gm, floorScale);
    }

    static double mean(List<Sim> sims) {
        double s = 0;
        for (Sim x : sims) {
            s += x.value;
        }
        return s / sims.size();
    }

    static double value(List<Sim> sims, int depth, SearchConfig.Gumbel gm, double floorScale) {
        Map<IsMcts.Node, List<Sim>> byNode = new LinkedHashMap<>();
        for (Sim x : sims) {
            if (x.nodes.size() > depth) {
                byNode.computeIfAbsent(x.nodes.get(depth), k -> new ArrayList<>()).add(x);
            }
        }
        double sum = 0;
        int n = 0;
        for (Map.Entry<IsMcts.Node, List<Sim>> e : byNode.entrySet()) {
            double v = atNode(e.getKey(), e.getValue(), depth, gm, floorScale);
            if (!Double.isNaN(v)) {
                sum += v * e.getValue().size();
                n += e.getValue().size();
            }
        }
        return n == 0 ? mean(sims) : sum / n; // the walk that added a node made its choice outside the tree: left out
    }

    private static double atNode(IsMcts.Node node, List<Sim> sims, int depth, SearchConfig.Gumbel gm, double floorScale) {
        Map<String, List<List<Sim>>> halves = new LinkedHashMap<>();
        for (Sim x : sims) {
            List<List<Sim>> h = halves.computeIfAbsent(x.edges.get(depth).action,
                k -> List.of(new ArrayList<>(), new ArrayList<>()));
            h.get(h.get(0).size() > h.get(1).size() ? 1 : 0).add(x);
        }
        if (halves.size() == 1) {
            return value(sims, depth + 1, gm, floorScale);
        }
        halves.values().removeIf(h -> h.get(1).isEmpty());
        if (halves.isEmpty()) {
            return Double.NaN;
        }
        List<String> actions = new ArrayList<>(halves.keySet());
        double out = 0;
        for (int half = 0; half < 2; half++) {
            long[] n = new long[actions.size()];
            double[] q = new double[n.length];
            for (int i = 0; i < n.length; i++) {
                List<List<Sim>> h = halves.get(actions.get(i));
                n[i] = h.get(0).size() + h.get(1).size();
                q[i] = mean(h.get(half));
            }
            double[] lg = IsMcts.logitsOf(node, actions);
            double[] s = GumbelMath.sigmas(lg, n, q, node.netValue, null, gm.cVisit(), gm.cScale(), gm.normalize(),
                gm.qFloor() * floorScale);
            int best = 0;
            double top = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < n.length; i++) {
                double x = s[i] + (lg == null || Double.isNaN(lg[i]) ? 0 : lg[i]);
                if (x > top) {
                    top = x;
                    best = i;
                }
            }
            out += value(halves.get(actions.get(best)).get(1 - half), depth + 1, gm, floorScale) / 2;
        }
        return out;
    }
}
