package magicdosa.agent.policy;

import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.SearchSkipReason;
import magicdosa.protocol.v1.StepCandidate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * Random sideboarding for self-play (design 학습·평가 "Bo3 매치 처리와 사이드보딩": the match module starts by trying
 * random (in, out) swaps and learns from match results; 12-01 delegation-removal plan F; audit 1214 D1). Before games 2
 * and 3 an agent seat draws a plan from its 75: a number of swaps k, uniform in [0, min(maxSwaps, sideboard size)], then
 * k cards of the registered sideboard and k cards of the registered main deck, each set uniform among the physical
 * cards. The target 60 is the registered main with those k swapped; every game's plan is drawn anew from the registered
 * 75 (game 3 does not build on game 2's). One-for-one swaps of a legal 75 keep 60 cards and never exceed a card's
 * copies in the 75, so the target is always a legal deck by Forge's rules.
 *
 * <p>The adapter asks one swap per request ({@link DecisionType#DECISION_TYPE_SIDEBOARD}, a bundle of steps, pass is
 * "done"), starting from the deck the seat played last ({@code MatchPlayer.current_deck}). Each step takes the next swap
 * from that deck towards the target, then pass. The plan's random numbers come from the bundle's first request seed
 * (the adapter derives it from the game seed and the decision ID), so the same match seed gives the same plan.
 *
 * <p>Recorded as the random policy records its decisions: decided by the model with a uniform prior and no search
 * ({@link SearchSkipReason#SEARCH_SKIP_REASON_NOT_AVAILABLE}); not an intended delegation. Training never uses sideboard
 * rows as policy or value targets (python shards.NOT_PLAY_POLICY / NOT_PLAY_VALUE; the match module learns later).
 *
 * <p>{@code -Dmagicdosa.sideboard=random|model|none}, default {@code none} (the main 60 in every game, answered by the
 * pregame rule as an intended delegation, as before). The league loop turns {@code random} on for self-play only.
 * {@code -Dmagicdosa.sideboard.maxSwaps} (default 15) caps k.
 *
 * <p>{@code model} (docs/sideboard-learning.md, not on anywhere yet): the match module's matchup model
 * ({@link magicdosa.agent.model.SideboardModel}, {@code -Dmagicdosa.sideboard.model}) picks the target 60. Starting from
 * the registered main it takes, one swap at a time, the (in, out) pair with the highest predicted match value, while it
 * raises the value and at most k_max swaps. With probability {@code -Dmagicdosa.sideboard.explore} (default 0.2, from the
 * same seed) the plan is a random one as above instead, so the model keeps seeing plans it would not choose. A model
 * plan is recorded with the learned prior, an exploring one with the uniform prior.
 *
 * <p>With {@code -Dmagicdosa.sideboard.pregame} (off by default; magicdosa.agent.shadow.SideboardStart) the model's
 * values get the plan's game-start effect added (each card's marginal effect on the value network's game-start value,
 * the mulligan table's way, summed over the plan, times {@code -Dmagicdosa.sideboard.pregameWeight}).
 */
public final class RandomSideboard {
    /** How agent seats sideboard between games. */
    public enum Mode { NONE, RANDOM, MODEL }

    public static final Mode MODE = mode(System.getProperty("magicdosa.sideboard", "none"));
    public static final int MAX_SWAPS = Integer.getInteger("magicdosa.sideboard.maxSwaps", 15);
    /** Under {@link Mode#MODEL}: the share of plans drawn at random instead of the model's. */
    public static final double EXPLORE = explore(System.getProperty("magicdosa.sideboard.explore", "0.2"));

    private static final Method UNIFORM = Method.newBuilder().setPrior(Prior.PRIOR_UNIFORM)
        .setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE).build();
    private static final Method LEARNED = Method.newBuilder().setPrior(Prior.PRIOR_LEARNED_HEAD)
        .setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE).build();
    /** Mixed into the request seed, so the plan's numbers are not the random policy's for the same request. */
    private static final long SALT = 0x53696465626F6172L; // "Sideboar"

    static Mode mode(String s) {
        switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "none":
                return Mode.NONE;
            case "random":
                return Mode.RANDOM;
            case "model":
                return Mode.MODEL;
            default:
                throw new IllegalArgumentException("-Dmagicdosa.sideboard=" + s + ": random, model or none");
        }
    }

    static double explore(String s) {
        double e = Double.parseDouble(s.trim());
        if (!(e >= 0 && e <= 1)) {
            throw new IllegalArgumentException("-Dmagicdosa.sideboard.explore=" + s + ": a share in [0, 1]");
        }
        return e;
    }

    /** Scores candidate 60s for the model mode: P(win the match) per play (SideboardModel in production). */
    public interface Scorer {
        float[] matchValues(Map<String, Integer> myMain, List<Map<String, Integer>> plays, Map<String, Integer> oppMain,
                            float[] context);
    }

    /**
     * The game-start term for the model mode: a plan's added value (the sum of its cards' marginal effects), computed once
     * per sideboarding request bundle from the request. Null: none.
     */
    public interface StartTerm {
        /** For this request: a function of (registered main, play) giving the value to add, or null when unavailable. */
        java.util.function.BiFunction<Map<String, Integer>, Map<String, Integer>, Double> of(DecisionRequest r,
            Map<String, Integer> main, Map<String, Integer> sideboard);
    }

    /** Null: random plans (Mode.RANDOM). Otherwise the model mode with this scorer and exploration share. */
    private final Scorer scorer;
    private final StartTerm start;
    /** Whether the current bundle's model plan had the game-start term. */
    private boolean withStart;
    private final double explore;
    /** Whether the current bundle's plan is the model's (false: random or exploring). */
    private boolean byModel;

    /** Random sideboarding. */
    public RandomSideboard() {
        this(null, 0);
    }

    /** The model mode: plans by {@code scorer}, a random one with probability {@code explore}. */
    public RandomSideboard(Scorer scorer, double explore) {
        this(scorer, explore, null);
    }

    /** The model mode with the game-start term {@code start} (null: none). */
    public RandomSideboard(Scorer scorer, double explore, StartTerm start) {
        this.scorer = scorer;
        this.explore = explore;
        this.start = start;
    }

    /** Whether the current bundle's model plan added the game-start term. */
    public boolean withStart() {
        return withStart;
    }

    /** Whether the current bundle's plan was chosen by the model (not random, not exploring). */
    public boolean byModel() {
        return byModel;
    }

    /** The bundle the plan belongs to, the plan's swaps (in, out oracle IDs) and the next one to make. */
    private long bundle = -1;
    private List<String[]> swaps = List.of();
    private int next;
    /** The plan's number of swaps against the registered main (k), for the record. */
    private int planned;

    /** The swaps the current bundle's plan makes (in, out), for tests and diagnostics. */
    public List<String[]> swaps() {
        return Collections.unmodifiableList(swaps);
    }

    /** k of the current bundle's plan: swaps against the registered main deck. */
    public int planned() {
        return planned;
    }

    /** One step of the sideboarding bundle: the plan's next swap, or pass once it is done. */
    public DecisionResponse decide(DecisionRequest r) {
        if (r.getType() != DecisionType.DECISION_TYPE_SIDEBOARD) {
            throw new IllegalArgumentException("not a sideboard request: " + r.getType());
        }
        long id = r.hasBundle() ? r.getBundle().getId() : r.getDecisionId();
        if (id != bundle || (r.hasBundle() && r.getBundle().getStep() == 1)) {
            plan(r);
            bundle = id;
        }
        int pick = -1;
        if (next < swaps.size()) {
            String[] s = swaps.get(next);
            for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                Candidate c = r.getCandidates(i);
                if (c.hasSideboardSwap() && c.getSideboardSwap().getInOracleId().equals(s[0])
                        && c.getSideboardSwap().getOutOracleId().equals(s[1])) {
                    pick = i;
                }
            }
            if (pick < 0) {
                // the adapter offers every (in, out) pair of the deck as changed so far: the plan and the deck disagree
                throw new IllegalStateException("random sideboard: swap " + s[0] + " for " + s[1]
                    + " is not among the " + r.getCandidatesCount() + " candidates (step " + (next + 1) + ")");
            }
            next++;
        } else {
            for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                if (r.getCandidates(i).hasPass()) {
                    pick = i;
                }
            }
            if (pick < 0) {
                throw new IllegalStateException("random sideboard: no pass candidate");
            }
        }
        DecisionStep.Builder step = DecisionStep.newBuilder().setDecider(Decider.DECIDER_MODEL)
            .setMethod(byModel ? LEARNED : UNIFORM)
            .setChosen(pick);
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            step.addCandidates(StepCandidate.newBuilder().setIndex(i));
        }
        return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId())
            .addChosen(pick).addSteps(step).build();
    }

    private void plan(DecisionRequest r) {
        int seat = r.getSeat();
        MatchPlayer me = null;
        for (MatchPlayer mp : r.getObservation().getMatch().getPlayersList()) {
            if (mp.getSeat() == seat) {
                me = mp;
            }
        }
        if (me == null) {
            throw new IllegalStateException("random sideboard: no match context for seat " + seat);
        }
        List<String> main = expand(me.getMainList());
        List<String> side = expand(me.getSideboardList());
        List<String> current = me.getCurrentDeckCount() > 0 ? expand(me.getCurrentDeckList()) : new ArrayList<>(main);
        SplittableRandom rnd = new SplittableRandom(r.getSeed() ^ SALT);
        int kMax = Math.min(Math.max(MAX_SWAPS, 0), side.size());
        // the model mode draws its exploration coin first; random mode draws nothing extra (its plans stay as before)
        byModel = scorer != null && !(rnd.nextDouble() < explore);
        withStart = false;
        TreeMap<String, Integer> target;
        int k;
        if (byModel) {
            MatchPlayer opp = null;
            for (MatchPlayer mp : r.getObservation().getMatch().getPlayersList()) {
                if (mp.getSeat() != seat) {
                    opp = mp;
                }
            }
            if (opp == null) {
                throw new IllegalStateException("model sideboard: no opponent in the match context");
            }
            java.util.function.BiFunction<Map<String, Integer>, Map<String, Integer>, Double> add =
                start == null ? null : start.of(r, counts(main), counts(side));
            withStart = add != null;
            target = greedy(counts(main), counts(side), counts(expand(opp.getMainList())), context(r, me, opp), kMax, add);
            k = (int) diffSize(counts(main), target);
        } else {
            k = rnd.nextInt(kMax + 1);
            List<String> ins = pick(side, k, rnd);
            List<String> outs = pick(main, k, rnd);
            target = counts(main);
            outs.forEach(o -> target.merge(o, -1, Integer::sum));
            ins.forEach(i -> target.merge(i, 1, Integer::sum));
        }
        TreeMap<String, Integer> now = counts(current);
        // from the deck played last to the target: what the target has more of comes in, what it has less of goes out
        List<String> in = new ArrayList<>(), out = new ArrayList<>();
        java.util.TreeSet<String> names = new java.util.TreeSet<>(target.keySet());
        names.addAll(now.keySet());
        for (String n : names) {
            int d = target.getOrDefault(n, 0) - now.getOrDefault(n, 0);
            for (int j = 0; j < d; j++) {
                in.add(n);
            }
            for (int j = 0; j < -d; j++) {
                out.add(n);
            }
        }
        if (in.size() != out.size()) {
            throw new IllegalStateException("random sideboard: the deck played last (" + current.size()
                + " cards) and the target (" + main.size() + ") differ in size");
        }
        List<String[]> plan = new ArrayList<>();
        for (int j = 0; j < in.size(); j++) {
            plan.add(new String[] {in.get(j), out.get(j)});
        }
        this.swaps = plan;
        this.next = 0;
        this.planned = k;
    }

    /**
     * The model's target: from the registered main, the single (in, out) swap with the highest match value, repeated
     * while it raises the value, at most {@code kMax} swaps. Ties go to the first pair in oracle-ID order.
     */
    private TreeMap<String, Integer> greedy(TreeMap<String, Integer> main, TreeMap<String, Integer> side,
                                            TreeMap<String, Integer> oppMain, float[] context, int kMax,
                                            java.util.function.BiFunction<Map<String, Integer>, Map<String, Integer>, Double> add) {
        TreeMap<String, Integer> all = new TreeMap<>(main);
        side.forEach((c, n) -> all.merge(c, n, Integer::sum));
        TreeMap<String, Integer> target = new TreeMap<>(main);
        double best = scorer.matchValues(main, List.of(target), oppMain, context)[0];
        for (int step = 0; step < kMax; step++) {
            List<Map<String, Integer>> plays = new ArrayList<>();
            for (String in : all.keySet()) {
                if (all.get(in) - target.getOrDefault(in, 0) <= 0) {
                    continue;
                }
                for (String out : target.keySet()) {
                    if (out.equals(in) || target.get(out) <= 0) {
                        continue;
                    }
                    TreeMap<String, Integer> t = new TreeMap<>(target);
                    t.merge(in, 1, Integer::sum);
                    t.merge(out, -1, Integer::sum);
                    if (t.get(out) == 0) {
                        t.remove(out);
                    }
                    plays.add(t);
                }
            }
            if (plays.isEmpty()) {
                break;
            }
            float[] raw = scorer.matchValues(main, plays, oppMain, context);
            double[] v = new double[raw.length];
            for (int i = 0; i < raw.length; i++) {
                v[i] = raw[i] + (add == null ? 0 : add.apply(main, plays.get(i)));
            }
            int arg = -1;
            for (int i = 0; i < v.length; i++) {
                if (v[i] > best && (arg < 0 || v[i] > v[arg])) {
                    arg = i;
                }
            }
            if (arg < 0) {
                break;
            }
            best = v[arg];
            target = new TreeMap<>(plays.get(arg));
        }
        return target;
    }

    /** Copies {@code b} has more of than {@code a} (the swaps between two 60s). */
    private static long diffSize(Map<String, Integer> a, Map<String, Integer> b) {
        long d = 0;
        for (Map.Entry<String, Integer> e : b.entrySet()) {
            d += Math.max(0, e.getValue() - a.getOrDefault(e.getKey(), 0));
        }
        return d;
    }

    /**
     * The model's context: game 2, game 3, my games won, the opponent's, on the play (0.5 while the starting seat is not
     * known, which it is not yet while sideboarding).
     */
    static float[] context(DecisionRequest r, MatchPlayer me, MatchPlayer opp) {
        var m = r.getObservation().getMatch();
        int g = m.getGameNumber();
        float play = m.hasStartingSeat() ? (m.getStartingSeat() == me.getSeat() ? 1f : 0f) : 0.5f;
        return new float[] {g == 2 ? 1 : 0, g == 3 ? 1 : 0, me.getGamesWon(), opp.getGamesWon(), play};
    }

    /** k of {@code cards} chosen uniformly (partial Fisher-Yates), in the list's order of choice. */
    private static List<String> pick(List<String> cards, int k, SplittableRandom rnd) {
        List<String> a = new ArrayList<>(cards);
        for (int i = 0; i < k; i++) {
            int j = i + rnd.nextInt(a.size() - i);
            Collections.swap(a, i, j);
        }
        return new ArrayList<>(a.subList(0, k));
    }

    /** One entry per physical card, in oracle ID order. */
    static List<String> expand(List<CardCount> counts) {
        TreeMap<String, Integer> m = new TreeMap<>();
        counts.forEach(c -> m.merge(c.getOracleId(), c.getCount(), Integer::sum));
        List<String> out = new ArrayList<>();
        m.forEach((k, v) -> {
            for (int i = 0; i < v; i++) {
                out.add(k);
            }
        });
        return out;
    }

    private static TreeMap<String, Integer> counts(List<String> cards) {
        TreeMap<String, Integer> m = new TreeMap<>();
        cards.forEach(c -> m.merge(c, 1, Integer::sum));
        return m;
    }
}
