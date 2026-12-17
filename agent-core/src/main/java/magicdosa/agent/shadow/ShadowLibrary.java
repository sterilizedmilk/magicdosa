package magicdosa.agent.shadow;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.phase.PhaseType;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.StateCopy;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.LogSink;
import magicdosa.adapter.forge.ReplayAiController;
import magicdosa.adapter.forge.ReplaySource;
import magicdosa.adapter.forge.SnapshotBuilder;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LibraryOrder;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.TurnStartSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The libraries of the shadow game: which cards the record takes from the top (departures, looks, known positions),
 * the shuffles (the recorded order a shuffle is replayed with), library searches seen resolving, and the comparison
 * and correction of library order against the hidden record. Recovery 1 puts shuffles back from the turn point and
 * clears plannedShuffle; the rest is kept.
 */
final class ShadowLibrary {
    private final ShadowGame shadowGame;

    ShadowLibrary(ShadowGame shadowGame) {
        this.shadowGame = shadowGame;
    }

    final Map<Integer, Integer> shuffles = new java.util.HashMap<>();
    /** Key offset in {@link #shuffles}: SHUFFLE_USED_KEY + seat holds the index of the last real shuffle used (②). */
    static final int SHUFFLE_USED_KEY = 1000;
    final Map<Integer, List<Long>> realShuffles = new java.util.HashMap<>();

    /**
     * Verification ②: which library card a draw takes is public (its entity ID), its identity is not. The cards the
     * real stream takes from the seat's library after {@code fromSeq}, up to the next shuffle, go on top in that order
     * (design: 내 드로우는 실제로 뽑은 카드를 라이브러리 맨 위에 놓고 적용; the identities stay the sampled ones until shown).
     */
    void departuresOnTop(int seat, long fromSeq) {
        List<Long> leaving = departures(seat, fromSeq);
        placeOnTop(seat, leaving);
        shownOnTop(seat, fromSeq, leaving);
        if (seat != shadowGame.viewer) {
            shadowGame.shadowIdentity.noQualifyingDigs(seat, fromSeq);
            shadowGame.shadowIdentity.searchedForName(seat, fromSeq);
        }
    }

    /**
     * Verification 1, when the other seat takes its next recorded action: the cards the real stream takes from each
     * library from that action until the next hidden-state record go on top. The libraries take the recorded order at
     * the viewer's decisions, and the record holds the hidden state only there; an effect that puts cards back in a
     * library in a random order with no choice recorded (Monumental Henge's rest, Endurance) can be followed by a draw
     * the other seat's action brings before the viewer's next decision, and the shadow drew from its own random order
     * (final four-deck test 12-14, cover4 c4-6-1-g1 seat 1 turn 51: Henge, then the other seat's Geier Reach Sanitarium;
     * seat 1 drew Sink into Stupor where the real game drew March of Otherworldly Light: L2 critical, search skipped).
     * The draw names the object it takes (prev_id), so the shadow takes that one.
     */
    void departuresUntilNextRecord(long fromSeq) {
        PrivilegedRecord p = shadowGame.rec.privilegedAfter(fromSeq);
        long until = p == null ? Long.MAX_VALUE : p.getSeq();
        for (int seat = 0; seat < shadowGame.game.getRegisteredPlayers().size(); seat++) {
            List<Long> drawn = drawsAhead(seat, fromSeq, until);
            if (!drawn.isEmpty()) {
                placeOnTop(seat, drawn);
            }
        }
    }

