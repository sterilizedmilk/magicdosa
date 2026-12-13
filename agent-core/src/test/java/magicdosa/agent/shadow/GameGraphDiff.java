package magicdosa.agent.shadow;

import forge.game.Game;
import sun.misc.Unsafe;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Two games compared object by object from the game down (every field, arrays and ID-valued primitives included), for
 * checking that the copier makes the same copy of the same state. Objects both games share are not entered, but a
 * shared object of a game kind (a card, a card state, an ability, a trigger, a player...) is reported apart: a copy
 * that still points into the game it was copied from.
 */
final class GameGraphDiff {
    private GameGraphDiff() {
    }

    private static final Unsafe U = unsafe();
    private static final Map<Class<?>, List<Field>> FIELDS = new ConcurrentHashMap<>();
    private static final Set<Class<?>> REBUILT = Set.of(java.util.LinkedHashSet.class, compactLinkedSet());

    /** The result: differences (first {@code cap}) and source-game objects the copies share, by path. */
    static final class Result {
        final List<String> differences = new ArrayList<>();
        final Map<String, String> shared = new LinkedHashMap<>();

        boolean same() {
            return differences.isEmpty();
        }

        @Override
        public String toString() {
            return "differences " + differences + ", shared game objects " + shared;
        }
    }

    /** Lazily made views and iteration bookkeeping: present once something has iterated, not state. */
    private static final Set<String> LAZY = Set.of("entries", "keySet", "keys", "values", "asMap", "entrySet",
        "navigableKeySet", "descendingMap", "liveIterators", "valuesCollection", "inverse", "entrySetView", "elementSet", "cellSet", "rowMap", "columnMap", "rowKeySet", "columnKeySet");

    static Result games(Game x, Game y, int cap) throws ReflectiveOperationException {
        return games(x, y, cap, Set.of());
    }

