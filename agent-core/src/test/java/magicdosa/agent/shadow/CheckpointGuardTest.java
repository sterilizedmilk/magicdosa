package magicdosa.agent.shadow;

import forge.game.Game;
import forge.game.player.Player;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ReplayAiController;
import magicdosa.adapter.forge.ReplaySource;
import magicdosa.adapter.forge.StateCopy;
import magicdosa.protocol.v1.Event;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guard for the turn-start checkpoint of our own objects (recovery 1; docs/modularization-plan.md, step 0).
 * {@link StateCopy} saves the fields declared by the objects it is given; a field that refers to another of our
 * objects keeps the reference and that object's state is not saved. So mutable state moved into a collaborator
 * object leaves the checkpoint silently unless the collaborator is registered too.
 *
 * The guard walks every object of ours reachable from the checkpoint's roots (a session, the controllers of its
 * seats), changes every mutable field it can, restores the checkpoint and requires every field to be back. A field
 * that is not restored fails the test with the path to it, unless {@link #NOT_RESTORED} names it with the reason.
 */
class CheckpointGuardTest {
    /** Classes of ours whose objects are reached but are not part of a game's state: not walked, with the reason. */
    private static final Map<String, String> NOT_STATE = Map.of(
        "magicdosa.adapter.forge.CardKeys", "the card key tables, read-only after loading and shared by every game",
        "magicdosa.adapter.forge.DecisionStats", "counts for the whole game (diagnostics); a restore does not take counts back",
        "magicdosa.adapter.forge.DecisionClient", "the other end of the stream (agent-core, the shadow's own record cursors)",
        "magicdosa.adapter.forge.LogSink", "the log already written",
        "magicdosa.adapter.forge.ReplaySource", "the record a replayed seat reads (the shadow restores its cursors itself)",
        "magicdosa.adapter.forge.PriorityCheck", "a harness hook");

    /** Fields the checkpoint leaves as they are on purpose: "Class.field" -> reason. */
    private static final Map<String, String> NOT_RESTORED = Map.of(
        "ForgeGameSession.gamesWon", "the match score before this game, given at construction and only read");

    /** Unmodifiable views and synchronized wrappers among the checkpointed fields (StateCopy does not refill them). */
    private static final Set<String> VIEWS = new TreeSet<>();

    private static boolean ours(Class<?> k) {
        String n = k.getName();
        return (n.startsWith("magicdosa.adapter.") || n.startsWith("magicdosa.agent.")) && !k.isHidden() && !k.isSynthetic()
            && !k.isEnum() && !k.isArray();
    }

    private static boolean notState(Class<?> k) {
        for (Class<?> c = k; c != null; c = c.getSuperclass()) {
            if (NOT_STATE.containsKey(c.getName())) {
                return true;
            }
            for (Class<?> i : c.getInterfaces()) {
                if (NOT_STATE.containsKey(i.getName()) || notState(i)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The instance fields of ours an object has: its class and superclasses as far as they are ours. */
    private static List<Field> fields(Object o) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = o.getClass(); c != null && ours(c); c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** Every object of ours reachable from the roots through fields, collections, maps and arrays, with its path. */
    static Map<Object, String> reachable(Map<Object, String> roots) throws IllegalAccessException {
        Map<Object, String> seen = new IdentityHashMap<>();
        ArrayDeque<Object> queue = new ArrayDeque<>();
        roots.forEach((o, name) -> {
            seen.put(o, name);
            queue.add(o);
        });
        while (!queue.isEmpty()) {
            Object o = queue.poll();
            String path = seen.get(o);
            for (Field f : fields(o)) {
                visit(f.get(o), path + "." + f.getName(), 0, seen, queue);
            }
        }
        return seen;
    }

    private static void visit(Object v, String path, int depth, Map<Object, String> seen, ArrayDeque<Object> queue) {
        if (v == null || depth > 3) {
            return;
        }
        if (v instanceof Collection<?> c) {
            for (Object x : new ArrayList<>(c)) {
                visit(x, path + "[]", depth + 1, seen, queue);
            }
        } else if (v instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : new ArrayList<>(m.entrySet())) {
                visit(e.getKey(), path + "{key}", depth + 1, seen, queue);
                visit(e.getValue(), path + "{}", depth + 1, seen, queue);
            }
        } else if (v.getClass().isArray() && !v.getClass().getComponentType().isPrimitive()) {
            for (int i = 0; i < Array.getLength(v); i++) {
                visit(Array.get(v, i), path + "[]", depth + 1, seen, queue);
            }
        } else if (ours(v.getClass()) && !notState(v.getClass()) && !seen.containsKey(v)) {
            seen.put(v, path);
            queue.add(v);
        }
    }

    /** One field's value as something to compare: a collection's or map's contents, anything else as it is. */
    private static Object signature(Object v, int depth) {
        if (v instanceof com.google.protobuf.Message.Builder b) {
            return b.buildPartial();
        }
        if (depth > 2) {
            return v;
        }
        if (v instanceof Map<?, ?> m) {
            Map<Object, Object> out = new HashMap<>();
            m.forEach((k, x) -> out.put(k, signature(x, depth + 1)));
            return out;
        }
        if (v instanceof Set<?> s) {
            Set<Object> out = new HashSet<>();
            s.forEach(x -> out.add(signature(x, depth + 1)));
            return out;
        }
        if (v instanceof Collection<?> c) {
            List<Object> out = new ArrayList<>();
            c.forEach(x -> out.add(signature(x, depth + 1)));
            return out;
        }
        if (v != null && v.getClass().isArray()) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < Array.getLength(v); i++) {
                out.add(Array.get(v, i));
            }
            // a field's own array is restored in place (its identity counts); an array held in a collection is
            // copied by the checkpoint (StateCopy, audit 12-07 R2): its contents count
            return depth == 0 ? List.of(System.identityHashCode(v), out) : out;
        }
        return v;
    }

    private static final Object[] SENTINELS = {new Object(), 987_654_321L, 987_654_321, "checkpoint-guard"};

    /** Changes the field's value; false when the test has no way to change it (nothing to restore then). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean mutate(Object o, Field f) throws IllegalAccessException {
        Object v = f.get(o);
        boolean isFinal = Modifier.isFinal(f.getModifiers());
        Class<?> t = f.getType();
        if (t.isPrimitive()) {
            if (isFinal) {
                return false;
            }
            if (t == boolean.class) {
                f.setBoolean(o, !f.getBoolean(o));
            } else if (t == int.class) {
                f.setInt(o, f.getInt(o) + 1);
            } else if (t == long.class) {
                f.setLong(o, f.getLong(o) + 1);
            } else if (t == double.class) {
                f.setDouble(o, f.getDouble(o) + 1);
            } else if (t == float.class) {
                f.setFloat(o, f.getFloat(o) + 1);
            } else if (t == short.class) {
                f.setShort(o, (short) (f.getShort(o) + 1));
            } else if (t == byte.class) {
                f.setByte(o, (byte) (f.getByte(o) + 1));
            } else {
                f.setChar(o, (char) (f.getChar(o) + 1));
            }
            return true;
        }
        if (v instanceof Collection || v instanceof Map) {
            try {
                if (v instanceof Collection c) {
                    if (!c.isEmpty()) {
                        c.clear();
                        return true;
                    }
                    for (Object s : SENTINELS) {
                        try {
                            c.add(s);
                            return true;
                        } catch (ClassCastException | NullPointerException e) {
                            // a sorted collection of another type: the next sentinel
                        }
                    }
                } else {
                    Map m = (Map) v;
                    if (!m.isEmpty()) {
                        m.clear();
                        return true;
                    }
                    for (Object s : SENTINELS) {
                        try {
                            m.put(s, s);
                            return true;
                        } catch (ClassCastException | NullPointerException e) {
                            // as above
                        }
                    }
                }
            } catch (UnsupportedOperationException e) {
                // immutable or an unmodifiable view: the content cannot change through this field
            }
        } else if (v != null && v.getClass().isArray() && isFinal) {
            // a final array: its elements are the state
            if (Array.getLength(v) == 0) {
                return false;
            }
            Class<?> ct = v.getClass().getComponentType();
            if (ct == int.class) {
                Array.setInt(v, 0, Array.getInt(v, 0) + 1);
            } else if (ct == long.class) {
                Array.setLong(v, 0, Array.getLong(v, 0) + 1);
            } else if (ct == boolean.class) {
                Array.setBoolean(v, 0, !Array.getBoolean(v, 0));
            } else if (!ct.isPrimitive() && Array.get(v, 0) != null) {
                Array.set(v, 0, null);
            } else {
                return false;
            }
            return true;
        }
        if (isFinal) {
            return false;
        }
        if (v != null) {
            f.set(o, null);
            return true;
        }
        if (t == String.class) {
            f.set(o, "checkpoint-guard");
            return true;
        }
        if (t == Integer.class) {
            f.set(o, 987_654_321);
            return true;
        }
        if (t == Long.class) {
            f.set(o, 987_654_321L);
            return true;
        }
        if (t == Boolean.class) {
            f.set(o, Boolean.TRUE);
            return true;
        }
        return false;
    }

    /** Puts a field the checkpoint did not restore back by hand, so that a failing run leaves shared objects usable. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void undo(Object o, Field f, Object before, Object content) {
        try {
            Object now = f.get(o);
            if (before instanceof Collection c && now == before && content instanceof Collection saved) {
                c.clear();
                c.addAll(saved);
            } else if (before instanceof Map m && now == before && content instanceof Map saved) {
                m.clear();
                m.putAll(saved);
            } else if (before != null && before.getClass().isArray() && content != null) {
                System.arraycopy(content, 0, before, 0, Array.getLength(before));
            } else if (!Modifier.isFinal(f.getModifiers())) {
                f.set(o, before);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // best effort
        }
    }

    private static Object contentCopy(Object v) {
        if (v instanceof Map<?, ?> m) {
            return new java.util.LinkedHashMap<>(m);
        }
        if (v instanceof Collection<?> c) {
            return new ArrayList<>(c);
        }
        if (v != null && v.getClass().isArray()) {
            Object copy = Array.newInstance(v.getClass().getComponentType(), Array.getLength(v));
            System.arraycopy(v, 0, copy, 0, Array.getLength(v));
            return copy;
        }
        return null;
    }

    /** The outcome of one guard run. */
    record Outcome(List<String> notRestored, int objects, int changed, Set<String> classes) {}

    /**
     * Changes every mutable field of every object of ours reachable from {@code roots}, restores the checkpoint
     * {@code checkpoint} returns and lists the fields that did not come back ("path (Class.field)").
     */
    static Outcome check(Map<Object, String> roots, java.util.function.Supplier<Runnable> checkpoint) throws IllegalAccessException {
        Map<Object, String> objects = reachable(roots);
        record Slot(Object o, Field f, String path, Object before, Object content, Object signature) {}
        List<Slot> slots = new ArrayList<>();
        Set<String> classes = new TreeSet<>();
        for (Map.Entry<Object, String> e : objects.entrySet()) {
            classes.add(e.getKey().getClass().getName());
            for (Field f : fields(e.getKey())) {
                Object v = f.get(e.getKey());
                if (v != null && (v.getClass().getName().startsWith("java.util.Collections$Unmodifiable")
                        || v.getClass().getName().startsWith("java.util.Collections$Synchronized"))) {
                    VIEWS.add(f.getDeclaringClass().getSimpleName() + "." + f.getName() + ": " + v.getClass().getSimpleName());
                }
                slots.add(new Slot(e.getKey(), f, e.getValue() + "." + f.getName(), v, contentCopy(v), signature(v, 0)));
            }
        }
        Runnable restore = checkpoint.get();
        List<Slot> changed = new ArrayList<>();
        for (Slot s : slots) {
            if (mutate(s.o(), s.f())) {
                changed.add(s);
            }
        }
        restore.run();
        List<String> notRestored = new ArrayList<>();
        for (Slot s : changed) {
            Object now = s.f().get(s.o());
            boolean same = java.util.Objects.equals(signature(now, 0), s.signature())
                && (!Modifier.isFinal(s.f().getModifiers()) || now == s.before());
            if (!same) {
                String key = s.f().getDeclaringClass().getSimpleName() + "." + s.f().getName();
                if (!NOT_RESTORED.containsKey(key)) {
                    notRestored.add(s.path() + " (" + key + ")");
                }
                undo(s.o(), s.f(), s.before(), s.content());
            }
        }
        return new Outcome(notRestored, objects.size(), changed.size(), classes);
    }

    /** The checkpoint as {@code ShadowGame.checkpoint()} takes it: the session's own, and each controller's fields. */
    private static Runnable turnPoint(ForgeGameSession session, List<Object> controllers) {
        Runnable s = session.checkpoint();
        List<StateCopy> ctl = new ArrayList<>();
        for (Object c : controllers) {
            ctl.addAll(((magicdosa.adapter.forge.ObservedAiController) c).stateCopies());
        }
        return () -> {
            s.run();
            ctl.forEach(StateCopy::restore);
        };
    }

    /** The guard's game: two turns of a real game with library looks, a choice and both seats' permanents. */
    private static Scenario played() throws Exception {
        Scenario s = new Scenario("checkpoint-guard", 5, 0);
        s.seat(0).deck("Island", 26).deck("Plains", 30).deck("Geier Reach Sanitarium", 4)
            .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
            .hand("Plains")
            .battlefield("Geier Reach Sanitarium", "Island", "Island", "Plains");
        s.seat(1).deck("Island", 10).deck("Plains", 10).deck("Solitude", 4).deck("Prismatic Ending", 4)
            .deck("Wrath of the Skies", 4).deck("Day's Undoing", 4).deck("Orim's Chant", 4).deck("Teferi, Time Raveler", 4)
            .deck("Narset, Parter of Veils", 4).deck("Silence", 4).deck("Erode", 2).deck("Supreme Verdict", 4)
            .deck("Geier Reach Sanitarium", 2)
            .library("Island", "Silence", "Plains")
            .hand("Solitude", "Prismatic Ending", "Wrath of the Skies")
            .battlefield("Geier Reach Sanitarium", "Island", "Plains");
        s.play(2);
        return s;
    }

    /** A session and its controllers after a few turns of a real game: everything of ours they reach is checkpointed. */
    @Test
    void everyMutableFieldReachableFromTheCheckpointRootsIsRestored() throws Exception {
        Scenario s = played();
        Game game = s.realGame();
        ForgeGameSession session = s.realSession();
        Map<Object, String> roots = new IdentityHashMap<>();
        roots.put(session, "session");
        List<Object> controllers = new ArrayList<>();
        for (Player p : game.getRegisteredPlayers()) {
            controllers.add(p.getController());
            roots.put(p.getController(), p.getController().getClass().getSimpleName());
        }
        // the shadow's replayed seat (not this game's controller: only its fields matter)
        Player other = game.getRegisteredPlayers().get(1);
        ReplayAiController replayed = new ReplayAiController(game, other, other.getLobbyPlayer(), session, new ReplaySource() {
            @Override
            public Event peek(int seat) {
                return null;
            }

            @Override
            public void consume(int seat) {
            }

            @Override
            public Event takeChoice(int seat, String method) {
                return null;
            }

            @Override
            public void mismatch(int seat, String what) {
            }
        });
        controllers.add(replayed);
        roots.put(replayed, "ReplayAiController");

        Outcome r = check(roots, () -> turnPoint(session, controllers));
        System.out.println("checkpoint guard: objects " + r.objects() + ", fields changed " + r.changed() + ", classes "
            + r.classes() + ", views " + VIEWS);
        assertTrue(r.changed() > 50, "the guard changed only " + r.changed() + " fields");
        assertEquals(List.of(), r.notRestored(), "not restored by the checkpoint (register the object that holds it, or"
            + " name the field in NOT_RESTORED with the reason)");
        // an unmodifiable view is skipped by StateCopy: safe only while nothing changes the collection behind it
        assertEquals(Set.of("ForgeGameSession.agentSeats: UnmodifiableSet"), VIEWS,
            "unmodifiable or synchronized views among checkpointed fields changed: check what holds the collection behind each");
    }

    /** The "Class.field" names of every field of ours reachable from {@code root}. */
    private static Set<String> fieldNames(Object root) throws IllegalAccessException {
        Map<Object, String> roots = new IdentityHashMap<>();
        roots.put(root, "session");
        Set<String> names = new TreeSet<>();
        for (Object o : reachable(roots).keySet()) {
            for (Field f : fields(o)) {
                names.add(f.getDeclaringClass().getSimpleName() + "." + f.getName());
            }
        }
        return names;
    }

    /**
     * A search copy's session ({@code attachToCopy}, {@code inheritKnowledge}, a first look at the game) never takes a checkpoint, but it is
     * the same class: its checkpoint must restore every field too, and it must reach the same fields as the real
     * session's, so that a collaborator's state cannot be registered for one kind of session only.
     */
    @Test
    void aSearchCopysSessionReachesAndRestoresTheSameFields() throws Exception {
        Scenario s = played();
        Game game = s.realGame();
        ForgeGameSession real = s.realSession();
        ForgeGameSession copy = new ForgeGameSession(game, "checkpoint-guard-copy", 1,
            List.of(new forge.deck.Deck("a"), new forge.deck.Deck("b")), new int[2], Set.of(0, 1),
            new magicdosa.adapter.forge.DecisionClient() {
                @Override
                public magicdosa.protocol.v1.HelloReply hello(magicdosa.protocol.v1.Hello hello) {
                    return magicdosa.protocol.v1.HelloReply.getDefaultInstance();
                }

                @Override
                public void send(magicdosa.protocol.v1.AdapterMessage message) {
                }

                @Override
                public magicdosa.protocol.v1.DecisionResponse decide(magicdosa.protocol.v1.DecisionRequest request) {
                    throw new UnsupportedOperationException("no decisions in this test");
                }
            }, Scenario.keys(), magicdosa.adapter.forge.LogSink.DISCARD, magicdosa.protocol.v1.Mode.MODE_TRAINING, 7L);
        copy.attachToCopy();
        copy.inheritKnowledge(real);
        try {
            // as a copy's first request does: the session takes in the game's zones, so its ID table has entries
            copy.observe(0);
            assertEquals(fieldNames(real), fieldNames(copy), "fields of ours reachable from a search copy's session and from the real one");
            Map<Object, String> roots = new IdentityHashMap<>();
            roots.put(copy, "copy");
            Outcome r = check(roots, copy::checkpoint);
            System.out.println("checkpoint guard, search copy's session: objects " + r.objects() + ", fields changed " + r.changed());
            assertTrue(r.changed() > 30, "the guard changed only " + r.changed() + " fields");
            assertEquals(List.of(), r.notRestored(), "not restored by the checkpoint of a search copy's session");
        } finally {
            copy.stopListening();
        }
    }

    /** A collaborator with mutable state, as a split would make one. */
    static final class DummyCollaborator {
        int count;
        String note;
        final List<String> items = new ArrayList<>(List.of("a"));
        final Map<Long, Set<Integer>> bySeat = new HashMap<>();
    }

    /** An owner whose own fields are checkpointed and that holds a collaborator. */
    static final class DummyOwner {
        int own;
        final DummyCollaborator collaborator = new DummyCollaborator();
    }

    /** The guard itself: it must report a collaborator that is not registered, and pass once it is. */
    @Test
    void anUnregisteredCollaboratorFailsTheGuard() throws Exception {
        DummyOwner owner = new DummyOwner();
        owner.collaborator.bySeat.put(1L, new HashSet<>(Set.of(0)));
        Map<Object, String> roots = new IdentityHashMap<>();
        roots.put(owner, "owner");

        Outcome unregistered = check(roots, () -> StateCopy.of(owner, Object.class)::restore);
        assertEquals(List.of("owner.collaborator.count (DummyCollaborator.count)",
            "owner.collaborator.note (DummyCollaborator.note)", "owner.collaborator.items (DummyCollaborator.items)",
            "owner.collaborator.bySeat (DummyCollaborator.bySeat)"), unregistered.notRestored());
        // the guard leaves what it could not restore as it was
        assertEquals(List.of("a"), owner.collaborator.items);
        assertEquals(0, owner.collaborator.count);

        Outcome registered = check(roots, () -> {
            List<StateCopy> parts = List.of(StateCopy.of(owner, Object.class), StateCopy.of(owner.collaborator, Object.class));
            return () -> parts.forEach(StateCopy::restore);
        });
        assertEquals(List.of(), registered.notRestored());
        assertEquals(5, registered.changed());
        assertFalse(registered.classes().isEmpty());
    }
}
