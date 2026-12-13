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
 * <p>{@code -Dmagicdosa.sideboard=random|none}, default {@code none} (the main 60 in every game, answered by the pregame
 * rule as an intended delegation, as before). The league loop turns it on for self-play only.
 * {@code -Dmagicdosa.sideboard.maxSwaps} (default 15) caps k.
 */
public final class RandomSideboard {
    /** How agent seats sideboard between games. */
    public enum Mode { NONE, RANDOM }

    public static final Mode MODE = mode(System.getProperty("magicdosa.sideboard", "none"));
    public static final int MAX_SWAPS = Integer.getInteger("magicdosa.sideboard.maxSwaps", 15);

    private static final Method UNIFORM = Method.newBuilder().setPrior(Prior.PRIOR_UNIFORM)
        .setSkipped(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE).build();
    /** Mixed into the request seed, so the plan's numbers are not the random policy's for the same request. */
    private static final long SALT = 0x53696465626F6172L; // "Sideboar"

    static Mode mode(String s) {
        switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "none":
                return Mode.NONE;
            case "random":
                return Mode.RANDOM;
            default:
                throw new IllegalArgumentException("-Dmagicdosa.sideboard=" + s + ": random or none");
        }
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
        DecisionStep.Builder step = DecisionStep.newBuilder().setDecider(Decider.DECIDER_MODEL).setMethod(UNIFORM)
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
        int k = rnd.nextInt(Math.min(Math.max(MAX_SWAPS, 0), side.size()) + 1);
        List<String> ins = pick(side, k, rnd);
        List<String> outs = pick(main, k, rnd);
        TreeMap<String, Integer> target = counts(main);
        outs.forEach(o -> target.merge(o, -1, Integer::sum));
        ins.forEach(i -> target.merge(i, 1, Integer::sum));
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
