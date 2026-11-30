package magicdosa.agent.search;

import java.util.SplittableRandom;

/**
 * Playout cap randomization for self-play (2026-11-30 user directive "처리량" item 3; KataGo's playout cap
 * randomization, planning doc "탐색 예산 배분과 속도"). Per searched decision, with probability {@code fullP} the search
 * gets its full budget (candidates x 12 x multiplier, {@link SearchConfig#budgetFor}); otherwise a reduced budget,
 * {@code reducedFraction} of the full one but never below {@link #floor} (what Gumbel sequential halving needs). A
 * reduced-budget decision is recorded as such (protocol 29 {@code SearchRun.reduced_budget}, shard search_status 4) and
 * trains the value head only, never the policy.
 *
 * <p>Off by default: without {@code -Dmagicdosa.search.fullBudgetP} every decision gets the full budget, exactly as
 * before. Gates, promotion, benchmarks and acceptance never turn it on (the league loop refuses the properties there).
 *
 * <p>The draw is from the decision's own search seed (its own stream, salted, so the simulations' draws do not change),
 * never from a clock or a shared generator: the same seed gives the same assignment. A decision where the confirmed-kill
 * checker finds a kill always gets the full budget ({@link #budget}'s {@code forceFull}).
 */
public record BudgetRandomization(double fullP, double reducedFraction) {

    /** The directive's starting values (another session measures the right ones; both are settings). */
    public static final double START_FULL_P = 0.25, START_REDUCED_FRACTION = 0.25;

    /** Salt of the assignment's stream (the search seed's other streams use other salts). */
    static final long SALT = 0x4275646765744361L; // "BudgetCa"

    public BudgetRandomization {
        if (!(fullP >= 0 && fullP <= 1) || !(reducedFraction > 0 && reducedFraction <= 1)) {
            throw new IllegalArgumentException("budget randomization: fullBudgetP in [0, 1], reducedBudgetFraction in (0, 1]: "
                + fullP + ", " + reducedFraction);
        }
    }

    /**
     * From {@code magicdosa.search.fullBudgetP} and {@code magicdosa.search.reducedBudgetFraction}: null (off, the
     * default) unless {@code fullBudgetP} is set; {@code reducedBudgetFraction} alone is refused (a setting with no
     * effect would hide a typo), and so is a fraction without p.
     */
    public static BudgetRandomization fromSystemProperties() {
        String p = System.getProperty("magicdosa.search.fullBudgetP");
        String f = System.getProperty("magicdosa.search.reducedBudgetFraction");
        if (p == null) {
            if (f != null) {
                throw new IllegalArgumentException("magicdosa.search.reducedBudgetFraction needs magicdosa.search.fullBudgetP");
            }
            return null;
        }
        return new BudgetRandomization(Double.parseDouble(p), f == null ? START_REDUCED_FRACTION : Double.parseDouble(f));
    }

    /** The JVM's setting (read once). */
    public static final BudgetRandomization SETTING = fromSystemProperties();

    /**
     * The fewest simulations Gumbel sequential halving needs with {@code arms} root arms (after root-arm grouping):
     * k = min(maxK, arms) candidates enter, R = ceil(log2 k) phases, phase r keeps m_r = ceil(k / 2^r) candidates
     * (halving keeps (m + 1) / 2), and each remaining candidate gets at least one simulation per phase:
     * floor = sum over r = 0 .. R-1 of ceil(k / 2^r) (k = 1: 1). UCB1 ({@code gumbel} null): one simulation per arm.
     */
    public static long floor(int arms, SearchConfig.Gumbel gumbel) {
        if (arms <= 0) {
            return 1;
        }
        if (gumbel == null) {
            return arms;
        }
        int k = Math.min(gumbel.maxK(), arms);
        int rounds = k <= 1 ? 1 : 32 - Integer.numberOfLeadingZeros(k - 1); // ceil(log2 k), as IsMcts.Halving
        long sum = 0;
        int m = k;
        for (int r = 0; r < rounds; r++) {
            sum += m;
            m = (m + 1) / 2;
        }
        return Math.max(1, sum);
    }

    /** The reduced budget for a full budget {@code full}: ceil(fraction x full), at least the floor, at most full. */
    public long reduced(long full, int arms, SearchConfig.Gumbel gumbel) {
        long r = (long) Math.ceil(reducedFraction * full);
        return Math.min(full, Math.max(r, floor(arms, gumbel)));
    }

    /** Whether the decision with this search seed draws the full budget (the seed's own salted stream). */
    public boolean drawsFull(long seed) {
        return new SplittableRandom(seed ^ SALT).nextDouble() < fullP;
    }

    /**
     * The budget this decision gets: the full one when {@code forceFull} (a confirmed kill is on the table) or the draw
     * says so, else {@link #reduced}. A reduced budget that comes out equal to the full one (the floor) is not reduced.
     */
    public long budget(long full, int arms, SearchConfig.Gumbel gumbel, long seed, boolean forceFull) {
        if (forceFull || drawsFull(seed)) {
            return full;
        }
        return reduced(full, arms, gumbel);
    }

    /** "full p 0.25, reduced 0.25". */
    public String describe() {
        return "budget randomization full p " + fullP + ", reduced fraction " + reducedFraction;
    }
}
