package magicdosa.agent.shadow;

import com.google.common.collect.BiMap;
import com.google.common.collect.Multimap;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollection;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Copy-cost study 2 (2026-12-02, measurement only, not used by the search): a generic deep copy of a game's object
 * graph, field by field ({@code sun.misc.Unsafe}), without reading any card script.
 *
 * <p>Boundary (as Forge's {@code GameMemento} draws it): objects of {@code forge.game.*}, {@code forge.trackable.*},
 * {@code forge.card.CardType}, Forge's own collections and every JDK / Guava container are copied; values (strings,
 * numbers, enums, classes), immutable card data ({@code forge.card.*}, {@code forge.item.*}), closures and the parts
 * GameMemento leaves alone (match, rules, log, controllers, registered players, events, undo) are shared with the
 * source. {@link #shared} counts what is shared by class; {@link #leaks} lists shared objects that point back into the
 * source game, which a real copier would have to rebuild.
 *
 * <p>Hash containers whose keys hash by identity (cards and players do not override {@code hashCode}) are broken by a
 * field copy: they are rebuilt through their public API afterwards (clear and re-add in the source's iteration order),
 * which is where the copy's iteration order can differ from the source's.
 */
final class GraphClone {
    private static final sun.misc.Unsafe U;

    static {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            U = (sun.misc.Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final String[] WALK = {"forge.game.", "forge.trackable.", "forge.card.CardType", "forge.util.collect.",
        "java.util.", "com.google.common.collect."};
    private static final String[] SKIP = {"forge.game.undo.", "forge.game.event.", "forge.game.Match",
        "forge.game.GameRules", "forge.game.GameLog", "forge.game.player.RegisteredPlayer", "forge.game.player.LobbyPlayer",
        "forge.LobbyPlayer"};

    private enum Kind { LEAF, VALUE, OBJECT, ARRAY_REF, ARRAY_PRIM }

    private static final Map<Class<?>, Kind> KINDS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, long[]> REFS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, long[][]> PRIMS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Boolean> IDENTITY_HASH = new ConcurrentHashMap<>();

    /** Diagnose: count shared objects by class and look for shared objects that point back into the source. */
    final boolean diagnose;
    final IdentityHashMap<Object, Object> map = new IdentityHashMap<>(1 << 16);
    private final ArrayDeque<Object> work = new ArrayDeque<>();
    private final List<Object> containers = new ArrayList<>();
    int objects;
    int rebuilt;
    int rebuildChecked;
    final Map<String, Integer> shared = new TreeMap<>();
    final Map<String, Integer> leaks = new TreeMap<>();
    final Map<String, Integer> rebuiltByClass = new TreeMap<>();
    private final IdentityHashMap<Object, String> sharedObjects = new IdentityHashMap<>();
    private String from;

    GraphClone(boolean diagnose) {
        this.diagnose = diagnose;
    }

    /** A copy of {@code g}; with {@code library} false every library is copied empty. */
    static Game copy(Game g, boolean library, GraphClone gc) {
        if (!library) {
            for (Player p : g.getPlayers()) {
                PlayerZone z = p.getZone(ZoneType.Library);
                gc.map.put(cardList(z), new forge.game.card.CardCollection());
            }
        }
        Game out = (Game) gc.ref(g);
        gc.drain();
        gc.rebuild();
        if (gc.diagnose) {
            gc.findLeaks();
        }
        return out;
    }

    private static final Field CARD_LIST;

    static {
        try {
            CARD_LIST = forge.game.zone.Zone.class.getDeclaredField("cardList");
            CARD_LIST.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static Object cardList(PlayerZone z) {
        try {
            return CARD_LIST.get(z);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- copying

    Object ref(Object v) {
        if (v == null) {
            return null;
        }
        Object m = map.get(v);
        if (m != null) {
            return m;
        }
        Class<?> c = v.getClass();
        switch (kind(c)) {
            case VALUE:
                return v;
            case LEAF:
                if (diagnose) {
                    shared.merge(c.getName() + "  <- " + from, 1, Integer::sum);
                    sharedObjects.putIfAbsent(v, c.getName() + " <- " + from);
                }
                return v;
            case ARRAY_PRIM: {
                Object out = primClone(v);
                map.put(v, out);
                return out;
            }
            case ARRAY_REF: {
                Object out = Array.newInstance(c.getComponentType(), Array.getLength(v));
                map.put(v, out);
                work.add(v);
                objects++;
                return out;
            }
            default: {
                Object out;
                try {
                    out = U.allocateInstance(c);
                } catch (InstantiationException e) {
                    throw new IllegalStateException(e);
                }
                map.put(v, out);
                work.add(v);
                objects++;
                return out;
            }
        }
    }

    private static Object primClone(Object a) {
        if (a instanceof int[] x) return x.clone();
        if (a instanceof long[] x) return x.clone();
        if (a instanceof byte[] x) return x.clone();
        if (a instanceof boolean[] x) return x.clone();
        if (a instanceof char[] x) return x.clone();
        if (a instanceof double[] x) return x.clone();
        if (a instanceof float[] x) return x.clone();
        return ((short[]) a).clone();
    }

    private void drain() {
        Object src;
        while ((src = work.poll()) != null) {
            Object dst = map.get(src);
            Class<?> c = src.getClass();
            if (c.isArray()) {
                Object[] s = (Object[]) src;
                Object[] d = (Object[]) dst;
                if (diagnose) {
                    from = c.getSimpleName() + "[]";
                }
                for (int i = 0; i < s.length; i++) {
                    d[i] = ref(s[i]);
                }
                continue;
            }
            long[][] prims = prims(c);
            for (long[] p : prims) {
                long off = p[0];
                switch ((int) p[1]) {
                    case 0 -> U.putInt(dst, off, U.getInt(src, off));
                    case 1 -> U.putLong(dst, off, U.getLong(src, off));
                    case 2 -> U.putBoolean(dst, off, U.getBoolean(src, off));
                    case 3 -> U.putByte(dst, off, U.getByte(src, off));
                    case 4 -> U.putShort(dst, off, U.getShort(src, off));
                    case 5 -> U.putChar(dst, off, U.getChar(src, off));
                    case 6 -> U.putFloat(dst, off, U.getFloat(src, off));
                    default -> U.putDouble(dst, off, U.getDouble(src, off));
                }
            }
            long[] refs = refs(c);
            for (int i = 0; i < refs.length; i++) {
                if (diagnose) {
                    from = FIELD_NAMES.get(c)[i];
                }
                U.putObject(dst, refs[i], ref(U.getObject(src, refs[i])));
            }
            if (isContainer(c)) {
                containers.add(dst);
            }
        }
    }

    // ---- hash containers

    private static boolean isContainer(Class<?> c) {
        if (c.getName().contains("$") && !c.getName().startsWith("forge.")) {
            return false; // a view or an entry of a JDK / Guava container: its owner is checked
        }
        return Map.class.isAssignableFrom(c) || Set.class.isAssignableFrom(c) || Multimap.class.isAssignableFrom(c)
            || FCollection.class.isAssignableFrom(c);
    }

    /**
     * Rebuilds every copied hash container in which an element can no longer be found (its hash was computed from the
     * source's object), inner containers first: clear, then re-add in the iteration order the copy kept.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void rebuild() {
        for (int i = containers.size() - 1; i >= 0; i--) {
            Object o = containers.get(i);
            if (o instanceof java.util.SortedMap || o instanceof java.util.SortedSet) {
                continue; // ordered by a comparator, not by hash
            }
            rebuildChecked++;
            try {
                if (o instanceof Map m) {
                    if (!identityKeys(m.keySet()) && !(o instanceof IdentityHashMap)) {
                        continue;
                    }
                    List<Map.Entry> es = new ArrayList<>();
                    for (Object e : m.entrySet()) {
                        Map.Entry me = (Map.Entry) e;
                        es.add(Map.entry(me.getKey(), me.getValue() == null ? NULL : me.getValue()));
                    }
                    if (o instanceof BiMap) {
                        // a BiMap hashes its values too
                    }
                    m.clear();
                    for (Map.Entry e : es) {
                        m.put(e.getKey(), e.getValue() == NULL ? null : e.getValue());
                    }
                } else if (o instanceof Multimap mm) {
                    if (!identityKeys(mm.keySet()) && !identityKeys(mm.values())) {
                        continue;
                    }
                    List<Map.Entry> es = new ArrayList<>(mm.entries());
                    mm.clear();
                    for (Map.Entry e : es) {
                        mm.put(e.getKey(), e.getValue());
                    }
                } else if (o instanceof FCollection fc) {
                    if (!identityKeys(fc)) {
                        continue;
                    }
                    List l = new ArrayList(fc);
                    fc.clear();
                    fc.addAll(l);
                } else if (o instanceof Set s) {
                    if (!identityKeys(s)) {
                        continue;
                    }
                    List l = new ArrayList(s);
                    s.clear();
                    s.addAll(l);
                } else {
                    continue;
                }
                rebuilt++;
                if (diagnose) {
                    rebuiltByClass.merge(o.getClass().getName(), 1, Integer::sum);
                }
            } catch (RuntimeException e) {
                rebuiltByClass.merge("FAILED " + o.getClass().getName() + " " + e, 1, Integer::sum);
            }
        }
    }

    private static final Object NULL = new Object();

    /** True if an element hashes by identity (a copied card or player: its hash differs from the source's). */
    private static boolean identityKeys(Collection<?> xs) {
        for (Object x : xs) {
            if (x != null && IDENTITY_HASH.computeIfAbsent(x.getClass(), GraphClone::hashesByIdentity)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hashesByIdentity(Class<?> c) {
        if (c.isEnum() || kindOf(c) != Kind.OBJECT) {
            return false;
        }
        try {
            Method h = c.getMethod("hashCode");
            return h.getDeclaringClass() == Object.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
    }

    // ---- leaks

    /** Shared objects (shallowly, and one container level down) holding an object of the source graph. */
    private void findLeaks() {
        for (Map.Entry<Object, String> e : sharedObjects.entrySet()) {
            Object o = e.getKey();
            Class<?> c = o.getClass();
            if (kindOf(c) != Kind.LEAF || c.isArray()) {
                continue;
            }
            for (Class<?> t = c; t != null && t != Object.class; t = t.getSuperclass()) {
                if (t.getName().startsWith("java.lang.")) {
                    break;
                }
                for (Field f : t.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                        continue;
                    }
                    Object v;
                    try {
                        f.setAccessible(true);
                        v = f.get(o);
                    } catch (RuntimeException | IllegalAccessException ex) {
                        continue;
                    }
                    if (pointsIntoSource(v)) {
                        leaks.merge(e.getValue() + " ." + f.getName(), 1, Integer::sum);
                    }
                }
            }
        }
    }

    private boolean pointsIntoSource(Object v) {
        if (v == null) {
            return false;
        }
        if (map.containsKey(v) && map.get(v) != v) {
            return true;
        }
        if (v instanceof Collection<?> col && !(v instanceof Set<?> && col.size() > 1000)) {
            for (Object x : col) {
                if (x != null && map.containsKey(x)) {
                    return true;
                }
            }
        } else if (v instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> x : m.entrySet()) {
                if ((x.getKey() != null && map.containsKey(x.getKey())) || (x.getValue() != null && map.containsKey(x.getValue()))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---- classes

    private static Kind kind(Class<?> c) {
        return kindOf(c);
    }

    private static Kind kindOf(Class<?> c) {
        Kind k = KINDS.get(c);
        if (k == null) {
            k = computeKind(c);
            KINDS.put(c, k);
        }
        return k;
    }

    private static Kind computeKind(Class<?> c) {
        if (c.isPrimitive() || Enum.class.isAssignableFrom(c) || CharSequence.class.isAssignableFrom(c)
            || Number.class.isAssignableFrom(c) && c.getName().startsWith("java.lang.") || c == Boolean.class
            || c == Character.class || c == Class.class || c == Object.class) {
            return Kind.VALUE;
        }
        if (c.isArray()) {
            return c.getComponentType().isPrimitive() ? Kind.ARRAY_PRIM : Kind.ARRAY_REF;
        }
        String n = c.getName();
        if (c.isHidden() || c.isSynthetic() || c.isRecord() || n.contains("$$Lambda") || n.contains("Immutable")
            || n.contains("Unmodifiable")) {
            return Kind.LEAF;
        }
        if (forge.game.player.PlayerController.class.isAssignableFrom(c)) {
            return Kind.LEAF;
        }
        for (String s : SKIP) {
            if (n.startsWith(s)) {
                return Kind.LEAF;
            }
        }
        if (n.startsWith("java.util.concurrent.atomic.")) {
            return Kind.OBJECT;
        }
        if (n.startsWith("java.util.concurrent.") && !(Map.class.isAssignableFrom(c) || Collection.class.isAssignableFrom(c)
            || n.startsWith("java.util.concurrent.ConcurrentHashMap$"))) {
            return Kind.LEAF; // locks, executors
        }
        if (n.startsWith("java.util.") && !(Map.class.isAssignableFrom(c) || Collection.class.isAssignableFrom(c)
            || Map.Entry.class.isAssignableFrom(c) || n.contains("$") || c == java.util.Random.class)) {
            return Kind.LEAF; // Optional, UUID, Locale, ...
        }
        for (String p : WALK) {
            if (n.startsWith(p)) {
                return Kind.OBJECT;
            }
        }
        return Kind.LEAF;
    }

    private static final Map<Class<?>, String[]> FIELD_NAMES = new ConcurrentHashMap<>();

    private static long[] refs(Class<?> c) {
        long[] r = REFS.get(c);
        if (r == null) {
            init(c);
            r = REFS.get(c);
        }
        return r;
    }

    private static long[][] prims(Class<?> c) {
        long[][] r = PRIMS.get(c);
        if (r == null) {
            init(c);
            r = PRIMS.get(c);
        }
        return r;
    }

    private static void init(Class<?> c) {
        List<Long> refs = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<long[]> prims = new ArrayList<>();
        for (Class<?> t = c; t != null && t != Object.class; t = t.getSuperclass()) {
            for (Field f : t.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                long off = U.objectFieldOffset(f);
                Class<?> ty = f.getType();
                if (!ty.isPrimitive()) {
                    refs.add(off);
                    names.add(t.getSimpleName() + "." + f.getName());
                } else {
                    int code = ty == int.class ? 0 : ty == long.class ? 1 : ty == boolean.class ? 2 : ty == byte.class ? 3
                        : ty == short.class ? 4 : ty == char.class ? 5 : ty == float.class ? 6 : 7;
                    prims.add(new long[] {off, code});
                }
            }
        }
        FIELD_NAMES.put(c, names.toArray(new String[0]));
        PRIMS.put(c, prims.toArray(new long[0][]));
        REFS.put(c, refs.stream().mapToLong(Long::longValue).toArray());
    }
}
