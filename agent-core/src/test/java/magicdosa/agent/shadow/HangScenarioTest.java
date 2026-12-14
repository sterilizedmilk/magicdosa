package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hang safeguard (2026-11-24 directive): the shadow thread is made to spin at a live decision; the safeguard
 * answers that decision as search skipped (cause shadow stop), takes a thread dump, ends the stuck thread and starts
 * the shadow again from the record, which then follows the rest of the game.
 * <p>
 * The safeguard's wall-clock limit is set to {@link #HANG_MS}: long enough that an ordinary decision cannot reach it
 * on a loaded machine (the restarted shadow replays the record up to its next decision; with 15 JVMs running, a 3 s
 * limit was crossed there once, 2026-11-28), short enough that the forced hang ends the test in reasonable time. The
 * forced hang spins forever, so any limit catches it.
 */
class HangScenarioTest {
    private static final String HANG_MS = "20000";

    private static Scenario scenario(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.expectedShadowErrors = -1; // the hangs and errors are provoked here; each test counts them
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .library("Mountain", "Lightning Bolt", "Mountain", "Monastery Swiftspear", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Monastery Swiftspear", "Mountain")
            .battlefield("Mountain", "Mountain");
        s.seat(1).deck("Forest", 40).deck("Ancient Stirrings", 20)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Ancient Stirrings", "Forest")
            .battlefield("Forest", "Forest");
        return s;
    }

    /** Plays the scenario with the shadow forced to hang at decision 4, {@code restarts} restarts allowed. */
    private static ShadowGame.Result playHanging(Scenario s, int restarts) throws Exception {
        String before = System.getProperty("magicdosa.shadowHangMs");
        String beforeRestarts = System.getProperty("magicdosa.shadowHangRestarts");
        long at = ShadowGame.HANG_TEST_AT;
        System.setProperty("magicdosa.shadowHangMs", HANG_MS);
        System.setProperty("magicdosa.shadowHangRestarts", String.valueOf(restarts));
        ShadowGame.HANG_TEST_AT = 4;
        ShadowGame.HANG_TEST_FIRED.set(false);
        try {
            return s.play(2);
        } finally {
            ShadowGame.HANG_TEST_AT = at;
            restore("magicdosa.shadowHangMs", before);
            restore("magicdosa.shadowHangRestarts", beforeRestarts);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void aHungShadowIsEndedAndStartedAgain() throws Exception {
        Scenario s = scenario("hang-0");
        ShadowGame.Result r = playHanging(s, 1);
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " samples: " + (r == null ? "none" : r.samples);
        System.out.println("hang scenario: " + why);
        assertTrue(ShadowGame.HANG_TEST_FIRED.get(), why);
        assertEquals(1, st.hangs, why);
        assertTrue(why.contains("hang at decision 4"), "the one hang is the forced one: " + why);
        assertEquals(1, st.hangRestarts, why);
        assertEquals(0, st.hangTainted, why);
        assertEquals(1, st.shadowErrors, "a hang is one shadow error, its thread's end is not another: " + why);
        assertFalse(LiveShadow.tainted(), why);
        assertTrue(st.withoutShadow.getOrDefault("search skipped: shadow stop: hung", 0) == 1, why);
        // the restarted shadow follows the rest of the game
        assertTrue(r != null && r.decisions > 0, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /**
     * With no restart left (a restart replays the same record, and a hang that comes from the record would come back on
     * every later decision, each costing the full safeguard: sgen1-101-g3, 2026-12-03), the shadow stays stopped and the
     * rest of the game is answered at once: one hang, one shadow error.
     */
    @Test
    void aHangWithNoRestartLeftStopsTheShadowForTheGame() throws Exception {
        Scenario s = scenario("hang-1");
        long t0 = System.nanoTime();
        playHanging(s, 0);
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " seconds: " + seconds;
        System.out.println("hang scenario, no restart: " + why);
        assertTrue(ShadowGame.HANG_TEST_FIRED.get(), why);
        assertEquals(1, st.hangs, why);
        assertEquals(0, st.hangRestarts, why);
        assertEquals(1, st.shadowErrors, why);
        assertFalse(LiveShadow.tainted(), why);
        assertTrue(st.withoutShadow.containsKey("shadow not restarted: no restart left"), why);
        assertEquals(1, st.withoutShadow.getOrDefault("search skipped: shadow stop: hung", 0), why);
        // the later decisions did not wait for the safeguard again
        assertTrue(st.withoutShadow.getOrDefault("search skipped: shadow stop: hung earlier", 0) > 0, why);
        assertTrue(seconds < 2 * Long.parseLong(HANG_MS) / 1000, why);
    }

    /**
     * A search that keeps finishing simulations is not a hang, however long the whole search takes (fourdeck-q005-1213
     * fqyawgmoth-16-g2 turn 28: a 132-simulation search on a Yawgmoth board, about a minute alone, ran past the 10-minute
     * safeguard with four games in one agent-core, and the safeguard stopped it as hung). Here the safeguard is 10 s (a cold start stays below it) and one search of the
     * game takes well over that, each simulation 1.5 s: no hang, and the decision is searched.
     */
    @Test
    void aLongSearchThatKeepsFinishingSimulationsIsNotAHang() throws Exception {
        Scenario s = scenario("slow-search-0");
        s.search = magicdosa.agent.search.SearchConfig.of(16);
        String before = System.getProperty("magicdosa.shadowHangMs");
        System.setProperty("magicdosa.shadowHangMs", "10000");
        long at = ShadowGame.SLOW_SEARCH_TEST_AT;
        long ms = ShadowGame.SLOW_SEARCH_TEST_MS;
        ShadowGame.SLOW_SEARCH_TEST_AT = 4;
        ShadowGame.SLOW_SEARCH_TEST_MS = 1500;
        long t0 = System.nanoTime();
        ShadowGame.Result r;
        try {
            r = s.play(2);
        } finally {
            ShadowGame.SLOW_SEARCH_TEST_AT = at;
            ShadowGame.SLOW_SEARCH_TEST_MS = ms;
            restore("magicdosa.shadowHangMs", before);
        }
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " seconds: " + seconds + " samples: " + (r == null ? "none" : r.samples);
        System.out.println("slow search scenario: " + why);
        assertTrue(seconds > 12, "the slow search ran past the safeguard's limit: " + why);
        assertEquals(0, st.hangs, why);
        assertEquals(0, st.shadowErrors, why);
        assertEquals(0, st.withoutShadow.getOrDefault("search skipped: shadow stop: hung", 0), why);
        assertTrue(r != null && r.error == null && r.decisions == r.decisionsMatched, why);
    }

    /**
     * A shadow that ends in an error starts again once per game (audit-adapter S1 item 2): tracking resumes from the real
     * snapshot after the turn of the error, and the shadow answers again from there. The error is counted and logged once.
     */
    @Test
    void aShadowThatEndsInAnErrorStartsAgainFromTheNextTurn() throws Exception {
        Scenario s = scenario("error-0");
        long at = ShadowGame.ERROR_TEST_AT;
        ShadowGame.ERROR_TEST_AT = 4;
        ShadowGame.ERROR_TEST_FIRED.set(false);
        try {
            s.play(3);
        } finally {
            ShadowGame.ERROR_TEST_AT = at;
        }
        LiveShadow.Stats st = s.stats;
        String why = st.line();
        System.out.println("error scenario: " + why);
        assertTrue(ShadowGame.ERROR_TEST_FIRED.get(), why);
        assertEquals(1, st.shadowErrors, why);
        assertTrue(st.withoutShadow.containsKey("shadow restarted after an error"), why);
        assertEquals(0, st.hangs, why);
        // the restarted shadow answers again in a later turn
        assertTrue(st.delegated.values().stream().mapToInt(Integer::intValue).sum() > 4, why); // more than before the error
    }

    /**
     * An Error of the search itself (a StackOverflowError, an OutOfMemoryError) on the shadow thread (audit-adapter S1
     * item 3): the search runs on copies, so the shadow goes on; the decision is a failed search, logged and counted.
     */
    @Test
    void anErrorInTheSearchFailsTheSearchNotTheShadow() throws Exception {
        Scenario s = scenario("search-error-0");
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        long at = ShadowGame.SEARCH_ERROR_TEST_AT;
        ShadowGame.SEARCH_ERROR_TEST_AT = 4;
        ShadowGame.SEARCH_ERROR_TEST_FIRED.set(false);
        ShadowGame.Result r;
        try {
            r = s.play(2);
        } finally {
            ShadowGame.SEARCH_ERROR_TEST_AT = at;
        }
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " samples: " + (r == null ? "none" : r.samples);
        System.out.println("search error scenario: " + why);
        assertTrue(ShadowGame.SEARCH_ERROR_TEST_FIRED.get(), why);
        assertEquals(0, st.shadowErrors, why);
        assertEquals(1, st.search.getOrDefault("search error: StackOverflowError", 0), why);
        assertTrue(st.searches > 0, "the shadow searched again after the error: " + why);
        assertTrue(r != null && r.error == null, why);
    }
}
