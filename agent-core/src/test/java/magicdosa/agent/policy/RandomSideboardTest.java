package magicdosa.agent.policy;

import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.SearchSkipReason;
import magicdosa.protocol.v1.SideboardSwap;
import magicdosa.protocol.v1.StepBundle;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Random sideboarding (audit 1214 D1): legal plans from the 75, reproducible from the seed, recorded as the model's. */
class RandomSideboardTest {
    /** A 60 / 15 like the training decks: 4-ofs, a few singles, one card in both main and sideboard. */
    private static final Map<String, Integer> MAIN = new TreeMap<>(), SIDE = new TreeMap<>();

    static {
        for (int i = 0; i < 13; i++) {
            MAIN.put("m" + (char) ('a' + i), 4);
        }
        MAIN.put("single1", 1);
        MAIN.put("single2", 1);
        MAIN.put("both", 2);          // 2 main + 2 side
        MAIN.put("basic", 4);
        MAIN.remove("ma");            // 12 x 4 + 1 + 1 + 2 + 4 = 56 ... make it 60
        MAIN.put("mz", 4);
        SIDE.put("s1", 3);
        SIDE.put("s2", 3);
        SIDE.put("s3", 2);
        SIDE.put("s4", 2);
        SIDE.put("s5", 1);
        SIDE.put("s6", 1);
        SIDE.put("both", 2);
        SIDE.put("basic", 1);
    }

    private static int size(Map<String, Integer> m) {
        return m.values().stream().mapToInt(Integer::intValue).sum();
    }

    private static List<CardCount> counts(Map<String, Integer> m) {
        List<CardCount> out = new ArrayList<>();
        m.forEach((k, v) -> {
            if (v > 0) {
                out.add(CardCount.newBuilder().setOracleId(k).setCount(v).build());
            }
        });
        return out;
    }

