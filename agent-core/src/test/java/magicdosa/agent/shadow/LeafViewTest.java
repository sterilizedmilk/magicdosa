package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 2026-12-04 audit-search F1: every leaf is valued in the root seat's information set (tree exit, combat leaf, horizon),
 * not in that of the seat asked there, which was mostly the opponent: its view of the root seat's hidden hand is a
 * belief average, so holding a land, discarding one or not attacking looked better than playing it out.
 */
class LeafViewTest {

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

    /** Seat 0 attacks into a blocker in its turn; the searches reach tree exits, combat leaves and the next turn. */
    private static Scenario combat(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Monastery Swiftspear", 30)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 30).deck("Monastery Swiftspear", 30)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Monastery Swiftspear");
        return s;
    }

    /** Leaf kind -> the seats whose information set valued it, over one played turn's searches. */
    private static Map<String, List<Integer>> leaves(boolean rootView) throws Exception {
        Map<String, List<Integer>> out = Collections.synchronizedMap(new TreeMap<>());
        boolean was = ForgeSearchGame.LEAF_ROOT_VIEW;
        String turnPlayout = ForgeSearchGame.TURN_PLAYOUT;
        ForgeSearchGame.LEAF_ROOT_VIEW = rootView;
        ForgeSearchGame.TURN_PLAYOUT = "off"; // tree exits and combat leaves valued where they are (protocol 38)
        ForgeSearchGame.LEAF_TRACE = (kind, seat) -> out.computeIfAbsent(kind, k -> Collections.synchronizedList(new ArrayList<>())).add(seat);
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            Scenario s = combat("leaf-view-" + rootView);
            s.search = SearchConfig.of(12);
            s.play(1);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            ForgeSearchGame.LEAF_TRACE = null;
            ForgeSearchGame.LEAF_ROOT_VIEW = was;
            ForgeSearchGame.TURN_PLAYOUT = turnPlayout;
        }
        return out;
    }

    /** The searches of this scenario are all seat 0's: every leaf of every kind is valued as seat 0 sees it. */
    @Test
    void everyLeafIsValuedAsTheRootSeat() throws Exception {
        Map<String, List<Integer>> root = leaves(true);
        String why = root.toString();
        for (String kind : List.of("exit", "combat", "horizon")) {
            assertTrue(root.containsKey(kind), "no " + kind + " leaf: " + why);
            assertTrue(root.get(kind).stream().allMatch(seat -> seat == 0), kind + ": " + why);
        }
        // the old view (leafView=asked): leaves valued as the other seat, the check can fail
        Map<String, List<Integer>> asked = leaves(false);
        assertTrue(asked.values().stream().flatMap(List::stream).anyMatch(seat -> seat == 1), asked.toString());
    }

    /** gen0's leaf (the gen0-c305 checkpoint widened to encoder 12 / model 5 by scripts/perf/bench_leaf.py), or skipped. */
    private static magicdosa.agent.model.Evaluator gen0() throws Exception {
        Path model = Path.of(System.getProperty("magicdosa.test.gen0Leaf", "E:/magicdosa-runs/encoder14-1218/gen0-c305-e14-v8-m6.onnx"));
        Assumptions.assumeTrue(Files.exists(model), "no gen0 leaf at " + model + " (-Dmagicdosa.test.gen0Leaf)");
        return new magicdosa.agent.model.OnnxEvaluator(model, new magicdosa.agent.encoder.Encoder(magicdosa.agent.encoder.Vocab.load()));
    }

    /** Q of the root step's candidates, by request index. */
    private static double[] q(DecisionResponse r, int candidates) {
        double[] out = new double[candidates];
        java.util.Arrays.fill(out, Double.NaN);
        var st = r.getSteps(0);
        for (int j = 0; j < st.getCandidatesCount(); j++) {
            if (st.getCandidates(j).hasIndex() && st.getCandidateStats(j).getVisits() > 0) {
                out[st.getCandidates(j).getIndex()] = st.getCandidateStats(j).getMeanValue();
            }
        }
        return out;
    }

    /**
     * The audit's real root, gen0-c305 postfix main-search-vs-argmax pfm-15-g1 (gen0 leaf, 12 per candidate):
     * - D7, turn 2, no land on the battlefield, two Mountains in hand: the old view passed (Q pass 0.570, land 0.548),
     *   the root seat's view plays a Mountain.
     * - D9, the cleanup discard with 8 cards and no land in play: the old view discarded a Mountain; it keeps both now.
     */
    @Test
    void theLandIsPlayedAndKeptOnARealRoot() throws Exception {
        magicdosa.agent.model.Evaluator net = gen0();
        boolean was = ForgeSearchGame.LEAF_ROOT_VIEW;
        String turnPlayout = ForgeSearchGame.TURN_PLAYOUT;
        boolean commonDeals = magicdosa.agent.search.IsMcts.COMMON_DEALS;
        try {
            ForgeSearchGame.TURN_PLAYOUT = "off"; // F1's measurement: leaves valued where they are (protocol 38)
            ForgeSearchGame.LEAF_ROOT_VIEW = true;
            DecisionResponse d7 = RealRootLifePaymentTest.searchRoot("pfm-15-g1.pb.gz", 7, true, net, "gen0-c305-e11");
            double[] q7 = q(d7, 3);
            String why = "D7 Q pass/Mountain/Mountain " + java.util.Arrays.toString(q7) + " chosen " + d7.getChosenList();
            System.out.println(why);
            assertNotEquals(List.of(0), d7.getChosenList(), why);
            assertTrue(q7[1] > q7[0], why);
            DecisionResponse d9 = RealRootLifePaymentTest.searchRoot("pfm-15-g1.pb.gz", 9, true, net, "gen0-c305-e11");
            String why9 = "D9 chosen " + d9.getChosenList() + " Q " + java.util.Arrays.toString(q(d9, 8));
            System.out.println(why9);
            assertTrue(d9.getChosenList().stream().noneMatch(i -> i == 1 || i == 2), "a Mountain discarded: " + why9);
            // the old view, same root: pass (the defect), as measured then, with independent deals (common deals,
            // protocol 48, take the noise out of this comparison: on, even the old view plays the Mountain, 0.648 vs 0.605)
            ForgeSearchGame.LEAF_ROOT_VIEW = false;
            magicdosa.agent.search.IsMcts.COMMON_DEALS = false;
            DecisionResponse old = RealRootLifePaymentTest.searchRoot("pfm-15-g1.pb.gz", 7, true, net, "gen0-c305-e11");
            assertEquals(List.of(0), old.getChosenList(), "old view: " + java.util.Arrays.toString(q(old, 3)));
        } finally {
            magicdosa.agent.search.IsMcts.COMMON_DEALS = commonDeals;
            ForgeSearchGame.LEAF_ROOT_VIEW = was;
            ForgeSearchGame.TURN_PLAYOUT = turnPlayout;
        }
    }

    /**
     * The same real root with the turn playout (2026-12-05, audit-search F4 option 가, the default): the pass arm is played
     * on by gen0's policy head to the turn boundary and valued there, as the land arm is. Without it (protocol 38, the
     * test above) the pass arm stopped at the root seat's next decision this turn and was valued 0.02 above the land arm
     * with the old view. Measured 12-05: pass 0.674, Mountain 0.662; the policy head can still play the land later in the turn
     * along the pass arm, so the two arms end in near the same state and are valued near the same. The check is that
     * they are, not which arm wins a near tie.
     */
    @Test
    void bothArmsAreValuedAtTheTurnBoundaryOnARealRoot() throws Exception {
        magicdosa.agent.model.Evaluator net = gen0();
        boolean was = ForgeSearchGame.LEAF_ROOT_VIEW;
        String turnPlayout = ForgeSearchGame.TURN_PLAYOUT;
        try {
            ForgeSearchGame.LEAF_ROOT_VIEW = true;
            ForgeSearchGame.TURN_PLAYOUT = "policy";
            DecisionResponse d7 = RealRootLifePaymentTest.searchRoot("pfm-15-g1.pb.gz", 7, true, net, "gen0-c305-e11");
            String why = "turn playout D7 Q pass/Mountain/Mountain " + java.util.Arrays.toString(q(d7, 3)) + " chosen "
                + d7.getChosenList();
            System.out.println(why);
            double[] q = q(d7, 3);
            assertTrue(Math.abs(q[0] - q[1]) < 0.05, why);
        } finally {
            ForgeSearchGame.LEAF_ROOT_VIEW = was;
            ForgeSearchGame.TURN_PLAYOUT = turnPlayout;
        }
    }
}
