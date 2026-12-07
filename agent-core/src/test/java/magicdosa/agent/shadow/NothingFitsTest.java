package magicdosa.agent.shadow;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.PairLimit;
import magicdosa.protocol.v1.SearchSkipReason;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.StepCandidate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 12-07 (G7, gen0-prep eca0f01 rerun, Rakdos, efrakdos-2-g1 D26): the agent seat's only possible blocker could block
 * only a menace attacker, which needs two. The request (as logged: max 1, the blocker's limit 1, the attacker's
 * minimum 2) has one candidate and no legal pick, so the only answer is no blocks. The shadow searched it; the copy's
 * engine never asks such a decision, so all 12 simulations failed ("root decision differs ... vs searched done") and
 * the network alone answered with no steps, which dropped the SEARCH_FAILED mark (set per step) from the log and the
 * shard. Now it is answered without a search, and a stepless answer keeps its skip reason.
 */
class NothingFitsTest {
    private static final long BLOCKER = 198, MENACE = 140;

    private static DecisionRequest blockers(boolean menace) {
        SelectionConstraints.Builder c = SelectionConstraints.newBuilder().setMax(1)
            .addPairLimits(PairLimit.newBuilder().setId(BLOCKER).setMax(1));
        if (menace) {
            c.addPairLimits(PairLimit.newBuilder().setId(MENACE).setMinIfAny(2));
        }
        return DecisionRequest.newBuilder().setType(DecisionType.DECISION_TYPE_DECLARE_BLOCKERS).setDecisionId(26)
            .addCandidates(Candidate.newBuilder().setBlock(Block.newBuilder().setBlockerId(BLOCKER).setAttackerId(MENACE)))
            .setConstraints(c).build();
    }

    @Test
    void oneBlockerAgainstMenaceHasNothingToChoose() {
        DecisionRequest r = blockers(true);
        assertTrue(ForgeSearchGame.nothingFits(r));
        assertFalse(ForgeSearchGame.forced(r));
        assertFalse(ForgeSearchGame.nothingFits(blockers(false)), "a legal block: block or not, a real choice");
    }

    @Test
    void aStepWithoutAnswerKeepsItsSkipReason() {
        DecisionResponse empty = DecisionResponse.newBuilder().setDecisionId(26).build();
        DecisionResponse marked = ShadowSearchBridge.skipped(empty, SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED);
        assertEquals(0, marked.getChosenCount(), "still no blocks");
        assertEquals(1, marked.getStepsCount());
        assertTrue(marked.getSteps(0).getCandidates(0).getDone());
        assertEquals(SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED, marked.getSteps(0).getMethod().getSkipped());

        DecisionResponse picked = DecisionResponse.newBuilder().addChosen(0).addSteps(DecisionStep.newBuilder()
            .addCandidates(StepCandidate.newBuilder().setIndex(0)).setChosen(0)).build();
        DecisionResponse kept = ShadowSearchBridge.skipped(picked, SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED);
        assertEquals(1, kept.getStepsCount(), "a response with steps keeps them");
        assertEquals(SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED, kept.getSteps(0).getMethod().getSkipped());
    }

    /**
     * The live shadow's own search skips (recovery ③'s turn, the shadow stopped) mark the network-alone answer the
     * same way (audit 12-07 M2: LiveShadow.skippedLocked kept the loop G7 replaced).
     */
    @Test
    void aShadowStopWithoutStepsKeepsItsSkipReason() {
        magicdosa.agent.policy.Policy empty = new magicdosa.agent.policy.Policy() {
            @Override
            public String modelVersion() {
                return "test";
            }

            @Override
            public DecisionResponse decide(DecisionRequest request) {
                return DecisionResponse.newBuilder().setDecisionId(request.getDecisionId()).build();
            }
        };
        LiveShadow live = new LiveShadow(magicdosa.protocol.v1.Hello.newBuilder().setGameId("m2").build(), 0, null, empty);
        for (SearchSkipReason why : new SearchSkipReason[] {SearchSkipReason.SEARCH_SKIP_REASON_SHADOW_STOPPED,
                SearchSkipReason.SEARCH_SKIP_REASON_SHADOW_RECOVERY_FAILED}) {
            DecisionResponse marked = live.skippedLocked(blockers(true), "test", why);
            assertEquals(0, marked.getChosenCount(), "still no blocks");
            assertEquals(1, marked.getStepsCount(), why.name());
            assertTrue(marked.getSteps(0).getCandidates(0).getDone());
            assertEquals(why, marked.getSteps(0).getMethod().getSkipped());
        }
    }
}
