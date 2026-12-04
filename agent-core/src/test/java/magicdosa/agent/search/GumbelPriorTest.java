package magicdosa.agent.search;

import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.Prior;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Gumbel search's prior switch (2026-11-30 directive "preliminary gen0" item 4, {@code -Dmagicdosa.search.prior}):
 * uniform (the default) searches exactly as before the switch; policy puts the network's policy-head logits into the
 * root's sequential halving and the completed-Q rule below it.
 */
class GumbelPriorTest {

    private static SearchConfig.Gumbel gumbel(boolean noise, boolean policy) {
        return new SearchConfig.Gumbel(noise, 16, 50, 0.1, true, policy);
    }

    private static SearchConfig oneX(SearchConfig.Gumbel g) {
        return SearchConfig.of(1).perCandidate(12, 1).withGumbel(g);
    }

    /**
     * Seat 0 picks a0..a(n-1), seat 1 answers b0..b2, the value is noisy around a table; {@code rootPriors} and
     * {@code opponentPriors} are the network's policies (null: no network).
     */
    record TwoPly(int n, float[] rootPriors, float[] opponentPriors, int[] opponentEvaluations) implements SearchGame {
        TwoPly(int n) {
            this(n, null, null, new int[1]);
        }

        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add("a" + i);
            }
            return out;
        }

        @Override
        public float[] rootPriors() {
            return rootPriors;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            double noise = rng.nextDouble() * 0.2;
            return chooser -> {
                int a = chooser.choose(new Decision(0, "root", rootActions()));
                int b = chooser.choose(new Decision(1, "after a" + a, List.of("b0", "b1", "b2"), false,
                    opponentPriors == null ? null : () -> {
                        opponentEvaluations[0]++;
                        return opponentPriors;
                    }));
                if (b < 0) {
                    b = 1;
                }
                return Math.min(1, 0.3 + 0.05 * a - 0.1 * b + noise);
            };
        }
    }

    private static long[] visits(SearchResult r) {
        long[] v = new long[r.candidates()];
        for (int i = 0; i < v.length; i++) {
            v[i] = r.visits(i);
        }
        return v;
    }

    @Test
    void uniformSearchesAsBeforeTheSwitch() {
        // visit counts of these searches recorded on main 84d47bb, before the prior switch existed
        Map<String, long[]> golden = Map.of(
            "false 3", new long[] {4, 4, 12, 4, 24, 24},
            "false 17", new long[] {4, 4, 4, 12, 24, 24},
            "true 3", new long[] {4, 4, 4, 12, 24, 24},
            "true 17", new long[] {4, 4, 4, 24, 12, 24});
        Map<String, Integer> chosen = Map.of("false 3", 4, "false 17", 5, "true 3", 5, "true 17", 5);
        for (boolean noise : new boolean[] {false, true}) {
            for (long seed : new long[] {3, 17}) {
                String k = noise + " " + seed;
                SearchResult old = new IsMcts(oneX(new SearchConfig.Gumbel(noise, 16, 50, 0.1, true))).search(new TwoPly(6), seed);
                SearchResult uniform = new IsMcts(oneX(gumbel(noise, false))).search(new TwoPly(6), seed);
                assertArrayEquals(golden.get(k), visits(old), k);
                assertArrayEquals(golden.get(k), visits(uniform), k);
                assertEquals(chosen.get(k), uniform.chosen(), k);
                assertEquals(old.toString(), uniform.toString());
                assertEquals(Prior.PRIOR_UNIFORM, uniform.method().getPrior());
                for (CandidateStats c : SearchResult.candidateStats(uniform.steps.get(0))) {
                    assertFalse(c.hasPrior(), "uniform: no prior recorded");
                }
            }
        }
        // the default of the property is uniform
        assertFalse(SearchConfig.Gumbel.fromSystemProperties().policyPrior());
        assertThrows(IllegalArgumentException.class, () -> SearchConfig.Gumbel.priorIsPolicy("learned"));
    }

    @Test
    void equalLogitsAreTheUniformSearch() {
        float[] flat = new float[6];
        Arrays.fill(flat, 1f / 6);
        float[] flat3 = {1f / 3, 1f / 3, 1f / 3};
        for (boolean noise : new boolean[] {false, true}) {
            for (long seed = 1; seed <= 8; seed++) {
                SearchResult uniform = new IsMcts(oneX(gumbel(noise, false))).search(new TwoPly(6), seed);
                SearchResult policy = new IsMcts(oneX(gumbel(noise, true)))
                    .search(new TwoPly(6, flat, flat3, new int[1]), seed);
                assertArrayEquals(visits(uniform), visits(policy), noise + " " + seed);
                assertEquals(uniform.chosen(), policy.chosen());
            }
        }
    }

    /**
     * Seat 0 picks a0..a(n-1), all worth exactly 0.5 (Q normalization would stretch any noise to the full sigma range, which
     * outweighs a logit gap of a few units by design); {@code priors}: the network's root policy.
     */
    record Flat(int n, float[] priors) implements SearchGame {
        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add("a" + i);
            }
            return out;
        }

        @Override
        public float[] rootPriors() {
            return priors;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            return chooser -> {
                chooser.choose(new Decision(0, "root", rootActions()));
                return 0.5;
            };
        }
    }

    @Test
    void aStronglyPreferredLogitGetsMoreRootVisits() {
        float[] p = {0.01f, 0.9f, 0.02f, 0.02f, 0.02f, 0.03f};
        int more = 0;
        for (long seed = 1; seed <= 8; seed++) {
            SearchResult uniform = new IsMcts(oneX(gumbel(false, false))).search(new Flat(6, null), seed);
            SearchResult policy = new IsMcts(oneX(gumbel(false, true))).search(new Flat(6, p), seed);
            long most = Arrays.stream(visits(policy)).max().orElse(0);
            assertEquals(most, policy.visits(1), seed + ": " + policy);
            assertEquals(1, policy.chosen(), seed + ": " + policy);
            assertTrue(policy.visits(1) >= uniform.visits(1), seed + ": " + policy + " vs " + uniform);
            if (policy.visits(1) > uniform.visits(1)) {
                more++;
            }
            // recorded: the learned head, the logit per candidate (log of the softmax)
            assertEquals(Prior.PRIOR_LEARNED_HEAD, policy.method().getPrior());
            List<CandidateStats> stats = SearchResult.candidateStats(policy.steps.get(0));
            for (int i = 0; i < p.length; i++) {
                assertTrue(stats.get(i).hasPrior());
                assertEquals(Math.log(p[i]), stats.get(i).getPrior(), 1e-5);
            }
        }
        assertTrue(more >= 4, "the preferred candidate got more visits than uniform in " + more + " of 8 seeds");
    }

    @Test
    void aTreeNodeAsksTheNetworkOnce() {
        float[] flat = new float[6];
        Arrays.fill(flat, 1f / 6);
        int[] evaluations = new int[1];
        new IsMcts(oneX(gumbel(false, true))).search(new TwoPly(6, flat, new float[] {0.4f, 0.3f, 0.3f}, evaluations), 3);
        // one opponent node per root action (six), each evaluated when first selected, not on every visit
        assertTrue(evaluations[0] >= 1 && evaluations[0] <= 6, "evaluations " + evaluations[0]);
    }

    @Test
    void theOpponentsPolicyShapesItsReplies() {
        // the opponent's policy strongly prefers b0 (its worst reply: b2 lowers the root seat's value most)
        float[] flat = {0.5f, 0.5f};
        IsMcts uniform = new IsMcts(SearchConfig.of(400).withGumbel(gumbel(false, false)));
        uniform.search(new TwoPly(2), 5);
        IsMcts policy = new IsMcts(SearchConfig.of(400).withGumbel(gumbel(false, true)));
        policy.search(new TwoPly(2, flat, new float[] {0.98f, 0.01f, 0.01f}, new int[1]), 5);
        assertTrue(replyVisits(policy, "b0") > replyVisits(uniform, "b0"),
            replyVisits(policy, "b0") + " vs " + replyVisits(uniform, "b0"));
    }

    private static long replyVisits(IsMcts m, String reply) {
        long n = 0;
        for (IsMcts.Edge e : m.lastTree().root.edges.values()) {
            for (IsMcts.Node node : e.next.values()) {
                IsMcts.Edge b = node.edges.get(reply);
                n += b == null ? 0 : b.visits;
            }
        }
        return n;
    }

    @Test
    void anArmsPriorIsItsMembersLogSumExp() {
        SearchGame g = new SearchGame() {
            @Override
            public int rootSeat() {
                return 0;
            }

            @Override
            public List<String> rootActions() {
                return List.of("a0", "a1", "a2");
            }

            @Override
            public Map<String, String> rootArms() {
                return Map.of("a1", "a0");
            }

            @Override
            public float[] rootPriors() {
                return new float[] {0.2f, 0.3f, 0.5f};
            }

            @Override
            public Simulation determinize(SplittableRandom rng) {
                return chooser -> 0.5;
            }
        };
        Map<String, Double> logits = IsMcts.rootLogits(g, g.rootActions(), g.rootArms());
        assertEquals(Math.log(0.5), logits.get("a0"), 1e-6);
        assertEquals(Math.log(0.5), logits.get("a1"), 1e-6);
        assertEquals(Math.log(0.5), logits.get("a2"), 1e-6);
    }

    @Test
    void theRootPriorMixesInAUniformShareOverTheArms() {
        // 2026-12-05 user decision "탐색 보장": prior = (1 - mix) x policy head + mix x uniform over the root's arms
        SearchGame g = new Flat(3, new float[] {0.1f, 0f, 0.9f});
        Map<String, Double> mixed = IsMcts.rootLogits(g, g.rootActions(), Map.of(), 0.2);
        assertEquals(Math.log(0.8 * 0.1 + 0.2 / 3), mixed.get("a0"), 1e-6);
        assertEquals(Math.log(0.2 / 3), mixed.get("a1"), 1e-6);      // a move the head never plays still gets mix / arms
        assertEquals(Math.log(0.8 * 0.9 + 0.2 / 3), mixed.get("a2"), 1e-6);
        assertEquals(1.0, mixed.values().stream().mapToDouble(Math::exp).sum(), 1e-6);
        // arms: a1 joins a0's arm, so two arms share the uniform part
        SearchGame armed = new Flat(3, new float[] {0.1f, 0.1f, 0.8f});
        Map<String, Double> byArm = IsMcts.rootLogits(armed, armed.rootActions(), Map.of("a1", "a0"), 0.2);
        assertEquals(Math.log(0.8 * 0.2 + 0.1), byArm.get("a0"), 1e-6);
        assertEquals(byArm.get("a0"), byArm.get("a1"));
        assertEquals(Math.log(0.8 * 0.8 + 0.1), byArm.get("a2"), 1e-6);
        // no mix: the policy head as before
        Map<String, Double> plain = IsMcts.rootLogits(g, g.rootActions(), Map.of(), 0);
        assertEquals(IsMcts.rootLogits(g, g.rootActions(), Map.of()), plain);
        assertEquals(Math.log(0.9), plain.get("a2"), 1e-6);
    }

    /** Seat 0 picks a0..a(n-1): a0 is worth 1, the rest 0.5. */
    record OneGood(int n, float[] priors) implements SearchGame {
        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add("a" + i);
            }
            return out;
        }

        @Override
        public float[] rootPriors() {
            return priors;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            return chooser -> chooser.choose(new Decision(0, "root", rootActions())) == 0 ? 1.0 : 0.5;
        }
    }

    @Test
    void theMixLetsAMoveTheHeadNeverPlaysWinOnItsValue() {
        // the head gives the best move a0 almost nothing (a move imitation cannot teach): the plain policy prior's logit
        // gap outweighs any completed-Q bonus, the 20% mix brings it within reach
        float[] p = {1e-7f, 0.2f, 0.2f, 0.2f, 0.2f, 0.2f};
        for (long seed = 1; seed <= 8; seed++) {
            SearchResult plain = new IsMcts(oneX(gumbel(false, true))).search(new OneGood(6, p), seed);
            SearchResult mixed = new IsMcts(oneX(gumbel(false, true).withPriorMix(0.2))).search(new OneGood(6, p), seed);
            assertTrue(plain.chosen() != 0, seed + ": " + plain);
            assertEquals(0, mixed.chosen(), seed + ": " + mixed);
            // recorded: the mix on the run, the mixed logit per candidate
            assertEquals(0.2f, mixed.method().getRan().getPriorMix(), 1e-7);
            assertEquals(0f, plain.method().getRan().getPriorMix());
            List<CandidateStats> stats = SearchResult.candidateStats(mixed.steps.get(0));
            for (int i = 0; i < p.length; i++) {
                assertEquals(Math.log(0.8 * p[i] + 0.2 / 6), stats.get(i).getPrior(), 1e-5);
            }
        }
    }

    @Test
    void theMixDefaultsTo20PercentWithThePolicyPriorOnly() {
        assertEquals(0, SearchConfig.Gumbel.fromSystemProperties().priorMix());   // uniform prior: nothing to mix
        System.setProperty("magicdosa.search.prior", "policy");
        try {
            assertEquals(0.2, SearchConfig.Gumbel.fromSystemProperties().priorMix());
            System.setProperty("magicdosa.search.priorMix", "0.05");
            assertEquals(0.05, SearchConfig.Gumbel.fromSystemProperties().priorMix());
            System.setProperty("magicdosa.search.priorMix", "0");
            assertEquals(0, SearchConfig.Gumbel.fromSystemProperties().priorMix());
        } finally {
            System.clearProperty("magicdosa.search.prior");
            System.clearProperty("magicdosa.search.priorMix");
        }
        assertThrows(IllegalArgumentException.class, () -> gumbel(false, false).withPriorMix(0.2));
        assertThrows(IllegalArgumentException.class, () -> gumbel(false, true).withPriorMix(1.5));
        assertEquals(0, gumbel(false, true).withPriorMix(0.2).withPolicyPrior(false).priorMix());
        assertTrue(SearchConfig.of(1).withGumbel(gumbel(false, true).withPriorMix(0.2)).describe().contains("mix 0.2"));
    }

    @Test
    void thePolicyPriorNeedsANetwork() {
        assertThrows(IllegalStateException.class, () -> new IsMcts(oneX(gumbel(false, true))).search(new TwoPly(4), 1));
    }

    @Test
    void aLaterEvaluationAddsNewActionsOnTheSameScale() {
        IsMcts.Node node = new IsMcts.Node(1);
        IsMcts.mergeLogits(node, List.of("x", "y"), new float[] {0.5f, 0.5f});
        // a second sample offers z too; its softmax is over three actions, shifted onto the first scale
        IsMcts.mergeLogits(node, List.of("x", "y", "z"), new float[] {0.25f, 0.25f, 0.5f});
        assertEquals(Math.log(0.5), node.logits.get("x"), 1e-6);
        assertEquals(Math.log(0.5), node.logits.get("y"), 1e-6);
        assertEquals(Math.log(1.0), node.logits.get("z"), 1e-6);
    }
}
