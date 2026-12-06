package magicdosa.agent.shadow;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.PairLimit;
import magicdosa.protocol.v1.SelectionConstraints;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 12-07 (G7, gen0-prep eca0f01 rerun, Rakdos, efrakdos-2-g1 D26): the agent seat's only possible blocker could block
 * only a menace attacker, which needs two. The request (as logged: max 1, the blocker's limit 1, the attacker's
 * minimum 2) has one candidate and no legal pick, so the only answer is no blocks. The shadow searched it; the copy's
 * engine never asks such a decision, so all 12 simulations failed ("root decision differs ... vs searched done") and
 * the network alone answered. Now it is answered without a search, as one candidate is.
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
}
