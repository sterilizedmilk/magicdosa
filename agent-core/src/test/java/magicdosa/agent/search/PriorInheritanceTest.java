package magicdosa.agent.search;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class PriorInheritanceTest {
    /** The inherited actions keep the network's mass on them, shared as the improved policy shares it. */
    @Test
    void blendKeepsTheNetworksMassOnTheInheritedActions() {
        float[] p = {0.6f, 0.3f, 0.1f};
        List<String> actions = List.of("done", "mountain", "pass");
        float[] out = PriorInheritance.blend(p, actions, Map.of("done", 0.1, "mountain", 0.9));
        assertEquals(0.09, out[0], 1e-6);
        assertEquals(0.81, out[1], 1e-6);
        assertEquals(0.1, out[2], 1e-6); // not inherited: the network's own
    }

    @Test
    void nothingToShareLeavesTheNetworksPolicy() {
        float[] p = {0.5f, 0.5f};
        assertSame(p, PriorInheritance.blend(p, List.of("a", "b"), Map.of("c", 1.0)));
        assertArrayEquals(p, PriorInheritance.blend(p, List.of("a", "b"), Map.of("a", 0.0)));
    }

    @Test
    void modes() {
        assertEquals(PriorInheritance.Mode.OFF, PriorInheritance.mode("off"));
        assertEquals(PriorInheritance.Mode.POLICY, PriorInheritance.mode("policy"));
        assertEquals(PriorInheritance.Mode.POLICY_AND_Q, PriorInheritance.mode("q"));
    }
}
