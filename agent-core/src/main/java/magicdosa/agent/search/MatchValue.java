package magicdosa.agent.search;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.MatchContext;

/**
 * Match value at search leaves (user decision 2026-12-14 "매치가치도 미리 넣자", docs/match-value.md), behind
 * {@code -Dmagicdosa.search.leafValue=game|match} (default game). With {@code match} a network leaf is valued by the
 * model's match-result head ({@code match_value}, model 5) and a game that ends inside the tree by the exact match value
 * of its result; the Gumbel floors are scaled by the root's leverage {@link #leverage} so they keep their meaning in
 * game-value units.
 *
 * <p>Bo3, first to two games. {@code M(a, b, onPlay)}: the root seat's chance to win the match from the start of a game
 * at score a–b, the root seat on the play or not; each future game is won with {@link #Q_PLAY} on the play and
 * {@link #Q_DRAW} on the draw; the loser of a game plays first in the next (Forge). The match clock is not in M: it runs
 * in the runner, never in a search copy, so no game inside the tree ends on time; the clock reaches the search only
 * through the head's inputs.
 */
public final class MatchValue {
    /** Whether leaves are valued by match value ({@code -Dmagicdosa.search.leafValue=match}). */
    public static final boolean ON = parse(System.getProperty("magicdosa.search.leafValue", "game"));
    /** P(the root seat wins a future game) on the play ({@code -Dmagicdosa.search.matchQPlay}, default 0.5). */
    static final double Q_PLAY = q("magicdosa.search.matchQPlay");
    /** P(the root seat wins a future game) on the draw ({@code -Dmagicdosa.search.matchQDraw}, default 0.5). */
    static final double Q_DRAW = q("magicdosa.search.matchQDraw");

    private MatchValue() {
    }

    static boolean parse(String v) {
        return switch (v) {
            case "game" -> false;
            case "match" -> true;
            default -> throw new IllegalArgumentException("magicdosa.search.leafValue " + v + ": game or match");
        };
    }

    private static double q(String key) {
        double q = Double.parseDouble(System.getProperty(key, "0.5"));
        if (!(q > 0 && q < 1)) {
            throw new IllegalArgumentException(key + " " + q + ": in (0, 1)");
        }
        return q;
    }

    /**
     * A network answer as a value for the answer's seat: P(win this game), or with match value the match-result head's
     * P(win the match). Never a silent fall back: a match-value run whose network answer has none throws.
     */
    public static double of(magicdosa.agent.model.Evaluator.Evaluation e) {
        if (!ON) {
            return e.value();
        }
        if (Double.isNaN(e.matchValue())) {
            throw new IllegalStateException("leafValue=match: the network answer has no match value");
        }
        return e.matchValue();
    }

    /** M(a, b, onPlay) with the defaults' future-game chances. */
    static double match(int a, int b, boolean onPlay) {
        return match(a, b, onPlay, Q_PLAY, Q_DRAW);
    }

    /** M(a, b, onPlay): the root seat's match chance from the start of a game at a–b (see the class comment). */
    static double match(int a, int b, boolean onPlay, double qPlay, double qDraw) {
        if (a >= 2) {
            return 1;
        }
        if (b >= 2) {
            return 0;
        }
        double q = onPlay ? qPlay : qDraw;
        // a win: the opponent lost and plays first next; a loss: the root seat plays first next
        return q * match(a + 1, b, false, qPlay, qDraw) + (1 - q) * match(a, b + 1, true, qPlay, qDraw);
    }

    /** The match value of the current game ending in a root-seat win (1), loss (0) or draw (0.5, a rules draw). */
    static double afterGame(int a, int b, double result) {
        if (result == 1) {
            return match(a + 1, b, false);
        }
        if (result == 0) {
            return match(a, b + 1, true);
        }
        // a rules draw replays the game (a clock draw cannot happen in a search copy, see the class comment)
        return 0.5 * (match(a, b, true) + match(a, b, false));
    }

    /** L = M(after a win) − M(after a loss) > 0: how much the current game moves the match. */
    static double leverage(int a, int b) {
        return afterGame(a, b, 1) - afterGame(a, b, 0);
    }

    /** Games won before this game by {@code seat} and by the other seat, from the request's match context. */
    static int[] score(DecisionRequest r, int seat) {
        MatchContext m = r.getObservation().getMatch();
        int a = 0;
        int b = 0;
        for (int i = 0; i < m.getPlayersCount(); i++) {
            int won = m.getPlayers(i).getGamesWon();
            if (i == seat) {
                a = won;
            } else {
                b = Math.max(b, won);
            }
        }
        return new int[] {a, b};
    }
}
