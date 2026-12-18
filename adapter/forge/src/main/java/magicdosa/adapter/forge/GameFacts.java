package magicdosa.adapter.forge;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerHandler;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.BottomGroup;
import magicdosa.protocol.v1.Designation;
import magicdosa.protocol.v1.Effect;
import magicdosa.protocol.v1.EffectDuration;
import magicdosa.protocol.v1.EffectKind;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.PoolMana;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Game state the event stream reports beyond objects and zones (2026-11-06 plan, section 3): effects with their IDs
 * (Q5), what each agent seat knows about library order (E3), and the last mana pool and designations of each player,
 * so that their changes become events. Game-thread only.
 */
final class GameFacts {
    /** Delayed triggers wait in TriggerHandler's private list; it is only read here. */
    private static final Field DELAYED_TRIGGERS;

    static {
        try {
            DELAYED_TRIGGERS = TriggerHandler.class.getDeclaredField("delayedTriggers");
            DELAYED_TRIGGERS.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final ForgeGameSession session;

    // ---- effects (Q5) ----
    private final Map<Object, Long> effectIds = new IdentityHashMap<>();
    private final Map<Long, Effect> effects = new LinkedHashMap<>();

    // ---- library order (E3): per agent seat, the library cards whose place it knows ----
    private enum Anchor { TOP, BOTTOM, GROUP }

    private record Known(Anchor anchor, int group, int groupSize) {}

    private final Map<Integer, Map<Card, Known>> library = new HashMap<>();
    private final Map<Integer, Integer> groups = new HashMap<>();
    /** Cards a seat chose the order of as they went into a library (orderMoveToZoneList). */
    private final Map<Integer, Set<Card>> orderedBySeat = new HashMap<>();

    // ---- last reported pool and designations, per seat ----
    private final Map<Integer, List<PoolMana>> pools = new HashMap<>();
    private final Map<Integer, List<Designation>> designations = new HashMap<>();

    GameFacts(ForgeGameSession session) {
        this.session = session;
    }

    // ---- effects ----

    record EffectChanges(List<Effect> created, List<Long> ended) {}

    /** Effects now: Forge's effect cards (lasting effects, shields) and registered delayed triggers. */
    EffectChanges syncEffects() {
        Game game = session.game();
        // in Forge's own order (seats, command zone, then delayed triggers as registered): effects that appear in one
        // sync (two delayed triggers registered by the same cleanup) take their IDs in an order the shadow repeats; an
        // identity map's iteration order follows identity hash codes and differs between runs
        List<Object> order = new ArrayList<>();
        Map<Object, Boolean> now = new IdentityHashMap<>();
        for (Player p : game.getRegisteredPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Command)) {
                if (c.isImmutable() && !c.isEmblem() && now.put(c, true) == null) {
                    order.add(c);
                }
            }
        }
        List<Trigger> delayed = delayedTriggers(game);
        for (Trigger t : delayed) {
            if (now.put(t, true) == null) {
                order.add(t);
            }
        }
        Map<String, Long> inherited = inheritedEffects;
        inheritedEffects = null; // the first sync only
        if (inherited != null) {
            order.sort(java.util.Comparator.comparingLong(o -> {
                String k = effectKey(o, delayed);
                return k == null ? Long.MAX_VALUE : inherited.getOrDefault(k, Long.MAX_VALUE);
            }));
        }
        List<Effect> created = new ArrayList<>();
        for (Object o : order) {
            if (!effectIds.containsKey(o)) {
                long id = session.ids().issue();
                effectIds.put(o, id);
                Effect e = describe(o, id);
                effects.put(id, e);
                created.add(e);
            }
        }
        List<Long> ended = new ArrayList<>();
        for (Map.Entry<Object, Long> e : new ArrayList<>(effectIds.entrySet())) {
            if (!now.containsKey(e.getKey())) {
                effectIds.remove(e.getKey());
                effects.remove(e.getValue());
                ended.add(e.getValue());
            }
        }
        created.sort(java.util.Comparator.comparingLong(Effect::getId));
        ended.sort(Long::compare);
        return new EffectChanges(created, ended);
    }

    /**
     * Search copy (copy fidelity 2026-12-02): the source IDs {@code from} gave effects whose source has left its zone
     * since (an instant's effect, its card now in the graveyard), by the copy's effect card: the copy names that source
     * as an ID no object has, as {@code from} does, not as the card's object of now.
     */
    private final Map<Card, Long> inheritedSources = new IdentityHashMap<>();

