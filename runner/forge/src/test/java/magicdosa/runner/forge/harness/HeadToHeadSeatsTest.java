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
}
