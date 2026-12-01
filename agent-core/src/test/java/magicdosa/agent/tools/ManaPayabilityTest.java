package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaPayability.Cost;
import magicdosa.agent.tools.ManaPayability.Opt;
import magicdosa.agent.tools.ManaPayability.Src;
import magicdosa.agent.tools.ManaPayability.Walk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static magicdosa.agent.tools.ManaPayability.ANY;
import static magicdosa.agent.tools.ManaPayability.C;
import static magicdosa.agent.tools.ManaPayability.bits;
import static magicdosa.agent.tools.ManaPayability.parse;
import static magicdosa.agent.tools.ManaPayability.src;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Costs of the four decks (Izzet, Azorius, Yawgmoth, Rakdos); {C} and two-hybrid ties are synthetic (no such cost). */
class ManaPayabilityTest {
    private static final Opt U = new Opt(bits("U"));
    private static final Opt R = new Opt(bits("R"));
    private static final Opt W = new Opt(bits("W"));
    private static final Opt B = new Opt(bits("B"));
    private static final Opt G = new Opt(bits("G"));
    private static final Opt UR = new Opt(bits("UR"));
    private static final Opt WU = new Opt(bits("WU"));
    private static final Opt GW = new Opt(bits("GW"));
    private static final Opt COLORLESS = new Opt(C);
    private static final Opt ANY_COLOUR = new Opt(ANY);

    private static boolean payable(List<Src> srcs, Cost cost, int life) {
        int[] left = srcs.stream().mapToInt(Src::n).toArray();
        return ManaPayability.payable(srcs, left, List.of(), cost, life);
    }

    private static Walk walk(List<Src> srcs, Cost cost, int life) {
        Walk w = ManaPayability.explore(srcs, cost, life, false);
        assertNotNull(w, "payable at the start");
        return w;
    }

    @Test
    void colouredExpressiveIterationWithSteamVentsAndMountain() {
        Cost cost = parse("U R", 0);
        List<Src> srcs = List.of(src("Steam Vents", 1, UR), src("Mountain", 1, R));
        assertTrue(payable(srcs, cost, 0));
        assertFalse(payable(List.of(src("Mountain", 2, R)), cost, 0));
        // the matching makes Steam Vents {U}: Forge's placement then leaves {R} for the Mountain
        int[] left = {0, 1};
        int[] m = ManaPayability.matchingColours(srcs, left, new Opt(bits("UR")), cost, 0);
        assertEquals(bits("U"), m[0]);
        Walk w = walk(srcs, cost, 0);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
        assertEquals(2, w.maxCandidates); // Steam Vents or Mountain first
    }

    @Test
    void colouredYawgmothWithAnyColourAndDualSources() {
        // Yawgmoth {2}{B}{B} with Blackcleave Cliffs (B/R), City of Brass (any), Swamp-less: Overgrown Tomb (B/G) x2
        Cost cost = parse("2 B B", 0);
        List<Src> srcs = List.of(src("City of Brass", 1, ANY_COLOUR), src("Overgrown Tomb", 1, new Opt(bits("BG"))),
            src("Temple Garden", 2, GW));
        assertTrue(payable(srcs, cost, 0));
        Walk w = walk(srcs, cost, 0);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
        // without City of Brass one {B} is missing
        assertFalse(payable(List.of(src("Overgrown Tomb", 1, new Opt(bits("BG"))), src("Temple Garden", 3, GW)), cost, 0));
    }

    @Test
    void colourlessSymbolNeedsColourlessMana() {
        // synthetic {1}{C}: no four-deck card costs {C}; Geier Reach Sanitarium and Delighted Halfling make it
        Cost cost = parse("1 C", 0);
        assertTrue(payable(List.of(src("Geier Reach Sanitarium", 1, COLORLESS), src("Mountain", 1, R)), cost, 0));
        assertFalse(payable(List.of(src("Mountain", 2, R)), cost, 0));
        assertFalse(payable(List.of(src("City of Brass", 2, ANY_COLOUR)), cost, 0)); // any colour is not colourless
        // Delighted Halfling: {C}, or any colour (legendary spells); both one unit, so one source of the union
        assertTrue(payable(List.of(src("Delighted Halfling", 1, COLORLESS, ANY_COLOUR), src("Forest", 1, G)), cost, 0));
        // Forge puts {C} on the {C} symbol before the generic part
        assertEquals(parse("1", 0), ManaPayability.place(cost, C));
        assertEquals(0, walk(List.of(src("Geier Reach Sanitarium", 1, COLORLESS), src("Mountain", 1, R)), cost, 0).deadM);
    }

