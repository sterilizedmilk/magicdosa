package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-01 (test-runner deck-decisions-1201): an agent seat whose dig choice (Birthing Ritual: "choose card(s) to put
 * into battlefield") is delegated to Forge AI was recorded twice: once as the typed request's delegation and once as a
 * plain {@code chooseEntitiesForEffect} delegation from ObservedAiController. Forge AI, computing the delegated answer,
 * calls back into the controller, which delegates again (a nested delegation) and leaves {@code forgeAi()}'s guard
 * reset; the outer answer then recorded itself. Each delegated choice must be recorded once.
 */
class NestedDelegationRecordTest {

    @Test
    void aDelegatedDigChoiceIsRecordedOnce() throws Exception {
        // seat 1 (an agent seat every decision of which is delegated to Forge AI) has Birthing Ritual and a creature;
        // its end step: look at seven, sacrifice, dig a creature onto the battlefield
        Scenario s = new Scenario("nested-dig-0", 5, 1);
        s.seat(0).deck("Plains", 60).library("Plains", "Plains", "Plains").hand("Plains").battlefield("Plains");
        s.seat(1).deck("Forest", 40).deck("Birthing Ritual", 4).deck("Young Wolf", 4).deck("Viscera Seer", 6)
            .deck("Gilded Goose", 6)
            .library("Forest", "Viscera Seer", "Forest", "Gilded Goose", "Forest", "Young Wolf", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Birthing Ritual", "Forest", "Young Wolf");
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        s.seat1Script = r -> null; // every seat-1 decision: Forge AI (an intended delegation)
        s.play(1);
        Map<String, Integer> delegated = s.sessionStats.delegated();
        int typed = delegated.entrySet().stream().filter(e -> e.getKey().startsWith("chooseEntitiesForEffect("))
            .mapToInt(Map.Entry::getValue).sum();
        assertTrue(typed > 0, "Birthing Ritual's dig was not asked: " + delegated);
        assertEquals(0, delegated.getOrDefault("chooseEntitiesForEffect", 0),
            "a delegated dig choice recorded a second, untyped delegation: " + delegated);
    }
}
