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
 * Which card is which in the shadow game: hidden cards are sampled, so a card the record shows (a reveal, a cost, a
 * candidate, a looked-at card) is given its real identity by trading identities with the card that holds it. Recovery
 * 1 puts shownIds back from the turn point and resets revealedThrough; pending reveals and effect-held cards are
 * kept.
 */
final class ShadowIdentity {
    private final ShadowGame shadowGame;

    ShadowIdentity(ShadowGame shadowGame) {
        this.shadowGame = shadowGame;
    }

    /** IDs whose identity the real game has shown the viewer (identity swaps never take these cards). */
    final Set<Long> shownIds = new java.util.HashSet<>();

    /**
     * Verification ②: a dig of the other seat that offered it no choice (Monumental Henge looking at five with no
     * historic card among them: no choice follows the looks in the record) had no qualifying card among the cards it
     * looked at. Sampled identities that would qualify are traded for hidden cards of the same owner that do not, so
     * that the shadow's dig offers no choice either. Done before the dig resolves (at a decision or turn start), never
     * inside it.
     */
    void noQualifyingDigs(int seat, long fromSeq) {
        List<Event> after = new ArrayList<>(shadowGame.rec.events.tailMap(fromSeq, false).values());
        for (int i = 0; i < after.size(); i++) {
            Event e = after.get(i);
            if (e.getBodyCase() != Event.BodyCase.ACTIVATE_ABILITY || e.getActivateAbility().getSeat() != seat) {
                continue;
            }
            var act = e.getActivateAbility();
            Card host = shadowGame.session.cardOf(act.getSourceId());
            if (host == null) {
                continue;
            }
            forge.game.spellability.SpellAbility dig = null;
            for (forge.game.spellability.SpellAbility sa : host.getSpellAbilities()) {
                if (sa.getApi() == forge.game.ability.ApiType.Dig && sa.hasParam("ChangeValid")
                        && act.getAbility().equals(shadowGame.keys.abilityKey(sa))) {
                    dig = sa;
                }
            }
            if (dig == null) {
                continue;
            }
            // its looks (the run of looked-at reveals of that library after it), and whether a choice of it follows
            List<Long> looked = new ArrayList<>();
            boolean chose = false;
            boolean looking = false;
            boolean over = false; // the record goes on past the looks (live, it may not have yet)
            for (int k = i + 1; k < after.size(); k++) {
                Event f = after.get(k);
                if (f.getBodyCase() == Event.BodyCase.CARD_REVEALED
                        && f.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                        && shadowGame.shadowLibrary.inLibraryOf(seat, f.getCardRevealed().getId())) {
                    looking = true;
                    looked.add(f.getCardRevealed().getId());
                    continue;
                }
                if (f.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE
                        && f.getResolutionChoice().getResolvingId() == act.getAbilityId()) {
                    chose = true;
                    break;
                }
                if (looking) {
                    // the looks are over: a choice of this dig would come next
                    if (f.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                        over = true;
                        break;
                    }
                }
            }
            if (looked.isEmpty() || chose || !over) {
                continue;
            }
            Player owner = shadowGame.game.getRegisteredPlayers().get(seat);
            String[] valid = dig.getParam("ChangeValid").split(",");
            Set<Long> locked = new java.util.HashSet<>(shownIds);
            locked.addAll(looked);
            for (long id : looked) {
                Card c = shadowGame.session.cardOf(id);
                if (c == null || shownIds.contains(id) || !c.isValid(valid, owner, host, dig)) {
                    continue;
                }
                // a hidden card of the owner that does not qualify, by its oracle identity
                List<Card> hidden = new ArrayList<>();
                owner.getCardsIn(ZoneType.Library).forEach(hidden::add);
                owner.getCardsIn(ZoneType.Hand).forEach(hidden::add);
                Set<String> tried = new java.util.HashSet<>();
                for (Card other : hidden) {
                    String oracle = shadowGame.keys.oracleId(other);
                    if (locked.contains(shadowGame.session.idOf(other)) || other.isValid(valid, owner, host, dig) || !tried.add(oracle)) {
                        continue;
                    }
                    if (shadowGame.session.swapIdentity(id, oracle, locked) > 0) {
                        shadowGame.result.identitySwaps++;
                        break;
                    }
                }
            }
        }
    }

