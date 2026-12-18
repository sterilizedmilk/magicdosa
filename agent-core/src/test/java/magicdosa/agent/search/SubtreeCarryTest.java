package magicdosa.agent.search;

import magicdosa.protocol.v1.CarryOutcome;
import magicdosa.protocol.v1.CardRevealed;
import magicdosa.protocol.v1.CastSpell;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LibraryShuffled;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.RevealReason;
import magicdosa.protocol.v1.ZoneMove;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Subtree carry-over (2026-12-06, item E): every rule that starts a search afresh, and the budget a carried root gets
 * (no search when the subtree covers it, a top-up otherwise).
 */
class SubtreeCarryTest {
    private static final SearchConfig.Gumbel EVAL = new SearchConfig.Gumbel(false, 16, 50, 0.1, true);
    private static final int ME = 0;
    private static final int OPP = 1;

    /**
     * Seat 0 plays "a" or "b" at the root; after "a" the other seat passes (its node keyed by a hand it holds, two
     * hands dealt at random, as a copy keys the other seat's nodes) and seat 0 decides "K": x is worth 0.8, y 0.3; "b"
     * is worth 0.4.
     */
    private static final class Combo implements SearchGame {
        final AtomicInteger determinized = new AtomicInteger();

        @Override
        public int rootSeat() {
            return ME;
        }

        @Override
        public List<String> rootActions() {
            return List.of("a", "b");
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            determinized.incrementAndGet();
            String hand = rng.nextBoolean() ? "hand1" : "hand2";
            return chooser -> {
                if (chooser.choose(new Decision(ME, "start", rootActions())) == 1) {
                    return 0.4;
                }
                chooser.choose(new Decision(OPP, "opp " + hand, List.of("pass")));
                int k = chooser.choose(new Decision(ME, "K", List.of("x", "y")));
                if (k == SearchGame.Chooser.ROLLOUT) {
                    k = rng.nextInt(2);
                }
                return k == 0 ? 0.8 : 0.3;
            };
        }
    }

    /** The decision "K" as the next search's root: the same values, determinizations counted. */
    private static final class AtK implements SearchGame, SubtreeCarry.Root {
        final AtomicInteger determinized = new AtomicInteger();
        final String key;
        final String signature;

        AtK(String key, String signature) {
            this.key = key;
            this.signature = signature;
        }

        @Override
        public int rootSeat() {
            return ME;
        }

        @Override
        public List<String> rootActions() {
            return List.of("x", "y");
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            determinized.incrementAndGet();
            return chooser -> chooser.choose(new Decision(ME, "K", rootActions())) == 0 ? 0.8 : 0.3;
        }

        @Override
        public String rootNodeKey() {
            return key;
        }

        @Override
        public String rootNodeSignature() {
            return signature;
        }

        @Override
        public String rootNodeName(String rootAction) {
            return rootAction;
        }
    }

    private static final Map<String, String> SIGNATURES = Map.of("K", "PRIORITY|x,y");

    /** A previous search of 400 simulations that played "a". */
    private static SubtreeCarry.Previous previous() {
        IsMcts mcts = new IsMcts(SearchConfig.of(400).withGumbel(EVAL));
        mcts.search(new Combo(), 7);
        return new SubtreeCarry.Previous(mcts.lastTree(), SIGNATURES::get, ME, "a");
    }

    private static Event ev(Event.Builder b) {
        return b.build();
    }

    private static final Event OWN_CAST = ev(Event.newBuilder().setCastSpell(CastSpell.newBuilder().setSeat(ME)));
    private static final Event OWN_CAST_FROM_HAND = ev(Event.newBuilder().setZoneMove(ZoneMove.newBuilder()
        .setFrom(Zone.ZONE_HAND).setTo(Zone.ZONE_STACK).setOwnerSeat(ME)));
    private static final Event OWN_CAST_REVEAL = ev(Event.newBuilder().setCardRevealed(CardRevealed.newBuilder()
        .setReason(RevealReason.REVEAL_REASON_PLAYED_FROM_HIDDEN)));
    private static final Event OPP_PASS = ev(Event.newBuilder().setPassPriority(PassPriority.newBuilder().setSeat(OPP)));
    private static final Event OPP_CAST = ev(Event.newBuilder().setCastSpell(CastSpell.newBuilder().setSeat(OPP)));
    private static final Event DRAW = ev(Event.newBuilder().setZoneMove(ZoneMove.newBuilder()
        .setFrom(Zone.ZONE_LIBRARY).setTo(Zone.ZONE_HAND).setOwnerSeat(ME)));
    private static final Event REVEAL = ev(Event.newBuilder().setCardRevealed(CardRevealed.newBuilder()
        .setReason(RevealReason.REVEAL_REASON_REVEALED).setZone(Zone.ZONE_LIBRARY)));
    private static final Event SHUFFLE = ev(Event.newBuilder().setLibraryShuffled(LibraryShuffled.newBuilder().setSeat(ME)));
    private static final Event OPP_HAND_TO_GRAVEYARD = ev(Event.newBuilder().setZoneMove(ZoneMove.newBuilder()
        .setFrom(Zone.ZONE_HAND).setTo(Zone.ZONE_GRAVEYARD).setOwnerSeat(OPP)));

