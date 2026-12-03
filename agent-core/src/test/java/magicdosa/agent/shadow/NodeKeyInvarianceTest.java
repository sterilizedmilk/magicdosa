package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import org.junit.jupiter.api.Test;

/**
 * Search health (2026-12-03 user decision B): a value that varies between search copies never enters a node key. The
 * same searches are run twice, the second time with every copy session seeded differently (ForgeSearchGame
 * COPY_SEED_TWEAK: only the copies' entity ID salt changes, protocol 26 / B2), and every tree key and action list the
 * tree sees must be the same. The class of bug this guards had two cases already: stage 3's hidden IDs, then B2's
 * salted copy IDs that left the Gumbel tree one step deep (audit G5 / audit-search T1). The scenario covers non-root
 * nodes, multi-step steps (Preordain's scry 2), library picks (Bloodstained Mire's search, the scry) and root arms
 * (two Preordains in hand). With the raw key (-Dmagicdosa.search.nodeKey=raw) the keys differ: the test can fail.
 */
class NodeKeyInvarianceTest {

    /** A leaf network that knows nothing: every request is worth 0.5 to the seat asked. */
    private static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            return new Evaluation(p, 0.5);
        }

        @Override
        public void close() {
        }
    }

    private static Scenario scenario() {
        Scenario s = new Scenario("node-key-invariance", 5, 0);
        // no land that can enter this turn beside an identical one: which of two lands that differ only in their entry
        // turn pays is the adapter's choice by entity ID (a copy's own order), a difference in play, not in keys
        s.seat(0).deck("Island", 2).deck("Bloodstained Mire", 1).deck("Mountain", 1).deck("Steam Vents", 1)
            .deck("Preordain", 30).deck("Lightning Bolt", 25)
            .library("Lightning Bolt", "Preordain", "Lightning Bolt", "Preordain")
            .hand("Preordain", "Preordain")
            .battlefield("Island", "Island", "Bloodstained Mire");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        return s;
    }

    /** The tree's keys and actions of one run, in order. */
    private static List<String> trace(boolean canonical, java.util.function.LongUnaryOperator tweak) throws Exception {
        List<String> keys = Collections.synchronizedList(new ArrayList<>());
        boolean was = ForgeSearchGame.NODE_KEY_CANONICAL;
        ForgeSearchGame.NODE_KEY_CANONICAL = canonical;
        ForgeSearchGame.KEY_TRACE = keys::add;
        ForgeSearchGame.COPY_SEED_TWEAK = tweak;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            Scenario s = scenario();
            s.search = SearchConfig.of(12);
            s.play(1);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            ForgeSearchGame.KEY_TRACE = null;
            ForgeSearchGame.COPY_SEED_TWEAK = null;
            ForgeSearchGame.NODE_KEY_CANONICAL = was;
        }
        return new ArrayList<>(keys);
    }

    private static long nonRoot(List<String> trace) {
        return trace.stream().filter(k -> !k.contains("|root")).count();
    }

    @Test
    void aValueThatVariesBetweenCopiesNeverEntersANodeKey() throws Exception {
        List<String> a = trace(true, null);
        List<String> b = trace(true, seed -> seed ^ 0x5DEECE66DL);
        String why = "keys " + a.size() + ", non-root " + nonRoot(a);
        assertTrue(nonRoot(a) > 0, why);
        assertTrue(a.stream().anyMatch(k -> k.contains("|root|")), "a multi-step root step: " + why);
        assertTrue(a.stream().anyMatch(k -> !k.contains("|root") && k.contains("|[")), "a multi-step non-root step: " + why);
        assertTrue(a.stream().anyMatch(k -> !k.contains("|root") && k.contains("-> [card_id:")), "a card pick below the root: " + why);
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            assertEquals(a.get(i), b.get(i), "tree key " + i + " differs between copy salts (" + why + ")");
        }
        assertEquals(a.size(), b.size(), why);
    }

    /** The check can fail: with the raw information key the copies' salt shows in the keys below the root. */
    @Test
    void theRawKeyCarriesTheCopySalt() throws Exception {
        List<String> a = trace(false, null);
        List<String> b = trace(false, seed -> seed ^ 0x5DEECE66DL);
        List<String> ra = a.stream().filter(k -> !k.contains("|root")).toList();
        List<String> rb = b.stream().filter(k -> !k.contains("|root")).toList();
        assertTrue(!ra.isEmpty(), "no non-root keys");
        assertNotEquals(ra, rb);
    }
}
