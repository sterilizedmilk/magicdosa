package magicdosa.adapter.forge;

import com.google.common.eventbus.Subscribe;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.GameOutcome;
import forge.game.card.Card;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCardCounters;
import forge.game.event.GameEventCardDamaged;
import forge.game.event.GameEventCardTapped;
import forge.game.event.GameEventDayTimeChanged;
import forge.game.event.GameEventGameStarted;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventPlayerCounters;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventPlayerLivesChanged;
import forge.game.event.GameEventPlayerPoisoned;
import forge.game.event.GameEventManaPool;
import forge.game.event.GameEventScry;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventSurveil;
import forge.game.event.EventValueChangeType;
import forge.game.player.GameLossReason;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventTurnBegan;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.MagicStack;
import forge.game.zone.ZoneType;
import magicdosa.protocol.Versions;
import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.AbilityTriggered;
import magicdosa.protocol.v1.ActivateAbility;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.CardRevealed;
import magicdosa.protocol.v1.CastSpell;
import magicdosa.protocol.v1.Counter;
import magicdosa.protocol.v1.CountersChanged;
import magicdosa.protocol.v1.DamageDealt;
import magicdosa.protocol.v1.DayNight;
import magicdosa.protocol.v1.DayNightChanged;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.DeclareAttackers;
import magicdosa.protocol.v1.DeclareBlockers;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.FallbackReason;
import magicdosa.protocol.v1.GameAborted;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.BundleEnd;
import magicdosa.protocol.v1.StepBundle;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LibraryShuffled;
import magicdosa.protocol.v1.LifeChanged;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ManaAbilityUse;
import magicdosa.protocol.v1.ManaPayment;
import magicdosa.protocol.v1.ManaUnit;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.ObjectCreated;
import magicdosa.protocol.v1.ObjectCreatedKind;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.OpponentDecision;
import magicdosa.protocol.v1.PlayLand;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.Rejection;
import magicdosa.protocol.v1.ChoiceValue;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.ResolutionChoice;
import magicdosa.protocol.v1.RevealReason;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.TapChanged;
import magicdosa.protocol.v1.ActivateManaAbility;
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
import magicdosa.protocol.v1.TriggeredAbilityRemoved;
import magicdosa.protocol.v1.TriggeredAbilityStacked;
import magicdosa.protocol.v1.TurnStartSnapshot;
import magicdosa.protocol.v1.ZoneMove;
import magicdosa.protocol.v1.Candidate;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * One real Forge game as seen through the protocol: entity IDs, the per-seat event streams, turn-start snapshots,
 * decision requests and the game log (design: forge-adapter 설계; protocol 사건 스트림). Subscribed to the game's event
 * bus; everything runs on the game thread.
 *
 * Streams exist only for agent seats (Q10). Hidden information goes only into the log and, in training mode, into
 * {@link GameOver} at the end (Q11).
 */
public final class ForgeGameSession {
    /** Result of asking agent-core: the response, or why there is none. */
    /**
     * The steps of one choice asked one request at a time because each pick changes the next candidates (Q18: mana
     * payment, sideboarding). The first asked step's decision ID names it; {@link #endBundle} logs its end.
     */
    static final class Bundle {
        long id;
        int steps;
    }

    /** Closes a bundle that asked at least one step. {@code completed}: it ended by its own rule (paid, done, stop). */
    void endBundle(Bundle bundle, boolean completed) {
        if (bundle.steps == 0) {
            return;
        }
        log.write(LogRecord.newBuilder().setBundleEnd(BundleEnd.newBuilder().setId(bundle.id).setSteps(bundle.steps)
            .setCompleted(completed)).build());
        if (!completed) {
            stats.note("bundle cut short: " + bundle.id);
        }
    }

    /** {@code delegate}: the client handed the decision to Forge AI of this game (see {@link DelegatingClient}). */
    record Asked(DecisionRequest request, DecisionResponse response, FallbackReason failure, boolean delegate) {
        Asked(DecisionRequest request, DecisionResponse response, FallbackReason failure) {
            this(request, response, failure, false);
        }

        boolean ok() {
            return failure == null && !delegate;
        }
    }

    private final Game game;
    private final String matchId;
    private final int gameNumber;
    private final List<Deck> registeredDecks;
    private final int[] gamesWon;
    private final Set<Integer> agentSeats;
    private final DecisionClient client;
    private final CardKeys keys;
    private final LogSink log;
    private PriorityCheck priorityCheck = PriorityCheck.NONE;
    private final Mode mode;
    private final String gameId;
    /**
     * The protocol of the record a shadow session replays (0: the current one, a live game). A record from before
     * protocol 34 never asked payUnlessCost: its seat paid such a cost unasked, so replaying it pays the same way.
     */
    private volatile int recordProtocol;

    /** The protocol of the record this (shadow) session replays; 0 or the current one for a live game. */
    public void recordProtocol(int protocol) {
        this.recordProtocol = protocol;
    }

    /** The protocol of the replayed record (0: a live game), for a search copy of this session to take over. */
    public int recordProtocol() {
        return recordProtocol;
    }

    /** Whether the agent seat asks payUnlessCost (protocol 34): not when replaying an older record. */
    public boolean asksUnlessCost() {
        return recordProtocol == 0 || recordProtocol >= UNLESS_COST_PROTOCOL;
    }

    /**
     * Whether optional costs are asked once per cast (protocol 38, audit R2): not while the seat's abilities are listed
     * and never for a cost the ability already carries. A record from before asked them while listing too.
     */
    public boolean optionalCostsOnceOnly() {
        return recordProtocol == 0 || recordProtocol >= OPTIONAL_COSTS_ONCE_PROTOCOL;
    }

    /** The protocol from which optional costs are asked once per cast (audit R2). */
    public static final int OPTIONAL_COSTS_ONCE_PROTOCOL = 38;

    /** The protocol that made a non-mana unless cost a decision (payUnlessCost). */
    public static final int UNLESS_COST_PROTOCOL = 34;

    /** The session seed, kept for {@link #requestSeed}: never sent. */
    private final long sessionSeed;

    private final EntityIds ids = new EntityIds();
    private final ObservationBuilder observations = new ObservationBuilder(this);
    private final GameFacts facts = new GameFacts(this);
    /** Who has seen each object, by entity ID (Q10: an object seen by a new seat is reported to every stream). */
    private final Map<Long, Set<Integer>> seers = new HashMap<>();
    /** Set by Forge's "mana pool cleared" event: the next pool change is the pool emptying. */
    private boolean poolsCleared;
    /** Per seat, the cards it just arranged (scry, surveil), for the LibraryArranged event of its own stream. */
    private final Map<Integer, List<Card>> arrangedBy = new HashMap<>();
    private final Map<Integer, Long> seq = new HashMap<>();
    private final Map<Integer, Set<Long>> visibleIds = new HashMap<>();
    private final Map<Integer, Integer> mulligans = new HashMap<>();
    private final List<PrivilegedRecord> privileged = new ArrayList<>();
    private final Set<Integer> movedInLastSync = new HashSet<>();
    /**
     * Cards moved inside their own library since the last sync, in order, with the end each went to (1 top, -1 bottom,
     * 0 neither). Forge's Dig puts the cards it does not take on the bottom this way: the same object, no new ID.
     */
    private final List<Map.Entry<Card, Integer>> withinLibrary = new ArrayList<>();
    /** During an action: each moved card's ID from before the action began (Forge card ID -> entity ID). */
    private final Map<Integer, Long> idsAtActionStart = new HashMap<>();
    private long decisions;
    private int snapshotTurn = -1;
    private final DecisionStats stats = new DecisionStats();
    /** Per agent seat: the opponents' cards (Forge card id -> oracle_id) it saw in this game. */
    private final Map<Integer, Map<Integer, String>> seenOpponentCards = new HashMap<>();
    private Map<Integer, Map<String, Integer>> seenInEarlierGames = Map.of();

    /**
     * Forge fires no event when an ability triggers: triggered abilities wait in the stack's simultaneous-entry list
     * until a player would receive priority. The list is private; it is only read here, never changed.
     */
    private static final Field SIMULTANEOUS_ENTRIES;

