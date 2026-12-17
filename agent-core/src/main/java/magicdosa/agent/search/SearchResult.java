package magicdosa.agent.search;

import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.SearchRun;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The outcome of one search: visits per root candidate (the ExIt policy target, logged from the start because it exists
 * only at play time) and what the search spent.
 */
public final class SearchResult {
    public final SearchConfig config;
    public final long seed;
    /** Simulations this root got (fixed, or its actions x per candidate x multiplier). */
    public final long budget;
    /** The full budget of this root (= {@link #budget} unless the budget randomization reduced it). */
    public final long fullBudget;
    /** The budget randomization in effect (null: off). */
    public final BudgetRandomization randomization;
    /** Simulations started (= the budget). */
    public final long iterations;
    /** Simulations that were played and backed up. */
    public final long determinizations;
    public final long noDeterminization;
    public final long rootMismatches;
    public final long failures;
    /** Tree nodes, the root included. */
    public final long nodes;
    /** Protocol 35: tree steps per backed-up simulation, mean and maximum (0 without one). */
    public final double depthMean;
    public final int depthMax;
    /** Backed-up simulations by tree steps (the debug line's depthHist, for the speed bench); last bucket: that many or more. */
    private final long[] depthHist;
    static final int DEPTH_BUCKETS = 12;
    /** Tree reuse: root visits and nodes taken over from the previous search's tree (0 for a fresh tree). */
    public final long inheritedVisits;
    public final long inheritedNodes;
    /** Gumbel: the candidates that entered sequential halving (0 with UCB1). */
    public final int gumbelK;
    /** Tree reuse was on for this search (its root may still be fresh: nothing to inherit), or its root was carried. */
    public final boolean treeReuse;
    /** Gumbel subtree carry-over: the root started from the previous tree's subtree ({@link SubtreeCarry}). */
    public final boolean carried;
    /** Gumbel common deals: the arms of a halving round were compared on shared deals ({@link IsMcts#COMMON_DEALS}). */
    public final boolean commonDeals;
    /**
     * Match value (protocol 51, docs/match-value.md): the root's leverage L, by which the Gumbel floors were multiplied;
     * 1 with game value (recorded as 0, GAME).
     */
    public final double valueScale;
    /** {@link SearchGame#stopCounts()}. */
    private final int[] stopCounts;
    /**
     * The root seat's per-deal simulation values over this search's backed-up simulations (docs/value-shape.md), and
     * per root action (a member of an identical-candidate arm maps to its arm's). Recording only.
     */
    public final magicdosa.protocol.v1.DealValues dealValues;
    private final Map<String, magicdosa.protocol.v1.DealValues> actionDealValues;
    /** Value of the root seat's position, the visit-weighted mean reward; NaN when nothing was backed up. */
    public final double rootValue;
    private final long[] visits;
    /** First few reasons by kind (diagnostics). */
    public final Map<String, Integer> problems;
    /** The root decision's steps, the first one over the root candidates (one step for a single pick). */
    public final List<Step> steps;

    /** How the chosen action was told apart from others with as many visits. */
    public enum Tie {
        /** The chosen action has the most visits alone. */
        NONE,
        /** Equal visits; the higher mean value decided. */
        MEAN_VALUE,
        /** Equal visits and equal mean value; a pick drawn from the search's seed decided. */
        SEED,
        /**
         * Data runs only ({@code -Dmagicdosa.search.sampleTurns}): the played action was drawn in proportion to the visits
         * from the search's seed; the visit ratios are the search's as always.
         */
        SAMPLED
    }

    /** An action chosen at a step and how a tie was broken. */
    public record Choice(int index, Tie tie) {
    }

    /**
     * One step of the answer: the actions seen at the step's node, their visits and mean values, the chosen one (most
     * visits, then the higher mean value, then candidate order) and how a tie was broken. {@code logits}: the prior logits
     * the search used (policy prior; NaN where unknown), null with a uniform prior.
     */
    public record Step(List<String> actions, long[] visits, double[] mean, int chosen, Tie tie, double[] logits) {
        public Step(List<String> actions, long[] visits, double[] mean, int chosen, Tie tie) {
            this(actions, visits, mean, chosen, tie, null);
        }

