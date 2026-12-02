package magicdosa.adapter.forge;

import forge.game.Game;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Runs a read of a game with the game's ID counters as they were afterwards. Forge (bb13cb2 on) counts ability, trigger,
 * static, replacement and stack instance IDs per game; a read that makes an ability (a cost calculation's copy) takes
 * an ID, so every ability made later in that game gets another ID, and Forge AI's choices that follow IDs (orderings,
 * ties) may change. agent-core's derived numbers (protocol 28) read the shadow game, whose Forge AI answers next: the
 * read must leave its IDs alone. A guard: the lookup itself makes no copies (AgentPlayerController.withActionFor).
 * A Forge without per-game counters has nothing to keep.
 * <p>
 * A read may also make abilities that stay (12-02: a hand card's spell or land ability, made the first time Forge lists
 * it, during {@code ForgeGameSession.potentialCasts}). Rewinding the counters would hand their IDs out again, and Forge
 * tells abilities apart by ID ({@code SpellAbility.equals}): Godless Shrine's {W} took the ID of Ajani's spell being
 * paid, so 605.3c ("an ability being paid for cannot pay") ruled it out and Forge refused the cast. A read therefore
 * draws its IDs from a range of its own far above the game's ({@link #READ_OFFSET}), never reused within a game; the
 * game's counters are put back as before, so the IDs of everything made outside reads stay the same.
 */
public final class IdCounters {
    private IdCounters() {
    }

    private static final List<Field> FIELDS = fields();

    /** Where a read's IDs start above the game's own (far beyond any game's count). */
    static final int READ_OFFSET = 1 << 28;

    /** Per game, the next ID of each counter a read may take (reads never reuse each other's IDs). */
    private static final java.util.Map<Game, int[]> READ_NEXT =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static List<Field> fields() {
        List<Field> out = new ArrayList<>();
        for (String name : List.of("spellAbilityIdCounter", "triggerIdCounter", "staticAbilityIdCounter",
                "replacementEffectIdCounter", "stackInstanceIdCounter")) {
            try {
                Field f = Game.class.getDeclaredField(name);
                if (f.getType() == AtomicInteger.class) {
                    f.setAccessible(true);
                    out.add(f);
                }
            } catch (NoSuchFieldException e) {
                // an older Forge: static counters, nothing per game
            }
        }
        return List.copyOf(out);
    }

    /**
     * {@code read}'s result, with {@code game}'s ID counters put back as they were before it; what the read makes takes
     * IDs from the game's read range.
     */
    public static <T> T keeping(Game game, Supplier<T> read) {
        int[] saved = new int[FIELDS.size()];
        int[] next = READ_NEXT.computeIfAbsent(game, g -> new int[FIELDS.size()]);
        try {
            for (int i = 0; i < saved.length; i++) {
                AtomicInteger counter = (AtomicInteger) FIELDS.get(i).get(game);
                saved[i] = counter.get();
                counter.set(Math.max(next[i], saved[i] + READ_OFFSET));
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        try {
            return read.get();
        } finally {
            try {
                for (int i = 0; i < saved.length; i++) {
                    AtomicInteger counter = (AtomicInteger) FIELDS.get(i).get(game);
                    next[i] = counter.get();
                    counter.set(saved[i]);
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