    @Test
    void genericTheoristsSanctumAndGeierReach() {
        Cost cost = parse("2", 0); // Geier Reach Sanitarium's {2}, {T}
        List<Src> srcs = List.of(src("Island", 1, U), src("Mystic Gate", 1, COLORLESS, new Opt(bits("WU"), 2, bits("WU"))));
        assertTrue(payable(srcs, cost, 0));
        assertFalse(payable(List.of(src("Island", 1, U)), cost, 0));
        Walk w = walk(srcs, cost, 0);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
    }

    @Test
    void hybridKaheera() {
        Cost cost = parse("1 GW GW", 0);
        assertTrue(payable(List.of(src("Plains", 1, W), src("Temple Garden", 1, GW), src("Island", 1, U)), cost, 0));
        assertFalse(payable(List.of(src("Plains", 1, W), src("Island", 2, U)), cost, 0));
        // Forge puts {W} on a hybrid symbol (priority 5) before the generic part (2)
        assertEquals(parse("1 GW", 0), ManaPayability.place(cost, bits("W")));
        Walk w = walk(List.of(src("Plains", 1, W), src("Temple Garden", 1, GW), src("Island", 1, U)), cost, 0);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
    }

    @Test
    void filterMysticGateFeedsOnAnotherSource() {
        // Sanctifier en-Vec {W}{W}: Island pays the Gate's {W/U}, the Gate makes {W}{W}
        Cost cost = parse("W W", 0);
        Opt filter = new Opt(bits("WU"), 2, bits("WU"));
        List<Src> withIsland = List.of(src("Mystic Gate", 1, COLORLESS, filter), src("Island", 1, U));
        assertTrue(payable(withIsland, cost, 0));
        assertFalse(payable(List.of(src("Mystic Gate", 1, COLORLESS, filter)), cost, 0)); // nothing pays the filter
        Walk w = walk(withIsland, cost, 0);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
    }

    @Test
    void filterFeedIsANestedPaymentNotAnOuterSymbol() {
        // fin4 AzoriousControl-vs-Broodscale-m39-g1 t8: Kaheera {1}{W/G}{W/G} with Mystic Gate and two Islands. An Island
        // pays the Gate's own {W/U}; the Gate's {W}{W} go on the two {W/G}; the other Island pays {1}
        Cost cost = parse("1 GW GW", 0);
        Opt filter = new Opt(bits("WU"), 2, bits("WU"));
        List<Src> srcs = List.of(src("Mystic Gate", 1, COLORLESS, filter), src("Island", 2, U));
        assertTrue(payable(srcs, cost, 0));
        Walk w = walk(srcs, cost, 0);
        assertEquals(0, w.stuck);
        assertEquals(0, w.deadM);
        assertEquals(0, w.deadNaive);
    }

    @Test
    void filterNeverPaysItsOwnCost() {
        // dd1201o ay-7-g1 t8: Teferi {1}{W}{U} with Mystic Gate, Plains, Hallowed Fountain. Fountain {W} then Plains {1}
        // leaves {U} with the Gate alone, which cannot pay its own {W/U}: Plains on {1} must not be offered there
        Opt filter = new Opt(bits("WU"), 2, bits("WU"));
        assertFalse(payable(List.of(src("Mystic Gate", 1, COLORLESS, filter)), parse("U", 0), 0));
        // two Gates: one's {W}{W} (made with the Island's {U}) may pay the other's {W/U}
        assertTrue(payable(List.of(src("Mystic Gate", 2, COLORLESS, filter), src("Island", 1, U)), parse("W W W", 0), 0));
        List<Src> srcs = List.of(src("Mystic Gate", 1, COLORLESS, filter), src("Plains", 1, W), src("Hallowed Fountain", 1, WU));
        Walk w = walk(srcs, parse("1 W U", 0), 0);
        assertEquals(0, w.stuck);
        assertEquals(0, w.deadM);
    }

