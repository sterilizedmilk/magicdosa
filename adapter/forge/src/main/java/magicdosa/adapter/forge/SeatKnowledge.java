package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.event.GameEvent;
import forge.game.event.GameEventScry;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventSurveil;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What each seat has seen and knows of the game's objects, for {@link ForgeGameSession}: the objects a seat has seen,
 * the cards shown for a choice under way, library looks a shuffle made stale, the opponents' cards seen in this game
 * and in earlier ones, each object's entry and control turns, the mulligans taken and the library tops an owner
 * looked at. Search copies take this over from the session they were copied from ({@link
 * ForgeGameSession#inheritKnowledge}).
 */
final class SeatKnowledge {
    private final ForgeGameSession session;

    SeatKnowledge(ForgeGameSession session) {
        this.session = session;
    }

    /** Who has seen each object, by entity ID (Q10: an object seen by a new seat is reported to every stream). */
    final Map<Long, Set<Integer>> seers = new HashMap<>();
    final Map<Integer, Set<Long>> visibleIds = new HashMap<>();
    final Map<Integer, Integer> mulligans = new HashMap<>();
    /** Per agent seat: the opponents' cards (Forge card id -> oracle_id) it saw in this game. */
    final Map<Integer, Map<Integer, String>> seenOpponentCards = new HashMap<>();
    Map<Integer, Map<String, Integer>> seenInEarlierGames = Map.of();

    /** {@link #inheritKnowledge}: the objects each seat has seen, by the copy's card, until the first ID sync. */
    Map<Integer, Map<Card, ZoneType>> pendingSeen;
    /**
     * {@link #inheritKnowledge}: each object's entry turn and step and its control turn as {@code from} saw them (protocol
     * 25: the copy's first sync would date every object to the root's turn), by the copy's card: {zone, int[] entered,
     * long[] controlSince}, until the first ID sync.
     */
    final Map<Card, Object[]> pendingTurns = new java.util.IdentityHashMap<>();

    /**
     * Search (2026-11-29 audit B1): whether {@code seat} knows the identity of {@code c} at this moment, as this session's
     * observations judge it: seen now ({@link #visible}, which also drops a look made stale by a shuffle) or known
     * without seeing it ({@link #identityKnown}).
     */
    public boolean knowsNow(int seat, Card c) {
        return visible(c, session.player(seat)) || identityKnown(seat, c);
    }

    /**
     * Search (2026-11-29 audit B1): whether {@code seat} knows the identity of {@code c} without seeing it now: a card in
     * a hand it has seen as this object, a library card whose place it knows or that it is shown for the choice under
     * way. Forge's own view does not tell these (the observation does).
     */
    public boolean identityKnown(int seat, Card c) {
        ZoneType z = c.getZone() == null ? null : c.getZone().getZoneType();
        return z == ZoneType.Library && (session.facts.knows(seat, c) || shownForChoice(seat, c))
            || z == ZoneType.Hand && seen(seat, session.ids.idOf(c));
    }

    int mulligans(int seat) {
        return mulligans.getOrDefault(seat, 0);
    }

    /** Per agent seat, the opponents' cards it saw in earlier games of the match (observation, match context). */
    public void seenInEarlierGames(Map<Integer, Map<String, Integer>> seen) {
        seenInEarlierGames = seen;
    }

    public Map<String, Integer> seenInEarlierGames(int viewer) {
        return seenInEarlierGames.getOrDefault(viewer, Map.of());
    }

    /** The opponents' cards the seat saw in this game, by oracle_id. */
    public Map<String, Integer> seenOpponentCards(int viewer) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        seenOpponentCards.getOrDefault(viewer, Map.of()).values().forEach(o -> out.merge(o, 1, Integer::sum));
        return out;
    }

    void saw(int viewer, Card c) {
        if (c.getOwner() != session.player(viewer) && !c.isToken()) {
            seenOpponentCards.computeIfAbsent(viewer, k -> new HashMap<>()).put(c.getId(), session.keys.oracleId(c));
        }
    }

    void tookMulligan(Player p) {
        mulligans.merge(session.seat(p), 1, Integer::sum);
    }

    /** Shadow games: the agent seats have seen the object {@code id} (the real game showed it to them). */
    public void markSeen(long id) {
        for (int s : session.agentSeats) {
            visibleIds.get(s).add(id);
        }
    }

    /** Whether an agent seat sees the card or has seen it as this object (its identity is not a sample). */
    boolean knownToAgents(Card c) {
        for (int s : session.agentSeats) {
            // the agent's own hand; a shadow's own "seen" is no guide here (it saw sampled identities: what the real
            // game showed is in {@code locked})
            if (c.isInZone(ZoneType.Hand) && visible(c, session.player(s))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Cards a seat is shown for the choice it is being asked now (a library search, a look at the top cards, a scry or
     * surveil, an order of cards moving out of a library): known to that seat, with their identity, while the choice is
     * open (2026-11-28), whatever Forge's view says. Only that seat's observation names them; the stream already told
     * it what they are ({@link #showTo}).
     */
    private final Map<Integer, Set<Card>> shownForChoice = new HashMap<>();

    /** Runs {@code choice} with {@code cards} shown to {@code p} (see {@link #shownForChoice}); nested choices add up. */
    <R> R whileShown(Player p, Collection<? extends Card> cards, java.util.function.Supplier<R> choice) {
        Set<Card> shown = shownForChoice.computeIfAbsent(session.seat(p), k -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
        Set<Card> before = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        before.addAll(shown);
        shown.addAll(cards);
        try {
            return choice.get();
        } finally {
            shown.retainAll(before);
        }
    }

    /** Whether {@code viewer} is being shown {@code c} for the choice it is asked now. */
    boolean shownForChoice(int viewer, Card c) {
        Set<Card> s = shownForChoice.get(viewer);
        return s != null && s.contains(c);
    }

    /** Whether the viewer has seen the object that has entity ID {@code id} now (same object: rule 400.7). */
    boolean seen(int viewer, long id) {
        Set<Long> s = visibleIds.get(viewer);
        return s != null && id != 0 && s.contains(id);
    }

    boolean visible(Card c, Player viewer) {
        // Forge's views lag while its tracker is frozen (state-based actions freeze it): a card that has moved into a
        // hidden zone since (a shadow's identity swap inside them takes a graveyard card's object into a library) would
        // still be judged by the public zone it left, and its identity taken as seen
        ZoneType now = c.getZone() == null ? null : c.getZone().getZoneType();
        if (staleLook(c, viewer, now)) {
            return false;
        }
        if (now != c.getView().getZone() && (now == ZoneType.Library || now == ZoneType.Hand)) {
            return now == ZoneType.Hand && c.getController() == viewer || c.getView().mayPlayerLook(viewer.getView());
        }
        return c.getView().canBeShownTo(viewer.getView());
    }

    /**
     * Per agent seat, the Forge card IDs of library cards Forge let that seat look at before a shuffle and still does
     * (it keeps a card it showed visible until the card changes zone): the seat does not know any more which of the
     * library's new IDs that card is, so it is hidden from it until Forge's permission lapses or the card leaves the
     * library (protocol 26).
     */
    final Map<Integer, Set<Integer>> staleLook = new HashMap<>();

    /** Whether {@code c} is a library card whose look permission from before a shuffle is stale for {@code viewer}. */
    boolean staleLook(Card c, Player viewer, ZoneType now) {
        Set<Integer> stale = staleLook.get(session.seat(viewer));
        if (stale == null || !stale.contains(c.getId())) {
            return false;
        }
        if (now != ZoneType.Library || !c.getView().mayPlayerLook(viewer.getView())) {
            stale.remove(c.getId()); // the card moved, or Forge's permission lapsed: a later look counts again
            return false;
        }
        return !shownForChoice(session.seat(viewer), c); // a choice asked now shows it again
    }

    /** Issues IDs for zone changes since the last call and streams them, with reveals (design: 사건 ② ③). */
    /**
     * protocol 25: the turn and step each object entered its zone in, by entity ID, as this session saw the move (the
     * shadow sees the same moves; a shadow rebuilt at a turn start takes them from the snapshot's observation).
     */
    final Map<Long, int[]> entered = new HashMap<>(); // id -> {turn, step}
    /** protocol 25: each battlefield object's controller as last seen, and the turn that control began. */
    final Map<Long, long[]> controlSince = new HashMap<>(); // id -> {controller seat, turn}

    Integer enteredTurn(long id) {
        int[] e = entered.get(id);
        return e == null ? null : e[0];
    }

    magicdosa.protocol.v1.Step enteredStep(long id) {
        int[] e = entered.get(id);
        return e == null || e[1] == 0 ? null : magicdosa.protocol.v1.Step.forNumber(e[1]);
    }

    /** The turn the object's current controller took control, or null when this session does not know. */
    Integer controlledSince(long id) {
        long[] c = controlSince.get(id);
        return c == null ? null : (int) c[1];
    }

    void trackControl() {
        int turn = session.game.getPhaseHandler().getTurn();
        for (Player p : session.game.getPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                long id = session.ids.idOf(c);
                long seat = session.seat(c.getController());
                long[] was = controlSince.get(id);
                if (was == null) {
                    Integer in = enteredTurn(id);
                    controlSince.put(id, new long[] {seat, in == null ? turn : in});
                } else if (was[0] != seat) {
                    controlSince.put(id, new long[] {seat, turn});
                }
            }
        }
    }

    /**
     * Protocol 36 (encoder 11 item E8): per seat, how many cards on top of its library it has looked at (scry, surveil)
     * since the library was last shuffled, still there. Kept from public events only (the arrangement's counts, cards
     * leaving or entering the library), so a shadow game whose hidden cards are samples, which it reorders to follow the
     * real game, keeps the same count.
     */
    final Map<Integer, Integer> lookedTop = new HashMap<>();

    /**
     * A scry ({@code before}: Forge announces it before it moves the cards; the {@code toBottom} moves that follow each
     * take one off, so they are added here) or a surveil (announced after its moves: the cards put into the graveyard
     * have been taken off already) that kept {@code toTop} of the cards it looked at on top.
     */
    private void lookedAtTop(Player p, int toTop, int toBottom, int toGraveyard, boolean before) {
        if (p == null) {
            return;
        }
        int k = lookedTop.getOrDefault(session.seat(p), 0);
        int below = before ? Math.max(0, k - toTop - toBottom - toGraveyard) + toBottom : Math.max(0, k - toTop);
        lookedTop.put(session.seat(p), toTop + below);
    }

    /** E8: the events that change the count. */
    void lookedTopEvent(GameEvent event) {
        if (event instanceof GameEventScry e) {
            // Forge announces a scry before it moves the cards
            lookedAtTop(session.game.getPlayer(e.player()), e.toTop(), e.toBottom(), 0, true);
        } else if (event instanceof GameEventSurveil e) {
            // and a surveil after
            lookedAtTop(session.game.getPlayer(e.player()), e.toLibrary(), 0, e.toGraveyard(), false);
        } else if (event instanceof GameEventShuffle e) {
            Player p = session.game.getPlayer(e.player());
            if (p != null) {
                lookedTop.remove(session.seat(p));
            }
        } else if (event instanceof forge.game.event.GameEventCardChangeZone e) {
            lookedTopMove(e);
        }
    }

    /**
     * E8: a card moved out of a library (drawn, milled, exiled from the top: a search shuffles after), to the bottom of
     * its library (a scry's bottom, a look whose rest goes to the bottom), or into a library at a place inside the known
     * top (it is not one the owner looked at: the count stops there). A move to the top inside the library is a scry's
     * or surveil's kept card, already counted (Forge moves a library card to the top inside its library only for those
     * in the four decks; a search that puts a card on top shuffles first, which ends the count).
     */
    private void lookedTopMove(forge.game.event.GameEventCardChangeZone e) {
        boolean fromLib = e.from() != null && e.from().zoneType() == ZoneType.Library;
        boolean toLib = e.to() != null && e.to().zoneType() == ZoneType.Library;
        if (fromLib && !(toLib && e.from().equals(e.to()))) {
            Player owner = session.game.getPlayer(e.from().player());
            if (owner != null) {
                lookedTop.computeIfPresent(session.seat(owner), (s, k) -> Math.max(0, k - 1));
            }
        }
        if (!toLib) {
            return;
        }
        Player owner = session.game.getPlayer(e.to().player());
        Card c = session.game.findByView(e.card());
        if (owner == null || c == null || c.getZone() == null || !c.getZone().is(ZoneType.Library)) {
            return;
        }
        List<Card> lib = new ArrayList<>();
        c.getZone().getCards().forEach(lib::add);
        int idx = lib.indexOf(c);
        int k = lookedTop.getOrDefault(session.seat(owner), 0);
        if (fromLib && e.from().equals(e.to())) {
            if (idx > 0 && idx == lib.size() - 1) {
                lookedTop.put(session.seat(owner), Math.max(0, k - 1)); // to the bottom: out of the top part
            }
        } else if (idx >= 0 && idx < k) {
            lookedTop.put(session.seat(owner), idx);
        }
    }

    /** Protocol 36 (E8): the count for {@code p}, at most its library's size. */
    public int libraryTopKnownToOwner(Player p) {
        return Math.min(lookedTop.getOrDefault(session.seat(p), 0), p.getCardsIn(ZoneType.Library).size());
    }
}