    /**
     * Verification 2 (belief samples), when the other seat takes its next recorded action: as
     * {@link #departuresUntilNextRecord}, the objects the record's plain draws name go on top, but only where that
     * changes nothing a seat knows: every card that moves (the drawn ones and those they pass) is a member of one bottom
     * group no seat saw the order of ({@code ForgeGameSession#placeKey}, the same non-empty key). The sampled order is
     * the shadow's own there, and the draw shows which member was on top (cover4 c4-6-1-g1 seat 1 turn 51: Henge put
     * the whole library of three back in a random order, Geier Reach Sanitarium made seat 1 draw, and the shadow drew
     * another member: L2 critical at decision 934, held by the memento recovery). Cards of unknown place keep the
     * real game's IDs already. Returns the number of cards that moved.
     */
    int beliefDeparturesUntilNextRecord(long fromSeq) {
        PrivilegedRecord p = shadowGame.rec.privilegedAfter(fromSeq);
        long until = p == null ? Long.MAX_VALUE : p.getSeq();
        int moved = 0;
        for (int seat = 0; seat < shadowGame.game.getRegisteredPlayers().size(); seat++) {
            List<Long> drawn = drawsAhead(seat, fromSeq, until);
            if (drawn.isEmpty()) {
                continue;
            }
            Player owner = shadowGame.game.getRegisteredPlayers().get(seat);
            List<Card> now = new ArrayList<>();
            owner.getCardsIn(ZoneType.Library).forEach(now::add);
            List<Card> top = new ArrayList<>();
            for (long id : drawn) {
                Card c = shadowGame.session.cardOf(id);
                if (c == null || !now.contains(c) || top.contains(c)) {
                    break; // a draw the shadow cannot name: the run ends there
                }
                top.add(c);
            }
            if (top.isEmpty()) {
                continue;
            }
            List<Card> order = new ArrayList<>(top);
            for (Card c : now) {
                if (!top.contains(c)) {
                    order.add(c);
                }
            }
            Object key = null;
            boolean same = true;
            int changed = 0;
            for (int i = 0; i < now.size() && same; i++) {
                if (now.get(i) == order.get(i)) {
                    continue;
                }
                changed++;
                for (Card c : List.of(now.get(i), order.get(i))) {
                    Object k = shadowGame.session.placeKey(c);
                    if (k == null || ((java.util.Map<?, ?>) k).isEmpty() || key != null && !key.equals(k)) {
                        same = false;
                        break;
                    }
                    key = k;
                }
            }
            if (same && changed > 0) {
                // the cards keep their IDs and what the seats knew of them: only the sampled order changes
                owner.getZone(ZoneType.Library).setCards(order);
                moved += changed;
            }
        }
        return moved;
    }