    /**
     * Plays one sideboarding bundle as AgentPlayerController.sideboard asks it: one (in, out) swap per request, every
     * distinct pair of the deck as changed so far plus pass, at most 15 swaps. Returns the new 60.
     */
    private static Map<String, Integer> bundle(RandomSideboard rs, Map<String, Integer> played, long seed, long firstId,
                                               List<DecisionResponse> responses) {
        Map<String, Integer> main = new TreeMap<>(played);
        Map<String, Integer> side = new TreeMap<>();
        Map<String, Integer> all = new TreeMap<>(MAIN);
        SIDE.forEach((k, v) -> all.merge(k, v, Integer::sum));
        all.forEach((k, v) -> side.put(k, v - main.getOrDefault(k, 0)));
        side.values().removeIf(v -> v == 0);
        MatchPlayer me = MatchPlayer.newBuilder().setSeat(1).addAllMain(counts(MAIN)).addAllSideboard(counts(SIDE))
            .addAllCurrentDeck(counts(played)).build();
        MatchPlayer opp = MatchPlayer.newBuilder().setSeat(0).addAllMain(counts(MAIN)).addAllSideboard(counts(SIDE)).build();
        Observation obs = Observation.newBuilder().setViewerSeat(1)
            .setMatch(MatchContext.newBuilder().setGameNumber(2).addPlayers(opp).addPlayers(me)).build();
        int swaps = 0;
        int step = 1;
        while (swaps < 15) {
            List<Candidate> cands = new ArrayList<>();
            cands.add(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()).build());
            for (String in : side.keySet()) {
                for (String out : main.keySet()) {
                    if (!in.equals(out)) {
                        cands.add(Candidate.newBuilder().setSideboardSwap(SideboardSwap.newBuilder().setInOracleId(in)
                            .setOutOracleId(out)).build());
                    }
                }
            }
            DecisionRequest r = DecisionRequest.newBuilder().setGameId("g").setDecisionId(firstId + step - 1).setSeat(1)
                .setSeed(step == 1 ? seed : seed * 31 + step).setType(DecisionType.DECISION_TYPE_SIDEBOARD)
                .setObservation(obs).addAllCandidates(cands)
                .setBundle(StepBundle.newBuilder().setId(firstId).setStep(step)).build();
            DecisionResponse resp = rs.decide(r);
            responses.add(resp);
            Candidate c = cands.get(resp.getChosen(0));
            if (c.hasPass()) {
                break;
            }
            String in = c.getSideboardSwap().getInOracleId(), out = c.getSideboardSwap().getOutOracleId();
            main.merge(in, 1, Integer::sum);
            side.merge(in, -1, Integer::sum);
            side.values().removeIf(v -> v == 0);
            side.merge(out, 1, Integer::sum);
            main.merge(out, -1, Integer::sum);
            main.values().removeIf(v -> v == 0);
            swaps++;
            step++;
        }
        return main;
    }

    private static void assertLegal(Map<String, Integer> deck) {
        assertEquals(60, size(deck));
        deck.forEach((k, v) -> assertTrue(v <= MAIN.getOrDefault(k, 0) + SIDE.getOrDefault(k, 0), k + " x" + v));
    }

    @Test
    void theDecksAreLikeTheTrainingDecks() {
        assertEquals(60, size(MAIN));
        assertEquals(15, size(SIDE));
    }

    @Test
    void everyPlanIsALegalSixtyAndMatchesItsK() {
        Set<Integer> ks = new HashSet<>();
        int changed = 0;
        for (long seed = 1; seed <= 400; seed++) {
            RandomSideboard rs = new RandomSideboard();
            List<DecisionResponse> resps = new ArrayList<>();
            Map<String, Integer> deck = bundle(rs, MAIN, seed, 100, resps);
            assertLegal(deck);
            ks.add(rs.planned());
            // swaps against the registered main: what the new deck has less of, by count
            int out = 0;
            for (Map.Entry<String, Integer> e : MAIN.entrySet()) {
                out += Math.max(0, e.getValue() - deck.getOrDefault(e.getKey(), 0));
            }
            // a swap may bring in a copy of a card it takes out elsewhere ("both"): the net change is at most k
            assertTrue(out <= rs.planned(), "seed " + seed);
            assertEquals(rs.swaps().size() + (rs.swaps().size() < 15 ? 1 : 0), resps.size()); // the swaps, then pass (none after 15)
            if (!deck.equals(MAIN)) {
                changed++;
            }
            for (DecisionResponse r : resps) {
                assertEquals(Decider.DECIDER_MODEL, r.getSteps(0).getDecider());
                assertEquals(Prior.PRIOR_UNIFORM, r.getSteps(0).getMethod().getPrior());
                assertEquals(SearchSkipReason.SEARCH_SKIP_REASON_NOT_AVAILABLE, r.getSteps(0).getMethod().getSkipped());
            }
        }
        // k is uniform in [0, 15]: 400 plans reach every value
        for (int k = 0; k <= 15; k++) {
            assertTrue(ks.contains(k), "k=" + k);
        }
        assertTrue(changed > 350, "changed " + changed);
    }

    @Test
    void theSameSeedGivesTheSamePlan() {
        for (long seed = 1; seed <= 50; seed++) {
            Map<String, Integer> a = bundle(new RandomSideboard(), MAIN, seed, 7, new ArrayList<>());
            Map<String, Integer> b = bundle(new RandomSideboard(), MAIN, seed, 7, new ArrayList<>());
            assertEquals(a, b);
        }
        Set<Map<String, Integer>> decks = new HashSet<>();
        for (long seed = 1; seed <= 50; seed++) {
            decks.add(bundle(new RandomSideboard(), MAIN, seed, 7, new ArrayList<>()));
        }
        assertTrue(decks.size() > 40, "distinct decks " + decks.size());
    }

    @Test
    void gameThreeStartsFromGameTwosDeckAndDrawsAgainFromTheSeventyFive() {
        for (long seed = 1; seed <= 200; seed++) {
            Map<String, Integer> game2 = bundle(new RandomSideboard(), MAIN, seed, 10, new ArrayList<>());
            RandomSideboard rs = new RandomSideboard();
            Map<String, Integer> game3 = bundle(rs, game2, seed * 1_000_003, 500, new ArrayList<>());
            assertLegal(game3);
            // game 3's deck is the registered main with game 3's own k swaps, whatever game 2 played
            int out = 0;
            for (Map.Entry<String, Integer> e : MAIN.entrySet()) {
                out += Math.max(0, e.getValue() - game3.getOrDefault(e.getKey(), 0));
            }
            assertTrue(out <= rs.planned(), "seed " + seed);
            Map<String, Integer> again = bundle(new RandomSideboard(), MAIN, seed * 1_000_003, 500, new ArrayList<>());
            assertEquals(again, game3, "game 3's target does not depend on game 2's deck");
        }
    }

    @Test
    void oneInstanceServesSeveralBundles() {
        RandomSideboard rs = new RandomSideboard();
        Map<String, Integer> a = bundle(rs, MAIN, 3, 10, new ArrayList<>());
        Map<String, Integer> b = bundle(rs, a, 4, 200, new ArrayList<>());
        assertEquals(bundle(new RandomSideboard(), MAIN, 4, 200, new ArrayList<>()), b);
    }

    /** A fake matchup model: each copy of s1 in the 60 is worth +0.02, each copy of basic -0.01, nothing else counts. */
    private static final RandomSideboard.Scorer LIKES_S1 = (myMain, plays, oppMain, ctx) -> {
        float[] v = new float[plays.size()];
        for (int i = 0; i < v.length; i++) {
            v[i] = 0.5f + 0.02f * plays.get(i).getOrDefault("s1", 0) - 0.01f * plays.get(i).getOrDefault("basic", 0);
        }
        return v;
    };

    @Test
    void theModelModeTakesTheSwapsTheModelValuesAndStops() {
        for (long seed = 1; seed <= 30; seed++) {
            RandomSideboard rs = new RandomSideboard(LIKES_S1, 0);
            List<DecisionResponse> resps = new ArrayList<>();
            Map<String, Integer> deck = bundle(rs, MAIN, seed, 100, resps);
            assertLegal(deck);
            assertTrue(rs.byModel());
            // all three s1 in for basics (the best "out"), then one more card in for the last basic; then nothing helps
            assertEquals(3, deck.getOrDefault("s1", 0), deck.toString());
            assertEquals(0, deck.getOrDefault("basic", 0), deck.toString());
            assertEquals(4, rs.planned());
            for (DecisionResponse r : resps) {
                assertEquals(Decider.DECIDER_MODEL, r.getSteps(0).getDecider());
                assertEquals(Prior.PRIOR_LEARNED_HEAD, r.getSteps(0).getMethod().getPrior());
            }
        }
    }

    @Test
    void theGameStartTermIsAddedToTheModelsValues() {
        RandomSideboard.Scorer flat = (myMain, plays, oppMain, ctx) -> new float[plays.size()];
        // the game-start term likes s2 put in (SideboardStart's summed marginal effects in production)
        RandomSideboard.StartTerm likesS2 = (r, main, side) -> (m, play) -> 0.03 * play.getOrDefault("s2", 0);
        RandomSideboard rs = new RandomSideboard(flat, 0, likesS2);
        Map<String, Integer> deck = bundle(rs, MAIN, 5, 100, new ArrayList<>());
        assertLegal(deck);
        assertTrue(rs.withStart());
        assertEquals(3, deck.get("s2"), deck.toString());
        assertEquals(3, rs.planned());
        // no game start seen: the model's values alone
        RandomSideboard none = new RandomSideboard(flat, 0, (r, main, side) -> null);
        assertEquals(MAIN, bundle(none, MAIN, 5, 100, new ArrayList<>()));
        assertTrue(!none.withStart());
    }

    @Test
    void theModelModeKeepsTheMainWhenNoSwapHelps() {
        RandomSideboard.Scorer flat = (myMain, plays, oppMain, ctx) -> new float[plays.size()];
        Map<String, Integer> deck = bundle(new RandomSideboard(flat, 0), MAIN, 5, 100, new ArrayList<>());
        assertEquals(MAIN, deck);
    }

    @Test
    void theModelModeExploresAtItsShareWithRandomPlans() {
        int explored = 0;
        for (long seed = 1; seed <= 400; seed++) {
            RandomSideboard rs = new RandomSideboard(LIKES_S1, 0.25);
            List<DecisionResponse> resps = new ArrayList<>();
            assertLegal(bundle(rs, MAIN, seed, 100, resps));
            if (!rs.byModel()) {
                explored++;
                assertEquals(Prior.PRIOR_UNIFORM, resps.get(0).getSteps(0).getMethod().getPrior());
            }
            // the same seed gives the same choice
            RandomSideboard again = new RandomSideboard(LIKES_S1, 0.25);
            bundle(again, MAIN, seed, 100, new ArrayList<>());
            assertEquals(rs.byModel(), again.byModel());
        }
        assertTrue(explored > 70 && explored < 130, "explored " + explored);
        assertThrows(IllegalArgumentException.class, () -> RandomSideboard.explore("1.5"));
    }

    @Test
    void modesAreRandomModelAndNone() {
        assertEquals(RandomSideboard.Mode.RANDOM, RandomSideboard.mode("random"));
        assertEquals(RandomSideboard.Mode.MODEL, RandomSideboard.mode("model"));
        assertEquals(RandomSideboard.Mode.NONE, RandomSideboard.mode("None"));
        assertThrows(IllegalArgumentException.class, () -> RandomSideboard.mode("forge"));
        assertFalse(RandomSideboard.MODE == RandomSideboard.Mode.RANDOM && System.getProperty("magicdosa.sideboard") == null);
    }
}