    /**
     * Verification ②: the viewer's search of the other seat's hand and library for a name (Surgical Extraction) shows
     * every copy there is. In games 2 and 3 the 60 is sampled, and one with more copies than the search found offered
     * one the real request does not have, or asked a choice where the real search found nothing (gen1a 40-g2 D133,
     * 314-g2 D405, 176-g2 D119): the copies the record does not show go to the sideboard. Done before the spell resolves,
     * where the record already shows the search: live that is the turn replayed from its memento after the first
     * mismatch.
     */
    void searchedForName(int seat, long fromSeq) {
        if (!shadowGame.beliefSamples || shadowGame.game.getStack().isResolving()
                || shadowGame.shadowRecovery.startSnapshot.snapshot().getObservation().getMatch().getGameNumber() <= 1) {
            return;
        }
        List<Event> after = new ArrayList<>(shadowGame.rec.events.tailMap(fromSeq, false).values());
        for (int i = 0; i < after.size(); i++) {
            Event e = after.get(i);
            if (e.getBodyCase() != Event.BodyCase.CAST_SPELL || e.getCastSpell().getSeat() != shadowGame.viewer
                    || e.getCastSpell().getTargetsCount() != 1) {
                continue;
            }
            Card spell = shadowGame.session.cardOf(e.getCastSpell().getCardId());
            if (spell == null || !searchesForName(spell)) {
                continue;
            }
            long spellId = e.getCastSpell().getSpellId();
            long targetId = e.getCastSpell().getTargets(0).getEntityId();
            String oracle = null; // of the target, once the spell has exiled it
            int owner = -1;
            Set<Long> named = new java.util.HashSet<>(); // objects the record shows as that card
            boolean searched = false;
            boolean over = false;
            long last = e.getSeq();
            for (int k = i + 1; k < after.size() && !over; k++) {
                Event f = after.get(k);
                last = f.getSeq();
                if (f.getBodyCase() == Event.BodyCase.ZONE_MOVE) {
                    var m = f.getZoneMove();
                    if (m.getPrevId() == targetId && m.getTo() == magicdosa.protocol.v1.Zone.ZONE_EXILE) {
                        oracle = m.getOracleId();
                        owner = m.getOwnerSeat();
                    }
                    over = m.getPrevId() == spellId;
                } else if (f.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE && f.getResolutionChoice().getResolvingId() == spellId) {
                    searched = true;
                }
            }
            if (!over) {
                // live, inside the search: our own choice among what it found is the newest request
                DecisionRequest pending = shadowGame.live == null ? null : shadowGame.live.pending();
                over = pending != null && pending.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                    && pending.getContext().getSourceId() == spellId && pending.getCandidatesList().stream()
                        .anyMatch(c -> shadowGame.shadowLibrary.inLibraryOf(seat, c.getCardId()));
            }
            if (!over || !searched || oracle == null || oracle.isEmpty() || owner != seat) {
                continue;
            }
            for (Event f : shadowGame.rec.events.subMap(fromSeq, false, last, true).values()) {
                if (f.getBodyCase() == Event.BodyCase.CARD_REVEALED && oracle.equals(f.getCardRevealed().getOracleId())) {
                    named.add(f.getCardRevealed().getId());
                } else if (f.getBodyCase() == Event.BodyCase.ZONE_MOVE && oracle.equals(f.getZoneMove().getOracleId())) {
                    named.add(f.getZoneMove().getPrevId());
                }
            }
            int unplaced = 0; // shown under an ID the shadow has not given yet (a shuffle before the search)
            for (long id : named) {
                Card c = shadowGame.session.cardOf(id);
                if (c == null) {
                    unplaced++;
                } else if (c.isInZone(ZoneType.Library) || c.isInZone(ZoneType.Hand)) {
                    identity(id, oracle, false);
                }
            }
            Player p = shadowGame.game.getRegisteredPlayers().get(seat);
            List<Card> hidden = new ArrayList<>();
            p.getCardsIn(ZoneType.Library).forEach(hidden::add);
            p.getCardsIn(ZoneType.Hand).forEach(hidden::add);
            for (Card c : hidden) {
                long id = shadowGame.session.idOf(c);
                if (!oracle.equals(shadowGame.keys.oracleId(c)) || named.contains(id) || shownIds.contains(id)) {
                    continue;
                }
                if (unplaced > 0) {
                    unplaced--;
                } else if (shadowGame.session.outOfSixty(id)) {
                    shadowGame.result.sixtyChanges++;
                }
            }
        }
    }

