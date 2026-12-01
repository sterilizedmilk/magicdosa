package magicdosa.agent.shadow;

import com.google.common.collect.Multimap;
import com.google.common.collect.Table;
import forge.card.CardStateName;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.card.CardState;
import forge.game.player.Player;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.Trigger;
import forge.item.IPaperCard;
import forge.trackable.TrackableObject;
import forge.trackable.Tracker;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Cards of a search copy cloned from a prototype instead of built from their script (copy-cost study 2026-12-01, item 2):
 * {@code CardFactory.getCard} reads the card's script and builds every ability anew, most of a copy's time.
 * <p>
 * The first time a game thread needs a card, it builds it with {@code getCard} in an empty game of its own (the
 * prototype, kept and never played) and notes the ability IDs it took. Every later card of that script is a {@link Card} whose states copy the
 * prototype's ({@code CardState.copyFrom}, as Forge copies tokens), then {@link Pair walked} beside the prototype:
 * <ul>
 *   <li>every ability (spell ability, trigger, static ability, replacement effect) gets the ID a fresh {@code getCard}
 *       would give it at this point: its prototype's ID moved by where the game's counters stand, and the counters end
 *       where the fresh build would leave them, so the copy hands out the same IDs from then on;</li>
 *   <li>references the copy took over from the prototype (a trait's card state, the prototype's owner, card or game)
 *       point to the clone's own;</li>
 *   <li>an ability the prototype built while it was made and the state copy leaves out (a land's or a permanent's own
 *       spell, a saga's rules effect) is copied in;</li>
 *   <li>everything else (texts, numbers, parameters, keywords, the structure of every collection) must equal the
 *       prototype's. If anything differs the clone is dropped and the card is built with {@code getCard}; a script whose
 *       clone differed is not cloned again.</li>
 * </ul>
 * The clone is meant to be the card a fresh build gives (tested over every card of our decks, IDs included:
 * {@code CardPrototypesTest}). <b>Off by default</b> ({@code -Dmagicdosa.copy.prototypes=true} turns it on): on the gen0
 * roots (12-02) it made a copy 22% slower, not faster. Forge's state copy ({@code CardState.copyFrom}) costs about what
 * reading the script does, and the walk comes on top (copy-impl report, copy-cost-study-1201.md). Kept for the upstream
 * "card clone" note (docs/upstream-candidates.md 17) and as the test of what a clone must fix.
 */
final class CardPrototypes {
    static volatile boolean ON = Boolean.getBoolean("magicdosa.copy.prototypes");

    /** Cards cloned / built from the script because no clone was possible (diagnostics). */
    static final LongAdder CLONED = new LongAdder(), BUILT = new LongAdder(), DIFFERED = new LongAdder();
    /** Why clones differed, by the first difference (diagnostics, bounded). */
    static final Map<String, Integer> DIFFERENCES = new ConcurrentHashMap<>();

    /** One script's prototype on one game thread. */
    private static final class Proto {
        final Card card;
        final int[] before;
        final int[] delta;
        boolean usable = true;
        /** Its first clone was compared field by field; later clones are only walked for IDs and fixes. */
        boolean verified;

        Proto(Card card, int[] before, int[] delta) {
            this.card = card;
            this.before = before;
            this.delta = delta;
        }
    }

    /**
     * Prototypes of the current game thread (a game's shadow thread builds every copy of that game), kept as long as
     * the thread runs; they live in the thread's empty game ({@link #SCRATCH}), not in a copy.
     */
    private static final ThreadLocal<Map<IPaperCard, Proto>> PROTOS = ThreadLocal.withInitial(IdentityHashMap::new);

    /** The thread's game that holds its prototypes (empty: no zone holds them, nothing is played in it). */
    private static final ThreadLocal<Game> SCRATCH = new ThreadLocal<>();

    private CardPrototypes() {}

    private static Game scratch(Game like) {
        Game g = SCRATCH.get();
        if (g == null || g.getPlayers().size() != like.getPlayers().size()) {
            List<forge.game.player.RegisteredPlayer> players = new ArrayList<>();
            for (forge.game.player.RegisteredPlayer rp : like.getMatch().getPlayers()) {
                forge.game.player.RegisteredPlayer copy = new forge.game.player.RegisteredPlayer(rp.getDeck());
                copy.setPlayer(rp.getPlayer());
                players.add(copy);
            }
            forge.game.Match match = new forge.game.Match(like.getRules(), players, "prototypes");
            g = magicdosa.adapter.forge.GameCreation.newGame(players, like.getRules(), match);
            g.markAsSimulationCopy();
            g.setNoGUIUser();
            SCRATCH.set(g);
        }
        return g;
    }

    /** Forgets this thread's prototypes (tests). */
    static void clear() {
        PROTOS.get().clear();
        SCRATCH.remove();
    }

    /** The card {@code CardFactory.getCard(pc, owner, id, game)} gives, cloned from a prototype when possible. */
    static Card card(IPaperCard pc, Player owner, int id, Game game) {
        if (!ON || id <= 0) {
            return CardFactory.getCard(pc, owner, id, game);
        }
        Map<IPaperCard, Proto> protos = PROTOS.get();
        Proto p = protos.get(pc);
        if (p == null) {
            Game scratch = scratch(game);
            Player protoOwner = scratch.getPlayers().get(Math.max(0, game.getPlayers().indexOf(owner)));
            int[] before = AbilityIdCounters.read(scratch);
            Card proto = CardFactory.getCard(pc, protoOwner, id, scratch);
            int[] after = AbilityIdCounters.read(scratch);
            p = new Proto(proto, before, AbilityIdCounters.delta(before, after));
            protos.put(pc, p);
        }
        if (!p.usable) {
            BUILT.increment();
            return CardFactory.getCard(pc, owner, id, game);
        }
        int[] base = AbilityIdCounters.read(game);
        Card clone = null;
        try {
            clone = cloneOf(p, owner, id, game, base);
        } catch (RuntimeException | ReflectiveOperationException e) {
            note("exception " + e);
        }
        for (int k = 0; k < AbilityIdCounters.KINDS; k++) {
            AbilityIdCounters.set(game, k, base[k]);
        }
        if (clone == null) {
            p.usable = false;
            DIFFERED.increment();
            BUILT.increment();
            return CardFactory.getCard(pc, owner, id, game);
        }
        AbilityIdCounters.advance(game, p.delta);
        CLONED.increment();
        return clone;
    }

    private static void note(String why) {
        if (DIFFERENCES.size() < 200) {
            DIFFERENCES.merge(why, 1, Integer::sum);
        }
    }

    /** The clone, or null if it differs from the prototype. */
    private static Card cloneOf(Proto p, Player owner, int id, Game game, int[] base) throws ReflectiveOperationException {
        Card proto = p.card;
        Card out = new Card(id, proto.getPaperCard(), game);
        out.setOwner(owner);
        for (CardStateName st : proto.getStates()) {
            if (!out.getStates().contains(st)) {
                out.addAlternateState(st, false);
            }
            out.getState(st).copyFrom(proto.getState(st), false);
        }
        out.setState(proto.getCurrentStateName(), false);
        out.setGamePieceType(proto.getGamePieceType());

        Pair pair = new Pair(true, !p.verified);
        pair.world.put(proto, out);
        pair.world.put(proto.getGame(), game);
        if (proto.getOwner() != null) {
            pair.world.put(proto.getOwner(), owner);
        }
        for (CardStateName st : proto.getStates()) {
            pair.world.put(proto.getState(st), out.getState(st));
        }
        pair.host = out;
        if (!pair.walkFields(proto, out)) {
            note(pair.difference);
            return null;
        }
        // IDs: the prototype's, moved from where its counters stood to where the game's stand
        Tracker tracker = game.getTracker();
        for (Object[] ab : pair.abilities) {
            int kind = kind(ab[0]);
            int protoId = (int) ID[kind].get(ab[0]);
            int rel = protoId - p.before[kind];
            if (rel <= 0 || rel > p.delta[kind]) {
                note("id outside the prototype's range: " + ab[0].getClass().getSimpleName());
                return null;
            }
            ID[kind].set(ab[1], base[kind] + rel);
            if (ab[1] instanceof SpellAbility) {
                SA_VIEW.set(ab[1], SA_VIEW_NEW.newInstance(ab[1], tracker));
                // a final lazy list the shallow clone shares with the prototype: the clone's own, as a fresh card's
                SA_PIPS.set(ab[1], com.google.common.base.Suppliers.memoize(ArrayList::new));
            } else if (kind == AbilityIdCounters.STATIC || kind == AbilityIdCounters.REPLACEMENT) {
                VIEW[kind].set(ab[1], null); // built on first use, as a fresh card's
            }
        }
        p.verified = true;
        return out;
    }

    // ---- walking a prototype and its clone side by side

    private static final Field[] ID = new Field[AbilityIdCounters.KINDS];
    private static final Field[] VIEW = new Field[AbilityIdCounters.KINDS];
    private static final Field SA_VIEW;
    private static final Field SA_PIPS;
    private static final Field MAP_PARAMS;
    private static final Constructor<?> SA_VIEW_NEW;

    static {
        try {
            ID[AbilityIdCounters.SPELL] = declared(SpellAbility.class, "id");
            ID[AbilityIdCounters.TRIGGER] = declared(Trigger.class, "id");
            ID[AbilityIdCounters.STATIC] = declared(StaticAbility.class, "id");
            ID[AbilityIdCounters.REPLACEMENT] = declared(ReplacementEffect.class, "id");
            VIEW[AbilityIdCounters.STATIC] = declared(StaticAbility.class, "view");
            VIEW[AbilityIdCounters.REPLACEMENT] = declared(ReplacementEffect.class, "view");
            SA_VIEW = declared(SpellAbility.class, "view");
            SA_PIPS = declared(SpellAbility.class, "pipsToReduce");
            MAP_PARAMS = declared(forge.game.CardTraitBase.class, "mapParams");
            SA_VIEW_NEW = Class.forName("forge.game.spellability.SpellAbilityView")
                .getDeclaredConstructor(SpellAbility.class, Tracker.class);
            SA_VIEW_NEW.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static Field declared(Class<?> c, String name) throws NoSuchFieldException {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static int kind(Object o) {
        if (o instanceof SpellAbility) {
            return AbilityIdCounters.SPELL;
        }
        if (o instanceof Trigger) {
            return AbilityIdCounters.TRIGGER;
        }
        if (o instanceof StaticAbility) {
            return AbilityIdCounters.STATIC;
        }
        if (o instanceof ReplacementEffect) {
            return AbilityIdCounters.REPLACEMENT;
        }
        return -1;
    }

    private static final Map<Class<?>, Field[]> FIELDS = new ConcurrentHashMap<>();

    /** The non-static fields of a class and its superclasses that the walk reads (views and caches are left out). */
    private static Field[] fields(Class<?> c) {
        return FIELDS.computeIfAbsent(c, k -> {
            List<Field> out = new ArrayList<>();
            for (Class<?> x = k; x != null && x != Object.class; x = x.getSuperclass()) {
                for (Field f : x.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) {
                        continue;
                    }
                    Class<?> t = f.getType();
                    if (TrackableObject.class.isAssignableFrom(t) || Tracker.class.isAssignableFrom(t)
                            || t.getSimpleName().endsWith("Cache") || f.getName().endsWith("Cache")
                            || f.getName().startsWith("cache")
                            || com.google.common.base.Supplier.class.isAssignableFrom(t)
                            || java.util.function.Supplier.class.isAssignableFrom(t)) {
                        continue; // views, caches a fresh card rebuilds on first use, lazy holders (renewed after the walk)
                    }
                    if (f.getName().equals("id") && (isAbilityClass(x) || Card.class.isAssignableFrom(k))) {
                        continue; // abilities: renumbered after the walk; the card's own: the clone's by construction
                    }
                    if (f.getName().endsWith("Version") && t == int.class) {
                        continue; // cache stamps (CardState's static and replacement lists), with the caches left out
                    }
                    f.setAccessible(true);
                    out.add(f);
                }
            }
            return out.toArray(new Field[0]);
        });
    }

    private static final Map<Class<?>, Field[]> REF_FIELDS = new ConcurrentHashMap<>();

    /** {@link #fields} without those of plain value types (primitives, strings, numbers, enums): what a fast walk follows. */
    private static Field[] refFields(Class<?> c) {
        return REF_FIELDS.computeIfAbsent(c, k -> {
            List<Field> out = new ArrayList<>();
            for (Field f : fields(k)) {
                Class<?> t = f.getType();
                if (t.isPrimitive() || t == String.class || Number.class.isAssignableFrom(t) || t == Boolean.class
                        || t == Character.class || t.isEnum() || t == Class.class) {
                    continue;
                }
                out.add(f);
            }
            return out.toArray(new Field[0]);
        });
    }

    private static boolean isAbilityClass(Class<?> x) {
        return x == SpellAbility.class || x == Trigger.class || x == StaticAbility.class || x == ReplacementEffect.class;
    }

    private static boolean leaf(Object v) {
        return v instanceof String || v instanceof Number || v instanceof Boolean || v instanceof Character
            || v instanceof Enum<?> || v instanceof Class<?>;
    }

    private static boolean walked(Object v) {
        String n = v.getClass().getName();
        return n.startsWith("forge.") && !(v instanceof TrackableObject);
    }

    /**
     * A side-by-side walk of two object graphs: {@code a} the prototype's (or a fresh card's, in the test), {@code b} the
     * clone's. {@link #world} maps the prototype's card, states, owner and game to the clone's. With {@link #fix}, a
     * clone field that still holds the prototype's object where the clone's own belongs is set to it, parameters and
     * abilities the clone lacks are copied in; any other difference ends the walk ({@link #difference}). With
     * {@link #verify} off (every clone of a prototype after its first, whose walk compared everything), values are
     * not compared: the walk only follows references, to find the abilities and fix what the copy gets wrong the same
     * way each time.
     */
    static final class Pair {
        final boolean fix;
        final boolean verify;
        final Map<Object, Object> world = new IdentityHashMap<>();
        final IdentityHashMap<Object, Object> seen = new IdentityHashMap<>();
        /** Abilities met: {prototype's, clone's}, in walk order. */
        final List<Object[]> abilities = new ArrayList<>();
        Card host;
        String difference;
        int fixes;
        /** Compare ability IDs too (the test: a fresh card and a clone built at the same counters). */
        boolean compareIds;
        /** Test: classes of the objects both graphs share, with counts (null: not collected). */
        Map<String, Integer> shared;
        /** Where the walk is (field names, indexes), for the difference's text only. */
        private final Object[] at = new Object[512];
        private int depth;

        Pair(boolean fix) {
            this(fix, true);
        }

        Pair(boolean fix, boolean verify) {
            this.fix = fix;
            this.verify = verify;
        }

        private void push(Object step) {
            if (depth < at.length) {
                at[depth] = step;
            }
            depth++;
        }

        private void pop() {
            depth--;
        }

        private boolean differ(String what, Object a, Object b) {
            StringBuilder p = new StringBuilder("card");
            for (int i = 0; i < Math.min(depth, at.length); i++) {
                Object s = at[i];
                p.append(s instanceof Integer n ? "[" + n + "]" : "." + s);
            }
            difference = p + what + ": " + describe(a) + " vs " + describe(b);
            return false;
        }

        private static String describe(Object o) {
            if (o == null) {
                return "null";
            }
            String s = leaf(o) ? String.valueOf(o) : o.getClass().getSimpleName();
            return s.length() > 60 ? s.substring(0, 60) : s;
        }

        boolean walkFields(Object a, Object b) throws ReflectiveOperationException {
            for (Field f : verify ? fields(a.getClass()) : refFields(a.getClass())) {
                Object va = f.get(a);
                Object vb = f.get(b);
                push(f.getName());
                try {
                    Object mapped = va == null ? null : world.get(va);
                    if (mapped != null && vb != mapped) {
                        if (fix && vb == va) {
                            f.set(b, mapped); // the clone still points to the prototype's own
                            fixes++;
                            vb = mapped;
                        } else {
                            return differ("", va, vb);
                        }
                    }
                    if (fix && va != null && f.equals(MAP_PARAMS) && !sameInOrder((Map<?, ?>) va, (Map<?, ?>) vb)) {
                        // Forge's trait copy starts from the original parameters and drops those added after parsing (a
                        // keyword's ability); a fresh card has them, as the prototype does
                        vb = inOrder((Map<?, ?>) va);
                        f.set(b, vb);
                        fixes++;
                    }
                    if (fix && va instanceof Map<?, ?> ma && vb instanceof Map<?, ?> mb && mb.isEmpty() && !ma.isEmpty()
                            && kind(ma.values().iterator().next()) >= 0) {
                        // abilities the prototype built while it was made, kept by key (a land's mana abilities by colour)
                        @SuppressWarnings("unchecked")
                        Map<Object, Object> fill = (Map<Object, Object>) mb;
                        for (Map.Entry<?, ?> e : ma.entrySet()) {
                            fill.put(e.getKey(), copyAbility(e.getValue()));
                        }
                        fixes++;
                    }
                    if (fix && va != null && vb == null && kind(va) >= 0) {
                        // an ability the prototype built while it was made (a land's play ability, a saga's rules effect)
                        vb = copyAbility(va);
                        f.set(b, vb);
                        fixes++;
                    }
                    if (!walk(va, vb)) {
                        return false;
                    }
                } finally {
                    pop();
                }
            }
            if (compareIds) {
                int k = kind(a);
                if (k >= 0 && (int) ID[k].get(a) != (int) ID[k].get(b)) {
                    return differ(".id", ID[k].get(a), ID[k].get(b));
                }
            }
            return true;
        }

        /**
         * A hash map with the entries of {@code a} in {@code a}'s iteration order (which depends on its table size: a
         * map that grew while parsing iterates otherwise than a copy sized for its entries).
         */
        private static Map<?, ?> inOrder(Map<?, ?> a) {
            for (int capacity = 16; capacity <= 1 << 12; capacity <<= 1) {
                HashMap<Object, Object> m = new HashMap<>(capacity);
                for (Map.Entry<?, ?> e : a.entrySet()) {
                    m.put(e.getKey(), e.getValue());
                }
                if (sameInOrder(a, m)) {
                    return m;
                }
            }
            return new HashMap<>(a); // not reproduced: a verifying walk finds the difference
        }

        /** Equal entries in the same iteration order. */
        private static boolean sameInOrder(Map<?, ?> a, Map<?, ?> b) {
            if (a == null || b == null || a.size() != b.size()) {
                return a == b;
            }
            Iterator<? extends Map.Entry<?, ?>> ib = b.entrySet().iterator();
            for (Map.Entry<?, ?> ea : a.entrySet()) {
                Map.Entry<?, ?> eb = ib.next();
                if (!java.util.Objects.equals(ea.getKey(), eb.getKey()) || !java.util.Objects.equals(ea.getValue(), eb.getValue())) {
                    return false;
                }
            }
            return true;
        }

        private Object copyAbility(Object a) {
            if (a instanceof SpellAbility sa) {
                return sa.copy(host, false);
            }
            if (a instanceof Trigger t) {
                return t.copy(host, false);
            }
            if (a instanceof StaticAbility st) {
                return st.copy(host, false);
            }
            return ((ReplacementEffect) a).copy(host, false);
        }

        boolean walk(Object a, Object b) throws ReflectiveOperationException {
            if (a == null || b == null) {
                return a == b || differ("", a, b);
            }
            if (a == b) {
                // shared by both (a script-wide object such as the card's rules, or one Forge's own copies share too)
                Object self = world.get(a);
                if (self != null && self != a) {
                    return differ("", a, b);
                }
                if (shared != null && !leaf(a)) {
                    shared.merge(a.getClass().getName(), 1, Integer::sum);
                }
                return true;
            }
            Object mapped = world.get(a);
            if (mapped != null) {
                if (mapped != b) {
                    return differ("", a, b);
                }
                if (a instanceof CardState && !seen.containsKey(a)) {
                    seen.put(a, b); // a state of the card: walked once
                    return walkFields(a, b);
                }
                return true;
            }
            if (leaf(a)) {
                return !verify || a.equals(b) || differ("", a, b);
            }
            if (a.getClass() != b.getClass()) {
                return differ(" (class)", a, b);
            }
            Object pairedWith = seen.get(a);
            if (pairedWith != null) {
                return pairedWith == b || differ(" (shared)", a, b);
            }
            seen.put(a, b);
            if (kind(a) >= 0) {
                abilities.add(new Object[] {a, b});
            }
            if (a instanceof Map<?, ?> ma) {
                Map<?, ?> mb = (Map<?, ?>) b;
                if (ma.size() != mb.size()) {
                    return differ(".size", ma.size(), mb.size());
                }
                Iterator<? extends Map.Entry<?, ?>> ia = ma.entrySet().iterator();
                Iterator<? extends Map.Entry<?, ?>> ib = mb.entrySet().iterator();
                int i = 0;
                while (ia.hasNext()) {
                    Map.Entry<?, ?> ea = ia.next();
                    Map.Entry<?, ?> eb = ib.next();
                    if (!verify && i == 0 && leaf(ea.getKey()) && (ea.getValue() == null || leaf(ea.getValue()))) {
                        return true; // a map of plain values: nothing to find in it
                    }
                    push(i++);
                    try {
                        if (!walk(ea.getKey(), eb.getKey()) || !walk(ea.getValue(), eb.getValue())) {
                            return false;
                        }
                    } finally {
                        pop();
                    }
                }
                return true;
            }
            if (a instanceof Multimap<?, ?> ma) {
                return walk(ma.asMap(), ((Multimap<?, ?>) b).asMap());
            }
            if (a instanceof Table<?, ?, ?> ta) {
                return walk(ta.rowMap(), ((Table<?, ?, ?>) b).rowMap());
            }
            if (a instanceof Collection<?> ca) {
                Collection<?> cb = (Collection<?>) b;
                if (ca.size() != cb.size()) {
                    return differ(".size", ca.size(), cb.size());
                }
                Iterator<?> ia = ca.iterator();
                Iterator<?> ib = cb.iterator();
                int i = 0;
                while (ia.hasNext()) {
                    Object x = ia.next();
                    Object y = ib.next();
                    if (!verify && i == 0 && x != null && leaf(x)) {
                        return true; // a collection of plain values
                    }
                    push(i++);
                    try {
                        if (!walk(x, y)) {
                            return false;
                        }
                    } finally {
                        pop();
                    }
                }
                return true;
            }
            if (a.getClass().isArray()) {
                if (a.getClass().getComponentType().isPrimitive()) {
                    return !verify || java.util.Objects.deepEquals(a, b) || differ(" (array)", a, b);
                }
                int n = Array.getLength(a);
                if (n != Array.getLength(b)) {
                    return differ(".length", n, Array.getLength(b));
                }
                for (int i = 0; i < n; i++) {
                    push(i);
                    try {
                        if (!walk(Array.get(a, i), Array.get(b, i))) {
                            return false;
                        }
                    } finally {
                        pop();
                    }
                }
                return true;
            }
            if (a instanceof Card || a instanceof Player || a instanceof Game) {
                return differ(" (another card, player or game)", a, b);
            }
            if (walked(a)) {
                return walkFields(a, b);
            }
            return !verify || a.equals(b) || differ("", a, b);
        }
    }

    /** Test support: walks a fresh card and a clone built in the same game at the same counters, IDs compared. */
    static String sameAs(Card fresh, Card clone) throws ReflectiveOperationException {
        Pair pair = new Pair(false);
        pair.compareIds = true;
        pair.world.put(fresh, clone);
        for (CardStateName st : fresh.getStates()) {
            if (clone.hasState(st)) {
                pair.world.put(fresh.getState(st), clone.getState(st));
            }
        }
        return pair.walkFields(fresh, clone) ? null : pair.difference;
    }

    /** Test: this thread's prototype of a card, or null. */
    static Card prototypeOf(IPaperCard pc) {
        Proto p = PROTOS.get().get(pc);
        return p == null ? null : p.card;
    }

    /** Diagnostics line. */
    static String line() {
        Map<String, Integer> top = new HashMap<>(DIFFERENCES);
        return "prototypes: cloned=" + CLONED.sum() + " built=" + BUILT.sum() + " differed=" + DIFFERED.sum()
            + (top.isEmpty() ? "" : " first differences " + top);
    }
}
