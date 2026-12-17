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
        double rewardSq;              // the sum of the squared rewards (measurement: NOISE_FLOOR)
        List<SubChoice.Sim> sims;     // root actions only, with SubChoice on or measured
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
        boolean completes;            // a choice that completes the action above it (SearchGame.Decision)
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
        long fullBudget = config.budgetFor(representatives.size()) * BUDGET_TIMES;
        Probe probe = PROBE;
        if (probe != null) {
            probe.accept(game, List.copyOf(representatives), seed);
        }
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
                rootLogits, carried == null ? null : root, valueScale * floorByValue(game.rootValue()));
        if (halving != null && KEEP_PASS) {
            halving.keep = game.passAction();
            if (halving.keep != null && rootActions.contains(halving.keep) && !halving.remaining.contains(halving.keep)) {
                halving.remaining.set(halving.remaining.size() - 1, halving.keep);
            }
        }
        if (halving != null && carried != null) {
            simulations = halving.budget; // the carried entrants' warm-up simulations on top
        }
        boolean commonDeals = halving != null && COMMON_DEALS;
        out.commonDeals = commonDeals;
        Map<String, Integer> dealIndex = new HashMap<>();
        int dealRound = -1;
        boolean extended = false;
        String passKey = halving == null ? null : game.passAction();
        for (long it = 0; it < simulations || !extended && halving != null && nearTie(halving, root); it++) {
            if (it >= simulations) { // prototype: a second halving over every arm, on top of the first one's statistics
                extended = true;
                halving = new Halving(representatives, gumbel, budget * (EXTEND_TIMES - 1), seed, game.rootValue(), rootLogits,
                    root, halving.floorScale);
                simulations = it + halving.budget;
            }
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
                int round = halving.round - 1 + (extended ? 100 : 0); // new deals for the second halving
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
            if ((SubChoice.ON || SUB_TRACE != null) && !rootAction.equals(passKey)) {
                int end = 1;
                while (end < walk.path.size() && walk.pathNodes.get(end).completes && walk.pathNodes.get(end).seat == root.seat) {
                    end++;
                }
                Edge e = walk.path.get(0);
                if (e.sims == null) {
                    e.sims = new ArrayList<>();
                }
                e.sims.add(new SubChoice.Sim(List.copyOf(walk.pathNodes.subList(1, end)), List.copyOf(walk.path.subList(1, end)), v));
            }
            for (int i = 0; i < walk.path.size(); i++) {
                Node at = walk.pathNodes.get(i);
                Edge e = walk.path.get(i);
                at.visits++;
                e.visits++;
                double r = at.seat == root.seat ? v : 1 - v;
                e.reward += r;
                e.rewardSq += r * r;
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
        if (SUB_TRACE != null) {
            for (Edge e : root.edges.values()) {
                if (e.visits > 0) {
                    SUB_TRACE.accept(e.action, new double[] {e.visits, e.reward / e.visits, e.sims == null ? e.reward / e.visits
                        : SubChoice.value(e.sims, 0, gumbel, halving.floorScale)});
                }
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
     * Measurement variant P (2026-12-15 user idea, default off; {@code magicdosa.search.keepPass}): the root's pass stays in
     * every round of sequential halving, so it reaches the last comparison with the finalist's visits. The budget and the
     * selection rule do not change. Not recorded in SearchRun.
     */
    public static volatile boolean KEEP_PASS = Boolean.getBoolean("magicdosa.search.keepPass");

    /**
     * Measurement variant S (2026-12-15, default off; {@code magicdosa.search.floorByValue}): the root's normalizer floor
     * times max(0.1, 4v(1-v)), v the network's root value. Not recorded in SearchRun.
     */
    public static volatile boolean FLOOR_BY_VALUE = Boolean.getBoolean("magicdosa.search.floorByValue");

    /**
     * Prototype (2026-12-18 coordinator request, default 0 off; {@code magicdosa.search.noiseFloor}): the root's
     * normalizer floor is max(the plain floor, c x the standard error of the stretch), the stretch being the best minus
     * the worst visited arm's mean: s * sqrt(1/n_best + 1/n_worst), s the pooled within-arm standard deviation of the
     * simulation values (deals and play), or the SD of all the root's simulations while no arm has two. A gap above the
     * noise keeps its width; a gap within it is squeezed and the prior decides. Not recorded in SearchRun.
     */
    public static volatile double NOISE_FLOOR = Double.parseDouble(System.getProperty("magicdosa.search.noiseFloor", "0"));

    /** c x the standard error of the root's best-minus-worst arm gap (see {@link #NOISE_FLOOR}); 0 without two visited arms. */
    static double noiseFloor(java.util.Collection<Edge> edges, double c) {
        long within = 0, all = 0;
        double ss = 0, sum = 0, sumSq = 0;
        Edge hi = null, lo = null;
        for (Edge e : edges) {
            if (e.visits == 0) {
                continue;
            }
            double m = e.reward / e.visits;
            ss += Math.max(0, e.rewardSq - e.reward * m);
            within += e.visits - 1;
            all += e.visits;
            sum += e.reward;
            sumSq += e.rewardSq;
            if (hi == null || m > hi.reward / hi.visits) {
                hi = e;
            }
            if (lo == null || m < lo.reward / lo.visits) {
                lo = e;
            }
        }
        if (hi == null || hi == lo) {
            return 0;
        }
        double var = within > 0 ? ss / within : all > 1 ? Math.max(0, sumSq - sum * sum / all) / (all - 1) : 0;
        return c * Math.sqrt(var * (1.0 / hi.visits + 1.0 / lo.visits));
    }

    /** Measurement only: the root's normalizer floor times this (qFloor variants), and the budget times that. */
    public static volatile double FLOOR_TIMES = 1;
    public static volatile int BUDGET_TIMES = 1;

    /**
     * Prototype (2026-12-17, default off): when the two best root arms' Q differ by less than this, the search goes on
     * until it has spent {@link #EXTEND_TIMES} its budget. 0: never. Not recorded in SearchRun.
     */
    public static volatile double NEAR_TIE = Double.parseDouble(System.getProperty("magicdosa.search.nearTie", "0"));
    public static volatile int EXTEND_TIMES = Integer.getInteger("magicdosa.search.nearTieBudget", 4);

    /**
     * Prototype (2026-12-17 user request, default 0 off): a walk adds nodes until it is this many tree decisions long
     * (the root included) in place of one node per walk. Not recorded in SearchRun.
     */
    public static volatile int TREE_DEPTH = Integer.getInteger("magicdosa.search.treeDepth", 0);

    /**
     * Prototype (2026-12-17 user question, default off): Q enters the scores as log(q / (1 - q)), at the root or in the
     * tree below, so a small difference counts for more near 0 and 1. The floor is on the same scale, four times the
     * plain one: the same width at q = 0.5 (d logit = d q / (q (1 - q))). q is cut to [{@link #LOGIT_CLIP}, 1 - clip]
     * first: a cut and not a shrinkage by visits, which would move arms with few visits towards the middle and so set
     * apart equal arms of unequal visits. Not recorded in SearchRun.
     */
    public static volatile boolean LOGIT_ROOT = Boolean.getBoolean("magicdosa.search.logitRoot");
    public static volatile boolean LOGIT_TREE = Boolean.getBoolean("magicdosa.search.logitTree");
    public static volatile double LOGIT_CLIP = Double.parseDouble(System.getProperty("magicdosa.search.logitClip", "0.002"));

    static double scale(double q, boolean logit) {
        if (!logit || Double.isNaN(q)) {
            return q;
        }
        double x = Math.min(1 - LOGIT_CLIP, Math.max(LOGIT_CLIP, q));
        return Math.log(x / (1 - x));
    }

    static double[] scale(double[] q, boolean logit) {
        return logit ? java.util.Arrays.stream(q).map(x -> scale(x, true)).toArray() : q;
    }

    /** Measurement only: after a search, every visited root action with {visits, mean, {@link SubChoice} value}. */
    public static volatile java.util.function.BiConsumer<String, double[]> SUB_TRACE;

    /** {@link SubChoice} on or off (measurement harness). */
    public static void subChoiceQ(boolean on) {
        SubChoice.ON = on;
    }

    private static boolean nearTie(Halving h, Node root) {
        if (NEAR_TIE <= 0 || EXTEND_TIMES < 2 || root.visits == 0) {
            return false;
        }
        List<String> seen = new ArrayList<>();
        for (String a : h.actions) {
            if (root.edges.get(a).visits > 0) {
                seen.add(a);
            }
        }
        if (seen.size() < 2) {
            return false;
        }
        seen.sort(h.order(a -> h.score(root, a)));
        return Math.abs(SubChoice.q(root.edges.get(seen.get(0)), h.gumbel, h.floorScale)
            - SubChoice.q(root.edges.get(seen.get(1)), h.gumbel, h.floorScale)) < NEAR_TIE;
    }

    /** Measurement only: called with the game, its root arms (representatives) and the seed before each search. */
    public interface Probe {
        void accept(SearchGame game, List<String> arms, long seed);
    }

    public static volatile Probe PROBE;

    static double floorByValue(double v) {
        return FLOOR_TIMES * floorByValue0(v);
    }

    private static double floorByValue0(double v) {
        return FLOOR_BY_VALUE && !Double.isNaN(v) ? Math.max(0.1, 4 * v * (1 - v)) : 1;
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
        /** {@link #KEEP_PASS}: the action that no halving drops; null: none. */
        String keep;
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
            this.k = Math.min(gumbel.maxK(), actions.size());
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
                q[i] = n[i] == 0 ? Double.NaN : SubChoice.q(edges.get(i), gumbel, floorScale);
            }
            double[] lg = null;
            if (logits != null) {
                lg = new double[n.length];
                for (int i = 0; i < n.length; i++) {
                    Double x = logits.get(edges.get(i).action);
                    lg[i] = x == null ? Double.NaN : x;
                }
            }
            double floor = gumbel.qFloor() * floorScale * (LOGIT_ROOT ? 4 : 1);
            if (NOISE_FLOOR > 0 && !LOGIT_ROOT) {
                floor = Math.max(floor, noiseFloor(edges, NOISE_FLOOR));
            }
            double[] s = GumbelMath.sigmas(lg, n, scale(q, LOGIT_ROOT), scale(rootValue, LOGIT_ROOT), null, gumbel.cVisit(), gumbel.cScale(), gumbel.normalize(),
                floor);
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
                        int left2 = (remaining.size() + 1) / 2;
                        boolean kept = left2 > 1 && keep != null && sorted.indexOf(keep) >= left2;
                        remaining = new ArrayList<>(sorted.subList(0, left2));
                        if (kept) {
                            remaining.set(left2 - 1, keep); // variant P: pass in place of the worst survivor
                        }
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
                mean[i] = e.visits == 0 ? 0 : first ? SubChoice.q(e, config.gumbel(), halving.floorScale) : e.reward / e.visits;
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
        double[] s = GumbelMath.sigmas(logits, visits, scale(q, LOGIT_ROOT), scale(netValue, LOGIT_ROOT), null, gm.cVisit(), gm.cScale(), gm.normalize(),
            gm.qFloor() * valueScale * FLOOR_TIMES * (LOGIT_ROOT ? 4 : 1));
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
                boolean fresh = node == null && path.size() < TREE_DEPTH && config.gumbel() != null && !LazyHand.ON;
                if (fresh) {
                    // prototype: the walk goes on through new nodes until it is TREE_DEPTH decisions long
                    node = new Node(d.seat(), d.continuation());
                    node.completes = d.completes();
                    last.next.put(key, node);
                    nodes[0]++;
                    added++;
                    if (d.seat() == root.seat) {
                        return take(node, d, sampleNew(node, d));
                    }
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
                    created.completes = d.completes();
                    createdActions = d.actions();
                    last.next.put(key, created);
                    nodes[0]++;
                    added++;
                    outOfTree = true;
                    return ROLLOUT;
                }
            }
            int pick = node == root && forcedRoot != null ? forced(node, d.actions())
                : config.gumbel() != null ? gumbelSelect(node, d) : select(node, d.actions());
            return take(node, d, pick);
        }

        /**
         * {@link #TREE_DEPTH}: an own decision met for the first time is drawn from the policy with the root's uniform mix,
         * not its most probable action: a walk along the policy's habit would be a policy playout, not a deeper tree.
         */
        private int sampleNew(Node node, SearchGame.Decision d) {
            List<String> actions = d.actions();
            for (String a : actions) {
                node.edges.computeIfAbsent(a, x -> new Edge(x, rng.nextLong())).available++;
            }
            float[] p = d.priors() == null ? null : d.priors().get();
            if (p != null) {
                mergeLogits(node, actions, p);
            }
            double mix = p == null ? 1 : config.gumbel().priorMix();
            double at = rng.nextDouble();
            for (int i = 0; i < actions.size(); i++) {
                at -= mix / actions.size() + (p == null ? 0 : (1 - mix) * p[i]);
                if (at < 0) {
                    return i;
                }
            }
            return actions.size() - 1;
        }

        private int take(Node node, SearchGame.Decision d, int pick) {
            path.add(node.edges.get(d.actions().get(pick)));
            pathNodes.add(node);
            if (SIM_TRACE != null) {
                traceKeys.add(node == root ? "root" : d.seat() + "|" + d.infoKey());
                traceOffered.add(new java.util.HashSet<>(d.actions()).size());
            }
            return pick;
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
            double[] pi = GumbelMath.improvedPolicy(lg, n, scale(q, LOGIT_TREE), scale(node.netValue, LOGIT_TREE), null, gm.cVisit(), gm.cScale(),
                gm.normalize(), gm.qFloorTree() * valueScale * (LOGIT_TREE ? 4 : 1));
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
