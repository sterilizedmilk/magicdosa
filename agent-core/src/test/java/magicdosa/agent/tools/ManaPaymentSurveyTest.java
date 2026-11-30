package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaPaymentSurvey.Cost;
import magicdosa.agent.tools.ManaPaymentSurvey.Group;
import magicdosa.agent.tools.ManaPaymentSurvey.Opt;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static magicdosa.agent.tools.ManaPaymentSurvey.bits;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ManaPaymentSurveyTest {
    private static Group group(String label, int n, Opt... opts) {
        List<Long> ids = new ArrayList<>();
        for (long i = 0; i < n; i++) {
            ids.add(100 + i);
        }
        return new Group(label, List.of(opts), ids);
    }

    private static Opt plain(String colors) {
        return new Opt(bits(colors), 1, false, "");
    }

    private static Cost cost(int generic, String... colors) {
        List<Integer> spec = new ArrayList<>();
        for (String c : colors) {
            spec.add(bits(c));
        }
        return new Cost(spec, List.of(), generic);
    }

    @Test
    void lightningBoltWithAMountainAndADualHasTwoWays() {
        List<Group> g = List.of(group("Mountain", 1, plain("R")), group("Island", 1, plain("U")),
            group("Steam Vents", 1, plain("UR")));
        var w = ManaPaymentSurvey.enumerate(g, cost(0, "R"));
        assertEquals(2, w.merged());
        var a = ManaPaymentSurvey.stepwise(g, cost(0, "R"));
        assertEquals(1.0, a.asked(), 1e-9);
        assertEquals(2.0, a.candidates(), 1e-9);
    }

    @Test
    void identicalLandsMergeAndDifferentLeftoversDoNot() {
        // {1}{R} from three Mountains and two U/R duals: MM, M+dual, dual+dual leave different mana
        List<Group> g = List.of(group("Mountain", 3, plain("R")), group("dual", 2, plain("UR")));
        var w = ManaPaymentSurvey.enumerate(g, cost(1, "R"));
        assertEquals(3, w.merged());
        assertEquals(3, w.raw());
        assertEquals(3 + 3 * 2 + 1, w.physical()); // C(3,2) + 3*2 + C(2,2)
    }

    @Test
    void anExceptionIsNeverMergedWithAPlainSourceOfTheSameColours() {
        List<Group> g = List.of(group("Fiery Islet", 1, new Opt(bits("UR"), 1, true, "life")),
            group("Steam Vents", 1, plain("UR")));
        assertEquals(2, ManaPaymentSurvey.enumerate(g, cost(0, "R")).merged());
    }

    @Test
    void identicalExceptionTokensMergeButTheStrictCountTellsThemApart() {
        List<Group> g = List.of(group("Spawn", 3, new Opt(bits("C"), 1, true, "sac")));
        var w = ManaPaymentSurvey.enumerate(g, cost(1));
        assertEquals(1, w.merged());
        assertEquals(3, w.strict());
    }

    @Test
    void phyrexianWithoutTheColourIsPaidWithLife() {
        List<Group> g = List.of(group("Mountain", 2, plain("R")));
        Cost growth = new Cost(List.of(), List.of(bits("G")), 0);
        assertEquals(1, ManaPaymentSurvey.enumerate(g, growth).merged());
    }

    @Test
    void mysticGateFiltersAnotherSourcesBlueIntoTwoWhite() {
        // {W}{W} from Mystic Gate and an Island: the Island pays the filter's {W/U}, the Gate makes WW
        List<Group> g = List.of(group("Mystic Gate", 1, new Opt(bits("C"), 1, false, ""),
            new Opt(bits("WU"), 2, false, "", bits("WU"))), group("Island", 1, plain("U")));
        var w = ManaPaymentSurvey.enumerate(g, cost(0, "W", "W"));
        assertEquals(1, w.merged());
    }

    @Test
    void costFromTheScriptTakesTheAmountPaid() {
        boolean[] approx = {false};
        // Prismatic Ending, X = 2: {X}{W} paid with three mana
        Cost c = ManaPaymentSurvey.cost(List.of(new ManaPaymentSurvey.ScriptCost(List.of("X", "W"), false)), 3,
            List.of("W", "U", "B"), approx);
        assertEquals(2, c.generic());
        assertEquals(List.of(bits("W")), c.specific());
        // Orim's Chant kicked: {W} + kicker {W}
        Cost k = ManaPaymentSurvey.cost(List.of(new ManaPaymentSurvey.ScriptCost(List.of("W"), false),
            new ManaPaymentSurvey.ScriptCost(List.of("W", "W"), false)), 2, List.of("W", "W"), approx);
        assertEquals(2, k.specific().size());
    }
}
