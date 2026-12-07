package magicdosa.adapter.forge;

import forge.card.CardEdition;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.model.FModel;
import forge.token.TokenDb;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Every Forge game in this JVM is created here.
 *
 * Forge numbers games with an unsynchronized static counter ({@code ++maxId} in {@link Game}), and that id keys
 * {@code AITimeoutTracker}. Two games created at once on different threads can get the same id, so creation is
 * serialized by one JVM-wide lock. Shadow games (via {@link GameCopier}), harnesses, benchmarks and the
 * forge-adapter all go through it. It also puts every AI player on our Forge AI profile ({@link ForgeAiProfile}).
 *
 * Before the first game it loads every edition's tokens into Forge's token database. {@code TokenDb} fills its
 * {@code HashMultimap} lazily the first time a token is made, unsynchronized, so two games making a token at once
 * corrupted it (NPE in {@code TokenDb.loadTokenFromSet}, league gen1 benchmark 2026-12-07;
 * {@code docs/upstream-candidates.md}). Once loaded, token lookups only read the map. The load draws no random
 * numbers, so seeded games are unchanged.
 */
public final class GameCreation {
    private static final Object LOCK = new Object();

    private static boolean tokensLoaded;

    private GameCreation() {}

    /**
     * Loads every edition's tokens once (under the lock, so games created afterwards see the full map). Forge's own
     * {@code TokenDb.preloadTokens} stops at the first edition entry without a token script; this loads each
     * (edition, token) pair through {@code loadTokenFromSet} and leaves out the broken ones (a game making one of
     * those fails the same way with or without the load). Returns the pairs left out.
     */
    static int loadTokens() {
        if (tokensLoaded) {
            return 0;
        }
        TokenDb db = FModel.getMagicDb().getAllTokens();
        Method load;
        try {
            load = TokenDb.class.getDeclaredMethod("loadTokenFromSet", CardEdition.class, String.class);
            load.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("TokenDb.loadTokenFromSet not found: check the token preload against Forge", e);
        }
        int broken = 0;
        for (CardEdition edition : FModel.getMagicDb().getEditions()) {
            for (String name : edition.getTokens().keySet()) {
                try {
                    load.invoke(db, edition, name);
                } catch (InvocationTargetException e) {
                    broken++;
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        tokensLoaded = true;
        return broken;
    }

    /** The next game of {@code match} ({@link Match#createGame()} under the lock). */
    public static Game createGame(Match match) {
        ForgeAiProfile.applyTo(match.getPlayers());
        synchronized (LOCK) {
            loadTokens();
            return match.createGame();
        }
    }

    /** {@code new Game(players, rules, match)} under the lock. */
    public static Game newGame(List<RegisteredPlayer> players, GameRules rules, Match match) {
        ForgeAiProfile.applyTo(players);
        synchronized (LOCK) {
            loadTokens();
            return new Game(players, rules, match);
        }
    }
}
