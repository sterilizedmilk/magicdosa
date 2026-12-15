package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.LibraryShuffled;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which library card is which object, for {@link ForgeGameSession}: a shuffle gives every card of the library a new
 * entity ID (protocol 26; a shadow game takes the real game's IDs from its record), and a hidden card's identity is
 * traded with another's when the real game shows which card an object is (shadow game, search copies).
 */
final class LibraryIdentity {
    private final ForgeGameSession session;

    LibraryIdentity(ForgeGameSession session) {
        this.session = session;
    }

    /**
     * Shadow games with sampled hidden cards (verification 2): the object {@code id} turns out to be {@code oracle}.
     * When the shadow's card under that ID is another card, it trades places and entity IDs with a card of
     * {@code oracle} of the same owner from a hand or library slot not in {@code locked} (IDs whose identity the real
     * game shows; design: 공개되면 손패·라이브러리 사이에서 카드 정체를 교환). Returns 0 when nothing had to change, 1 after a swap,
     * -1 when no such card was there (an identity-swap failure).
     */
    public int swapIdentity(long id, String oracle, Set<Long> locked) {
        return swapIdentity(id, oracle, locked, true, false);
    }

    public int swapIdentity(long id, String oracle, Set<Long> locked, boolean sync) {
        return swapIdentity(id, oracle, locked, sync, false);
    }

    /** {@code sync} false: called while the session reports an event (its IDs are in sync already). */
    /**
     * {@code fromSideboard}: when no hand or library card fits, a card of {@code oracle} from the owner's sideboard
     * takes the place (a sampled 60 that left it out: design 공개된 카드가 샘플 구성에 없으면 구성을 다시 샘플링).
     */
    public int swapIdentity(long id, String oracle, Set<Long> locked, boolean sync, boolean fromSideboard) {
        return swapIdentity(id, oracle, locked, sync, fromSideboard, false);
    }

    /**
     * As above; {@code sameZoneOnly}: only with a card of the same zone (none found: 0, nothing changes). While an effect
     * asks a choice, Forge has listed the cards it may choose: a card brought in from another zone is not among them.
     */
    public int swapIdentity(long id, String oracle, Set<Long> locked, boolean sync, boolean fromSideboard,
                            boolean sameZoneOnly) {
        if (sync) {
            session.syncZones(); // IDs as the shadow game stands now
        }
        Card a = session.ids.cardOf(id);
        if (a == null || oracle.isEmpty() || oracle.equals(session.keys.oracleId(a))) {
            return 0;
        }
        if (a.isToken()) {
            // a token was never a hidden card: a reveal naming another card under its ID means the shadow is out of step
            // (2026-12-14 heap-2-g1 turn 17: the real Birthing Ritual surveilled into the graveyard had the ID of a Food
            // token in the shadow, and the trade put the token into the library); a swap failure, counted by the caller
            return -1;
        }
        Player owner = a.getOwner();
        Card b = null;
        // a card of the same zone first: an effect under way holds the cards it looks at (a surveil), and a card
        // brought over from another zone would be moved by it from there
        List<ZoneType> zones = a.isInZone(ZoneType.Hand) ? List.of(ZoneType.Hand, ZoneType.Library)
            : List.of(ZoneType.Library, ZoneType.Hand);
        if (sameZoneOnly) {
            if (a.getZone() == null || !(a.isInZone(ZoneType.Hand) || a.isInZone(ZoneType.Library))) {
                return 0;
            }
            zones = List.of(a.getZone().getZoneType());
        }
        for (ZoneType z : zones) {
            for (Card c : owner.getCardsIn(z)) {
                if (c != a && oracle.equals(session.keys.oracleId(c)) && !locked.contains(session.ids.idOf(c)) && !session.knowledge.knownToAgents(c)) {
                    b = c;
                    break;
                }
            }
            if (b != null) {
                break;
            }
        }
        if (b == null && sameZoneOnly) {
            return 0;
        }
        if (b == null && fromSideboard) {
            for (Card c : owner.getCardsIn(ZoneType.Sideboard)) {
                if (oracle.equals(session.keys.oracleId(c))) {
                    return fromSideboard(a, c) ? 2 : -1;
                }
            }
        }
        if (b == null || !listed(a) || !listed(b)) {
            return -1;
        }
        swapCards(a, b);
        return 1;
    }

    /** Sideboard card {@code c} takes the place and ID of hand or library card {@code a}; false in the middle of a move. */
    private boolean fromSideboard(Card a, Card c) {
        if (!listed(a) || !listed(c)) {
            return false; // a card in the middle of a move (see listed)
        }
        forge.game.zone.Zone za = a.getZone();
        forge.game.zone.Zone sb = c.getZone();
        session.ids.replace(a, c);
        session.facts.replaced(a, c); // what seats knew of the place goes with the card now there
        List<Card> ca = new ArrayList<>(za.getCards());
        ca.set(ca.indexOf(a), c);
        List<Card> cs = new ArrayList<>(sb.getCards());
        cs.set(cs.indexOf(c), a);
        session.asOneChange(() -> {
            za.setCards(ca);
            sb.setCards(cs);
        });
        swapRemembered(a, c);
        return true;
    }

    /**
     * A sampled 60 that holds a copy too many: hidden card {@code id} goes to its owner's sideboard, and a sideboard
     * card of another name takes its place and ID. False when the sideboard has none.
     */
    public boolean outOfSixty(long id) {
        session.syncZones();
        Card a = session.ids.cardOf(id);
        if (a == null || a.isToken() || !(a.isInZone(ZoneType.Library) || a.isInZone(ZoneType.Hand))) {
            return false;
        }
        String oracle = session.keys.oracleId(a);
        for (Card c : a.getOwner().getCardsIn(ZoneType.Sideboard)) {
            String other = session.keys.oracleId(c);
            if (other != null && !other.isEmpty() && !other.equals(oracle)) {
                return fromSideboard(a, c);
            }
        }
        return false;
    }

    /**
     * Shadow games with sampled hidden cards (verification 2): the real game is about to look at {@code looked} (IDs of
     * library cards, its reveals of an effect not yet resolved here: a dig's top cards). Where the shadow holds such a
     * card below one it was not shown, among places no seat can tell apart ({@link GameFacts#placeKey}: a bottom group
     * put there in an order no seat saw), the two trade places, each with its entity ID and
     * identity: one change of the sampled order, which the effect then finds as the real game did (final four-deck test
     * 12-14 cover3 c3-9-1-g1 seat 1 turn 45: a dig of five reached a bottom group of three in a random order; the real
     * fifth card was 1295, the shadow's 1277, and the groups the dig made then held the other IDs). Returns the number
     * of cards that moved.
     */
    public int lookedAtFirst(Set<Long> looked) {
        if (looked.isEmpty()) {
            return 0;
        }
        session.syncZones();
        Set<Card> cards = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (long id : looked) {
            Card c = session.ids.cardOf(id);
            if (c != null && c.isInZone(ZoneType.Library)) {
                cards.add(c);
            }
        }
        int moved = 0;
        for (Player p : session.game.getRegisteredPlayers()) {
            forge.game.zone.Zone lib = p.getZone(ZoneType.Library);
            List<Card> order = new ArrayList<>(lib.getCards()); // top first
            if (order.stream().noneMatch(cards::contains)) {
                continue;
            }
            // the places of each class, top first, and the class's cards in looked-at-first order
            Map<Object, List<Integer>> places = new java.util.LinkedHashMap<>();
            for (int i = 0; i < order.size(); i++) {
                Object key = session.facts.placeKey(order.get(i));
                // only a bottom group's random order is the shadow's own sample: a card of unknown place has the real
                // game's ID there already (the record names the IDs a shuffle gives and the cards a draw takes)
                if (key != null && !((Map<?, ?>) key).isEmpty()) {
                    places.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
                }
            }
            List<Card> next = new ArrayList<>(order);
            for (List<Integer> at : places.values()) {
                List<Card> members = new ArrayList<>();
                at.forEach(i -> members.add(order.get(i)));
                List<Card> firstLooked = new ArrayList<>(members.stream().filter(cards::contains).toList());
                if (firstLooked.isEmpty() || firstLooked.size() == members.size()) {
                    continue;
                }
                members.stream().filter(c -> !cards.contains(c)).forEach(firstLooked::add);
                for (int j = 0; j < at.size(); j++) {
                    if (next.get(at.get(j)) != firstLooked.get(j)) {
                        moved++;
                    }
                    next.set(at.get(j), firstLooked.get(j));
                }
            }
            if (!next.equals(order)) {
                // the cards keep their IDs and what the seats knew of them: only the sampled order changes
                session.asOneChange(() -> lib.setCards(next));
            }
        }
        return moved;
    }

    /**
     * {@code a} and {@code b} (hand or library cards, each listed in its zone) trade places and entity IDs: each place keeps
     * its ID and what each seat knew of it, so the session sees no move. Used by {@link #swapIdentity} and by search copies
     * re-deciding an undetermined hand ({@link ForgeGameSession#swapHiddenCards}).
     */
    void swapCards(Card a, Card b) {
        forge.game.zone.Zone za = a.getZone();
        forge.game.zone.Zone zb = b.getZone();
        // IDs first (with the zones they go to): Zone.setCards fires a zone event, and the session's sync must then
        // find every card where its ID says it is
        session.ids.swap(a, b);
        session.facts.swapped(a, b); // what seats knew of each place goes with the card now there
        if (za == zb) {
            List<Card> cs = new ArrayList<>(za.getCards());
            int ia = cs.indexOf(a);
            int ib = cs.indexOf(b);
            cs.set(ia, b);
            cs.set(ib, a);
            za.setCards(cs);
        } else {
            List<Card> ca = new ArrayList<>(za.getCards());
            List<Card> cb = new ArrayList<>(zb.getCards());
            int ia = ca.indexOf(a);
            int ib = cb.indexOf(b);
            ca.set(ia, b);
            cb.set(ib, a);
            // one change: the session handles the zone events once both lists are rewritten (asOneChange)
            session.asOneChange(() -> {
                za.setCards(ca);
                zb.setCards(cb);
            });
        }
        swapRemembered(a, b);
    }

    /**
     * After an identity swap, what remembered one of the two objects remembers the other: the remembered object is the
     * game object under the entity ID, which the swap gave to the other card. Expressive Iteration's "you may play the
     * exiled card" effect remembers the card it exiled; when the real game then showed that card (a Mishra's Bauble)
     * and the shadow's sampled card there traded places with a Bauble from the library, the effect still remembered
     * the sampled card, now in the library, and the recorded cast from exile was not among the seat's abilities
     * (sgen1-101-g3 turn 8, 2026-12-03: the shadow went on to combat without it and its replay of the attack was refused).
     */
    private void swapRemembered(Card a, Card b) {
        swapCardLinks(a, b);
        boolean moved = false;
        for (Card c : session.game.getCardsInGame()) {
            boolean ra = c.isRemembered(a);
            boolean rb = c.isRemembered(b);
            if (ra == rb) {
                continue;
            }
            Card was = ra ? a : b;
            Card now = ra ? b : a;
            c.removeRemembered(was);
            c.addRemembered(now);
            moved = true;
        }
        if (moved) {
            // a static ability over the remembered cards (Expressive Iteration's MayPlay) applied itself to the card
            // that went away: Forge applies it anew only when it checks the static abilities, which nothing does before
            // the seat is asked again (nk-0-g2 turn 13, 2026-12-03: the Channeler cast from exile not found, the effect
            // remembering it, its mayPlay empty)
            session.game.getAction().checkStaticAbilities(false);
        }
    }

    /**
     * After an identity swap, the links a card keeps itself go with the game object too (audit-adapter P1, 2026-12-03:
     * a card revealed as it is exiled takes its identity in exile): what exiled it (exiledWith and the exiling card's
     * list of exiled cards, exiledBy, exiledSA: "exiled with" links, an adventure), the turn it entered its zone, foretold,
     * and plotted (set directly,
     * as GameCopier does: setPlotted(true) would fire the plot trigger again).
     */
    private static void swapCardLinks(Card a, Card b) {
        Card wa = a.getExiledWith();
        Card wb = b.getExiledWith();
        Player pa = a.getExiledBy();
        Player pb = b.getExiledBy();
        forge.game.spellability.SpellAbility sa = a.getExiledSA();
        forge.game.spellability.SpellAbility sb = b.getExiledSA();
        // the turn it entered its zone (a plotted card may be cast from exile only on a later turn: audit-adapter T1)
        int ta = a.getTurnInZone();
        a.setTurnInZone(b.getTurnInZone());
        b.setTurnInZone(ta);
        if (wa == null && wb == null && pa == null && pb == null && sa == null && sb == null
                && a.isForetold() == b.isForetold() && a.isPlotted() == b.isPlotted()) {
            return;
        }
        boolean aListed = wa != null && wa.getExiledCards().contains(a);
        boolean bListed = wb != null && wb.getExiledCards().contains(b);
        if (aListed) {
            wa.removeExiledCard(a);
        }
        if (bListed) {
            wb.removeExiledCard(b);
        }
        if (aListed) {
            wa.addExiledCard(b);
        }
        if (bListed) {
            wb.addExiledCard(a);
        }
        a.setExiledWith(wb);
        b.setExiledWith(wa);
        a.setExiledBy(pb);
        b.setExiledBy(pa);
        a.setExiledSA(sb);
        b.setExiledSA(sa);
        boolean fa = a.isForetold();
        a.setForetold(b.isForetold());
        b.setForetold(fa);
        boolean plotA = a.isPlotted();
        setPlottedField(a, b.isPlotted());
        setPlottedField(b, plotA);
    }

    private static final java.lang.reflect.Field PLOTTED;

    static {
        java.lang.reflect.Field f;
        try {
            f = Card.class.getDeclaredField("plotted");
            f.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
        PLOTTED = f;
    }

    private static void setPlottedField(Card c, boolean plotted) {
        try {
            PLOTTED.setBoolean(c, plotted);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Whether {@code c} is in its zone's card list. A card in the middle of a move has its new zone set before the zone
     * lists it (12-02, Rakdos mirror: an identity swap during Nethergoyf's move to the battlefield found index -1 and
     * threw); such a swap is an identity-swap failure, not an exception.
     */
    private static boolean listed(Card c) {
        forge.game.zone.Zone z = c.getZone();
        return z != null && z.getCards().contains(c);
    }

    /** Shuffles re-identified so far (it varies the order key from one shuffle to the next). */
    private long shuffleRound;

    private java.util.function.IntFunction<ForgeGameSession.ShufflePlan> recordedShuffle;

    public void recordedShuffle(java.util.function.IntFunction<ForgeGameSession.ShufflePlan> source) {
        recordedShuffle = source;
    }

    /**
     * Protocol 26 (pre-gen0 audit B2): a shuffled library's cards get new IDs in an order that carries no information,
     * and no stream is told which new ID a card had before (no seat can follow a card through a random shuffle; which
     * cards the library holds stays known from the moves into it). A library card Forge still lets a seat look at from
     * before the shuffle is hidden from it again ({@link #staleLook}).
     */
    void reidentifyLibrary(Player p) {
        List<Card> library = new ArrayList<>();
        p.getCardsIn(ZoneType.Library).forEach(library::add);
        if (library.isEmpty()) {
            session.stream.emitAll(false, b -> b.setLibraryShuffled(LibraryShuffled.newBuilder().setSeat(session.seat(p))));
            return;
        }
        long round = ++shuffleRound;
        Map<Card, Long> assignment = null;
        ForgeGameSession.ShufflePlan plan = recordedShuffle == null ? null : recordedShuffle.apply(session.seat(p));
        if (plan != null) {
            assignment = planned(plan, library);
            if (assignment == null) {
                session.stats.note("shuffle of seat " + session.seat(p) + ": the real re-issue does not fit this library; issued here");
            }
        }
        if (assignment == null) {
            List<Card> order = new ArrayList<>(library);
            order.sort(java.util.Comparator.comparingLong((Card c) -> session.ids.orderKey(c.getId(), round))
                .thenComparingInt(Card::getId));
            assignment = new java.util.LinkedHashMap<>();
            for (Card c : order) {
                assignment.put(c, session.ids.issue());
            }
        }
        List<EntityIds.Move> moves = session.ids.reissue(assignment);
        List<Long> newIds = new ArrayList<>();
        moves.forEach(m -> newIds.add(m.newId()));
        java.util.Collections.sort(newIds);
        for (int viewer : session.agentSeats) {
            Player v = session.player(viewer);
            Set<Integer> stale = session.knowledge.staleLook.computeIfAbsent(viewer, k -> new HashSet<>());
            for (Card c : library) {
                if (c.getView().mayPlayerLook(v.getView())) {
                    stale.add(c.getId());
                }
            }
        }
        session.stream.emitAll(false, b -> b.setLibraryShuffled(LibraryShuffled.newBuilder().setSeat(session.seat(p)).addAllIds(newIds)));
    }

    /**
     * The real game's new IDs for this library (shadow): the library's cards in the engine's creation order (Forge card
     * IDs) take the new IDs in the real creation order where it is known (verification 1: the same card gets the same
     * ID), else in ascending order. Null when the real re-issue does not fit (another number of cards).
     */
    private Map<Card, Long> planned(ForgeGameSession.ShufflePlan plan, List<Card> library) {
        LibraryShuffled real = plan.real();
        if (real.getIdsCount() != library.size()) {
            return null;
        }
        Map<Card, Long> out = new java.util.LinkedHashMap<>();
        List<Card> cards = new ArrayList<>(library);
        cards.sort(java.util.Comparator.comparingInt(Card::getId));
        List<Long> free = new ArrayList<>(real.getIdsList());
        Map<Long, Integer> rank = plan.creationRank();
        if (rank != null && !rank.isEmpty() && rank.keySet().containsAll(free)) {
            free.sort(java.util.Comparator.comparingInt(rank::get));
        }
        for (int i = 0; i < cards.size(); i++) {
            out.put(cards.get(i), free.get(i));
        }
        return out;
    }
}
