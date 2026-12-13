package magicdosa.agent.search;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ForgeSearchGame#arrange}: a library shuffle in a copy before the root of an anchored search (a fetch land's search
 * inside the anchored turn). Card numbers stand for cards.
 */
class ShuffleOrderTest {

    /**
     * lh-15-g1 decision 150: after the shuffle the record surveils Bloodstained Mire (1) into the graveyard, then Expressive
     * Iteration looks at Arid Mesa (2), Cori-Steel Cutter (3) and Lava Dart (4) and takes Lava Dart into the hand. At the
     * root Arid Mesa and Cutter are still the top two cards; a card seen deeper (9, third at the root) sits two places
     * lower (Mire and Lava Dart left). The copy's shuffle put Lava Dart first.
     */
    @Test
    void theCardsTakenAfterAShuffleGoOnTopInTheRecordsOrder() {
        List<Integer> shuffled = List.of(4, 7, 9, 2, 8, 1, 3, 6);
        Map<Integer, Integer> atRoot = Map.of(2, 0, 3, 1, 9, 2);
        Set<Integer> left = Set.of(1, 4);
        List<Integer> out = ForgeSearchGame.arrange(shuffled, i -> i, atRoot, left, List.of(1, 2, 3, 4));
        assertEquals(List.of(1, 2, 3, 4, 9, 7, 8, 6), out);
        // without the record's order (before 12-13): the cards that left on top in the shuffled order, Lava Dart first
        List<Integer> before = ForgeSearchGame.arrange(shuffled, i -> i, atRoot, left, null);
        assertEquals(List.of(4, 1, 2, 3, 9, 7, 8, 6), before);
    }

    /**
     * Only the root seat's knowledge is used: a card in the record's list that the seat does not know now (never seen, or
     * a hidden card of the other seat's library: neither seen at the root nor known after it left) keeps its shuffled
     * place, and the known cards after it close up.
     */
    @Test
    void aCardTheSeatNeverSawKeepsTheShuffledOrder() {
        List<Integer> shuffled = List.of(5, 4, 7, 1, 8);
        List<Integer> out = ForgeSearchGame.arrange(shuffled, i -> i, Map.of(), Set.of(1, 4), List.of(1, 5, 4));
        assertEquals(List.of(1, 4, 5, 7, 8), out);
        // nothing known: the shuffle stands as it is
        assertEquals(shuffled, ForgeSearchGame.arrange(shuffled, i -> i, Map.of(), Set.of(), List.of(1, 5, 4)));
    }
}
