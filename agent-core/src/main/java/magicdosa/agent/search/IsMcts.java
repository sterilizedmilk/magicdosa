package magicdosa.agent.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Single-tree information-set MCTS (3단계 기획 쟁점 1, 11-15 decision: SO-ISMCTS with a new sample every simulation;
 * the root seat's nodes are its information sets, the other seat's nodes are the other seat's information sets).
 *
 * <ul>
 *   <li>Candidates are every legal action the engine gives; the prior is uniform unless the Gumbel search's policy
 *       prior is on ({@link SearchConfig.Gumbel#policyPrior()}: the leaf network's policy head).</li>
 *   <li>Selection is UCB1 with availability counts (an action available in only some determinizations is judged by
 *       how often it was available, not by its parent's visits).</li>
 *   <li>A simulation that reaches a node the tree does not have adds it and continues with the rollout policy
 *       ({@link SearchGame.Chooser#ROLLOUT}); at most one node per simulation.</li>
 *   <li>Progressive widening for nodes with many actions ({@link SearchConfig#wideningMin()}).</li>
 *   <li>The budget is a number of simulations; nothing reads a clock. With the same game state, seed and settings the
 *       result is the same (single thread, all randomness from the seed).</li>
 * </ul>
 * One instance searches one decision; not thread-safe.
 */
public final class IsMcts {
    /**
     * Common deals (protocol 48, 2026-12-13 user decision "기본값으로 가자", docs/search.md): within a Gumbel halving round
     * the i-th simulation of every arm draws its deal (and the copy's own random numbers) from one seed, so the arms are
     * compared on the same hidden cards (common random numbers). On by default; {@code -Dmagicdosa.search.commonDeals=false}
     * restores independent deals. No effect with UCB1. Recorded in SearchRun.common_deals.
     */
    public static volatile boolean COMMON_DEALS = Boolean.parseBoolean(System.getProperty("magicdosa.search.commonDeals", "true"));

    /**
     * Depth study 2026-12-15, measurement only, every switch off in production. {@link #LEVEL_TRACE} receives each
     * backed-up simulation's tree levels. The others are counterfactual walks: {@link #THROUGH_PASS} > 0 walks on through
     * a new priority node whose prior on pass is at least this (or that offers one action) instead of ending the walk
     * there; {@link #THROUGH_SUB} does the same, by the highest prior, at a new node that only completes a play (targets,
     * options, cards, trigger order, later steps). Every action stays in the node and later visits select as always.
     */
    public static volatile java.util.function.Consumer<LevelTrace> LEVEL_TRACE;
    public static volatile boolean LEVELS;
    public static volatile double THROUGH_PASS;
    public static volatile boolean THROUGH_SUB;
    public static volatile int K_PROBE;
    public static volatile double BUDGET_PROBE = 1;
    private static final int THROUGH_MAX = 30;

    /** One tree level: prior masses over the offered actions (NaN unknown), the pick, and whether it was walked through. */
    public record TraceLevel(SearchGame.Level at, int seat, boolean continuation, int offered, double passPrior,
            double topPrior, String picked, boolean pickedPass, boolean through, long visits) {
    }

    /**
     * One simulation: the root action's index and the halving round it ran in, the network's value of the root, the levels
     * from the root on, and the node it would expand next (null: the horizon or game over).
     */
    public record LevelTrace(int rootSeat, int arm, int round, double rootNet, List<TraceLevel> levels, TraceLevel exit, double value) {
    }

    private final SearchConfig config;
    /** Playout cap randomization (self-play only; null: every decision gets the full budget). */
    private final BudgetRandomization randomization;

    /** The JVM's budget randomization setting ({@link BudgetRandomization#SETTING}, off by default). */
    public IsMcts(SearchConfig config) {
        this(config, BudgetRandomization.SETTING);
    }

    public IsMcts(SearchConfig config, BudgetRandomization randomization) {
        this.config = config;
        this.randomization = randomization;
    }

    /** Statistics of one action at a node. */
    static final class Edge {
        final String action;
        final long rank;              // per-node random order for widening (uniform prior)
        long visits;
        long available;
        double reward;                // summed, from the point of view of the node's deciding seat
        final Map<String, Node> next = new HashMap<>();

        Edge(String action, long rank) {
            this.action = action;
            this.rank = rank;
        }
    }

    /** An information set of the deciding seat. */
    static final class Node {
        final int seat;
        final boolean continuation;
        long visits;
        /** Gumbel: the network's value of this node for its seat (the leaf value of the walk that added it); NaN. */
        double netValue = Double.NaN;
        /** Gumbel with the policy prior: the prior logit (log of the policy head's softmax) by action; null until known. */
        Map<String, Double> logits;
        final Map<String, Edge> edges = new LinkedHashMap<>();

        Node(int seat) {
            this(seat, false);
        }

        Node(int seat, boolean continuation) {
            this.seat = seat;
            this.continuation = continuation;
        }
    }

    /** Thrown inside a simulation whose root decision is not the searched one (its candidates differ). */
    private static final class RootMismatch extends RuntimeException {
        RootMismatch(String why) {
            super(why, null, false, false);
        }
    }

    /** A finished search's tree, kept for {@link TreeReuse}. */
    public static final class Tree {
        final Node root;
        final List<String> rootActions;

        Tree(Node root, List<String> rootActions) {
            this.root = root;
            this.rootActions = rootActions;
        }
    }

    private Tree last;
    /** The running search's {@link SearchGame#valueScale()}: the Gumbel floors are multiplied by it (match value). */
    private double valueScale = 1;

    /** The tree of the last search of this instance. */
    public Tree lastTree() {
        return last;
    }

    public SearchResult search(SearchGame game, long seed) {
        return search(game, seed, null);
    }

    /**
     * {@code inherited}: the root built from the previous search's subtree ({@link TreeReuse#inherit}), its edges named by
     * {@code game.rootActions()}; null for a fresh tree. Inherited visits count toward the budget: the search plays
     * budget - inherited root visits new simulations, at least one per root action.
     */
    public SearchResult search(SearchGame game, long seed, TreeReuse.Inherited inherited) {
        return search(game, seed, inherited, false);
    }

    /**
     * {@code forceFull}: the full budget whatever the budget randomization draws (a confirmed kill is on the table at
     * this decision, 2026-11-30 directive "처리량" item 3).
     */
    public SearchResult search(SearchGame game, long seed, TreeReuse.Inherited inherited, boolean forceFull) {
        return search(game, seed, inherited, forceFull, null, 1.0);
    }

    /**
     * Gumbel with subtree carry-over ({@link SubtreeCarry}): {@code carried} non-null starts the root from the previous
     * tree's subtree; its visits count toward the budget, the search runs max(0, budget - carried) fresh simulations
     * (none when the subtree covers the budget) and sequential halving enters the best k candidates by g + logits +
     * sigma(q_tilde) of the carried statistics. An entrant the subtree never visited gets one fresh simulation first,
     * beyond that budget if need be, and only visited candidates answer ({@link Halving#warmup}). {@code budgetMultiplier} scales the budget (a search starting afresh
     * while carry-over is on, {@link SubtreeCarry#FIRST_MULTIPLIER}; 1 otherwise). Ignored with UCB1.
     */
    public SearchResult search(SearchGame game, long seed, TreeReuse.Inherited inherited, boolean forceFull,
                               SubtreeCarry.Carried carried, double budgetMultiplier) {
        List<String> rootActions = List.copyOf(game.rootActions());
        int n = rootActions.size();
        valueScale = game.valueScale();
        if (!(valueScale > 0 && valueScale <= 1)) {
            throw new IllegalStateException("value scale " + valueScale + " outside (0, 1]");
        }
        SearchResult.Builder out = new SearchResult.Builder(config, seed, n);
        out.valueScale(valueScale);
        if (n == 0) {
            throw new IllegalArgumentException("no root candidates");
        }
        SplittableRandom rng = new SplittableRandom(seed);
        Node root = new Node(game.rootSeat());
        for (String a : rootActions) {
            root.edges.put(a, new Edge(a, rng.nextLong()));
        }
        long[] nodes = {1};
        // identical root candidates are one arm (SearchGame.rootArms): the budget and the halving count arms
        java.util.Map<String, String> arms = game.rootArms();
        List<String> representatives = new ArrayList<>();
        for (String a : rootActions) {
            if (!arms.containsKey(a)) {
                representatives.add(a);
            }
        }
        long fullBudget = Math.round(config.budgetFor(representatives.size()) * BUDGET_PROBE);
        if (config.gumbel() != null && budgetMultiplier != 1.0) {
            fullBudget = Math.max(1, Math.round(fullBudget * budgetMultiplier));
        }
        long budget = randomization == null ? fullBudget
            : randomization.budget(fullBudget, representatives.size(), config.gumbel(), seed, forceFull);
        out.budget = budget;
        out.fullBudget = fullBudget;
        out.randomization = randomization;
        long simulations = budget;
        SearchConfig.Gumbel gumbel = config.gumbel();
        if (gumbel != null) {
            // tree reuse would hand the root's sequential halving visits it did not schedule: Gumbel starts fresh, or
            // from a carried subtree whose statistics the halving's entry and scores read (SubtreeCarry)
            inherited = null;
            if (carried != null) {
                root = carried.root(root, arms);
                out.inheritedVisits = root.visits;
                out.inheritedNodes = carried.nodes();
                out.carried = true;
                simulations = Math.max(0, budget - root.visits);
            }
        } else {
            carried = null;
        }
        if (inherited != null) {
            root = inherited.root(root);
            out.inheritedVisits = root.visits;
            out.inheritedNodes = inherited.nodes();
            simulations = Math.max(budget - root.visits, n);
        }
        // measurement only: -Dmagicdosa.search.armTrace prints each root arm's simulation values after the search
        java.util.Map<String, double[]> armTrace = ARM_TRACE ? new java.util.LinkedHashMap<>() : null;
        Map<String, Double> rootLogits = gumbel != null && gumbel.policyPrior()
            ? rootLogits(game, rootActions, arms, gumbel.priorMix()) : null;
        root.logits = rootLogits;
        Halving halving = gumbel == null ? null
            : new Halving(representatives, gumbel, carried == null ? budget : simulations, seed, game.rootValue(),
                rootLogits, carried == null ? null : root, valueScale);
        if (halving != null && carried != null) {
            simulations = halving.budget; // the carried entrants' warm-up simulations on top
        }
        boolean commonDeals = halving != null && COMMON_DEALS;
        out.commonDeals = commonDeals;
        Map<String, Integer> dealIndex = new HashMap<>();
        int dealRound = -1;
        for (long it = 0; it < simulations; it++) {
            SearchProgress.beat(); // the previous simulation ended (or the search started): the safeguard's heartbeat
            String forced = null;
            if (halving != null) {
                forced = halving.next(root);
                if (forced == null) {
                    break; // the schedule is spent (never more than the budget)
                }
            }
            SplittableRandom simRng = rng.split();
            out.iterations++;
            SplittableRandom dealRng = simRng.split(); // independent deals: the same split as before common deals
            if (commonDeals) {
                int round = halving.round - 1;
                if (round != dealRound) {
                    dealIndex.clear();
                    dealRound = round;
                }
                int indexInRound = dealIndex.merge(forced, 1, Integer::sum) - 1;
                dealRng = new SplittableRandom(seed ^ 0x436F6D6D6F6EL ^ ((long) round * 0x9E3779B97F4A7C15L)
                    ^ ((long) indexInRound * 0xBF58476D1CE4E5B9L));
            }
            SearchGame.Simulation sim;
            try {
                sim = game.determinize(dealRng);
            } catch (RuntimeException e) {
                out.failure("determinize: " + e);
                continue;
            }
            if (sim == null) {
                out.noDeterminization++;
                continue;
            }
            Walk walk = new Walk(root, rootActions, simRng, nodes, forced);
            walk.rootArms = arms;
            double v;
            try {
                v = sim.play(walk);
            } catch (RootMismatch e) {
                out.rootMismatch(e.getMessage());
                continue;
            } catch (RuntimeException e) {
                out.failure("simulation: " + e);
                continue;
            }
            if (Double.isNaN(v) || v < 0 || v > 1) {
                out.failure("value out of range: " + v);
                continue;
            }
            if (walk.mismatch != null) {
                out.rootMismatch(walk.mismatch);
                continue;
            }
            if (walk.path.isEmpty()) {
                out.rootMismatch("the simulation never asked the root decision");
                continue;
            }
            out.determinizations++;
            out.depth(walk.path.size());
            if (armTrace != null) {
                armTrace.computeIfAbsent(walk.path.get(0).action, a -> new double[3]);
                double[] st = armTrace.get(walk.path.get(0).action);
                st[0]++;
                st[1] += v;
                st[2] += v * v;
            }
            String rootAction = walk.path.get(0).action;
            out.deal(arms.getOrDefault(rootAction, rootAction), v); // recording only (docs/value-shape.md)
            if (walk.created != null && game.leafIsNetwork()) {
                walk.created.netValue = walk.created.seat == root.seat ? v : 1 - v; // the network's value of that node
            }
            java.util.function.Consumer<SimTrace> simTrace = SIM_TRACE;
            if (simTrace != null) {
                List<String> acts = new ArrayList<>();
                for (Edge e : walk.path) {
                    acts.add(e.action);
                }
                simTrace.accept(new SimTrace(root, List.copyOf(walk.traceKeys), acts, List.copyOf(walk.traceOffered), v, walk.added));
            }
            var levelTrace = LEVEL_TRACE;
            if (levelTrace != null) {
                levelTrace.accept(new LevelTrace(root.seat, rootActions.indexOf(rootAction),
                    halving == null ? 0 : halving.round, game.rootValue(), List.copyOf(walk.levels),
                    walk.exit == null ? null : walk.level(walk.created, walk.exit, -1, false), v));
            }
            for (int i = 0; i < walk.path.size(); i++) {
                Node at = walk.pathNodes.get(i);
                Edge e = walk.path.get(i);
                at.visits++;
                e.visits++;
                e.reward += at.seat == root.seat ? v : 1 - v;
            }
        }
        if (armTrace != null) {
            // measurement only (docs/search-lazy-hand.md): per root arm, the simulations, mean and SD of their values
            StringBuilder b = new StringBuilder("arm trace:");
            armTrace.forEach((a, st) -> b.append(String.format(" | %s n=%d mean=%.4f sd=%.4f", abbreviate(a).replace('|', '/'), (long) st[0],
                st[1] / st[0], Math.sqrt(Math.max(0, st[2] / st[0] - (st[1] / st[0]) * (st[1] / st[0]))))));
            System.out.println(b);
        }
        long[] visits = new long[n];
        double reward = 0;
        for (int i = 0; i < n; i++) {
            Edge e = root.edges.get(rootActions.get(i));
            visits[i] = e.visits;
            reward += e.reward;
        }
        for (int i = 0; i < n; i++) {
            String repr = arms.get(rootActions.get(i));
            if (repr != null) {
                visits[i] = root.edges.get(repr).visits; // a member reports its arm's statistics
            }
        }
        out.nodes = nodes[0];
        out.rootArms = arms;
        last = new Tree(root, rootActions);
        if (halving != null) {
            out.gumbelK = halving.k;
            return out.build(visits, root.visits == 0 ? Double.NaN : reward / root.visits,
                withArms(gumbelSteps(root, halving, new SplittableRandom(seed ^ 0x5DEECE66DL)), arms));
        }
        // ties the visits and the mean values leave are drawn from the seed (its own stream: the simulations' draws
        // above do not depend on it)
        return out.build(visits, root.visits == 0 ? Double.NaN : reward / root.visits,
            withArms(steps(root, new SplittableRandom(seed ^ 0x5DEECE66DL),
                SAMPLE_TURNS > 0 && game.rootTurn() > 0 && game.rootTurn() <= SAMPLE_TURNS
                    ? new SplittableRandom(seed ^ 0x9E3779B97F4A7C15L) : null), arms));
    }

    /** log p, with p = 0 (a float softmax underflow) kept finite. */
    static double logOf(float p) {
        return Math.log(Math.max(p, Float.MIN_NORMAL));
    }

    /**
     * The root's prior logits with the policy prior: log of the network's softmax over the root's first step, an arm
     * (identical candidates, {@link SearchGame#rootArms()}) getting the log-sum-exp of its members' logits (the arm is
     * one move offered several times, so its prior is the members' summed probability); every member is recorded with its
     * arm's logit. Refused when the game has no network policy for the root.
     */
    static Map<String, Double> rootLogits(SearchGame game, List<String> rootActions, Map<String, String> arms) {
        return rootLogits(game, rootActions, arms, 0);
    }

    /**
     * {@link #rootLogits(SearchGame, List, Map)} with a uniform share {@code mix} (2026-12-05 user decision "탐색 보장",
     * {@link SearchConfig.Gumbel#priorMix()}): each arm's prior becomes (1 - mix) x its policy mass (renormalized over
     * the arms) + mix / arms, the log of it its logit. A mix rather than a minimum probability per candidate: one line,
     * the result is a distribution without renormalizing, and with noise off the order of the arms (top-k at the root)
     * is unchanged, so 0 and a mix differ only in how far apart the logits are. Every member of an arm keeps the arm's
     * logit.
     */
    static Map<String, Double> rootLogits(SearchGame game, List<String> rootActions, Map<String, String> arms,
                                          double mix) {
        float[] p = game.rootPriors();
        if (p == null || p.length != rootActions.size()) {
            throw new IllegalStateException("magicdosa.search.prior=policy: no network policy for the root decision"
                + (p == null ? " (no leaf model loaded?)" : " (" + p.length + " priors for " + rootActions.size() + " actions)"));
        }
        Map<String, List<Double>> byArm = new LinkedHashMap<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < p.length; i++) {
            String a = rootActions.get(i);
            if (seen.add(a)) { // a key offered twice is one action
                byArm.computeIfAbsent(arms.getOrDefault(a, a), x -> new ArrayList<>()).add(logOf(p[i]));
            }
        }
        Map<String, Double> out = new HashMap<>();
        for (Map.Entry<String, List<Double>> e : byArm.entrySet()) {
            double top = Double.NEGATIVE_INFINITY;
            for (double x : e.getValue()) {
                top = Math.max(top, x);
            }
            double sum = 0;
            for (double x : e.getValue()) {
                sum += Math.exp(x - top);
            }
            out.put(e.getKey(), top + Math.log(sum));
        }
        if (mix > 0) {
            double top = Double.NEGATIVE_INFINITY;
            for (double x : out.values()) {
                top = Math.max(top, x);
            }
            double total = 0;
            for (double x : out.values()) {
                total += Math.exp(x - top);
            }
            int k = out.size();
            for (Map.Entry<String, Double> e : out.entrySet()) {
                e.setValue(Math.log((1 - mix) * Math.exp(e.getValue() - top) / total + mix / k));
            }
        }
        for (String a : rootActions) {
            out.put(a, out.get(arms.getOrDefault(a, a)));
        }
        return out;
    }

    /**
     * Adds the network's policy over {@code actions} to a node's logits. A node keeps the logits it has: a later
     * evaluation (another determinization offering an action the first did not) only adds the new actions, shifted by the
     * mean difference over the actions both know so the two softmaxes share a scale.
     */
    static void mergeLogits(Node node, List<String> actions, float[] priors) {
        Map<String, Double> fresh = new LinkedHashMap<>();
        for (int i = 0; i < actions.size() && i < priors.length; i++) {
            fresh.putIfAbsent(actions.get(i), logOf(priors[i]));
        }
        if (node.logits == null) {
            node.logits = new HashMap<>(fresh);
            return;
        }
        double diff = 0;
        int shared = 0;
        for (Map.Entry<String, Double> e : fresh.entrySet()) {
            Double old = node.logits.get(e.getKey());
            if (old != null) {
                diff += old - e.getValue();
                shared++;
            }
        }
        double shift = shared == 0 ? 0 : diff / shared;
        for (Map.Entry<String, Double> e : fresh.entrySet()) {
            node.logits.putIfAbsent(e.getKey(), e.getValue() + shift);
        }
    }

    /** A node's logits for {@code actions} (NaN where unknown); null without any. */
    static double[] logitsOf(Node node, List<String> actions) {
        if (node.logits == null) {
            return null;
        }
        double[] out = new double[actions.size()];
        for (int i = 0; i < out.length; i++) {
            Double x = node.logits.get(actions.get(i));
            out[i] = x == null ? Double.NaN : x;
        }
        return out;
    }

    /**
     * The answer among visited actions (2026-11-25 planning decision): the most visits; equal visits, the higher mean
     * value; equal means too, a pick drawn from {@code rng} (the search's seed: the same seed gives the same pick, and no
     * candidate, such as pass at candidate 0, is favoured by its position). Null when nothing was visited.
     */
    static SearchResult.Choice choose(long[] visits, double[] mean, java.util.SplittableRandom rng) {
        long most = 0;
        for (long v : visits) {
            most = Math.max(most, v);
        }
        if (most == 0) {
            return null;
        }
        List<Integer> leaders = new ArrayList<>();
        for (int i = 0; i < visits.length; i++) {
            if (visits[i] == most) {
                leaders.add(i);
            }
        }
        if (leaders.size() == 1) {
            return new SearchResult.Choice(leaders.get(0), SearchResult.Tie.NONE);
        }
        double best = Double.NEGATIVE_INFINITY;
        for (int i : leaders) {
            best = Math.max(best, mean[i]);
        }
        List<Integer> top = new ArrayList<>();
        for (int i : leaders) {
            if (mean[i] == best) {
                top.add(i);
            }
        }
        if (top.size() == 1) {
            return new SearchResult.Choice(top.get(0), SearchResult.Tie.MEAN_VALUE);
        }
        return new SearchResult.Choice(top.get(rng.nextInt(top.size())), SearchResult.Tie.SEED);
    }

    /**
     * The root decision's steps as the search answers them: at each step the action {@link #choose} picks, then the
     * most visited continuation node under it, until "done" or no further step was searched.
     */
    /**
     * Data runs only (2026-11-26 user decision, off by default and in gates): up to this game turn the root's played
     * action is drawn in proportion to its visits from the search's seed (deterministic, no clock), so self-play
     * visits more lines; the visit ratios, the policy target, are unchanged. {@code -Dmagicdosa.search.sampleTurns=N}.
     */
    static final int SAMPLE_TURNS = Integer.getInteger("magicdosa.search.sampleTurns", 0);

    private static List<SearchResult.Step> steps(Node root, SplittableRandom tieRng, SplittableRandom sampleRng) {
        List<SearchResult.Step> out = new ArrayList<>();
        Node node = root;
        while (node != null && node.visits > 0) {
            List<String> actions = new ArrayList<>();
            long[] v = new long[node.edges.size()];
            double[] mean = new double[node.edges.size()];
            int i = 0;
            for (Edge e : node.edges.values()) {
                actions.add(e.action);
                v[i] = e.visits;
                mean[i] = e.visits == 0 ? 0 : e.reward / e.visits;
                i++;
            }
            SearchResult.Choice c = choose(v, mean, tieRng);
            if (c == null) {
                break;
            }
            if (sampleRng != null && node == root) {
                c = sampled(v, sampleRng, c);
            }
            int best = c.index();
            out.add(new SearchResult.Step(actions, v, mean, best, c.tie()));
            Edge chosen = node.edges.get(actions.get(best));
            Node next = null;
            for (Node n : chosen.next.values()) {
                if (n.continuation && n.seat == root.seat && (next == null || n.visits > next.visits)) {
                    next = n;
                }
            }
            node = next;
        }
        return out;
    }

    /**
     * Gumbel sequential halving at the root (2026-11-28 directive; Danihelka et al. 2022). The k = min(maxK, actions)
     * candidates with the highest g + logits enter (g: Gumbel(0, 1) noise from the seed when {@code noise}, else 0;
     * logits all 0, a uniform prior; ties by a per-action rank from the seed). ceil(log2 k) rounds: each gives every
     * remaining candidate budget / (rounds * remaining) simulations (at least one), the last round what is left, then
     * keeps the better half by g + logits + sigma(q_tilde). Every started simulation counts, so the total never exceeds
     * the budget. The answer is the best remaining candidate by the same score.
     */
    static final class Halving {
        final List<String> actions;
        final SearchConfig.Gumbel gumbel;
        final long budget;
        final int k;
        final int rounds;
        final java.util.Map<String, Double> g = new java.util.HashMap<>();
        final java.util.Map<String, Double> rank = new java.util.HashMap<>();
        List<String> remaining;
        int round;
        long spent;
        /** This round's simulations still to start, as a queue of actions. */
        final java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        /**
         * A carried root's entrants without a visit, one fresh simulation each before the first round (2026-12-13): the
         * score completes an unvisited arm by v_mix, which can beat every visited arm's Q, so an entrant the carried
         * subtree never tried could otherwise be the answer on no simulation of its own (a declared attack of 33
         * visits lost to "no attack" at 0, humanlike-1213). The budget grows to hold them.
         */
        final java.util.ArrayDeque<String> warmup = new java.util.ArrayDeque<>();
        final boolean carried;

        /** The network's value of the root (NaN without a network: the visit-weighted mean stands in). */
        final double rootValue;
        /** The root's prior logits by action with the policy prior; null: uniform (all 0). */
        final java.util.Map<String, Double> logits;

        Halving(List<String> actions, SearchConfig.Gumbel gumbel, long budget, long seed, double rootValue,
                java.util.Map<String, Double> logits) {
            this(actions, gumbel, budget, seed, rootValue, logits, null);
        }

        /** {@code carried}: a root with carried statistics; the k entrants are the best by the full score then. */
        /** The search's {@link SearchGame#valueScale()}: the root floor is multiplied by it (match value). */
        final double floorScale;

        Halving(List<String> actions, SearchConfig.Gumbel gumbel, long budget, long seed, double rootValue,
                java.util.Map<String, Double> logits, Node carried) {
            this(actions, gumbel, budget, seed, rootValue, logits, carried, 1);
        }

        /** {@code floorScale}: {@link SearchGame#valueScale()}, by which the root's floor is multiplied. */
        Halving(List<String> actions, SearchConfig.Gumbel gumbel, long budget, long seed, double rootValue,
                java.util.Map<String, Double> logits, Node carried, double floorScale) {
            this.floorScale = floorScale;
            this.rootValue = rootValue;
            this.logits = logits;
            this.actions = actions;
            this.gumbel = gumbel;
            this.carried = carried != null;
            SplittableRandom r = new SplittableRandom(seed ^ 0x47756D62656CL);
            for (String a : actions) {
                double u = r.nextDouble();
                g.put(a, gumbel.noise() ? -Math.log(-Math.log(Math.max(u, Double.MIN_VALUE))) : 0.0);
                rank.put(a, r.nextDouble());
            }
            this.k = Math.min(K_PROBE > 0 ? K_PROBE : gumbel.maxK(), actions.size());
            this.rounds = k <= 1 ? 1 : 32 - Integer.numberOfLeadingZeros(k - 1); // ceil(log2 k)
            List<String> byPrior = new ArrayList<>(actions);
            if (carried == null) {
                byPrior.sort(order(a -> logits == null ? g.get(a) : g.get(a) + logits.get(a))); // uniform: logits are 0
            } else {
                java.util.Map<String, Double> s = sigmas(carried);
                byPrior.sort(order(a -> (logits == null ? g.get(a) : g.get(a) + logits.get(a)) + s.get(a)));
            }
            this.remaining = new ArrayList<>(byPrior.subList(0, k));
            if (carried != null) {
                for (String a : remaining) {
                    if (carried.edges.get(a).visits == 0) {
                        warmup.add(a);
                    }
                }
            }
            this.budget = Math.max(budget, warmup.size());
        }

        /** Descending by score, ties by the seeded rank (never by candidate order). */
        java.util.Comparator<String> order(java.util.function.ToDoubleFunction<String> score) {
            return java.util.Comparator.<String>comparingDouble(a -> -score.applyAsDouble(a))
                .thenComparingDouble(a -> rank.get(a));
        }

        /** g + logits + sigma(q_tilde) of a root action (q_hat over all the root's children, v_mix completing). */
        double score(Node root, String a) {
            return logits == null ? g.get(a) + sigmas(root).get(a) : g.get(a) + logits.get(a) + sigmas(root).get(a);
        }

        /** sigma(q_tilde) of every root action, from the visits now (GumbelMath, the targets.py formula). */
        java.util.Map<String, Double> sigmas(Node root) {
            List<Edge> edges = new ArrayList<>(root.edges.values());
            long[] n = new long[edges.size()];
            double[] q = new double[edges.size()];
            for (int i = 0; i < n.length; i++) {
                n[i] = edges.get(i).visits;
                q[i] = n[i] == 0 ? Double.NaN : edges.get(i).reward / n[i];
            }
            double[] lg = null;
            if (logits != null) {
                lg = new double[n.length];
                for (int i = 0; i < n.length; i++) {
                    Double x = logits.get(edges.get(i).action);
                    lg[i] = x == null ? Double.NaN : x;
                }
            }
            double[] s = GumbelMath.sigmas(lg, n, q, rootValue, null, gumbel.cVisit(), gumbel.cScale(), gumbel.normalize(),
                gumbel.qFloor() * floorScale);
            java.util.Map<String, Double> out = new java.util.HashMap<>();
            for (int i = 0; i < n.length; i++) {
                out.put(edges.get(i).action, s[i]);
            }
            return out;
        }

        /** The root action of the next simulation; null when the budget is spent. */
        String next(Node root) {
            if (spent >= budget) {
                return null;
            }
            if (!warmup.isEmpty()) {
                spent++;
                return warmup.poll();
            }
            while (queue.isEmpty()) {
                if (round > 0) {
                    if (remaining.size() <= 1 && round >= rounds) {
                        // a single candidate left with budget over (floors): it takes the rest
                        if (remaining.isEmpty()) {
                            return null;
                        }
                    } else if (remaining.size() > 1) {
                        List<String> sorted = new ArrayList<>(remaining);
                        sorted.sort(order(a -> score(root, a)));
                        remaining = new ArrayList<>(sorted.subList(0, (remaining.size() + 1) / 2));
                    }
                }
                long left = budget - spent;
                int m = remaining.size();
                boolean last = round >= rounds - 1 || m <= 1;
                List<String> sorted = new ArrayList<>(remaining);
                sorted.sort(order(a -> score(root, a)));
                if (last) {
                    long each = left / m;
                    long extra = left % m;
                    for (String a : sorted) {
                        for (long i = 0; i < each + (extra > 0 ? 1 : 0); i++) {
                            queue.add(a);
                        }
                        extra--;
                    }
                } else {
                    long each = Math.max(1, budget / ((long) rounds * m));
                    each = Math.min(each, left / m);
                    if (each == 0) {
                        for (int i = 0; i < left; i++) {
                            queue.add(sorted.get(i % m));
                        }
                    } else {
                        for (String a : sorted) {
                            for (long i = 0; i < each; i++) {
                                queue.add(a);
                            }
                        }
                    }
                }
                round++;
                if (queue.isEmpty()) {
                    return null;
                }
            }
            spent++;
            return queue.poll();
        }

        /**
         * The answer: the best remaining candidate by g + logits + sigma(q_hat), ties by the seeded rank. On a carried
         * root only visited candidates answer while any is (a warm-up simulation may fail).
         */
        String best(Node root) {
            List<String> sorted = answering(root);
            sorted.sort(order(a -> score(root, a)));
            return sorted.get(0);
        }

        /** The remaining candidates that may answer (see {@link #best}). */
        private List<String> answering(Node root) {
            List<String> out = new ArrayList<>(remaining);
            if (carried) {
                List<String> visited = new ArrayList<>();
                for (String a : remaining) {
                    if (root.edges.get(a).visits > 0) {
                        visited.add(a);
                    }
                }
                if (!visited.isEmpty()) {
                    out = visited;
                }
            }
            return out;
        }

        /** Whether the best remaining candidate ties another on the score (broken by the seed). */
        boolean tied(Node root) {
            List<String> sorted = answering(root);
            if (sorted.size() < 2) {
                return false;
            }
            sorted.sort(order(a -> score(root, a)));
            return score(root, sorted.get(0)) == score(root, sorted.get(1));
        }
    }

    /**
     * The root decision's steps in Gumbel mode: the first by sequential halving's answer, each later step of a
     * multi-step decision by the same score without noise (logits + sigma(q_hat) among its visited actions, the node's
     * mean as the completed Q, ties by the seed).
     */
    private List<SearchResult.Step> gumbelSteps(Node root, Halving halving, SplittableRandom tieRng) {
        List<SearchResult.Step> out = new ArrayList<>();
        Node node = root;
        boolean first = true;
        while (node != null && node.visits > 0) {
            List<String> actions = new ArrayList<>();
            long[] v = new long[node.edges.size()];
            double[] mean = new double[node.edges.size()];
            int i = 0;
            for (Edge e : node.edges.values()) {
                actions.add(e.action);
                v[i] = e.visits;
                mean[i] = e.visits == 0 ? 0 : e.reward / e.visits;
                i++;
            }
            int best;
            SearchResult.Tie tie;
            if (first) {
                best = actions.indexOf(halving.best(root));
                tie = halving.tied(root) ? SearchResult.Tie.SEED : SearchResult.Tie.NONE;
            } else {
                double[] lg = logitsOf(node, actions);
                double[] score = completedScores(lg, v, mean, node == root ? Double.NaN : node.netValue);
                List<Integer> top = new ArrayList<>();
                double bestScore = Double.NEGATIVE_INFINITY;
                for (int j = 0; j < v.length; j++) {
                    if (v[j] == 0) {
                        continue;
                    }
                    if (score[j] > bestScore) {
                        bestScore = score[j];
                        top.clear();
                        top.add(j);
                    } else if (score[j] == bestScore) {
                        top.add(j);
                    }
                }
                if (top.isEmpty()) {
                    break;
                }
                best = top.size() == 1 ? top.get(0) : top.get(tieRng.nextInt(top.size()));
                tie = top.size() == 1 ? SearchResult.Tie.NONE : SearchResult.Tie.SEED;
            }
            first = false;
            out.add(new SearchResult.Step(actions, v, mean, best, tie, logitsOf(node, actions)));
            Edge chosen = node.edges.get(actions.get(best));
            Node next = null;
            for (Node m : chosen.next.values()) {
                if (m.continuation && m.seat == root.seat && (next == null || m.visits > next.visits)) {
                    next = m;
                }
            }
            node = next;
        }
        return out;
    }

    /**
     * logits + sigma(q_tilde) per action of a node ({@code logits} null: uniform, all 0; NaN entries count 0; v_mix from
     * the node's network value completes).
     */
    private double[] completedScores(double[] logits, long[] visits, double[] mean, double netValue) {
        SearchConfig.Gumbel gm = config.gumbel();
        double[] q = new double[visits.length];
        for (int j = 0; j < visits.length; j++) {
            q[j] = visits[j] > 0 ? mean[j] : Double.NaN;
        }
        double[] s = GumbelMath.sigmas(logits, visits, q, netValue, null, gm.cVisit(), gm.cScale(), gm.normalize(),
            gm.qFloor() * valueScale);
        if (logits != null) {
            for (int j = 0; j < s.length; j++) {
                s[j] += Double.isNaN(logits[j]) ? 0 : logits[j];
            }
        }
        return s;
    }

    /**
     * The first step with every member of an arm given its representative's visits and mean value (the chosen action,
     * picked among representatives, stays), so the recorded statistics treat identical candidates alike.
     */
    private static List<SearchResult.Step> withArms(List<SearchResult.Step> steps, java.util.Map<String, String> arms) {
        if (arms.isEmpty() || steps.isEmpty()) {
            return steps;
        }
        SearchResult.Step first = steps.get(0);
        long[] v = first.visits().clone();
        double[] mean = first.mean().clone();
        for (int i = 0; i < first.actions().size(); i++) {
            String repr = arms.get(first.actions().get(i));
            int j = repr == null ? -1 : first.actions().indexOf(repr);
            if (j >= 0) {
                v[i] = v[j];
                mean[i] = mean[j];
            }
        }
        List<SearchResult.Step> out = new ArrayList<>(steps);
        out.set(0, new SearchResult.Step(first.actions(), v, mean, first.chosen(), first.tie(), first.logits()));
        return out;
    }

    /** An action drawn in proportion to its visits; {@code fallback} when nothing was visited. */
    static SearchResult.Choice sampled(long[] visits, SplittableRandom rng, SearchResult.Choice fallback) {
        long total = 0;
        for (long x : visits) {
            total += x;
        }
        if (total <= 0) {
            return fallback;
        }
        long r = rng.nextLong(total);
        for (int i = 0; i < visits.length; i++) {
            r -= visits[i];
            if (r < 0) {
                return new SearchResult.Choice(i, SearchResult.Tie.SAMPLED);
            }
        }
        return fallback;
    }

    static final boolean ARM_TRACE = Boolean.getBoolean("magicdosa.search.armTrace");

    /**
     * Tests only (lazy hand checks, 12-13): every backed-up simulation of every search, with the node keys and actions
     * its value went to and how many actions each node offered in that simulation. Null in production.
     */
    public static volatile java.util.function.Consumer<SimTrace> SIM_TRACE;

    /** One simulation for {@link #SIM_TRACE}: {@code search} identifies the search (its root node). */
    public record SimTrace(Object search, List<String> nodeKeys, List<String> actions, List<Integer> offered, double value,
            int nodesAdded) {
    }

    private static String abbreviate(String s) {
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    /** One simulation's walk down the tree: the tree-lookup chooser. */
    private final class Walk implements SearchGame.Chooser {
        private final Node root;
        private final List<String> rootActions;
        private final SplittableRandom rng;
        private final long[] nodes;
        final List<Edge> path = new ArrayList<>();
        final List<Node> pathNodes = new ArrayList<>();
        /** {@link #SIM_TRACE} only: each path step's node key and the number of actions offered there. */
        final List<String> traceKeys = new ArrayList<>();
        final List<Integer> traceOffered = new ArrayList<>();
        /** {@link #LEVEL_TRACE} only. */
        final List<TraceLevel> levels = new ArrayList<>();
        SearchGame.Decision exit;
        private int throughs;
        private boolean started;
        private boolean outOfTree;
        /** Gumbel: the root action sequential halving gave this simulation. */
        private final String forcedRoot;
        /** The node this walk added (at most one), for its network value. */
        Node created;
        /** Nodes this walk added: at most one, a pass-only node of the other seat included (review 12-13, finding 7). */
        int added;
        /** The actions of the decision where {@link #created} was added, until the leaf priors fill its logits. */
        private List<String> createdActions;
        /** Root members of an arm -> its representative: never selected at the root. */
        java.util.Map<String, String> rootArms = java.util.Map.of();
        /** Why the root decision did not match, also when the engine swallowed the exception. */
        String mismatch;

        Walk(Node root, List<String> rootActions, SplittableRandom rng, long[] nodes, String forcedRoot) {
            this.forcedRoot = forcedRoot;
            this.root = root;
            this.rootActions = rootActions;
            this.rng = rng;
            this.nodes = nodes;
        }

        @Override
        public boolean outOfTree() {
            return outOfTree;
        }

        @Override
        public void leafPriors(float[] priors) {
            SearchConfig.Gumbel gm = config.gumbel();
            if (gm != null && gm.policyPrior() && created != null && createdActions != null
                    && priors.length == createdActions.size()) {
                mergeLogits(created, createdActions, priors);
            }
            createdActions = null;
        }

        @Override
        public int choose(SearchGame.Decision d) {
            Node node;
            if (!started) {
                started = true;
                if (d.seat() != root.seat || !d.actions().equals(rootActions)) {
                    String first = "";
                    for (int i = 0; i < Math.max(d.actions().size(), rootActions.size()); i++) {
                        String x = i < d.actions().size() ? d.actions().get(i) : "-";
                        String y = i < rootActions.size() ? rootActions.get(i) : "-";
                        if (!x.equals(y)) {
                            first = "; first difference at " + i + ": " + abbreviate(x) + " vs searched " + abbreviate(y);
                            break;
                        }
                    }
                    // kept on the walk too: the engine may catch the exception inside its own call (Forge AI code)
                    mismatch = "root decision differs: seat " + d.seat() + " actions " + d.actions().size()
                        + " (searched " + rootActions.size() + ")" + first;
                    throw new RootMismatch(mismatch);
                }
                node = root;
            } else {
                if (outOfTree || d.actions().isEmpty()) {
                    return ROLLOUT;
                }
                if (d.seat() != root.seat && !config.opponentInTree()) {
                    return ROLLOUT; // the switch: the other seat is answered by the rollout policy, the tree goes on
                }
                Edge last = path.get(path.size() - 1);
                String key = d.seat() + "|" + d.infoKey();
                node = last.next.get(key);
                int go = node == null && added == 0 ? through(d) : -1;
                if (go >= 0) {
                    // measurement only: a level without a real choice, walked through instead of ending the walk
                    throughs++;
                    node = new Node(d.seat(), d.continuation());
                    for (String a : d.actions()) {
                        node.edges.computeIfAbsent(a, x -> new Edge(x, rng.nextLong())).available++;
                    }
                    if (d.priors() != null && d.actions().size() > 1) {
                        mergeLogits(node, d.actions(), d.priors().get());
                    }
                    last.next.put(key, node);
                    nodes[0]++;
                    if (LEVEL_TRACE != null) {
                        levels.add(level(node, d, go, true));
                    }
                    path.add(node.edges.get(d.actions().get(go)));
                    pathNodes.add(node);
                    return go;
                }
                if (node == null && added > 0) {
                    // a walk adds one node: after a new pass-only node the next missing node ends the walk unexpanded
                    outOfTree = true;
                    return ROLLOUT;
                }
                if (node == null && LazyHand.ON && d.seat() != root.seat && d.actions().size() == 1) {
                    // lazy hand: the other seat's pass-only priority is a node (so "holds no answer" and "holds one but
                    // passes" are one information set), but not a choice: the walk goes on through it, no expansion
                    node = new Node(d.seat(), d.continuation());
                    last.next.put(key, node);
                    nodes[0]++;
                    added++;
                } else if (node == null) {
                    // expansion: one new node per simulation, then the rollout policy plays on
                    created = new Node(d.seat(), d.continuation());
                    createdActions = d.actions();
                    exit = LEVEL_TRACE != null && d.level() != null ? d : null;
                    last.next.put(key, created);
                    nodes[0]++;
                    added++;
                    outOfTree = true;
                    return ROLLOUT;
                }
            }
            int pick = node == root && forcedRoot != null ? forced(node, d.actions())
                : config.gumbel() != null ? gumbelSelect(node, d) : select(node, d.actions());
            path.add(node.edges.get(d.actions().get(pick)));
            pathNodes.add(node);
            if (LEVEL_TRACE != null && d.level() != null) {
                levels.add(level(node, d, pick, false));
            }
            if (SIM_TRACE != null) {
                traceKeys.add(node == root ? "root" : d.seat() + "|" + d.infoKey());
                traceOffered.add(new java.util.HashSet<>(d.actions()).size());
            }
            return pick;
        }

        /** Measurement only: the action a new node is walked through by ({@link #THROUGH_PASS}), or -1. */
        private int through(SearchGame.Decision d) {
            if ((THROUGH_PASS <= 0 && !THROUGH_SUB) || d.level() == null || throughs >= THROUGH_MAX) {
                return -1;
            }
            boolean sub = d.continuation() || switch (d.level().type()) {
                case "PRIORITY", "DECLARE_ATTACKERS", "DECLARE_BLOCKERS" -> false;
                default -> true;
            };
            if (sub ? !THROUGH_SUB : THROUGH_PASS <= 0) {
                return -1;
            }
            if (d.actions().size() == 1) {
                return 0;
            }
            if (d.priors() == null || !sub && (d.level().pass() < 0 || !d.level().type().equals("PRIORITY"))) {
                return -1;
            }
            float[] p = d.priors().get();
            if (!sub) {
                return p[d.level().pass()] >= THROUGH_PASS ? d.level().pass() : -1;
            }
            int best = 0;
            for (int i = 1; i < p.length; i++) {
                if (p[i] > p[best]) {
                    best = i;
                }
            }
            return best;
        }

        /** Measurement only: one {@link TraceLevel} (call before the simulation's visits are added). */
        private TraceLevel level(Node node, SearchGame.Decision d, int pick, boolean through) {
            double sum = 0, pass = 0, top = 0;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < d.actions().size(); i++) {
                if (!seen.add(d.actions().get(i))) {
                    continue;
                }
                Double x = node == null || node.logits == null ? null : node.logits.get(d.actions().get(i));
                double q = x == null ? 0 : Math.exp(x);
                sum += q;
                top = Math.max(top, q);
                if (i == d.level().pass()) {
                    pass = q;
                }
            }
            return new TraceLevel(d.level(), d.seat(), d.continuation(), seen.size(), sum > 0 ? pass / sum : Double.NaN,
                sum > 0 ? top / sum : Double.NaN, pick < 0 ? "" : abbreviate(d.actions().get(pick)), pick >= 0 && pick == d.level().pass(),
                through, node == null ? 0 : node.visits);
        }

        /** The root action sequential halving scheduled (counted as available, as a selection would). */
        private int forced(Node node, List<String> actions) {
            int i = actions.indexOf(forcedRoot);
            for (String a : new java.util.LinkedHashSet<>(actions)) {
                Edge e = node.edges.computeIfAbsent(a, x -> new Edge(x, rng.nextLong()));
                e.available++;
            }
            return i;
        }

        /**
         * Gumbel below the root (opponent nodes too): argmax over the actions available in this sample of
         * pi'(a) - N(a) / (1 + sum_b N(b)), pi' = softmax(logits + sigma(q_hat)) over them (logits 0, the node's mean value
         * completing unvisited actions); ties by the simulation's seeded random. Availability is counted as with UCB1.
         */
        private int gumbelSelect(Node node, SearchGame.Decision d) {
            List<String> actions = d.actions();
            List<Integer> avail = new ArrayList<>(actions.size());
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < actions.size(); i++) {
                String a = actions.get(i);
                node.edges.computeIfAbsent(a, x -> new Edge(x, rng.nextLong()));
                if (seen.add(a)) {
                    avail.add(i); // a key offered twice is one action
                }
            }
            int m = avail.size();
            long[] n = new long[m];
            double[] q = new double[m];
            long total = 0;
            for (int j = 0; j < m; j++) {
                Edge e = node.edges.get(actions.get(avail.get(j)));
                e.available++;
                n[j] = e.visits;
                q[j] = e.visits == 0 ? Double.NaN : e.reward / e.visits;
                total += e.visits;
            }
            SearchConfig.Gumbel gm = config.gumbel();
            double[] lg = null;
            if (gm.policyPrior()) {
                List<String> keys = new ArrayList<>(m);
                for (int j = 0; j < m; j++) {
                    keys.add(actions.get(avail.get(j)));
                }
                if ((node.logits == null || !node.logits.keySet().containsAll(keys)) && d.priors() != null) {
                    mergeLogits(node, actions, d.priors().get()); // first visit (or a new action): one evaluation
                }
                lg = logitsOf(node, keys); // null: the game gives no policy for this decision, uniform here
            }
            // v_mix from the node's network value (its visit-weighted mean without one), q_tilde over the sample's actions
            double[] pi = GumbelMath.improvedPolicy(lg, n, q, node.netValue, null, gm.cVisit(), gm.cScale(),
                gm.normalize(), gm.qFloorTree() * valueScale);
            List<Integer> top = new ArrayList<>();
            double best = Double.NEGATIVE_INFINITY;
            for (int j = 0; j < m; j++) {
                double score = pi[j] - (double) n[j] / (1 + total);
                if (score > best) {
                    best = score;
                    top.clear();
                    top.add(j);
                } else if (score == best) {
                    top.add(j);
                }
            }
            int j = top.size() == 1 ? top.get(0) : top.get(rng.nextInt(top.size()));
            return avail.get(j);
        }

        /** UCB1 with availability among the available actions (widened), unvisited ones first in random order. */
        private int select(Node node, List<String> actions) {
            List<Integer> avail = new ArrayList<>(actions.size());
            for (int i = 0; i < actions.size(); i++) {
                String a = actions.get(i);
                Edge e = node.edges.get(a);
                if (e == null) {
                    e = new Edge(a, rng.nextLong());
                    node.edges.put(a, e);
                }
                if (avail.stream().noneMatch(j -> actions.get(j).equals(a)) && !(node == root && rootArms.containsKey(a))) {
                    avail.add(i); // a key offered twice is one action; an arm's member is its representative's
                }
            }
            for (int i : avail) {
                node.edges.get(actions.get(i)).available++;
            }
            List<Integer> allowed = widened(node, actions, avail);
            List<Integer> unvisited = new ArrayList<>();
            for (int i : allowed) {
                if (node.edges.get(actions.get(i)).visits == 0) {
                    unvisited.add(i);
                }
            }
            if (!unvisited.isEmpty()) {
                return unvisited.get(rng.nextInt(unvisited.size()));
            }
            List<Integer> best = new ArrayList<>();
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int i : allowed) {
                Edge e = node.edges.get(actions.get(i));
                double score = e.reward / e.visits + config.exploration() * Math.sqrt(Math.log(e.available) / e.visits);
                if (score > bestScore) {
                    bestScore = score;
                    best.clear();
                    best.add(i);
                } else if (score == bestScore) {
                    best.add(i);
                }
            }
            // exact ties: a pick drawn from the simulation's seeded random, never the first in candidate order (which
            // favoured candidate 0, pass at priority; 2026-11-28 user directive)
            return best.size() == 1 ? best.get(0) : best.get(rng.nextInt(best.size()));
        }

        private List<Integer> widened(Node node, List<String> actions, List<Integer> avail) {
            int min = config.wideningMin();
            if (min == 0 || avail.size() <= min) {
                return avail;
            }
            long k = Math.max(min, (long) Math.ceil(config.wideningC() * Math.pow(node.visits + 1, config.wideningAlpha())));
            if (k >= avail.size()) {
                return avail;
            }
            List<Integer> byRank = new ArrayList<>(avail);
            byRank.sort((x, y) -> Long.compare(node.edges.get(actions.get(x)).rank, node.edges.get(actions.get(y)).rank));
            List<Integer> out = new ArrayList<>(byRank.subList(0, (int) k));
            out.sort(Integer::compare);
            return out;
        }
    }
}
