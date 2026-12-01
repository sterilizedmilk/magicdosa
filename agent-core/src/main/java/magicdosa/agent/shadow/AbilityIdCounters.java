package magicdosa.agent.shadow;

import forge.game.Game;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A game's ability ID counters (spell abilities, triggers, static abilities, replacement effects; Forge bb13cb2 counts
 * them per game and has no getter). A copy that builds fewer card objects than a full copy, or builds them another way,
 * moves these counters to where a full copy would leave them, so every ID handed out afterwards is the same and the
 * copy plays the same (copy-cost study 2026-12-01). Reflection on private fields of {@link Game}; an upstream
 * candidate is a public read/advance (docs/upstream-candidates.md 17).
 */
final class AbilityIdCounters {
    static final int SPELL = 0, TRIGGER = 1, STATIC = 2, REPLACEMENT = 3, KINDS = 4;
    private static final Field[] FIELDS = {
        field("spellAbilityIdCounter"), field("triggerIdCounter"), field("staticAbilityIdCounter"),
        field("replacementEffectIdCounter"),
    };

    private AbilityIdCounters() {}

    private static Field field(String name) {
        try {
            Field f = Game.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static AtomicInteger counter(Game g, int kind) {
        try {
            return (AtomicInteger) FIELDS[kind].get(g);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The four counters' current values. */
    static int[] read(Game g) {
        int[] out = new int[KINDS];
        for (int k = 0; k < KINDS; k++) {
            out[k] = counter(g, k).get();
        }
        return out;
    }

    static int read(Game g, int kind) {
        return counter(g, kind).get();
    }

    /** Sets a counter (the next ID handed out is {@code value + 1}). */
    static void set(Game g, int kind, int value) {
        counter(g, kind).set(value);
    }

    /** Moves each counter on by {@code delta[k]}. */
    static void advance(Game g, int[] delta) {
        for (int k = 0; k < KINDS; k++) {
            if (delta[k] != 0) {
                counter(g, k).addAndGet(delta[k]);
            }
        }
    }

    /** {@code after - before}, per counter. */
    static int[] delta(int[] before, int[] after) {
        int[] d = new int[KINDS];
        for (int k = 0; k < KINDS; k++) {
            d[k] = after[k] - before[k];
        }
        return d;
    }
}
