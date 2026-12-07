package magicdosa.runner.forge.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** Seats and seeds of HeadToHead's phase-4 options (plain Forge AI side, paired seeds). */
class HeadToHeadSeatsTest {
    @Test
    void agentSeatsFollowTheSidesWithAnAgentCore() {
        assertEquals(Set.of(0, 1), HeadToHead.agentSeats(0, false, false));
        assertEquals(Set.of(1), HeadToHead.agentSeats(0, true, false)); // A plain in seat 0
        assertEquals(Set.of(0), HeadToHead.agentSeats(1, true, false)); // A plain in seat 1
        assertEquals(Set.of(1), HeadToHead.agentSeats(1, false, true));
    }

    /**
     * Multi-deck self-play (2026-12-07): with h2hFixedSeats side A sits in seat 0 in every match, so it always plays deck0
     * (decks belong to seats) and its own budget setting follows its deck; without it the seats alternate as before.
     */
    @Test
    void fixedSeatsKeepEachSideOnItsDeck() {
        assertEquals(1, HeadToHead.seatOfA(1));
        System.setProperty("magicdosa.h2hFixedSeats", "true");
        try {
            for (int m = 0; m < 6; m++) {
                assertEquals(0, HeadToHead.seatOfA(m));
                assertEquals(Set.of(1), HeadToHead.agentSeats(m, true, false)); // A plain, always in seat 0
            }
        } finally {
            System.clearProperty("magicdosa.h2hFixedSeats");
        }
        assertEquals(0, HeadToHead.seatOfA(2));
        assertEquals(1, HeadToHead.seatOfA(3));
    }

    /** Four-deck operation (2026-12-07): a schedule gives each match its decks; a missing match or bad line is refused. */
    @Test
    void scheduleGivesEachMatchItsDecks(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        assertEquals(null, HeadToHead.schedule(null, 0, 4));
        java.nio.file.Path f = dir.resolve("schedule.txt");
        java.nio.file.Files.write(f, java.util.List.of("# m deck0 deck1", "4 Yawgmoth.dck AzoriousControl.dck",
            "5 Yawgmoth.dck AzoriousControl.dck", "6 IzzetProwess.dck IzzetProwess.dck", "", "7 retired/EsperBlink.dck Yawgmoth.dck"));
        java.util.Map<Integer, String[]> s = HeadToHead.schedule(f.toString(), 4, 4);
        assertEquals("AzoriousControl.dck", s.get(5)[1]);
        assertEquals("retired/EsperBlink.dck", s.get(7)[0]);
        assertEquals(2, HeadToHead.schedule(f.toString(), 6, 2).size() - 2); // the file may hold more matches
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> HeadToHead.schedule(f.toString(), 3, 2));
        java.nio.file.Files.write(f, java.util.List.of("0 IzzetProwess.dck"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> HeadToHead.schedule(f.toString(), 0, 1));
    }

    @Test
    void randomGamesAgentSeats() {
        assertEquals(Set.of(0), RandomGames.agentSeats("0"));
        assertEquals(Set.of(1), RandomGames.agentSeats("1"));
        assertEquals(Set.of(0, 1), RandomGames.agentSeats("both"));
        assertEquals(Set.of(0, 1), RandomGames.agentSeats("0,1"));
        assertEquals(Set.of(), RandomGames.agentSeats("none"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> RandomGames.agentSeats("2"));
    }

    @Test
    void pairedSeedsShareADealAcrossTwoMatches() {
        assertEquals(1000, RandomGames.seedOf(1000, 0, true));
        assertEquals(1000, RandomGames.seedOf(1000, 1, true));
        assertEquals(1001, RandomGames.seedOf(1000, 2, true));
        assertEquals(1003, RandomGames.seedOf(1000, 7, true));
        assertEquals(1007, RandomGames.seedOf(1000, 7, false)); // default unchanged
    }

    /**
     * Budget randomization per deck and seat (2026-12-07): a side's own property reaches only that side's agent-core, so
     * the seat whose deck is off searches on the full budget (its agent-core has no randomization setting at all).
     */
    @Test
    void budgetRandomizationReachesOnlyItsOwnSide(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String key = "magicdosa.sideB.magicdosa.search.fullBudgetP";
        String hadShards = System.getProperty("magicdosa.noShards");
        System.setProperty(key, "0.25");
        System.setProperty("magicdosa.noShards", "true");
        try {
            java.util.Map<String, String> a = HeadToHead.settings(dir, "A", "x1-A");
            java.util.Map<String, String> b = HeadToHead.settings(dir, "B", "x1-B");
            assertEquals("0.25", b.get("magicdosa.search.fullBudgetP"));
            org.junit.jupiter.api.Assertions.assertFalse(a.keySet().stream().anyMatch(k -> k.contains("fullBudgetP")
                || k.contains("reducedBudgetFraction")), a.toString());
        } finally {
            System.clearProperty(key);
            if (hadShards == null) {
                System.clearProperty("magicdosa.noShards");
            } else {
                System.setProperty("magicdosa.noShards", hadShards);
            }
        }
    }
}