    @Test
    void ownDrawOnlyTellsTheViewersDrawsFromOtherChanges() {
        assertTrue(SubtreeCarry.ownDrawOnly(List.of(OWN_CAST, DRAW, OPP_PASS, DRAW), ME));
        assertFalse(SubtreeCarry.ownDrawOnly(List.of(DRAW, SHUFFLE), ME));
        assertFalse(SubtreeCarry.ownDrawOnly(List.of(DRAW, REVEAL), ME));
        assertFalse(SubtreeCarry.ownDrawOnly(List.of(OPP_HAND_TO_GRAVEYARD), ME));
        assertFalse(SubtreeCarry.ownDrawOnly(List.of(DRAW), OPP)); // the other seat's draw
    }

    @Test
    void carriesWhenNothingNewHappenedAndTheOpponentOnlyPassed() {
        SubtreeCarry.Decision d = SubtreeCarry.decide(previous(), new AtK("K", "PRIORITY|x,y"),
            List.of(OWN_CAST, OWN_CAST_FROM_HAND, OWN_CAST_REVEAL, OPP_PASS), ME);
        assertEquals(CarryOutcome.CARRY_OUTCOME_CARRIED, d.outcome());
        assertTrue(d.carried().visits() > 0);
    }

    @Test
    void theNodesBelowEachOpponentSampleAreMerged() {
        SubtreeCarry.Previous prev = previous();
        IsMcts.Edge a = prev.tree().root.edges.get("a");
        long below = 0;
        int nodes = 0;
        for (IsMcts.Node opp : a.next.values()) {
            for (IsMcts.Node k : opp.edges.get("pass").next.values()) {
                below += k.visits;
                nodes++;
            }
        }
        assertEquals(2, nodes, "one K node below each hand the other seat was dealt");
        SubtreeCarry.Found f = SubtreeCarry.find(prev, "K", "PRIORITY|x,y");
        assertEquals(2, f.nodes().size());
        assertEquals(below, f.visits());
        assertEquals(below, SubtreeCarry.merge(f.nodes()).visits);
    }

    @Test
    void publicInformationChangedStartsAfresh() {
        for (Event e : List.of(DRAW, REVEAL, SHUFFLE, OPP_HAND_TO_GRAVEYARD)) {
            assertTrue(SubtreeCarry.publicInfoChanged(List.of(OPP_PASS, e), ME), e.toString());
            assertEquals(CarryOutcome.CARRY_OUTCOME_PUBLIC_INFO,
                SubtreeCarry.decide(previous(), new AtK("K", "PRIORITY|x,y"), List.of(e), ME).outcome());
        }
        assertFalse(SubtreeCarry.publicInfoChanged(List.of(OWN_CAST, OWN_CAST_FROM_HAND, OWN_CAST_REVEAL, OPP_PASS), ME));
    }

    @Test
    void anOpponentActionTheTreeDidNotReachStartsAfresh() {
        assertTrue(SubtreeCarry.opponentActed(List.of(OPP_PASS, OPP_CAST), ME));
        assertFalse(SubtreeCarry.opponentActed(List.of(OPP_PASS, OWN_CAST), ME));
        // the opponent cast something: the new root's public state is not in the tree
        assertEquals(CarryOutcome.CARRY_OUTCOME_OPPONENT_ACTION,
            SubtreeCarry.decide(previous(), new AtK("K after a cast", "PRIORITY|x,y"), List.of(OPP_CAST), ME).outcome());
        // nobody acted, but the search never got to this state
        assertEquals(CarryOutcome.CARRY_OUTCOME_NOT_IN_TREE,
            SubtreeCarry.decide(previous(), new AtK("elsewhere", "PRIORITY|x,y"), List.of(OPP_PASS), ME).outcome());
    }

    @Test
    void aFingerprintMismatchStartsAfreshAndIsCountedApart() {
        // the same public state (key) but other candidates (L3)
        assertEquals(CarryOutcome.CARRY_OUTCOME_FINGERPRINT,
            SubtreeCarry.decide(previous(), new AtK("K", "PRIORITY|x,y,z"), List.of(OPP_PASS), ME).outcome());
    }