    static {
        try {
            SIMULTANEOUS_ENTRIES = MagicStack.class.getDeclaredField("simultaneousStackEntryList");
            SIMULTANEOUS_ENTRIES.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Triggered abilities that triggered and are not on the stack yet, by ID. */
    private final Map<Long, SpellAbility> waitingTriggers = new LinkedHashMap<>();
    private final Map<Long, Long> triggerSources = new HashMap<>();
    /** Forge SpellAbility ids a controller is putting on the stack right now (out of the waiting list, not stacked yet). */
    private final Map<Integer, SpellAbility> beingStacked = new LinkedHashMap<>();
    /** While a controller plays something, state changes wait here until its action event is out (see events.proto). */
    private int actionDepth;
    /** An action event was emitted since the outermost action began. */
    private boolean actionEventSeen;
    private final List<Event.Builder> deferred = new ArrayList<>();
    /** The player who goes first, from the game start on (Forge sets its starting player only after mulligans). */
    private Player firstPlayer;
    /** The legal-action skip check's counts ({@code -Dmagicdosa.check.legalActionsSkip=true}), else empty. */
    public static String legalActionsSkipCheckLine() {
        return PriorityWindow.skipCheckLine();
    }

    /** See {@link #quiet()}. */
    private boolean quiet;

    /**
     * From now on nothing is streamed or observed: no events, reveals, facts, observations or turn-start snapshots
     * are built, and requests carry no observation. Entity, ability and trigger IDs are still issued as before, so
     * candidates stay what they were. For a search copy whose remaining decisions all go to Forge AI (a rollout): its
     * client discards the stream and never reads the observation. Cannot be undone.
     */
    public void quiet() {
        quiet = true;
    }

    /** Whether {@link #quiet()} was called. */
    boolean isQuiet() {
        return quiet;
    }

    /** See {@link #stopListening()}. */
    private boolean deaf;

    /**
     * From now on the game's events are ignored (Forge has no way to unsubscribe). For a search copy whose players
     * were handed to plain Forge AI controllers: nothing asks this session again, so its IDs need not follow the game.
     * Cannot be undone.
     */
    public void stopListening() {
        quiet = true;
        deaf = true;
    }

    public ForgeGameSession(Game game, String matchId, int gameNumber, List<Deck> registeredDecks, int[] gamesWon,
                            Set<Integer> agentSeats, DecisionClient client, CardKeys keys, LogSink log, Mode mode,
                            long seed) {
        this.game = game;
        this.matchId = matchId;
        this.gameNumber = gameNumber;
        this.registeredDecks = registeredDecks;
        this.gamesWon = gamesWon;
        // in seat order: every per-viewer loop (event streams, snapshots, privileged records, the header's seats) runs
        // the same way in every JVM (Set.copyOf's order is randomised per JVM start: the log's record order and
        // header agent_seats changed between runs of the same seed, check (i) 2026-12-03)
        this.agentSeats = java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(agentSeats));
        this.client = client;
        this.keys = keys;
        this.log = log;
        this.mode = mode;
        this.gameId = matchId + "-g" + gameNumber;
        this.sessionSeed = seed;
        ids.salt(entityOrderSalt(seed));
        for (int s : agentSeats) {
            seq.put(s, 0L);
            visibleIds.put(s, new HashSet<>());
        }
    }

    /** Handshake and log header; call before the game starts. Throws when agent-core refuses the game. */
    public void start(String engineVersion, List<String> playerKinds, long gameSeed) throws Exception {
        engineVersion = engineVersion + " " + ForgeAiProfile.describe(); // e.g. "forge@87cb532 ai:mulligan=classic"
        Hello hello = Hello.newBuilder()
            .setProtocolVersion(Versions.PROTOCOL).setAdapter("forge-adapter").setEngineVersion(engineVersion)
            .setGameId(gameId).setMode(mode).addAllAgentSeats(agentSeats).setMatchId(matchId).setGameNumber(gameNumber)
            .build();
        HelloReply reply = client.hello(hello);
        if (!reply.getAccepted()) {
            throw new IllegalStateException("agent-core refused the game: " + reply.getReason());
        }
        if (reply.getProtocolVersion() != Versions.PROTOCOL) {
            // design (버전): a game does not start when a version differs
            throw new IllegalStateException("agent-core has protocol version " + reply.getProtocolVersion()
                + ", the adapter " + Versions.PROTOCOL);
        }
        LogHeader.Builder h = LogHeader.newBuilder()
            .setProtocolVersion(Versions.PROTOCOL).setEncoderVersion(reply.getEncoderVersion())
            .setModelVersion(reply.getModelVersion()).setAdapter("forge-adapter").setEngineVersion(engineVersion)
            .setMode(mode).setMatchId(matchId).setGameId(gameId).setGameNumber(gameNumber).setGameSeed(gameSeed)
            .addAllPlayerKinds(playerKinds).addAllAgentSeats(agentSeats);
        for (int s = 0; s < seatCount(); s++) {
            h.addPlayers(observations.matchContext(s).getPlayers(s));
        }
        log.write(LogRecord.newBuilder().setHeader(h).build());
        game.subscribeToEvents(this);
    }

    /**
     * Search (agent-core, phase 3): this session translates a copy of a game made for one simulation. No handshake and
     * no log; both seats' requests go to the session's client (the search's tree-lookup client).
     */
    public void attachToCopy() {
        game.subscribeToEvents(this);
        copyOnly = true;
    }

    /**
     * {@link #attachToCopy()}: a search copy's log, snapshots and game end are thrown away, so a request records no hidden
     * state ({@link #recordPrivileged}: its {@link #visible} checks, the only state it touches, were made just before by
     * {@link #syncZones()} for the same seats and cards) and a turn-start snapshot builds no observation (it only takes in
     * the library moves the observation would). A shuffle still records hidden state.
     */
    private boolean copyOnly;

    /**
     * Search copy (2026-11-29 audit B1): this session's seats know what they know in {@code from}, the session of the
     * game this one's game was copied from (cards matched by Forge card number, which the copier keeps): the objects each
     * seat has seen (taken over at the copy's first ID sync, for a card still in the zone it is in now in {@code from}),
     * the library cards whose place it knows, the looks a shuffle made stale, each object's entry and control turns, the
     * mulligans taken, the opponents' cards seen in this game and in earlier games, and the first player. Matching by
     * card, not by entity ID: the copy issues its own IDs (protocol 26's salted order and shuffle re-issue included). Without it a copy's observations know less than the real game's of the same state.
     * Call after {@link #attachToCopy()}, before the copy plays.
     */
    public void inheritKnowledge(ForgeGameSession from) {
        Map<Integer, Card> byNumber = new HashMap<>();
        for (Card c : EntityIds.allCards(game)) {
            byNumber.put(c.getId(), c);
        }
        Map<Integer, Map<Card, ZoneType>> seen = new HashMap<>();
        from.ids.forEachCurrent((c, id) -> {
            Card mine = byNumber.get(c.getId());
            if (mine == null || c.getZone() == null) {
                return;
            }
            ZoneType zone = c.getZone().getZoneType();
            int[] in = from.entered.get(id);
            long[] ctl = from.controlSince.get(id);
            pendingTurns.put(mine, new Object[] {zone, in, ctl}); // unknown there: unknown here too
            for (int s : agentSeats) {
                Set<Long> v = from.visibleIds.get(s);
                if (v != null && v.contains(id)) {
                    seen.computeIfAbsent(s, k -> new java.util.IdentityHashMap<>()).put(mine, c.getZone().getZoneType());
                }
            }
        });
        pendingSeen = seen;
        // protocol 26: library cards a seat looked at before a shuffle are not seen as the new objects (Forge card numbers
        // are the copy's too)
        from.staleLook.forEach((s, cards) -> staleLook.put(s, new HashSet<>(cards)));
        facts.inherit(from.facts, c -> byNumber.get(c.getId()));
        lookedTop.putAll(from.lookedTop); // protocol 36 (E8)
        // copy fidelity (2026-12-02): an ability on the stack and an effect whose source has left its zone since name
        // it by an ID no object has (a fetch land's ability, the land sacrificed; an instant's effect); the copy names
        // it the same way, not by the card's object of now (one new ID per such ID of from's)
        Map<Long, Long> gone = new HashMap<>();
        java.util.function.LongUnaryOperator goneId = src -> gone.computeIfAbsent(src, k -> ids.issue());
        List<SpellAbilityStackInstance> theirs = new ArrayList<>();
        from.game.getStack().forEach(theirs::add);
        List<SpellAbilityStackInstance> ours = new ArrayList<>();
        game.getStack().forEach(ours::add);
        // the stack lists top first; a copy of an older game (a search anchor) shares the bottom of from's stack (what was
        // added since is on top of from's; what resolved since, on top of the copy's): the items are matched from the
        // bottom while their hosts' Forge card numbers agree (the copier keeps them; 2026-12-03, audit G8 (c): a fetch
        // land's ability over Mishra's Bauble's; sgen1-158-g2: an Unholy Heat above a Dragon's Rage Channeler trigger at
        // the anchor, resolved before the root)
        for (int i = 1; i <= Math.min(ours.size(), theirs.size()); i++) {
            SpellAbilityStackInstance mine = ours.get(ours.size() - i);
            SpellAbilityStackInstance other = theirs.get(theirs.size() - i);
            Card mh = mine.getSpellAbility().getHostCard();
            Card oh = other.getSpellAbility().getHostCard();
            if (mh == null || oh == null || mh.getId() != oh.getId()) {
                break;
            }
            long src = from.ids.sourceOf(other, 0);
            if (src != 0 && from.ids.cardOf(src) == null) {
                ids.setSource(mine, goneId.applyAsLong(src));
            }
        }
        facts.inheritSources(from.facts, game, goneId);
        mulligans.putAll(from.mulligans);
        from.seenOpponentCards.forEach((s, m) -> seenOpponentCards.put(s, new HashMap<>(m)));
        seenInEarlierGames = from.seenInEarlierGames;
        for (int s : from.agentSeats) {
            if (agentSeats.contains(s)) {
                // a shadow's match context is the real game's (its own registered decks hold sampled 60s)
                observations.fixMatchContext(s, from.observations.matchContext(s));
            }
        }
        if (from.firstPlayer != null) {
            firstPlayer = player(from.seat(from.firstPlayer));
        }
    }

    /** {@link #inheritKnowledge}: the objects each seat has seen, by the copy's card, until the first ID sync. */
    private Map<Integer, Map<Card, ZoneType>> pendingSeen;
    /**
     * {@link #inheritKnowledge}: each object's entry turn and step and its control turn as {@code from} saw them (protocol
     * 25: the copy's first sync would date every object to the root's turn), by the copy's card: {zone, int[] entered,
     * long[] controlSince}, until the first ID sync.
     */
    private final Map<Card, Object[]> pendingTurns = new java.util.IdentityHashMap<>();

    /**
     * Search (2026-11-29 audit B1): whether {@code seat} knows the identity of {@code c} at this moment, as this session's
     * observations judge it: seen now ({@link #visible}, which also drops a look made stale by a shuffle) or known
     * without seeing it ({@link #identityKnown}).
     */
    public boolean knowsNow(int seat, Card c) {
        return visible(c, player(seat)) || identityKnown(seat, c);
    }

    /**
     * Search (2026-11-29 audit B1): whether {@code seat} knows the identity of {@code c} without seeing it now: a card in
     * a hand it has seen as this object, a library card whose place it knows or that it is shown for the choice under
     * way. Forge's own view does not tell these (the observation does).
     */
    public boolean identityKnown(int seat, Card c) {
        ZoneType z = c.getZone() == null ? null : c.getZone().getZoneType();
        return z == ZoneType.Library && (facts.knows(seat, c) || shownForChoice(seat, c))
            || z == ZoneType.Hand && seen(seat, ids.idOf(c));
    }

    /**
     * Shadow game (agent-core, phase 2): the game was rebuilt from {@code snapshot} with {@code idsByCard} naming its
     * objects as the real game does. The stream of the snapshot's seat continues from the snapshot's sequence number,
     * with what the seat knew then (seen objects, library positions, pool, designations, mulligans). No handshake and
     * no log header; the session starts listening to the game's events.
     */
    public void resume(TurnStartSnapshot snapshot, Map<Card, Long> idsByCard, Map<Object, Long> effectIds, long nextId,
                       Set<Long> seenIds) {
        int viewer = snapshot.getSeat();
        Observation o = snapshot.getObservation();
        observations.fixMatchContext(o.getMatch());
        idsByCard.forEach(ids::adopt);
        ids.continueFrom(nextId);
        seq.put(viewer, snapshot.getSeq());
        snapshotTurn = o.getGame().getTurn();
        Map<Long, Card> byId = new HashMap<>();
        idsByCard.forEach((c, id) -> byId.put(id, c));
        Map<Card, magicdosa.protocol.v1.LibraryPosition> known = new HashMap<>();
        for (magicdosa.protocol.v1.GameObject g : o.getObjectsList()) {
            Card c = byId.get(g.getId());
            if (c == null) {
                continue;
            }
            if (!g.getOracleId().isEmpty()) {
                saw(viewer, c);
            }
            if (g.hasLibraryPosition()) {
                known.put(c, g.getLibraryPosition());
            }
            if (g.hasEnteredTurn()) { // protocol 25: the real game's entry and control turns
                entered.put(g.getId(), new int[] {g.getEnteredTurn(), g.hasEnteredStep() ? g.getEnteredStepValue() : 0});
            }
            if (g.hasControlledSinceTurn()) {
                controlSince.put(g.getId(), new long[] {g.getControllerSeat(), g.getControlledSinceTurn()});
            }
        }
        visibleIds.get(viewer).addAll(seenIds);
        for (magicdosa.protocol.v1.PlayerState ps : o.getPlayersList()) {
            mulligans.put(ps.getSeat(), ps.getMulligans());
            if (ps.getLibraryTopKnownToOwner() > 0) { // protocol 36 (E8): the real game's count
                lookedTop.put(ps.getSeat(), ps.getLibraryTopKnownToOwner());
            }
        }
        magicdosa.protocol.v1.PlayerState me = o.getPlayers(viewer);
        facts.restore(viewer, known, me.getManaPoolList(), me.getDesignationsList());
        for (magicdosa.protocol.v1.Effect e : o.getEffectsList()) {
            effectIds.forEach((obj, id) -> {
                if (id == e.getId()) {
                    facts.adoptEffect(obj, e);
                }
            });
        }
        game.subscribeToEvents(this);
    }

    /**
     * Shadow game: a checkpoint of this session's own state (entity IDs, streams, what each seat has seen, effects,
     * library knowledge). Forge's game state is checkpointed separately (GameMemento); the returned action puts this
     * session back as it was.
     */
    public Runnable checkpoint() {
        List<StateCopy> parts = List.of(StateCopy.of(this, Object.class), StateCopy.of(ids, Object.class),
            StateCopy.of(facts, Object.class), StateCopy.of(observations, Object.class));
        return () -> parts.forEach(StateCopy::restore);
    }

    /** The request with its observation built again from the game as it is now (shadow recovery test). */
    /**
     * Shadow games: puts the seat's mana pool in the order {@code order} gives (the same mana as observed in the real
     * game), without events. A pool's order is public; Forge pays from it in order, so a different order spends other
     * mana later. Returns false (and changes nothing) when the pools do not hold the same mana or the order is the same.
     */
    public boolean orderPool(int seat, List<magicdosa.protocol.v1.PoolMana> order) {
        Player p = null;
        for (Player x : game.getRegisteredPlayers()) {
            if (seat(x) == seat) {
                p = x;
            }
        }
        if (p == null) {
            return false;
        }
        List<forge.game.mana.Mana> now = new ArrayList<>();
        p.getManaPool().forEach(now::add);
        if (now.size() != order.size()) {
            return false;
        }
        // Forge's Mana.equals compares by value (colour and ability kind, not the source card), so mana from two
        // sources is "equal": match, remove and compare by identity
        List<forge.game.mana.Mana> left = new ArrayList<>(now);
        List<forge.game.mana.Mana> out = new ArrayList<>();
        for (magicdosa.protocol.v1.PoolMana want : order) {
            int found = -1;
            for (int i = 0; i < left.size(); i++) {
                if (observations.poolMana(left.get(i)).equals(want)) {
                    found = i;
                    break;
                }
            }
            if (found < 0) {
                return false;
            }
            out.add(left.remove(found));
        }
        boolean same = true;
        for (int i = 0; i < out.size(); i++) {
            same &= out.get(i) == now.get(i);
        }
        if (same) {
            return false;
        }
        // removeManaNoEvent removes the first value-equal entry; removing as many as there are empties the pool
        for (forge.game.mana.Mana m : now) {
            p.getManaPool().removeManaNoEvent(m);
        }
        for (forge.game.mana.Mana m : out) {
            p.getManaPool().addManaNoEvent(m);
        }
        return true;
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
            syncZones(); // IDs as the shadow game stands now
        }
        Card a = ids.cardOf(id);
        if (a == null || oracle.isEmpty() || oracle.equals(keys.oracleId(a))) {
            return 0;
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
                if (c != a && oracle.equals(keys.oracleId(c)) && !locked.contains(ids.idOf(c)) && !knownToAgents(c)) {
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
                if (oracle.equals(keys.oracleId(c))) {
                    if (!listed(a) || !listed(c)) {
                        return -1; // a card in the middle of a move (see listed)
                    }
                    forge.game.zone.Zone za = a.getZone();
                    forge.game.zone.Zone sb = c.getZone();
                    ids.replace(a, c);
                    List<Card> ca = new ArrayList<>(za.getCards());
                    ca.set(ca.indexOf(a), c);
                    List<Card> cs = new ArrayList<>(sb.getCards());
                    cs.set(cs.indexOf(c), a);
                    za.setCards(ca);
                    sb.setCards(cs);
                    swapRemembered(a, c);
                    return 2;
                }
            }
        }
        if (b == null || !listed(a) || !listed(b)) {
            return -1;
        }
        forge.game.zone.Zone za = a.getZone();
        forge.game.zone.Zone zb = b.getZone();
        // IDs first (with the zones they go to): Zone.setCards fires a zone event, and the session's sync must then
        // find every card where its ID says it is
        ids.swap(a, b);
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
            za.setCards(ca);
            zb.setCards(cb);
        }
        swapRemembered(a, b);
        return 1;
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
        for (Card c : game.getCardsInGame()) {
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
            game.getAction().checkStaticAbilities(false);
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

    /** The seat's observation now; library moves collected so far are taken in first. */
    private Observation observation(int seat) {
        movedWithinLibraries();
        if (!OBSERVATION_TIMING) {
            return observations.build(seat);
        }
        long t0 = System.nanoTime();
        try {
            return observations.build(seat);
        } finally {
            OBSERVATION_NANOS.add(System.nanoTime() - t0);
            OBSERVATION_COUNT.increment();
        }
    }

    // measurement only (-Dmagicdosa.timing=true; the speed regression bench reads it): observation builds of all sessions
    private static final boolean OBSERVATION_TIMING = Boolean.getBoolean("magicdosa.timing");
    private static final java.util.concurrent.atomic.LongAdder OBSERVATION_NANOS = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder OBSERVATION_COUNT = new java.util.concurrent.atomic.LongAdder();

    /** "observation.build=<ms>ms/<count>" over all sessions of this JVM (empty without -Dmagicdosa.timing=true). */
    public static String observationTiming() {
        return OBSERVATION_TIMING
            ? "observation.build=" + OBSERVATION_NANOS.sum() / 1_000_000 + "ms/" + OBSERVATION_COUNT.sum() : "";
    }

    /** The seat's observation now, after taking in the zone changes and effects since the last look (tests, tools). */
    public Observation observe(int seat) {
        syncZones();
        return observation(seat);
    }

    public DecisionRequest reask(DecisionRequest r) {
        return r.toBuilder().setObservation(observation(r.getSeat())).build();
    }

    // ---- accessors ----

    /** The card the stream names {@code id} now, or null (shadow game). */
    public Card cardOf(long id) {
        return ids.cardOf(id);
    }

    /**
     * The card the stream named {@code id} at any time: the card with that ID now, else the object it has become since
     * (followed through its zone changes), or null (shadow game).
     */
    public Card cardOfFormer(long id) {
        return ids.cardOfFormer(id);
    }

    /** As {@link #cardOfFormer}, the Forge card number; also of a token that has ceased to exist since. -1 if unknown. */
    public int cardNumberOfFormer(long id) {
        return ids.cardNumberOfFormer(id);
    }

    /** The spell or ability whose targets the TARGET request being asked chooses; null outside such a request. */
    private volatile SpellAbility targeting;

    /**
     * Sets the ability a TARGET request is about to be asked for (null when it is answered) and returns the previous one,
     * for the caller to put back. A TARGET request's context names only the source card (no key), so the ability is
     * known here only (audit 2026-12-03, finding 1).
     */
    SpellAbility targeting(SpellAbility s) {
        SpellAbility was = targeting;
        targeting = s;
        return was;
    }

    /**
     * Encoder 10 item 1: the spell or ability a pending TARGET request with this context chooses targets for, the
     * object being cast or put on the stack (chosen modes and X on it); else, like {@link #abilityOf}, the one the
     * context names; null when neither is known.
     */
    public SpellAbility targetingAbility(magicdosa.protocol.v1.DecisionContext ctx) {
        SpellAbility s = targeting;
        if (s != null && s.getHostCard() != null && ids.idOf(s.getHostCard()) == ctx.getSourceId()) {
            return s;
        }
        return abilityOf(ctx);
    }

    /**
     * Encoder 10 item 1: the spell or ability a decision context names (its source and key), as the source card holds
     * it: a spell of the card, an activated ability, or a trigger's ability; null when none matches. The ability being
     * cast is that same object (Forge casts the card's own spell), so a modal spell's chosen modes are on it.
     */
    public SpellAbility abilityOf(magicdosa.protocol.v1.DecisionContext ctx) {
        Card host = cardOf(ctx.getSourceId());
        if (host == null) {
            return null;
        }
        if (ctx.hasSpell()) {
            for (SpellAbility sa : host.getAllSpellAbilities()) {
                if (sa.isSpell() && keys.spellKey(sa).equals(ctx.getSpell())) {
                    return sa;
                }
            }
            for (SpellAbility sa : host.getAllSpellAbilities()) {
                if (sa.isSpell()) {
                    return sa; // an alternative cost's copy names the card's spell with its cast method
                }
            }
            return null;
        }
        if (ctx.hasAbility()) {
            for (SpellAbility sa : host.getAllSpellAbilities()) {
                // IfNamed: an ability without text (a land's "Play land") has no key to compare, and is not an unmapped
                // one (12-03: Monumental Henge's Dig context counted its land play as unmapped, failing RandomGames)
                if (!sa.isSpell() && ctx.getAbility().equals(keys.abilityKeyIfNamed(sa))) {
                    return sa;
                }
            }
            for (forge.game.trigger.Trigger t : host.getTriggers()) {
                if (ctx.getAbility().equals(keys.abilityKey(t))) {
                    return t.ensureAbility();
                }
            }
        }
        return null;
    }

    /** The entity ID of a card now, 0 if none (shadow game). */
    public long idOf(Card c) {
        return ids.idOf(c);
    }

    /** The game this session translates. */
    public Game shadowGame() {
        return game;
    }

    Player firstPlayer() {
        return firstPlayer;
    }


    Game game() {
        return game;
    }

    GameFacts facts() {
        return facts;
    }

    /** {@code p} looked at {@code cards} in a library without a choice: library knowledge (E3) of its seat. */
    void lookedAtLibrary(Player p, Collection<? extends Card> cards) {
        syncZones();
        facts.lookedAt(seat(p), new ArrayList<>(cards));
    }

    ObservationBuilder observationBuilder() {
        return observations;
    }

    EntityIds ids() {
        return ids;
    }

    CardKeys keys() {
        return keys;
    }

    /** Sets the check run on every list of agent-seat priority candidates (runner checks). */
    public void priorityCheck(PriorityCheck check) {
        this.priorityCheck = check;
    }

    PriorityCheck priorityCheck() {
        return priorityCheck;
    }

    public DecisionStats stats() {
        return stats;
    }

    String matchId() {
        return matchId;
    }

    int gameNumber() {
        return gameNumber;
    }

    int seatCount() {
        return game.getRegisteredPlayers().size();
    }

    Deck registeredDeck(int seat) {
        return registeredDecks.get(seat);
    }

    int gamesWon(int seat) {
        return gamesWon[seat];
    }

    public int seat(Player p) {
        return game.getRegisteredPlayers().indexOf(p);
    }

    Player player(int seat) {
        return game.getRegisteredPlayers().get(seat);
    }

    boolean isAgent(Player p) {
        return agentSeats.contains(seat(p));
    }

    int mulligans(int seat) {
        return mulligans.getOrDefault(seat, 0);
    }

    /**
     * Planning decision 7 (12-01), protocol 30: the cards in the seat's hand it could pay for with the mana it has now
     * (pool and the sources a payment may activate, exact: {@link ManaSources}), timing restrictions ignored, one entry
     * per card (its first payable spell). Protocol 32 (encoder 10 item 5): its graveyard and exile cards too, cast by
     * the alternative costs the rules give there, and every cost part judged ({@link ManaPayments#payableNow}). Built for every observation, also at blocks, targets and payment steps.
     * Read-only: the abilities' activating player and the game's ability ID counters are put back.
     */
    List<magicdosa.protocol.v1.PotentialCast> potentialCasts(int seat) {
        Player p = player(seat);
        // only an agent seat's controller answers cost callbacks (delve) without asking while it checks costs: Forge's
        // cost adjustment asks the controller, and asking builds an observation
        if (p == null || !(p.getController() instanceof AgentPlayerController agent)) {
            return List.of();
        }
        return agent.checkingCosts(() -> IdCounters.keeping(game, () -> {
            List<magicdosa.protocol.v1.PotentialCast> out = new ArrayList<>();
            for (Card c : castableZones(p)) {
                for (SpellAbility sa : castsOf(c, p)) {
                    Player was = sa.getActivatingPlayer();
                    try {
                        sa.setActivatingPlayer(p);
                        // encoder 10 item 5 (12-02): the zone the cast may come from (flashback, escape, a "may cast
                        // from the graveyard" bestow), then every cost part: mana with the sources a payment may
                        // activate, and the others (exile from the graveyard, collect evidence, sacrifice, discard)
                        if (sa.getRestrictions().checkZoneRestrictions(c, sa) && ManaPayments.payableNow(p, sa)) {
                            out.add(magicdosa.protocol.v1.PotentialCast.newBuilder().setSourceId(ids.idOf(c))
                                .setSpell(keys.spellKey(sa)).build());
                            break;
                        }
                    } catch (RuntimeException e) {
                        stats.note("potential casts: check failed: " + e.getClass().getSimpleName());
                    } finally {
                        sa.setActivatingPlayer(was);
                    }
                }
            }
            return out;
        }));
    }

    /**
     * Protocol 36 (encoder 11 item E2): what {@code p} may cast or activate from its graveyard and exile now, judged on
     * public resources only, for the other seat's derived inputs: one entry per face-up card with a way the rules give
     * there (flashback, escape, a "may cast from the graveyard" bestow, a plotted card from a later turn, an exiled card
     * an effect lets it play, an adventurer on an adventure, an activated ability that works from the graveyard).
     * {@code castable}: one way's every cost part is payable from its battlefield, graveyard, exile and pool (timing
     * ignored); {@code approximate}: a way's cost changes were left out ({@code costChanges}: a cost-changing static on
     * the battlefield; delve, convoke, improvise, affinity, assist, offering, emerge, X) or a cost part depends on
     * hidden cards (discard, reveal or exile from the hand). Forge's cost adjustment is skipped where it would ask the
     * controller (a shadow's opponent answers from the record). The key: the first payable way, else the first way.
     * Read-only: the abilities' activating player and the game's ability ID counters are put back. Lands are left out.
     */
    public List<magicdosa.protocol.v1.OpponentCastable> zoneCasts(Player p, boolean costChanges) {
        return IdCounters.keeping(game, () -> {
            List<magicdosa.protocol.v1.OpponentCastable> out = new ArrayList<>();
            List<Card> cards = new ArrayList<>(p.getCardsIn(ZoneType.Graveyard));
            for (Card c : p.getCardsIn(ZoneType.Exile)) {
                if (c.getOwner() == p && !c.isFaceDown()) {
                    cards.add(c);
                }
            }
            for (Card c : cards) {
                if (c.isLand()) {
                    continue;
                }
                List<SpellAbility> ways = new ArrayList<>(castsOf(c, p));
                for (SpellAbility sa : c.getAllSpellAbilities()) {
                    if (sa.isActivatedAbility() && !sa.isManaAbility() && !sa.isSpell()) {
                        ways.add(sa);
                    }
                }
                SpellAbility first = null;
                SpellAbility payable = null;
                boolean approximate = false;
                for (SpellAbility sa : ways) {
                    Player was = sa.getActivatingPlayer();
                    try {
                        sa.setActivatingPlayer(p);
                        if (!sa.getRestrictions().checkZoneRestrictions(c, sa)) {
                            continue;
                        }
                        boolean approx = costChanges || ManaPayments.approximateForOthers(sa);
                        approximate |= approx;
                        if (first == null) {
                            first = sa;
                        }
                        if (payable == null && ManaPayments.payableFromPublic(p, sa, approx)) {
                            payable = sa;
                        }
                    } catch (RuntimeException e) {
                        stats.note("zone casts: check failed: " + e.getClass().getSimpleName());
                    } finally {
                        sa.setActivatingPlayer(was);
                    }
                }
                if (first == null) {
                    continue;
                }
                SpellAbility key = payable != null ? payable : first;
                magicdosa.protocol.v1.OpponentCastable.Builder b = magicdosa.protocol.v1.OpponentCastable.newBuilder()
                    .setId(ids.idOf(c)).setCastable(payable != null).setApproximate(approximate);
                if (key.isSpell()) {
                    b.setSpell(keys.spellKey(key));
                } else {
                    AbilityKey k = keys.abilityKey(key);
                    if (k != null) {
                        b.setAbility(k);
                    }
                }
                out.add(b.build());
            }
            return out;
        });
    }

    /** The seat's cards a spell may be cast from: its hand, then its graveyard and exile (flashback, escape, ...). */
    private static List<Card> castableZones(Player p) {
        List<Card> out = new ArrayList<>(p.getCardsIn(ZoneType.Hand));
        out.addAll(p.getCardsIn(ZoneType.Graveyard));
        for (Card c : p.getCardsIn(ZoneType.Exile)) {
            if (c.getOwner() == p) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * The spells {@code c} may be cast as: its own (hand only), then the alternative costs the rules give it now
     * ({@code GameActionUtil.getAlternativeCosts}: flashback and escape in the graveyard, evoke, a static "may cast"
     * with a cost of its own). The alternatives are copies; the card's abilities are not changed.
     */
    private static List<SpellAbility> castsOf(Card c, Player p) {
        List<SpellAbility> out = new ArrayList<>();
        boolean inHand = c.isInZone(ZoneType.Hand);
        for (SpellAbility sa : c.getAllSpellAbilities()) {
            if (!sa.isSpell() || sa.isLandAbility()) {
                continue;
            }
            if (inHand) {
                out.add(sa);
            }
            Player was = sa.getActivatingPlayer();
            try {
                sa.setActivatingPlayer(p);
                List<SpellAbility> alternatives = forge.game.GameActionUtil.getAlternativeCosts(sa, p, false);
                out.addAll(alternatives);
                // protocol 36 (encoder 11 items E1, E2): a plotted card, as GameActionUtil makes its cast but without the
                // timing (Forge offers it only while its owner could cast a sorcery; these lists ignore timing)
                if (c.isPlotted() && c.isInZone(ZoneType.Exile) && p.equals(c.getOwner()) && !c.enteredThisTurn()
                        && alternatives.stream().noneMatch(x -> x.isAlternativeCost(forge.game.spellability.AlternativeCost.Plotted))) {
                    SpellAbility plotted = sa.copyWithNoManaCost(p);
                    plotted.setAlternativeCost(forge.game.spellability.AlternativeCost.Plotted);
                    plotted.getRestrictions().setZone(ZoneType.Exile);
                    out.add(plotted);
                }
            } finally {
                sa.setActivatingPlayer(was);
            }
        }
        if (!inHand) {
            // a "may cast from this zone" with the card's own cost (no alternative copy): its own spells, if the zone
            // check allows them
            for (SpellAbility sa : c.getAllSpellAbilities()) {
                if (sa.isSpell() && !sa.isLandAbility()) {
                    out.add(sa);
                }
            }
        }
        return out;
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

    private void saw(int viewer, Card c) {
        if (c.getOwner() != player(viewer) && !c.isToken()) {
            seenOpponentCards.computeIfAbsent(viewer, k -> new HashMap<>()).put(c.getId(), keys.oracleId(c));
        }
    }

    void tookMulligan(Player p) {
        mulligans.merge(seat(p), 1, Integer::sum);
    }

    /** Shadow games: the agent seats have seen the object {@code id} (the real game showed it to them). */
    public void markSeen(long id) {
        for (int s : agentSeats) {
            visibleIds.get(s).add(id);
        }
    }

    /** Whether an agent seat sees the card or has seen it as this object (its identity is not a sample). */
    private boolean knownToAgents(Card c) {
        for (int s : agentSeats) {
            // the agent's own hand; a shadow's own "seen" is no guide here (it saw sampled identities: what the real
            // game showed is in {@code locked})
            if (c.isInZone(ZoneType.Hand) && visible(c, player(s))) {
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
        Set<Card> shown = shownForChoice.computeIfAbsent(seat(p), k -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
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

    /**
     * E3: cards moved inside their library. Where they went is decided by the effect, not by where they happen to land:
     * Monumental Henge puts the rest of the top five on the bottom in a random order, and with a short library the
     * random order can leave a card on top. A seat that saw a card knows the end it went to; several put on the bottom in
     * an order it did not choose are a group. A seat that did not see it no longer knows where it is.
     */
    private void movedWithinLibraries() {
        if (withinLibrary.isEmpty()) {
            return;
        }
        List<Map.Entry<Card, Integer>> moved = new ArrayList<>(withinLibrary);
        withinLibrary.clear();
        for (int viewer : agentSeats) {
            Player v = player(viewer);
            List<Card> top = new ArrayList<>();
            List<Card> bottom = new ArrayList<>();
            List<Card> lost = new ArrayList<>();
            Set<Card> seenCards = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Map.Entry<Card, Integer> m : moved) {
                Card c = m.getKey();
                if (c.getZone() == null || !c.getZone().is(ZoneType.Library)) {
                    continue; // left the library since
                }
                if (visibleIds.get(viewer).contains(ids.idOf(c)) || visible(c, v)) {
                    seenCards.add(c);
                }
                // every card moved to an end counts for that end's group, seen or not
                (m.getValue() == 0 ? lost : m.getValue() > 0 ? top : bottom).add(c);
            }
            facts.movedWithinLibrary(viewer, top, bottom, seenCards, lost);
        }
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

    ObjectRef ref(GameEntity e) {
        if (e instanceof Player p) {
            return ObjectRef.newBuilder().setPlayerSeat(seat(p)).build();
        }
        return ObjectRef.newBuilder().setEntityId(ids.idOf((Card) e)).build();
    }

    /** A target: a player, a card, or a spell / ability on the stack. */
    ObjectRef ref(GameObject o) {
        if (o instanceof GameEntity e) {
            return ref(e);
        }
        if (o instanceof SpellAbility sa) {
            for (SpellAbilityStackInstance si : game.getStack()) {
                if (si.getSpellAbility() == sa || si.getSpellAbility().getRootAbility() == sa.getRootAbility()) {
                    return ObjectRef.newBuilder().setEntityId(sa.isSpell() ? ids.idOf(sa.getHostCard()) : ids.abilityId(si)).build();
                }
            }
            return ObjectRef.newBuilder().setEntityId(ids.idOf(sa.getHostCard())).build();
        }
        return ObjectRef.getDefaultInstance();
    }

    /**
     * Shadow games: the targets the real game's stream shows for a replayed seat's triggered ability (by trigger ID), or
     * null where the stream has none. Forge AI targets triggers on its own, partly at random (Soul-Guide Lantern between
     * two fetch lands in a graveyard: ComputerUtilCard.getBestLandAI picks one at random), so the replayed seat takes the
     * recorded targets when they name legal targets of the same number.
     */
    private java.util.function.BiFunction<Integer, Long, List<ObjectRef>> recordedTriggerTargets;

    public void recordedTriggerTargets(java.util.function.BiFunction<Integer, Long, List<ObjectRef>> source) {
        recordedTriggerTargets = source;
    }

    /** A replayed seat's trigger just put on the stack takes the recorded targets (before becomes-target triggers run). */
    private void recordedTriggerTargets(SpellAbility sa, int seat) {
        long trigger = ids.triggerId(sa);
        List<ObjectRef> recorded = recordedTriggerTargets == null || trigger == 0 ? null : recordedTriggerTargets.apply(seat, trigger);
        if (recorded == null || recorded.equals(targets(sa))) {
            return;
        }
        List<List<GameObject>> plan = new ArrayList<>();
        int k = 0;
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (!s.usesTargeting()) {
                continue;
            }
            List<GameObject> objects = new ArrayList<>();
            for (int i = 0; i < s.getTargets().size(); i++) {
                if (k >= recorded.size()) {
                    return;
                }
                ObjectRef r = recorded.get(k++);
                GameObject o = r.hasPlayerSeat() ? player(r.getPlayerSeat()) : ids.cardOf(r.getEntityId());
                if (o == null || (o instanceof Card c && c.isInZone(ZoneType.Stack)) || !s.canTarget(o)) {
                    return; // a spell on the stack, or not a legal target here: Forge AI's targets stay
                }
                objects.add(o);
            }
            plan.add(objects);
        }
        if (k != recorded.size()) {
            return;
        }
        int i = 0;
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                s.resetTargets();
                for (GameObject o : plan.get(i++)) {
                    s.getTargets().add(o);
                }
            }
        }
        stats.note("replayed seat's trigger: targets taken from the record");
    }

    List<ObjectRef> targets(SpellAbility sa) {
        List<ObjectRef> out = new ArrayList<>();
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                for (GameObject o : s.getTargets()) {
                    out.add(ref(o));
                }
            }
        }
        return out;
    }

    // ---- event streams ----

    /** Builds an event body per agent seat ({@code body} may leave the builder untouched to skip that seat). */
    private void emit(boolean engineHandled, BiConsumer<Integer, Event.Builder> body) {
        if (quiet) {
            return;
        }
        for (int viewer : agentSeats) {
            Event.Builder b = Event.newBuilder();
            body.accept(viewer, b);
            if (b.getBodyCase() == Event.BodyCase.BODY_NOT_SET) {
                continue;
            }
            b.setGameId(gameId).setViewerSeat(viewer).setTurn(game.getPhaseHandler().getTurn())
                .setStep(ObservationBuilder.step(game)).setEngineHandled(engineHandled);
            if (actionDepth > 0) {
                deferred.add(b); // built now, numbered when published
            } else {
                publish(b);
            }
        }
    }

    private void publish(Event.Builder b) {
        Event e = b.setSeq(seq.merge(b.getViewerSeat(), 1L, Long::sum)).build();
        log.write(LogRecord.newBuilder().setEvent(e).build()); // the log first: it keeps what the engine did if agent-core is gone
        send(AdapterMessage.newBuilder().setEvent(e).build());
    }

    /** An action event: published before the state changes held back since the action began, which follow it. */
    private void emitAction(Consumer<Event.Builder> body) {
        actionEventSeen = true;
        emitNow(body);
        flushDeferred();
    }

    /**
     * Shows {@code cards} to a seat: one about to choose among them (a search, the top of a library), or one Forge
     * reveals them to (Thoughtseize). The seat's stream learns their identities once per object (CardRevealed,
     * LOOKED_AT), and of each look at library cards (where they are); the other streams learn that it saw them, with
     * the identity only where their own seat sees it (Q10).
     */
    void showTo(Player p, Collection<? extends Card> cards) {
        syncZones();
        if (quiet) {
            return;
        }
        int viewer = seat(p);
        for (Card c : cards) {
            long id = ids.idOf(c);
            if (id == 0 || c.getZone() == null) {
                continue;
            }
            Set<Integer> who = seers.computeIfAbsent(id, k -> new java.util.TreeSet<>(seatsSeeing(c)));
            boolean newSeer = who.add(viewer);
            for (int stream : agentSeats) {
                boolean itSees = who.contains(stream);
                if (stream == viewer) {
                    boolean first = visibleIds.get(viewer).add(id);
                    if (!first && !c.getZone().is(ZoneType.Library)) {
                        continue; // already seen
                    }
                    // a library card is looked at again where it is now (Narset's top four holding a card seen
                    // before): which objects were looked at tells where they are, so every look is told
                    if (first) {
                        saw(viewer, c);
                    }
                } else if (!newSeer && !c.getZone().is(ZoneType.Library)) {
                    continue; // a library card looked at again is told again: which objects a dig took is public
                }
                // the chooser learns the card; other streams learn that it was seen (Q10), named only where seen
                CardRevealed.Builder r = CardRevealed.newBuilder().setId(id)
                    .setZone(ObservationBuilder.zone(c.getZone().getZoneType())).setReason(RevealReason.REVEAL_REASON_LOOKED_AT)
                    .addAllRevealedToSeats(who);
                if (itSees) {
                    r.setOracleId(keys.oracleId(c)).setFace(keys.face(c));
                }
                emit(false, (seat, b) -> {
                    if (seat == stream) {
                        b.setCardRevealed(r);
                    }
                });
            }
        }
    }

    /** An action a controller reports in the middle of playing something (e.g. the order it puts triggers in). */
    void reportAction(Consumer<Event.Builder> body) {
        syncZones();
        emitAction(body);
    }

    long triggerId(SpellAbility sa) {
        return ids.triggerId(sa);
    }

    /** Published at once, ahead of anything held back. */
    private void emitNow(Consumer<Event.Builder> body) {
        int depth = actionDepth;
        actionDepth = 0;
        emitAll(false, body);
        actionDepth = depth;
    }

    private void flushDeferred() {
        List<Event.Builder> held = new ArrayList<>(deferred);
        deferred.clear();
        held.forEach(this::publish);
    }

    /**
     * A controller starts playing something (casting, activating, playing a land, putting triggers on the stack).
     * Until the matching action event, the zone moves and other changes it causes are held back.
     */
    void beginAction() {
        if (actionDepth == 0) {
            syncZones(); // what happened before belongs to no action
            actionEventSeen = false;
        }
        actionDepth++;
    }

    /**
     * A controller played {@code sa} and no action event came of it: an ability that resolves without the stack (a
     * special action, CR 116.2: a companion put into hand). Reported as an activation with no ability ID.
     */
    void playedWithoutStack(Player p, SpellAbility sa) {
        if (actionEventSeen || sa.isSpell() || sa.isLandAbility()) {
            return;
        }
        syncZones();
        Card host = sa.getHostCard();
        long sourceId = idsAtActionStart.getOrDefault(host.getId(), ids.idOf(host));
        if (sa.isManaAbility()) {
            // Forge AI played a mana ability as its action (an Eldrazi Spawn sacrificed for its mana in response to a
            // spell that targets it): reported as an agent seat's is, its source as it was when activated
            ActivateManaAbility.Builder a = ActivateManaAbility.newBuilder().setSeat(seat(p)).setSourceId(sourceId);
            AbilityKey key = keys.abilityKey(sa);
            if (key != null) {
                a.setAbility(key);
            }
            if (sa.getManaPart() != null) {
                for (Mana m : sa.getManaPart().getLastManaProduced()) {
                    a.addProduced(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
                }
            }
            emitAction(b -> b.setActivateManaAbility(a));
            return;
        }
        ActivateAbility.Builder a = ActivateAbility.newBuilder().setSeat(seat(p)).setSourceId(sourceId)
            .addAllTargets(targets(sa)).addAllPayment(payment(sa));
        AbilityKey key = keys.abilityKey(sa);
        if (key != null) {
            a.setAbility(key);
        }
        emitAction(b -> b.setActivateAbility(a));
    }

    /** Whether the action under way has had its action event (it went on the stack, or was reported). */
    boolean actionEventSeen() {
        return actionEventSeen;
    }

    /** True while a controller plays something (a cast, an activation, a land, triggers going on the stack). */
    boolean inAction() {
        return actionDepth > 0;
    }

    void endAction() {
        syncZones();
        if (--actionDepth == 0) {
            flushDeferred();
            idsAtActionStart.clear();
        }
    }

    /** Same body for every seat. */
    void emitAll(boolean engineHandled, Consumer<Event.Builder> body) {
        emit(engineHandled, (viewer, b) -> body.accept(b));
    }

    /** The log's last record (game over or aborted) is written. */
    private boolean ended;

    private void send(AdapterMessage m) {
        try {
            client.send(m);
        } catch (Exception e) {
            stats.sendFailures++;
            throw new IllegalStateException("could not send to agent-core", e);
        }
    }

    /**
     * The secret that orders entity IDs where no order may carry information (protocol 26, pre-gen0 audit B2): from the
     * session seed (the game seed in a real game), through SHA-256, so that the same seed gives the same IDs (runs stay
     * reproducible) while nothing sent to agent-core lets it be worked out.
     */
    static long entityOrderSalt(long seed) {
        return keyedHash("magicdosa/entity-order/v1", seed, -1);
    }

    /**
     * The seed of a decision request (agent-core's own randomness, so runs reproduce): a keyed hash of the session seed
     * and the decision number. Before protocol 28 it was the session seed's SplittableRandom stream, whose outputs
     * invert (mix64 is a bijection): the first request seed gave back the session seed, and from it the match seed,
     * Forge's shuffles and the entity order salt (leak re-audit L1).
     */
    static long requestSeed(long seed, long decisionId) {
        return keyedHash("magicdosa/request-seed/v1", seed, decisionId);
    }

    private static final java.util.regex.Pattern CARD_NUMBER = java.util.regex.Pattern.compile("\\s*\\(\\d+\\)");

    /**
     * Engine text without Forge's own card numbers ("No More Lies (118)", "Teferi, Time Raveler (37)'s Effect"; leak
     * re-audit L2). Forge numbers its cards in decklist order and keeps the number through every zone change, so a
     * number names one physical card across moves that give it new entity IDs (a shuffle among them, protocol 26).
     * The text is for debugging only, but it reaches agent-core.
     */
    public static String withoutCardNumbers(String text) {
        return text == null || text.indexOf('(') < 0 ? text : CARD_NUMBER.matcher(text).replaceAll("");
    }

    private static List<Candidate> withoutCardNumbers(List<Candidate> candidates) {
        List<Candidate> out = new ArrayList<>(candidates.size());
        for (Candidate c : candidates) {
            if (c.hasOption() && c.getOption().getLabel().indexOf('(') >= 0) {
                c = c.toBuilder().setOption(c.getOption().toBuilder().setLabel(withoutCardNumbers(c.getOption().getLabel()))).build();
            }
            out.add(c);
        }
        return out;
    }

    private static long keyedHash(String label, long seed, long counter) {
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256");
            d.update("magicdosa/entity-order/v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            d.update(java.nio.ByteBuffer.allocate(8).putLong(seed).array());
            if (counter >= 0) {
                d.update(java.nio.ByteBuffer.allocate(8).putLong(counter).array());
            }
            return java.nio.ByteBuffer.wrap(d.digest()).getLong();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Shuffles re-identified so far (it varies the order key from one shuffle to the next). */
    private long shuffleRound;

    /**
     * Shadow games: the real game's re-issue of a library at a shuffle, which the shadow takes instead of issuing its
     * own: the real stream's LibraryShuffled (the new IDs) and, where the hidden state is known (verification 1), each
     * new ID's place in the engine's creation order (Privileged.creation_order), so that the new ID goes to the card
     * the real game gave it (the shadow creates its cards in that order). Null: issue as a real game does.
     */
    public record ShufflePlan(LibraryShuffled real, Map<Long, Integer> creationRank) {}

    private java.util.function.IntFunction<ShufflePlan> recordedShuffle;

    public void recordedShuffle(java.util.function.IntFunction<ShufflePlan> source) {
        recordedShuffle = source;
    }

    /**
     * Protocol 26 (pre-gen0 audit B2): a shuffled library's cards get new IDs in an order that carries no information,
     * and no stream is told which new ID a card had before (no seat can follow a card through a random shuffle; which
     * cards the library holds stays known from the moves into it). A library card Forge still lets a seat look at from
     * before the shuffle is hidden from it again ({@link #staleLook}).
     */
    private void reidentifyLibrary(Player p) {
        List<Card> library = new ArrayList<>();
        p.getCardsIn(ZoneType.Library).forEach(library::add);
        if (library.isEmpty()) {
            emitAll(false, b -> b.setLibraryShuffled(LibraryShuffled.newBuilder().setSeat(seat(p))));
            return;
        }
        long round = ++shuffleRound;
        Map<Card, Long> assignment = null;
        ShufflePlan plan = recordedShuffle == null ? null : recordedShuffle.apply(seat(p));
        if (plan != null) {
            assignment = planned(plan, library);
            if (assignment == null) {
                stats.note("shuffle of seat " + seat(p) + ": the real re-issue does not fit this library; issued here");
            }
        }
        if (assignment == null) {
            List<Card> order = new ArrayList<>(library);
            order.sort(java.util.Comparator.comparingLong((Card c) -> ids.orderKey(c.getId(), round))
                .thenComparingInt(Card::getId));
            assignment = new java.util.LinkedHashMap<>();
            for (Card c : order) {
                assignment.put(c, ids.issue());
            }
        }
        List<EntityIds.Move> moves = ids.reissue(assignment);
        List<Long> newIds = new ArrayList<>();
        moves.forEach(m -> newIds.add(m.newId()));
        java.util.Collections.sort(newIds);
        for (int viewer : agentSeats) {
            Player v = player(viewer);
            Set<Integer> stale = staleLook.computeIfAbsent(viewer, k -> new HashSet<>());
            for (Card c : library) {
                if (c.getView().mayPlayerLook(v.getView())) {
                    stale.add(c.getId());
                }
            }
        }
        emitAll(false, b -> b.setLibraryShuffled(LibraryShuffled.newBuilder().setSeat(seat(p)).addAllIds(newIds)));
    }

    /**
     * Per agent seat, the Forge card IDs of library cards Forge let that seat look at before a shuffle and still does
     * (it keeps a card it showed visible until the card changes zone): the seat does not know any more which of the
     * library's new IDs that card is, so it is hidden from it until Forge's permission lapses or the card leaves the
     * library (protocol 26).
     */
    private final Map<Integer, Set<Integer>> staleLook = new HashMap<>();

    /** Whether {@code c} is a library card whose look permission from before a shuffle is stale for {@code viewer}. */
    private boolean staleLook(Card c, Player viewer, ZoneType now) {
        Set<Integer> stale = staleLook.get(seat(viewer));
        if (stale == null || !stale.contains(c.getId())) {
            return false;
        }
        if (now != ZoneType.Library || !c.getView().mayPlayerLook(viewer.getView())) {
            stale.remove(c.getId()); // the card moved, or Forge's permission lapsed: a later look counts again
            return false;
        }
        return !shownForChoice(seat(viewer), c); // a choice asked now shows it again
    }

    /**
     * The real game's new IDs for this library (shadow): the library's cards in the engine's creation order (Forge card
     * IDs) take the new IDs in the real creation order where it is known (verification 1: the same card gets the same
     * ID), else in ascending order. Null when the real re-issue does not fit (another number of cards).
     */
    private Map<Card, Long> planned(ShufflePlan plan, List<Card> library) {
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

    /** Issues IDs for zone changes since the last call and streams them, with reveals (design: 사건 ② ③). */
    /**
     * protocol 25: the turn and step each object entered its zone in, by entity ID, as this session saw the move (the
     * shadow sees the same moves; a shadow rebuilt at a turn start takes them from the snapshot's observation).
     */
    private final Map<Long, int[]> entered = new HashMap<>(); // id -> {turn, step}
    /** protocol 25: each battlefield object's controller as last seen, and the turn that control began. */
    private final Map<Long, long[]> controlSince = new HashMap<>(); // id -> {controller seat, turn}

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

    private void trackControl() {
        int turn = game.getPhaseHandler().getTurn();
        for (Player p : game.getPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                long id = ids.idOf(c);
                long seat = seat(c.getController());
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

    void syncZones() {
        List<EntityIds.Move> moves = ids.sync(game);
        for (EntityIds.Move m : moves) {
            if (m.newId() != 0) {
                entered.put(m.newId(), new int[] {game.getPhaseHandler().getTurn(), ObservationBuilder.step(game).getNumber()});
            }
        }
        if (pendingSeen != null) {
            // a search copy's first sync (inheritKnowledge): seen objects that are still where they were
            Map<Integer, Map<Card, ZoneType>> p = pendingSeen;
            pendingSeen = null;
            p.forEach((s, cards) -> cards.forEach((c, zone) -> {
                Card now = game.getCardState(c);
                long id = ids.idOf(now);
                if (id != 0 && now.getZone() != null && now.getZone().getZoneType() == zone) {
                    visibleIds.get(s).add(id);
                }
            }));
        }
        if (!pendingTurns.isEmpty()) {
            pendingTurns.forEach((c, t) -> {
                Card now = game.getCardState(c);
                long id = ids.idOf(now);
                if (id != 0 && now.getZone() != null && now.getZone().getZoneType() == t[0]) {
                    if (t[1] != null) {
                        entered.put(id, ((int[]) t[1]).clone());
                    } else {
                        entered.remove(id);
                    }
                    if (t[2] != null) {
                        controlSince.put(id, ((long[]) t[2]).clone());
                    } else {
                        controlSince.remove(id);
                    }
                }
            });
            pendingTurns.clear();
        }
        trackControl();
        movedInLastSync.clear();
        for (EntityIds.Move m : moves) {
            movedInLastSync.add(m.card().getId());
            if (actionDepth > 0 && m.prevId() != 0) {
                idsAtActionStart.putIfAbsent(m.card().getId(), m.prevId());
            }
            if (quiet) {
                continue;
            }
            Card c = m.card();
            if (m.to() == null) {
                emit(false, (viewer, b) -> b.setZoneMove(ZoneMove.newBuilder().setPrevId(m.prevId())
                    .setFrom(ObservationBuilder.zone(m.from())).setTo(magicdosa.protocol.v1.Zone.ZONE_NONE)
                    .setOwnerSeat(seat(c.getOwner())).setControllerSeat(seat(c.getController()))));
                continue;
            }
            if (m.prevId() == 0 && m.to() == ZoneType.Stack && c.isCopiedSpell()) {
                // a copy of a spell is created on the stack, not cast
                emit(false, (viewer, b) -> b.setObjectCreated(ObjectCreated.newBuilder().setId(m.newId())
                    .setKind(ObjectCreatedKind.OBJECT_CREATED_KIND_SPELL_COPY).setZone(magicdosa.protocol.v1.Zone.ZONE_STACK)
                    .setOwnerSeat(seat(c.getOwner())).setControllerSeat(seat(c.getController()))
                    .setOracleId(keys.oracleId(c)).setFace(keys.face(c))
                    // protocol 25 (audit S2): the spell it copies (the copying effect's source is not known here)
                    .setCopyOfId(c.getCopiedPermanent() == null ? 0 : ids.idOf(c.getCopiedPermanent()))));
                continue;
            }
            if (m.prevId() == 0 && m.to() != ZoneType.Library && game.getAge() != forge.game.GameStage.BeforeMulligan
                    && c.isToken()) {
                ObjectCreated.Builder oc = ObjectCreated.newBuilder().setId(m.newId())
                    .setKind(c.isCloned() ? ObjectCreatedKind.OBJECT_CREATED_KIND_COPY_TOKEN : ObjectCreatedKind.OBJECT_CREATED_KIND_TOKEN)
                    .setZone(ObservationBuilder.zone(m.to())).setOwnerSeat(seat(c.getOwner()))
                    .setControllerSeat(seat(c.getController())).setOracleId(keys.oracleId(c)).setFace(keys.face(c))
                    .setCharacteristics(observations.characteristicsOf(c));
                var fallback = observations.tokenFallback(c);
                if (fallback != null) {
                    oc.setTokenFallback(fallback); // Q3: no Scryfall token found
                }
                emit(false, (viewer, b) -> b.setObjectCreated(oc));
                continue;
            }
            emit(false, (viewer, b) -> {
                boolean vis = visible(c, player(viewer));
                ZoneMove.Builder z = ZoneMove.newBuilder().setId(m.newId()).setPrevId(m.prevId())
                    .setFrom(m.prevId() == 0 ? magicdosa.protocol.v1.Zone.ZONE_NONE : ObservationBuilder.zone(m.from()))
                    .setTo(ObservationBuilder.zone(m.to())).setOwnerSeat(seat(c.getOwner()))
                    .setControllerSeat(seat(c.getController())).setFaceDown(c.isFaceDown());
                boolean sawIt = m.to() == ZoneType.Library && m.prevId() != 0 && visibleIds.get(viewer).contains(m.prevId());
                // a card the viewer saw that goes into a hand (a companion put into hand, a creature returned to its
                // owner's hand) stays known there: confirmed information (rule 400.7: the same object until it moves)
                boolean intoHand = m.to() == ZoneType.Hand && m.prevId() != 0 && visibleIds.get(viewer).contains(m.prevId());
                if (intoHand) {
                    visibleIds.get(viewer).add(m.newId());
                }
                if (vis || sawIt || intoHand) {
                    z.setOracleId(keys.oracleId(c)).setFace(keys.face(c));
                    if (m.to() == ZoneType.Library) {
                        z.setPosition(c.getZone().getCards().indexOf(c));
                    }
                }
                b.setZoneMove(z);
            });
        }
        if (quiet) {
            tapBaseline();
            pollTriggers(); // trigger IDs
            return;
        }
        // E3: a seat that saw a card before it went into a library knows where it is
        for (int viewer : agentSeats) {
            List<Card> into = new ArrayList<>();
            List<Card> intoAll = new ArrayList<>();
            for (EntityIds.Move m : moves) {
                if (m.to() == ZoneType.Library) {
                    intoAll.add(m.card());
                    if (m.prevId() != 0 && visibleIds.get(viewer).contains(m.prevId())) {
                        into.add(m.card());
                    }
                }
            }
            if (!into.isEmpty()) {
                facts.movedIntoLibrary(viewer, into, intoAll);
            }
        }
        facts.prune();
        tapBaseline();
        // reveals: objects whose identity the viewer sees now and did not see before (nothing below moves a card: one
        // list of the game's cards serves every viewer and revealFacts)
        List<Card> all = ids.cardsAtLastSync(); // the list sync() just walked (no card moved since)
        int[] seeing = seeing(all);
        for (int viewer : agentSeats) {
            Player v = player(viewer);
            Set<Long> seen = visibleIds.get(viewer);
            for (int i = 0; i < all.size(); i++) {
                Card c = all.get(i);
                long id = ids.idOf(c);
                if ((seeing[i] & 1 << viewer) == 0 || seen.contains(id)) {
                    continue;
                }
                seen.add(id);
                saw(viewer, c);
                long prev = ids.prevIdOf(id);
                boolean wasHidden = prev == 0 ? c.getZone().is(ZoneType.Library) || c.getZone().is(ZoneType.Hand)
                    : !seen.contains(prev);
                if (!wasHidden) {
                    continue;
                }
                RevealReason reason = revealReason(c, v, prev);
                CardRevealed.Builder r = CardRevealed.newBuilder().setId(id).setOracleId(keys.oracleId(c)).setFace(keys.face(c))
                    .setZone(ObservationBuilder.zone(c.getZone().getZoneType())).setReason(reason)
                    .addAllRevealedToSeats(seats(seeing[i]));
                emit(false, (seat, b) -> {
                    if (seat == viewer) {
                        b.setCardRevealed(r);
                    }
                });
            }
        }
        revealFacts(all, seeing);
        syncFacts();
        pollTriggers();
    }

    /**
     * Q10: when a seat starts seeing a hidden object (Thoughtseize looking at a hand), every stream hears of it; streams
     * of seats that do not see it get the fact without the identity.
     */
    private void revealFacts(List<Card> all, int[] seeing) {
        for (int i = 0; i < all.size(); i++) {
            Card c = all.get(i);
            long id = ids.idOf(c);
            if (id == 0 || c.getZone() == null) {
                continue;
            }
            Set<Integer> before = seers.get(id);
            if (before != null && !seenByAnotherSeat(seeing[i], before)) {
                continue; // nothing new: the union below would be {@code before} and nothing is told (no set built)
            }
            Set<Integer> now = new java.util.TreeSet<>(seats(seeing[i]));
            if (before != null) {
                now.addAll(before); // who has seen an object only grows (showTo adds seats Forge does not track)
            }
            seers.put(id, now);
            if (before == null || before.containsAll(now)
                    || !(c.getZone().is(ZoneType.Hand) || c.getZone().is(ZoneType.Library))) {
                continue;
            }
            for (int viewer : agentSeats) {
                if (now.contains(viewer) && !before.contains(viewer)) {
                    continue; // that stream got the reveal itself
                }
                CardRevealed.Builder r = CardRevealed.newBuilder().setId(id).setZone(ObservationBuilder.zone(c.getZone().getZoneType()))
                    .setReason(RevealReason.REVEAL_REASON_LOOKED_AT).addAllRevealedToSeats(now);
                if (now.contains(viewer)) {
                    r.setOracleId(keys.oracleId(c)).setFace(keys.face(c));
                }
                emit(false, (seat, b) -> {
                    if (seat == viewer) {
                        b.setCardRevealed(r);
                    }
                });
            }
        }
    }

    /** Effects (Q5), mana pools (Q6) and designations (Q13) that changed since the last look. */
    private void syncFacts() {
        GameFacts.EffectChanges changes = facts.syncEffects();
        for (var e : changes.created()) {
            emitAll(false, b -> b.setEffectCreated(EffectCreated.newBuilder().setEffect(e)));
        }
        for (long id : changes.ended()) {
            emitAll(false, b -> b.setEffectEnded(EffectEnded.newBuilder().setEffectId(id)));
        }
        boolean cleared = poolsCleared;
        poolsCleared = false;
        for (Player p : game.getRegisteredPlayers()) {
            int s = seat(p);
            List<PoolMana> now = observations.poolList(p);
            GameFacts.PoolChange change = facts.pool(s, now);
            if (!change.removed().isEmpty()) {
                if (cleared && now.isEmpty()) {
                    emitAll(false, b -> b.setManaPoolEmptied(ManaPoolEmptied.newBuilder().setSeat(s)));
                } else {
                    emitAll(false, b -> b.setManaSpent(ManaSpent.newBuilder().setSeat(s).addAllMana(change.removed())));
                }
            }
            if (!change.added().isEmpty()) {
                emitAll(false, b -> b.setManaAdded(ManaAdded.newBuilder().setSeat(s).addAllMana(change.added())));
            }
            var designations = observations.designations(p);
            if (facts.designationsChanged(s, designations)) {
                emitAll(false, b -> b.setDesignations(DesignationsChanged.newBuilder().setSeat(s).addAllDesignations(designations)));
            }
        }
    }

    /** Each battlefield object's tapped state as last reported (TapChanged), by entity ID. */
    private final Map<Long, Boolean> reportedTapped = new HashMap<>();

    /**
     * Permanents whose tapped state changed without Forge's tap event: undoing a mana ability when a payment is not
     * made untaps its source (CostTap.refund sets the state directly) and Forge reports only a battlefield update.
     */
    private void tapsWithoutEvent() {
        for (Player p : game.getRegisteredPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                long id = ids.idOf(c);
                Boolean was = reportedTapped.get(id);
                if (was != null && was != c.isTapped()) {
                    reportedTapped.put(id, c.isTapped());
                    boolean tapped = c.isTapped();
                    emitAll(false, b -> b.setTap(TapChanged.newBuilder().setId(id).setTapped(tapped)));
                }
            }
        }
    }

    /** The tapped state of permanents not reported yet (entered the battlefield) as they are now. */
    private void tapBaseline() {
        for (Player p : game.getRegisteredPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                reportedTapped.putIfAbsent(ids.idOf(c), c.isTapped());
            }
        }
    }

    /**
     * Protocol 36 (encoder 11 item E8): per seat, how many cards on top of its library it has looked at (scry, surveil)
     * since the library was last shuffled, still there. Kept from public events only (the arrangement's counts, cards
     * leaving or entering the library), so a shadow game whose hidden cards are samples, which it reorders to follow the
     * real game, keeps the same count.
     */
    private final Map<Integer, Integer> lookedTop = new HashMap<>();

    /**
     * A scry ({@code before}: Forge announces it before it moves the cards; the {@code toBottom} moves that follow each
     * take one off, so they are added here) or a surveil (announced after its moves: the cards put into the graveyard
     * have been taken off already) that kept {@code toTop} of the cards it looked at on top.
     */
    private void lookedAtTop(Player p, int toTop, int toBottom, int toGraveyard, boolean before) {
        if (p == null) {
            return;
        }
        int k = lookedTop.getOrDefault(seat(p), 0);
        int below = before ? Math.max(0, k - toTop - toBottom - toGraveyard) + toBottom : Math.max(0, k - toTop);
        lookedTop.put(seat(p), toTop + below);
    }

    /** E8: the events that change the count. */
    private void lookedTopEvent(GameEvent event) {
        if (event instanceof GameEventScry e) {
            // Forge announces a scry before it moves the cards
            lookedAtTop(game.getPlayer(e.player()), e.toTop(), e.toBottom(), 0, true);
        } else if (event instanceof GameEventSurveil e) {
            // and a surveil after
            lookedAtTop(game.getPlayer(e.player()), e.toLibrary(), 0, e.toGraveyard(), false);
        } else if (event instanceof GameEventShuffle e) {
            Player p = game.getPlayer(e.player());
            if (p != null) {
                lookedTop.remove(seat(p));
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
            Player owner = game.getPlayer(e.from().player());
            if (owner != null) {
                lookedTop.computeIfPresent(seat(owner), (s, k) -> Math.max(0, k - 1));
            }
        }
        if (!toLib) {
            return;
        }
        Player owner = game.getPlayer(e.to().player());
        Card c = game.findByView(e.card());
        if (owner == null || c == null || c.getZone() == null || !c.getZone().is(ZoneType.Library)) {
            return;
        }
        List<Card> lib = new ArrayList<>();
        c.getZone().getCards().forEach(lib::add);
        int idx = lib.indexOf(c);
        int k = lookedTop.getOrDefault(seat(owner), 0);
        if (fromLib && e.from().equals(e.to())) {
            if (idx > 0 && idx == lib.size() - 1) {
                lookedTop.put(seat(owner), Math.max(0, k - 1)); // to the bottom: out of the top part
            }
        } else if (idx >= 0 && idx < k) {
            lookedTop.put(seat(owner), idx);
        }
    }

    /** Protocol 36 (E8): the count for {@code p}, at most its library's size. */
    public int libraryTopKnownToOwner(Player p) {
        return Math.min(lookedTop.getOrDefault(seat(p), 0), p.getCardsIn(ZoneType.Library).size());
    }

    /** A seat arranged the top of a library (scry, surveil): kept for the LibraryArranged event of its stream. */
    void arranged(Player decider, List<Card> top, List<Card> bottom) {
        int s = seat(decider);
        facts.arranged(s, top, bottom);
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

    private void libraryArranged(Player owner, int toTop, int toBottom, int toGraveyard) {
        movedWithinLibraries();
        int s = seat(owner);
        emit(false, (viewer, b) -> {
            LibraryArranged.Builder a = LibraryArranged.newBuilder().setSeat(s).setLookedAt(toTop + toBottom + toGraveyard)
                .setToTop(toTop).setToBottom(toBottom).setToGraveyard(toGraveyard);
            for (Card c : arrangedBy.getOrDefault(viewer, List.of())) {
                LibraryPosition pos = arrangedPositions.containsKey(c) ? arrangedPositions.get(c) : facts.position(viewer, c);
                if (pos != null) {
                    a.addCards(KnownLibraryCard.newBuilder().setId(ids.idOf(c)).setPosition(pos));
                }
            }
            b.setLibraryArranged(a);
        });
        arrangedBy.clear();
        arrangedPositions.clear();
    }

    /** A mana ability activated as a priority action or while paying during resolution (Q6), after it resolved. */
    void manaAbilityActivated(Player p, SpellAbility sa) {
        ActivateManaAbility.Builder a = ActivateManaAbility.newBuilder().setSeat(seat(p))
            .setSourceId(ids.idOf(sa.getHostCard()));
        AbilityKey key = keys.abilityKey(sa);
        if (key != null) {
            a.setAbility(key);
        }
        if (sa.getManaPart() != null) {
            for (Mana m : sa.getManaPart().getLastManaProduced()) {
                a.addProduced(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
            }
        }
        reportAction(b -> b.setActivateManaAbility(a));
    }

    /** Chosen modes of a modal spell or ability: 0-based indices in oracle order (Q1). */
    /**
     * The modes each stack item was put on the stack with. Forge AI may reset a charm's chosen list after the cast
     * (CharmAi weighing the same spell again; GameActionUtil's rollback) while the chosen modes stay in its sub-ability
     * chain: the stack item keeps the modes its cast reported.
     */
    private final Map<SpellAbilityStackInstance, List<Integer>> stackModes = new java.util.WeakHashMap<>();

    /** The modes of a stack item: as Forge holds them, else as its cast reported them. */
    List<Integer> stackModes(SpellAbilityStackInstance si, SpellAbility sa) {
        List<Integer> m = modes(sa);
        return m.isEmpty() ? stackModes.getOrDefault(si, m) : m;
    }

    List<Integer> modes(SpellAbility sa) {
        SpellAbility root = sa.getRootAbility();
        List<Integer> out = new ArrayList<>();
        if (root.getApi() == forge.game.ability.ApiType.Charm && root.getSubAbility() != null) {
            // the chosen modes are chained as the charm's sub-abilities on both play paths; the chosen list is kept
            // only by Forge AI, and a cast on the human play path (a replayed cast, an agent's cast) leaves the list
            // Forge AI stored while weighing the card earlier (CharmAi), not the modes cast
            List<forge.game.spellability.AbilitySub> chain = new ArrayList<>();
            for (forge.game.spellability.AbilitySub s = root.getSubAbility(); s != null; s = s.getSubAbility()) {
                chain.add(s);
            }
            return modeIndices(sa, chain);
        }
        if (root.getChosenList() == null) {
            return out;
        }
        return modeIndices(sa, root.getChosenList());
    }

    /** Modes of {@code sa} as 0-based indices in oracle order (Q1), in the given order. */
    List<Integer> modeIndices(SpellAbility sa, List<forge.game.spellability.AbilitySub> modes) {
        List<Integer> out = new ArrayList<>();
        if (modes == null) {
            return out;
        }
        List<forge.game.spellability.AbilitySub> all = sa.getRootAbility().getAdditionalAbilityList("Choices");
        for (var chosen : modes) {
            int i = all.indexOf(chosen);
            if (i < 0) {
                for (int j = 0; j < all.size(); j++) {
                    if (all.get(j).getDescription().equals(chosen.getDescription())) {
                        i = j;
                        break;
                    }
                }
            }
            if (i >= 0) {
                out.add(i);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<SpellAbility> simultaneousEntries() {
        try {
            return new ArrayList<>((List<SpellAbility>) SIMULTANEOUS_ENTRIES.get(game.getStack()));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private Player controllerOf(SpellAbility sa) {
        return sa.getActivatingPlayer() != null ? sa.getActivatingPlayer() : sa.getHostCard().getController();
    }

    private boolean onStack(SpellAbility sa) {
        for (SpellAbilityStackInstance si : game.getStack()) {
            if (si.getSpellAbility().getId() == sa.getId()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Issues IDs to abilities that triggered since the last look (design: 엔티티 ID "유발된 순간"; Q4 order: APNAP, then
     * source ID, then ability key) and reports triggered abilities that left without being put on the stack.
     */
    private void pollTriggers() {
        List<SpellAbility> waiting = simultaneousEntries();
        waiting.addAll(beingStacked.values()); // Forge takes a player's entries out of the list before handing them over
        List<SpellAbility> fresh = new ArrayList<>();
        Set<Integer> waitingIds = new HashSet<>();
        for (SpellAbility sa : waiting) {
            waitingIds.add(sa.getId());
            if (sa.isTrigger() && !ids.hasTriggerId(sa)) {
                fresh.add(sa);
            }
        }
        if (!fresh.isEmpty()) {
            Player turn = game.getPhaseHandler().getPlayerTurn();
            List<Player> apnap = turn == null ? game.getRegisteredPlayers() : game.getPlayersInTurnOrder(turn);
            Map<Integer, Long> sources = new HashMap<>();
            Map<Integer, String> keyNames = new HashMap<>();
            for (SpellAbility sa : fresh) {
                sources.put(sa.getId(), triggerSource(sa));
                AbilityKey k = keys.abilityKey(sa);
                keyNames.put(sa.getId(), k == null ? "" : k.toString());
            }
            fresh.sort(java.util.Comparator.comparingInt((SpellAbility sa) -> apnap.indexOf(controllerOf(sa)))
                .thenComparingLong(sa -> sources.get(sa.getId()))
                .thenComparing(sa -> keyNames.get(sa.getId())));
            for (SpellAbility sa : fresh) {
                announceTrigger(sa, sources.get(sa.getId()));
            }
        }
        for (Map.Entry<Long, SpellAbility> e : new ArrayList<>(waitingTriggers.entrySet())) {
            SpellAbility sa = e.getValue();
            if (!waitingIds.contains(sa.getId()) && !onStack(sa)) {
                waitingTriggers.remove(e.getKey());
                emitAll(false, b -> b.setTriggerRemoved(TriggeredAbilityRemoved.newBuilder().setAbilityId(e.getKey())));
            }
        }
    }

    /** The source as it was when the ability triggered: before a move that made it trigger (dies, leaves). */
    private long triggerSource(SpellAbility sa) {
        Card host = sa.getHostCard();
        long id = ids.idOf(host);
        return movedInLastSync.contains(host.getId()) && ids.prevIdOf(id) != 0 ? ids.prevIdOf(id) : id;
    }

    private void announceTrigger(SpellAbility sa, long sourceId) {
        announceTrigger(sa, sourceId, false);
    }

    private void announceTrigger(SpellAbility sa, long sourceId, boolean now) {
        long id = ids.trigger(sa);
        waitingTriggers.put(id, sa);
        triggerSources.put(id, sourceId);
        long effectId = sa.isTrigger() ? facts.effectIdOf(sa.getTrigger()) : 0;
        AbilityTriggered.Builder t = AbilityTriggered.newBuilder().setAbilityId(id).setSourceId(sourceId).setEffectId(effectId)
            .setControllerSeat(seat(controllerOf(sa)));
        AbilityKey key = keys.abilityKey(sa);
        if (key != null) {
            t.setAbility(key);
        }
        if (now) {
            emitNow(b -> b.setAbilityTriggered(t));
        } else {
            emitAll(false, b -> b.setAbilityTriggered(t));
        }
    }

    /** A controller takes these entries out of the waiting list to put them on the stack (or drop them). */
    void beginStacking(List<SpellAbility> entries) {
        entries.forEach(sa -> beingStacked.put(sa.getId(), sa));
        beginAction(); // announces entries that triggered without a look in between
    }

    void endStacking(List<SpellAbility> entries) {
        entries.forEach(sa -> beingStacked.remove(sa.getId()));
        endAction(); // entries not put on the stack are reported removed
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
        List<Player> players = game.getRegisteredPlayers();
        int[] out = new int[all.size()];
        for (int i = 0; i < out.length; i++) {
            Card c = all.get(i);
            for (int s = 0; s < players.size(); s++) {
                if (visible(c, players.get(s))) {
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
        for (Player p : game.getRegisteredPlayers()) {
            if (visible(c, p)) {
                out.add(seat(p));
            }
        }
        return out;
    }

    /** Turn-start snapshot for every agent seat (design: 턴 시작 스냅샷). */
    private void snapshot() {
        syncZones();
        snapshotTurn = game.getPhaseHandler().getTurn();
        if (quiet) {
            return;
        }
        if (copyOnly) {
            // a search copy's snapshots go nowhere: only the library moves the observation would take in are taken in
            movedWithinLibraries();
            return;
        }
        for (int viewer : agentSeats) {
            TurnStartSnapshot s = TurnStartSnapshot.newBuilder().setGameId(gameId).setSeat(viewer)
                .setSeq(seq.get(viewer)).setObservation(observation(viewer)).build();
            log.write(LogRecord.newBuilder().setSnapshot(s).build());
            send(AdapterMessage.newBuilder().setSnapshot(s).build());
            // hidden state at the turn start too: the shadow game is rebuilt from the snapshot (phase 2)
            recordPrivileged(0, viewer);
        }
    }

    @Subscribe
    public void onEvent(GameEvent event) {
        if (deaf) {
            return;
        }
        try {
            translate(event);
        } catch (RuntimeException e) {
            stats.translationErrors++;
            throw e;
        }
    }

    private void translate(GameEvent event) {
        lookedTopEvent(event); // protocol 36 (E8): game state, kept also before the stream starts
        if (event instanceof GameEventGameStarted e) {
            firstPlayer = game.getPlayer(e.firstTurn()); // the play/draw choice is made: the match context shows it
            snapshot();
            return;
        }
        if (event instanceof GameEventTurnBegan) {
            snapshot();
            return;
        }
        if (snapshotTurn < 0) {
            return; // nothing is streamed before the first snapshot
        }
        if (event instanceof forge.game.event.GameEventCardChangeZone e && e.from() != null && e.from().equals(e.to())
                && e.to().zoneType() == ZoneType.Library) {
            Card c = game.findByView(e.card());
            if (c != null && c.getZone() != null && c.getZone().is(ZoneType.Library)) {
                List<Card> lib = new ArrayList<>();
                c.getZone().getCards().forEach(lib::add);
                int idx = lib.indexOf(c);
                withinLibrary.add(Map.entry(c, idx == lib.size() - 1 ? -1 : idx == 0 ? 1 : 0));
            }
            return; // collected until the effect has resolved: the cards it moves together are one group
        }
        if (event instanceof forge.game.event.GameEventSpellResolved) {
            movedWithinLibraries(); // the moves of one effect are one group
        }
        boolean action = event instanceof GameEventSpellAbilityCast || event instanceof GameEventLandPlayed
            || event instanceof GameEventAttackersDeclared || event instanceof GameEventBlockersDeclared;
        if (action) {
            actionDepth++; // IDs are issued now; the changes that came with the action follow its event
        }
        syncZones();
        if (event instanceof GameEventSpellAbilityCast e) {
            castOrActivate(e);
        } else if (event instanceof GameEventLandPlayed e) {
            Card land = game.findByView(e.land());
            long id = ids.idOf(land);
            Player p = land.getController();
            emitAction(b -> b.setPlayLand(PlayLand.newBuilder().setSeat(seat(p)).setCardId(ids.prevIdOf(id))
                .setLand(keys.faceKey(land, land.getCurrentState()))));
        } else if (event instanceof GameEventAttackersDeclared e) {
            Combat combat = game.getPhaseHandler().getCombat();
            if (combat != null) {
                DeclareAttackers.Builder d = DeclareAttackers.newBuilder().setSeat(seat(game.getPhaseHandler().getPlayerTurn()));
                for (Card a : combat.getAttackers()) {
                    d.addAttacks(Attack.newBuilder().setAttackerId(ids.idOf(a)).setDefender(ref(combat.getDefenderByAttacker(a))));
                }
                emitAction(b -> b.setDeclareAttackers(d));
            }
        } else if (event instanceof GameEventBlockersDeclared e) {
            Combat combat = game.getPhaseHandler().getCombat();
            Player defender = game.getPlayer(e.defendingPlayer());
            if (combat != null) {
                DeclareBlockers.Builder d = DeclareBlockers.newBuilder().setSeat(seat(defender));
                for (Card a : combat.getAttackers()) {
                    for (Card bl : combat.getBlockers(a)) {
                        if (bl.getController() == defender) {
                            d.addBlocks(Block.newBuilder().setBlockerId(ids.idOf(bl)).setAttackerId(ids.idOf(a)));
                        }
                    }
                }
                emitAction(b -> b.setDeclareBlockers(d));
            }
        } else if (event instanceof GameEventCardDamaged e) {
            Card target = game.findByView(e.card());
            Card source = e.source() == null ? null : game.findByView(e.source());
            emitAll(false, b -> b.setDamage(DamageDealt.newBuilder().setSourceId(ids.idOf(source))
                .setTarget(ref(target)).setAmount(e.amount())
                .setCombat(e.type() == GameEventCardDamaged.DamageType.Normal && game.getPhaseHandler().inCombat())));
        } else if (event instanceof GameEventPlayerDamaged e) {
            Player target = game.getPlayer(e.target());
            Card source = e.source() == null ? null : game.findByView(e.source());
            emitAll(false, b -> b.setDamage(DamageDealt.newBuilder().setSourceId(ids.idOf(source))
                .setTarget(ref(target)).setAmount(e.amount()).setCombat(e.combat())));
        } else if (event instanceof GameEventPlayerLivesChanged e) {
            Player p = game.getPlayer(e.player());
            emitAll(false, b -> b.setLife(LifeChanged.newBuilder().setSeat(seat(p))
                .setDelta(e.newLives() - e.oldLives()).setLife(e.newLives())));
        } else if (event instanceof GameEventCardCounters e) {
            Card c = game.findByView(e.card());
            emitAll(false, b -> b.setCounters(CountersChanged.newBuilder().setTarget(ref(c)).addAllCounters(counters(c))));
        } else if (event instanceof GameEventPlayerCounters e) {
            playerCounters(game.getPlayer(e.receiver()));
        } else if (event instanceof GameEventPlayerPoisoned e) {
            playerCounters(game.getPlayer(e.receiver()));
        } else if (event instanceof GameEventCardTapped e) {
            Card c = game.findByView(e.card());
            reportedTapped.put(ids.idOf(c), e.tapped());
            emitAll(false, b -> b.setTap(TapChanged.newBuilder().setId(ids.idOf(c)).setTapped(e.tapped())));
        } else if (event instanceof forge.game.event.GameEventZone e && e.zoneType() == ZoneType.Battlefield
                && e.mode() == EventValueChangeType.ComplexUpdate) {
            tapsWithoutEvent();
        } else if (event instanceof GameEventManaPool e) {
            if (e.mode() == EventValueChangeType.Cleared) {
                poolsCleared = true;
                syncFacts();
            }
        } else if (event instanceof GameEventScry e) {
            libraryArranged(game.getPlayer(e.player()), e.toTop(), e.toBottom(), 0);
        } else if (event instanceof GameEventSurveil e) {
            libraryArranged(game.getPlayer(e.player()), e.toLibrary(), 0, e.toGraveyard());
        } else if (event instanceof GameEventShuffle e) {
            Player p = game.getPlayer(e.player());
            syncZones(); // the cards' IDs before the shuffle
            facts.shuffled(p);
            reidentifyLibrary(p);
            recordPrivileged(0);
        } else if (event instanceof GameEventDayTimeChanged e) {
            emitAll(false, b -> b.setDayNight(DayNightChanged.newBuilder()
                .setDayNight(e.daytime() ? DayNight.DAY_NIGHT_DAY : DayNight.DAY_NIGHT_NIGHT)));
        }
        if (action) {
            endAction();
        }
    }

    private List<Counter> counters(GameEntity e) {
        List<Counter> out = new ArrayList<>();
        for (CounterType t : e.getCounters().elementSet()) {
            out.add(Counter.newBuilder().setKind(ObservationBuilder.counterName(t)).setCount(e.getCounters().count(t)).build());
        }
        return out;
    }

    private void playerCounters(Player p) {
        emitAll(false, b -> b.setCounters(CountersChanged.newBuilder().setTarget(ref(p)).addAllCounters(counters(p))));
    }

    /**
     * The optional costs (kicker, buyback, entwine, conspire) a Forge AI seat cast its spell with, as a public choice
     * after the cast. Forge AI does not choose them when it casts: it weighs each combination as an ability of its own
     * and plays one, so no chooseOptionalCosts is asked. Values name the costs (Forge's OptionalCost); none chosen is
     * an empty choice. A cast on the human play path (an agent's, a replayed one) records the choice it is asked, and
     * nothing more is recorded for it.
     */
    private void optionalCosts(Player p, SpellAbility sa) {
        boolean asked = optionalCostsAsked;
        optionalCostsAsked = false;
        if (asked) {
            return;
        }
        Card host = sa.getHostCard();
        boolean chosen = sa.getOptionalCosts().iterator().hasNext();
        boolean offered = chosen || host.hasKeyword(forge.game.keyword.Keyword.KICKER)
            || host.hasKeyword(forge.game.keyword.Keyword.BUYBACK) || host.hasKeyword(forge.game.keyword.Keyword.ENTWINE)
            || host.hasKeyword(forge.game.keyword.Keyword.CONSPIRE);
        if (!offered) {
            return;
        }
        List<ChoiceValue> values = new ArrayList<>();
        for (forge.game.spellability.OptionalCost c : sa.getOptionalCosts()) {
            values.add(ChoiceValue.newBuilder().setText(c.name()).build());
        }
        choice(p, DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseOptionalCosts", null, null, values);
        optionalCostsAsked = false; // recorded here for this cast
    }

    /** A chooseOptionalCosts choice was recorded since the last cast (the cast it belongs to records nothing more). */
    private boolean optionalCostsAsked;

    private void castOrActivate(GameEventSpellAbilityCast e) {
        SpellAbilityStackInstance si = null;
        for (SpellAbilityStackInstance s : game.getStack()) {
            if (s.getId() == e.si().getId()) {
                si = s;
            }
        }
        if (si == null) {
            return; // already resolved / countered before the event was handled
        }
        SpellAbility sa = si.getSpellAbility();
        Card host = sa.getHostCard();
        int seat = seat(si.getActivatingPlayer());
        long hostId = ids.idOf(host);
        // the source as it was when activated: before a cost (sacrifice) moved it
        long sourceId = sa.isSpell() ? hostId
            : idsAtActionStart.containsKey(host.getId()) ? idsAtActionStart.get(host.getId())
            : movedInLastSync.contains(host.getId()) ? ids.prevIdOf(hostId) : hostId;
        ids.setSource(si, sa.isTrigger() ? triggerSources.getOrDefault(ids.triggerId(sa), sourceId) : sourceId);
        if (sa.isTrigger() && !sa.isCopied()) {
            recordedTriggerTargets(sa, seat);
        }
        List<ObjectRef> targets = targets(sa);
        if (sa.isCopied()) {
            // copies are created, not cast: a spell copy was reported as ObjectCreated when it appeared on the stack
            if (!sa.isSpell()) {
                long copyId = ids.abilityId(si);
                emitAll(false, b -> b.setObjectCreated(ObjectCreated.newBuilder().setId(copyId)
                    .setKind(ObjectCreatedKind.OBJECT_CREATED_KIND_ABILITY_COPY).setZone(magicdosa.protocol.v1.Zone.ZONE_STACK)
                    .setOwnerSeat(seat).setControllerSeat(seat).setSourceId(sourceId)));
            }
            return;
        }
        List<Integer> chosenModes = modes(sa);
        if (!chosenModes.isEmpty()) {
            stackModes.put(si, chosenModes);
        }
        if (sa.isSpell()) {
            CastSpell.Builder c = CastSpell.newBuilder().setSeat(seat).setCardId(ids.prevIdOf(hostId)).setSpellId(hostId)
                .setSpell(keys.spellKey(sa)).addAllTargets(targets).addAllPayment(payment(sa)).addAllModes(modes(sa))
                .addAllCostIds(costIds(sa));
            if (sa.getXManaCostPaid() != null) {
                c.setX(sa.getXManaCostPaid());
            }
            emitAction(b -> b.setCastSpell(c));
            optionalCosts(si.getActivatingPlayer(), sa);
            return;
        }
        if (sa.isTrigger()) {
            if (!ids.hasTriggerId(sa)) {
                // not seen while waiting (put on the stack without passing the simultaneous-entry list)
                stats.note("trigger ID issued at stacking: " + host.getName());
                announceTrigger(sa, sourceId, true);
            }
            long abilityId = ids.abilityId(si);
            waitingTriggers.remove(abilityId);
            TriggeredAbilityStacked.Builder t = TriggeredAbilityStacked.newBuilder().setSeat(seat).setAbilityId(abilityId)
                .addAllTargets(targets).addAllPayment(payment(sa)).addAllModes(modes(sa));
            if (sa.getXManaCostPaid() != null) {
                t.setX(sa.getXManaCostPaid());
            }
            emitAction(b -> b.setTriggerStacked(t));
            return;
        }
        long abilityId = ids.abilityId(si);
        AbilityKey key = keys.abilityKey(sa);
        ActivateAbility.Builder a = ActivateAbility.newBuilder().setSeat(seat).setSourceId(sourceId).setAbilityId(abilityId)
            .addAllTargets(targets).addAllPayment(payment(sa)).addAllModes(modes(sa)).addAllCostIds(costIds(sa));
        if (key != null) {
            a.setAbility(key);
        }
        if (sa.getXManaCostPaid() != null) {
            a.setX(sa.getXManaCostPaid());
        }
        emitAction(b -> b.setActivateAbility(a));
    }

    /**
     * The objects a spell's or ability's costs used (sacrificed, discarded, exiled, tapped, returned), by the ID they
     * had when the action began, in Forge's order of cost kinds.
     */
    private List<Long> costIds(SpellAbility sa) {
        List<Long> out = new ArrayList<>();
        for (var cell : sa.getPaidHash().cellSet()) {
            if (cell.getValue() == null || cell.getColumnKey() == null || !cell.getColumnKey()) {
                continue; // only cards paid for the cost itself (intrinsic), not remembered by an effect
            }
            for (Card c : cell.getValue()) {
                long id = idsAtActionStart.getOrDefault(c.getId(), ids.idOf(c));
                if (id != 0 && !out.contains(id)) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    private List<ManaPayment> payment(SpellAbility sa) {
        List<ManaPayment> out = new ArrayList<>();
        java.util.Set<Integer> madeTold = new java.util.HashSet<>(); // Forge card IDs (the spent mana's source may be a copy)
        for (Mana m : sa.getPayingMana()) {
            // the source's ID when the action began: a source sacrificed for its mana (an Eldrazi Spawn) has left
            Card src = m.getSourceCard();
            long srcId = src == null ? 0 : idsAtActionStart.getOrDefault(src.getId(), ids.idOf(src));
            ManaAbilityUse.Builder u = ManaAbilityUse.newBuilder().setSourceId(srcId)
                .addProduced(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
            if (m.getManaAbility() != null && m.getManaAbility().getSourceSA() != null) {
                AbilityKey k = keys.abilityKey(m.getManaAbility().getSourceSA());
                if (k != null) {
                    u.setAbility(k);
                }
            }
            // a source that made more than the payment spent of it (a filter's second unit, floating): all it made,
            // on its first piece; the units it made that are still in the pool are the rest
            if (src != null && madeTold.add(src.getId())) {
                List<ManaUnit> made = new ArrayList<>();
                for (Mana spent : sa.getPayingMana()) {
                    if (spent.getSourceCard() != null && spent.getSourceCard().getId() == src.getId()) {
                        made.add(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(spent.getColor())).setAmount(1).build());
                    }
                }
                int spentCount = made.size();
                for (Mana floating : sa.getActivatingPlayer().getManaPool()) {
                    if (floating.getSourceCard() != null && floating.getSourceCard().getId() == src.getId()) {
                        made.add(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(floating.getColor())).setAmount(1).build());
                    }
                }
                if (made.size() > spentCount) {
                    u.addAllMade(made);
                }
            }
            out.add(ManaPayment.newBuilder().setAbility(u).build());
        }
        return out;
    }

    // ---- actions reported by the controllers ----

    void action(Player p, boolean engineHandled, Consumer<Event.Builder> body) {
        syncZones();
        emitAll(engineHandled, body);
    }

    /**
     * A public choice of {@code p} (protocol 9): one {@link ResolutionChoice} on every stream, the chooser's included,
     * with only what a human opponent could see or hear. Made where the choice is applied, before what it causes.
     */
    void choice(Player p, DecisionType type, String engineDecision, Collection<? extends GameObject> chosen,
                List<Integer> options, List<ChoiceValue> values) {
        syncZones();
        ResolutionChoice.Builder r = ResolutionChoice.newBuilder().setSeat(seat(p)).setType(type)
            .setEnginePrompt(engineDecision);
        r.setResolvingId(resolvingId());
        if (chosen != null) {
            for (GameObject o : chosen) {
                if (o != null) {
                    r.addChosen(ref(o));
                }
            }
        }
        if (options != null) {
            r.addAllOptions(options);
        }
        if (values != null) {
            r.addAllValues(values);
        }
        if (engineDecision.equals("chooseOptionalCosts")) {
            optionalCostsAsked = true;
        }
        emitAll(false, b -> b.setResolutionChoice(r));
    }

    /** Entity ID of the stack item resolving now, 0 when nothing resolves (no ID is issued here). */
    long resolvingId() {
        var stack = game.getStack();
        if (!stack.isResolving() || stack.isEmpty()) {
            return 0;
        }
        SpellAbilityStackInstance si = stack.peek();
        SpellAbility sa = si.getSpellAbility();
        if (sa.isSpell()) {
            return ids.idOf(sa.getHostCard());
        }
        return ids.hasAbilityId(si) ? ids.abilityId(si) : 0;
    }

    /**
     * Depth of {@link #reading} scopes. A read of the game state (agent-core's derived inputs read on the real game by
     * the runner's imitation hook, 2026-12-03) may make Forge ask a controller (a payment check asks for convoke cards);
     * those calls are no decisions of the game and are neither logged nor counted.
     */
    private int reading;

    /** Runs a read of the game with the controller calls it makes left out of the log and the counts. */
    public <T> T reading(java.util.function.Supplier<T> read) {
        reading++;
        try {
            return read.get();
        } finally {
            reading--;
        }
    }

    /** A record of an opponent's choice, or of an agent seat's intended delegation, for the log (no event). */
    void delegated(Player p, String engineDecision, DecisionType type, Collection<? extends GameObject> chosen) {
        delegated(p, isAgent(p), engineDecision, type, chosen);
    }

    /** {@code asAgent} false: an opponent's choice, also when an opponent controls an agent seat (deck item 4). */
    void delegated(Player p, boolean asAgent, String engineDecision, DecisionType type, Collection<? extends GameObject> chosen) {
        if (reading > 0) {
            return; // asked by a read of the game, not by the game (see reading)
        }
        if (asAgent) {
            stats.delegated(engineDecision, type);
            log.write(LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
                .setDecider(Decider.DECIDER_INTENDED_DELEGATION).setEngineDecision(engineDecision)).build());
        } else {
            log.write(LogRecord.newBuilder().setOpponentDecision(OpponentDecision.newBuilder()
                .setSeat(seat(p)).setEngineDecision(engineDecision)).build());
        }
    }

    /**
     * A decision method no classification covers yet (Forge AI answered). Counted for agent seats so the gap shows
     * (2026-11-06: no unrecorded decision may remain); logged like an intended delegation.
     */
    void unclassified(Player p, String method) {
        if (!isAgent(p) || reading > 0) {
            return;
        }
        stats.unclassified(method);
        log.write(LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
            .setDecider(Decider.DECIDER_INTENDED_DELEGATION).setEngineDecision("unclassified:" + method)).build());
    }

    // ---- decisions ----

    /**
     * The engine decision (Forge controller method, with its step) whose request is being asked now, "" outside one
     * and for the requests that name none (priority, targets, combat). An in-process client reads it while it decides
     * (a search copy answers the other seat's choices before the root from the record, which names the method).
     */
    String askingMethod = "";

    public String askingMethod() {
        return askingMethod;
    }

    /** Asks agent-core. The returned response, when present, satisfies the constraints. */
    Asked ask(Player p, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context) {
        return ask(p, p, type, candidates, constraints, context, List.of());
    }

    Asked ask(Player p, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context, List<Rejection> rejections) {
        return ask(p, p, type, candidates, constraints, context, rejections);
    }

    /** Asks again after the engine refused earlier answers to the same decision (Q15). */
    /** {@code decider} decides for {@code acting}: itself, or a player it controls (deck item 4). */
    Asked ask(Player decider, Player acting, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context, List<Rejection> rejections) {
        return ask(decider, acting, type, candidates, constraints, context, rejections, null);
    }

    /** {@code bundle}: this request is the next step of a step bundle (Q18), or null. */
    Asked ask(Player decider, Player acting, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context, List<Rejection> rejections, Bundle bundle) {
        if (forgeAiDepth > 0) {
            // a decision Forge AI asks itself while it computes a delegated answer (PlayerControllerAi calls its own
            // controller methods): part of that answer, Forge AI's too; no request, nothing recorded
            return new Asked(DecisionRequest.newBuilder().setGameId(gameId).setType(type).addAllCandidates(candidates)
                .setConstraints(constraints).build(), null, null, true);
        }
        Player p = decider;
        syncZones();
        if (snapshotTurn < 0) {
            snapshot();
        }
        int seat = seat(p);
        long decisionId = ++decisions;
        DecisionRequest.Builder requestBuilder = DecisionRequest.newBuilder()
            .setProtocolVersion(Versions.PROTOCOL).setGameId(gameId).setDecisionId(decisionId).setSeat(seat)
            .setAppliedSeq(seq.get(seat)).setSeed(requestSeed(sessionSeed, decisionId)).setType(type)
            .addAllCandidates(withoutCardNumbers(candidates)).setConstraints(constraints)
            .setContext(context == null ? DecisionContext.getDefaultInstance()
                : context.toBuilder().setEnginePrompt(withoutCardNumbers(context.getEnginePrompt())).build())
            .addAllRejections(rejections);
        if (!quiet) {
            requestBuilder.setObservation(observation(seat));
        } else {
            withinLibrary.clear(); // kept for the observation only
        }
        if (acting != decider) {
            requestBuilder.setActingSeat(seat(acting));
        }
        if (bundle != null) {
            if (bundle.steps == 0) {
                bundle.id = decisionId;
            }
            requestBuilder.setBundle(StepBundle.newBuilder().setId(bundle.id).setStep(++bundle.steps));
        }
        DecisionRequest request = requestBuilder.build();
        if (!quiet && !copyOnly) {
            recordPrivileged(decisionId, seat);
        }
        if (type == DecisionType.DECISION_TYPE_PRIORITY) {
            stats.priorityAsks++;
            if (candidates.stream().anyMatch(c -> !c.hasPass() && !(c.hasActivateAbility() && c.getActivateAbility().getManaAbility()))) {
                stats.priorityAsksWithAction++;
            }
        }
        DecisionResponse response;
        long waitStart = System.nanoTime(); // measurement only (throughput report), never part of a decision
        try {
            response = client.decide(request);
            stats.decideNanos += System.nanoTime() - waitStart;
        } catch (Exception e) {
            if (client instanceof DelegatingClient) {
                // an in-process client (the shadow, a search copy) has no stream to lose: its failure is a bug of
                // agent-core and must not turn into Forge AI's answer in a session whose log nobody reads (2026-11-29:
                // a pregame answer refused by the search let the shadow's Forge AI bottom other cards than the real
                // game). It goes up: the shadow records an error, a search copy a failed simulation.
                stats.inProcessFailures++;
                if (e instanceof RuntimeException r) {
                    throw r;
                }
                throw new IllegalStateException(type + ": the in-process client failed", e);
            }
            return new Asked(request, null, FallbackReason.FALLBACK_REASON_COMMUNICATION_ERROR);
        }
        if (client instanceof DelegatingClient d && d.delegateLast()) {
            return new Asked(request, null, null, true);
        }
        if (!valid(request, response)) {
            if (client instanceof DelegatingClient) {
                stats.inProcessFailures++;
                throw new IllegalStateException(type + ": the in-process client's answer " + response.getChosenList()
                    + " breaks the request's constraints " + com.google.protobuf.TextFormat.shortDebugString(
                        request.getConstraints()) + " (" + request.getCandidatesCount() + " candidates)");
            }
            return new Asked(request, response, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
        }
        return new Asked(request, response, null);
    }

    /** Whether {@code resp} answers {@code req} within its constraints (what {@link #ask} checks; the shadow, tests). */
    public static boolean answerFits(DecisionRequest req, DecisionResponse resp) {
        return valid(req, resp);
    }

    private static boolean valid(DecisionRequest req, DecisionResponse resp) {
        if (resp == null || resp.getDecisionId() != req.getDecisionId()) {
            return false;
        }
        Set<Integer> seen = new HashSet<>();
        for (int i : resp.getChosenList()) {
            if (i < 0 || i >= req.getCandidatesCount() || !seen.add(i)) {
                return false;
            }
        }
        int n = resp.getChosenCount();
        SelectionConstraints c = req.getConstraints();
        // a payment step may stop (min 0: no answer is "done"); a single pick from the pool must name one
        boolean mayStop = req.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT && c.getMin() == 0;
        if (!mayStop && (n < c.getMin() || n > c.getMax())) {
            return false;
        }
        for (DecisionStep s : resp.getStepsList()) {
            if (s.getDecider() == Decider.DECIDER_UNINTENDED_FALLBACK) {
                return false;
            }
        }
        return true;
    }

    /** Logs what happened for a decision that was asked. */
    /** Logs an answer the engine refused (Q15); the decision is asked again. Not a fallback. */
    void recordRejected(Asked asked, String engineDecision, String reason, DecisionStats.RejectionKind kind) {
        stats.rejected(engineDecision, asked.request().getType(), kind);
        log.write(LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder().setRequest(asked.request())
            .setResponse(asked.response()).setDecider(Decider.DECIDER_MODEL).setEngineDecision(engineDecision)
            .setRejection(kind + ": " + reason)).build());
    }

    /** The seat chose an action past the repeat cap: it passes instead, recorded as a safety cap (not a fallback). */
    void recordSafetyCap(Asked asked, String engineDecision, Candidate chosen) {
        safetyCap(engineDecision + ": " + chosen.getActionCase());
        log.write(LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder().setRequest(asked.request())
            .setResponse(asked.response()).setDecider(Decider.DECIDER_MODEL).addApplied(0)
            .setEngineDecision("safety_cap:" + engineDecision)).build());
    }

    void safetyCap(String what) {
        stats.safetyCaps++;
        stats.note("safety cap: " + what);
    }

    /**
     * A delegated decision (see {@link DelegatingClient}): {@code forgeAi} gives Forge AI's answer as candidate indices
     * of the request. The result is an answer like agent-core's, its step marked as an intended delegation, so the
     * caller goes on as usual (and logs it as a delegation); an answer that maps to no candidate (or breaks the
     * constraints) becomes an unintended fallback, counted by decision type. Not delegated: {@code asked} unchanged.
     */
    private Map<Player, List<forge.game.mana.Mana>> pools() {
        Map<Player, List<forge.game.mana.Mana>> out = new HashMap<>();
        for (Player p : game.getRegisteredPlayers()) {
            List<forge.game.mana.Mana> pool = new ArrayList<>();
            p.getManaPool().forEach(pool::add);
            out.put(p, pool);
        }
        return out;
    }

    /**
     * Forge AI weighing its answer pays costs on trial: it spends pool mana and puts it back, at the end of the pool.
     * A pool's order is public and Forge pays from it in order, so a pool Forge AI went through would later spend
     * other mana than the same pool of a seat that did not ask Forge AI (the real game, whose answers come from the
     * shadow). The pools go back to their order (only when they hold the same mana; no events).
     */
    private static void restorePoolOrders(Map<Player, List<forge.game.mana.Mana>> before) {
        before.forEach((p, order) -> {
            List<forge.game.mana.Mana> now = new ArrayList<>();
            p.getManaPool().forEach(now::add);
            if (now.size() != order.size()) {
                return;
            }
            java.util.Set<forge.game.mana.Mana> a = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            a.addAll(now);
            boolean same = true;
            for (int i = 0; i < order.size(); i++) {
                if (!a.contains(order.get(i))) {
                    return;
                }
                same &= order.get(i) == now.get(i);
            }
            if (same) {
                return;
            }
            for (forge.game.mana.Mana m : now) {
                p.getManaPool().removeManaNoEvent(m);
            }
            for (forge.game.mana.Mana m : order) {
                p.getManaPool().addManaNoEvent(m);
            }
        });
    }

    Asked resolveDelegation(Asked asked, java.util.function.Supplier<List<Integer>> forgeAi, String engineDecision) {
        if (!asked.delegate()) {
            return asked;
        }
        DecisionRequest req = asked.request();
        boolean nested = forgeAiDepth > 0;
        if (!nested) {
            delegationDetail = null;
            substitution = null;
        }
        List<Integer> chosen = null;
        java.util.function.UnaryOperator<DecisionResponse> annotate = forgeAi == null ? null
            : ((DelegatingClient) client).beforeDelegation(this, game, req);
        if (forgeAi != null) {
            forgeAiDepth++;
            Map<Player, List<forge.game.mana.Mana>> pools = nested ? null : pools();
            try {
                chosen = forgeAi.get();
            } catch (RuntimeException e) {
                stats.note("Forge AI's answer failed (" + engineDecision + "): " + e);
            } finally {
                forgeAiDepth--;
                if (pools != null) {
                    restorePoolOrders(pools);
                }
            }
        }
        boolean substituted = !nested && substitution != null;
        DecisionResponse resp = chosen == null ? null : DecisionResponse.newBuilder().setGameId(req.getGameId())
            .setDecisionId(req.getDecisionId()).addAllChosen(chosen)
            .addSteps(DecisionStep.newBuilder().setDecider(Decider.DECIDER_INTENDED_DELEGATION).setSubstituted(substituted))
            .build();
        if (resp != null && annotate != null) {
            resp = annotate.apply(resp);
        }
        if (nested) {
            return resp == null || !valid(req, resp) ? new Asked(req, null, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION)
                : new Asked(req, resp, null);
        }
        DelegatingClient d = (DelegatingClient) client;
        if (resp == null || !valid(req, resp)) {
            stats.note("Forge AI's answer matched no candidate: " + req.getType() + " " + engineDecision);
            d.unmapped(req, delegationDetail == null ? engineDecision : engineDecision + ": " + delegationDetail);
            return new Asked(req, null, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
        }
        d.delegated(req, chosen, engineDecision, substituted);
        return new Asked(req, resp, null);
    }

    /** Why the delegated answer being computed is not Forge AI's own (null: it is); see {@link #substituted}. */
    private String substitution;

    /**
     * The delegated answer being computed stands in for Forge AI's own, which matched no candidate (its action is not
     * offered: it passes instead). Marked on the answer (DecisionStep.substituted) and counted (audit 2026-11-29, S4).
     */
    void substituted(String why) {
        if (forgeAiDepth <= 1) {
            substitution = why;
        }
    }

    /** What Forge AI answered, for the report of an answer that maps to no candidate. */
    private String delegationDetail;

    void delegationDetail(String detail) {
        if (forgeAiDepth <= 1) {
            delegationDetail = detail;
        }
    }

    /** Depth of Forge AI computing a delegated answer (decisions asked inside it are part of it). */
    private int forgeAiDepth;

    void record(Asked asked, List<Integer> applied, String engineDecision, boolean fellBack, FallbackReason reason) {
        if (asked.request().getDecisionId() == 0) {
            return; // asked by Forge AI inside a delegated answer: not a decision of its own
        }
        DecisionRecord.Builder r = DecisionRecord.newBuilder().setRequest(asked.request()).setEngineDecision(engineDecision)
            .addAllApplied(applied);
        if (asked.response() != null) {
            r.setResponse(asked.response());
        }
        if (fellBack) {
            r.setDecider(Decider.DECIDER_UNINTENDED_FALLBACK).setFallbackReason(reason);
            stats.fallback(engineDecision + ": " + reason);
        } else if (asked.response() != null && asked.response().getStepsCount() > 0
                && asked.response().getSteps(0).getDecider() == Decider.DECIDER_INTENDED_DELEGATION) {
            // agent-core answered with the shadow game's Forge AI (design: 의도된 위임)
            r.setDecider(Decider.DECIDER_INTENDED_DELEGATION);
            stats.delegated(engineDecision + (asked.response().getSteps(0).getSubstituted()
                ? "(shadow Forge AI, substituted)" : "(shadow Forge AI)"), asked.request().getType());
        } else {
            r.setDecider(Decider.DECIDER_MODEL);
            stats.decided(asked.request().getType());
        }
        log.write(LogRecord.newBuilder().setDecision(r).build());
    }

    private void recordPrivileged(long decisionId) {
        for (int seat : agentSeats) {
            recordPrivileged(decisionId, seat);
        }
    }

    private void recordPrivileged(long decisionId, int seat) {
        PrivilegedRecord r = PrivilegedRecord.newBuilder().setSeq(seq.get(seat)).setSeat(seat).setDecisionId(decisionId)
            .setPrivileged(observations.privileged(seat)).build();
        log.write(LogRecord.newBuilder().setPrivileged(r).build());
        if (mode == Mode.MODE_TRAINING) {
            privileged.add(r);
        }
    }

    /** Why the game ended (Q13): the loser's loss reason, or a card that wins the game. */
    private GameEndReason endReason(GameOutcome outcome) {
        if (outcome.getWinCondition() == forge.game.GameEndReason.WinsGameSpellEffect) {
            return GameEndReason.GAME_END_REASON_CARD_EFFECT;
        }
        for (Player p : game.getRegisteredPlayers()) {
            if (p.getOutcome() == null || p.getOutcome().lossState == null) {
                continue;
            }
            GameLossReason r = p.getOutcome().lossState;
            switch (r) {
                case LifeReachedZero:
                    return GameEndReason.GAME_END_REASON_LIFE;
                case Poisoned:
                    return GameEndReason.GAME_END_REASON_POISON;
                case Milled:
                    return GameEndReason.GAME_END_REASON_DECKED;
                case Conceded:
                    return GameEndReason.GAME_END_REASON_CONCEDE;
                case SpellEffect:
                    return GameEndReason.GAME_END_REASON_CARD_EFFECT;
                default:
                    break;
            }
        }
        return GameEndReason.GAME_END_REASON_LIFE;
    }

    /**
     * Logs the game end and sends it (with privileged data in training mode). Call after the game is over. The log is
     * written first, so a game Forge ended keeps its game-over record when agent-core is gone (the send then throws).
     */
    public GameOver finish() {
        RuntimeException failed = null;
        try {
            syncZones();
        } catch (RuntimeException e) {
            failed = e; // agent-core gone: the moves are logged, the result still is
        }
        if (log != LogSink.DISCARD && failed == null) {
            // the hidden state at the end: verification 1 takes a library order a scry or surveil left from the next
            // hidden-state record, and after the last decision of ours there was none (the other seat's Preordain in
            // the turn it won: the shadow drew another card and played on past the end)
            recordPrivileged(0);
        }
        GameOver over = outcome().toBuilder().addAllPrivileged(privileged).build();
        log.write(LogRecord.newBuilder().setGameOver(over).build());
        ended = true;
        if (failed != null) {
            throw failed;
        }
        send(AdapterMessage.newBuilder().setGameOver(over).build());
        return over;
    }

    /** Whether the log already ends with the game's last record ({@link #finish()} or {@link #abort(Throwable)}). */
    public boolean ended() {
        return ended;
    }

    /**
     * Logs that the game stopped before it ended (protocol 20 {@code GameAborted}), unless its last record is already
     * written. Nothing is sent: agent-core is usually what failed. Returns the record, or null when none was written.
     */
    public GameAborted abort(Throwable cause) {
        if (ended) {
            return null;
        }
        ended = true;
        GameAborted a = GameAborted.newBuilder().setGameId(gameId).setTurns(game.getPhaseHandler().getTurn())
            .setCause(causeText(cause)).build();
        log.write(LogRecord.newBuilder().setAborted(a).build());
        return a;
    }

    /** "<class>: <message>" of an exception and its causes, joined by " <- ". */
    public static String causeText(Throwable t) {
        StringBuilder b = new StringBuilder();
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
            if (b.length() > 0) {
                b.append(" <- ");
            }
            b.append(c.getClass().getSimpleName());
            if (c.getMessage() != null) {
                b.append(": ").append(c.getMessage());
            }
        }
        return b.toString();
    }

    /** The game end as {@link #finish()} reports it (winner, reason, turns), without the privileged records; not sent. */
    public GameOver outcome() {
        GameOutcome outcome = game.getOutcome();
        GameOver.Builder g = GameOver.newBuilder().setGameId(gameId).setTurns(game.getPhaseHandler().getTurn());
        if (outcome != null && !outcome.isDraw() && outcome.getWinningPlayer() != null) {
            Player winner = null;
            for (Player p : game.getRegisteredPlayers()) {
                if (p.getLobbyPlayer() == outcome.getWinningLobbyPlayer()) {
                    winner = p;
                }
            }
            if (winner != null) {
                g.setWinnerSeat(seat(winner));
            }
            g.setReason(endReason(outcome));
        } else {
            g.setReason(GameEndReason.GAME_END_REASON_DRAW);
        }
        return g.build();
    }

}
