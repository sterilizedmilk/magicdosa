package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.event.GameEventScry;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.CardRevealed;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ObjectCreated;
import magicdosa.protocol.v1.ObjectCreatedKind;
import magicdosa.protocol.v1.RevealReason;
import magicdosa.protocol.v1.TapChanged;
import magicdosa.protocol.v1.DesignationsChanged;
import magicdosa.protocol.v1.EffectCreated;
import magicdosa.protocol.v1.EffectEnded;
import magicdosa.protocol.v1.KnownLibraryCard;
import magicdosa.protocol.v1.LibraryArranged;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.ManaAdded;
import magicdosa.protocol.v1.ManaPoolEmptied;
import magicdosa.protocol.v1.ManaSpent;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.TurnStartSnapshot;
import magicdosa.protocol.v1.ZoneMove;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps the protocol's view of the game's objects in step with Forge's, for {@link ForgeGameSession}: the ID sync
 * after every event (zone moves, reveals to each seat, facts), moves within a library, taps Forge reports with no
 * event, library arrangements, cards shown to a player, and the turn-start snapshot.
 */
final class ZoneSync {
    private final ForgeGameSession session;

    ZoneSync(ForgeGameSession session) {
        this.session = session;
    }

    /** Set by Forge's "mana pool cleared" event: the next pool change is the pool emptying. */
    boolean poolsCleared;
    /** Per seat, the cards it just arranged (scry, surveil), for the LibraryArranged event of its own stream. */
    private final Map<Integer, List<Card>> arrangedBy = new HashMap<>();
    final Set<Integer> movedInLastSync = new HashSet<>();
    /**
     * Cards moved inside their own library since the last sync, in order, with the end each went to (1 top, -1 bottom,
     * 0 neither). Forge's Dig puts the cards it does not take on the bottom this way: the same object, no new ID.
     */
    final List<Map.Entry<Card, Integer>> withinLibrary = new ArrayList<>();
    /** During an action: each moved card's ID from before the action began (Forge card ID -> entity ID). */
    final Map<Integer, Long> idsAtActionStart = new HashMap<>();
    int snapshotTurn = -1;