    @Test
    void aNodeOfAnotherDecisionTypeIsNeverCarried() {
        // the signature carries the type: a TARGET root does not take the PRIORITY node's statistics
        assertEquals(CarryOutcome.CARRY_OUTCOME_FINGERPRINT,
            SubtreeCarry.decide(previous(), new AtK("K", "TARGET|x,y"), List.of(OPP_PASS), ME).outcome());
        // and the real key holds the type: two requests that differ only in it never share a node
        DecisionRequest priority = DecisionRequest.newBuilder().setType(DecisionType.DECISION_TYPE_PRIORITY).setSeat(ME).build();
        DecisionRequest target = priority.toBuilder().setType(DecisionType.DECISION_TYPE_TARGET).build();
        assertNotEquals(CanonicalKey.node(priority).key(), CanonicalKey.node(target).key());
        assertNotEquals(ForgeSearchGame.signature(DecisionType.DECISION_TYPE_PRIORITY, List.of("x")),
            ForgeSearchGame.signature(DecisionType.DECISION_TYPE_TARGET, List.of("x")));
    }

    @Test
    void noPreviousSearchOrNoSinglePlayedActionStartsAfresh() {
        assertEquals(CarryOutcome.CARRY_OUTCOME_NO_PREVIOUS,
            SubtreeCarry.decide(null, new AtK("K", "PRIORITY|x,y"), List.of(), ME).outcome());
        SubtreeCarry.Previous p = previous();
        assertEquals(CarryOutcome.CARRY_OUTCOME_NO_PREVIOUS, SubtreeCarry.decide(new SubtreeCarry.Previous(p.tree(),
            p.signatures(), ME, null), new AtK("K", "PRIORITY|x,y"), List.of(), ME).outcome());
        // the other root action leads elsewhere
        assertEquals(CarryOutcome.CARRY_OUTCOME_NOT_IN_TREE, SubtreeCarry.decide(new SubtreeCarry.Previous(p.tree(),
            p.signatures(), ME, "b"), new AtK("K", "PRIORITY|x,y"), List.of(), ME).outcome());
    }

    private static SearchConfig budget24() {
        return SearchConfig.of(1).perCandidate(12, 1).withGumbel(EVAL); // 2 candidates x 12
    }

    @Test
    void aCarriedSubtreeThatCoversTheBudgetRunsNoSimulation() {
        AtK next = new AtK("K", "PRIORITY|x,y");
        SubtreeCarry.Decision d = SubtreeCarry.decide(previous(), next, List.of(OPP_PASS), ME);
        assertTrue(d.carried().visits() >= 24, "the previous search went that deep: " + d.carried().visits());
        SearchResult r = new IsMcts(budget24()).search(next, 3, null, false, d.carried(), 1.0);
        assertEquals(0, next.determinized.get());
        assertEquals(0, r.iterations);
        assertTrue(r.searched());
        assertTrue(r.carried);
        assertEquals(d.carried().visits(), r.inheritedVisits);
        assertEquals(0, r.chosen(), "x, the carried statistics' answer: " + r);
        assertEquals(r.inheritedVisits, r.visits(0) + r.visits(1));
        r.withCarry(CarryOutcome.CARRY_OUTCOME_CARRIED, 1.0);
        magicdosa.protocol.v1.SearchRun run = r.method().getRan();
        assertEquals(CarryOutcome.CARRY_OUTCOME_CARRIED, run.getCarry());
        assertTrue(run.getTreeReuse());
        assertEquals(0, run.getSimulations());
        assertEquals(r.inheritedVisits, run.getInheritedVisits());
    }

    @Test
    void aSmallerCarriedSubtreeIsToppedUpToTheBudget() {
        // a previous search too small to cover this root's budget
        IsMcts small = new IsMcts(SearchConfig.of(40).withGumbel(EVAL));
        small.search(new Combo(), 7);
        SubtreeCarry.Previous prev = new SubtreeCarry.Previous(small.lastTree(), SIGNATURES::get, ME, "a");
        AtK next = new AtK("K", "PRIORITY|x,y");
        SubtreeCarry.Decision d = SubtreeCarry.decide(prev, next, List.of(OPP_PASS), ME);
        long carried = d.carried().visits();
        assertTrue(carried > 0 && carried < 24, "carried " + carried);
        SearchResult r = new IsMcts(budget24()).search(next, 3, null, false, d.carried(), 1.0);
        assertEquals(24 - carried, r.iterations);
        assertEquals(24 - carried, next.determinized.get());
        assertEquals(24, r.visits(0) + r.visits(1), r.toString());
        assertEquals(0, r.chosen());
    }

