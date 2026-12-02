package magicdosa.agent.search;

import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.PairLimit;
import magicdosa.protocol.v1.SelectionConstraints;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 12-02 (mirror self-play, Rakdos on cee4ffb): blocks against a menace attacker (Moonshadow) dead-ended below its
 * minimum. The shadow's fill (first fitting pair until it may stop) picked one blocker for Moonshadow, gave the other
 * possible blocker to another attacker and stopped, so Forge refused the blocks (unintended fallback); in the search
 * tree the same dead end threw "no legal way to complete the selection" (search failed).
 */
class PairMinimumTest {
    private static final long X = 1, Y = 2, MENACE = 10, OTHER = 11;

    private static Candidate block(long blocker, long attacker) {
        return Candidate.newBuilder().setBlock(Block.newBuilder().setBlockerId(blocker).setAttackerId(attacker)).build();
    }

    /** Blockers X and Y (one block each); the menace attacker needs two blockers if blocked at all. */
    private static DecisionRequest request(Candidate... candidates) {
        SelectionConstraints.Builder c = SelectionConstraints.newBuilder().setMin(0).setMax(candidates.length)
            .addPairLimits(PairLimit.newBuilder().setId(X).setMax(1))
            .addPairLimits(PairLimit.newBuilder().setId(Y).setMax(1))
            .addPairLimits(PairLimit.newBuilder().setId(MENACE).setMinIfAny(2));
        return DecisionRequest.newBuilder().setType(DecisionType.DECISION_TYPE_DECLARE_BLOCKERS)
            .addAllCandidates(List.of(candidates)).setConstraints(c).build();
    }

    /** ShadowGame's fill: the first fitting candidate until the selection may stop. */
    private static List<Integer> fill(DecisionRequest r, List<Integer> chosen) {
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (!chosen.contains(i)) {
                remaining.add(i);
            }
        }
        List<Integer> out = new ArrayList<>(chosen);
        while (!ForgeSearchGame.mayStop(r, out) && out.size() < r.getConstraints().getMax()) {
            List<Integer> fit = ForgeSearchGame.fits(r, remaining, out);
            if (fit.isEmpty()) {
                break;
            }
            out.add(fit.get(0));
            remaining.remove(fit.get(0));
        }
        return out;
    }

    @Test
    void aStartedMinimumIsCompletedBeforeOtherPairs() {
        // X->menace chosen; Y could block the other attacker or complete the menace block
        DecisionRequest r = request(block(X, MENACE), block(Y, OTHER), block(Y, MENACE));
        assertEquals(List.of(2), ForgeSearchGame.fits(r, List.of(1, 2), List.of(0)));
        List<Integer> answer = fill(r, List.of(0));
        assertTrue(ForgeSearchGame.mayStop(r, answer), "fill stopped below the minimum: " + answer);
        assertEquals(List.of(0, 2), answer);
    }

    @Test
    void aMinimumThatCannotBeReachedIsNotStarted() {
        // only X can block the menace attacker: blocking it is never legal
        DecisionRequest r = request(block(X, MENACE), block(X, OTHER), block(Y, OTHER));
        assertEquals(List.of(1, 2), ForgeSearchGame.fits(r, List.of(0, 1, 2), List.of()));
    }

    @Test
    void everyStepOfAnySelectionMayStopOrContinue() {
        // the tree's walk: from every reachable partial selection, either it may stop or some pair fits
        DecisionRequest r = request(block(X, MENACE), block(Y, OTHER), block(Y, MENACE), block(X, OTHER));
        walk(r, new ArrayList<>());
    }

    private static void walk(DecisionRequest r, List<Integer> chosen) {
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (!chosen.contains(i)) {
                remaining.add(i);
            }
        }
        List<Integer> fit = ForgeSearchGame.fits(r, remaining, chosen);
        assertTrue(!fit.isEmpty() || ForgeSearchGame.mayStop(r, chosen), "dead end at " + chosen);
        for (int i : fit) {
            List<Integer> next = new ArrayList<>(chosen);
            next.add(i);
            walk(r, next);
        }
    }
}
