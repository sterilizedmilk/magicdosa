package magicdosa.agent.search;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Identical root candidates are one arm (2026-11-29 log review, finding 5: Mountain#29 and Mountain#30 of an Arid Mesa
 * search got 48 and 112 visits): the budget is spent once per arm, the answer is the representative, and every member
 * reports the arm's statistics.
 */
class RootArmsTest {

    private static GameObject card(long id, Zone zone, String oracle, boolean tapped) {
        return GameObject.newBuilder().setId(id).setZone(zone).setOwnerSeat(0).setOracleId(oracle).setFace(1)
            .setTapped(tapped).build();
    }

    private static DecisionRequest search(GameObject... cards) {
        DecisionRequest.Builder r = DecisionRequest.newBuilder().setSeat(0)
            .setObservation(Observation.newBuilder().addAllObjects(List.of(cards)));
        for (GameObject g : cards) {
            r.addCandidates(Candidate.newBuilder().setCardId(g.getId()));
        }
        r.addCandidates(Candidate.newBuilder().setCardId(999)); // names no object of the observation
        r.addCandidates(Candidate.newBuilder().setCardId(998));
        return r.build();
    }

    @Test
    void onlyTheSameActionOnIdenticalObjectsCompareEqual() {
        DecisionRequest r = search(card(29, Zone.ZONE_LIBRARY, "mountain", false), card(30, Zone.ZONE_LIBRARY, "mountain", false),
            card(31, Zone.ZONE_LIBRARY, "island", false), card(40, Zone.ZONE_BATTLEFIELD, "mountain", true),
            card(41, Zone.ZONE_BATTLEFIELD, "mountain", false));
        List<String> names = new ArrayList<>();
        for (Candidate c : r.getCandidatesList()) {
            names.add(CanonicalKey.contentName(r, c));
        }
        assertEquals(names.get(0), names.get(1), "two library Mountains");
        assertNotEquals(names.get(0), names.get(2), "a Mountain and an Island");
        assertNotEquals(names.get(3), names.get(4), "tapped and untapped");
        assertNotEquals(names.get(5), names.get(6), "IDs that name no object never merge");
    }

    /** Seat 0 picks among a0..a3; a1 is the same move as a0 (its member). */
    private record Duplicates(double[] value) implements SearchGame {
        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            return List.of("a0", "a1", "a2", "a3");
        }

        @Override
        public Map<String, String> rootArms() {
            return Map.of("a1", "a0");
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            return chooser -> value[chooser.choose(new Decision(0, "root", rootActions()))];
        }
    }

    @Test
    void anArmIsSearchedOnceAndItsMembersReportItsStatistics() {
        for (SearchConfig.Gumbel g : java.util.Arrays.asList(new SearchConfig.Gumbel(false, 16, 50, 0.1, true), null)) {
            SearchResult r = new IsMcts(SearchConfig.of(1).perCandidate(12, 1).withGumbel(g))
                .search(new Duplicates(new double[] {0.8, 0.8, 0.4, 0.5}), 7);
            assertEquals(36, r.budget, "three arms x 12");
            assertEquals(r.visits(0), r.visits(1), "the member reports the arm's visits");
            assertTrue(r.visits(0) + r.visits(2) + r.visits(3) <= r.budget, r.toString());
            assertEquals(0, r.chosen(), "the answer is the representative: " + r);
            SearchResult.Step first = r.steps.get(0);
            assertEquals(first.mean()[0], first.mean()[1], 0, "and its mean value");
        }
    }
}
