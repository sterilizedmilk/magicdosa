package magicdosa.agent.search;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link DeckInclusion}: inclusion probabilities (expected copies) of the opponent's 60 and the integer 60s drawn from them. */
class DeckInclusionTest {

    /** A game-2 opponent: 45 unseen cards in its 60 (hand and library), 15 sideboard cards, 15 shown cards. */
    private static List<String> candidates() {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            names.add("main" + (i / 4)); // up to four copies a name
        }
        for (int i = 0; i < 15; i++) {
            names.add("side" + (i / 3));
        }
        return names;
    }

    private static Map<String, Integer> shown() {
        Map<String, Integer> shown = new TreeMap<>();
        shown.put("land", 10);
        shown.put("main0", 1); // a copy of a name that also has unseen copies
        shown.put("side0", 1); // a sideboard name shown in this game: that copy is in the 60
        shown.put("other", 3);
        return shown;
    }

    @Test
    void everyRedrawHasExactlyTheUnseenPlacesAndSideboardCardsComeIn() {
        List<String> names = candidates();
        SplittableRandom rng = new SplittableRandom(7);
        int runs = 20000;
        int[] in = new int[names.size()];
        int withSide = 0;
        for (int r = 0; r < runs; r++) {
            boolean[] x = DeckInclusion.redraw(names, shown(), 45, rng);
            int size = 0;
            boolean side = false;
            for (int i = 0; i < x.length; i++) {
                if (x[i]) {
                    size++;
                    in[i]++;
                    side |= i >= 45;
                }
            }
            assertEquals(45, size, "the 60 keeps its size");
            withSide += side ? 1 : 0;
        }
        // uniform: each of the 60 unseen copies holds one of the 45 places with probability 45/60
        for (int i = 0; i < in.length; i++) {
            assertEquals(0.75, in[i] / (double) runs, 0.02, "copy " + i);
        }
        assertTrue(withSide > runs * 0.99, "a sideboard card is in almost every redraw: " + withSide);
    }

    @Test
    void shownCopiesAreInForCertainAndTheExpectedCopiesSumToTheDeck() {
        Map<String, Integer> owned = new TreeMap<>(shown());
        candidates().forEach(k -> owned.merge(k, 1, Integer::sum));
        Map<String, Double> e = DeckInclusion.expected(owned, shown(), 60, null);
        double sum = e.values().stream().mapToDouble(Double::doubleValue).sum();
        assertEquals(60, sum, 1e-9);
        assertEquals(10, e.get("land"), 1e-9, "every shown copy is in");
        assertEquals(3, e.get("other"), 1e-9);
        // main0: one copy shown, four unseen at 45/60 each; side0: one shown, three unseen
        assertEquals(1 + 4 * 0.75, e.get("main0"), 1e-9);
        assertEquals(1 + 3 * 0.75, e.get("side0"), 1e-9);
        assertEquals(3 * 0.75, e.get("side1"), 1e-9);
    }

    @Test
    void aSourcesPerNameValuesAreKeptAndTheRestFills() {
        // a sideboarding model's opinion: side1 is never in, main1 is always in, the rest as owned
        DeckInclusion.Source source = (owned, size) -> {
            Map<String, Double> out = new TreeMap<>();
            owned.forEach((k, v) -> out.put(k, (double) v));
            out.put("side1", 0.0);
            return out;
        };
        Map<String, Integer> owned = new TreeMap<>(shown());
        List<String> names = candidates();
        names.forEach(k -> owned.merge(k, 1, Integer::sum));
        double[] p = DeckInclusion.unseenProbabilities(names, owned, shown(), 45, source);
        double sum = 0;
        for (int i = 0; i < p.length; i++) {
            sum += p[i];
            assertTrue(p[i] >= 0 && p[i] <= 1);
            if (names.get(i).equals("side1")) {
                assertEquals(0, p[i], 1e-12);
            }
        }
        assertEquals(45, sum, 1e-6);
        // drawn: side1 never comes in, the size stays exact
        SplittableRandom rng = new SplittableRandom(3);
        for (int r = 0; r < 2000; r++) {
            boolean[] x = DeckInclusion.draw(p, 45, rng);
            int size = 0;
            for (int i = 0; i < x.length; i++) {
                size += x[i] ? 1 : 0;
                if (x[i]) {
                    assertTrue(!names.get(i).equals("side1"));
                }
            }
            assertEquals(45, size);
        }
    }

    @Test
    void fillClampsAtOneAndSharesTheRest() {
        double[] p = DeckInclusion.fill(new double[] {1, 0.5, 0.5, 0, 0}, 4);
        // three positive copies cannot fill four places: they go to 1, the two zeros share the last place
        assertEquals(1, p[0], 1e-12);
        assertEquals(1, p[1], 1e-12);
        assertEquals(0.5, p[3], 1e-12);
        double[] q = DeckInclusion.fill(new double[] {0.9, 0.3, 0.3, 0.3}, 2);
        double sum = 0;
        for (double x : q) {
            sum += x;
            assertTrue(x <= 1);
        }
        assertEquals(2, sum, 1e-9);
        assertEquals(1, q[0], 1e-9, "the large one is clamped at 1");
    }

    @Test
    void theSameSeedDrawsTheSame60() {
        List<String> names = candidates();
        boolean[] a = DeckInclusion.redraw(names, shown(), 45, new SplittableRandom(11));
        boolean[] b = DeckInclusion.redraw(names, shown(), 45, new SplittableRandom(11));
        assertTrue(java.util.Arrays.equals(a, b), "common deals: arms sharing a deal seed share the 60");
    }
}
