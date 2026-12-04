package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import org.junit.jupiter.api.Test;

/**
 * 2026-12-03 audit G5: a life payment inside a mana payment that kills the payer (Izzet's Mutagenic Growth, {G/P} paid
 * with 2 life at 2 life; Fiery Islet's "{T}, Pay 1 life" at 1 life) was valued by the search as if it were harmless. The
 * copies pay the life; the tree never got that far: a copy session numbers its objects in an order of its own, so with
 * the raw information key every simulation made a new node and each walk left the tree at the spell's first request
 * (its target), where the leaf network valued it before the payment. Canonical node keys (the default) let the walks
 * that repeat an information set go on in the tree, through the payment to the game's end.
 */
class LifePaymentSearchTest {

    /**
     * These checks value the tree with a flat network whose policy head means nothing: under the turn playout (the
     * default since protocol 39) that policy would play the pass arm on (and cast the spell at 2 life), so they run
     * with in-turn exits valued where they are, as in protocol 38.
     */
    private String turnPlayout;

    @org.junit.jupiter.api.BeforeEach
    void turnPlayoutOff() {
        turnPlayout = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT;
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = "off";
    }

    @org.junit.jupiter.api.AfterEach
    void turnPlayoutBack() {
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = turnPlayout;
    }

    /** A leaf network that knows nothing: every request is worth 0.5 to the seat asked. */
    private static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            return new Evaluation(p, 0.5);
        }

        @Override
        public void close() {
        }
    }

    private static int find(DecisionRequest r, Predicate<Candidate> p) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (p.test(r.getCandidates(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int castOf(DecisionRequest r, String name) {
        String oracle = Scenario.keys().oracleIdByName(name);
        return find(r, c -> c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(oracle));
    }

    /** The first searched root offering both the cast and pass: Q(cast), Q(pass), its nodes and budget. */
    private record Root(double cast, double pass, long nodes, long budget, double depthMean, int depthMax) {
    }

    private static Root firstRoot(Scenario s, String spell) {
        List<DecisionRequest> reqs = new ArrayList<>(s.requests);
        List<DecisionResponse> resps = new ArrayList<>(s.responses);
        for (int i = 0; i < Math.min(reqs.size(), resps.size()); i++) {
            DecisionRequest r = reqs.get(i);
            int cast = castOf(r, spell);
            int pass = find(r, Candidate::hasPass);
            if (cast < 0 || pass < 0 || resps.get(i).getStepsCount() == 0) {
                continue;
            }
            var st = resps.get(i).getSteps(0);
            double qCast = Double.NaN;
            double qPass = Double.NaN;
            for (int j = 0; j < st.getCandidatesCount() && j < st.getCandidateStatsCount(); j++) {
                if (st.getCandidates(j).hasIndex() && st.getCandidateStats(j).getVisits() > 0) {
                    if (st.getCandidates(j).getIndex() == cast) {
                        qCast = st.getCandidateStats(j).getMeanValue();
                    } else if (st.getCandidates(j).getIndex() == pass) {
                        qPass = st.getCandidateStats(j).getMeanValue();
                    }
                }
            }
            if (!Double.isNaN(qCast) && !Double.isNaN(qPass)) {
                var ran = st.getMethod().getRan();
                return new Root(qCast, qPass, ran.getNodes(), ran.getSimulations(), ran.getDepthMean(), ran.getDepthMax());
            }
        }
        throw new AssertionError("no searched root with " + spell + " and pass: " + s.stats.line());
    }

    private static Root search(Scenario s, String spell, boolean canonical) throws Exception {
        boolean was = ForgeSearchGame.NODE_KEY_CANONICAL;
        ForgeSearchGame.NODE_KEY_CANONICAL = canonical;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            s.search = SearchConfig.of(24);
            s.play(1);
            Root root = firstRoot(s, spell);
            System.out.println(s.name + " canonical=" + canonical + ": " + root + " " + s.stats.line());
            return root;
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            ForgeSearchGame.NODE_KEY_CANONICAL = was;
        }
    }

    /** Izzet at 2 life with Mutagenic Growth and no green source: casting it pays the last 2 life. */
    private static Scenario mutagenicGrowth(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Island", 20).deck("Mountain", 20).deck("Monastery Swiftspear", 16).deck("Mutagenic Growth", 4)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Mutagenic Growth")
            .battlefield("Island", "Mountain", "Monastery Swiftspear");
        s.seat(0).life = 2;
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        return s;
    }

    /** Izzet at 1 life whose only mana is Fiery Islet ({T}, Pay 1 life: add {U} or {R}): a Lightning Bolt kills it. */
    private static Scenario fieryIslet(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Island", 26).deck("Fiery Islet", 4).deck("Lightning Bolt", 30)
            .library("Island", "Island", "Island", "Island")
            .hand("Lightning Bolt")
            .battlefield("Fiery Islet");
        s.seat(0).life = 1;
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        return s;
    }

    @Test
    void mutagenicGrowthAtTwoLifeIsValuedAsTheLossItIs() throws Exception {
        Root root = search(mutagenicGrowth("life-mg-canonical"), "Mutagenic Growth", true);
        assertTrue(root.cast() < 0.2, root.toString());
        assertTrue(root.pass() > 0.4, root.toString());
    }

    @Test
    void fieryIsletsLifeAtOneLifeIsValuedAsTheLossItIs() throws Exception {
        Root root = search(fieryIslet("life-islet-canonical"), "Lightning Bolt", true);
        assertTrue(root.cast() < 0.2, root.toString());
        assertTrue(root.pass() > 0.4, root.toString());
    }

    /**
     * The tree grows past the first new request: with canonical keys the walks that repeat an information set reuse its
     * node (fewer nodes than simulations); with the raw key (the old behaviour, {@code magicdosa.search.nodeKey=raw})
     * every simulation made a node of its own and the cast was valued at the flat network's 0.5.
     */
    @Test
    void theTreeGrowsPastTheFirstNewRequest() throws Exception {
        Root raw = search(mutagenicGrowth("life-mg-raw"), "Mutagenic Growth", false);
        assertEquals(raw.budget() + 1, raw.nodes(), raw.toString());
        assertEquals(0.5, raw.cast(), 1e-6, raw.toString());
        Root canonical = search(mutagenicGrowth("life-mg-canonical-nodes"), "Mutagenic Growth", true);
        assertTrue(canonical.nodes() - 1 < canonical.budget(), canonical.toString());
        // the recorded depth (protocol 35): the raw tree stops one step below the root, the canonical one goes on
        assertTrue(raw.depthMax() <= 2, raw.toString());
        assertTrue(canonical.depthMax() > raw.depthMax() && canonical.depthMean() > raw.depthMean(), canonical + " vs " + raw);
    }

    /**
     * audit-search T1: inside the tree, a library search (Bloodstained Mire) and a scry 2 (Preordain, a multi-step pick
     * of cards the copies re-deal in every simulation) keep their candidates apart under the canonical key: the cards
     * the seat sees are in the key (it keeps known library objects, unlike tree reuse's key), so no two candidates share
     * a name, and the later steps are keyed by the names chosen, not by candidate index.
     */
    @Test
    void libraryPicksInsideTheTreeKeepTheirCandidatesApart() throws Exception {
        Scenario s = new Scenario("node-key-library", 5, 0);
        s.seat(0).deck("Island", 49).deck("Mountain", 1).deck("Steam Vents", 1).deck("Bloodstained Mire", 4)
            .deck("Preordain", 5)
            .library("Island", "Island", "Island", "Island")
            .hand("Preordain", "Preordain")
            .battlefield("Island", "Bloodstained Mire");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        boolean stats = ForgeSearchGame.NODE_KEY_STATS;
        ForgeSearchGame.NODE_KEY_STATS = true;
        java.util.Map<String, Integer> counts;
        try {
            search(s, "Preordain", true);
            counts = s.stats.search;
        } finally {
            ForgeSearchGame.NODE_KEY_STATS = stats;
        }
        String why = counts.toString();
        assertTrue(counts.getOrDefault("node key: tree request CHOOSE_CARDS", 0) > 0, why);
        assertTrue(counts.keySet().stream().noneMatch(k -> k.endsWith("(merged names)")), why);
        assertTrue(counts.keySet().stream().noneMatch(k -> k.startsWith("node key: candidates naming objects outside")), why);
    }
}