    @Test
    void phyrexianMutagenicGrowthAndSurgicalExtraction() {
        Cost growth = parse("GP", 0);
        List<Src> izzet = List.of(src("Steam Vents", 1, UR));
        assertTrue(payable(izzet, growth, 2));
        assertFalse(payable(izzet, growth, 1));
        Walk w = walk(izzet, growth, 2);
        assertEquals(1, w.maxCandidates); // only 2 life (Steam Vents pays nothing): not asked
        Cost surgical = parse("BP", 0);
        List<Src> azorius = List.of(src("Island", 1, U), src("Swamp-less Plains", 1, W));
        assertTrue(payable(azorius, surgical, 2));
        assertFalse(payable(azorius, surgical, 0));
        // with a black source both are candidates
        assertEquals(2, walk(List.of(src("Blood Crypt", 1, new Opt(bits("BR")))), surgical, 2).maxCandidates);
    }

    @Test
    void phyrexianWithGenericForgePlacementTrap() {
        // synthetic {1}{B/P} (no such four-deck cost): one Swamp and 2 life pay it, but only with life first; tapped
        // first, Forge puts {B} on {B/P} (priority 8 over generic 2) and the {1} is left with nothing
        Cost cost = parse("1 BP", 0);
        List<Src> srcs = List.of(src("Swamp", 1, B));
        assertTrue(payable(srcs, cost, 2));
        assertEquals(parse("1", 0), ManaPayability.place(cost, bits("B")));
        Walk w = walk(srcs, cost, 2);
        assertEquals(1, w.deadNaive); // a placement-blind check would offer the Swamp first
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
    }

    @Test
    void xAnnouncedWrathMeltdownChord() {
        // Wrath of the Skies X=2: {2}{W}{W}
        Cost wrath = parse("X W W", 2);
        assertEquals(parse("2 W W", 0), wrath);
        List<Src> az = List.of(src("Hallowed Fountain", 2, WU), src("Island", 1, U), src("Plains", 1, W));
        assertTrue(payable(az, wrath, 0));
        assertEquals(0, walk(az, wrath, 0).deadM);
        // Meltdown X=0: {R}
        assertTrue(payable(List.of(src("Steam Vents", 1, UR)), parse("X R", 0), 0));
        // Chord of Calling X=1 with convoke: creatures pay {1} or their colour (Young Wolf G, Carrion Feeder B)
        Cost chord = parse("X G G G", 1);
        List<Src> convoke = List.of(src("Forest", 1, G), src("convoke:Young Wolf", 2, G), src("convoke:Carrion Feeder", 1, B));
        assertTrue(payable(convoke, chord, 0));
        Walk w = walk(convoke, chord, 0);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
    }

    @Test
    void convergeSplitsByColour() {
        // Prismatic Ending X=2: {1}{W}, converge: each colour of a kind is its own candidate
        Cost cost = parse("X W", 2);
        List<Src> srcs = List.of(src("Hallowed Fountain", 1, WU), src("Plains", 1, W), src("Island", 1, U));
        Walk byColour = ManaPayability.explore(srcs, cost, 0, true);
        Walk byKind = ManaPayability.explore(srcs, cost, 0, false);
        assertEquals(0, byColour.stuck);
        assertTrue(byColour.maxCandidates > byKind.maxCandidates);
    }

    @Test
    void twoHybridTieIsResolvedByTheExactCheck() {
        // synthetic {W/U}{U/B}: Forge puts {U} on {W/U} (first in enum order), so Hallowed Fountain must not go first
        Cost cost = parse("WU UB", 0);
        assertTrue(ManaPayability.placeTies(cost, bits("U")));
        assertEquals(parse("UB", 0), ManaPayability.place(cost, bits("U")));
        List<Src> srcs = List.of(src("Hallowed Fountain", 1, WU), src("Plains", 1, W));
        Walk w = walk(srcs, cost, 0);
        assertEquals(1, w.deadNaive);
        assertEquals(0, w.deadM);
        assertEquals(0, w.stuck);
        assertEquals(1, w.maxCandidates); // only Plains first
    }

    @Test
    void unitNobodyNeedsStaysInThePool() {
        assertNull(ManaPayability.place(parse("U", 0), bits("R")));
    }
}
