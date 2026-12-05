package magicdosa.agent.search;

import magicdosa.protocol.v1.LeafEvaluation;
import magicdosa.protocol.v1.RolloutPolicy;
import magicdosa.protocol.v1.SearchHorizon;

import java.util.List;

/**
 * Settings of one IS-MCTS run (3단계 기획 쟁점 1·2·5). The budget is a number of simulations, never time (design:
 * 탐색 "예산은 시간이 아니라 노드 수"): each simulation adds at most one tree node, so the tree never has more nodes
 * than the budget.
 *
 * @param budget          simulations per decision when {@code perCandidate} is 0 (a fixed budget)
 * @param exploration     UCB exploration constant (rewards are in [0, 1])
 * @param opponentInTree  the other seat's decisions are tree nodes split by its own information (decision 1, 11-15);
 *                        false hands them to the rollout policy (the switch to compare when the budget runs short)
 * @param wideningMin     progressive widening (decision 2, 11-16): a node with more available actions than this
 *                        considers only its first {@code max(wideningMin, ceil(wideningC * visits^wideningAlpha))}
 *                        actions in a per-node random order; 0 turns widening off
 * @param wideningC       see {@code wideningMin}
 * @param wideningAlpha   see {@code wideningMin}
 * @param perCandidate    the budget by root (2026-11-25 planning decision): simulations per root action; a root with
 *                        n actions gets {@code n * perCandidate * multiplier} simulations (1x = 12 per candidate, 2x and
 *                        4x multiply it); 0 uses the fixed {@code budget}
 * @param multiplier      see {@code perCandidate}
 * @param rollout         who plays a simulation once it leaves the tree (2026-11-26 user decision): plain Forge AI
 *                        controllers ({@link RolloutPolicy#ROLLOUT_POLICY_PLAIN_FORGE_AI}, the default, a temporary
 *                        early-stage choice until the network evaluates leaves) or the decision layer delegating to
 *                        Forge AI ({@link RolloutPolicy#ROLLOUT_POLICY_LAYER})
 * @param horizon         where a simulation stops when the game has not ended (temporary default for speed, 2026-11-26 user
 *                        decision, to be switched off later: the start of the next turn,
 *                        {@link SearchHorizon#SEARCH_HORIZON_NEXT_TURN}; the policy setting is the root seat's next turn)
 * @param leafEvaluation  how a simulation's last state is valued without a network (temporary default for speed, 2026-11-26
 *                        user decision, to be switched off later: Forge's score of the board as it stands,
 *                        {@link LeafEvaluation#LEAF_EVALUATION_FORGE_STATIC}; the policy setting adds Forge's simulation of
 *                        the coming combat)
 * @param networkAlone    gate 1 since 2026-11-27 ("does search beat the net"): a decision the search would take is answered
 *                        by the leaf network's policy head instead (its most probable action, no simulation); everything
 *                        else (the shadow, what goes to Forge AI) stays as with search, so only the root answer differs
 * @param gumbel          Gumbel search (2026-11-28 user directive "Gumbel v2"; Danihelka et al., ICLR 2022): sequential
 *                        halving at the root, the completed-Q improved policy below it; null: UCB1 (comparison switch,
 *                        {@code -Dmagicdosa.search.algorithm=ucb1})
 */