    /**
     * Search copy (2026-12-19, found by the snapshot prototype): the copier does not carry an effect card's creating
     * ability (Forge {@code Card.effectSourceAbility}; the rules run on without it), so a copy would describe an effect
     * made in the game it was copied from without its ability and with an end-of-turn duration. Such a card keeps the
     * ability and duration {@code from} described it with.
     */
    private final Map<Card, Effect> inheritedDescriptions = new IdentityHashMap<>();

    void inheritSources(GameFacts from, forge.game.Game game, java.util.function.LongUnaryOperator gone) {
        Map<Integer, Card> mine = new HashMap<>();
        for (Card c : game.getCardsIn(forge.game.zone.ZoneType.Command)) {
            mine.put(c.getId(), c);
        }
        from.effectIds.forEach((o, id) -> {
            Effect e = from.effects.get(id);
            if (o instanceof Card c && e != null && e.getSourceId() != 0 && from.session.ids().cardOf(e.getSourceId()) == null) {
                Card m = mine.get(c.getId());
                if (m != null) {
                    inheritedSources.put(m, gone.applyAsLong(e.getSourceId()));
                }
            }
            if (o instanceof Card c && e != null) {
                Card m = mine.get(c.getId());
                if (m != null && m.getEffectSourceAbility() == null) {
                    inheritedDescriptions.put(m, e);
                }
            }
        });
    }

    /**
     * Search snapshots (prototype, 2026-12-18): the IDs {@code from}'s effects have, by a key a copy keeps (an effect
     * card's Forge card number, a delayed trigger's place in Forge's list); the first sync issues the copy's effect IDs in
     * that order (else effect cards first, then delayed triggers, while from issued them as they appeared).
     */
    private Map<String, Long> inheritedEffects;

    void inheritEffectOrder(GameFacts from) {
        List<Trigger> delayed = delayedTriggers(from.session.game());
        Map<String, Long> m = new HashMap<>();
        from.effectIds.forEach((o, id) -> {
            String k = effectKey(o, delayed);
            if (k != null) {
                m.put(k, id);
            }
        });
        inheritedEffects = m;
    }

    private static String effectKey(Object o, List<Trigger> delayed) {
        if (o instanceof Card c) {
            return "c" + c.getId();
        }
        for (int i = 0; i < delayed.size(); i++) {
            if (delayed.get(i) == o) {
                return "t" + i;
            }
        }
        return null;
    }

    /** Shadow game: an effect object the rebuild made is the real game's effect {@code e}. */
    void adoptEffect(Object o, Effect e) {
        effectIds.put(o, e.getId());
        effects.put(e.getId(), e);
    }

    Collection<Effect> effects() {
        return effects.values();
    }

    /** ID of the delayed trigger a triggered ability came from (AbilityTriggered.effect_id), 0 if none. */
    long effectIdOf(Trigger t) {
        return t == null ? 0 : effectIds.getOrDefault(t, 0L);
    }

