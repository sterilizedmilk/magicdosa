package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.item.IPaperCard;
import forge.player.GamePlayerUtil;
import forge.trackable.TrackableObject;
import forge.trackable.TrackableTypes.TrackableType;
import forge.trackable.Tracker;
import magicdosa.adapter.forge.GameCreation;
import sun.misc.Unsafe;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cards for a game copy cloned from prototypes instead of read from their scripts (2026-12-12, user-approved copy cost
 * work): {@link CardFactory#getCard(IPaperCard, Player, int, Game)} parses every ability of every card on each copy,
 * most of a copy's time. Here each paper card is built once per JVM and later cards are copies of that object graph.
 *
 * <p><b>Same result as {@code getCard}, by construction and by check.</b> Nothing is written by hand per Forge class.
 * For each paper card the plan is learned from three fresh {@code getCard} builds in three calibration games whose ID
 * counters (abilities, triggers, statics, replacement effects, stack instances, card counters, timestamp) and card ID
 * are set to different, known bases. Walking the three graphs side by side tells every field apart:
 * <ul>
 *   <li>the same object in all three builds: shared (a static cache, an interned value), kept as it is;</li>
 *   <li>equal immutable values (strings, boxed numbers): kept;</li>
 *   <li>the calibration game, its tracker, the owner and their views: game-bound, replaced by the target's;</li>
 *   <li>a number that moves with exactly one counter's base: an ID, rebased on the target game's counter;</li>
 *   <li>any other object: owned by the card, copied.</li>
 * </ul>
 * Anything else (a number that moves some other way, such as an identity hash; a partly shared object; a game-level
 * object that is not one of the roles above) makes the paper card unsupported, and it keeps being built by
 * {@code getCard}. A plan is then checked once: a clone and a fresh build in two more games with equal counters must
 * match field for field, with the same counters after and the same tracker entries; otherwise the card is unsupported.
 * After a clone the target's counters move by what {@code getCard} takes, so everything made later keeps its ID.
 *
 * <p>Fields are read and written with {@link Unsafe} (field offsets, no constructors), lambdas through their
 * constructor. Plans are built under one lock, read by any thread afterwards (the prototypes are never written).
 * {@code -Dmagicdosa.copy.prototypes=false} builds every card with {@code getCard} as before.
 */
public final class CardPrototypes {

    /** Clone cards from prototypes (default); {@code -Dmagicdosa.copy.prototypes=false}: {@code getCard} for every card. */
    public static volatile boolean ON = Boolean.parseBoolean(System.getProperty("magicdosa.copy.prototypes", "true"));

    private static final Unsafe U = unsafe();

    private CardPrototypes() {
    }

    // ---- counters ----

    /** A number {@code getCard} takes from the game (or is given): IDs of what the card owns are counted from it. */
    enum Counter {
        SPELL_ABILITY("spellAbilityIdCounter", 1_000_003),
        TRIGGER("triggerIdCounter", 1_100_009),
        STATIC_ABILITY("staticAbilityIdCounter", 1_200_007),
        REPLACEMENT("replacementEffectIdCounter", 1_300_021),
        STACK_INSTANCE("stackInstanceIdCounter", 1_400_017),
        CARD_COUNTER("cardIdCounter", 1_500_007),
        HIDDEN_CARD_COUNTER("hiddenCardIdCounter", 1_600_033),
        TIMESTAMP("timestamp", 1_700_021),
        /** The card ID the caller passes. */
        CARD_ID(null, 1_800_017);

        final String field;
        /** Calibration build k sets this counter to {@code k * step}: each counter moves by its own step. */
        final long step;
        Field f;

        Counter(String field, long step) {
            this.field = field;
            this.step = step;
        }

        long get(Game g, int cardId) {
            if (this == CARD_ID) {
                return cardId;
            }
            try {
                Object v = f.get(g);
                return v instanceof AtomicInteger a ? a.get() : v instanceof AtomicLong l ? l.get() : ((Number) v).longValue();
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        void set(Game g, long value) {
            if (this == CARD_ID) {
                return;
            }
            try {
                Object v = f.get(g);
                if (v instanceof AtomicInteger a) {
                    a.set((int) value);
                } else if (v instanceof AtomicLong l) {
                    l.set(value);
                } else if (f.getType() == int.class) {
                    f.setInt(g, (int) value);
                } else {
                    f.setLong(g, value);
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static {
        for (Counter c : Counter.values()) {
            if (c.field != null) {
                try {
                    c.f = Game.class.getDeclaredField(c.field);
                    c.f.setAccessible(true);
                } catch (NoSuchFieldException e) {
                    throw new IllegalStateException("Forge's Game has no counter " + c.field + " (CardPrototypes)", e);
                }
            }
        }
    }

    // ---- roles: game-level objects a card points to ----

    private static final int ROLES = 5;

    /** Game, tracker, owner, owner's view and the paper card the caller passes (the clone points to the caller's). */
    private static Object role(int r, Game g, Player owner, IPaperCard paper) {
        return switch (r) {
            case 0 -> g;
            case 1 -> g.getTracker();
            case 2 -> owner;
            case 3 -> owner.getView();
            case 4 -> paper;
            default -> throw new IllegalArgumentException();
        };
    }

    private static int roleOf(Object o, Game g, Player owner, IPaperCard paper) {
        for (int r = 0; r < ROLES; r++) {
            if (o == role(r, g, owner, paper)) {
                return r;
            }
        }
        return -1;
    }

    /**
     * Classes whose objects belong to the game, never to a card: one met as other than a role makes the card
     * unsupported (subclasses included).
     */
    private static final List<Class<?>> GAME_LEVEL = List.of(Game.class, Match.class, GameRules.class, Player.class,
        forge.game.player.PlayerController.class, forge.game.player.PlayerView.class, forge.LobbyPlayer.class,
        forge.game.zone.Zone.class, forge.game.phase.PhaseHandler.class, forge.game.combat.Combat.class, Tracker.class,
        forge.game.trigger.TriggerHandler.class, forge.game.replacement.ReplacementHandler.class,
        forge.game.GameAction.class, forge.game.GameView.class, forge.game.zone.MagicStack.class,
        com.google.common.eventbus.EventBus.class, Thread.class, ClassLoader.class);

    // ---- plans ----

    /** What to put in one reference slot of a copied object. */
    private record Slot(int kind, Object value, int index, Counter counter, long offset, Class<?> box) {
        static final int VALUE = 0, OWNED = 1, ROLE = 2, BOXED_ID = 3;
    }

    /** How to make one owned object of the clone. */
    private static final class Prog {
        Object proto;
        Class<?> cls;
        int kind; // 0 object, 1 primitive array, 2 reference array, 3 made by constructor (lambda, record), 4 rebuilt set
        long[] refOffsets;
        Slot[] refs;
        long[] idOffsets;
        char[] idTypes; // 'I' int, 'J' long (fields), or element type of a primitive array
        int[] idElements;
        Counter[] idCounters;
        long[] idOffsetsInCounter;
        Constructor<?> ctor;
        /** {@link #ctor} as a handle taking an {@code Object[]}. */
        java.lang.invoke.MethodHandle make;
        /**
         * Allocates an instance without running the class's constructors (only Object's): what
         * {@code Unsafe.allocateInstance} does, but compiled to plain bytecode once used, while allocateInstance on a
         * class that is not a constant goes through the VM each time.
         */
        Constructor<?> alloc;
        // flattened for the clone loop: primitive fields copied as they are; reference slots by kind
        long[] intOffs;
        int[] intVals;
        long[] longOffs;
        long[] longVals;
        /** Other non-default primitives (booleans that are true, and the rare float, double, byte, short, char). */
        long[] primOffsets;
        byte[] primTypes;
        byte[] refKind;
        Object[] refValue;
        int[] refIndex;

        /** Fills the flat arrays from {@link #refs} and the class's primitive fields. */
        void flatten() throws IllegalAccessException {
            if (kind == 0) {
                // a new instance is all zeros and nulls: only the other values are written, ints and longs from
                // arrays of their own (the prototype is not read again)
                long[][] pf = primitiveFields(cls);
                List<long[]> ints = new ArrayList<>();
                List<long[]> longs = new ArrayList<>();
                List<long[]> others = new ArrayList<>();
                for (int k = 0; k < pf[0].length; k++) {
                    long off = pf[0][k];
                    switch ((int) pf[1][k]) {
                        case 'I' -> {
                            int v = U.getInt(proto, off);
                            if (v != 0) {
                                ints.add(new long[] {off, v});
                            }
                        }
                        case 'J' -> {
                            long v = U.getLong(proto, off);
                            if (v != 0) {
                                longs.add(new long[] {off, v});
                            }
                        }
                        case 'Z' -> {
                            if (U.getBoolean(proto, off)) {
                                others.add(new long[] {off, 'Z'});
                            }
                        }
                        default -> others.add(new long[] {off, pf[1][k]});
                    }
                }
                intOffs = ints.stream().mapToLong(x -> x[0]).toArray();
                intVals = ints.stream().mapToInt(x -> (int) x[1]).toArray();
                longOffs = longs.stream().mapToLong(x -> x[0]).toArray();
                longVals = longs.stream().mapToLong(x -> x[1]).toArray();
                primOffsets = others.stream().mapToLong(x -> x[0]).toArray();
                primTypes = new byte[others.size()];
                for (int k = 0; k < primTypes.length; k++) {
                    primTypes[k] = (byte) others.get(k)[1];
                }
                if (refs != null) {
                    List<Integer> keep = new ArrayList<>();
                    for (int k = 0; k < refs.length; k++) {
                        if (!(refs[k].kind() == Slot.VALUE && refs[k].value() == null)) {
                            keep.add(k);
                        }
                    }
                    long[] ro = new long[keep.size()];
                    Slot[] rs = new Slot[keep.size()];
                    for (int k = 0; k < ro.length; k++) {
                        ro[k] = refOffsets[keep.get(k)];
                        rs[k] = refs[keep.get(k)];
                    }
                    refOffsets = ro;
                    refs = rs;
                }
                alloc = ALLOCATORS.computeIfAbsent(cls, k -> {
                    try {
                        Constructor<?> c = sun.reflect.ReflectionFactory.getReflectionFactory()
                            .newConstructorForSerialization(k, Object.class.getDeclaredConstructor());
                        c.setAccessible(true); // no caller check (a stack walk) on each call
                        return c;
                    } catch (NoSuchMethodException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            if (refs != null) {
                refKind = new byte[refs.length];
                refValue = new Object[refs.length];
                refIndex = new int[refs.length];
                for (int k = 0; k < refs.length; k++) {
                    refKind[k] = (byte) refs[k].kind();
                    refValue[k] = refs[k].value();
                    refIndex[k] = refs[k].index();
                }
            }
            if (ctor != null) {
                make = java.lang.invoke.MethodHandles.lookup().unreflectConstructor(ctor)
                    .asSpreader(Object[].class, ctor.getParameterCount());
            }
        }
    }

    /** One allocator per class, shared by all plans (so it is compiled once). */
    private static final Map<Class<?>, Constructor<?>> ALLOCATORS = new ConcurrentHashMap<>();

    static final class Plan {
        final Prog[] progs;
        // the plan compiled into a few flat arrays read in order by the clone (see compile)
        byte[] kind;
        Object[] maker;
        int[] len;
        int[] code;
        long[] longs;
        Object[] consts;
        int[] sets;
        final long[] deltas = new long[Counter.values().length];
        final List<TrackableType<?>> trackerTypes = new ArrayList<>();
        final List<Integer> trackerObjects = new ArrayList<>();
        final GameType gameType;

        Plan(Prog[] progs, GameType gameType) {
            this.progs = progs;
            this.gameType = gameType;
        }
    }

    /** Built plans; {@link #UNSUPPORTED} for a card that is built by getCard. */
    private static final Map<Object, Plan> PLANS = new ConcurrentHashMap<>();
    private static final Plan UNSUPPORTED = new Plan(new Prog[0], null);
    /** Why cards were unsupported, by paper card name (tests, the copy-cost study). */
    static final Map<String, String> UNSUPPORTED_WHY = new ConcurrentHashMap<>();
    private static final Object BUILD_LOCK = new Object();

    /**
     * The card {@code CardFactory.getCard(paper, owner, id, game)} would build, cloned from its prototype when the card
     * is supported and {@code game} is a simulation copy like the calibration games.
     */
    public static Card getCard(IPaperCard paper, Player owner, int id, Game game) {
        if (!ON || owner == null || !game.isNoGUIUser() || game.getTracker().isFrozen()) {
            return CardFactory.getCard(paper, owner, id, game);
        }
        // paper cards are equal by name, edition, collector number, art, foil and flags; the functional variant too
        List<Object> key = List.of(paper, String.valueOf(paper.getFunctionalVariant()));
        Plan plan = PLANS.get(key);
        if (plan == null) {
            synchronized (BUILD_LOCK) {
                plan = PLANS.get(key);
                if (plan == null) {
                    plan = build(paper, game.getRules().getGameType());
                    PLANS.put(key, plan);
                }
            }
        }
        if (plan == UNSUPPORTED || plan.gameType != game.getRules().getGameType()) {
            return CardFactory.getCard(paper, owner, id, game);
        }
        return clone(plan, paper, owner, id, game);
    }

    /** The plans built so far (tests, the copy-cost study). */
    static List<Plan> plans() {
        List<Plan> l = new ArrayList<>(PLANS.values());
        l.removeIf(p -> p == UNSUPPORTED);
        return l;
    }

    /** Objects of one kind in a plan (tests, the copy-cost study). */
    static int count(Plan plan, int kind) {
        int n = 0;
        for (Prog p : plan.progs) {
            n += p.kind == kind ? 1 : 0;
        }
        return n;
    }

    /** Clones made since start (tests, the copy-cost study). */
    static final AtomicLong CLONES = new AtomicLong();

    private static Card clone(Plan plan, IPaperCard paper, Player owner, int id, Game game) {
        Counter[] cs = Counter.values();
        long[] base = new long[cs.length];
        for (Counter c : cs) {
            base[c.ordinal()] = c.get(game, id);
        }
        Prog[] progs = plan.progs;
        byte[] kind = plan.kind;
        Object[] maker = plan.maker;
        int n = kind.length;
        Object[] made = new Object[n];
        try {
            for (int i = 0; i < n; i++) {
                switch (kind[i]) {
                    case 0 -> made[i] = ((Constructor<?>) maker[i]).newInstance();
                    case 1, 2 -> made[i] = Array.newInstance((Class<?>) maker[i], plan.len[i]);
                    case 4 -> made[i] = newSet((Class<?>) maker[i]);
                    default -> {
                    }
                }
            }
            // lambdas and records take their values in the constructor: made after the objects they hold
            for (int i = n - 1; i >= 0; i--) {
                if (kind[i] == 3) {
                    Prog p = progs[i];
                    Object[] args = new Object[p.refs.length];
                    for (int k = 0; k < args.length; k++) {
                        args[k] = value(p, k, made, base, paper, owner, game);
                    }
                    made[i] = p.make.invoke(args);
                }
            }
        } catch (Throwable e) {
            throw new IllegalStateException("card prototype clone", e);
        }
        int[] code = plan.code;
        long[] longs = plan.longs;
        Object[] consts = plan.consts;
        int pc = 0;
        for (int i = 0; i < n; i++) {
            Object o = made[i];
            switch (kind[i]) {
                case 0 -> {
                    for (int m = code[pc++]; m > 0; m--) {
                        U.putInt(o, code[pc], code[pc + 1]);
                        pc += 2;
                    }
                    for (int m = code[pc++]; m > 0; m--) {
                        U.putLong(o, code[pc], longs[code[pc + 1]]);
                        pc += 2;
                    }
                    int others = code[pc++];
                    if (others > 0) {
                        Object src = consts[code[pc++]];
                        for (int m = others; m > 0; m--) {
                            long off = code[pc];
                            switch (code[pc + 1]) {
                                case 'Z' -> U.putBoolean(o, off, true);
                                case 'B' -> U.putByte(o, off, U.getByte(src, off));
                                case 'S' -> U.putShort(o, off, U.getShort(src, off));
                                case 'C' -> U.putChar(o, off, U.getChar(src, off));
                                case 'F' -> U.putFloat(o, off, U.getFloat(src, off));
                                default -> U.putDouble(o, off, U.getDouble(src, off));
                            }
                            pc += 2;
                        }
                    }
                    for (int m = code[pc++]; m > 0; m--) {
                        U.putObject(o, code[pc], ref(code[pc + 1], code[pc + 2], made, consts, base, paper, owner, game));
                        pc += 3;
                    }
                    for (int m = code[pc++]; m > 0; m--) {
                        long v = base[code[pc + 2]] + longs[code[pc + 3]];
                        if (code[pc + 1] == 'I') {
                            U.putInt(o, code[pc], (int) v);
                        } else {
                            U.putLong(o, code[pc], v);
                        }
                        pc += 4;
                    }
                }
                case 1 -> {
                    Object src = consts[code[pc++]];
                    System.arraycopy(src, 0, o, 0, plan.len[i]);
                    for (int m = code[pc++]; m > 0; m--) {
                        long v = base[code[pc + 2]] + longs[code[pc + 3]];
                        if (code[pc + 1] == 'I') {
                            ((int[]) o)[code[pc]] = (int) v;
                        } else {
                            ((long[]) o)[code[pc]] = v;
                        }
                        pc += 4;
                    }
                }
                case 2 -> {
                    Object[] arr = (Object[]) o;
                    for (int k = 0; k < arr.length; k++) {
                        arr[k] = ref(code[pc], code[pc + 1], made, consts, base, paper, owner, game);
                        pc += 2;
                    }
                }
                default -> {
                }
            }
        }
        // insertion-ordered sets last, when their elements are whole (an element's hash may read its fields)
        for (int i : plan.sets) {
            Prog p = progs[i];
            @SuppressWarnings("unchecked")
            Set<Object> s = (Set<Object>) made[i];
            for (int k = 0; k < p.refs.length; k++) {
                s.add(value(p, k, made, base, paper, owner, game));
            }
        }
        Tracker tracker = game.getTracker();
        for (int k = 0; k < plan.trackerTypes.size(); k++) {
            @SuppressWarnings("unchecked")
            TrackableType<Object> type = (TrackableType<Object>) plan.trackerTypes.get(k);
            TrackableObject t = (TrackableObject) made[plan.trackerObjects.get(k)];
            if (!tracker.hasObj(type, t.getId())) {
                tracker.putObj(type, t.getId(), t);
            }
        }
        for (Counter c : cs) {
            long d = plan.deltas[c.ordinal()];
            if (d != 0) {
                c.set(game, base[c.ordinal()] + d);
            }
        }
        CLONES.incrementAndGet();
        return (Card) made[0];
    }

    private static Object ref(int kind, int arg, Object[] made, Object[] consts, long[] base, IPaperCard paper, Player owner,
                              Game game) {
        return switch (kind) {
            case Slot.VALUE -> consts[arg];
            case Slot.OWNED -> made[arg];
            case Slot.ROLE -> role(arg, game, owner, paper);
            default -> {
                Slot s = (Slot) consts[arg];
                yield box(s.box(), base[s.counter().ordinal()] + s.offset());
            }
        };
    }

    /**
     * Insertion-ordered hash sets: their tables follow their elements' hashes, which for card-owned elements are
     * identity hashes, new in every build. They are made again from their elements in order: the same iteration order
     * as a fresh build's, a table that fits the clone's elements.
     */
    private static final Class<?> COMPACT_LINKED_SET;
    private static final java.lang.invoke.MethodHandle COMPACT_LINKED_SET_CREATE;

    static {
        try {
            // package-private in Guava: reached by reflection
            COMPACT_LINKED_SET = Class.forName("com.google.common.collect.CompactLinkedHashSet");
            java.lang.reflect.Method create = COMPACT_LINKED_SET.getDeclaredMethod("create");
            create.setAccessible(true);
            COMPACT_LINKED_SET_CREATE = java.lang.invoke.MethodHandles.lookup().unreflect(create)
                .asType(java.lang.invoke.MethodType.methodType(Set.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final Set<Class<?>> REBUILT = Set.of(COMPACT_LINKED_SET, java.util.LinkedHashSet.class);

    private static Set<?> newSet(Class<?> cls) {
        if (cls == java.util.LinkedHashSet.class) {
            return new java.util.LinkedHashSet<>();
        }
        try {
            return (Set<?>) COMPACT_LINKED_SET_CREATE.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The plan as flat arrays, read front to back by the clone: kinds, makers and array lengths per object, and one
     * int program for the fields (written values only). Thousands of small per-object arrays made the clone wait on
     * memory.
     */
    private static void compile(Plan plan) {
        Prog[] progs = plan.progs;
        int n = progs.length;
        plan.kind = new byte[n];
        plan.maker = new Object[n];
        plan.len = new int[n];
        IntList code = new IntList();
        List<Long> longs = new ArrayList<>();
        List<Object> consts = new ArrayList<>();
        List<Integer> sets = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Prog p = progs[i];
            plan.kind[i] = (byte) p.kind;
            switch (p.kind) {
                case 0 -> {
                    plan.maker[i] = p.alloc;
                    code.add(p.intOffs.length);
                    for (int k = 0; k < p.intOffs.length; k++) {
                        code.add(offset(p.intOffs[k]));
                        code.add(p.intVals[k]);
                    }
                    code.add(p.longOffs.length);
                    for (int k = 0; k < p.longOffs.length; k++) {
                        code.add(offset(p.longOffs[k]));
                        code.add(longs.size());
                        longs.add(p.longVals[k]);
                    }
                    code.add(p.primOffsets.length);
                    if (p.primOffsets.length > 0) {
                        code.add(consts.size());
                        consts.add(p.proto);
                        for (int k = 0; k < p.primOffsets.length; k++) {
                            code.add(offset(p.primOffsets[k]));
                            code.add(p.primTypes[k]);
                        }
                    }
                    code.add(p.refs.length);
                    for (int k = 0; k < p.refs.length; k++) {
                        code.add(offset(p.refOffsets[k]));
                        addRef(p.refs[k], code, consts);
                    }
                    code.add(p.idOffsets.length);
                    for (int k = 0; k < p.idOffsets.length; k++) {
                        code.add(offset(p.idOffsets[k]));
                        code.add(p.idTypes[k]);
                        code.add(p.idCounters[k].ordinal());
                        code.add(longs.size());
                        longs.add(p.idOffsetsInCounter[k]);
                    }
                }
                case 1 -> {
                    plan.maker[i] = p.cls.getComponentType();
                    plan.len[i] = Array.getLength(p.proto);
                    code.add(consts.size());
                    consts.add(p.proto);
                    code.add(p.idElements.length);
                    for (int k = 0; k < p.idElements.length; k++) {
                        code.add(p.idElements[k]);
                        code.add(p.idTypes[k]);
                        code.add(p.idCounters[k].ordinal());
                        code.add(longs.size());
                        longs.add(p.idOffsetsInCounter[k]);
                    }
                }
                case 2 -> {
                    plan.maker[i] = p.cls.getComponentType();
                    plan.len[i] = p.refs.length;
                    for (Slot s : p.refs) {
                        addRef(s, code, consts);
                    }
                }
                case 4 -> {
                    plan.maker[i] = p.cls;
                    sets.add(i);
                }
                default -> {
                }
            }
        }
        plan.code = code.toArray();
        plan.longs = longs.stream().mapToLong(Long::longValue).toArray();
        plan.consts = consts.toArray();
        plan.sets = sets.stream().mapToInt(Integer::intValue).toArray();
    }

    private static void addRef(Slot s, IntList code, List<Object> consts) {
        code.add(s.kind());
        switch (s.kind()) {
            case Slot.VALUE -> {
                code.add(consts.size());
                consts.add(s.value());
            }
            case Slot.OWNED, Slot.ROLE -> code.add(s.index());
            default -> {
                code.add(consts.size());
                consts.add(s);
            }
        }
    }

    private static int offset(long off) {
        if (off < 0 || off > Integer.MAX_VALUE) {
            throw new IllegalStateException("field offset " + off);
        }
        return (int) off;
    }

    /** A growable int array. */
    private static final class IntList {
        private int[] a = new int[256];
        private int n;

        void add(int v) {
            if (n == a.length) {
                a = Arrays.copyOf(a, n * 2);
            }
            a[n++] = v;
        }

        int[] toArray() {
            return Arrays.copyOf(a, n);
        }
    }

    private static Object value(Prog p, int k, Object[] made, long[] base, IPaperCard paper, Player owner, Game game) {
        return switch (p.refKind[k]) {
            case Slot.VALUE -> p.refValue[k];
            case Slot.OWNED -> made[p.refIndex[k]];
            case Slot.ROLE -> role(p.refIndex[k], game, owner, paper);
            default -> {
                Slot s = p.refs[k];
                yield box(s.box(), base[s.counter().ordinal()] + s.offset());
            }
        };
    }

    private static Object box(Class<?> box, long v) {
        return box == Integer.class ? Integer.valueOf((int) v) : Long.valueOf(v);
    }

    private static void copyPrimitives(Prog p, Object o) {
        long[] io = p.intOffs;
        int[] iv = p.intVals;
        for (int k = 0; k < io.length; k++) {
            U.putInt(o, io[k], iv[k]);
        }
        long[] lo = p.longOffs;
        long[] lv = p.longVals;
        for (int k = 0; k < lo.length; k++) {
            U.putLong(o, lo[k], lv[k]);
        }
        long[] offs = p.primOffsets;
        if (offs.length == 0) {
            return;
        }
        byte[] types = p.primTypes;
        Object src = p.proto;
        for (int k = 0; k < offs.length; k++) {
            long off = offs[k];
            switch (types[k]) {
                case 'Z' -> U.putBoolean(o, off, true);
                case 'B' -> U.putByte(o, off, U.getByte(src, off));
                case 'S' -> U.putShort(o, off, U.getShort(src, off));
                case 'C' -> U.putChar(o, off, U.getChar(src, off));
                case 'F' -> U.putFloat(o, off, U.getFloat(src, off));
                default -> U.putDouble(o, off, U.getDouble(src, off));
            }
        }
    }

    private static long[][] primitiveFields(Class<?> cls) {
        List<long[]> fs = new ArrayList<>();
        for (Field f : instanceFields(cls)) {
            if (f.getType().isPrimitive()) {
                fs.add(new long[] {U.objectFieldOffset(f), code(f.getType())});
            }
        }
        long[][] r = new long[2][fs.size()];
        for (int k = 0; k < fs.size(); k++) {
            r[0][k] = fs.get(k)[0];
            r[1][k] = fs.get(k)[1];
        }
        return r;
    }

    private static char code(Class<?> t) {
        if (t == int.class) {
            return 'I';
        }
        if (t == long.class) {
            return 'J';
        }
        if (t == boolean.class) {
            return 'Z';
        }
        if (t == byte.class) {
            return 'B';
        }
        if (t == short.class) {
            return 'S';
        }
        if (t == char.class) {
            return 'C';
        }
        return t == float.class ? 'F' : 'D';
    }

    private static final Map<Class<?>, List<Field>> FIELDS = new ConcurrentHashMap<>();

    static List<Field> instanceFields(Class<?> cls) {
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

    // ---- learning a plan ----

    /** A card the plan cannot cover: why, for the record. */
    static final class Unsupported extends Exception {
        Unsupported(String why) {
            super(why, null, false, false);
        }
    }

    /** One calibration game with its counters at build k's bases. */
    private static final class Calibration {
        final Game game;
        final Player owner;
        final int k;
        final int cardId;

        Calibration(GameType type, int k) {
            this.k = k;
            List<RegisteredPlayer> ps = new ArrayList<>();
            for (int s = 0; s < 2; s++) {
                RegisteredPlayer r = new RegisteredPlayer(new Deck("calibration"));
                r.setPlayer(GamePlayerUtil.createAiPlayer("calibration " + s, s));
                ps.add(r);
            }
            Match match = new Match(new GameRules(type), ps, "card prototypes");
            game = GameCreation.newGame(ps, match.getRules(), match);
            game.markAsSimulationCopy();
            game.setNoGUIUser();
            owner = game.getPlayers().get(0);
            for (Counter c : Counter.values()) {
                c.set(game, k * c.step);
            }
            cardId = (int) (k * Counter.CARD_ID.step);
        }

        /** Tracker entries there before the build (the players' views): not the card's. */
        Set<Object> trackedBefore;

        Card build(IPaperCard paper) throws ReflectiveOperationException {
            trackedBefore = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            for (Object[] cell : trackerCells(game.getTracker())) {
                trackedBefore.add(cell[2]);
            }
            return CardFactory.getCard(paper, owner, cardId, game);
        }
    }

    private static Plan build(IPaperCard paper, GameType type) {
        try {
            Calibration[] cal = {new Calibration(type, 1), new Calibration(type, 2), new Calibration(type, 3)};
            Object[] built = new Object[3];
            for (int b = 0; b < 3; b++) {
                built[b] = cal[b].build(paper);
            }
            Plan plan = learn(built, cal, type, paper);
            check(paper, plan, type);
            return plan;
        } catch (Unsupported e) {
            UNSUPPORTED_WHY.put(paper.getName(), e.getMessage());
            return UNSUPPORTED;
        } catch (RuntimeException | ReflectiveOperationException e) {
            UNSUPPORTED_WHY.put(paper.getName(), "error: " + e);
            return UNSUPPORTED;
        }
    }

    private static Plan learn(Object[] built, Calibration[] cal, GameType type, IPaperCard paper)
            throws Unsupported, ReflectiveOperationException {
        List<Object[]> objects = new ArrayList<>();
        List<IdentityHashMap<Object, Integer>> index = List.of(new IdentityHashMap<>(), new IdentityHashMap<>(), new IdentityHashMap<>());
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        Walk w = new Walk(objects, index, queue, cal, paper);
        w.slot(built[0], built[1], built[2], "card");
        List<Prog> progs = new ArrayList<>();
        while (!queue.isEmpty()) {
            int i = queue.poll();
            Object[] t = objects.get(i);
            while (progs.size() <= i) {
                progs.add(null);
            }
            progs.set(i, w.program(t[0], t[1], t[2], (String) t[3]));
            if (objects.size() > 50_000) {
                throw new Unsupported("more than 50000 owned objects");
            }
        }
        // lambdas are made in reverse index order after the other objects: a lambda may capture only non-lambda
        // objects or lambdas found after it
        for (int i = 0; i < progs.size(); i++) {
            Prog p = progs.get(i);
            if (p.kind == 3) {
                for (Slot s : p.refs) {
                    if (s.kind == Slot.OWNED && progs.get(s.index).kind == 3 && s.index <= i) {
                        throw new Unsupported("a lambda captures an earlier lambda");
                    }
                }
            }
        }
        for (Prog p : progs) {
            p.flatten();
        }
        Plan plan = new Plan(progs.toArray(new Prog[0]), type);
        compile(plan);
        for (Counter c : Counter.values()) {
            long d0 = c.get(cal[0].game, cal[0].cardId) - cal[0].k * c.step;
            for (int b = 1; b < 3; b++) {
                if (c.get(cal[b].game, cal[b].cardId) - cal[b].k * c.step != d0) {
                    throw new Unsupported("counter " + c + " moved differently between builds");
                }
            }
            plan.deltas[c.ordinal()] = d0;
        }
        // tracker entries the build made (views looked up by ID)
        List<Map<String, List<Integer>>> per = new ArrayList<>();
        for (int b = 0; b < 3; b++) {
            Map<String, List<Integer>> m = new TreeMap<>();
            for (Object[] cell : trackerCells(cal[b].game.getTracker())) {
                if (cal[b].trackedBefore.contains(cell[2])) {
                    continue;
                }
                Integer i = index.get(b).get(cell[2]);
                if (i == null) {
                    throw new Unsupported("the tracker holds an object of no build: " + cell[2].getClass().getName());
                }
                m.computeIfAbsent(cell[0].toString(), x -> new ArrayList<>()).add(i);
                if (b == 0) {
                    plan.trackerTypes.add((TrackableType<?>) cell[0]);
                    plan.trackerObjects.add(i);
                }
            }
            m.values().forEach(l -> l.sort(Comparator.naturalOrder()));
            per.add(m);
        }
        if (!per.get(0).equals(per.get(1)) || !per.get(0).equals(per.get(2))) {
            throw new Unsupported("tracker entries differ between builds");
        }
        return plan;
    }

    private static List<Object[]> trackerCells(Tracker t) throws ReflectiveOperationException {
        Field f = Tracker.class.getDeclaredField("objLookups");
        f.setAccessible(true);
        com.google.common.collect.Table<?, ?, ?> table = (com.google.common.collect.Table<?, ?, ?>) f.get(t);
        List<Object[]> cells = new ArrayList<>();
        for (com.google.common.collect.Table.Cell<?, ?, ?> c : table.cellSet()) {
            cells.add(new Object[] {c.getRowKey(), c.getColumnKey(), c.getValue()});
        }
        return cells;
    }

    /** The side-by-side walk of three builds. */
    private static final class Walk {
        final List<Object[]> objects;
        final List<IdentityHashMap<Object, Integer>> index;
        final ArrayDeque<Integer> queue;
        final Calibration[] cal;
        final IPaperCard paper;

        Walk(List<Object[]> objects, List<IdentityHashMap<Object, Integer>> index, ArrayDeque<Integer> queue, Calibration[] cal,
             IPaperCard paper) {
            this.objects = objects;
            this.index = index;
            this.queue = queue;
            this.cal = cal;
            this.paper = paper;
        }

        Slot slot(Object a, Object b, Object c, String where) throws Unsupported {
            if (a == null || b == null || c == null) {
                if (a == null && b == null && c == null) {
                    return new Slot(Slot.VALUE, null, 0, null, 0, null);
                }
                throw new Unsupported("null in some builds only at " + where);
            }
            // roles first: the paper card is the same object in all builds, yet the clone points to the caller's
            int r = roleOf(a, cal[0].game, cal[0].owner, paper);
            if (r >= 0) {
                if (roleOf(b, cal[1].game, cal[1].owner, paper) != r || roleOf(c, cal[2].game, cal[2].owner, paper) != r) {
                    throw new Unsupported("game-bound object in other roles at " + where);
                }
                return new Slot(Slot.ROLE, null, r, null, 0, null);
            }
            if (a == b && b == c) {
                return new Slot(Slot.VALUE, a, 0, null, 0, null);
            }
            if (a == b || b == c || a == c) {
                throw new Unsupported("an object shared by some builds only at " + where + ": " + a.getClass().getName());
            }
            Class<?> cls = a.getClass();
            if (cls != b.getClass() || cls != c.getClass()) {
                throw new Unsupported("classes differ at " + where);
            }
            if (cls == String.class || cls == Boolean.class || cls == Character.class || cls == Double.class
                    || cls == Float.class) {
                if (a.equals(b) && a.equals(c)) {
                    return new Slot(Slot.VALUE, a, 0, null, 0, null);
                }
                throw new Unsupported("values differ at " + where + ": " + a + " / " + b);
            }
            if (cls == Integer.class || cls == Long.class || cls == Short.class || cls == Byte.class) {
                long va = ((Number) a).longValue();
                long vb = ((Number) b).longValue();
                long vc = ((Number) c).longValue();
                if (va == vb && va == vc) {
                    return new Slot(Slot.VALUE, a, 0, null, 0, null);
                }
                if (cls == Short.class || cls == Byte.class) {
                    throw new Unsupported("small numbers differ at " + where);
                }
                Counter k = counter(va, vb, vc, where);
                return new Slot(Slot.BOXED_ID, null, 0, k, va - cal[0].k * k.step, cls);
            }
            if (cls.isEnum() || (cls.getSuperclass() != null && cls.getSuperclass().isEnum())) {
                throw new Unsupported("enum constants differ at " + where);
            }
            String n = cls.getName();
            for (Class<?> g : GAME_LEVEL) {
                if (g.isAssignableFrom(cls)) {
                    throw new Unsupported("game-level object (not a role) at " + where + ": " + n);
                }
            }
            if (n.startsWith("java.util.IdentityHashMap") || n.startsWith("java.util.WeakHashMap")) {
                throw new Unsupported("identity-hashed map at " + where);
            }
            Integer ia = index.get(0).get(a);
            Integer ib = index.get(1).get(b);
            Integer ic = index.get(2).get(c);
            if (ia != null || ib != null || ic != null) {
                if (ia == null || !ia.equals(ib) || !ia.equals(ic)) {
                    throw new Unsupported("objects are shared differently between builds at " + where);
                }
                return new Slot(Slot.OWNED, null, ia, null, 0, null);
            }
            int i = objects.size();
            objects.add(new Object[] {a, b, c, where});
            index.get(0).put(a, i);
            index.get(1).put(b, i);
            index.get(2).put(c, i);
            queue.add(i);
            return new Slot(Slot.OWNED, null, i, null, 0, null);
        }

        Counter counter(long va, long vb, long vc, String where) throws Unsupported {
            for (Counter k : Counter.values()) {
                long da = cal[1].k - cal[0].k;
                long db = cal[2].k - cal[0].k;
                if (vb - va == da * k.step && vc - va == db * k.step) {
                    long off = va - cal[0].k * k.step;
                    if (Math.abs(off) > k.step / 4) {
                        throw new Unsupported("an ID far from its counter's base at " + where);
                    }
                    return k;
                }
            }
            throw new Unsupported("a number that differs between builds, not an ID, at " + where + ": " + va + " / " + vb + " / " + vc);
        }

        Prog program(Object a, Object b, Object c, String path) throws Unsupported, ReflectiveOperationException {
            Prog p = new Prog();
            p.proto = a;
            p.cls = a.getClass();
            String where = path + " (" + p.cls.getName() + ")";
            if (p.cls.isArray()) {
                int len = Array.getLength(a);
                if (Array.getLength(b) != len || Array.getLength(c) != len) {
                    throw new Unsupported("array lengths differ: " + where);
                }
                Class<?> ct = p.cls.getComponentType();
                if (ct.isPrimitive()) {
                    p.kind = 1;
                    List<long[]> ids = new ArrayList<>();
                    for (int k = 0; k < len; k++) {
                        Object ea = Array.get(a, k);
                        Object eb = Array.get(b, k);
                        Object ec = Array.get(c, k);
                        if (ea.equals(eb) && ea.equals(ec)) {
                            continue;
                        }
                        if (ct != int.class && ct != long.class) {
                            throw new Unsupported("primitive array elements differ: " + where);
                        }
                        long va = ((Number) ea).longValue();
                        Counter cn = counter(va, ((Number) eb).longValue(), ((Number) ec).longValue(), where + "[" + k + "]");
                        ids.add(new long[] {k, cn.ordinal(), va - cal[0].k * cn.step});
                    }
                    p.idElements = new int[ids.size()];
                    p.idCounters = new Counter[ids.size()];
                    p.idOffsetsInCounter = new long[ids.size()];
                    p.idTypes = new char[ids.size()];
                    for (int k = 0; k < ids.size(); k++) {
                        p.idElements[k] = (int) ids.get(k)[0];
                        p.idCounters[k] = Counter.values()[(int) ids.get(k)[1]];
                        p.idOffsetsInCounter[k] = ids.get(k)[2];
                        p.idTypes[k] = ct == int.class ? 'I' : 'J';
                    }
                } else {
                    p.kind = 2;
                    p.refs = new Slot[len];
                    for (int k = 0; k < len; k++) {
                        p.refs[k] = slot(Array.get(a, k), Array.get(b, k), Array.get(c, k), where + "[" + k + "]");
                    }
                }
                return p;
            }
            if (REBUILT.contains(p.cls)) {
                p.kind = 4;
                List<Object> ea = new ArrayList<>((Set<?>) a);
                List<Object> eb = new ArrayList<>((Set<?>) b);
                List<Object> ec = new ArrayList<>((Set<?>) c);
                if (ea.size() != eb.size() || ea.size() != ec.size()) {
                    throw new Unsupported("set sizes differ: " + where);
                }
                p.refs = new Slot[ea.size()];
                for (int k = 0; k < ea.size(); k++) {
                    p.refs[k] = slot(ea.get(k), eb.get(k), ec.get(k), where + "{" + k + "}");
                }
                return p;
            }
            if (p.cls.isHidden() || p.cls.isRecord()) {
                // a lambda (its captured values) or a record (its components): final fields Unsafe does not write, so
                // the object is made again through its constructor
                p.kind = 3;
                List<Field> fs = new ArrayList<>();
                if (p.cls.isRecord()) {
                    java.lang.reflect.RecordComponent[] rcs = p.cls.getRecordComponents();
                    Class<?>[] types = new Class<?>[rcs.length];
                    for (int k = 0; k < rcs.length; k++) {
                        fs.add(p.cls.getDeclaredField(rcs[k].getName()));
                        types[k] = rcs[k].getType();
                    }
                    p.ctor = p.cls.getDeclaredConstructor(types);
                } else {
                    Constructor<?>[] cs = p.cls.getDeclaredConstructors();
                    if (cs.length != 1) {
                        throw new Unsupported("hidden class with " + cs.length + " constructors: " + where);
                    }
                    p.ctor = cs[0];
                    fs.addAll(Arrays.asList(p.cls.getDeclaredFields()));
                    fs.removeIf(f -> Modifier.isStatic(f.getModifiers()));
                    fs.sort(Comparator.comparingInt(f -> Integer.parseInt(f.getName().substring(f.getName().indexOf('$') + 1))));
                }
                p.ctor.setAccessible(true);
                Class<?>[] params = p.ctor.getParameterTypes();
                if (params.length != fs.size()) {
                    throw new Unsupported("lambda fields and constructor differ: " + where);
                }
                p.refs = new Slot[fs.size()];
                for (int k = 0; k < fs.size(); k++) {
                    Field f = fs.get(k);
                    if (f.getType() != params[k]) {
                        throw new Unsupported("lambda field order: " + where);
                    }
                    f.setAccessible(true);
                    if (f.getType().isPrimitive()) {
                        if (!f.get(a).equals(f.get(b)) || !f.get(a).equals(f.get(c))) {
                            throw new Unsupported("lambda captures a number that differs: " + where);
                        }
                        p.refs[k] = new Slot(Slot.VALUE, f.get(a), 0, null, 0, null);
                    } else {
                        p.refs[k] = slot(f.get(a), f.get(b), f.get(c), where + "." + f.getName());
                    }
                }
                return p;
            }
            p.kind = 0;
            List<Long> refOffsets = new ArrayList<>();
            List<Slot> refs = new ArrayList<>();
            List<long[]> ids = new ArrayList<>();
            for (Field f : instanceFields(p.cls)) {
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                String fw = where + "." + f.getName();
                if (t.isPrimitive()) {
                    long va, vb, vc;
                    if (t == int.class) {
                        va = U.getInt(a, off);
                        vb = U.getInt(b, off);
                        vc = U.getInt(c, off);
                    } else if (t == long.class) {
                        va = U.getLong(a, off);
                        vb = U.getLong(b, off);
                        vc = U.getLong(c, off);
                    } else {
                        Object pa = boxedField(a, off, t);
                        if (!pa.equals(boxedField(b, off, t)) || !pa.equals(boxedField(c, off, t))) {
                            throw new Unsupported("a field differs between builds: " + fw);
                        }
                        continue;
                    }
                    if (va == vb && va == vc) {
                        continue;
                    }
                    Counter cn = counter(va, vb, vc, fw);
                    ids.add(new long[] {off, cn.ordinal(), va - cal[0].k * cn.step, t == int.class ? 'I' : 'J'});
                } else {
                    refOffsets.add(off);
                    refs.add(slot(U.getObject(a, off), U.getObject(b, off), U.getObject(c, off), fw));
                }
            }
            p.refOffsets = refOffsets.stream().mapToLong(Long::longValue).toArray();
            p.refs = refs.toArray(new Slot[0]);
            p.idOffsets = new long[ids.size()];
            p.idCounters = new Counter[ids.size()];
            p.idOffsetsInCounter = new long[ids.size()];
            p.idTypes = new char[ids.size()];
            for (int k = 0; k < ids.size(); k++) {
                p.idOffsets[k] = ids.get(k)[0];
                p.idCounters[k] = Counter.values()[(int) ids.get(k)[1]];
                p.idOffsetsInCounter[k] = ids.get(k)[2];
                p.idTypes[k] = (char) ids.get(k)[3];
            }
            return p;
        }
    }

    private static Object boxedField(Object o, long off, Class<?> t) {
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
            return Float.floatToRawIntBits(U.getFloat(o, off));
        }
        return Double.doubleToRawLongBits(U.getDouble(o, off));
    }

    // ---- the check of a learned plan ----

    /**
     * A clone and a fresh build in two games with the same counters must be the same graph: same shared objects, same
     * roles, equal primitives (IDs included), same shape; the counters and tracker entries after must agree.
     */
    private static void check(IPaperCard paper, Plan plan, GameType type) throws Unsupported, ReflectiveOperationException {
        Calibration fresh = new Calibration(type, 4);
        Calibration cloned = new Calibration(type, 4);
        Card f = fresh.build(paper);
        Card c = clone(plan, paper, cloned.owner, cloned.cardId, cloned.game);
        String diff = Compare.graphs(f, c, fresh.game, fresh.owner, cloned.game, cloned.owner, paper);
        if (diff != null) {
            throw new Unsupported("clone differs from a fresh build: " + diff);
        }
        for (Counter k : Counter.values()) {
            if (k.get(fresh.game, fresh.cardId) != k.get(cloned.game, cloned.cardId)) {
                throw new Unsupported("counter " + k + " differs after a clone");
            }
        }
        if (trackerCells(fresh.game.getTracker()).size() != trackerCells(cloned.game.getTracker()).size()) {
            throw new Unsupported("tracker entries differ after a clone");
        }
    }

    /** Structural comparison of two card graphs from two games (also used by tests on whole games). */
    static final class Compare {
        private Compare() {
        }

        /** {@code null} when equal, else the first difference. */
        static String graphs(Object x, Object y, Game gx, Player ox, Game gy, Player oy, IPaperCard paper)
                throws ReflectiveOperationException {
            return walk(x, y, gx, ox, gy, oy, paper, true);
        }

        /**
         * Two games compared object by object from the game down (fields, arrays, ID-valued primitives included):
         * {@code null} when equal, else the first difference. Objects both games share are not entered.
         */
        static String games(Game x, Game y) throws ReflectiveOperationException {
            return walk(x, y, x, null, y, null, null, false);
        }

        private static String walk(Object x, Object y, Game gx, Player ox, Game gy, Player oy, IPaperCard paper,
                                   boolean roles) throws ReflectiveOperationException {
            IdentityHashMap<Object, Object> pairs = new IdentityHashMap<>();
            IdentityHashMap<Object, Object> back = new IdentityHashMap<>();
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[] {x, y, roles ? "card" : "game"});
            while (!queue.isEmpty()) {
                Object[] t = queue.poll();
                Object a = t[0];
                Object b = t[1];
                String where = (String) t[2];
                if (a == null || b == null) {
                    if (a != b) {
                        return "null at " + where;
                    }
                    continue;
                }
                if (a == b) {
                    continue;
                }
                int ra = roles ? roleOf(a, gx, ox, paper) : -1;
                if (roles && (ra >= 0 || roleOf(b, gy, oy, paper) >= 0)) {
                    if (ra != roleOf(b, gy, oy, paper)) {
                        return "role at " + where;
                    }
                    continue;
                }
                if (!roles && (a instanceof com.google.common.eventbus.EventBus || a instanceof ThreadLocal<?>
                        || a instanceof Thread || a instanceof java.util.concurrent.locks.Lock)) {
                    continue; // the game's machinery, not its state
                }
                Class<?> cls = a.getClass();
                if (cls != b.getClass()) {
                    return "class at " + where + ": " + cls.getName() + " / " + b.getClass().getName();
                }
                if (cls == String.class || cls == Integer.class || cls == Long.class || cls == Boolean.class
                        || cls == Character.class || cls == Double.class || cls == Float.class || cls == Short.class
                        || cls == Byte.class) {
                    if (!a.equals(b)) {
                        return "value at " + where + ": " + a + " / " + b;
                    }
                    continue;
                }
                Object pa = pairs.get(a);
                if (pa != null || back.containsKey(b)) {
                    if (pa != b) {
                        return "sharing at " + where;
                    }
                    continue;
                }
                pairs.put(a, b);
                back.put(b, a);
                if (cls.isArray()) {
                    int len = Array.getLength(a);
                    if (len != Array.getLength(b)) {
                        return "length at " + where;
                    }
                    for (int k = 0; k < len; k++) {
                        Object ea = Array.get(a, k);
                        Object eb = Array.get(b, k);
                        if (cls.getComponentType().isPrimitive()) {
                            if (!ea.equals(eb)) {
                                return "element at " + where + "[" + k + "]";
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
                        return "set size at " + where;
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
                    long off = U.objectFieldOffset(f);
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive()) {
                        Object va = ft == int.class ? (Object) U.getInt(a, off) : ft == long.class ? (Object) U.getLong(a, off) : boxedField(a, off, ft);
                        Object vb = ft == int.class ? (Object) U.getInt(b, off) : ft == long.class ? (Object) U.getLong(b, off) : boxedField(b, off, ft);
                        if (!roles && ft == int.class && (int) va == gx.getId() && (int) vb == gy.getId()) {
                            continue; // two copies are two games: the game's ID (game, game view)
                        }
                        if (!va.equals(vb)) {
                            return "field " + where + "." + f.getName() + ": " + va + " / " + vb;
                        }
                    } else {
                        queue.add(new Object[] {U.getObject(a, off), U.getObject(b, off), where + "." + f.getName()});
                    }
                }
            }
            return null;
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