    /**
     * The cards the record draws from the seat's library after {@code fromSeq} up to {@code untilSeq}, in order, while
     * the departures are plain draws (library to hand, no shuffle of that library right after: that is a search); the
     * first other departure, look, reveal or shuffle ends the run (the next hidden-state record sets the order then).
     */
    List<Long> drawsAhead(int seat, long fromSeq, long untilSeq) {
        List<Long> out = new ArrayList<>();
        List<Event> after = new ArrayList<>(shadowGame.rec.events.subMap(fromSeq, false, untilSeq, true).values());
        for (int i = 0; i < after.size(); i++) {
            Event e = after.get(i);
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && e.getLibraryShuffled().getSeat() == seat) {
                break;
            }
            if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED && inLibraryOf(seat, e.getCardRevealed().getId())) {
                break;
            }
            if (e.getBodyCase() != Event.BodyCase.ZONE_MOVE || e.getZoneMove().getFrom() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                    || e.getZoneMove().getOwnerSeat() != seat) {
                continue;
            }
            if (e.getZoneMove().getTo() != magicdosa.protocol.v1.Zone.ZONE_HAND) {
                break;
            }
            boolean search = false;
            for (int k = i + 1; k < after.size() && k <= i + 10; k++) {
                Event f = after.get(k);
                if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                    search = true;
                    break;
                }
            }
            if (search) {
                break;
            }
            out.add(e.getZoneMove().getPrevId());
        }
        return out;
    }

    /**
     * Verification ②: the cards just put on top that the real stream names to the viewer further on (its own look at
     * them: a surveil, a dig) take those identities now, before the shadow's own look takes the top cards. Protocol 26:
     * a shuffle gives a library's cards new IDs, so the shadow no longer knows from before the shuffle which of them is
     * a card it saw go in; without this the look would show a sampled card under the real ID, and the identity swap
     * the reveal brings comes too late for the cards the effect already holds.
     * The other seat's library too: its dig's choice names the card it takes before the reveal shows what it is, and a
     * sampled identity that does not qualify left the shadow's dig nothing to take (Azorius mirror m1-g3 turn 11,
     * 2026-12-09: Narset's recorded March of Otherworldly Light was a sampled Mystic Gate in the shadow, Narset took
     * nothing, and the Teferi cast and its +1 that followed went out of step: the rest of the turn without search).
     */
    private void shownOnTop(int seat, long fromSeq, List<Long> top) {
        if (!shadowGame.beliefSamples || top.isEmpty()) {
            return;
        }
        Set<Long> wanted = new java.util.HashSet<>(top);
        for (Event e : shadowGame.rec.events.tailMap(fromSeq, false).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && e.getLibraryShuffled().getSeat() == seat) {
                break;
            }
            // a look that names the object only (the other seat's dig shows the viewer which cards, not what they are)
            // leaves it wanted: the reveal that names its identity may come after it
            if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED && !e.getCardRevealed().getOracleId().isEmpty()
                    && wanted.remove(e.getCardRevealed().getId()) && inLibraryOf(seat, e.getCardRevealed().getId())) {
                shadowGame.shadowIdentity.identity(e.getCardRevealed().getId(), e.getCardRevealed().getOracleId(), false);
            }
            if (wanted.isEmpty()) {
                break;
            }
        }
    }

    /**
     * The library cards the real stream takes from the top of the seat's library after {@code fromSeq}, or looks at
     * there (a dig: look at the top N), in that order, up to the next shuffle; a run of looks followed by a shuffle is
     * a search (the whole library), not the top. Public: which object a draw takes is known, not what it is.
     */
    List<Long> departures(int seat, long fromSeq) {
        return departures(seat, fromSeq, Long.MAX_VALUE);
    }

    /**
     * The viewer's card choices the shadow answered while a library search resolved (Forge ChangeZone from a library):
     * their cards are not the library's top. The record shows a search by the shuffle that follows it, but a root inside
     * the search's resolution (a fetched shock land's payUnlessCost, 2026-12-03) comes before that shuffle.
     */
    final Set<Long> searchLooks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** The applied seq of each of {@link #searchLooks} (the viewer's stream). */
    final java.util.concurrent.ConcurrentSkipListSet<Long> searchSeqs = new java.util.concurrent.ConcurrentSkipListSet<>();

    /**
     * Whether event {@code e} belongs to a library search the shadow saw resolve before its shuffle: a reveal run that
     * leads into a search's card choice, or a choice or move from the library at most 8 events after it and before that
     * library's shuffle.
     */
    private boolean nearSearch(int seat, Event e, boolean revealRunEnd) {
        if (!ShadowGame.SEARCH_LOOKS_OUT || seat != shadowGame.viewer) {
            return false; // the searches noted are the viewer's, of its own library
        }
        if (revealRunEnd) {
            Long a = searchSeqs.ceiling(e.getSeq());
            return a != null && shadowGame.rec.events.subMap(e.getSeq(), false, a, true).values().stream()
                .allMatch(x -> x.getBodyCase() == Event.BodyCase.CARD_REVEALED);
        }
        Long a = searchSeqs.lower(e.getSeq());
        if (a == null) {
            return false;
        }
        java.util.Collection<Event> between = shadowGame.rec.events.subMap(a, false, e.getSeq(), false).values();
        // the search ends with the library's shuffle: a draw after it is a top card again
        return between.size() <= 8 && between.stream().noneMatch(x -> x.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED
            && x.getLibraryShuffled().getSeat() == seat);
    }

    /**
     * Whether a card choice's candidates are cards of the viewer's own library: a search of another library (Surgical
     * Extraction's of the opponent's) is shuffled away from the viewer's, so its window would stay open on the viewer's
     * own draws (12-03 review of 65aa2d3).
     */
    boolean inOwnLibrary(DecisionRequest real) {
        Set<Long> own = new java.util.HashSet<>();
        for (var g : real.getObservation().getObjectsList()) {
            if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOwnerSeat() == shadowGame.viewer) {
                own.add(g.getId());
            }
        }
        boolean any = false;
        for (var c : real.getCandidatesList()) {
            long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
            if (id == 0) {
                continue; // "done"
            }
            if (!own.contains(id)) {
                return false;
            }
            any = true;
        }
        return any;
    }

    /** Whether the stack is resolving a search of a library (a ChangeZone from a library, not of named cards). */
    static boolean searchingLibrary(Game g) {
        for (forge.game.spellability.SpellAbility s = g.getStack().getResolvingAbility(); s != null; s = s.getSubAbility()) {
            forge.game.spellability.SpellAbility x = s instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : s;
            if ((x.getApi() == forge.game.ability.ApiType.ChangeZone || x.getApi() == forge.game.ability.ApiType.ChangeZoneAll)
                    && x.hasParam("Origin") && x.getParam("Origin").contains("Library") && !x.hasParam("Defined")) {
                return true;
            }
            if (x != s) {
                break; // a wrapped trigger: its own chain was looked at
            }
        }
        return false;
    }

    /** {@link #departures(int, long)} from the record up to event {@code untilSeq} (decisions applied by then). */
    List<Long> departures(int seat, long fromSeq, long untilSeq) {
        List<Long> leaving = new ArrayList<>();
        int keptLeft = 0;
        int bottomed = 0;
        List<Event> after = new ArrayList<>(shadowGame.rec.events.subMap(fromSeq, false, untilSeq, true).values());
        // cards the viewer looks at in its own library without a reveal event (a dig: "look at the top N") are the
        // library cards among a real request's candidates, at the point of that request
        TreeMap<Long, List<Long>> looked = new TreeMap<>();
        if (seat == shadowGame.viewer) {
            for (GameRecord.Decision d : shadowGame.rec.decisions) {
                var r = d.record().getRequest();
                if (r.getAppliedSeq() < fromSeq || r.getAppliedSeq() > untilSeq
                        || r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                    continue;
                }
                Set<Long> inLibrary = new java.util.HashSet<>();
                for (var g : r.getObservation().getObjectsList()) {
                    if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOwnerSeat() == seat) {
                        inLibrary.add(g.getId());
                    }
                }
                List<Long> ids = new ArrayList<>();
                for (var c : r.getCandidatesList()) {
                    long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
                    if (inLibrary.contains(id)) {
                        ids.add(id);
                    }
                }
                // a search: a shuffle of that library follows at once, or (before the shuffle: a root inside the
                // search's resolution, a shock land's payUnlessCost) the shadow saw a library search resolve there
                boolean search = ShadowGame.SEARCH_LOOKS_OUT && searchLooks.contains(r.getDecisionId());
                int n = 0;
                for (Event f : shadowGame.rec.events.tailMap(r.getAppliedSeq(), false).values()) {
                    if (++n > 12) {
                        break;
                    }
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!ids.isEmpty() && !search) {
                    looked.merge(r.getAppliedSeq(), ids, (x, y) -> { x.addAll(y); return x; });
                }
            }
        }
        for (int i = 0; i < after.size(); i++) {
            Event e = after.get(i);
            while (!looked.isEmpty() && looked.firstKey() < e.getSeq()) {
                for (long id : looked.pollFirstEntry().getValue()) {
                    if (!leaving.contains(id)) {
                        leaving.add(id);
                    }
                }
            }
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && e.getLibraryShuffled().getSeat() == seat) {
                break;
            }
            if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED
                    && e.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                    && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && inLibraryOf(seat, e.getCardRevealed().getId())) {
                // a seat looks at its top cards (Narset, Consult the Star Charts; the viewer sees which objects even
                // when it is the other seat): they are on top in that order, unless the run of looks is a search (a
                // shuffle of that library follows)
                int k = i;
                while (k < after.size() && after.get(k).getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                    k++;
                }
                boolean search = nearSearch(seat, after.get(k - 1), true); // before its shuffle (12-03)
                for (int f = k; f < Math.min(after.size(), k + 8) && !search; f++) {
                    if (after.get(f).getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && after.get(f).getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!search && !leaving.contains(e.getCardRevealed().getId())) {
                    leaving.add(e.getCardRevealed().getId());
                }
                continue;
            }
            if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                    && e.getZoneMove().getOwnerSeat() == seat) {
                // a card searched for (a shuffle of that library follows at once) does not come from the top
                boolean searched = nearSearch(seat, e, false); // before its shuffle (12-03)
                for (int k = i + 1; k < Math.min(after.size(), i + 6) && !searched; k++) {
                    Event f = after.get(k);
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        searched = true;
                        break;
                    }
                }
                if (!searched) {
                    leaving.add(e.getZoneMove().getPrevId());
                    if (keptLeft > 0 && --keptLeft == 0) {
                        for (int b = 0; b < bottomed; b++) {
                            leaving.add(UNKNOWN); // a card the arrangement put on the bottom: not one taken later
                        }
                        bottomed = 0;
                    }
                }
            } else if (e.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE && e.getResolutionChoice().getChosenCount() > 0) {
                // cards chosen from among the top cards (Expressive Iteration's card for the bottom): library cards of
                // this seat named by a public choice, unless the choice is a search (a shuffle follows)
                boolean search = nearSearch(seat, e, false); // before its shuffle (12-03)
                for (int k = i + 1; k < Math.min(after.size(), i + 8) && !search; k++) {
                    Event f = after.get(k);
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!search) {
                    Player owner = shadowGame.game.getRegisteredPlayers().get(seat);
                    for (var c : e.getResolutionChoice().getChosenList()) {
                        Card card = c.getEntityId() == 0 ? null : shadowGame.session.cardOf(c.getEntityId());
                        if (card != null && card.getOwner() == owner && card.isInZone(ZoneType.Library)
                                && !leaving.contains(c.getEntityId())) {
                            leaving.add(c.getEntityId());
                        }
                    }
                }
            } else if (e.getBodyCase() == Event.BodyCase.LIBRARY_ARRANGED && e.getLibraryArranged().getSeat() == seat
                    && e.getLibraryArranged().getToBottom() > 0 && e.getLibraryArranged().getCardsCount() == 0) {
                // (an arrangement that names its cards is the viewer's own: they were looked at, so already listed)
                // scry: the cards looked at were on top (their IDs are hidden): those kept come out first (they are the
                // next cards taken), those put on the bottom were above the cards after them
                keptLeft = e.getLibraryArranged().getToTop();
                bottomed = e.getLibraryArranged().getToBottom();
                if (keptLeft == 0) {
                    for (int b = 0; b < bottomed; b++) {
                        leaving.add(UNKNOWN);
                    }
                    bottomed = 0;
                }
            } else if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED
                    && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                int end = i;
                while (end + 1 < after.size() && after.get(end + 1).getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                    end++;
                }
                boolean search = false;
                for (int k = end + 1; k < Math.min(after.size(), end + 8); k++) {
                    Event f = after.get(k);
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!search) {
                    for (int k = i; k <= end; k++) {
                        // this seat's library only: a look at the other seat's library is not this seat's top (audit
                        // M2, 2026-12-03: Mishra's Bauble's look at the opponent's top card sat on top of the root seat's
                        // anchor block too, so every card the root seat saw went one place lower and the copies dealt
                        // another card where its scry or Expressive Iteration looked: sgen1-6-g1 d52, sgen1-77-g3 d39/d40)
                        long id = after.get(k).getCardRevealed().getId();
                        Card c = shadowGame.session.cardOfFormer(id);
                        if (after.get(k).getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                                && c != null && shadowGame.game.getRegisteredPlayers().indexOf(c.getOwner()) == seat) {
                            leaving.add(id);
                        }
                    }
                }
                i = end;
            }
        }
        return leaving;
    }

    /** A slot in {@link #departures} for a card whose ID is hidden (put on the bottom by a scry). */
    static final long UNKNOWN = -1;

    /**
     * Verification ②: library cards whose position the viewer knows (put on top or bottom where it saw them) take that
     * position as the real observation shows it, after the cards that leave later were put on top.
     */
    boolean knownPositions(int seat, magicdosa.protocol.v1.Observation o) {
        Player owner = shadowGame.game.getRegisteredPlayers().get(seat);
        List<Card> lib = new ArrayList<>();
        owner.getCardsIn(ZoneType.Library).forEach(lib::add);
        int n = lib.size();
        Card[] slots = new Card[n];
        Set<Card> placed = new java.util.HashSet<>();
        for (var g : o.getObjectsList()) {
            if (g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY || g.getOwnerSeat() != seat || !g.hasLibraryPosition()) {
                continue;
            }
            Card c = shadowGame.session.cardOf(g.getId());
            if (c == null || !lib.contains(c) || placed.contains(c)) {
                continue;
            }
            var pos = g.getLibraryPosition();
            int at = pos.hasFromTop() ? pos.getFromTop() : pos.hasFromBottom() ? n - 1 - pos.getFromBottom() : -1;
            if (at >= 0 && at < n && slots[at] == null) {
                slots[at] = c;
                placed.add(c);
            }
        }
        // cards known only as part of a bottom group (a dig's rest put on the bottom in a random order) are in the bottom
        // slots, the newest group lowest; a card known from the bottom above them counts them (its place depends on it)
        TreeMap<Integer, List<Card>> groups = new TreeMap<>(java.util.Comparator.reverseOrder());
        for (var g : o.getObjectsList()) {
            if (g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY || g.getOwnerSeat() != seat
                    || !g.hasLibraryPosition() || !g.getLibraryPosition().hasBottomGroup()) {
                continue;
            }
            Card c = shadowGame.session.cardOf(g.getId());
            if (c != null && lib.contains(c) && !placed.contains(c)) {
                groups.computeIfAbsent(g.getLibraryPosition().getBottomGroup().getGroup(), k -> new ArrayList<>()).add(c);
            }
        }
        int free = n - 1;
        for (List<Card> members : groups.values()) {
            members.sort(java.util.Comparator.comparingInt(lib::indexOf)); // their order among themselves is not known
            for (int i = members.size() - 1; i >= 0; i--) {
                while (free >= 0 && slots[free] != null) {
                    free--;
                }
                if (free < 0) {
                    break;
                }
                slots[free] = members.get(i);
                placed.add(members.get(i));
            }
        }
        if (placed.isEmpty()) {
            return false;
        }
        List<Card> order = new ArrayList<>();
        java.util.Iterator<Card> rest = lib.stream().filter(c -> !placed.contains(c)).iterator();
        for (int i = 0; i < n; i++) {
            order.add(slots[i] != null ? slots[i] : rest.next());
        }
        if (!order.equals(lib)) {
            owner.getZone(ZoneType.Library).setCards(order);
            return true;
        }
        return false;
    }

    /** Whether {@code id} is a card in the seat's library in the shadow now. */
    boolean inLibraryOf(int seat, long id) {
        Card c = shadowGame.session.cardOf(id);
        return c != null && c.isInZone(ZoneType.Library) && shadowGame.game.getRegisteredPlayers().indexOf(c.getOwner()) == seat;
    }

    private void placeOnTop(int seat, List<Long> leaving) {
        Player owner = shadowGame.game.getRegisteredPlayers().get(seat);
        List<Card> now = new ArrayList<>();
        owner.getCardsIn(ZoneType.Library).forEach(now::add);
        Set<Card> named = new java.util.HashSet<>();
        for (long id : leaving) {
            Card c = id == UNKNOWN ? null : shadowGame.session.cardOf(id);
            if (c != null) {
                named.add(c);
            }
        }
        List<Card> others = new ArrayList<>();
        for (Card c : now) {
            if (!named.contains(c)) {
                others.add(c);
            }
        }
        List<Card> top = new ArrayList<>();
        int nextOther = 0;
        for (long id : leaving) {
            Card c = id == UNKNOWN ? (nextOther < others.size() ? others.get(nextOther++) : null) : shadowGame.session.cardOf(id);
            if (c != null && now.contains(c) && !top.contains(c)) {
                top.add(c);
            }
        }
        if (top.isEmpty()) {
            return;
        }
        List<Card> order = new ArrayList<>(top);
        for (Card c : now) {
            if (!top.contains(c)) {
                order.add(c);
            }
        }
        owner.getZone(ZoneType.Library).setCards(order);
    }

    static boolean publicZone(magicdosa.protocol.v1.Zone z) {
        return z == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD || z == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
            || z == magicdosa.protocol.v1.Zone.ZONE_EXILE || z == magicdosa.protocol.v1.Zone.ZONE_STACK
            || z == magicdosa.protocol.v1.Zone.ZONE_COMMAND;
    }

    List<Long> libraryTop(int seat) {
        List<Long> out = new ArrayList<>();
        for (Card c : shadowGame.game.getRegisteredPlayers().get(seat).getCardsIn(ZoneType.Library)) {
            out.add(shadowGame.session.idOf(c));
            if (out.size() >= 8) {
                break;
            }
        }
        return out;
    }

    /** Self-check: the shadow's libraries are in the recorded order. */
    void checkLibraries(PrivilegedRecord hidden, String where) {
        for (LibraryOrder lib : hidden.getPrivileged().getLibrariesList()) {
            Player owner = shadowGame.game.getRegisteredPlayers().get(lib.getSeat());
            List<Long> shadow = new ArrayList<>();
            for (Card c : owner.getCardsIn(ZoneType.Library)) {
                shadow.add(shadowGame.session.idOf(c));
            }
            if (!shadow.equals(lib.getIdsList())) {
                shadowGame.sample(shadowGame.result.samples, where + ": library of seat " + lib.getSeat() + " real=" + lib.getIdsList()
                    + " shadow=" + shadow);
            }
        }
    }

    int libraryCorrections;

    /** The libraries in the order the hidden-state record of decision {@code decisionId} gives; 1 if one changed. */
    int syncLibraries(long decisionId) {
        PrivilegedRecord p = null;
        for (PrivilegedRecord r : shadowGame.rec.privileged) {
            if (r.getDecisionId() == decisionId) {
                p = r;
            }
        }
        return syncLibraries(p, "decision " + decisionId);
    }

    int syncLibraries(PrivilegedRecord p, String where) {
        if (p == null) {
            return 0;
        }
        int changed = 0;
        for (LibraryOrder lib : p.getPrivileged().getLibrariesList()) {
            Player owner = shadowGame.game.getRegisteredPlayers().get(lib.getSeat());
            List<Card> now = new ArrayList<>();
            owner.getCardsIn(ZoneType.Library).forEach(now::add);
            List<Card> order = new ArrayList<>();
            for (long cid : lib.getIdsList()) {
                Card c = shadowGame.session.cardOf(cid);
                if (c == null || !now.contains(c)) {
                    shadowGame.sample(shadowGame.result.samples, where + ": library card " + cid + " of seat " + lib.getSeat()
                        + " is not in the shadow's library");
                    return changed;
                }
                order.add(c);
            }
            if (order.size() != now.size()) {
                shadowGame.sample(shadowGame.result.samples, where + ": library of seat " + lib.getSeat() + " has " + now.size()
                    + " cards in the shadow, " + order.size() + " in the real game");
            } else if (!order.equals(now)) {
                owner.getZone(ZoneType.Library).setCards(order);
                changed = 1;
            }
        }
        return changed;
    }

    /** Per seat, the real shuffle chosen for the shadow's shuffle under way (its IDs came from it), until its event. */
    final Map<Integer, Long> plannedShuffle = new java.util.HashMap<>();

    /**
     * The real shuffle the shadow's {@code k}-th shuffle of a seat's library is (-1: none). Verification 1: the k-th
     * real one (event numbers may have drifted). Verification 2: the real shuffle of this library nearest to this point
     * (the k-th one is off when the shadow shuffled a different number of times, e.g. in mulligans); each real shuffle
     * is used once: two shadow shuffles close together (two fetch lands) are both nearest to the first real one
     * otherwise, and the cards taken after the second never go on top. The index of the last one used is kept beside
     * the counts (saved with the turn-start state).
     */
    long chooseRealShuffle(int seat, long atSeq, int k) {
        List<Long> realSeqs = realShuffles.getOrDefault(seat, List.of());
        if (shadowGame.beliefSamples) {
            if (realSeqs.isEmpty()) {
                return -1;
            }
            int from = shuffles.getOrDefault(SHUFFLE_USED_KEY + seat, -1) + 1;
            int near = from < realSeqs.size() ? from : 0;
            for (int i = near; i < realSeqs.size(); i++) {
                if (Math.abs(realSeqs.get(i) - atSeq) < Math.abs(realSeqs.get(near) - atSeq)) {
                    near = i;
                }
            }
            return realSeqs.get(near);
        }
        return k < realSeqs.size() ? realSeqs.get(k) : -1;
    }

    /**
     * Protocol 26: the shadow's session re-issues a shuffled library's IDs as the real game did. The real shuffle is
     * chosen here, before the shadow's event (its number is not known yet: the last one plus one stands in), and kept
     * for that event. With the hidden state at hand (verification 1), each new ID's identity goes with it.
     */
    ForgeGameSession.ShufflePlan recordedShuffle(int seat) {
        if (shadowGame.live != null) {
            shadowGame.extendRecord();
        }
        int k = shuffles.getOrDefault(seat, 0);
        long realSeq = chooseRealShuffle(seat, shadowGame.lastShadowSeq + 1, k);
        if (realSeq < 0) {
            return null;
        }
        Event real = shadowGame.rec.events.get(realSeq);
        if (real == null || real.getBodyCase() != Event.BodyCase.LIBRARY_SHUFFLED) {
            return null;
        }
        plannedShuffle.put(seat, realSeq);
        Map<Long, Integer> rank = new java.util.HashMap<>();
        if (!shadowGame.beliefSamples) {
            PrivilegedRecord p = shadowGame.rec.privilegedAt(realSeq); // recorded right after the shuffle, with the new IDs
            if (p != null) {
                List<Long> created = p.getPrivileged().getCreationOrderList();
                for (int i = 0; i < created.size(); i++) {
                    rank.putIfAbsent(created.get(i), i);
                }
            }
        }
        return new ForgeGameSession.ShufflePlan(real.getLibraryShuffled(), rank);
    }

    /** Verification ①: after a shuffle, the shadow library takes the real order (from the privileged record). */
    void reorderLibrary(int seat, long seq) {
        PrivilegedRecord p = shadowGame.rec.privilegedAt(seq);
        if (p == null) {
            shadowGame.sample(shadowGame.result.samples, "shuffle at seq " + seq + ": no hidden state recorded");
            return;
        }
        for (LibraryOrder lib : p.getPrivileged().getLibrariesList()) {
            if (lib.getSeat() != seat) {
                continue;
            }
            List<Card> order = new ArrayList<>();
            for (long id : lib.getIdsList()) {
                Card c = shadowGame.session.cardOf(id);
                if (c == null) {
                    shadowGame.sample(shadowGame.result.samples, "shuffle at seq " + seq + ": library card " + id + " unknown to the shadow");
                    return;
                }
                order.add(c);
            }
            Player owner = shadowGame.game.getRegisteredPlayers().get(seat);
            owner.getZone(ZoneType.Library).setCards(order);
        }
    }
}