        public List<Float> visitRatios() {
            long total = 0;
            for (long v : visits) {
                total += v;
            }
            List<Float> out = new ArrayList<>(visits.length);
            for (long v : visits) {
                out.add(total == 0 ? 0f : (float) ((double) v / total));
            }
            return out;
        }
    }

    private SearchResult(Builder b, long[] visits, double rootValue, List<Step> steps) {
        this.steps = List.copyOf(steps);
        this.config = b.config;
        this.budget = b.budget;
        this.fullBudget = b.fullBudget == 0 ? b.budget : b.fullBudget;
        this.randomization = b.randomization;
        this.seed = b.seed;
        this.iterations = b.iterations;
        this.determinizations = b.determinizations;
        this.noDeterminization = b.noDeterminization;
        this.rootMismatches = b.rootMismatches;
        this.failures = b.failures;
        this.nodes = b.nodes;
        this.depthMean = b.depthCount == 0 ? 0 : (double) b.depthSum / b.depthCount;
        this.depthMax = b.depthMax;
        this.depthHist = b.depthHist.clone();
        this.inheritedVisits = b.inheritedVisits;
        this.inheritedNodes = b.inheritedNodes;
        this.gumbelK = b.gumbelK;
        this.carried = b.carried;
        this.commonDeals = b.commonDeals;
        this.valueScale = b.valueScale;
        this.stopCounts = b.stopCounts;
        this.dealValues = b.deals.proto();
        Map<String, magicdosa.protocol.v1.DealValues> byAction = new java.util.HashMap<>();
        for (Map.Entry<String, DealShape> e : b.armDeals.entrySet()) {
            byAction.put(e.getKey(), e.getValue().proto());
        }
        for (Map.Entry<String, String> e : b.rootArms.entrySet()) {
            DealShape arm = b.armDeals.get(e.getValue());
            if (arm != null) {
                byAction.put(e.getKey(), arm.proto());
            }
        }
        this.actionDealValues = Collections.unmodifiableMap(byAction);
        // UCB1 reuse by its switch; Gumbel only when it carried a subtree
        this.treeReuse = b.carried || (TreeReuse.MODE == TreeReuse.Mode.ON && b.config.gumbel() == null);
        this.rootValue = rootValue;
        this.visits = visits.clone();
        this.problems = Collections.unmodifiableMap(new TreeMap<>(b.problems));
    }

    public int candidates() {
        return visits.length;
    }

    public long visits(int candidate) {
        return visits[candidate];
    }

    /** The root position's value estimate for the SearchRun record; NaN: the root mean ({@link #rootValue}). */
    private double rootEstimate = Double.NaN;

    /** Records the leaf network's value of the root request as the run's root estimate (protocol 17). */
    public SearchResult withRootEstimate(double v) {
        this.rootEstimate = v;
        return this;
    }

    /** The root estimate recorded: the network's value of the root when set, else the root mean (0 when NaN). */
    public double rootEstimate() {
        double v = Double.isNaN(rootEstimate) ? rootValue : rootEstimate;
        return Double.isNaN(v) ? 0 : v;
    }

    /**
     * Per-candidate statistics of a step (protocol 17): N, Q (the root seat's mean win probability; unset when N = 0) and
     * the prior logit the search used (unset with a uniform prior).
     */
    public static List<magicdosa.protocol.v1.CandidateStats> candidateStats(Step s) {
        List<magicdosa.protocol.v1.CandidateStats> out = new ArrayList<>();
        for (int i = 0; i < s.visits().length; i++) {
            magicdosa.protocol.v1.CandidateStats.Builder b = magicdosa.protocol.v1.CandidateStats.newBuilder()
                .setVisits(s.visits()[i]);
            if (s.visits()[i] > 0) {
                b.setMeanValue((float) s.mean()[i]);
            }
            if (s.logits() != null && !Double.isNaN(s.logits()[i])) {
                b.setPrior((float) s.logits()[i]);
            }
            out.add(b.build());
        }
        return out;
    }