    @Test
    void aFreshSearchMayGetTheFirstSearchMultiplier() {
        AtK next = new AtK("K", "PRIORITY|x,y");
        SearchResult r = new IsMcts(budget24()).search(next, 3, null, false, null, 1.5);
        assertEquals(36, r.budget);
        assertEquals(36, r.iterations);
        assertFalse(r.carried);
        SearchResult plain = new IsMcts(budget24()).search(new AtK("K", "PRIORITY|x,y"), 3);
        assertEquals(24, plain.budget);
    }

    @Test
    void carryingDoesNotChangeThePreviousTree() {
        SubtreeCarry.Previous prev = previous();
        Map<String, Long> before = new HashMap<>();
        prev.tree().root.edges.forEach((k, e) -> before.put(k, e.visits));
        AtK next = new AtK("K", "PRIORITY|x,y");
        SubtreeCarry.Decision d = SubtreeCarry.decide(prev, next, List.of(), ME);
        new IsMcts(SearchConfig.of(1000).withGumbel(EVAL)).search(next, 3, null, false, d.carried(), 1.0);
        Map<String, Long> after = new HashMap<>();
        prev.tree().root.edges.forEach((k, e) -> after.put(k, e.visits));
        assertEquals(before, after);
        assertEquals(d.carried().visits(), SubtreeCarry.find(prev, "K", "PRIORITY|x,y").visits());
    }

    @Test
    void ucb1IgnoresTheCarriedSubtree() {
        AtK next = new AtK("K", "PRIORITY|x,y");
        SubtreeCarry.Decision d = SubtreeCarry.decide(previous(), next, List.of(), ME);
        SearchResult r = new IsMcts(SearchConfig.of(24).withGumbel(null)).search(next, 3, null, false, d.carried(), 1.5);
        assertFalse(r.carried);
        assertEquals(24, r.budget, "the multiplier is Gumbel's too");
        assertEquals(24, r.iterations);
    }

    /**
     * humanlike-1213, izzet fdazorius-0-g1 turn 4 decision 17: a carried declare-attackers root where the subtree had
     * 33 visits on the attack (Q 0.405) and none on "no attack". The carried visits covered the budget, so no fresh
     * simulation ran; v_mix completed "no attack" at about 0.409 (root value 0.540), above the attack's Q, and with
     * qFloor 0 the normalized score gave it the whole bonus over a prior of -2.26 against -0.11: it answered on 0
     * visits. Now the unvisited entrant gets a simulation of its own first, and only visited candidates answer.
     */
    @Test
    void aCarriedEntrantWithoutVisitsGetsASimulationBeforeItCanAnswer() {
        final class Attack implements SearchGame, SubtreeCarry.Root {
            final AtomicInteger asked = new AtomicInteger();

            @Override
            public int rootSeat() {
                return ME;
            }

            @Override
            public List<String> rootActions() {
                return List.of("attack", "done");
            }

            @Override
            public double rootValue() {
                return 0.540;
            }

            @Override
            public float[] rootPriors() {
                return new float[] {(float) Math.exp(-0.11), (float) Math.exp(-2.26)};
            }

            @Override
            public Simulation determinize(SplittableRandom rng) {
                return chooser -> {
                    int c = chooser.choose(new Decision(ME, "declare", rootActions()));
                    if (c == 1) {
                        asked.incrementAndGet();
                    }
                    return c == 1 ? 0.30 : 0.405;
                };
            }

            @Override
            public String rootNodeKey() {
                return "declare";
            }

            @Override
            public String rootNodeSignature() {
                return "DECLARE_ATTACKERS|attack,done";
            }

            @Override
            public String rootNodeName(String rootAction) {
                return rootAction;
            }
        }
        IsMcts.Node merged = new IsMcts.Node(ME);
        IsMcts.Edge attack = new IsMcts.Edge("attack", 1);
        attack.visits = 33;
        attack.reward = 33 * 0.405;
        merged.edges.put("attack", attack);
        merged.edges.put("done", new IsMcts.Edge("done", 2));
        merged.visits = 33;
        Attack game = new Attack();
        SearchConfig.Gumbel baseline = new SearchConfig.Gumbel(false, 16, 50, 0.1, true, true, 0, 0);
        SearchResult r = new IsMcts(SearchConfig.of(1).perCandidate(12, 1).withGumbel(baseline))
            .search(game, 3, null, false, new SubtreeCarry.Carried(merged, game), 1.0);
        assertTrue(r.carried);
        assertEquals(33, r.inheritedVisits);
        assertEquals(0, r.chosen(), "the attack: " + r);
        assertEquals(1, r.iterations, "the carried visits cover the budget of 24; the warm-up runs on top");
        assertEquals(1, game.asked.get());
        assertEquals(1, r.visits(1));
    }
}
