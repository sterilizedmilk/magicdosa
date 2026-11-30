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
 */
public final class IdCounters {
    private IdCounters() {
    }

    private static final List<Field> FIELDS = fields();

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

    /** {@code read}'s result, with {@code game}'s ID counters put back as they were before it. */
    public static <T> T keeping(Game game, Supplier<T> read) {
        int[] saved = new int[FIELDS.size()];
        try {
            for (int i = 0; i < saved.length; i++) {
                saved[i] = ((AtomicInteger) FIELDS.get(i).get(game)).get();
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        try {
            return read.get();
        } finally {
            try {
                for (int i = 0; i < saved.length; i++) {
                    ((AtomicInteger) FIELDS.get(i).get(game)).set(saved[i]);
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