    /**
     * E3: cards moved inside their library. Where they went is decided by the effect, not by where they happen to land:
     * Monumental Henge puts the rest of the top five on the bottom in a random order, and with a short library the
     * random order can leave a card on top. A seat that saw a card knows the end it went to; several put on the bottom in
     * an order it did not choose are a group. A seat that did not see it no longer knows where it is.
     */
    void movedWithinLibraries() {
        if (withinLibrary.isEmpty()) {
            return;
        }
        List<Map.Entry<Card, Integer>> moved = new ArrayList<>(withinLibrary);
        withinLibrary.clear();
        for (int viewer : session.agentSeats) {
            Player v = session.player(viewer);
            List<Card> top = new ArrayList<>();
            List<Card> bottom = new ArrayList<>();
            List<Card> lost = new ArrayList<>();
            Set<Card> seenCards = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Map.Entry<Card, Integer> m : moved) {
                Card c = m.getKey();
                if (c.getZone() == null || !c.getZone().is(ZoneType.Library)) {
                    continue; // left the library since
                }
                if (session.knowledge.visibleIds.get(viewer).contains(session.ids.idOf(c)) || session.knowledge.visible(c, v)) {
                    seenCards.add(c);
                }
                // every card moved to an end counts for that end's group, seen or not
                (m.getValue() == 0 ? lost : m.getValue() > 0 ? top : bottom).add(c);
            }
            session.facts.movedWithinLibrary(viewer, top, bottom, seenCards, lost);
        }
    }

    /**
     * Shows {@code cards} to a seat: one about to choose among them (a search, the top of a library), or one Forge
     * reveals them to (Thoughtseize). The seat's stream learns their identities once per object (CardRevealed,
     * LOOKED_AT), and of each look at library cards (where they are); the other streams learn that it saw them, with
     * the identity only where their own seat sees it (Q10).
     */
    void showTo(Player p, Collection<? extends Card> cards) {
        syncZones();
        if (session.stream.quiet) {
            return;
        }
        int viewer = session.seat(p);
        for (Card c : cards) {
            long id = session.ids.idOf(c);
            if (id == 0 || c.getZone() == null) {
                continue;
            }
            Set<Integer> who = session.knowledge.seers.computeIfAbsent(id, k -> new java.util.TreeSet<>(seatsSeeing(c)));
            boolean newSeer = who.add(viewer);
            for (int stream : session.agentSeats) {
                boolean itSees = who.contains(stream);
                if (stream == viewer) {
                    boolean first = session.knowledge.visibleIds.get(viewer).add(id);
                    if (!first && !c.getZone().is(ZoneType.Library)) {
                        continue; // already seen
                    }
                    // a library card is looked at again where it is now (Narset's top four holding a card seen
                    // before): which objects were looked at tells where they are, so every look is told
                    if (first) {
                        session.knowledge.saw(viewer, c);
                    }
                } else if (!newSeer && !c.getZone().is(ZoneType.Library)) {
                    continue; // a library card looked at again is told again: which objects a dig took is public
                }
                // the chooser learns the card; other streams learn that it was seen (Q10), named only where seen
                CardRevealed.Builder r = CardRevealed.newBuilder().setId(id)
                    .setZone(ObservationBuilder.zone(c.getZone().getZoneType())).setReason(RevealReason.REVEAL_REASON_LOOKED_AT)
                    .addAllRevealedToSeats(who);
                if (itSees) {
                    r.setOracleId(session.keys.oracleId(c)).setFace(session.keys.face(c));
                }
                session.stream.emit(false, (seat, b) -> {
                    if (seat == stream) {
                        b.setCardRevealed(r);
                    }
                });
            }
        }
    }

    void syncZones() {
        List<EntityIds.Move> moves = session.ids.sync(session.game);
        for (EntityIds.Move m : moves) {
            if (m.newId() != 0) {
                session.knowledge.entered.put(m.newId(), new int[] {session.game.getPhaseHandler().getTurn(), ObservationBuilder.step(session.game).getNumber()});
            }
        }
        if (session.knowledge.pendingSeen != null) {
            // a search copy's first sync (inheritKnowledge): seen objects that are still where they were
            Map<Integer, Map<Card, ZoneType>> p = session.knowledge.pendingSeen;
            session.knowledge.pendingSeen = null;
            p.forEach((s, cards) -> cards.forEach((c, zone) -> {
                Card now = session.game.getCardState(c);
                long id = session.ids.idOf(now);
                if (id != 0 && now.getZone() != null && now.getZone().getZoneType() == zone) {
                    session.knowledge.visibleIds.get(s).add(id);
                }
            }));
        }
        if (!session.knowledge.pendingTurns.isEmpty()) {
            session.knowledge.pendingTurns.forEach((c, t) -> {
                Card now = session.game.getCardState(c);
                long id = session.ids.idOf(now);
                if (id != 0 && now.getZone() != null && now.getZone().getZoneType() == t[0]) {
                    if (t[1] != null) {
                        session.knowledge.entered.put(id, ((int[]) t[1]).clone());
                    } else {
                        session.knowledge.entered.remove(id);
                    }
                    if (t[2] != null) {
                        session.knowledge.controlSince.put(id, ((long[]) t[2]).clone());
                    } else {
                        session.knowledge.controlSince.remove(id);
                    }
                }
            });
            session.knowledge.pendingTurns.clear();
        }
        session.knowledge.trackControl();
        movedInLastSync.clear();
        for (EntityIds.Move m : moves) {
            movedInLastSync.add(m.card().getId());
            if (session.stream.actionDepth > 0 && m.prevId() != 0) {
                idsAtActionStart.putIfAbsent(m.card().getId(), m.prevId());
            }
            if (session.stream.quiet) {
                continue;
            }
            Card c = m.card();
            if (m.to() == null) {
                session.stream.emit(false, (viewer, b) -> b.setZoneMove(ZoneMove.newBuilder().setPrevId(m.prevId())
                    .setFrom(ObservationBuilder.zone(m.from())).setTo(magicdosa.protocol.v1.Zone.ZONE_NONE)
                    .setOwnerSeat(session.seat(c.getOwner())).setControllerSeat(session.seat(c.getController()))));
                continue;
            }
            if (m.prevId() == 0 && m.to() == ZoneType.Stack && c.isCopiedSpell()) {
                // a copy of a spell is created on the stack, not cast
                session.stream.emit(false, (viewer, b) -> b.setObjectCreated(ObjectCreated.newBuilder().setId(m.newId())
                    .setKind(ObjectCreatedKind.OBJECT_CREATED_KIND_SPELL_COPY).setZone(magicdosa.protocol.v1.Zone.ZONE_STACK)
                    .setOwnerSeat(session.seat(c.getOwner())).setControllerSeat(session.seat(c.getController()))
                    .setOracleId(session.keys.oracleId(c)).setFace(session.keys.face(c))
                    // protocol 25 (audit S2): the spell it copies (the copying effect's source is not known here)
                    .setCopyOfId(c.getCopiedPermanent() == null ? 0 : session.ids.idOf(c.getCopiedPermanent()))));
                continue;
            }
            if (m.prevId() == 0 && m.to() != ZoneType.Library && session.game.getAge() != forge.game.GameStage.BeforeMulligan
                    && c.isToken()) {
                ObjectCreated.Builder oc = ObjectCreated.newBuilder().setId(m.newId())
                    .setKind(c.isCloned() ? ObjectCreatedKind.OBJECT_CREATED_KIND_COPY_TOKEN : ObjectCreatedKind.OBJECT_CREATED_KIND_TOKEN)
                    .setZone(ObservationBuilder.zone(m.to())).setOwnerSeat(session.seat(c.getOwner()))
                    .setControllerSeat(session.seat(c.getController())).setOracleId(session.keys.oracleId(c)).setFace(session.keys.face(c))
                    .setCharacteristics(session.observations.characteristicsOf(c));
                var fallback = session.observations.tokenFallback(c);
                if (fallback != null) {
                    oc.setTokenFallback(fallback); // Q3: no Scryfall token found
                }
                session.stream.emit(false, (viewer, b) -> b.setObjectCreated(oc));
                continue;
            }
            session.stream.emit(false, (viewer, b) -> {
                boolean vis = session.knowledge.visible(c, session.player(viewer));
                ZoneMove.Builder z = ZoneMove.newBuilder().setId(m.newId()).setPrevId(m.prevId())
                    .setFrom(m.prevId() == 0 ? magicdosa.protocol.v1.Zone.ZONE_NONE : ObservationBuilder.zone(m.from()))
                    .setTo(ObservationBuilder.zone(m.to())).setOwnerSeat(session.seat(c.getOwner()))
                    .setControllerSeat(session.seat(c.getController())).setFaceDown(c.isFaceDown());
                boolean sawIt = m.to() == ZoneType.Library && m.prevId() != 0 && session.knowledge.visibleIds.get(viewer).contains(m.prevId());
                // a card the viewer saw that goes into a hand (a companion put into hand, a creature returned to its
                // owner's hand) stays known there: confirmed information (rule 400.7: the same object until it moves)
                boolean intoHand = m.to() == ZoneType.Hand && m.prevId() != 0 && session.knowledge.visibleIds.get(viewer).contains(m.prevId());
                if (intoHand) {
                    session.knowledge.visibleIds.get(viewer).add(m.newId());
                }
                if (vis || sawIt || intoHand) {
                    z.setOracleId(session.keys.oracleId(c)).setFace(session.keys.face(c));
                    if (m.to() == ZoneType.Library) {
                        z.setPosition(c.getZone().getCards().indexOf(c));
                    }
                }
                b.setZoneMove(z);
            });
        }
        if (session.stream.quiet) {
            tapBaseline();
            session.translator.pollTriggers(); // trigger IDs
            return;
        }
        // E3: a seat that saw a card before it went into a library knows where it is
        for (int viewer : session.agentSeats) {
            List<Card> into = new ArrayList<>();
            List<Card> intoAll = new ArrayList<>();
            for (EntityIds.Move m : moves) {
                if (m.to() == ZoneType.Library) {
                    intoAll.add(m.card());
                    if (m.prevId() != 0 && session.knowledge.visibleIds.get(viewer).contains(m.prevId())) {
                        into.add(m.card());
                    }
                }
            }
            if (!into.isEmpty()) {
                session.facts.movedIntoLibrary(viewer, into, intoAll);
            }
        }
        session.facts.prune();
        tapBaseline();
        // reveals: objects whose identity the viewer sees now and did not see before (nothing below moves a card: one
        // list of the game's cards serves every viewer and revealFacts)
        List<Card> all = session.ids.cardsAtLastSync(); // the list sync() just walked (no card moved since)
        int[] seeing = seeing(all);
        for (int viewer : session.agentSeats) {
            Player v = session.player(viewer);
            Set<Long> seen = session.knowledge.visibleIds.get(viewer);
            for (int i = 0; i < all.size(); i++) {
                Card c = all.get(i);
                long id = session.ids.idOf(c);
                if ((seeing[i] & 1 << viewer) == 0 || seen.contains(id)) {
                    continue;
                }
                seen.add(id);
                session.knowledge.saw(viewer, c);
                long prev = session.ids.prevIdOf(id);
                boolean wasHidden = prev == 0 ? c.getZone().is(ZoneType.Library) || c.getZone().is(ZoneType.Hand)
                    : !seen.contains(prev);
                if (!wasHidden) {
                    continue;
                }
                RevealReason reason = revealReason(c, v, prev);
                CardRevealed.Builder r = CardRevealed.newBuilder().setId(id).setOracleId(session.keys.oracleId(c)).setFace(session.keys.face(c))
                    .setZone(ObservationBuilder.zone(c.getZone().getZoneType())).setReason(reason)
                    .addAllRevealedToSeats(seats(seeing[i]));
                session.stream.emit(false, (seat, b) -> {
                    if (seat == viewer) {
                        b.setCardRevealed(r);
                    }
                });
            }
        }
        revealFacts(all, seeing);
        syncFacts();
        session.translator.pollTriggers();
    }

    /**
     * Q10: when a seat starts seeing a hidden object (Thoughtseize looking at a hand), every stream hears of it; streams
     * of seats that do not see it get the fact without the identity.
     */
    private void revealFacts(List<Card> all, int[] seeing) {
        for (int i = 0; i < all.size(); i++) {
            Card c = all.get(i);
            long id = session.ids.idOf(c);
            if (id == 0 || c.getZone() == null) {
                continue;
            }
            Set<Integer> before = session.knowledge.seers.get(id);
            if (before != null && !seenByAnotherSeat(seeing[i], before)) {
                continue; // nothing new: the union below would be {@code before} and nothing is told (no set built)
            }
            Set<Integer> now = new java.util.TreeSet<>(seats(seeing[i]));
            if (before != null) {
                now.addAll(before); // who has seen an object only grows (showTo adds seats Forge does not track)
            }
            session.knowledge.seers.put(id, now);
            if (before == null || before.containsAll(now)
                    || !(c.getZone().is(ZoneType.Hand) || c.getZone().is(ZoneType.Library))) {
                continue;
            }
            for (int viewer : session.agentSeats) {
                if (now.contains(viewer) && !before.contains(viewer)) {
                    continue; // that stream got the reveal itself
                }
                CardRevealed.Builder r = CardRevealed.newBuilder().setId(id).setZone(ObservationBuilder.zone(c.getZone().getZoneType()))
                    .setReason(RevealReason.REVEAL_REASON_LOOKED_AT).addAllRevealedToSeats(now);
                if (now.contains(viewer)) {
                    r.setOracleId(session.keys.oracleId(c)).setFace(session.keys.face(c));
                }
                session.stream.emit(false, (seat, b) -> {
                    if (seat == viewer) {
                        b.setCardRevealed(r);
                    }
                });
            }
        }
    }

    /** Effects (Q5), mana pools (Q6) and designations (Q13) that changed since the last look. */
    void syncFacts() {
        GameFacts.EffectChanges changes = session.facts.syncEffects();
        for (var e : changes.created()) {
            session.stream.emitAll(false, b -> b.setEffectCreated(EffectCreated.newBuilder().setEffect(e)));
        }
        for (long id : changes.ended()) {
            session.stream.emitAll(false, b -> b.setEffectEnded(EffectEnded.newBuilder().setEffectId(id)));
        }
        boolean cleared = poolsCleared;
        poolsCleared = false;
        for (Player p : session.game.getRegisteredPlayers()) {
            int s = session.seat(p);
            List<PoolMana> now = session.observations.poolList(p);
            GameFacts.PoolChange change = session.facts.pool(s, now);
            if (!change.removed().isEmpty()) {
                if (cleared && now.isEmpty()) {
                    session.stream.emitAll(false, b -> b.setManaPoolEmptied(ManaPoolEmptied.newBuilder().setSeat(s)));
                } else {
                    session.stream.emitAll(false, b -> b.setManaSpent(ManaSpent.newBuilder().setSeat(s).addAllMana(change.removed())));
                }
            }
            if (!change.added().isEmpty()) {
                session.stream.emitAll(false, b -> b.setManaAdded(ManaAdded.newBuilder().setSeat(s).addAllMana(change.added())));
            }
            var designations = session.observations.designations(p);
            if (session.facts.designationsChanged(s, designations)) {
                session.stream.emitAll(false, b -> b.setDesignations(DesignationsChanged.newBuilder().setSeat(s).addAllDesignations(designations)));
            }
        }
    }

    /** Each battlefield object's tapped state as last reported (TapChanged), by entity ID. */
    final Map<Long, Boolean> reportedTapped = new HashMap<>();

    /**
     * Permanents whose tapped state changed without Forge's tap event: undoing a mana ability when a payment is not
     * made untaps its source (CostTap.refund sets the state directly) and Forge reports only a battlefield update.
     */
    void tapsWithoutEvent() {
        for (Player p : session.game.getRegisteredPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                long id = session.ids.idOf(c);
                Boolean was = reportedTapped.get(id);
                if (was != null && was != c.isTapped()) {
                    reportedTapped.put(id, c.isTapped());
                    boolean tapped = c.isTapped();
                    session.stream.emitAll(false, b -> b.setTap(TapChanged.newBuilder().setId(id).setTapped(tapped)));
                }
            }
        }
    }

    /** The tapped state of permanents not reported yet (entered the battlefield) as they are now. */
    private void tapBaseline() {
        for (Player p : session.game.getRegisteredPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                reportedTapped.putIfAbsent(session.ids.idOf(c), c.isTapped());
            }
        }
    }

    /** A seat arranged the top of a library (scry, surveil): kept for the LibraryArranged event of its stream. */
    void arranged(Player decider, List<Card> top, List<Card> bottom) {
        int s = session.seat(decider);
        session.facts.arranged(s, top, bottom);
        List<Card> all = new ArrayList<>(top);
        all.addAll(bottom);
        arrangedBy.put(s, all);
        // where the arrangement puts them: Forge announces a scry (GameEventScry) before it moves the cards, so their
        // places then are still the old ones. The kept cards go on top in this order; the others go to the bottom one
        // after another, the last at the very bottom
        for (int i = 0; i < top.size(); i++) {
            arrangedPositions.put(top.get(i), LibraryPosition.newBuilder().setFromTop(i).build());
        }
        for (int i = 0; i < bottom.size(); i++) {
            arrangedPositions.put(bottom.get(i), LibraryPosition.newBuilder().setFromBottom(bottom.size() - 1 - i).build());
        }
    }

    /** The places an arrangement puts its cards, for its LibraryArranged event. */
    private final Map<Card, LibraryPosition> arrangedPositions = new java.util.IdentityHashMap<>();

    void libraryArranged(Player owner, int toTop, int toBottom, int toGraveyard) {
        movedWithinLibraries();
        int s = session.seat(owner);
        session.stream.emit(false, (viewer, b) -> {
            LibraryArranged.Builder a = LibraryArranged.newBuilder().setSeat(s).setLookedAt(toTop + toBottom + toGraveyard)
                .setToTop(toTop).setToBottom(toBottom).setToGraveyard(toGraveyard);
            for (Card c : arrangedBy.getOrDefault(viewer, List.of())) {
                LibraryPosition pos = arrangedPositions.containsKey(c) ? arrangedPositions.get(c) : session.facts.position(viewer, c);
                if (pos != null) {
                    a.addCards(KnownLibraryCard.newBuilder().setId(session.ids.idOf(c)).setPosition(pos));
                }
            }
            b.setLibraryArranged(a);
        });
        arrangedBy.clear();
        arrangedPositions.clear();
    }

    private RevealReason revealReason(Card c, Player viewer, long prevId) {
        ZoneType now = c.getZone().getZoneType();
        if (now == ZoneType.Hand && c.getOwner() == viewer) {
            return RevealReason.REVEAL_REASON_OWN_DRAW;
        }
        if (now == ZoneType.Stack || now == ZoneType.Battlefield) {
            return RevealReason.REVEAL_REASON_PLAYED_FROM_HIDDEN;
        }
        if (now == ZoneType.Library || now == ZoneType.Hand) {
            return RevealReason.REVEAL_REASON_LOOKED_AT;
        }
        return RevealReason.REVEAL_REASON_LEFT_LIBRARY;
    }

    /**
     * Per card of {@code all}, the seats that see it now as bits (bit s: seat s): {@link #visible} once per card and seat
     * for a zone sync, which moves no card and changes no view. A stale look ({@link #visible} may drop one) exists only
     * for agent seats, which the reveal loop asked about every card before too.
     */
    private int[] seeing(List<Card> all) {
        List<Player> players = session.game.getRegisteredPlayers();
        int[] out = new int[all.size()];
        for (int i = 0; i < out.length; i++) {
            Card c = all.get(i);
            for (int s = 0; s < players.size(); s++) {
                if (session.knowledge.visible(c, players.get(s))) {
                    out[i] |= 1 << s;
                }
            }
        }
        return out;
    }

    /** The seats of a {@link #seeing} bit set, in ascending order (as {@link #seatsSeeing}). */
    private static List<Integer> seats(int bits) {
        List<Integer> out = new ArrayList<>(2);
        for (int s = 0; bits >> s != 0; s++) {
            if ((bits & 1 << s) != 0) {
                out.add(s);
            }
        }
        return out;
    }

    /** Whether a seat outside {@code seats} is in the {@link #seeing} bit set. */
    private static boolean seenByAnotherSeat(int bits, Set<Integer> seats) {
        for (int s = 0; bits >> s != 0; s++) {
            if ((bits & 1 << s) != 0 && !seats.contains(s)) {
                return true;
            }
        }
        return false;
    }

    private List<Integer> seatsSeeing(Card c) {
        List<Integer> out = new ArrayList<>();
        for (Player p : session.game.getRegisteredPlayers()) {
            if (session.knowledge.visible(c, p)) {
                out.add(session.seat(p));
            }
        }
        return out;
    }

    /** Turn-start snapshot for every agent seat (design: 턴 시작 스냅샷). */
    void snapshot() {
        syncZones();
        snapshotTurn = session.game.getPhaseHandler().getTurn();
        if (session.stream.quiet) {
            return;
        }
        if (session.copyOnly) {
            // a search copy's snapshots go nowhere: only the library moves the observation would take in are taken in
            movedWithinLibraries();
            return;
        }
        for (int viewer : session.agentSeats) {
            TurnStartSnapshot s = TurnStartSnapshot.newBuilder().setGameId(session.gameId).setSeat(viewer)
                .setSeq(session.stream.seq.get(viewer)).setObservation(session.observation(viewer)).build();
            session.log.write(LogRecord.newBuilder().setSnapshot(s).build());
            session.stream.send(AdapterMessage.newBuilder().setSnapshot(s).build());
            // hidden state at the turn start too: the shadow game is rebuilt from the snapshot (phase 2)
            session.exchange.recordPrivileged(0, viewer);
        }
    }
}
