package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaPaymentSurvey.Cost;
import magicdosa.agent.tools.ManaPaymentSurvey.Group;
import magicdosa.agent.tools.ManaPaymentSurvey.Ctx;
import magicdosa.agent.tools.ManaPaymentSurvey.Opt;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.GameObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static magicdosa.agent.tools.ManaPaymentSurvey.bits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    private static GameObject obj(boolean sick, String... colors) {
        return GameObject.newBuilder().setId(1).setSummoningSick(sick)
            .setCharacteristics(Characteristics.newBuilder().addAllColors(List.of(colors))).build();
    }

    private static Ctx ctx(boolean legendary, boolean convoke, int foods) {
        return new Ctx(Set.of(), 0, false, false, false, false, legendary, convoke, foods);
    }

    @Test
    void cityOfBrassIsAnExceptionAndNotMergedWithAMountain() {
        List<Opt> city = ManaPaymentSurvey.options("City of Brass", "Land", obj(false), ctx(false, false, 0), Map.of());
        assertEquals(1, city.size());
        assertTrue(city.get(0).exception());
        List<Group> g = List.of(new Group("City", city, List.of(1L)), group("Mountain", 1, plain("R")));
        assertEquals(2, ManaPaymentSurvey.enumerate(g, cost(0, "R")).merged());
    }

    @Test
    void gildedGooseNeedsAFoodAndNoSummoningSickness() {
        String types = "Creature Bird";
        assertNull(ManaPaymentSurvey.options("Gilded Goose", types, obj(false, "G"), ctx(false, false, 0), Map.of()));
        assertNull(ManaPaymentSurvey.options("Gilded Goose", types, obj(true, "G"), ctx(false, false, 1), Map.of()));
        List<Opt> goose = ManaPaymentSurvey.options("Gilded Goose", types, obj(false, "G"), ctx(false, false, 1), Map.of());
        assertEquals(ManaPaymentSurvey.ANY, goose.get(0).mask());
        assertTrue(goose.get(0).exception());
    }

    @Test
    void delightedHalflingMakesAnyColourOnlyForALegendarySpell() {
        String types = "Creature Halfling Citizen";
        assertEquals(1, ManaPaymentSurvey.options("Delighted Halfling", types, obj(false, "G"), ctx(false, false, 0),
            Map.of()).size());
        List<Opt> legendary = ManaPaymentSurvey.options("Delighted Halfling", types, obj(false, "G"), ctx(true, false, 0),
            Map.of());
        assertEquals(2, legendary.size());
        assertTrue(legendary.get(1).exception());
    }

    @Test
    void aSummoningSickDryadArborMakesNoMana() {
        String types = "Land Creature Forest Dryad";
        assertNull(ManaPaymentSurvey.options("Dryad Arbor", types, obj(true, "G"), ctx(false, false, 0), Map.of()));
        assertEquals(bits("G"), ManaPaymentSurvey.options("Dryad Arbor", types, obj(false, "G"), ctx(false, false, 0),
            Map.of()).get(0).mask());
    }

    @Test
    void convokeTapsCreaturesEvenSummoningSickOnes() {
        // Chord of Calling, X = 1: {1}{G}{G}{G} from two Forests and two summoning-sick green creatures
        List<Opt> wolf = ManaPaymentSurvey.options("Young Wolf", "Creature Wolf", obj(true, "G"), ctx(false, true, 0),
            Map.of());
        assertEquals(1, wolf.size());
        assertTrue(wolf.get(0).exception());
        List<Opt> seer = ManaPaymentSurvey.options("Viscera Seer", "Creature Vampire Wizard", obj(false, "B"),
            ctx(false, true, 0), Map.of());
        List<Group> g = List.of(group("Forest", 2, plain("G")), new Group("Young Wolf", wolf, List.of(1L, 2L)),
            new Group("Viscera Seer", seer, List.of(3L)));
        var w = ManaPaymentSurvey.enumerate(g, cost(1, "G", "G", "G"));
        // FF+W+W (the Seer stays), FF+W+Seer, F+WW+Seer
        assertEquals(3, w.merged());
    }

    @Test
    void underBloodMoonANonbasicLandIsReadByItsTypes() {
        assertTrue(ManaPaymentSurvey.blooded(List.of("Land", "Mountain"), List.of("Land")));          // City of Brass
        assertTrue(!ManaPaymentSurvey.blooded(List.of("Land"), List.of("Land")));                      // no Blood Moon
        assertTrue(!ManaPaymentSurvey.blooded(List.of("Land", "Swamp", "Mountain"), List.of("Land", "Swamp", "Mountain")));
        assertTrue(!ManaPaymentSurvey.blooded(List.of("Basic", "Land", "Mountain"), List.of("Basic", "Land", "Mountain")));
        assertEquals(bits("R"), ManaPaymentSurvey.options("", "Land Mountain", obj(false), ctx(false, false, 0), Map.of())
            .get(0).mask());
    }
}
