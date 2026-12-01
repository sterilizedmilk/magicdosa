package magicdosa.adapter.forge;

import forge.game.Game;
import forge.game.GameRules;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;

import java.util.List;

/**
 * Every Forge game in this JVM is created here.
 *
 * Forge numbers games with an unsynchronized static counter ({@code ++maxId} in {@link Game}), and that id keys
 * {@code AITimeoutTracker}. Two games created at once on different threads can get the same id, so creation is
 * serialized by one JVM-wide lock. Shadow games (via {@link GameCopier}), harnesses, benchmarks and the
 * forge-adapter all go through it. It also puts every AI player on our Forge AI profile ({@link ForgeAiProfile}).
 */
public final class GameCreation {
    private static final Object LOCK = new Object();

    /**
     * Forge AI evaluates on the thread that asks instead of a new thread per priority decision and a pool per attack
     * (forge-patches/0002, Forge's {@code forge.ai.evalOnCaller}, off by default in Forge): many games share our JVMs,
     * and the threads only add churn (docs/upstream-candidates.md 25). Set before any game exists, so before Forge AI's
     * classes read it; {@code -Dforge.ai.evalOnCaller=false} keeps Forge's threads.
     */
    static final boolean EVAL_ON_CALLER;

    static {
        if (System.getProperty("forge.ai.evalOnCaller") == null) {
            System.setProperty("forge.ai.evalOnCaller", "true");
        }
        EVAL_ON_CALLER = Boolean.getBoolean("forge.ai.evalOnCaller");
        boolean forge;
        try {
            java.lang.reflect.Field f = Class.forName("forge.ai.AiController").getDeclaredField("EVAL_ON_CALLER");
            f.setAccessible(true);
            forge = f.getBoolean(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Forge without forge-patches/0002 (no AiController.EVAL_ON_CALLER)", e);
        }
        if (forge != EVAL_ON_CALLER) {
            throw new IllegalStateException("Forge AI read forge.ai.evalOnCaller before GameCreation set it: " + forge);
        }
    }

    private GameCreation() {}

    /** The next game of {@code match} ({@link Match#createGame()} under the lock). */
    public static Game createGame(Match match) {
        ForgeAiProfile.applyTo(match.getPlayers());
        synchronized (LOCK) {
            return match.createGame();
        }
    }

    /** {@code new Game(players, rules, match)} under the lock. */
    public static Game newGame(List<RegisteredPlayer> players, GameRules rules, Match match) {
        ForgeAiProfile.applyTo(players);
        synchronized (LOCK) {
            return new Game(players, rules, match);
        }
    }
}
