package magicdosa.agent.shadow;

import com.google.common.eventbus.Subscribe;
import forge.card.CardStateName;
import forge.card.CardType;
import forge.card.ICardFace;
import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.card.CardState;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lazy library cards for search copies (copy-cost study 2, item B, prototype; 2026-12-02 "테스트 해보자"). A copy builds
 * an unknown library card as a placeholder: a bare {@link Card} with the front face's characteristics (name, types, mana
 * cost, colour, power, toughness) and no abilities, which is what shuffles, counts and searches' filters read. The card
 * is built in full ("materialised"), in place, so every reference to it stays good, before anything can read more:
 * <ul>
 * <li>when a spell or ability that reads a library goes on the stack (search, dig, scry, surveil, mill, draw, ...): the
 * libraries it can read are materialised whole;</li>
 * <li>after the search deals the unseen cards: the placeholders dealt to a hand and the top {@link #TOP} cards of each
 * library (a draw step draws without the stack);</li>
 * <li>the cards some seat knows or has seen ({@link #keepReal}).</li>
 * </ul>
 * The ability ID counters move on at the copy by what each card would have taken, and a materialised card takes those
 * very IDs, so the copy hands out the same IDs as a full copy. A placeholder that leaves its library, or that a choice
 * shows, is a leak: counted ({@link #LEAKS}), and the simulation fails ({@link #check}); never silently played on.
 * Off by default ({@code -Dmagicdosa.copy.abstractLibrary=true} turns it on) until its acceptance measurements pass.
 */
public final class AbstractLibrary {
    public static volatile boolean ON = Boolean.getBoolean("magicdosa.copy.abstractLibrary");
    /** Library cards from the top that every copy builds in full. */
    static final int TOP = Integer.getInteger("magicdosa.copy.abstractLibrary.top", 2);

    public static final LongAdder PLACEHOLDERS = new LongAdder(), MATERIALISED = new LongAdder(), LEAKS = new LongAdder(),
        TAKE_MISMATCHES = new LongAdder(), STRAY_REFERENCES = new LongAdder();

    /** One console line with the counters, empty while the switch is off. */
    public static String line() {
        return ON ? "abstractLibrary placeholders=" + PLACEHOLDERS.sum() + " materialised=" + MATERIALISED.sum()
            + " leaks=" + LEAKS.sum() + " takeMismatches=" + TAKE_MISMATCHES.sum() + " strayReferences="
            + STRAY_REFERENCES.sum() : "";
    }

    /** What a card of a script takes when built in full: ability IDs per kind, and whether it may be a placeholder. */
    private record Script(int[] take, boolean placeholderOk) {}
    private static final Map<IPaperCard, Script> SCRIPTS = new ConcurrentHashMap<>();

    private final Game game;
    /** Placeholders not yet materialised -> the ability ID counters' values where a full copy built them. */
    private final Map<Card, int[]> pending = new IdentityHashMap<>();
    private final Map<Integer, Card> pendingById = new java.util.HashMap<>();
    private String leak;

    AbstractLibrary(Game game) {
        this.game = game;
        game.subscribeToEvents(this);
    }

    // ---- at the copy

    /** Whether a copy may leave this library card a placeholder: a plain card whose script is known to allow it. */
    static boolean mayBePlaceholder(Card c) {
        if (c.getPaperCard() == null || c.isToken() || c.isImmutable() || c.isFaceDown() || c.isPlotted()
                || c.hasCounters()) {
            return false;
        }
        Script s = SCRIPTS.get(c.getPaperCard());
        return s != null && s.placeholderOk;
    }

    /** Learns what a fully built card of this script takes (its counters before and after building it). */
    static void learn(Card built, int[] before, int[] after) {
        if (built.getPaperCard() == null || built.isToken()) {
            return;
        }
        SCRIPTS.computeIfAbsent(built.getPaperCard(), k -> new Script(AbilityIdCounters.delta(before, after), libraryQuiet(built)));
    }

    /** A placeholder for {@code like}: reserves the IDs the full card would take. */
    Card placeholder(Card like, Player owner) {
        Script s = SCRIPTS.get(like.getPaperCard());
        Card c = new Card(like.getId(), like.getPaperCard(), game);
        c.setOwner(owner);
        ICardFace f = like.getPaperCard().getRules().getMainPart();
        CardState st = c.getState(CardStateName.Original);
        st.setName(f.getName());
        st.setType(new CardType(f.getType()));
        st.setManaCost(f.getManaCost());
        st.setColor(f.getColor());
        st.setBasePower(f.getIntPower());
        st.setBaseToughness(f.getIntToughness());
        // a placeholder planeswalker or battle in a library is asked for its rules replacements (every card in the game
        // is, for each replacement event): it needs its loyalty or defense as the full card has it
        st.setBaseLoyalty(f.getInitialLoyalty());
        st.setBaseDefense(f.getDefense());
        c.setGamePieceType(like.getPaperCard().getRules().getType().getGamePieceType());
        pending.put(c, AbilityIdCounters.read(game));
        pendingById.put(c.getId(), c);
        AbilityIdCounters.advance(game, s.take);
        PLACEHOLDERS.increment();
        return c;
    }

    /** No trait of the card works from a library (statics, triggers, replacements, abilities): our decks' cards. */
    private static boolean libraryQuiet(Card c) {
        for (CardState st : c.getStates().stream().map(c::getState).toList()) {
            List<CardTraitBase> traits = new ArrayList<>();
            st.getStaticAbilities().forEach(traits::add);
            st.getTriggers().forEach(traits::add);
            st.getReplacementEffects().forEach(traits::add);
            st.getSpellAbilities().forEach(traits::add);
            for (CardTraitBase t : traits) {
                for (String key : new String[] {"EffectZone", "TriggerZones", "ActiveZones", "ActivationZone"}) {
                    String v = t.getParam(key);
                    if (v != null && (v.contains("Library") || v.contains("All"))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    // ---- after the deal

    /**
     * Materialises the placeholders the deal put in a hand, the top cards of each library and the cards {@code known}
     * names (Forge card numbers some seat knows or has seen).
     */
    public void afterDeal(Set<Integer> known) {
        for (Player p : game.getPlayers()) {
            for (Card c : new ArrayList<>(p.getCardsIn(ZoneType.Hand))) {
                materialise(c);
            }
            List<Card> lib = new ArrayList<>(p.getCardsIn(ZoneType.Library));
            for (int i = 0; i < lib.size(); i++) {
                if (i < TOP || known.contains(lib.get(i).getId())) {
                    materialise(lib.get(i));
                }
            }
        }
    }

    public static AbstractLibrary of(GameCopier copier) {
        return copier.abstractLibrary();
    }

    // ---- during the simulation

    @Subscribe
    public void cast(GameEventSpellAbilityCast e) {
        if (pending.isEmpty()) {
            return;
        }
        for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
            for (SpellAbility sa = si.getSpellAbility(); sa != null; sa = sa.getSubAbility()) {
                if (readsLibrary(sa)) {
                    // which library is read is often only known at resolution (a target's controller, each player): all
                    materialiseAll();
                    return;
                }
            }
        }
    }

    @Subscribe
    public void moved(GameEventCardChangeZone e) {
        if (e.from() != null && e.from().zoneType() == ZoneType.Library && e.card() != null
                && pendingById.containsKey(e.card().getId())) {
            leak("a placeholder left the library to " + (e.to() == null ? "nowhere" : e.to().zoneType()));
        }
    }

    private void leak(String what) {
        LEAKS.increment();
        if (leak == null) {
            leak = what;
        }
    }

    /** Fails the simulation if a placeholder leaked (the event bus swallows a subscriber's exceptions). */
    public void check() {
        if (leak != null) {
            throw new IllegalStateException("abstract library: " + leak);
        }
    }

    static boolean readsLibrary(SpellAbility sa) {
        if (sa.getApi() == null) {
            return false;
        }
        switch (sa.getApi()) {
            case ChangeZone, ChangeZoneAll:
                return sa.getParamOrDefault("Origin", "").contains("Library");
            case Dig, DigMultiple, DigUntil, PeekAndReveal, RearrangeTopOfLibrary, Scry, Surveil, Explore, Discover,
                 Seek, Mill, Draw, Shuffle, Reveal, ChooseCard, Play, ExchangeZone:
                return true;
            default:
                return false;
        }
    }

    void materialiseAll() {
        for (Card c : new ArrayList<>(pending.keySet())) {
            materialise(c);
        }
    }

    /** Builds a placeholder in full, in place (the same object), with the IDs a full copy gave it. */
    void materialise(Card c) {
        int[] at = pending.remove(c);
        if (at == null) {
            return;
        }
        pendingById.remove(c.getId());
        int[] now = AbilityIdCounters.read(game);
        for (int k = 0; k < AbilityIdCounters.KINDS; k++) {
            AbilityIdCounters.set(game, k, at[k]);
        }
        Card full = CardFactory.getCard(c.getPaperCard(), c.getOwner(), c.getId(), game);
        int[] after = AbilityIdCounters.read(game);
        Script s = SCRIPTS.get(c.getPaperCard());
        if (!java.util.Arrays.equals(AbilityIdCounters.delta(at, after), s.take)) {
            TAKE_MISMATCHES.increment();
            leak("a materialised card took other IDs than its script's");
        }
        for (int k = 0; k < AbilityIdCounters.KINDS; k++) {
            AbilityIdCounters.set(game, k, now[k]);
        }
        transplant(full, c);
        MATERIALISED.increment();
    }

    // ---- in place: the full card's insides into the placeholder object

    /** Fields of a library card that the copy (or the game) set on the placeholder, not the card's script. */
    private static final Set<String> KEEP = Set.of("currentZone", "savedLastKnownZone", "turnInZone", "turnInController",
        "tapped", "id");
    private static final List<Field> CARD_FIELDS = cardFields();
    private static final Field CURRENT_ZONE = field(Card.class, "currentZone");
    private static final Field TAPPED = field(Card.class, "tapped");

    private static List<Field> cardFields() {
        List<Field> out = new ArrayList<>();
        for (Class<?> k = Card.class; k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !KEEP.contains(f.getName())) {
                    f.setAccessible(true);
                    out.add(f);
                }
            }
        }
        return out;
    }

    private static Field field(Class<?> k, String name) {
        try {
            Field f = k.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Traits a card state builds on first use (land, permanent and aura spells, basic land mana, the loyalty, defense,
     * saga and other rules replacements, turn-face-up abilities, trigger abilities), each taking an ability ID then. A
     * full copy's card builds them at the same moments as the placeholder did, and keeps them; so the full card takes
     * over the placeholder's, with their IDs, instead of building them anew later with other IDs.
     */
    private static final List<Field> LAZY_TRAITS = java.util.stream.Stream.of("landAbility", "auraAbility",
            "permanentAbility", "loyaltyRep", "defenseRep", "sagaRep", "adventureRep", "omenRep", "vengeanceRep",
            "manifestUp", "cloakUp").map(n -> field(CardState.class, n)).toList();
    private static final List<Field> LAZY_TRAIT_MAPS = List.of(field(CardState.class, "landManaAbilities"),
        field(CardState.class, "abilityForTrigger"));

    @SuppressWarnings("unchecked")
    private static void carryLazyTraits(Card placeholder, Card full) throws IllegalAccessException {
        for (CardStateName n : placeholder.getStates()) {
            if (!full.hasState(n)) {
                continue;
            }
            CardState from = placeholder.getState(n);
            CardState to = full.getState(n);
            for (Field f : LAZY_TRAITS) {
                Object t = f.get(from);
                if (t != null) {
                    ((CardTraitBase) t).setCardState(to);
                    f.set(to, t);
                }
            }
            for (Field f : LAZY_TRAIT_MAPS) {
                Map<Object, Object> m = (Map<Object, Object>) f.get(from);
                m.values().forEach(t -> ((CardTraitBase) t).setCardState(to));
                ((Map<Object, Object>) f.get(to)).putAll(m);
            }
        }
    }

    private static void transplant(Card full, Card into) {
        try {
            carryLazyTraits(into, full);
            for (Field f : CARD_FIELDS) {
                f.set(into, f.get(full));
            }
            // what the full card's parts say of their card now says the placeholder object
            repoint(into, full, into);
            // the view is the full card's: give it the zone and tapped state the placeholder had
            Object zone = CURRENT_ZONE.get(into);
            CURRENT_ZONE.set(into, null);
            into.setZone((forge.game.zone.Zone) zone);
            boolean tapped = TAPPED.getBoolean(into);
            TAPPED.setBoolean(into, !tapped);
            into.setTapped(tapped);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Field lists per class (instance fields that may hold an object). */
    private static final Map<Class<?>, Field[]> FIELDS = new ConcurrentHashMap<>();

    /**
     * Replaces every field reference to {@code from} by {@code to} in the objects reachable from {@code root} through
     * Forge game objects and collections, stopping at games, players, zones and other cards. A reference held inside a
     * collection is counted ({@link #STRAY_REFERENCES}) and reported as a leak by the tests.
     */
    static void repoint(Object root, Object from, Object to) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Object> work = new ArrayDeque<>();
        work.add(root);
        seen.add(root);
        while (!work.isEmpty()) {
            Object o = work.poll();
            if (o instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    visit(e.getKey(), from, seen, work);
                    visit(e.getValue(), from, seen, work);
                }
                continue;
            }
            if (o instanceof Collection<?> c) {
                for (Object x : c) {
                    visit(x, from, seen, work);
                }
                continue;
            }
            if (o instanceof com.google.common.collect.Multimap<?, ?> mm) {
                for (Map.Entry<?, ?> e : mm.entries()) {
                    visit(e.getKey(), from, seen, work);
                    visit(e.getValue(), from, seen, work);
                }
                continue;
            }
            if (o instanceof com.google.common.collect.Table<?, ?, ?> t) {
                for (com.google.common.collect.Table.Cell<?, ?, ?> e : t.cellSet()) {
                    visit(e.getRowKey(), from, seen, work);
                    visit(e.getColumnKey(), from, seen, work);
                    visit(e.getValue(), from, seen, work);
                }
                continue;
            }
            if (o instanceof Object[] a) {
                for (int i = 0; i < a.length; i++) {
                    if (a[i] == from) {
                        a[i] = to;
                    } else {
                        visit(a[i], from, seen, work);
                    }
                }
                continue;
            }
            for (Field f : fields(o.getClass())) {
                try {
                    Object v = f.get(o);
                    if (v == from) {
                        f.set(o, to);
                    } else if (v != null && seen.add(v) && walk(v)) {
                        work.add(v);
                    }
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    private static void visit(Object x, Object from, Set<Object> seen, ArrayDeque<Object> work) {
        if (x == from) {
            STRAY_REFERENCES.increment();
        } else if (x != null && seen.add(x) && walk(x)) {
            work.add(x);
        }
    }

    /** Whether to look inside: Forge game objects (not games, players, zones, other cards), collections, arrays. */
    private static boolean walk(Object v) {
        if (v instanceof Game || v instanceof Player || v instanceof forge.game.zone.Zone || v instanceof Card
                || v instanceof forge.game.phase.PhaseHandler || v instanceof forge.trackable.TrackableObject) {
            return false;
        }
        if (v instanceof Map || v instanceof Collection || v instanceof com.google.common.collect.Multimap
                || v instanceof com.google.common.collect.Table || v instanceof Object[]) {
            return true;
        }
        String n = v.getClass().getName();
        return n.startsWith("forge.game.") && !v.getClass().isEnum();
    }

    private static Field[] fields(Class<?> k) {
        return FIELDS.computeIfAbsent(k, c -> {
            List<Field> out = new ArrayList<>();
            for (Class<?> x = c; x != null && x != Object.class; x = x.getSuperclass()) {
                for (Field f : x.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) {
                        try {
                            f.setAccessible(true);
                            out.add(f);
                        } catch (RuntimeException e) {
                            // a JDK class's field: not ours to walk
                        }
                    }
                }
            }
            return out.toArray(new Field[0]);
        });
    }

    /** Placeholders left (diagnostics, tests). */
    int pendingCount() {
        return pending.size();
    }
}
