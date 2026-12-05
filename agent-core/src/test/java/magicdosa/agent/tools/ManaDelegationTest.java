package magicdosa.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class ManaDelegationTest {

    private static final int U = ManaPaymentSurvey.bits("U");
    private static final int R = ManaPaymentSurvey.bits("R");

    @Test
    @SuppressWarnings("unchecked")
    void parsesCostsLeft() {
        Object[] c = ManaDelegation.parse("{1}{U}{R/P}{W/U}");
        assertEquals(List.of(U, ManaPaymentSurvey.bits("WU")), c[0]);
        assertEquals(List.of(R), c[1]);
        assertEquals(1, c[2]);
    }

    /** Expressive Iteration paid with two Fiery Islets leaves the Mountain: Spell Snare is not castable, with Islet + Mountain it is. */
    @Test
    void castableAfterAWay() {
        ManaDelegation.untappedNonSource = Set.of();
        List<ManaDelegation.Item> hand = List.of(new ManaDelegation.Item("Spell Snare", "x", true, List.of(U), 0),
            new ManaDelegation.Item("Lightning Bolt", "y", true, List.of(R), 0));
        Map<Long, List<Integer>> mountainLeft = new LinkedHashMap<>();
        mountainLeft.put(3L, List.of(R));
        Map<Long, List<Integer>> isletLeft = new LinkedHashMap<>();
        isletLeft.put(2L, List.of(U | R));
        assertEquals(Set.of("Lightning Bolt"), ManaDelegation.castable(hand, mountainLeft));
        assertEquals(Set.of("Spell Snare", "Lightning Bolt"), ManaDelegation.castable(hand, isletLeft));
        assertTrue(ManaDelegation.covers(ManaDelegation.coverage(isletLeft), ManaDelegation.coverage(mountainLeft)));
        assertFalse(ManaDelegation.covers(ManaDelegation.coverage(mountainLeft), ManaDelegation.coverage(isletLeft)));
    }

    /** An ability that taps its own source (Fiery Islet's draw: {1}, {T}, sacrifice) needs that source left untapped. */
    @Test
    void abilityTappingItsSource() {
        ManaDelegation.untappedNonSource = Set.of();
        ManaDelegation.Item draw = new ManaDelegation.Item("Fiery Islet#2 ability", "z", true, List.of(), 1, 2L);
        Map<Long, List<Integer>> both = new LinkedHashMap<>();
        both.put(2L, List.of(U | R));
        both.put(3L, List.of(R));
        Map<Long, List<Integer>> onlyIslet = new LinkedHashMap<>();
        onlyIslet.put(2L, List.of(U | R));
        Map<Long, List<Integer>> onlyMountain = new LinkedHashMap<>();
        onlyMountain.put(3L, List.of(R));
        assertTrue(ManaDelegation.pays(draw, both));
        assertFalse(ManaDelegation.pays(draw, onlyIslet)); // the Islet cannot pay its own {1} and tap for the ability
        assertFalse(ManaDelegation.pays(draw, onlyMountain)); // the Islet was spent
    }
}
