package magicdosa.agent.search;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Match value at search leaves (docs/match-value.md): the Bo3 formula, and the design's main claim that an affine map
 * of the leaf values with the floors scaled by its slope (the leverage) leaves the Gumbel search unchanged.
 */
class MatchValueTest {
    private static final double EPS = 1e-12;

    @Test
    void theBestOfThreeFormula() {
        assertEquals(0.5, MatchValue.match(0, 0, true), EPS);
        assertEquals(0.75, MatchValue.match(1, 0, false), EPS);
        assertEquals(0.25, MatchValue.match(0, 1, true), EPS);
        assertEquals(0.5, MatchValue.match(1, 1, true), EPS);
        assertEquals(1, MatchValue.match(2, 1, true), EPS);
        assertEquals(0, MatchValue.match(1, 2, false), EPS);
        // game 1: a win leaves 0.75, a loss 0.25; games 2 at 1-0 and 0-1: 1 vs 0.5 and 0.5 vs 0; game 3: 1 vs 0
        assertEquals(0.5, MatchValue.leverage(0, 0), EPS);
        assertEquals(0.5, MatchValue.leverage(1, 0), EPS);
        assertEquals(0.5, MatchValue.leverage(0, 1), EPS);
        assertEquals(1, MatchValue.leverage(1, 1), EPS);
        assertEquals(0.75, MatchValue.afterGame(0, 0, 1), EPS);
        assertEquals(0.25, MatchValue.afterGame(0, 0, 0), EPS);
        assertEquals(0.75, MatchValue.afterGame(1, 0, 0.5), EPS); // a rules draw replays the game at 1-0
        assertEquals(1, MatchValue.afterGame(1, 1, 1), EPS);
        // the play matters once the chances differ: the loser of a game plays first in the next
        assertEquals(0.6, MatchValue.match(1, 1, true, 0.6, 0.4), EPS);
        assertEquals(0.4 + 0.6 * 0.6, MatchValue.match(1, 0, false, 0.6, 0.4), EPS);
        assertFalse(MatchValue.parse("game"));
        assertThrows(IllegalArgumentException.class, () -> MatchValue.parse("Match"));
    }

    /** One decision of seat 0; action i is worth offset + scale x value[i], and the game reports {@code scale}. */
    private record Affine(double[] value, double offset, double scale) implements SearchGame {
        @Override
        public int rootSeat() {
            return 0;
        }

        @Override
        public List<String> rootActions() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < value.length; i++) {
                out.add("a" + i);
            }
            return out;
        }

        @Override
        public double valueScale() {
            return scale;
        }

        @Override
        public Simulation determinize(SplittableRandom rng) {
            // a noisy leaf: the sampled deal moves the value, as hidden cards do
            double u = rng.nextDouble() * 0.04 - 0.02;
            return chooser -> offset + scale * (value[chooser.choose(new Decision(0, "root", rootActions()))] + u);
        }
    }

    @Test
    void anAffineLeafWithTheFloorScaledByItsSlopeSearchesTheSame() {
        double[] v = {0.40, 0.402, 0.41, 0.395, 0.43, 0.428, 0.2};
        for (boolean noise : new boolean[] {false, true}) {
            SearchConfig.Gumbel g = new SearchConfig.Gumbel(noise, 16, 50, 0.1, true).withQFloor(0.05, 0.02);
            SearchConfig c = SearchConfig.of(1).perCandidate(12, 1).withGumbel(g);
            for (double[] map : new double[][] {{0.25, 0.5}, {0.5, 0.5}, {0, 1}}) {
                for (long seed = 1; seed <= 40; seed++) {
                    SearchResult game = new IsMcts(c).search(new Affine(v, 0, 1), seed);
                    SearchResult match = new IsMcts(c).search(new Affine(v, map[0], map[1]), seed);
                    assertEquals(game.chosen(), match.chosen(), "seed " + seed);
                    for (int i = 0; i < v.length; i++) {
                        assertEquals(game.visits(i), match.visits(i), "seed " + seed + " action " + i);
                    }
                    assertEquals(map[1], match.valueScale, EPS);
                }
            }
        }
    }

    /** Without the switch every run records game value and no leverage (protocol 51). */
    @Test
    void theDefaultIsGameValue() {
        assertFalse(MatchValue.ON);
        SearchConfig c = SearchConfig.of(1).perCandidate(12, 1).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));
        magicdosa.protocol.v1.SearchRun run = new IsMcts(c).search(new Affine(new double[] {0.4, 0.6}, 0, 1), 3)
            .method().getRan();
        assertEquals(magicdosa.protocol.v1.LeafValue.LEAF_VALUE_GAME, run.getLeafValue());
        assertEquals(0f, run.getMatchLeverage(), 0);
    }
}
