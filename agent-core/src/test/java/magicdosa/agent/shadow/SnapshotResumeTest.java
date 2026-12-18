package magicdosa.agent.shadow;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.IsMcts;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Prototype (branch cost §4.1, 2026-12-18; IsMcts.SNAPSHOT_GROUP / SNAPSHOTS, off by default): simulations of one deal
 * resume from a copy an earlier one kept at a priority request inside the tree. In a game with no randomness after the
 * deal (the libraries dealt, the policy head's playout deterministic) a resumed simulation plays as a replay from the
 * root would: the search answers the same with and without snapshots.
 */
class SnapshotResumeTest {

    /** Uniform priors; the value grows as the other seat's life falls (so the search's answer depends on the play). */
    private static final class LifeNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            int seat = request.getSeat();
            int mine = request.getObservation().getPlayers(seat).getLife();
            int theirs = request.getObservation().getPlayers(1 - seat).getLife();
            return new Evaluation(p, Math.max(0, Math.min(1, 0.5 + (mine - theirs) / 40.0)));
        }

        @Override
        public void close() {
        }
    }

    private static Scenario burn(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .library("Mountain", "Lightning Bolt", "Mountain", "Monastery Swiftspear", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Monastery Swiftspear", "Mountain")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 40).deck("Ancient Stirrings", 20)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Ancient Stirrings", "Forest")
            .battlefield("Forest", "Forest");
        return s;
    }

    private record Run(List<String> answers, LiveShadow.Stats stats) {
    }

    private static Run run(int group, boolean snapshots) throws Exception {
        int g0 = IsMcts.SNAPSHOT_GROUP;
        boolean s0 = IsMcts.SNAPSHOTS;
        boolean carry = magicdosa.agent.search.SubtreeCarry.ON;
        IsMcts.SNAPSHOT_GROUP = group;
        IsMcts.SNAPSHOTS = snapshots;
        magicdosa.agent.search.SubtreeCarry.ON = false;
        magicdosa.agent.model.LeafNetwork.use(new LifeNetwork(), "life");
        try {
            Scenario s = burn("snapshot-" + group); // one name: the name seeds the game
            s.search = SearchConfig.of(1).perCandidate(12, 1).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));
            ShadowGame.Result r = s.play(1);
            assertEquals(r.decisions, r.decisionsMatched, s.stats.line());
            List<String> answers = new ArrayList<>();
            for (DecisionResponse d : new ArrayList<>(s.responses)) {
                answers.add(d.getChosenList().toString());
            }
            return new Run(answers, s.stats);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            IsMcts.SNAPSHOT_GROUP = g0;
            IsMcts.SNAPSHOTS = s0;
            magicdosa.agent.search.SubtreeCarry.ON = carry;
        }
    }

    /** Grouped deals without snapshots (the walk replays from the root) and with them give the same search. */
    @Test
    void resumedSimulationsPlayAsReplaysFromTheRootWould() throws Exception {
        Run grouped = run(3, false);
        Run resumed = run(3, true);
        String why = resumed.stats().line();
        System.out.println("snapshot scenario, grouped: " + grouped.stats().line());
        System.out.println("snapshot scenario, resumed: " + why);
        assertTrue(resumed.stats().search.getOrDefault("snapshot: taken", 0) > 0, why);
        assertTrue(resumed.stats().search.entrySet().stream()
            .anyMatch(e -> e.getKey().startsWith("snapshot: resumed") && e.getValue() > 0), why);
        assertTrue(resumed.stats().search.keySet().stream().noneMatch(k -> k.startsWith("problem: snapshot")), why);
        assertEquals(grouped.stats().simulations, resumed.stats().simulations, why);
        assertEquals(grouped.stats().backedUp, resumed.stats().backedUp, why);
        assertEquals(grouped.answers(), resumed.answers(), why);
        assertTrue(ForgeSearchGame.SNAPSHOT_NANOS.sum() > 0);
    }
}
