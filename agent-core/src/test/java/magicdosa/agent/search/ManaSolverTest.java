package magicdosa.agent.search;

import magicdosa.adapter.forge.ManaSolver;
import magicdosa.adapter.forge.ManaSolver.Kind;
import magicdosa.adapter.forge.ManaSolver.Need;
import magicdosa.adapter.forge.ManaSolver.Option;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static magicdosa.adapter.forge.ManaSolver.ANY;
import static magicdosa.adapter.forge.ManaSolver.B;
import static magicdosa.adapter.forge.ManaSolver.C;
import static magicdosa.adapter.forge.ManaSolver.G;
import static magicdosa.adapter.forge.ManaSolver.R;
import static magicdosa.adapter.forge.ManaSolver.U;
import static magicdosa.adapter.forge.ManaSolver.W;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The exact payability check of mana payment A′ (docs/mana-payment.md). */
class ManaSolverTest {
    private static Need color(int c) {
        return new Need(c, false, false);
    }

    private static List<Need> generic(int n, Need... colored) {
        List<Need> out = new ArrayList<>(List.of(colored));
        for (int i = 0; i < n; i++) {
            out.add(Need.generic());
        }
        return out;
    }

    private static Kind land(int colors, int count) {
        return new Kind(List.of(new Option(colors, 1, 0)), count);
    }

    @Test
    void dualMustPayTheColourOnlyItMakes() {
        // {U}{R} with Steam Vents and two Mountains: Vents must be blue
        assertTrue(ManaSolver.payable(List.of(color(U), color(R)), List.of(), List.of(land(U | R, 1), land(R, 2)), 0));
        // {U}{U} with one Vents and Mountains: not payable
        assertFalse(ManaSolver.payable(List.of(color(U), color(U)), List.of(), List.of(land(U | R, 1), land(R, 2)), 0));
    }

    @Test
    void hybridAndGenericAndColourless() {
        // {1}{W/U} with a Plains: two units needed
        assertFalse(ManaSolver.payable(generic(1, color(W | U)), List.of(), List.of(land(W, 1)), 0));
        assertTrue(ManaSolver.payable(generic(1, color(W | U)), List.of(), List.of(land(W, 1), land(R, 1)), 0));
        // {C} only with colourless mana
        assertFalse(ManaSolver.payable(List.of(color(C)), List.of(), List.of(land(R, 3)), 0));
        assertTrue(ManaSolver.payable(List.of(color(C)), List.of(), List.of(land(C, 1)), 0));
    }

    @Test
    void phyrexianByLifeOrColour() {
        Need gp = new Need(G, true, false);
        assertTrue(ManaSolver.payable(List.of(gp), List.of(), List.of(), 2));
        assertFalse(ManaSolver.payable(List.of(gp), List.of(), List.of(), 1));
        assertTrue(ManaSolver.payable(List.of(gp), List.of(), List.of(land(G, 1)), 0));
    }

    @Test
    void twoGenericOrColour() {
        Need twoW = new Need(W, false, true);
        assertTrue(ManaSolver.payable(List.of(twoW), List.of(), List.of(land(W, 1)), 0));
        assertTrue(ManaSolver.payable(List.of(twoW), List.of(), List.of(land(B, 2)), 0));
        assertFalse(ManaSolver.payable(List.of(twoW), List.of(), List.of(land(B, 1)), 0));
    }

    @Test
    void lifeCostOfASourceCounts() {
        // Fiery Islet: U or R for 1 life
        Kind islet = new Kind(List.of(new Option(U | R, 1, 1)), 1);
        assertTrue(ManaSolver.payable(List.of(color(R)), List.of(), List.of(islet), 1));
        assertFalse(ManaSolver.payable(List.of(color(R)), List.of(), List.of(islet), 0));
    }

    @Test
    void poolAndExtraUnitsAndMultiManaSources() {
        assertTrue(ManaSolver.payable(generic(1, color(R)), List.of(R, U), List.of(), 0));
        assertFalse(ManaSolver.payable(generic(1, color(R)), List.of(U, U), List.of(), 0));
        // a source making two units of W or U pays {W}{U}
        Kind two = new Kind(List.of(new Option(W | U, 2, 0)), 1);
        assertTrue(ManaSolver.payable(List.of(color(W), color(U)), List.of(), List.of(two), 0));
    }

    @Test
    void aFilterNeedsAnotherSourceForItsOwnCost() {
        // Mystic Gate: {W/U}, {T}: add two of W/U (planning decision 3)
        Kind gate = new Kind(List.of(new Option(W | U, 2, 0, List.of(color(W | U)))), 1);
        // {W}{W} with the Gate and a Plains: the Plains pays the Gate, the Gate makes W W
        assertTrue(ManaSolver.payable(List.of(color(W), color(W)), List.of(), List.of(gate, land(W, 1)), 0));
        // the Gate alone cannot pay its own cost
        assertFalse(ManaSolver.payable(List.of(color(W)), List.of(), List.of(gate), 0));
        // a Mountain cannot pay {W/U}
        assertFalse(ManaSolver.payable(List.of(color(W)), List.of(), List.of(gate, land(R, 1)), 0));
        // {2}{W}{U} with the Gate and Plains + Island: four units from three sources
        assertTrue(ManaSolver.payable(generic(1, color(W), color(U)), List.of(), List.of(gate, land(W, 1), land(U, 1)), 0));
    }

    @Test
    void aCardWithTwoAbilitiesIsUsedOnce() {
        // a card with {T}: Add {B} or {G} (two options) cannot pay both {B} and {G}
        Kind talisman = new Kind(List.of(new Option(B, 1, 0), new Option(G, 1, 0)), 1);
        assertFalse(ManaSolver.payable(List.of(color(B), color(G)), List.of(), List.of(talisman), 0));
        assertTrue(ManaSolver.payable(List.of(color(B), color(G)), List.of(), List.of(talisman, land(G, 1)), 0));
    }

    @Test
    void largeBoardStaysSmall() {
        // Azorius-like: {3}{W}{W} with many duals
        ManaSolver s = ManaSolver.of(List.of(land(W | U, 4), land(U, 3), land(W, 2), land(U | R, 1), land(C, 1)));
        assertTrue(s.solve(generic(3, color(W), color(W)), List.of(), 0));
        assertFalse(s.solve(generic(11, color(W), color(W)), List.of(), 0));
        assertTrue(s.steps() < 20_000, "steps " + s.steps());
        assertTrue(ManaSolver.payable(generic(2, color(ANY)), List.of(), List.of(land(R, 3)), 0));
    }
}