public record SearchConfig(long budget, double exploration, boolean opponentInTree, int wideningMin, double wideningC,
                           double wideningAlpha, int perCandidate, int multiplier, RolloutPolicy rollout,
                           SearchHorizon horizon, LeafEvaluation leafEvaluation, boolean networkAlone, Gumbel gumbel) {

    public SearchConfig {
        if (budget < 1) {
            throw new IllegalArgumentException("budget must be at least 1 simulation: " + budget);
        }
        if (exploration < 0 || wideningMin < 0 || wideningC <= 0 || wideningAlpha <= 0 || wideningAlpha > 1
                || perCandidate < 0 || multiplier < 1
                || (rollout != RolloutPolicy.ROLLOUT_POLICY_LAYER && rollout != RolloutPolicy.ROLLOUT_POLICY_PLAIN_FORGE_AI)
                || !HORIZONS.contains(horizon) || !LEAF_EVALUATIONS.contains(leafEvaluation)) {
            throw new IllegalArgumentException("bad search settings");
        }
    }

    /** A fixed budget of {@code budget} simulations per decision. */
    public SearchConfig(long budget, double exploration, boolean opponentInTree, int wideningMin, double wideningC,
                        double wideningAlpha) {
        this(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, 0, 1, DEFAULT_ROLLOUT, DEFAULT_HORIZON,
            DEFAULT_LEAF_EVALUATION, false, Gumbel.fromSystemProperties());
    }

    /**
     * Gumbel search settings (2026-11-28 directive): {@code noise} draws Gumbel(0, 1) noise at the root (self-play) or
     * not (evaluation and gates: top-k by the prior logits only, ties by the seed); {@code maxK} root candidates at most
     * enter sequential halving; {@code cVisit}, {@code cScale}: sigma(q) = (cVisit + max_b N(b)) * cScale * q, the same
     * as python/magicdosa/targets.py; {@code normalize}: sigma of the children's min-max stretched q_hat (default on).
     * {@code policyPrior} (2026-11-30 directive "preliminary gen0" item 4, {@code -Dmagicdosa.search.prior=policy}):
     * the prior logits are the leaf network's policy head (log of its softmax) at the root and at every tree node;
     * false (the default, {@code uniform}) keeps them all 0, the search as before the switch.
     * {@code qFloor} (2026-12-03 user decision, protocol 33, {@code -Dmagicdosa.search.qFloor}): the floor of the min-max
     * normalizer (GumbelMath) where the root's answer is picked: sequential halving, the final answer and the answers of
     * the later steps. {@code qFloorTree} ({@code -Dmagicdosa.search.qFloorTree}): the same floor in the completed-Q
     * selection below the root. qFloor defaults to {@link #Q_FLOOR} since 2026-12-05 (search-noise study, user "고쳐":
     * the plain stretch let a deterministic value edge of a few thousandths, below the leaf network's resolution, beat
     * the prior; docs/search.md "Normalizer floor at the root"); {@code -Dmagicdosa.search.qFloor=0} is the old search.
     * qFloorTree stays 0 (the plain stretch) by default.
     * {@code priorMix} (2026-12-05 user decision "탐색 보장", protocol 39, {@code -Dmagicdosa.search.priorMix}): with the
     * policy prior, the root's prior is (1 - priorMix) x the policy head + priorMix x uniform over the root's arms, so
     * moves imitation cannot teach (Forge AI never plays them) still get a real share of the root's prior. 0.2 by
     * default with {@code prior=policy}; only with the policy prior (the uniform prior has nothing to mix). The root
     * only: nodes below it and later steps keep the plain policy head.
     */
    public record Gumbel(boolean noise, int maxK, double cVisit, double cScale, boolean normalize, boolean policyPrior,
                         double qFloor, double qFloorTree, double priorMix) {
        public Gumbel {
            if (maxK < 1 || cVisit < 0 || cScale <= 0 || !(qFloor >= 0) || !(qFloorTree >= 0)
                || Double.isInfinite(qFloor) || Double.isInfinite(qFloorTree) || !(priorMix >= 0 && priorMix <= 1)
                || (priorMix > 0 && !policyPrior)) {
                throw new IllegalArgumentException("bad Gumbel settings");
            }
        }

        /** No prior mix (the policy head as it is, or the uniform prior). */
        public Gumbel(boolean noise, int maxK, double cVisit, double cScale, boolean normalize, boolean policyPrior,
                      double qFloor, double qFloorTree) {
            this(noise, maxK, cVisit, cScale, normalize, policyPrior, qFloor, qFloorTree, 0);
        }

        /** No floor (the plain min-max stretch everywhere). */
        public Gumbel(boolean noise, int maxK, double cVisit, double cScale, boolean normalize, boolean policyPrior) {
            this(noise, maxK, cVisit, cScale, normalize, policyPrior, 0, 0);
        }

        /** A uniform prior (logits all 0). */
        public Gumbel(boolean noise, int maxK, double cVisit, double cScale, boolean normalize) {
            this(noise, maxK, cVisit, cScale, normalize, false);
        }

        /** The same settings with the policy-head prior on or off (off drops the prior mix). */
        public Gumbel withPolicyPrior(boolean on) {
            return new Gumbel(noise, maxK, cVisit, cScale, normalize, on, qFloor, qFloorTree, on ? priorMix : 0);
        }

        /** The same settings with the normalizer floors {@code root} (root answers) and {@code tree} (below the root). */
        public Gumbel withQFloor(double root, double tree) {
            return new Gumbel(noise, maxK, cVisit, cScale, normalize, policyPrior, root, tree, priorMix);
        }

        /** The same settings with the root prior's uniform share {@code mix} (the policy prior only). */
        public Gumbel withPriorMix(double mix) {
            return new Gumbel(noise, maxK, cVisit, cScale, normalize, policyPrior, qFloor, qFloorTree, mix);
        }

        /**
         * The default floor of the root's min-max normalizer (2026-12-05, search-noise-1205.md): a Q spread under it is
         * stretched to spread / Q_FLOOR of sigma's range, a spread of Q_FLOOR or more as before.
         */
        public static final double Q_FLOOR = 0.05;

        /** The default uniform share of the root's prior with the policy prior (2026-12-05 user decision: start at 20%). */
        public static final double PRIOR_MIX = 0.2;

        public static final double C_VISIT = GumbelMath.C_VISIT, C_SCALE = GumbelMath.C_SCALE;
        public static final int MAX_K = 16;

        /**
         * From {@code magicdosa.search.algorithm} (gumbel, the default, or ucb1: null), {@code .gumbelNoise} (default
         * false: evaluation and gates; self-play sets true), {@code .gumbelK}, {@code .cVisit}, {@code .cScale},
         * {@code .gumbelNormalize} (default true), {@code .prior} (uniform, the default, or policy), {@code .qFloor}
         * (default {@link #Q_FLOOR}; 0 the old plain stretch) and {@code .qFloorTree} (default 0), {@code .priorMix} (with
         * prior=policy; default {@link #PRIOR_MIX}).
         */
        public static Gumbel fromSystemProperties() {
            String a = System.getProperty("magicdosa.search.algorithm", "gumbel");
            boolean policy = priorIsPolicy(System.getProperty("magicdosa.search.prior", "uniform"));
            if (a.equals("ucb1")) {
                if (policy) {
                    throw new IllegalArgumentException("magicdosa.search.prior=policy needs the Gumbel search, not ucb1");
                }
                return null;
            }
            if (!a.equals("gumbel")) {
                throw new IllegalArgumentException("magicdosa.search.algorithm: gumbel or ucb1, not " + a);
            }
            return new Gumbel(Boolean.getBoolean("magicdosa.search.gumbelNoise"),
                Integer.getInteger("magicdosa.search.gumbelK", MAX_K),
                Double.parseDouble(System.getProperty("magicdosa.search.cVisit", Double.toString(C_VISIT))),
                Double.parseDouble(System.getProperty("magicdosa.search.cScale", Double.toString(C_SCALE))),
                Boolean.parseBoolean(System.getProperty("magicdosa.search.gumbelNormalize", "true")), policy,
                Double.parseDouble(System.getProperty("magicdosa.search.qFloor", Double.toString(Q_FLOOR))),
                Double.parseDouble(System.getProperty("magicdosa.search.qFloorTree", "0")),
                policy ? Double.parseDouble(System.getProperty("magicdosa.search.priorMix", Double.toString(PRIOR_MIX))) : 0);
        }

        /** "uniform" (false) or "policy" (true); anything else is refused. */
        public static boolean priorIsPolicy(String name) {
            return switch (name) {
                case "uniform" -> false;
                case "policy" -> true;
                default -> throw new IllegalArgumentException("magicdosa.search.prior: uniform or policy, not " + name);
            };
        }
    }

    /** The same settings with another search algorithm: Gumbel settings, or null for UCB1. */
    public SearchConfig withGumbel(Gumbel g) {
        return new SearchConfig(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, perCandidate,
            multiplier, rollout, horizon, leafEvaluation, networkAlone, g);
    }

    /** Simulations for a root with {@code actions} actions (its first step's candidates and "done"). */
    public long budgetFor(int actions) {
        return perCandidate == 0 ? budget : Math.max(1L, (long) actions * perCandidate * multiplier);
    }

    /** The budget by root: {@code perCandidate} simulations per root action, times {@code multiplier}. */
    public SearchConfig perCandidate(int simulationsPerAction, int times) {
        return new SearchConfig(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha,
            simulationsPerAction, times, rollout, horizon, leafEvaluation, networkAlone, gumbel);
    }

    /** The default rollout policy (2026-11-26 user decision, early stage only). */
    public static final RolloutPolicy DEFAULT_ROLLOUT = RolloutPolicy.ROLLOUT_POLICY_PLAIN_FORGE_AI;
    /** The temporary default horizon, for speed (2026-11-26 user decision; to be switched off later). */
    public static final SearchHorizon DEFAULT_HORIZON = SearchHorizon.SEARCH_HORIZON_NEXT_TURN;
    /** The temporary default leaf evaluation, for speed (2026-11-26 user decision; to be switched off later). */
    public static final LeafEvaluation DEFAULT_LEAF_EVALUATION = LeafEvaluation.LEAF_EVALUATION_FORGE_STATIC;

    private static final List<SearchHorizon> HORIZONS = List.of(SearchHorizon.SEARCH_HORIZON_OWN_TURN,
        SearchHorizon.SEARCH_HORIZON_NEXT_TURN, SearchHorizon.SEARCH_HORIZON_NONE);
    private static final List<LeafEvaluation> LEAF_EVALUATIONS = List.of(LeafEvaluation.LEAF_EVALUATION_FORGE_COMBAT,
        LeafEvaluation.LEAF_EVALUATION_FORGE_STATIC);

    /** "12 per candidate x4" or "budget 40", the rollout policy, the horizon and the leaf evaluation. */
    public String describe() {
        return describe(leafEvaluation);
    }

    /**
     * {@link #describe()} naming the leaf evaluation the run used: the leaf network's when a model is loaded
     * ({@code SearchResult.recordedLeafEvaluation}), where {@link #leafEvaluation} only says what a run without one uses.
     */
    public String describe(LeafEvaluation used) {
        if (networkAlone) {
            return "network alone (the leaf network's policy head at every search root)";
        }
        return (perCandidate == 0 ? "budget " + budget : perCandidate + " per candidate x" + multiplier) + ", rollout "
            + rolloutName(rollout) + ", horizon " + horizonName(horizon) + ", leaf " + leafName(used)
            + (gumbel == null ? ", ucb1" : ", gumbel k" + gumbel.maxK() + (gumbel.noise() ? " noise" : "")
                + " cVisit " + gumbel.cVisit() + " cScale " + gumbel.cScale() + (gumbel.normalize() ? " normalized" : "")
                + (gumbel.policyPrior() ? " policy prior" + (gumbel.priorMix() > 0 ? " mix " + gumbel.priorMix() : "") : "")
                + (gumbel.qFloor() > 0 ? " qFloor " + gumbel.qFloor() : "")
                + (gumbel.qFloorTree() > 0 ? " qFloorTree " + gumbel.qFloorTree() : ""));
    }

    /** "own-turn", "next-turn" or "none". */
    public static String horizonName(SearchHorizon h) {
        return h.name().substring("SEARCH_HORIZON_".length()).toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    /** The horizon named "own-turn", "next-turn" or "none" (protocol 23: no turn cut, 2026-11-29 directive item 3). */
    public static SearchHorizon horizonNamed(String name) {
        for (SearchHorizon h : HORIZONS) {
            if (horizonName(h).equals(name)) {
                return h;
            }
        }
        throw new IllegalArgumentException("unknown horizon " + name + " (own-turn, next-turn, none)");
    }

    /** "forge-combat" or "forge-static". */
    public static String leafName(LeafEvaluation e) {
        return e.name().substring("LEAF_EVALUATION_".length()).toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    /** The leaf evaluation named "forge-combat" or "forge-static". */
    public static LeafEvaluation leafNamed(String name) {
        for (LeafEvaluation e : LEAF_EVALUATIONS) {
            if (leafName(e).equals(name)) {
                return e;
            }
        }
        throw new IllegalArgumentException("unknown leaf evaluation " + name + " (forge-combat, forge-static)");
    }

    /** "layer" or "plain-forge-ai". */
    public static String rolloutName(RolloutPolicy p) {
        return p.name().substring("ROLLOUT_POLICY_".length()).toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    /** The policy named "layer" or "plain-forge-ai". */
    public static RolloutPolicy rolloutNamed(String name) {
        for (RolloutPolicy p : List.of(RolloutPolicy.ROLLOUT_POLICY_LAYER, RolloutPolicy.ROLLOUT_POLICY_PLAIN_FORGE_AI)) {
            if (rolloutName(p).equals(name)) {
                return p;
            }
        }
        throw new IllegalArgumentException("unknown rollout policy " + name + " (layer, plain-forge-ai)");
    }

    public SearchConfig withRollout(RolloutPolicy p) {
        return new SearchConfig(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, perCandidate,
            multiplier, p, horizon, leafEvaluation, networkAlone, gumbel);
    }

    public SearchConfig withHorizon(SearchHorizon h) {
        return new SearchConfig(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, perCandidate,
            multiplier, rollout, h, leafEvaluation, networkAlone, gumbel);
    }

    public SearchConfig withNetworkAlone(boolean alone) {
        return new SearchConfig(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, perCandidate,
            multiplier, rollout, horizon, leafEvaluation, alone, gumbel);
    }

    public SearchConfig withLeafEvaluation(LeafEvaluation e) {
        return new SearchConfig(budget, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, perCandidate,
            multiplier, rollout, horizon, e, networkAlone, gumbel);
    }

    /** Phase-3 defaults with the given budget (UCB constant sqrt(2), opponent in the tree, widening past 20 actions). */
    public static SearchConfig of(long budget) {
        return new SearchConfig(budget, Math.sqrt(2), true, 20, 2.0, 0.5);
    }

    public SearchConfig withBudget(long b) {
        return new SearchConfig(b, exploration, opponentInTree, wideningMin, wideningC, wideningAlpha, perCandidate, multiplier, rollout,
            horizon, leafEvaluation, networkAlone, gumbel);
    }

    public SearchConfig withOpponentInTree(boolean in) {
        return new SearchConfig(budget, exploration, in, wideningMin, wideningC, wideningAlpha, perCandidate, multiplier, rollout,
            horizon, leafEvaluation, networkAlone, gumbel);
    }

    /**
     * Settings from system properties ({@code magicdosa.search.budget}, {@code .exploration}, {@code .opponentInTree},
     * {@code .wideningMin}, {@code .wideningC}, {@code .wideningAlpha}, {@code .rollout}: layer or plain-forge-ai, {@code .horizon}: own-turn or next-turn, {@code .leafEval}:
     * forge-combat or forge-static) over
     * {@link #of(long)}.
     */
    public static SearchConfig fromSystemProperties(long defaultBudget) {
        SearchConfig d = of(Long.getLong("magicdosa.search.budget", defaultBudget));
        return new SearchConfig(d.budget,
            Double.parseDouble(System.getProperty("magicdosa.search.exploration", Double.toString(d.exploration))),
            Boolean.parseBoolean(System.getProperty("magicdosa.search.opponentInTree", Boolean.toString(d.opponentInTree))),
            Integer.getInteger("magicdosa.search.wideningMin", d.wideningMin),
            Double.parseDouble(System.getProperty("magicdosa.search.wideningC", Double.toString(d.wideningC))),
            Double.parseDouble(System.getProperty("magicdosa.search.wideningAlpha", Double.toString(d.wideningAlpha))),
            0, 1, rolloutNamed(System.getProperty("magicdosa.search.rollout", rolloutName(d.rollout))),
            horizonNamed(System.getProperty("magicdosa.search.horizon", horizonName(d.horizon))),
            leafNamed(System.getProperty("magicdosa.search.leafEval", leafName(d.leafEvaluation))), false, d.gumbel);
    }
}
