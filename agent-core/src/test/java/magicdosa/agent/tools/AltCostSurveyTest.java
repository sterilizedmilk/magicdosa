package magicdosa.agent.tools;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AltCostSurveyTest {
    @Test
    void nethergoyfEscapeCountsMinimalSetsWithFourCardTypes() {
        // Land, Creature, Instant, Sorcery, Artifact Creature: {I,S,AC}, {L,S,AC}, {L,I,AC}, {L,C,I,S}
        List<List<String>> types = List.of(List.of("Land"), List.of("Creature"), List.of("Instant"), List.of("Sorcery"),
            List.of("Artifact", "Creature"));
        var w = AltCostSurvey.minimalSets(5, 4, picked -> {
            Set<String> u = new HashSet<>();
            picked.forEach(i -> u.addAll(types.get(i)));
            return u.size() >= 4;
        }, List.of("a", "b", "c", "d", "e"));
        assertEquals(4, w.byObject());
    }

    @Test
    void collectEvidenceMergesCardsOfTheSameName() {
        // collect evidence 6 from three Lightning Bolts (1) and two 5-drops: 5+1 three ways by object, one by names
        List<Integer> mv = List.of(1, 1, 1, 5, 5);
        var w = AltCostSurvey.minimalSets(5, 6, picked -> picked.stream().mapToInt(mv::get).sum() >= 6,
            List.of("Bolt", "Bolt", "Bolt", "Five", "Five"));
        // {bolt, five} x 6 by object, {five, five} once
        assertEquals(7, w.byObject());
        assertEquals(2, w.byNames());
    }
}
