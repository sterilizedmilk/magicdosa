package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.SearchRun;
import org.junit.jupiter.api.Test;

/**
 * gen1 round 1 (se12-gen1a-203-g2, Azorius mirror, seat 1 turn 1): Surgical Extraction on a Solitude in seat 0's
 * graveyard searches seat 0's library and picks the three Solitudes there one request at a time (decisions 35, 36, 37).
 * The search at decision 37 anchors at the cast (decision 33) and replays the picks; its copy dealt seat 0's library
 * anew, keeping only the Solitude the root itself names, so the replayed search showed one or two Solitudes where the
 * record chose from three ("replay differs at step 3: recorded CHOOSE_CARDS/3, asked CHOOSE_CARDS/1", every simulation
 * failed). The cards the root seat saw in the other seat's library since the anchor now keep their identity.
 */
class OpponentLibraryPickLogTest {

    /** A leaf network that knows nothing: every request is worth 0.5 to the seat asked. */
    static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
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

    @Test
    void thePicksFromTheOtherSeatsLibraryAreReplayed() throws Exception {
        searchedWithoutFailures("se12-gen1a-203-g2-t2.pb.gz", 37);
    }

    /** se12-gen1a-66-g2 seat 0 turn 6: two of seat 1's cards shown at decision 55, the root (56) names only one. */
    @Test
    void theSecondPickFromTheOtherSeatsLibraryIsReplayed() throws Exception {
        searchedWithoutFailures("se12-gen1a-66-g2-t7.pb.gz", 56);
    }

    /** The search at decision {@code root} of the log ran with no failed simulation. */
    static void searchedWithoutFailures(String log, long root) throws Exception {
        DecisionResponse r = RealRootLifePaymentTest.searchRoot(log, root, true, new FlatNetwork(), "flat");
        assertNotNull(r, "the root was not searched");
        assertTrue(r.getStepsCount() > 0 && r.getSteps(0).getMethod().hasRan(), "no search ran: " + r);
        SearchRun ran = r.getSteps(0).getMethod().getRan();
        assertEquals(0, ran.getFailed(), "failed simulations: " + ran);
        assertTrue(ran.getDeterminizations() > 0, "nothing backed up: " + ran);
    }
}
