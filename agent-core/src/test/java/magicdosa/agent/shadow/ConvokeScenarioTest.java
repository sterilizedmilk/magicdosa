package magicdosa.agent.shadow;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Convoke (Chord of Calling, the Yawgmoth deck; yawgmoth-combo-1205: 19,921 unclassified chooseCardsForConvokeOrImprovise
 * calls, Forge AI chose the creatures): an agent seat chooses the creatures one at a time in a real payment, a cost check
 * asks nothing and counts nothing, the choice is public with the shard each creature paid, and the shadow asks the same
 * questions (seat 0) or replays it from the record (seat 1).
 */
class ConvokeScenarioTest {
    private static final String CHORD = "Chord of Calling";

    private static Scenario scenario(String name) {
        Scenario s = new Scenario(name, 5, 0);
        for (int seat = 0; seat < 2; seat++) {
            s.seat(seat).deck("Forest", 20).deck(CHORD, 4).deck("Young Wolf", 4).deck("Carrion Feeder", 4)
                .deck("Samwise Gamgee", 4).deck("Gilded Goose", 4)
                .library("Young Wolf", "Forest", "Carrion Feeder", "Forest", "Young Wolf", "Forest")
                .hand(CHORD)
                .battlefield("Forest", "Forest", "Young Wolf", "Carrion Feeder", "Samwise Gamgee", "Gilded Goose");
        }
        return s;
    }

    private static boolean convoke(DecisionRequest q) {
        return q.getType() == DecisionType.DECISION_TYPE_CHOOSE_CARDS && q.getContext().getEnginePrompt().equals("convoke");
    }

    private static DecisionResponse pick(DecisionRequest q, int i) {
        return DecisionResponse.newBuilder().setGameId(q.getGameId()).setDecisionId(q.getDecisionId()).addChosen(i).build();
    }

    /** Casts Chord once, taps a creature at every convoke step; the rest: null (the seat's default). */
    private static Function<DecisionRequest, DecisionResponse> chordScript(int[] convokeAsked) {
        boolean[] cast = {false};
        return q -> {
            if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY && !cast[0]) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).hasCastSpell() && name(q, q.getCandidates(i).getCastSpell().getCardId()).equals(CHORD)) {
                        cast[0] = true;
                        return pick(q, i);
                    }
                }
            }
            if (convoke(q)) {
                convokeAsked[0]++;
                assertTrue(q.getConstraints().getMax() == 1, "one card per step: " + q.getConstraints());
                return q.getCandidatesCount() == 0 ? null : pick(q, 0);
            }
            return null;
        };
    }

    private static List<Event> convokeChoices(Scenario s, int seat) {
        synchronized (s.events) {
            return s.events.stream().filter(e -> e.hasResolutionChoice() && e.getResolutionChoice().getSeat() == seat
                && e.getResolutionChoice().getEnginePrompt().equals("chooseCardsForConvokeOrImprovise")).toList();
        }
    }

    private static void clean(Scenario s, ShadowGame.Result r) {
        String why = s.name + " samples: " + r.samples;
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(List.of(), r.replayMismatches, "the other seat's replay: " + why);
        assertEquals(java.util.Map.of(), s.sessionStats.unclassified(), s.name + ": unclassified decisions");
    }

    @Test
    void agentSeatChoosesConvokeCreatures() throws Exception {
        int[] asked = {0};
        Scenario s = scenario("convoke-seat0");
        s.script = chordScript(asked);
        ShadowGame.Result r = s.play(1);
        clean(s, r);
        assertTrue(asked[0] > 0, "no convoke step was asked");
        List<Event> choices = convokeChoices(s, 0);
        assertEquals(1, choices.size(), "one public convoke choice per cast");
        var c = choices.get(0).getResolutionChoice();
        assertTrue(c.getChosenCount() > 0, "the scripted creatures were not tapped: " + c);
        assertEquals(c.getChosenCount(), c.getValuesCount(), "a shard per creature: " + c);
    }

    /** Seat 1 (another agent seat) convokes on seat 0's turn: seat 0's shadow replays its choice from the record. */
    @Test
    void otherSeatConvokeIsReplayed() throws Exception {
        int[] asked = {0};
        Scenario s = scenario("convoke-seat1");
        s.script = q -> {
            for (int i = 0; i < q.getCandidatesCount(); i++) {
                if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY && q.getCandidates(i).hasPass()) {
                    return pick(q, i); // seat 0 only passes
                }
            }
            return null;
        };
        s.seat1Script = chordScript(asked);
        ShadowGame.Result r = s.play(1);
        clean(s, r);
        assertTrue(asked[0] > 0, "seat 1 was not asked a convoke step");
        List<Event> choices = convokeChoices(s, 1);
        assertEquals(1, choices.size(), "seat 1's convoke choice is public");
        assertTrue(choices.get(0).getResolutionChoice().getChosenCount() > 0, choices.get(0).toString());
    }

    private static String name(DecisionRequest q, long id) {
        for (var g : q.getObservation().getObjectsList()) {
            if (g.getId() == id) {
                String oracle = g.getOracleId();
                return oracle.isEmpty() ? "?" : Scenario.keys().forgeName(oracle);
            }
        }
        return "?";
    }
}
