package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.SelectionConstraints;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The converter rebuilds the steps of an answer recorded as Forge AI's from its chosen candidates. */
class ImitationShardsTest {

    private static DecisionRequest request(int candidates, int min, int max) {
        DecisionRequest.Builder q = DecisionRequest.newBuilder().setDecisionId(7)
            .setConstraints(SelectionConstraints.newBuilder().setMin(min).setMax(max));
        for (int i = 0; i < candidates; i++) {
            q.addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()));
        }
        return q.build();
    }

    /** The audit S4 marker (the layer answered in place of Forge AI) survives the rebuild (audit 2026-12-03, finding 3). */
    @Test
    void aSubstitutedAnswerStaysMarkedOnEveryStep() {
        DecisionResponse r = DecisionResponse.newBuilder().addChosen(1).addChosen(0)
            .addSteps(DecisionStep.newBuilder().setDecider(Decider.DECIDER_INTENDED_DELEGATION).setSubstituted(true)).build();
        DecisionResponse s = ImitationShards.withSteps(request(3, 0, 3), r, Decider.DECIDER_INTENDED_DELEGATION);
        assertEquals(3, s.getStepsCount());
        s.getStepsList().forEach(st -> assertTrue(st.getSubstituted()));
        // the log record's decider stands in for an unnamed one, the marker still kept
        DecisionResponse unnamed = DecisionResponse.newBuilder().addChosen(0)
            .addSteps(DecisionStep.newBuilder().setSubstituted(true)).build();
        DecisionResponse u = ImitationShards.withSteps(request(2, 1, 1), unnamed, Decider.DECIDER_INTENDED_DELEGATION);
        assertTrue(u.getSteps(0).getSubstituted());
        assertEquals(Decider.DECIDER_INTENDED_DELEGATION, u.getSteps(0).getDecider());
        // an answer that is Forge AI's own stays unmarked
        DecisionResponse own = ImitationShards.withSteps(request(2, 1, 1), DecisionResponse.newBuilder().addChosen(0).build(),
            Decider.DECIDER_INTENDED_DELEGATION);
        assertTrue(!own.getSteps(0).getSubstituted());
    }

    @Test
    void aMultiSelectBecomesOneStepPerPickThenDone() {
        DecisionResponse r = DecisionResponse.newBuilder().addChosen(2).addChosen(0)
            .addSteps(DecisionStep.newBuilder().setDecider(Decider.DECIDER_INTENDED_DELEGATION)).build();
        assertTrue(ImitationShards.needsSteps(r));
        DecisionResponse s = ImitationShards.withSteps(request(3, 0, 3), r, Decider.DECIDER_INTENDED_DELEGATION);
        assertEquals(3, s.getStepsCount());
        // step 1: candidates 0, 1, 2 and done; candidate 2 chosen
        assertEquals(4, s.getSteps(0).getCandidatesCount());
        assertEquals(2, s.getSteps(0).getCandidates(s.getSteps(0).getChosen()).getIndex());
        // step 2: candidates 0, 1 and done; candidate 0 chosen
        assertEquals(0, s.getSteps(1).getCandidates(s.getSteps(1).getChosen()).getIndex());
        // step 3: done
        assertTrue(s.getSteps(2).getCandidates(s.getSteps(2).getChosen()).getDone());
        assertEquals(java.util.List.of(2, 0), s.getChosenList());
        s.getStepsList().forEach(st -> assertEquals(Decider.DECIDER_INTENDED_DELEGATION, st.getDecider()));
        assertTrue(!ImitationShards.needsSteps(s));
    }

    /**
     * Blocks under pair limits (audit 2026-12-03, finding 2): a later step no longer offers the blocker already used,
     * as agent-core's own walk (ForgeSearchGame.fits) does not, and no "done" step follows when nothing fits.
     */
    @Test
    void stepsOfferOnlyWhatFitsThePairLimits() {
        long b1 = 11, b2 = 12, a1 = 21, a2 = 22;
        DecisionRequest q = DecisionRequest.newBuilder().setDecisionId(8)
            .setConstraints(SelectionConstraints.newBuilder().setMin(0).setMax(3)
                .addPairLimits(magicdosa.protocol.v1.PairLimit.newBuilder().setId(b1).setMax(1))
                .addPairLimits(magicdosa.protocol.v1.PairLimit.newBuilder().setId(b2).setMax(1)))
            .addCandidates(block(b1, a1)).addCandidates(block(b1, a2)).addCandidates(block(b2, a1)).build();
        DecisionResponse r = DecisionResponse.newBuilder().addChosen(0).addChosen(2)
            .addSteps(DecisionStep.newBuilder().setDecider(Decider.DECIDER_INTENDED_DELEGATION)).build();
        DecisionResponse s = ImitationShards.withSteps(q, r, Decider.DECIDER_INTENDED_DELEGATION);
        assertEquals(2, s.getStepsCount(), "two picks; nothing fits after them, so no done step");
        assertEquals(4, s.getSteps(0).getCandidatesCount()); // 0, 1, 2 and done
        assertEquals(java.util.List.of(2, -1), s.getSteps(1).getCandidatesList().stream()
            .map(c -> c.hasIndex() ? c.getIndex() : -1).toList(), "B1's other block is not offered again");
        assertEquals(2, s.getSteps(1).getCandidates(s.getSteps(1).getChosen()).getIndex());
    }

    /** A menace attacker (two blockers or none): the answer's picks are reordered so the walk completes it first. */
    @Test
    void aMenaceBlockIsCompletedBeforeAnotherPick() {
        long b1 = 11, b2 = 12, b3 = 13, a1 = 21, a2 = 22;
        DecisionRequest q = DecisionRequest.newBuilder().setDecisionId(9)
            .setConstraints(SelectionConstraints.newBuilder().setMin(0).setMax(6)
                .addPairLimits(magicdosa.protocol.v1.PairLimit.newBuilder().setId(a1).setMinIfAny(2))
                .addPairLimits(magicdosa.protocol.v1.PairLimit.newBuilder().setId(b1).setMax(1))
                .addPairLimits(magicdosa.protocol.v1.PairLimit.newBuilder().setId(b2).setMax(1))
                .addPairLimits(magicdosa.protocol.v1.PairLimit.newBuilder().setId(b3).setMax(1)))
            .addCandidates(block(b1, a1)).addCandidates(block(b3, a2)).addCandidates(block(b2, a1)).build();
        // Forge's order: B1 on the menace attacker, then B3 elsewhere, then B2 completing the menace block
        DecisionResponse r = DecisionResponse.newBuilder().addChosen(0).addChosen(1).addChosen(2).build();
        DecisionResponse s = ImitationShards.withSteps(q, r, Decider.DECIDER_INTENDED_DELEGATION);
        java.util.List<Integer> picks = s.getStepsList().stream()
            .map(st -> st.getCandidates(st.getChosen())).filter(c -> c.hasIndex()).map(c -> c.getIndex()).toList();
        assertEquals(java.util.List.of(0, 2, 1), picks);
        // after B1 alone the menace block is incomplete: no done
        assertTrue(s.getSteps(1).getCandidatesList().stream().noneMatch(c -> c.getDone()));
        assertEquals(0, magicdosa.agent.encoder.ShardWriter.UNFIT_STEPS.get());
    }

    private static Candidate block(long blocker, long attacker) {
        return Candidate.newBuilder().setBlock(magicdosa.protocol.v1.Block.newBuilder()
            .setBlockerId(blocker).setAttackerId(attacker)).build();
    }

    @Test
    void aSinglePickHasOneStepWithoutDone() {
        DecisionResponse r = DecisionResponse.newBuilder().addChosen(1).build();
        DecisionResponse s = ImitationShards.withSteps(request(3, 1, 1), r, Decider.DECIDER_INTENDED_DELEGATION);
        assertEquals(1, s.getStepsCount());
        assertEquals(3, s.getSteps(0).getCandidatesCount());
        assertEquals(1, s.getSteps(0).getChosen());
    }
}