    /**
     * {@link #candidateStats(Step)} of one of this search's steps, the decision's first (root) step with each
     * candidate's {@link magicdosa.protocol.v1.CandidateStats#getDealValues() deal values} (docs/value-shape.md).
     */
    public List<magicdosa.protocol.v1.CandidateStats> stepCandidateStats(Step s) {
        List<magicdosa.protocol.v1.CandidateStats> out = candidateStats(s);
        if (steps.isEmpty() || s != steps.get(0)) {
            return out;
        }
        List<magicdosa.protocol.v1.CandidateStats> withDeals = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) {
            magicdosa.protocol.v1.DealValues d = actionDealValues.get(s.actions().get(i));
            withDeals.add(d == null ? out.get(i) : out.get(i).toBuilder().setDealValues(d).build());
        }
        return withDeals;
    }

    /**
     * Whether the answer rests on simulations: any backed up, or a carried root's (a carried subtree that covered the
     * budget runs none of its own).
     */
    public boolean searched() {
        return determinizations > 0 || (carried && inheritedVisits > 0);
    }

    /**
     * Why a search that backed up nothing failed, short enough for a counter key: the most frequent problem's phase and
     * exception class ("simulation: IllegalStateException", "determinize: NullPointerException"), "root mismatch: " and
     * the first words of its reason, "value out of range", or "no sample" / "no simulation" when no problem was noted.
     */
    public String failureKind() {
        String top = null;
        int most = 0;
        for (Map.Entry<String, Integer> e : problems.entrySet()) {
            if (e.getValue() > most) {
                top = e.getKey();
                most = e.getValue();
            }
        }
        if (top == null) {
            return noDeterminization > 0 ? "no sample" : "no simulation";
        }
        for (String phase : new String[] {"determinize: ", "simulation: "}) {
            if (top.startsWith(phase)) {
                String thrown = top.substring(phase.length());
                int colon = thrown.indexOf(':');
                String cls = colon < 0 ? thrown : thrown.substring(0, colon);
                return phase + cls.substring(cls.lastIndexOf('.') + 1).trim();
            }
        }
        if (top.startsWith("value out of range")) {
            return "value out of range";
        }
        // a root mismatch: its first words, numbers and IDs left out
        StringBuilder b = new StringBuilder("root mismatch:");
        int words = 0;
        for (String w : top.split("[\\s:;,({]+")) {
            if (w.isEmpty() || w.chars().anyMatch(Character::isDigit)) {
                continue;
            }
            b.append(' ').append(w);
            if (++words == 4) {
                break;
            }
        }
        return b.toString();
    }

    /** Protocol 41: whether this search carried the previous tree's subtree, and why not (else unspecified). */
    private magicdosa.protocol.v1.CarryOutcome carry = magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_UNSPECIFIED;
    private double carryFirstMultiplier;

    /** Records the carry-over decision and the multiplier a fresh start got (protocol 41). */
    public SearchResult withCarry(magicdosa.protocol.v1.CarryOutcome outcome, double firstMultiplier) {
        this.carry = outcome;
        this.carryFirstMultiplier = firstMultiplier;
        return this;
    }

    public magicdosa.protocol.v1.CarryOutcome carry() {
        return carry;
    }

    /** Visits / all root visits, parallel to the root candidates; all zero when nothing was backed up. */
    public List<Float> visitRatios() {
        long total = 0;
        for (long v : visits) {
            total += v;
        }
        List<Float> out = new ArrayList<>(visits.length);
        for (long v : visits) {
            out.add(total == 0 ? 0f : (float) ((double) v / total));
        }
        return out;
    }

    /**
     * The root's chosen candidate (most visits, then the higher mean value, then candidate order); -1 when nothing was
     * backed up.
     */
    public int chosen() {
        return steps.isEmpty() ? -1 : steps.get(0).chosen();
    }

    /** How the root's choice was told apart from equally visited candidates. */
    public Tie rootTie() {
        return steps.isEmpty() ? Tie.NONE : steps.get(0).tie();
    }

    /** The decision step's method: the prior (uniform, or the learned head with the policy prior), this search run. */
    public Method method() {
        return Method.newBuilder().setPrior(config.gumbel() != null && config.gumbel().policyPrior()
                ? Prior.PRIOR_LEARNED_HEAD : Prior.PRIOR_UNIFORM).setRan(SearchRun.newBuilder()
            .setNodes(nodes).setDeterminizations((int) Math.min(Integer.MAX_VALUE, determinizations))
            .setRootValue(Double.isNaN(rootValue) ? 0f : (float) rootValue)
            .setBudget(budget).setSeed(seed).setSimulations(iterations)
            .setFailed(noDeterminization + rootMismatches + failures).setRollout(config.rollout())
            .setHorizon(config.horizon()).setLeafEvaluation(recordedLeafEvaluation(config))
            .setLeafModel(magicdosa.agent.model.LeafNetwork.fileName())
            .setLeafModelSha256(magicdosa.agent.model.LeafNetwork.sha256())
            .setRootEstimate((float) rootEstimate())
            .setTreeReuse(treeReuse).setInheritedVisits(inheritedVisits)
            .setAlgorithm(config.gumbel() == null ? magicdosa.protocol.v1.SearchAlgorithm.SEARCH_ALGORITHM_UCB1
                : magicdosa.protocol.v1.SearchAlgorithm.SEARCH_ALGORITHM_GUMBEL)
            .setGumbelNoise(config.gumbel() != null && config.gumbel().noise()).setGumbelK(gumbelK)
            .setCVisit(config.gumbel() == null ? 0f : (float) config.gumbel().cVisit())
            .setCScale(config.gumbel() == null ? 0f : (float) config.gumbel().cScale())
            .setQNormalize(config.gumbel() != null && config.gumbel().normalize())
            .setQFloor(config.gumbel() == null ? 0f : (float) config.gumbel().qFloor())
            .setQFloorTree(config.gumbel() == null ? 0f : (float) config.gumbel().qFloorTree())
            .setPriorMix(config.gumbel() == null ? 0f : (float) config.gumbel().priorMix())
            .setCombatLeaf(recordedCombatLeaf(config))
            .setRootArms(ForgeSearchGame.ROOT_ARMS).setCopyKnowledge(ForgeSearchGame.INHERIT_KNOWLEDGE)
            .setNodeKey(nodeKey(config))
            .setLeafView(magicdosa.agent.model.LeafNetwork.fileName().isEmpty() ? magicdosa.protocol.v1.LeafView.LEAF_VIEW_UNSPECIFIED
                : ForgeSearchGame.LEAF_ROOT_VIEW ? magicdosa.protocol.v1.LeafView.LEAF_VIEW_ROOT_SEAT
                : magicdosa.protocol.v1.LeafView.LEAF_VIEW_ASKED_SEAT).setDepthMean((float) depthMean).setDepthMax(depthMax)
            .setTurnPlayout(recordedTurnPlayout())
            .setTurnPlayoutMaxRequests(recordedTurnPlayout() == magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_POLICY
                ? ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS : 0)
            .setTurnPlayoutCutQuiet(recordedTurnPlayout() == magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_POLICY
                && ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS > 0 && ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET)
            .setReducedBudget(reducedBudget()).setFullBudget(fullBudget)
            .setFullBudgetP(randomization == null ? 0f : (float) randomization.fullP())
            .setReducedBudgetFraction(randomization == null ? 0f : (float) randomization.reducedFraction())
            .setCarry(carry).setCarryFirstMultiplier((float) carryFirstMultiplier)
            .setCommonDeals(commonDeals)
            .setLeafValue(MatchValue.ON ? magicdosa.protocol.v1.LeafValue.LEAF_VALUE_MATCH
                : magicdosa.protocol.v1.LeafValue.LEAF_VALUE_GAME)
            .setMatchLeverage(MatchValue.ON ? (float) valueScale : 0f)
            .setDealValues(dealValues)
            .setStopModel(magicdosa.agent.model.StopNet.fileName())
            .setStopModelSha256(magicdosa.agent.model.StopNet.sha256())
            .setStopThreshold(magicdosa.agent.model.StopNet.get() == null ? 0f
                : (float) magicdosa.agent.model.StopNet.get().threshold())
            .setStopMaxRequests(magicdosa.agent.model.StopNet.get() == null ? 0 : ForgeSearchGame.STOP_MAX)
            .setStopByNet(stopCounts[0]).setStopByCap(stopCounts[1]).setStopPlayedOut(stopCounts[2])).build();
    }

    /**
     * Protocol 35: how this search's tree keyed its nodes below the root, as ForgeSearchGame does: tree reuse on (UCB1)
     * by tree reuse's key; reuse off (Gumbel, or the switch) by the node key switch; reuse measured by the raw key.
     */
    static magicdosa.protocol.v1.SearchNodeKey nodeKey(SearchConfig config) {
        TreeReuse.Mode reuse = config.gumbel() != null ? TreeReuse.Mode.OFF : TreeReuse.MODE;
        return switch (reuse) {
            case ON -> magicdosa.protocol.v1.SearchNodeKey.SEARCH_NODE_KEY_REUSE;
            case OFF -> ForgeSearchGame.NODE_KEY_CANONICAL ? magicdosa.protocol.v1.SearchNodeKey.SEARCH_NODE_KEY_CANONICAL
                : magicdosa.protocol.v1.SearchNodeKey.SEARCH_NODE_KEY_RAW;
            default -> magicdosa.protocol.v1.SearchNodeKey.SEARCH_NODE_KEY_RAW;
        };
    }

    /** Protocol 29: the budget randomization gave this root less than its full budget (a value-only decision). */
    public boolean reducedBudget() {
        return budget < fullBudget;
    }

    /**
     * Protocol 39: the turn playout in effect (unspecified without a leaf network, off with the leaf-playout experiment
     * or the switch). With it on, in-turn tree exits never reach the combat leaf.
     */
    public static magicdosa.protocol.v1.TurnPlayout recordedTurnPlayout() {
        if (magicdosa.agent.model.LeafNetwork.fileName().isEmpty()) {
            return magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_UNSPECIFIED;
        }
        return ForgeSearchGame.LEAF_PLAYOUT.isEmpty() && ForgeSearchGame.TURN_PLAYOUT.equals("policy")
            ? magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_POLICY : magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_OFF;
    }

    /** Protocol 22: the combat leaf in effect (off without a leaf network or with the leaf-playout experiment). */
    public static magicdosa.protocol.v1.CombatLeaf recordedCombatLeaf(SearchConfig config) {
        if (magicdosa.agent.model.LeafNetwork.fileName().isEmpty() || !ForgeSearchGame.LEAF_PLAYOUT.isEmpty()) {
            return magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_OFF;
        }
        return switch (ForgeSearchGame.combatLeafSetting(config.horizon())) {
            case "forge-ai" -> magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_FORGE_AI;
            case "random" -> magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_RANDOM;
            // measurement switch without a protocol value yet: recorded as unspecified (a default needs COMBAT_LEAF_POLICY)
            case "policy" -> magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_UNSPECIFIED;
            default -> magicdosa.protocol.v1.CombatLeaf.COMBAT_LEAF_OFF;
        };
    }

    /**
     * How the run's leaves were valued: by the leaf network whenever one is loaded (protocol 16: at the tree exit and at
     * the horizon; protocol 17: the horizon at the turn boundary by default), else by Forge's score as the settings say.
     */
    public static magicdosa.protocol.v1.LeafEvaluation recordedLeafEvaluation(SearchConfig config) {
        return magicdosa.agent.model.LeafNetwork.fileName().isEmpty() ? config.leafEvaluation()
            : ForgeSearchGame.BOUNDARY == ForgeSearchGame.Boundary.ON
                ? magicdosa.protocol.v1.LeafEvaluation.LEAF_EVALUATION_NETWORK_BOUNDARY
                : magicdosa.protocol.v1.LeafEvaluation.LEAF_EVALUATION_NETWORK;
    }

    /** The root step's mean values in its candidates' order ("-" unvisited), for the debug line: q=[0.9395,0.0208]. */
    private String rootQ() {
        if (steps.isEmpty() || steps.get(0).mean() == null) {
            return "[]";
        }
        StringBuilder b = new StringBuilder("[");
        Step s = steps.get(0);
        for (int i = 0; i < s.mean().length; i++) {
            b.append(i == 0 ? "" : ",").append(s.visits()[i] == 0 ? "-" : String.format(java.util.Locale.ROOT, "%.4f", s.mean()[i]));
        }
        return b.append("]").toString();
    }

    @Override
    public String toString() {
        return "search budget=" + budget + (reducedBudget() ? " reduced of " + fullBudget : "") + " (" + config.describe(recordedLeafEvaluation(config)) + ") seed=" + seed + " backedUp=" + determinizations + " noSample="
            + noDeterminization + " rootMismatch=" + rootMismatches + " failures=" + failures + " nodes=" + nodes
            + String.format(java.util.Locale.ROOT, " depth=%.3f/%d depthHist=%s", depthMean, depthMax,
                java.util.Arrays.toString(depthHist).replace(" ", ""))
            + (inheritedVisits > 0 || inheritedNodes > 0 ? " inherited=" + inheritedVisits + "/" + inheritedNodes : "")
            + (carry == magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_UNSPECIFIED ? ""
                : " carry=" + carry.name().replace("CARRY_OUTCOME_", "").toLowerCase(java.util.Locale.ROOT) + "/" + iterations)
            + " value=" + rootValue + " visits=" + java.util.Arrays.toString(visits) + " q=" + rootQ() + " tie=" + rootTie() + (problems.isEmpty() ? "" : " " + problems);
    }

    static final class Builder {
        final SearchConfig config;
        final long seed;
        long budget, iterations, determinizations, noDeterminization, rootMismatches, failures, nodes;
        long inheritedVisits, inheritedNodes;
        boolean carried;
        boolean commonDeals;
        /** {@link SearchGame#valueScale()} of the search (match value: the root's leverage). */
        double valueScale = 1;
        int[] stopCounts = new int[3];

        void valueScale(double s) {
            valueScale = s;
        }

        /** Per-deal values (docs/value-shape.md): all simulations, and by root arm (its representative action). */
        final DealShape deals = new DealShape();
        final Map<String, DealShape> armDeals = new java.util.HashMap<>();
        Map<String, String> rootArms = Map.of();

        /** A backed-up simulation's value {@code v} for the root seat, its root step on {@code arm}. Recording only. */
        void deal(String arm, double v) {
            deals.add(v);
            armDeals.computeIfAbsent(arm, x -> new DealShape()).add(v);
        }
        long fullBudget;
        long depthSum, depthCount;
        int depthMax;
        /** Backed-up simulations by tree steps (index: steps, the last bucket counts that many or more). */
        final long[] depthHist = new long[DEPTH_BUCKETS];

        /** A backed-up simulation's tree steps (its walk's path, the root's steps included). */
        void depth(int steps) {
            depthSum += steps;
            depthCount++;
            depthMax = Math.max(depthMax, steps);
            depthHist[Math.min(steps, DEPTH_BUCKETS - 1)]++;
        }
        BudgetRandomization randomization;
        int gumbelK;
        final Map<String, Integer> problems = new TreeMap<>();

        Builder(SearchConfig config, long seed, int candidates) {
            this.config = config;
            this.seed = seed;
        }

        void rootMismatch(String why) {
            rootMismatches++;
            note(why);
        }

        void failure(String why) {
            failures++;
            note(why);
        }

        private void note(String why) {
            if (problems.size() < 8 || problems.containsKey(why)) {
                problems.merge(why, 1, Integer::sum);
            }
        }

        SearchResult build(long[] visits, double rootValue, List<Step> steps) {
            return new SearchResult(this, visits, rootValue, steps);
        }
    }
}
