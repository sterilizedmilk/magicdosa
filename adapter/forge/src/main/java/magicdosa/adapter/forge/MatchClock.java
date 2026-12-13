package magicdosa.adapter.forge;

import magicdosa.protocol.v1.Event;

/**
 * The virtual match clock (user decision 2026-12-09, protocol 46): one clock per Bo3 match, shared by both seats,
 * charged per decision event and never by the wall clock, so a game plays the same with the same seed.
 *
 * <ul>
 *   <li>Every decision event costs {@link #perDecisionSeconds} (1.5 s): a priority pass, a land played, a spell cast, a
 *       non-mana ability activated, attackers or blockers declared (at least one), a resolution choice, a trigger
 *       order, a mulligan, bottom cards, the play-or-draw choice ({@link #counts}). Mana abilities are part of casting.</li>
 *   <li>One turn charges at most {@link #turnCapSeconds} (3 min), so a loop or a long combo turn is not punished.</li>
 *   <li>When the clock passes {@link #limitSeconds} (50 min) during turn t of game g, the game plays on to the end of
 *       turn t + {@link #extraTurns} (5); a game still undecided then is a draw (GameEndReason TIME). No later game of
 *       the match is played, and the match goes to whoever won more games (1-0 is a win, 1-1 a draw).</li>
 * </ul>
 *
 * Calibration (offline, existing logs of 12-09; E:\magicdosa-runs\metrics\match-clock-calibration-1209.md): Izzet,
 * Rakdos and Yawgmoth mirrors no time draw, the Azorius mirror about 22% of matches (accepted by the user).
 *
 * The events are counted once each (the stream of the lowest agent seat; every seat's actions are in every stream). A
 * game without an agent seat streams no events, so its clock does not run.
 */
public final class MatchClock {
    public static final double LIMIT_SECONDS = 50 * 60;
    public static final double PER_DECISION_SECONDS = 1.5;
    public static final double TURN_CAP_SECONDS = 3 * 60;
    public static final int EXTRA_TURNS = 5;

    final double limitSeconds;
    final double perDecisionSeconds;
    final double turnCapSeconds;
    final int extraTurns;

    private double used;
    private int game = -1;
    private int turn = -1;
    private double turnCharged;
    private int limitGame = -1;
    private int limitTurn = -1;

    public MatchClock(double limitSeconds, double perDecisionSeconds, double turnCapSeconds, int extraTurns) {
        this.limitSeconds = limitSeconds;
        this.perDecisionSeconds = perDecisionSeconds;
        this.turnCapSeconds = turnCapSeconds;
        this.extraTurns = extraTurns;
    }

    /** The rule's clock; null (no clock) with {@code -Dmagicdosa.matchClock=false}. */
    public static MatchClock standard() {
        if (!Boolean.parseBoolean(System.getProperty("magicdosa.matchClock", "true"))) {
            return null;
        }
        return new MatchClock(Double.parseDouble(System.getProperty("magicdosa.matchClock.limitMinutes", "50")) * 60,
            PER_DECISION_SECONDS, TURN_CAP_SECONDS, EXTRA_TURNS);
    }

    /** Whether an event is a decision the clock charges. */
    public static boolean counts(Event e) {
        return switch (e.getBodyCase()) {
            case PASS_PRIORITY, PLAY_LAND, CAST_SPELL, ACTIVATE_ABILITY, RESOLUTION_CHOICE, TRIGGER_ORDER, MULLIGAN,
                 BOTTOM_CARDS, PLAY_OR_DRAW -> true;
            case DECLARE_ATTACKERS -> e.getDeclareAttackers().getAttacksCount() > 0;
            case DECLARE_BLOCKERS -> e.getDeclareBlockers().getBlocksCount() > 0;
            default -> false;
        };
    }

    /** Charges one decision made in turn {@code turn} of game {@code gameNumber}. */
    public void charge(int gameNumber, int turn) {
        if (gameNumber != game || turn != this.turn) {
            game = gameNumber;
            this.turn = turn;
            turnCharged = 0;
        }
        double add = Math.min(perDecisionSeconds, turnCapSeconds - turnCharged);
        if (add <= 0) {
            return;
        }
        turnCharged += add;
        used += add;
        if (limitGame < 0 && used > limitSeconds) {
            limitGame = gameNumber;
            limitTurn = turn;
        }
    }

    /** The clock passed the limit: no further game of the match starts. */
    public boolean expired() {
        return limitGame >= 0;
    }

    /** Whether game {@code gameNumber} is a draw on time when turn {@code beginning} begins (the limit turn + extra are over). */
    public boolean drawDue(int gameNumber, int beginning) {
        return limitGame == gameNumber && beginning > limitTurn + extraTurns;
    }

    /** The last turn played in a game drawn on time. */
    public int lastTurn() {
        return limitTurn + extraTurns;
    }

    public double usedSeconds() {
        return used;
    }

    /**
     * Protocol 49 (encoder 12 item 1): the clock as an observation of turn {@code turn} of game {@code gameNumber} sees
     * it, before the decision being asked is charged.
     */
    public magicdosa.protocol.v1.MatchClockState state(int gameNumber, int turn) {
        magicdosa.protocol.v1.MatchClockState.Builder b = magicdosa.protocol.v1.MatchClockState.newBuilder()
            .setLimitSeconds(limitSeconds)
            .setUsedSeconds(used)
            .setTurnSeconds(gameNumber == game && turn == this.turn ? turnCharged : 0)
            .setTurnCapSeconds(turnCapSeconds)
            .setExtraTurns(extraTurns);
        if (limitGame == gameNumber) {
            b.setExpiredTurn(limitTurn);
        }
        return b.build();
    }

    /** Game and turn in which the clock passed the limit, or "-". */
    public String limitAt() {
        return limitGame < 0 ? "-" : "game " + limitGame + " turn " + limitTurn;
    }

    @Override
    public String toString() {
        return String.format("match clock %.1f min of %.0f, limit reached: %s", used / 60, limitSeconds / 60, limitAt());
    }
}