    /** As {@link #games(Game, Game, int)}, not comparing the int fields of the named classes' given names. */
    static Result games(Game x, Game y, int cap, Set<String> skipFields) throws ReflectiveOperationException {
        Result r = new Result();
        IdentityHashMap<Object, Object> pairs = new IdentityHashMap<>();
        IdentityHashMap<Object, Object> back = new IdentityHashMap<>();
        ArrayDeque<Object[]> queue = new ArrayDeque<>();
        queue.add(new Object[] {x, y, "game"});
        while (!queue.isEmpty() && r.differences.size() < cap) {
            Object[] t = queue.poll();
            Object a = t[0];
            Object b = t[1];
            String where = (String) t[2];
            if (a == null || b == null) {
                if (a != b) {
                    r.differences.add("null at " + where + " (" + (a == null ? "first" : "second") + " copy)");
                }
                continue;
            }
            if (a == b) {
                if (gameKind(a) && r.shared.size() < 200) {
                    r.shared.putIfAbsent(where.replaceAll("\\[\\d+]", "[]"), a.getClass().getName() + ": " + describe(a) + " at " + where);
                }
                continue;
            }
            if (a instanceof com.google.common.eventbus.EventBus || a instanceof ThreadLocal<?> || a instanceof Thread
                    || a instanceof java.util.concurrent.locks.Lock) {
                continue; // the game's machinery, not its state
            }
            Class<?> cls = a.getClass();
            if (cls != b.getClass()) {
                r.differences.add("class at " + where + ": " + cls.getName() + " / " + b.getClass().getName());
                continue;
            }
            if (cls == String.class || cls == Integer.class || cls == Long.class || cls == Boolean.class
                    || cls == Character.class || cls == Double.class || cls == Float.class || cls == Short.class
                    || cls == Byte.class) {
                if (!a.equals(b)) {
                    r.differences.add("value at " + where + ": " + a + " / " + b);
                }
                continue;
            }
            Object pa = pairs.get(a);
            if (pa != null || back.containsKey(b)) {
                if (pa != b) {
                    r.differences.add("sharing at " + where);
                }
                continue;
            }
            pairs.put(a, b);
            back.put(b, a);
            if (cls.isArray()) {
                int len = Array.getLength(a);
                if (len != Array.getLength(b)) {
                    r.differences.add("length at " + where + ": " + len + " / " + Array.getLength(b));
                    continue;
                }
                for (int k = 0; k < len; k++) {
                    Object ea = Array.get(a, k);
                    Object eb = Array.get(b, k);
                    if (cls.getComponentType().isPrimitive()) {
                        if (!ea.equals(eb)) {
                            r.differences.add("element at " + where + "[" + k + "]: " + ea + " / " + eb);
                        }
                    } else {
                        queue.add(new Object[] {ea, eb, where + "[" + k + "]"});
                    }
                }
                continue;
            }
            if (REBUILT.contains(cls)) {
                List<Object> ea = new ArrayList<>((Set<?>) a);
                List<Object> eb = new ArrayList<>((Set<?>) b);
                if (ea.size() != eb.size()) {
                    r.differences.add("set size at " + where);
                    continue;
                }
                for (int k = 0; k < ea.size(); k++) {
                    queue.add(new Object[] {ea.get(k), eb.get(k), where + "{" + k + "}"});
                }
                continue;
            }
            if (cls.isHidden() || cls.isRecord()) {
                for (Field f : cls.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        queue.add(new Object[] {f.get(a), f.get(b), where + "." + f.getName()});
                    }
                }
                continue;
            }
            for (Field f : instanceFields(cls)) {
                if (LAZY.contains(f.getName()) || skipFields.contains(where.substring(where.lastIndexOf('.') + 1) + "." + f.getName())) {
                    continue;
                }
                long off = U.objectFieldOffset(f);
                Class<?> ft = f.getType();
                if (ft.isPrimitive()) {
                    Object va = primitive(a, off, ft);
                    Object vb = primitive(b, off, ft);
                    if (ft == int.class && (int) va == x.getId() && (int) vb == y.getId()) {
                        continue; // two copies are two games: the game's ID (game, game view)
                    }
                    if (!va.equals(vb)) {
                        r.differences.add("field " + where + "." + f.getName() + ": " + va + " / " + vb);
                    }
                } else {
                    queue.add(new Object[] {U.getObject(a, off), U.getObject(b, off), where + "." + f.getName()});
                }
            }
        }
        return r;
    }

    /** What a shared object is, for finding where the copier took it over (a card state names its card). */
    private static String describe(Object o) {
        try {
            if (o instanceof forge.game.card.CardState cs) {
                return cs.getCard() + " " + cs.getStateName();
            }
            return String.valueOf(o);
        } catch (RuntimeException e) {
            return o.getClass().getSimpleName();
        }
    }

    /** An object that belongs to one game: sharing one between two copies means a copy points into its source. */
    static boolean gameKind(Object o) {
        return o instanceof Game || o instanceof forge.game.GameEntity || o instanceof forge.game.card.CardState
            || o instanceof forge.game.CardTraitBase || o instanceof forge.game.zone.Zone
            || o instanceof forge.game.spellability.SpellAbilityStackInstance || o instanceof forge.game.trigger.TriggerHandler
            || o instanceof forge.game.phase.PhaseHandler || o instanceof forge.game.phase.Phase
            || o instanceof forge.trackable.Tracker || o instanceof forge.trackable.TrackableObject;
    }

    private static Object primitive(Object o, long off, Class<?> t) {
        if (t == int.class) {
            return U.getInt(o, off);
        }
        if (t == long.class) {
            return U.getLong(o, off);
        }
        if (t == boolean.class) {
            return U.getBoolean(o, off);
        }
        if (t == byte.class) {
            return U.getByte(o, off);
        }
        if (t == short.class) {
            return U.getShort(o, off);
        }
        if (t == char.class) {
            return U.getChar(o, off);
        }
        if (t == float.class) {
            return U.getFloat(o, off);
        }
        return U.getDouble(o, off);
    }

    private static List<Field> instanceFields(Class<?> cls) {
        return FIELDS.computeIfAbsent(cls, k -> {
            List<Field> fs = new ArrayList<>();
            for (Class<?> c = k; c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) {
                        fs.add(f);
                    }
                }
            }
            return fs;
        });
    }

    private static Class<?> compactLinkedSet() {
        try {
            return Class.forName("com.google.common.collect.CompactLinkedHashSet");
        } catch (ClassNotFoundException e) {
            return java.util.LinkedHashSet.class;
        }
    }

    private static Unsafe unsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