    /** Whether the spell searches a library for the cards named like its target. */
    private static boolean searchesForName(Card spell) {
        for (forge.game.spellability.SpellAbility sa : spell.getSpellAbilities()) {
            for (forge.game.spellability.SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.getApi() == forge.game.ability.ApiType.ChangeZone && "Library".equals(s.getParam("Origin"))
                        && s.hasParam("ChangeType") && s.getParam("ChangeType").contains("sameName")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Verification ②: the cards a recorded cost uses (a card exiled from hand for evoke, a discarded card) are the
     * cards their move shows right after.
     */
    void costIdentities(long seq, List<Long> costIds) {
        for (long id : costIds) {
            for (Event m : shadowGame.rec.events.tailMap(seq, false).headMap(seq + 40).values()) {
                if (m.getBodyCase() == Event.BodyCase.ZONE_MOVE && m.getZoneMove().getPrevId() == id) {
                    identity(id, m.getZoneMove().getOracleId());
                    break;
                }
            }
        }
    }

    /** Verification ②: the object {@code id} is {@code oracle} (shown by the real game); swap if the sample says otherwise. */
    boolean identity(long id, String oracle) {
        return identity(id, oracle, true);
    }

    boolean identity(long id, String oracle, boolean sync) {
        return identity(id, oracle, sync, false);
    }

    boolean identity(long id, String oracle, boolean sync, boolean sameZoneOnly) {
        return identity(id, oracle, sync, sameZoneOnly, Set.of(), Set.of());
    }

    /**
     * {@code unlocked}: shown IDs that may still trade identities here; {@code alsoLocked}: other IDs that may not (see
     * {@link #libraryGroup}).
     */
    boolean identity(long id, String oracle, boolean sync, boolean sameZoneOnly, Set<Long> unlocked, Set<Long> alsoLocked) {
        if (oracle.isEmpty()) {
            return false;
        }
        // the opponent's 60 is itself a sample in games 2 and 3: a card it left out comes in from the sideboard
        Card owner = shadowGame.session.cardOf(id);
        boolean sampledSixty = shadowGame.shadowRecovery.startSnapshot.snapshot().getObservation().getMatch().getGameNumber() > 1
            && owner != null && shadowGame.game.getRegisteredPlayers().indexOf(owner.getOwner()) != shadowGame.viewer;
        // a card the resolving effect holds (a discard's chosen card) is no swap partner either: it would leave its
        // ID to the card it trades with, and the effect would then move the card it holds under the other's ID (seen
        // live: Geier Reach Sanitarium discarding the card a later cast needs)
        Set<Long> locked = shownIds;
        if (!heldByEffect.isEmpty() && shadowGame.game.getStack().isResolving() || !unlocked.isEmpty() || !alsoLocked.isEmpty()) {
            locked = new java.util.HashSet<>(shownIds);
            locked.removeAll(unlocked);
            locked.addAll(alsoLocked);
            if (shadowGame.game.getStack().isResolving()) {
                locked.addAll(heldByEffect);
            }
        }
        int r = shadowGame.session.swapIdentity(id, oracle, locked, sync, sampledSixty, sameZoneOnly);
        if (r == 2) {
            shadowGame.result.sixtyChanges++;
        }
        shownIds.add(id);
        if (r > 0) {
            shadowGame.result.identitySwaps++;
        } else if (r < 0) {
            shadowGame.result.identitySwapFailures++;
            Card a = shadowGame.session.cardOf(id);
            StringBuilder where = new StringBuilder();
            if (a != null) {
                for (Card c : a.getOwner().getAllCards()) {
                    if (oracle.equals(shadowGame.keys.oracleId(c))) {
                        long cid = shadowGame.session.idOf(c);
                        where.append(" ").append(cid).append("@").append(c.getZone() == null ? "-" : c.getZone().getZoneType())
                            .append(shownIds.contains(cid) ? "(shown)" : "");
                    }
                }
            }
            shadowGame.sample(shadowGame.result.samples, "identity swap failed: " + id + " is " + oracle + " (the shadow's card there: "
                + (a == null ? "none" : a + " in " + a.getZone()) + "), cards of it:" + where);
        }
        return r > 0;
    }

    /**
     * Verification ②: the viewer looks through its library when it searches it, and the real request names the library
     * objects that qualify. Where the sample gave the qualifying identities to other library objects, those identities
     * move to the objects the real request names (which real object is which of them is not known: in candidate
     * order; the move that follows shows it). True when an identity was swapped.
     */
    boolean searchIdentities(DecisionRequest real, DecisionRequest shadow) {
        List<Long> r = libraryCandidates(real), s = libraryCandidates(shadow);
        List<Long> missing = new ArrayList<>(r), extra = new ArrayList<>(s);
        missing.removeAll(s);
        extra.removeAll(r);
        if (missing.isEmpty() && !extra.isEmpty()) {
            return lookedAtIdentities(s, extra);
        }
        if (missing.isEmpty() || missing.size() != extra.size()) {
            return false;
        }
        boolean changed = false;
        for (int i = 0; i < missing.size(); i++) {
            Card c = shadowGame.session.cardOf(extra.get(i));
            String oracle = c == null ? null : shadowGame.keys.oracleId(c);
            if (oracle != null) {
                changed |= guessedIdentity(missing.get(i), oracle);
            }
        }
        return changed;
    }

    /**
     * Verification ②: the viewer looks at its top cards and the real request offers fewer of them than the shadow
     * (Narset, Consult the Star Charts: the ones that qualify). A shadow candidate the real game does not offer does
     * not qualify: it takes the identity of a looked-at card that does not qualify in the shadow either, swapped from
     * deeper in the library (the looked-at cards are kept out of the swap). True when an identity was swapped.
     */
    private boolean lookedAtIdentities(List<Long> shadowCandidates, List<Long> extra) {
        List<Card> lib = new ArrayList<>();
        shadowGame.game.getRegisteredPlayers().get(shadowGame.viewer).getCardsIn(ZoneType.Library).forEach(lib::add);
        int deepest = -1;
        for (int i = 0; i < lib.size(); i++) {
            if (shadowCandidates.contains(shadowGame.session.idOf(lib.get(i)))) {
                deepest = i;
            }
        }
        if (deepest < 0) {
            return false;
        }
        List<Long> window = new ArrayList<>();
        List<String> ineligible = new ArrayList<>();
        for (int i = 0; i <= deepest; i++) {
            long id = shadowGame.session.idOf(lib.get(i));
            window.add(id);
            String o = shadowGame.keys.oracleId(lib.get(i));
            if (!shadowCandidates.contains(id) && o != null && !ineligible.contains(o)) {
                ineligible.add(o);
            }
        }
        if (ineligible.isEmpty()) {
            return false;
        }
        List<Long> added = new ArrayList<>();
        for (long id : window) {
            if (shownIds.add(id)) {
                added.add(id);
            }
        }
        boolean changed = false;
        try {
            for (long e : extra) {
                shownIds.remove(e);
                for (String o : ineligible) {
                    if (guessedIdentity(e, o)) {
                        changed = true;
                        break;
                    }
                }
            }
        } finally {
            shownIds.removeAll(added);
        }
        return changed;
    }

    /**
     * Verification ②: a shadow candidate among the viewer's library cards that the real request does not offer still
     * qualifies after {@link #lookedAtIdentities} (no looked-at card was there to lend an identity): identities from
     * deeper in the library are tried one by one, the shadow's own request telling whether the card still qualifies.
     */
    DecisionRequest notQualifying(DecisionRequest real, DecisionRequest request) {
        List<Long> r = libraryCandidates(real);
        List<Long> extra = new ArrayList<>(libraryCandidates(request));
        extra.removeAll(r);
        if (extra.isEmpty() || !r.containsAll(libraryCandidates(request).stream().filter(r::contains).toList())
                || !libraryCandidates(request).containsAll(r)) {
            return request;
        }
        List<Card> lib = new ArrayList<>();
        shadowGame.game.getRegisteredPlayers().get(shadowGame.viewer).getCardsIn(ZoneType.Library).forEach(lib::add);
        for (long e : extra) {
            Set<String> tried = new java.util.HashSet<>();
            Card ce = shadowGame.session.cardOf(e);
            if (ce != null) {
                tried.add(shadowGame.keys.oracleId(ce));
            }
            for (int li = 0; li < lib.size(); li++) {
                Card c = lib.get(li);
                long id = shadowGame.session.idOf(c);
                String o = shadowGame.keys.oracleId(c);
                if (li < 8 || id == e || r.contains(id) || o == null || !tried.add(o) || tried.size() > 12) {
                    continue;
                }
                // the cards looked at stay where they are: the top of the library (8 cards at least) is kept out of
                // the swap, so the identity comes from below it
                List<Long> keep = new ArrayList<>(r);
                for (int t = 0; t < Math.min(8, lib.size()); t++) {
                    keep.add(shadowGame.session.idOf(lib.get(t)));
                }
                List<Long> added = new ArrayList<>();
                for (long k : keep) {
                    if (k != e && shownIds.add(k)) {
                        added.add(k);
                    }
                }
                shownIds.remove(e);
                boolean swapped;
                try {
                    swapped = guessedIdentity(e, o);
                } finally {
                    shownIds.removeAll(added);
                }
                if (swapped) {
                    request = shadowGame.session.reask(request);
                    if (!libraryCandidates(request).contains(e)) {
                        break;
                    }
                }
            }
        }
        return request;
    }

    /** The candidates of a choice that are objects in the viewer's library (by the request's observation). */
    private List<Long> libraryCandidates(DecisionRequest q) {
        Set<Long> inLibrary = new java.util.HashSet<>();
        for (var g : q.getObservation().getObjectsList()) {
            if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOwnerSeat() == shadowGame.viewer) {
                inLibrary.add(g.getId());
            }
        }
        List<Long> out = new ArrayList<>();
        for (var c : q.getCandidatesList()) {
            long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
            if (inLibrary.contains(id)) {
                out.add(id);
            }
        }
        return out;
    }

    /**
     * A guessed identity (a search or a look that names which objects qualify, not which identity each has): taken
     * like a shown one, but not locked, so a later real reveal can still move it.
     */
    private boolean guessedIdentity(long id, String oracle) {
        boolean wasShown = shownIds.contains(id);
        boolean r = identity(id, oracle, false);
        if (!wasShown) {
            shownIds.remove(id);
        }
        return r;
    }

    /**
     * The library cards the viewer's observation names trade identities among themselves only: shown cards put into a
     * library in a random order (Endurance: "puts all the cards from their graveyard on the bottom of their library in
     * a random order") are named by the real moves, but the shadow's own random order gave the new IDs to other cards
     * of the group, all of them shown and so locked (G5, error-sweep-1205: efyawgmoth-0-g2 D39, efyawgmoth-2-g1 D27).
     * The hidden library cards stay out of it (a trade with one would show it). Both verifications; true when a card
     * was swapped.
     */
    /** A card that moves face up from a public zone into a library (its identity is shown by the move). */
    static boolean shownIntoLibrary(magicdosa.protocol.v1.ZoneMove m) {
        return m.getTo() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && !m.getOracleId().isEmpty()
            && m.getFrom() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY && m.getFrom() != magicdosa.protocol.v1.Zone.ZONE_HAND;
    }

    boolean libraryGroup(magicdosa.protocol.v1.Observation o) {
        Set<Long> group = new java.util.HashSet<>();
        Set<Long> hidden = new java.util.HashSet<>();
        for (var g : o.getObjectsList()) {
            if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && !g.getToken()) {
                (g.getOracleId().isEmpty() ? hidden : group).add(g.getId());
            }
        }
        boolean changed = false;
        for (var g : o.getObjectsList()) {
            if (group.contains(g.getId())) {
                Card c = shadowGame.session.cardOf(g.getId());
                if (c != null && !g.getOracleId().equals(shadowGame.keys.oracleId(c))) {
                    // only the group's cards whose identity is still wrong trade: a shown card that already is what the
                    // observation says keeps it. Unlocked, the first card of the identity from the top took it, a card
                    // looked at earlier (Birthing Ritual's) and right, which then had to take another's (Yawgmoth mirror
                    // m4-g1 turn 17, 2026-12-09: Endurance's cards, then three looked-at ones that no swap could
                    // set right, L2 oracle_id and search skipped)
                    Set<Long> settled = settled(o, group);
                    Set<Long> open = new java.util.HashSet<>(group);
                    open.removeAll(settled);
                    Set<Long> closed = new java.util.HashSet<>(hidden);
                    closed.addAll(settled);
                    changed |= identity(g.getId(), g.getOracleId(), true, true, open, closed);
                }
            }
        }
        return changed;
    }

    /** The group's objects the shadow already holds as the observation shows them. */
    private Set<Long> settled(magicdosa.protocol.v1.Observation o, Set<Long> group) {
        Set<Long> out = new java.util.HashSet<>();
        for (var g : o.getObjectsList()) {
            if (group.contains(g.getId())) {
                Card c = shadowGame.session.cardOf(g.getId());
                if (c != null && g.getOracleId().equals(shadowGame.keys.oracleId(c))) {
                    out.add(g.getId());
                }
            }
        }
        return out;
    }

    /** Verification ②: every identity the viewer's observation shows is taken; true when a card was swapped. */
    boolean reconcile(magicdosa.protocol.v1.Observation o) {
        for (var g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty() && !g.getToken()) {
                shownIds.add(g.getId());
            }
        }
        boolean changed = libraryGroup(o);
        for (var g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty() && !g.getToken()) {
                changed |= identity(g.getId(), g.getOracleId());
            }
        }
        return changed;
    }

    /**
     * Verification ②: the identities the real game shows before our next decision are taken now, before the action
     * just answered starts to use the cards (Ancient Stirrings takes the top five before it shows them: a swap after
     * that would move the cards it holds to other IDs). The cards are where the real game says at this point.
     */
    /** Set by a rebuild in verification ②: the reveals up to the first decision are taken once the record cursor is set. */
    long revealsAheadAfterRebuild = -1;

    void revealsAhead(long fromSeq) {
        long to = Long.MAX_VALUE;
        if (shadowGame.decisionIdx < shadowGame.rec.decisions.size()) {
            to = shadowGame.rec.decisions.get(shadowGame.decisionIdx).record().getRequest().getAppliedSeq();
        }
        // not past the next turn start: its comparison sees the state of then, and a card the other seat shows later
        // would already be seen there (final four-deck test 12-14 cover3 c3-3-3-g1 seat 0: after its last decision in
        // turn 9 the reveals ran to the end of the record, and the other seat's hand cards shown in turn 10's main phase
        // were seen at turn 10 start); the turn start takes the reveals after it (ShadowGame's turn-start comparison)
        for (GameRecord.Snapshot s : shadowGame.rec.snapshots) {
            long at = s.snapshot().getSeq();
            if (at > fromSeq && at < to) {
                to = at;
                break;
            }
        }
        // live, the record had only reached the decision itself the last time: the reveals after it come in now
        revealsBetween(revealedThrough >= 0 ? Math.min(fromSeq, revealedThrough) : fromSeq, to);
    }

    /** The real events up to which the reveals were taken (live: the record may not have reached the next decision). */
    long revealedThrough = -1;

    /** The reveals of the real events after {@code fromSeq} up to {@code to}, taken now. */
    void revealsBetween(long fromSeq, long to) {
        if (!shadowGame.rec.events.isEmpty()) {
            revealedThrough = Math.max(revealedThrough, Math.min(to, shadowGame.rec.events.lastKey()));
        }
        Set<Long> looked = new java.util.HashSet<>();
        for (Event r : shadowGame.rec.events.subMap(fromSeq, false, to, true).values()) {
            if (r.getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                if (r.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                        && r.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT) {
                    looked.add(r.getCardRevealed().getId());
                }
                pendingReveals.add(r.getCardRevealed());
            } else if (r.getBodyCase() == Event.BodyCase.ZONE_MOVE && !r.getZoneMove().getOracleId().isEmpty()
                    && (r.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                        || r.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_HAND)) {
                // a card leaving a hidden zone face up (milled, surveilled, discarded, searched for): its identity is
                // taken before the effect that moves it starts holding the cards it looks at
                pendingReveals.add(magicdosa.protocol.v1.CardRevealed.newBuilder().setId(r.getZoneMove().getPrevId())
                    .setOracleId(r.getZoneMove().getOracleId()).build());
            }
        }
        if (shadowGame.beliefSamples && !shadowGame.game.getStack().isResolving()) {
            // the library cards the real game looks at next (a dig's top cards), before the effect here takes its
            // own: where the sampled order put another card of the same unknown order there, the two trade places
            // with their IDs (ForgeGameSession#lookedAtFirst)
            shadowGame.result.libraryReorders += shadowGame.session.lookedAtFirst(looked);
        }
        applyPendingReveals(true);
    }

    /** Reveals of the real game taken ahead whose card the shadow has not made yet (a card a mulligan draws later). */
    final List<magicdosa.protocol.v1.CardRevealed> pendingReveals = new ArrayList<>();
    /**
     * Hidden cards the resolving effect holds: the other seat chose them in a recorded choice (a discard) before the
     * live record showed what they are. Their reveal waits until the effect has moved them (a swap now would give the
     * chosen ID to another object while the effect moves the one it holds); the moved card then takes the identity.
     */
    final Set<Long> heldByEffect = new java.util.HashSet<>();

    void applyPendingReveals(boolean sync) {
        if (!sync && shadowGame.game.getStack().isResolving()) {
            // not on the shadow's own events inside an effect: a card the effect has just moved (Consult the Star
            // Charts' card put into hand) may be swapped with one the effect still holds (its other dug cards), which
            // the effect then moves on. The reveals wait for the next event after the resolution, or for a decision
            // the effect asks (a search's choice needs them then).
            return;
        }
        if (!shadowGame.game.getStack().isResolving()) {
            heldByEffect.clear();
        }
        for (var it = pendingReveals.iterator(); it.hasNext(); ) {
            var r = it.next();
            if (shadowGame.session.cardOf(r.getId()) == null) {
                continue;
            }
            if (shadowGame.game.getStack().isResolving()) {
                if (heldByEffect.contains(r.getId())) {
                    continue;
                }
                // inside an effect only within the card's own zone: the effect may hold the card (a discard's chosen
                // card, seen live: Geier Reach Sanitarium discarding a card swapped away into the library); a trade
                // with another zone waits until the effect is over (the moved card's own reveal then trades it)
                identity(r.getId(), r.getOracleId(), sync, true);
                Card now = shadowGame.session.cardOf(r.getId());
                if (now != null && !r.getOracleId().isEmpty() && !r.getOracleId().equals(shadowGame.keys.oracleId(now))) {
                    continue;
                }
                it.remove();
            } else {
                it.remove();
                identity(r.getId(), r.getOracleId(), sync);
            }
            Card c = shadowGame.session.cardOf(r.getId());
            // the other seat's card the real game showed the viewer (an opening-hand reveal the shadow did not make);
            // the viewer's own cards it sees anyway (marking them ahead would only drop the shadow's own reveal)
            if (r.getRevealedToSeatsList().contains(shadowGame.viewer) && c != null
                    && shadowGame.game.getRegisteredPlayers().indexOf(c.getOwner()) != shadowGame.viewer) {
                shadowGame.session.markSeen(r.getId());
            }
        }
    }
}