    @SuppressWarnings("unchecked")
    private static List<Trigger> delayedTriggers(Game game) {
        try {
            return new ArrayList<>((List<Trigger>) DELAYED_TRIGGERS.get(game.getTriggerHandler()));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private Effect describe(Object o, long id) {
        Effect.Builder b = Effect.newBuilder().setId(id);
        if (o instanceof Trigger t) {
            Card host = t.getHostCard();
            b.setKind(EffectKind.EFFECT_KIND_DELAYED_TRIGGER).setDuration(EffectDuration.EFFECT_DURATION_UNTIL_USED)
                .setSourceId(session.ids().idOf(host)).setDescription(ForgeGameSession.withoutCardNumbers(t.toString()));
            if (host != null && host.getController() != null) {
                b.setControllerSeat(session.seat(host.getController()));
            }
            AbilityKey key = session.keys().abilityKey(t);
            if (key != null) {
                b.setAbility(key);
            }
            for (Object r : t.getTriggerRemembered()) {
                if (r instanceof GameEntity g) {
                    b.addAffected(session.ref(g)); // what it will act on (the rebound card, a player to draw)
                }
            }
            return b.build();
        }
        Card eff = (Card) o;
        SpellAbility creator = eff.getEffectSourceAbility();
        Effect told = creator == null ? inheritedDescriptions.get(eff) : null;
        b.setKind(eff.getReplacementEffects().isEmpty() ? EffectKind.EFFECT_KIND_CONTINUOUS : EffectKind.EFFECT_KIND_SHIELD)
            .setDuration(told != null ? told.getDuration() : duration(creator == null ? null : creator.getParam("Duration")))
            .setSourceId(inheritedSources.containsKey(eff) ? inheritedSources.get(eff) : session.ids().idOf(eff.getEffectSource()))
            .setControllerSeat(session.seat(eff.getController()))
            .setDescription(ForgeGameSession.withoutCardNumbers(eff.getName()));
        if (creator != null) {
            AbilityKey key = session.keys().abilityKeyIfNamed(creator.getRootAbility());
            if (key == null && creator.hasParam("Adventure")) {
                // the adventure rule's own exile-and-may-cast effect: its root is the rule's exile ability, which has no
                // text, so the permission it grants names it (Q17 rule key; "ability of Petty Theft" unmapped before)
                key = CardKeys.ruleKey("adventure");
            }
            if (key == null) {
                // protocol 25: an effect is never anonymous; a creator without a description is named by its root
                // ability's key all the same
                try {
                    key = session.keys().abilityKey(creator.getRootAbility());
                } catch (RuntimeException e) {
                    key = null;
                }
            }
            if (key != null) {
                b.setAbility(key);
            }
        }
        if (told != null && told.hasAbility()) {
            b.setAbility(told.getAbility());
        }
        if (!b.hasAbility() && eff.getEffectSource() != null && eff.getEffectSource().getFirstSpellAbility() != null) {
            // no creator recorded (Lava Coil's replace-dying effect): the source card's spell names it
            try {
                AbilityKey key = session.keys().abilityKey(eff.getEffectSource().getFirstSpellAbility());
                if (key != null) {
                    b.setAbility(key);
                }
            } catch (RuntimeException e) {
                // left without a key
            }
        }
        for (Object r : eff.getRemembered()) {
            if (r instanceof GameEntity g) {
                b.addAffected(session.ref(g));
            }
        }
        if (b.getAffectedCount() == 0) {
            affectedFallback(eff, creator, b);
        }
        return b.build();
    }

    /**
     * protocol 25: what an effect acts on when it remembers nothing: the creator's targets, else the players its static
     * and replacement abilities name ({@code Caster}, {@code Activator}, {@code ValidPlayer}, {@code Affected}: "You"
     * is its controller, "Opponent" each opponent). An effect on every object (Fog) stays without affected.
     */
    private void affectedFallback(Card eff, SpellAbility creator, Effect.Builder b) {
        java.util.LinkedHashSet<GameEntity> out = new java.util.LinkedHashSet<>();
        for (SpellAbility s = creator; s != null; s = s.getSubAbility()) {
            if (s.getTargets() != null) {
                for (GameEntity t : s.getTargets().getTargetEntities()) {
                    out.add(t);
                }
            }
        }
        if (out.isEmpty()) {
            List<forge.game.CardTraitBase> traits = new ArrayList<>(eff.getStaticAbilities());
            traits.addAll(eff.getReplacementEffects());
            Player me = eff.getController();
            for (forge.game.CardTraitBase t : traits) {
                for (String param : List.of("Caster", "Activator", "ValidPlayer", "Affected")) {
                    String v = t.getParamOrDefault(param, "");
                    if (v.equals("You") || v.startsWith("You.") || v.equals("Player.You")) {
                        out.add(me);
                    } else if (v.equals("Opponent") || v.startsWith("Opponent") || v.equals("Player.Opponent")) {
                        out.addAll(me.getOpponents());
                    }
                }
            }
        }
        for (GameEntity g : out) {
            b.addAffected(session.ref(g));
        }
    }

    private static EffectDuration duration(String forge) {
        if (forge == null) {
            return EffectDuration.EFFECT_DURATION_UNTIL_END_OF_TURN;
        }
        return switch (forge) {
            case "UntilYourNextTurn", "UntilNextTurn" -> EffectDuration.EFFECT_DURATION_UNTIL_YOUR_NEXT_TURN;
            case "UntilTheEndOfYourNextTurn", "UntilEndOfYourNextTurn" -> EffectDuration.EFFECT_DURATION_UNTIL_END_OF_YOUR_NEXT_TURN;
            case "Permanent" -> EffectDuration.EFFECT_DURATION_INDEFINITE;
            case "UntilHostLeavesPlay", "UntilLoseControlOfHost", "UntilHostLeavesPlayOrEOT", "UntilUntaps",
                 "AsLongAs", "UntilHostLeavesPlayOrEndOfTurn" -> EffectDuration.EFFECT_DURATION_WHILE_CONDITION;
            default -> forge.startsWith("AsLongAs") || forge.startsWith("UntilHost")
                ? EffectDuration.EFFECT_DURATION_WHILE_CONDITION : EffectDuration.EFFECT_DURATION_INDEFINITE;
        };
    }

    // ---- library order (E3) ----

    private Map<Card, Known> known(int seat) {
        return library.computeIfAbsent(seat, k -> new IdentityHashMap<>());
    }

    /**
     * Shadow identity swap ({@link LibraryIdentity}): {@code a} and {@code b} traded entity IDs and places, so what each
     * seat knew of the place goes with the object now there. Kept on the objects, two cards of one name traded where
     * they are known (2026-12-08 Yawgmoth mirror: Endurance put a Chord of Calling under a dig's bottom group, a swap
     * with the group's Chord of Calling left the group's anchor on the bottom card and the other way round, and the
     * rebuilt turn starts never matched again).
     */
    void swapped(Card a, Card b) {
        for (Map<Card, Known> m : library.values()) {
            Known ka = m.remove(a);
            Known kb = m.remove(b);
            if (kb != null) {
                m.put(a, kb);
            }
            if (ka != null) {
                m.put(b, ka);
            }
        }
        for (Set<Card> s : orderedBySeat.values()) {
            boolean oa = s.remove(a);
            boolean ob = s.remove(b);
            if (ob) {
                s.add(a);
            }
            if (oa) {
                s.add(b);
            }
        }
    }

    /** Shadow identity swap from the sideboard: {@code b} took {@code a}'s entity ID and place. */
    void replaced(Card a, Card b) {
        for (Map<Card, Known> m : library.values()) {
            Known ka = m.remove(a);
            if (ka != null) {
                m.put(b, ka);
            }
        }
        for (Set<Card> s : orderedBySeat.values()) {
            if (s.remove(a)) {
                s.add(b);
            }
        }
    }

    /** The seat put {@code top} back on top and {@code bottom} on the bottom, in those orders (scry, surveil). */
    void arranged(int seat, List<Card> top, List<Card> bottom) {
        top.forEach(c -> known(seat).put(c, new Known(Anchor.TOP, 0, 0)));
        bottom.forEach(c -> known(seat).put(c, new Known(Anchor.BOTTOM, 0, 0)));
        // Forge moves them inside the library afterwards (movedWithinLibrary): in the order the seat chose
        orderedBy(seat, top);
        orderedBy(seat, bottom);
    }

    /**
     * The seat looked at {@code shown} where they are, without a choice (Mishra's Bauble's PeekAndReveal, a reveal of
     * the top of a library): a library card shown together with every card above it is known from the top. Its place is
     * counted from the real library at each observation ({@link #position}), and the knowledge ends as other E3
     * knowledge does: a shuffle, a zone move, or an unseen card put above it.
     */
    void lookedAt(int seat, Collection<Card> shown) {
        Set<Card> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        seen.addAll(shown);
        for (Card c : shown) {
            if (c.getZone() == null || !c.getZone().is(ZoneType.Library)) {
                continue;
            }
            List<Card> lib = libraryOf(c);
            int idx = lib.indexOf(c);
            if (idx >= 0 && seen.containsAll(lib.subList(0, idx))) {
                known(seat).put(c, new Known(Anchor.TOP, 0, 0));
            }
        }
    }

    /** The seat chose the order in which these cards go into a library. */
    void orderedBy(int seat, Collection<Card> cards) {
        orderedBySeat.computeIfAbsent(seat, k -> java.util.Collections.newSetFromMap(new IdentityHashMap<>())).addAll(cards);
    }

    /**
     * Cards that just went into a library ({@code all}, found together) of which {@code seat} saw {@code cards}
     * before: it knows where those are, from the end they were put at. Several put on the bottom together in an order
     * it did not choose are a group, the unseen ones counted: where a seen one landed among them is the outcome of an
     * order the seat did not see (a random order, or another player's choice).
     */
    void movedIntoLibrary(int seat, List<Card> cards, List<Card> all) {
        Set<Card> ordered = orderedBySeat.getOrDefault(seat, Set.of());
        List<Card> bottomAll = new ArrayList<>();
        for (Card c : all) {
            List<Card> lib = libraryOf(c);
            int idx = lib.indexOf(c);
            if (idx >= 0 && idx >= (lib.size() + 1) / 2) {
                bottomAll.add(c);
            }
        }
        boolean bottomExact = bottomAll.size() <= 1 || ordered.containsAll(bottomAll);
        List<Card> bottomUnordered = new ArrayList<>();
        for (Card c : cards) {
            List<Card> lib = libraryOf(c);
            int idx = lib.indexOf(c);
            if (idx < 0) {
                continue;
            }
            boolean top = idx < (lib.size() + 1) / 2;
            if (top || bottomExact) {
                known(seat).put(c, new Known(top ? Anchor.TOP : Anchor.BOTTOM, 0, 0));
            } else {
                bottomUnordered.add(c);
            }
        }
        if (!bottomUnordered.isEmpty()) {
            int g = groups.merge(seat, 1, Integer::sum);
            bottomUnordered.forEach(c -> known(seat).put(c, new Known(Anchor.GROUP, g, bottomAll.size())));
        }
        if (orderedBySeat.containsKey(seat)) {
            orderedBySeat.get(seat).removeAll(cards);
        }
    }

    /**
     * Cards moved inside their library together: {@code topAll} to the top and {@code bottomAll} to the bottom (in the
     * order moved), of which the seat saw {@code seen}, and {@code lost} somewhere the seat does not know. Several
     * moved to one end in an order the seat did not choose, the unseen ones counted (a dig's rest put on the bottom in
     * a random order): on the bottom a group, on top unknown. Before, only the seen ones were counted, so a seen card
     * moved with an unseen one got an exact place from the random order's outcome, which the shadow cannot repeat.
     */
    void movedWithinLibrary(int seat, List<Card> topAll, List<Card> bottomAll, Set<Card> seen, List<Card> lost) {
        Set<Card> ordered = orderedBySeat.getOrDefault(seat, Set.of());
        lost.forEach(c -> known(seat).remove(c));
        List<Card> top = topAll.stream().filter(seen::contains).toList();
        List<Card> bottom = bottomAll.stream().filter(seen::contains).toList();
        topAll.stream().filter(c -> !seen.contains(c)).forEach(c -> known(seat).remove(c));
        bottomAll.stream().filter(c -> !seen.contains(c)).forEach(c -> known(seat).remove(c));
        if (topAll.size() == 1 || ordered.containsAll(topAll)) {
            top.forEach(c -> known(seat).put(c, new Known(Anchor.TOP, 0, 0)));
        } else {
            top.forEach(c -> known(seat).remove(c));
        }
        if (bottomAll.size() == 1 || ordered.containsAll(bottomAll)) {
            bottom.forEach(c -> known(seat).put(c, new Known(Anchor.BOTTOM, 0, 0)));
        } else if (!bottom.isEmpty()) {
            int g = groups.merge(seat, 1, Integer::sum);
            bottom.forEach(c -> known(seat).put(c, new Known(Anchor.GROUP, g, bottomAll.size())));
        }
        if (orderedBySeat.containsKey(seat)) {
            orderedBySeat.get(seat).removeAll(topAll);
            orderedBySeat.get(seat).removeAll(bottomAll);
        }
    }

    /** A library was shuffled: nobody knows its order any more. */
    void shuffled(Player owner) {
        for (Map<Card, Known> k : library.values()) {
            k.keySet().removeIf(c -> c.getOwner() == owner);
        }
    }

    /** Drops cards that left their library. */
    void prune() {
        for (Map<Card, Known> k : library.values()) {
            k.keySet().removeIf(c -> c.getZone() == null || !c.getZone().is(ZoneType.Library));
        }
    }

    private static List<Card> libraryOf(Card c) {
        List<Card> out = new ArrayList<>();
        if (c.getZone() != null) {
            c.getZone().getCards().forEach(out::add);
        }
        return out;
    }

    /**
     * Shadow game (verification 2): what the seats know of where library card {@code c} is, as a key. Cards of one
     * library with equal keys are places no seat can tell apart: each seat knows neither, or both only as members of
     * one bottom group put there in an order it did not see. Null when a seat knows an exact place or chose the order.
     */
    Object placeKey(Card c) {
        for (Set<Card> s : orderedBySeat.values()) {
            if (s.contains(c)) {
                return null;
            }
        }
        Map<Integer, Integer> key = new java.util.TreeMap<>();
        for (Map.Entry<Integer, Map<Card, Known>> e : library.entrySet()) {
            Known k = e.getValue().get(c);
            if (k == null) {
                continue;
            }
            if (k.anchor() != Anchor.GROUP) {
                return null;
            }
            key.put(e.getKey(), k.group());
        }
        return key;
    }

    /** Where {@code seat} knows {@code c} is in its library, or null. */
    LibraryPosition position(int seat, Card c) {
        Known k = library.getOrDefault(seat, Map.of()).get(c);
        if (k == null || c.getZone() == null || !c.getZone().is(ZoneType.Library)) {
            return null;
        }
        List<Card> lib = libraryOf(c);
        int idx = lib.indexOf(c);
        // a place counted from the top (bottom) holds while the seat knows every card above (below) it: Forge's Dig
        // puts the cards it does not take on the bottom in a random order inside the library, without a move the
        // session sees, and a card known on top before is then somewhere the seat does not know
        if (k.anchor() == Anchor.TOP && !knowsAll(seat, lib.subList(0, idx))
                || k.anchor() == Anchor.BOTTOM && !knowsAll(seat, lib.subList(idx + 1, lib.size()))) {
            return null;
        }
        return switch (k.anchor()) {
            case TOP -> LibraryPosition.newBuilder().setFromTop(idx).build();
            case BOTTOM -> LibraryPosition.newBuilder().setFromBottom(lib.size() - 1 - idx).build();
            case GROUP -> LibraryPosition.newBuilder().setBottomGroup(BottomGroup.newBuilder().setGroup(k.group())
                .setSize(k.groupSize())).build();
        };
    }

    /** Whether {@code seat} knows each of {@code cards} (where it is, or sees it). */
    private boolean knowsAll(int seat, List<Card> cards) {
        Player p = session.player(seat);
        for (Card x : cards) {
            if (!knows(seat, x) && !session.visible(x, p)) {
                return false;
            }
        }
        return true;
    }

    boolean knows(int seat, Card c) {
        return library.getOrDefault(seat, Map.of()).containsKey(c);
    }

    /**
     * Search copy ({@link ForgeGameSession#inheritKnowledge}): every seat's knowledge of library order in {@code from},
     * on this game's cards ({@code toCopy}; cards it has no counterpart for are left out).
     */
    void inherit(GameFacts from, java.util.function.Function<Card, Card> toCopy) {
        from.library.forEach((seat, cards) -> cards.forEach((c, k) -> {
            Card mine = toCopy.apply(c);
            if (mine != null) {
                known(seat).put(mine, k);
            }
        }));
        from.groups.forEach((seat, g) -> groups.merge(seat, g, Math::max));
    }

    /**
     * Shadow game rebuilt from a turn-start snapshot: what {@code seat} knew of library order, its pool and its
     * designations as the snapshot showed them.
     */
    void restore(int seat, Map<Card, LibraryPosition> knownPositions, List<PoolMana> pool, List<Designation> designs) {
        int maxGroup = 0;
        for (Map.Entry<Card, LibraryPosition> e : knownPositions.entrySet()) {
            LibraryPosition lp = e.getValue();
            Known k = switch (lp.getPositionCase()) {
                case FROM_BOTTOM -> new Known(Anchor.BOTTOM, 0, 0);
                case BOTTOM_GROUP -> new Known(Anchor.GROUP, lp.getBottomGroup().getGroup(), lp.getBottomGroup().getSize());
                default -> new Known(Anchor.TOP, 0, 0);
            };
            maxGroup = Math.max(maxGroup, k.group());
            known(seat).put(e.getKey(), k);
        }
        groups.merge(seat, maxGroup, Math::max);
        pools.put(seat, List.copyOf(pool));
        designations.put(seat, List.copyOf(designs));
    }

    // ---- pools and designations: changes since the last report ----

    /** The pool now, and what was added and what left it since the last call. */
    record PoolChange(List<PoolMana> added, List<PoolMana> removed) {}

    PoolChange pool(int seat, List<PoolMana> now) {
        List<PoolMana> before = pools.getOrDefault(seat, List.of());
        List<PoolMana> added = new ArrayList<>(now);
        List<PoolMana> removed = new ArrayList<>();
        for (PoolMana m : before) {
            if (!added.remove(m)) {
                removed.add(m);
            }
        }
        pools.put(seat, List.copyOf(now));
        return new PoolChange(added, removed);
    }

    /** True when the designations differ from the last ones reported for the seat. */
    boolean designationsChanged(int seat, List<Designation> now) {
        List<Designation> before = designations.put(seat, List.copyOf(now));
        return !now.equals(before == null ? List.of() : before);
    }
}
