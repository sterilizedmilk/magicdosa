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
 * One shadow game following a recorded real game from one seat's stream (design: 그림자·탐색; phase 2 verification
 * ①: the hidden cards are the real ones, from the log's privileged records).
 *
 * The shadow is rebuilt from the first turn-start snapshot and then runs Forge's own loop
 * ({@link PhaseHandler#mainLoopStep()}) on a thread named "Game-shadow-…" (2026-11-10 decision). The seat's controller
 * is the same decision layer the real game uses ({@link AgentPlayerController}); its requests are the sync points: the
 * shadow's request is fingerprinted against the real one and answered with the real response. The other seat is
 * replayed from its recorded actions and choices ({@link ReplayAiController}). The shadow's own events and turn-start
 * snapshots are compared with the real ones too (events as a diagnostic; snapshots count as turn-start decision
 * points). Offline every answer is already in the record, so nothing parks; live, the sources would wait.
 */
public final class ShadowGame {
    // collaborators: each holds the state and logic of one family (their fields: ShadowStateCensusTest)
    final ShadowSearchBridge searchBridge = new ShadowSearchBridge(this);
    final ShadowLibrary shadowLibrary = new ShadowLibrary(this);

    /**
     * Seats an effect under way took library cards from (see {@link #libraryTakenDuringResolution}); cleared by a
     * restore and a rebuild (a new turn start).
     */
    final Map<Integer, Long> libraryTaken = new java.util.TreeMap<>();

    /**
     * Verification ②: once an effect that took cards from a seat's library has resolved, the cards the record takes from
     * that library next go on top again. The other seat's dig (Narset: look at the top four, take one, the rest to the
     * bottom) names only the card it takes when that seat is Forge AI; the cards put on top at the decision before it
     * held the card a later draw takes right under it, so the shadow's own dig sent that card to the bottom with the
     * three unnamed ones and the draw took another object (Azorius mirror m5-g1 turn 16, 2026-12-09: Narset, then Geier
     * Reach Sanitarium before seat 0's next decision; L2 library objects at its discard, the rest of the turn without
     * search).
     */
    private void libraryTakenDuringResolution(Event e) {
        boolean resolving = game.getStack().isResolving();
        if (resolving && e.getBodyCase() == Event.BodyCase.ZONE_MOVE
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
            libraryTaken.merge(e.getZoneMove().getOwnerSeat(), recordSeqOfMove(e), Math::max);
        } else if (!resolving && !libraryTaken.isEmpty()) {
            for (Map.Entry<Integer, Long> t : libraryTaken.entrySet()) {
                // from where the record stands after the effect, not from the shadow's own event number: the shadow
                // emits fewer events than the real game (the viewer's looks of a dig come as reveals in the record
                // only), so its number lags, and the dig's looks, already done, would count as cards still to leave
                // the top: back on top above the card the next draw takes (Azorius search cell 3-g1 turn 55, 12-13:
                // the dig's rest went to the bottom, then back on top, and the draw took one of them; identity swap
                // failed, search skipped)
                shadowLibrary.departuresOnTop(t.getKey(), Math.max(e.getSeq(), t.getValue()));
            }
            libraryTaken.clear();
        }
    }

    /** The record's number of the move {@code e} (same new ID), else the shadow's own number. */
    private long recordSeqOfMove(Event e) {
        long id = e.getZoneMove().getId();
        for (Event r : rec.events.subMap(Math.max(0, e.getSeq() - 400), true, e.getSeq() + 400, true).values()) {
            if (r.getBodyCase() == Event.BodyCase.ZONE_MOVE && r.getZoneMove().getId() == id
                    && r.getZoneMove().getPrevId() == e.getZoneMove().getPrevId()) {
                return r.getSeq();
            }
        }
        return e.getSeq();
    }
    final ShadowIdentity shadowIdentity = new ShadowIdentity(this);
    final ShadowRecovery shadowRecovery = new ShadowRecovery(this);
    final ShadowCompare shadowCompare = new ShadowCompare(this);

    /** Unwinds the shadow thread (an Error, so that Forge's catch (Exception) blocks do not swallow it). */
    static final class Unwind extends Error {
        /**
         * END: stop; RESTORE: recovery ① (turn-start memento, the turn again); REBUILD: rebuild from a real snapshot;
         * NEXT_TURN: recovery ③ when the shadow cannot go on in this turn: the rest of the turn is decided without
         * search, and tracking resumes from the real snapshot of the next turn.
         */
        enum Kind { END, RESTORE, REBUILD, NEXT_TURN }

        final String why;
        final Kind kind;
        /** NEXT_TURN: the real turn the shadow gave up in. */
        final int turn;

        Unwind(String why, Kind kind) {
            this(why, kind, -1);
        }

        Unwind(String why, Kind kind, int turn) {
            super(why, null, false, false);
            this.why = why;
            this.kind = kind;
            this.turn = turn;
        }
    }

    /** What the run measured. */
    public static final class Result implements java.io.Serializable {
        public final String game;
        /** Decisions as first asked (the gate) and after recovery; decided without search after recovery failed. */
        public int decisions, decisionsMatched, decisionsMatchedAfterRecovery, searchSkipped;
        /**
         * Derived-input parity (measurement only, {@code -Dmagicdosa.shadow.derivedParity=true}, 2026-12-03): at each
         * decision whose fingerprint matched and whose logged answer carries derived inputs (an imitation log, read on
         * the real game), each part read again on the shadow: field -> {same, different}; samples of differences.
         * Decisions whose answer carries none are counted apart.
         */
        public final java.util.Map<String, long[]> derivedParity = new java.util.TreeMap<>();
        public final List<String> derivedParitySamples = new ArrayList<>();
        public int derivedParityAbsent;
        /** Decisions where a mana pool took the real (public) order (verification of public state; counted). */
        public int poolOrders;
        /**
         * Event-log replay (Q19): the other seat's recorded actions and public choices since the last (re)build and how
         * many of them the replay used; whether the shadow ended as the log did (winner, reason, turns); and whether the
         * game was reproduced end to end (every decision at the first try, no recovery, every recorded action of the
         * other seat used, no replay problem, the same end).
         */
        public int opponentRecorded, opponentReplayed;
        public String endReal = "", endShadow = "";
        public boolean sameEnd, reproduced;
        /** Verification ②: belief samples drawn, samples that found no fitting 60, identity swaps and their failures. */
        public int samples2, sampleFailures, identitySwaps, identitySwapFailures, sixtyChanges;
        /** Verification ②: library cards that traded places with their IDs to be where the real game looked next. */
        public int libraryReorders;
        /** Recoveries: ① memento and the turn again, ② rebuild from the turn-start snapshot, ③ search skip. */
        public int recoveries1, recoveries2, recoveries3;
        public int mementos, libraryCorrections, hostRepairs;
        public long mementoNanos, restoreNanos;
        public final Map<Fingerprint.Level, Integer> mismatchesByLevel = new TreeMap<>();
        /**
         * Turn-boundary headers (shard schema 12, 2026-12-04 F4): per game turn, the viewer's value-only request at the
         * start of that turn ({@link magicdosa.agent.search.BoundaryHeader#turnStart}), the serialized DecisionRequest,
         * as last built (a recovery that replays the turn builds it again). Off: {@code -Dmagicdosa.shadow.boundaryRows=false}.
         */
        public final TreeMap<Integer, byte[]> boundaryHeaders = new TreeMap<>();
        public int criticalMismatches, minorOnlyMismatches;
        public int snapshots, snapshotsMatched;
        /** Shadow events, those found in order in the record (diagnostic; {@link ShadowGame#alignedEvent}). */
        public int events, eventsMatched;
        /** Record events of the stream; those no shadow event matched, by kind ({@link ShadowGame#recordEventKind}). */
        public int recordEvents;
        public final Map<String, Integer> recordEventsUnmatched = new TreeMap<>();
        public int rebuilds;
        public final List<String> gaps = new ArrayList<>();
        /**
         * Measurement (planning item 17): why a recovery did not hold, by kind of difference (paths without IDs and
         * values), and the search-skipped decisions by the cause of their skip.
         */
        public final Map<String, Integer> recovery1Failed = new TreeMap<>(), recovery2Failed = new TreeMap<>(),
            skippedBy = new TreeMap<>();
        public final List<String> replayMismatches = new ArrayList<>();
        /** The first differences seen (a few per game), with the decision they came from. */
        public final List<String> samples = new ArrayList<>();
        public final List<String> eventSamples = new ArrayList<>();
        public String end = "";
        public String error;
        /**
         * The error in full (live mode logs it once per stop): where the shadow was (thread, record decision, turn) and
         * the exception with its causes and stack traces, bounded in size.
         */
        public String errorDetail;
        public long millis;

        Result(String game) {
            this.game = game;
        }

        /** A copy that a shadow thread still running cannot change. */
        synchronized Result copy() {
            Result r = new Result(game);
            r.decisions = decisions;
            r.decisionsMatched = decisionsMatched;
            r.decisionsMatchedAfterRecovery = decisionsMatchedAfterRecovery;
            r.searchSkipped = searchSkipped;
            r.recoveries1 = recoveries1;
            r.recoveries2 = recoveries2;
            r.recoveries3 = recoveries3;
            r.mementos = mementos;
            r.mementoNanos = mementoNanos;
            r.restoreNanos = restoreNanos;
            r.mismatchesByLevel.putAll(mismatchesByLevel);
            r.recovery1Failed.putAll(recovery1Failed);
            r.recovery2Failed.putAll(recovery2Failed);
            r.skippedBy.putAll(skippedBy);
            r.criticalMismatches = criticalMismatches;
            r.minorOnlyMismatches = minorOnlyMismatches;
            r.snapshots = snapshots;
            r.snapshotsMatched = snapshotsMatched;
            r.events = events;
            r.eventsMatched = eventsMatched;
            r.recordEvents = recordEvents;
            r.recordEventsUnmatched.putAll(recordEventsUnmatched);
            r.rebuilds = rebuilds;
            r.hostRepairs = hostRepairs;
            r.poolOrders = poolOrders;
            r.opponentRecorded = opponentRecorded;
            r.opponentReplayed = opponentReplayed;
            r.endReal = endReal;
            r.endShadow = endShadow;
            r.sameEnd = sameEnd;
            r.reproduced = reproduced;
            r.samples2 = samples2;
            r.sampleFailures = sampleFailures;
            r.identitySwaps = identitySwaps;
            r.identitySwapFailures = identitySwapFailures;
            r.sixtyChanges = sixtyChanges;
            r.libraryReorders = libraryReorders;
            r.libraryCorrections = libraryCorrections;
            r.gaps.addAll(new ArrayList<>(gaps));
            r.replayMismatches.addAll(new ArrayList<>(replayMismatches));
            r.samples.addAll(new ArrayList<>(samples));
            r.eventSamples.addAll(new ArrayList<>(eventSamples));
            r.end = end;
            r.error = error;
            r.errorDetail = errorDetail;
            return r;
        }
    }

    /**
     * Live mode (the shadow Forge AI policy): the record grows while the real game runs. The shadow runs only while
     * the real game waits for the answer to its newest request, so it never runs past the real stream; the newest
     * request is answered by the shadow game's Forge AI (an intended delegation) while the shadow tracks, otherwise
     * without the shadow (counted with the reason).
     */
    public interface Live {
        /** The newest real request, not answered yet; null once the game is over. */
        DecisionRequest pending();

        /** Whether the real game is over (its end is in the record). */
        boolean over();

        /**
         * Answers the pending request (it joins the record with its answer) and waits until the next request or the
         * game over is in the record.
         */
        void answer(DecisionResponse response, String how);

        /** An answer without the shadow (the network alone; here the random policy), counted with its reason. */
        DecisionResponse withoutShadow(DecisionRequest request, String why);

        /**
         * Forge AI's answer matched no real candidate: no answer goes to the real game (an unintended fallback there,
         * counted by decision type); the record keeps an unknown answer. Waits like {@link #answer}.
         */
        void unmapped(DecisionRequest request, String engineDecision, String why);

        /** The search settings when the policy searches (phase 3), else null (the shadow's Forge AI answers). */
        /** Mulligans {@code seat} must take before it decides freely (handicap measurement; 0 without one). */
        default int forcedMulligans(int seat) {
            return 0;
        }

        default magicdosa.agent.search.SearchConfig search() {
            return null;
        }

        /** A search answered the pending request: counted by outcome. */
        default void searched(magicdosa.agent.search.SearchResult result, java.util.Map<String, Integer> counts) {
        }

        /** The viewer's turn-boundary header of turn {@code turn} (shard schema 12); a later one replaces it. */
        default void boundary(int turn, DecisionRequest header) {
        }
    }

    /**
     * Copy fidelity (2026-12-02): per seat, the cards on top of its library at the anchor as the record shows them to the
     * viewer since ({@link #departures}: taken or looked at from the top, in that order), as the shadow's Forge card
     * numbers now; -1 for a card whose ID is hidden (put on the bottom by a scry) or that has no card now.
     */
    /** {@link #anchorTops} leaves the looks still open at the root out (default; off for the regression test only). */
    public static volatile boolean OPEN_LOOKS_OUT = true;

    /**
     * Measurement only ({@code SearchReplay} with {@code -Dfollow=true}): the recorded answer to the request being
     * replayed. The shadow searches it as usual, then plays this answer, so every search setting is measured on the
     * same roots (the recorded game's).
     */
    static volatile DecisionResponse FOLLOW;

    /** Measurement only (with {@link #FOLLOW}): the search's own answer to the followed request, judged in its place. */
    static volatile DecisionResponse FOLLOW_OWN;

    /**
     * Measurement only (with {@link #FOLLOW}): the decision IDs to search; any other followed request gets the recorded
     * answer without a search. Null: search all.
     */
    static volatile java.util.Set<Long> SEARCH_ONLY;

    /**
     * Measurement only (with {@link #FOLLOW}; PlayoutCutCompare): runs the searches of a followed request in place of the
     * one search, given the request and the search (it may search the same root many times, with other settings or
     * seeds), and returns the answer to play. Null: one search.
     */
    static volatile java.util.function.BiFunction<DecisionRequest, java.util.function.Function<DecisionRequest, DecisionResponse>,
        DecisionResponse> SEARCHES;

    /** Measurement only: XORed into each search's seed, to measure how much an answer depends on the seed (0: none). */
    static final long SEED_SALT = Long.getLong("magicdosa.search.seedSalt", 0);

    /** Tests only: the live decision at which the shadow thread hangs once per JVM (0: never). */
    static long HANG_TEST_AT = Long.getLong("magicdosa.shadowHangTestAt", 0);

    /**
     * With {@code -Dmagicdosa.shadowHangTestOnce=<file>} the test hang fires in one agent-core only (the first that
     * creates the file), so the agent-core a harness starts after it plays the match again without hanging.
     */
    private static boolean hangTestFirstTime() {
        String once = System.getProperty("magicdosa.shadowHangTestOnce");
        if (once == null) {
            return true;
        }
        try {
            java.nio.file.Files.createFile(java.nio.file.Path.of(once));
            return true;
        } catch (java.io.IOException e) {
            return false; // already fired in an earlier agent-core
        }
    }
    static final java.util.concurrent.atomic.AtomicBoolean HANG_TEST_FIRED = new java.util.concurrent.atomic.AtomicBoolean();
    /** Tests only: the decision whose search throws a StackOverflowError once per JVM (0: never). */
    static long SEARCH_ERROR_TEST_AT = 0;
    /** Tests only: the search at this decision makes each simulation take SLOW_SEARCH_TEST_MS (0: none). */
    static long SLOW_SEARCH_TEST_AT = 0;
    static long SLOW_SEARCH_TEST_MS = 0;
    static final java.util.concurrent.atomic.AtomicBoolean SEARCH_ERROR_TEST_FIRED = new java.util.concurrent.atomic.AtomicBoolean();
    /** Tests only: the live decision at which the shadow thread throws once per JVM (0: never). */
    static long ERROR_TEST_AT = 0;
    static final java.util.concurrent.atomic.AtomicBoolean ERROR_TEST_FIRED = new java.util.concurrent.atomic.AtomicBoolean();

    /** The record marks an answer the shadow does not know (an unintended fallback of the real game) with this ID. */
    static final long UNKNOWN_ANSWER = 0;

    final Live live;
    final GameRecord rec;
    final CardKeys keys;
    private final boolean forcedRegeneration;
    final boolean beliefSamples;
    final Result result;
    final int viewer;
    final int opponent;

    // cursors into the record
    int decisionIdx;
    final List<Event> opponentRecord = new ArrayList<>();
    int opponentIdx;
    final Set<Integer> opponentUsed = new java.util.HashSet<>();

    Game game;
    ForgeGameSession session;
    /** Games each seat has won in the match, as the rebuilt session has them (for search copies). */
    int[] gamesWon = new int[2];
    /** Real decision ID -> matched, at the first attempt and as last seen (after recoveries). */
    final Map<Long, Boolean> firstTry = new TreeMap<>(), lastTry = new TreeMap<>();

    public ShadowGame(GameRecord rec, CardKeys keys, boolean forcedRegeneration) {
        this(rec, keys, forcedRegeneration, false);
    }

    /**
     * {@code beliefSamples}: verification ② (design: 개요 2단계): the hidden cards are a belief sample instead of the
     * real ones (BeliefSampler at every (re)build); identities are swapped when the real game shows them; nothing hidden
     * is taken from the privileged records.
     */
    public ShadowGame(GameRecord rec, CardKeys keys, boolean forcedRegeneration, boolean beliefSamples) {
        this(rec, keys, forcedRegeneration, beliefSamples, null);
    }

    /** Live mode (verification ② on belief samples, the record filled as the real game runs). */
    public ShadowGame(GameRecord rec, CardKeys keys, Live live) {
        this(rec, keys, false, true, live);
    }

    private ShadowGame(GameRecord rec, CardKeys keys, boolean forcedRegeneration, boolean beliefSamples, Live live) {
        this.live = live;
        this.rec = rec;
        this.keys = keys;
        this.forcedRegeneration = forcedRegeneration;
        this.beliefSamples = beliefSamples;
        this.viewer = rec.viewer;
        this.opponent = 1 - rec.viewer;
        this.result = new Result(rec.header.getGameId() + "/seat" + rec.viewer);
    }

    private static int threads;
    /**
     * Offline runs: how long the shadow may go without emitting an event before it counts as hung (a harness safeguard,
     * never part of a decision). Until 2026-12-08 this limited the whole game: long games (1,000+ decisions) that take
     * 20-90 s alone took 110-220 s with six workers beside other jobs on a full machine, and failed as "timeouts" that
     * moved from game to game between runs.
     */
    private static final long TIMEOUT_MS = Long.getLong("magicdosa.shadowTimeoutMs", 120_000);
    /** Offline runs: the whole game's wall-clock cap, far above any game's time (a loop that keeps emitting events). */
    private static final long TOTAL_TIMEOUT_MS = Long.getLong("magicdosa.shadowTotalTimeoutMs", 1_800_000);
    /** Events the shadow has emitted (offline hang check). */
    private volatile long progress;
    private volatile boolean stop;
    /** Recovery test (-Dmagicdosa.shadowFaultAt=N): corrupt the shadow at its N-th decision of each game. */
    private static final int FAULT_AT = Integer.getInteger("magicdosa.shadowFaultAt", 0);
    long lastShadowSeq;
    final List<Event> shadowEvents = new ArrayList<>();

    /**
     * The event comparison (diagnostic) in order, not by number: a shadow event is found among the next record events
     * of the stream, sequence numbers aside. Compared by number, one event more or less in the record (a look the
     * shadow cannot tell, below) put every later event of the stream out of step (F1 f1u-0-g1 seat 1: 181 of 864).
     * Shadow sequence number to the record's it matched; a recovery that replays from an earlier point takes the
     * matches after it back.
     */
    private final TreeMap<Long, Long> alignedTo = new TreeMap<>();
    private long realCursor = Long.MIN_VALUE;

    /** The viewer passed a priority it was not asked (nothing to do): the search may anchor there. */
    void unaskedPriority(Player p) {
        if (game.getRegisteredPlayers().indexOf(p) == viewer && live != null && shadowRecovery.stage != 3) {
            searchBridge.unaskedPriority();
        }
    }

    /** The record's sequence number the shadow's stream has matched up to (Long.MIN_VALUE: nothing yet). */
    long realCursor() {
        return realCursor;
    }
    /** How far ahead in the record a shadow event is looked for. */
    private static final int ALIGN_WINDOW = 64;

    /**
     * A rebuild at the real turn-start snapshot {@code seq} of {@code turn}: the new session numbers its events from
     * the snapshot's number, so the rewind that alignedEvent does after a restore does not happen. The abandoned
     * attempt's events and matches go (the turn again, or the turns a recovery ③ skipped) and the record is searched
     * again from the snapshot on: a cursor left before a skipped stretch longer than the search window matched nothing
     * for the rest of the game. The matches kept are keyed by their record number from here on: the earlier attempts
     * numbered ahead of the record or behind it, and a key above the snapshot's would take the new attempt's events
     * for a rewind.
     */
    void eventsRebuiltAt(long seq, int turn) {
        TreeMap<Long, Long> kept = new TreeMap<>();
        alignedTo.values().stream().filter(r -> r <= seq).forEach(r -> kept.put(r, r));
        alignedTo.clear();
        alignedTo.putAll(kept);
        // the start (nothing matched yet) keeps the first search near the shadow's first number
        realCursor = alignedTo.isEmpty() ? Long.MIN_VALUE : seq;
        lastShadowSeq = seq;
        shadowEvents.removeIf(e -> e.getTurn() >= turn);
    }

    private Event alignedEvent(Event e) {
        if (!alignedTo.isEmpty() && e.getSeq() <= alignedTo.lastKey()) {
            alignedTo.tailMap(e.getSeq(), true).clear();
            realCursor = alignedTo.isEmpty() ? Long.MIN_VALUE : alignedTo.lastEntry().getValue();
        }
        Event plain = e.toBuilder().clearSeq().build();
        int looked = 0;
        // the shadow starts at a snapshot, not at the record's first event: the first search starts near its number
        long from = realCursor == Long.MIN_VALUE ? e.getSeq() - ALIGN_WINDOW : realCursor;
        for (Event r : rec.events.tailMap(from, false).values()) {
            if (looked++ >= ALIGN_WINDOW) {
                break;
            }
            if (r.toBuilder().clearSeq().build().equals(plain)) {
                realCursor = r.getSeq();
                alignedTo.put(e.getSeq(), r.getSeq());
                return r;
            }
        }
        return null;
    }

    /**
     * The record events no shadow event matched, by kind. {@code other seat's look}: a card the other seat looked at
     * (its library searched, its scry), told to this stream without the card. The adapter tells it when it shows an
     * agent seat cards to choose from; the shadow plays the other seat from the record, so it never shows that seat
     * anything and cannot tell it (nor does a real game against Forge AI). Not a gap in what the shadow knows: the live
     * shadow reads these events from the real stream (identities, seen cards); only its own stream lacks them.
     */
    static String recordEventKind(Event r, int viewer) {
        if (r.getBodyCase() == Event.BodyCase.CARD_REVEALED
                && r.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                && !r.getCardRevealed().getRevealedToSeatsList().contains(viewer)) {
            return "other seat's look";
        }
        return r.getBodyCase().toString().toLowerCase(java.util.Locale.ROOT);
    }

    private void tallyEvents() {
        result.recordEvents = rec.events.size();
        result.recordEventsUnmatched.clear();
        java.util.Set<Long> matched = new java.util.HashSet<>(alignedTo.values());
        long first = matched.stream().mapToLong(Long::longValue).min().orElse(Long.MAX_VALUE);
        for (Event r : rec.events.values()) {
            if (!matched.contains(r.getSeq())) {
                // the shadow starts at the game-start snapshot: what the record has before it, the shadow never plays
                String kind = r.getSeq() < first ? "before the shadow's start" : recordEventKind(r, viewer);
                result.recordEventsUnmatched.merge(kind, 1, Integer::sum);
            }
        }
    }

    /** Runs the shadow to the end of the record on its own game thread. */
    public Result run() {
        tally();
        Result r = run0();
        dump();
        if (r == result) {
            tally();
        } else {
            r.decisions = firstTry.size();
            r.decisionsMatched = (int) firstTry.values().stream().filter(x -> x).count();
            r.decisionsMatchedAfterRecovery = (int) lastTry.values().stream().filter(x -> x).count();
        }
        return r;
    }

    /** Live mode: runs the shadow on the calling thread (a Game-shadow-* thread) until the real game ends. */
    public Result runLive() {
        long start = System.nanoTime(); // measurement only
        body();
        result.millis = (System.nanoTime() - start) / 1_000_000;
        tally();
        dump();
        return result;
    }

    /** Live mode: the shadow unwinds at its next question about the record (the stream was abandoned). */
    /** Live mode, a shadow started again after an error: tracking resumes after the real turn {@code turn}. */
    public void resumeAfter(int turn) {
        resumeAfterTurn = turn;
    }

    private int resumeAfterTurn = -1;

    /**
     * Tests only: at the start of turn {@code from} the shadow gives up as a recovery ③ does and goes on from the real
     * start of turn {@code to} (a rebuild past the turns between).
     */
    void skipTurnsForTest(int from, int to) {
        skipTestFrom = from;
        skipTestTo = to;
    }

    private int skipTestFrom = -1;
    private int skipTestTo;

    public void stop() {
        stop = true;
    }

    /** An unwind that ends the shadow (live mode: stopped from outside). */
    static Error stopped(String why) {
        return new Unwind(why, Unwind.Kind.END);
    }

    private Result run0() {
        long start = System.nanoTime(); // measurement only
        Thread t = new Thread(this::body, "Game-shadow-" + (++threads));
        t.setDaemon(true);
        t.start();
        String why = awaitProgress(t, () -> progress, TIMEOUT_MS, TOTAL_TIMEOUT_MS);
        if (why != null) {
            // a shadow that does not reach the end of its record is a failure; where it hangs is the diagnosis
            StringBuilder where = new StringBuilder("timeout: " + why + " at");
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(12, st.length); i++) {
                where.append("\n    at ").append(st[i]);
            }
            stop = true; // the shadow unwinds at its next question about the record
            try {
                t.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Result frozen = result.copy();
            frozen.error = where.toString();
            frozen.millis = (System.nanoTime() - start) / 1_000_000;
            return frozen;
        }
        result.millis = (System.nanoTime() - start) / 1_000_000;
        return result;
    }

    /**
     * Waits for {@code t} to end. Returns null when it ended, else why it is taken as hung: {@code progress} did not move
     * for {@code stallMs}, or it ran {@code capMs} in all.
     */
    static String awaitProgress(Thread t, java.util.function.LongSupplier progress, long stallMs, long capMs) {
        long start = System.nanoTime();
        long last = progress.getAsLong();
        long lastMove = start;
        while (t.isAlive()) {
            try {
                t.join(Math.max(1, Math.min(1_000, stallMs / 4)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
            long now = System.nanoTime();
            long p = progress.getAsLong();
            if (p != last) {
                last = p;
                lastMove = now;
            }
            if (!t.isAlive()) {
                break;
            }
            if ((now - lastMove) / 1_000_000 >= stallMs) {
                return "no event for " + stallMs + " ms";
            }
            if ((now - start) / 1_000_000 >= capMs) {
                return "still running after " + capMs + " ms in all";
            }
        }
        return null;
    }

    private void body() {
        try {
            ForgeRandom.install();
            ForgeRandom.seed(rec.header.getGameSeed());
            // the game-start snapshot: the last one of turn 0 (earlier ones were taken at the play/draw or
            // sideboarding requests, before the game itself started)
            int si = -1;
            for (int i = 0; i < rec.snapshots.size(); i++) {
                if (rec.snapshots.get(i).snapshot().getObservation().getGame().getTurn() == 0) {
                    si = i;
                }
            }
            if (si < 0 && !rec.snapshots.isEmpty() && live != null) {
                // a live record that starts in a turn under way (a scenario built from a snapshot): the first one, by
                // the rebuild path
                si = 0;
            }
            if (si < 0) {
                result.end = "no turn-start snapshot";
                return;
            }
            shadowRecovery.startSnapshot = rec.snapshots.get(si);
            shadowRecovery.rebuild(shadowRecovery.startSnapshot);
            // decisions before the game start (sideboarding, play or draw) are not replayed, also when the last
            // turn-0 snapshot of this seat came before them (the other seat chose play or draw)
            while (decisionIdx < rec.decisions.size()) {
                var t = rec.decisions.get(decisionIdx).record().getRequest().getType();
                if (t != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_SIDEBOARD
                        && t != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PLAY_OR_DRAW) {
                    break;
                }
                decisionIdx++;
            }
            startDecisionIdx = decisionIdx;
            long firstSeq = rec.snapshots.get(si).snapshot().getSeq();
            // an unwind is handled at the top of the loop, so that one thrown while recovering (a rebuild whose belief
            // sample does not fit: recovery 3 to the next turn start) is handled in turn
            // a shadow started again after an error (live): tracking resumes from the real snapshot after the turn of
            // the error, as recovery 3 does
            Unwind carried = resumeAfterTurn >= 0
                ? new Unwind("started again after a shadow error", Unwind.Kind.NEXT_TURN, resumeAfterTurn) : null;
            while (true) {
                try {
                    if (carried != null) {
                        Unwind u = carried;
                        carried = null;
                        if (shadowRecovery.recover(u, firstSeq)) {
                            return;
                        }
                        continue;
                    }
                    if (pregame) {
                        pregame = false;
                        pregame();
                    }
                    loop();
                    if (live != null && !live.over()) {
                        // live: the shadow game ended but the real one goes on (it diverged): recovery 3 from the
                        // next real turn start
                        result.recoveries3++;
                        carried = new Unwind("the shadow game ended before the real game", Unwind.Kind.NEXT_TURN,
                            game.getPhaseHandler().getTurn());
                        continue;
                    }
                    result.end = game.isGameOver() ? "game over" : "loop ended";
                    shadowCompare.eventCounts(firstSeq);
                    shadowCompare.replayVerdict();
                    return;
                } catch (Throwable t) {
                    Unwind u = ShadowRecovery.unwind(t);
                    if (u == null) {
                        throw t;
                    }
                    carried = u;
                }
            }
        } catch (Throwable e) {
            Unwind u = ShadowRecovery.unwind(e);
            if (u != null) {
                result.end = u.why;
                return;
            }
            result.error = e.toString();
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(8, st.length); i++) {
                result.error += "\n    at " + st[i];
            }
            result.errorDetail = where() + "\n" + describe(e);
        }
    }

    /** Where the shadow is: its thread, the record decision it is at, the shadow game's turn. */
    private String where() {
        StringBuilder b = new StringBuilder("thread=").append(Thread.currentThread().getName())
            .append(" seat=").append(viewer).append(" recordDecisionIdx=").append(decisionIdx).append('/').append(rec.decisions.size());
        try {
            if (decisionIdx < rec.decisions.size()) {
                DecisionRequest q = rec.decisions.get(decisionIdx).record().getRequest();
                b.append(" decisionId=").append(q.getDecisionId()).append(' ').append(q.getType().name().replace("DECISION_TYPE_", ""));
            }
            if (game != null) {
                b.append(" shadowTurn=").append(game.getPhaseHandler().getTurn()).append(' ').append(game.getPhaseHandler().getPhase());
            }
        } catch (RuntimeException ignored) {
            // the location is a best effort: the error itself is what matters
        }
        return b.toString();
    }

    /** Bound of {@link #describe}, in characters. */
    static final int DESCRIBE_MAX_CHARS = 12_000;

    /** The exception with its causes (at most 5) and their stack traces (at most 40 frames each), bounded in size. */
    static String describe(Throwable e) {
        StringBuilder b = new StringBuilder();
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        int depth = 0;
        for (Throwable t = e; t != null && depth < 5 && seen.add(t); t = t.getCause(), depth++) {
            b.append(depth == 0 ? "" : "Caused by: ").append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(40, st.length); i++) {
                b.append("    at ").append(st[i]).append('\n');
            }
            if (st.length > 40) {
                b.append("    ... ").append(st.length - 40).append(" more\n");
            }
        }
        return b.length() > DESCRIBE_MAX_CHARS ? b.substring(0, DESCRIBE_MAX_CHARS) + "\n    ... truncated" : b.toString();
    }

    /** Debugging (-Dmagicdosa.shadowDump=<dir>): both streams of each game as text, side by side by sequence number. */
    private void dump() {
        String dir = System.getProperty("magicdosa.shadowDump");
        if (dir == null) {
            return;
        }
        try {
            java.nio.file.Files.createDirectories(java.nio.file.Path.of(dir));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        try (var out = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(
                java.nio.file.Path.of(dir, rec.header.getGameId() + "-seat" + viewer + ".txt")))) {
            Map<Long, Event> shadow = new TreeMap<>();
            shadowEvents.forEach(e -> shadow.put(e.getSeq(), e));
            for (long seq : rec.events.keySet()) {
                Event r = rec.events.get(seq);
                Event sh = shadow.get(seq);
                String a = com.google.protobuf.TextFormat.shortDebugString(r.toBuilder().clearGameId().build());
                String b = sh == null ? "-" : com.google.protobuf.TextFormat.shortDebugString(sh.toBuilder().clearGameId().build());
                out.println((a.equals(b) ? "  " : "! ") + a);
                if (!a.equals(b)) {
                    out.println("  >> " + b);
                }
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void tally() {
        result.libraryCorrections = shadowLibrary.libraryCorrections;
        result.decisions = firstTry.size();
        result.decisionsMatched = (int) firstTry.values().stream().filter(x -> x).count();
        result.decisionsMatchedAfterRecovery = (int) lastTry.values().stream().filter(x -> x).count();
        tallyEvents();
    }

    int startDecisionIdx;
    /** Off: a search is known only by the shuffle that follows it (before 12-03; tests). */
    public static volatile boolean SEARCH_LOOKS_OUT = true;

    /** Set by a rebuild at the game start: the shadow plays the rest of the game's start (draws, mulligans). */
    boolean pregame;

    /**
     * The rest of Forge's game start after the game-start snapshot (GameAction.startGame from the
     * GameEventGameStarted on): actions before the opening hands, the opening hands, mulligans, opening-hand actions,
     * the first turn. Two steps are private in Forge and are called by reflection (read-only use, nothing replaced).
     */
    void pregame() throws Exception {
        TurnStartSnapshot first = shadowRecovery.startSnapshot.snapshot();
        Player goesFirst = game.getPlayers().get(first.getObservation().getMatch().getStartingSeat());
        java.lang.reflect.Method pre = forge.game.GameAction.class.getDeclaredMethod("runPreOpeningHandActions", Player.class);
        pre.setAccessible(true);
        pre.invoke(game.getAction(), goesFirst);
        game.setAge(forge.game.GameStage.Mulligan);
        for (Player p : game.getPlayers()) {
            p.drawCards(p.getStartingHandSize());
        }
        new forge.game.mulligan.MulliganService(goesFirst).perform();
        if (game.isGameOver()) {
            return;
        }
        game.setAge(forge.game.GameStage.Play);
        java.lang.reflect.Method open = forge.game.GameAction.class.getDeclaredMethod("runOpeningHandActions", Player.class);
        open.setAccessible(true);
        goesFirst = (Player) open.invoke(game.getAction(), goesFirst);
        game.getAction().checkStateEffects(true);
        game.getTriggerHandler().runTrigger(forge.game.trigger.TriggerType.NewGame, forge.game.ability.AbilityKey.newMap(), true);
        game.setStartingPlayer(goesFirst);
        game.getPhaseHandler().setupFirstTurn(goesFirst, null);
    }

    private void loop() {
        PhaseHandler ph = game.getPhaseHandler();
        if (ph.getTurn() > 0 && !result.boundaryHeaders.containsKey(ph.getTurn()) && game.getStack().isEmpty()
                && (ph.getPhase() == PhaseType.UNTAP || ph.getPhase() == PhaseType.UPKEEP)) {
            boundary(); // a rebuild at the start of a turn: the loop did not cross into it
        }
        while (!game.isGameOver()) {
            // the turn-start checkpoint: a loop boundary in the cleanup step of the turn before (2026-11-10 decision)
            if (ph.getPhase() == PhaseType.CLEANUP && game.getStack().isEmpty()) {
                shadowRecovery.candidate = shadowRecovery.checkpoint();
            }
            int turn = ph.getTurn();
            ph.mainLoopStep();
            if (ph.getTurn() != turn) {
                boundary();
                if (shadowRecovery.candidate != null) {
                    shadowRecovery.turnStart = shadowRecovery.candidate;
                    shadowRecovery.candidate = null;
                }
            }
        }
    }

    /**
     * Protocol 49: the shadow cannot count the runner's match clock (its context is its turn start's), so its
     * observations carry the clock of the newest real request it follows.
     */
    private void adoptClock(DecisionRequest real) {
        if (real.getObservation().getMatch().hasClock()) {
            session.fixMatchClock(real.getObservation().getMatch().getClock());
        }
    }

    /** Builds after every turn change; off for measurement ({@code -Dmagicdosa.shadow.boundaryRows=false}). */
    private static final boolean BOUNDARY_ROWS = Boolean.parseBoolean(
        System.getProperty("magicdosa.shadow.boundaryRows", "true"));

    /**
     * The viewer's turn-boundary header of the turn that just began (shard schema 12, 2026-12-04 F4): the loop step
     * after which the turn number changed is where the search values its horizon ({@code ForgeSearchGame}), and the
     * header is the same value-only request ({@link magicdosa.agent.search.BoundaryHeader#turnStart}). Read only:
     * the observation is rebuilt, nothing is decided or changed.
     */
    private void boundary() {
        if (!BOUNDARY_ROWS || game.isGameOver()) {
            return;
        }
        DecisionRequest h = magicdosa.agent.search.BoundaryHeader.turnStart(session, game, rec.header.getGameId(), viewer);
        if (h.getObservation().getMatch().hasClock()) {
            // the last real request's clock (adoptClock), in a turn that has charged nothing yet: approximate, the
            // charges after that request are not counted
            DecisionRequest.Builder b = h.toBuilder();
            b.getObservationBuilder().getMatchBuilder().getClockBuilder().setTurnSeconds(0);
            h = b.build();
        }
        result.boundaryHeaders.put(game.getPhaseHandler().getTurn(), h.toByteArray());
        if (live != null) {
            live.boundary(game.getPhaseHandler().getTurn(), h);
        }
    }

    /** The targets the real stream shows for the other seat's triggered ability {@code trigger}, or null. */
    List<magicdosa.protocol.v1.ObjectRef> recordedTriggerTargets(int seat, long trigger) {
        if (seat == viewer) {
            return null;
        }
        for (Event e : rec.events.values()) {
            if (e.getBodyCase() == Event.BodyCase.TRIGGER_STACKED && e.getTriggerStacked().getAbilityId() == trigger
                    && e.getTriggerStacked().getSeat() == seat) {
                return e.getTriggerStacked().getTargetsList();
            }
        }
        return null;
    }

    static boolean answerBearing(Event e, int seat) {
        return switch (e.getBodyCase()) {
            case PASS_PRIORITY -> e.getPassPriority().getSeat() == seat;
            case CAST_SPELL -> e.getCastSpell().getSeat() == seat;
            case ACTIVATE_ABILITY -> e.getActivateAbility().getSeat() == seat;
            case PLAY_LAND -> e.getPlayLand().getSeat() == seat;
            case ACTIVATE_MANA_ABILITY -> e.getActivateManaAbility().getSeat() == seat;
            case DECLARE_ATTACKERS -> e.getDeclareAttackers().getSeat() == seat;
            case DECLARE_BLOCKERS -> e.getDeclareBlockers().getSeat() == seat;
            case TRIGGER_ORDER -> e.getTriggerOrder().getSeat() == seat;
            case MULLIGAN -> e.getMulligan().getSeat() == seat;
            case BOTTOM_CARDS -> e.getBottomCards().getSeat() == seat;
            case RESOLUTION_CHOICE -> e.getResolutionChoice().getSeat() == seat;
            default -> false;
        };
    }

    // ---- the seat's stream: compare and answer ----

    /** Differences kept per game for the report (-Dmagicdosa.shadowSamples, default 6). */
    private static final int SAMPLES = Integer.getInteger("magicdosa.shadowSamples", 6);

    void sample(List<String> where, String s) {
        if (where.size() < SAMPLES) {
            where.add(s);
        }
    }

    final class Client implements magicdosa.adapter.forge.DelegatingClient {
        /** Live: the next answer is the shadow game's Forge AI's, for this real request. */
        private boolean delegateNext;
        private DecisionRequest pendingReal;

        @Override
        public boolean delegateLast() {
            boolean d = delegateNext;
            delegateNext = false;
            return d;
        }

        @Override
        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
            DecisionRequest real = pendingReal;
            pendingReal = null;
            // the shadow's answer, by candidate, in the real request (equal candidates by their rank among the equal ones)
            DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(real.getGameId())
                .setDecisionId(real.getDecisionId());
            for (int i : chosen) {
                var c = request.getCandidates(i);
                int rank = 0;
                for (int k = 0; k < i; k++) {
                    if (request.getCandidates(k).equals(c)) {
                        rank++;
                    }
                }
                int j = -1;
                for (int k = 0, seen = 0; k < real.getCandidatesCount(); k++) {
                    if (real.getCandidates(k).equals(c) && seen++ == rank) {
                        j = k;
                        break;
                    }
                }
                if (j < 0) {
                    unmappedLive(real, engineDecision, "the shadow's answer " + text(c) + " is not a real candidate");
                }
                out.addChosen(j);
            }
            out.addSteps(magicdosa.protocol.v1.DecisionStep.newBuilder()
                .setDecider(magicdosa.protocol.v1.Decider.DECIDER_INTENDED_DELEGATION).setSubstituted(substituted));
            DecisionResponse delegatedAnswer = searchBridge.judgeCombat(real, out.build());
            live.answer(delegatedAnswer, "shadow Forge AI: " + engineDecision);
            decisionIdx++;
            afterAnswer(real);
            shadowIdentity.revealsAhead(real.getAppliedSeq());
        }

        @Override
        public void unmapped(DecisionRequest request, String engineDecision) {
            DecisionRequest real = pendingReal;
            pendingReal = null;
            unmappedLive(real, engineDecision, "Forge AI's answer is not a shadow candidate");
        }

        /** No answer to the real request (an unintended fallback there): the shadow goes on from the next turn start. */
        private void unmappedLive(DecisionRequest real, String engineDecision, String why) {
            live.unmapped(real, engineDecision, why);
            decisionIdx++;
            lastTry.put(real.getDecisionId(), false);
            sample(result.samples, "decision " + real.getDecisionId() + " " + real.getType() + " (" + engineDecision
                + "): " + why);
            throw new Unwind("unmapped answer at decision " + real.getDecisionId() + ": " + why, Unwind.Kind.NEXT_TURN,
                real.getObservation().getGame().getTurn());
        }

        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.newBuilder().setAccepted(true).build();
        }

        @Override
        public void send(AdapterMessage m) {
            switch (m.getMessageCase()) {
                case EVENT -> event(m.getEvent());
                case SNAPSHOT -> snapshot(m.getSnapshot());
                default -> { }
            }
        }

        private void event(Event e) {
            result.events++;
            progress++; // single writer: the shadow thread
            lastShadowSeq = e.getSeq();
            // a recorded action of the other seat that the shadow produced by itself (Forge declared no attackers
            // without asking, ...) is used up
            // only declarations Forge makes without asking the controller (no attackers, no blockers); every other
            // recorded action is consumed by the controller that plays it
            Event next = opponentIdx < opponentRecord.size() ? opponentRecord.get(opponentIdx) : null;
            if (next != null && (e.getBodyCase() == Event.BodyCase.DECLARE_ATTACKERS
                    || e.getBodyCase() == Event.BodyCase.DECLARE_BLOCKERS) && ShadowCompare.sameBody(next, e)) {
                opponentIdx++;
            }
            // while the viewer controls the other seat (Emrakul, the Promised End), that seat's actions and choices
            // come from the viewer's decisions in the shadow too: the recorded ones they match are used up, or the
            // replay would play them again once the seat is its own again
            Player other = game.getRegisteredPlayers().get(opponent);
            if (answerBearing(e, opponent) && other.isControlled()
                    && game.getRegisteredPlayers().indexOf(other.getControllingPlayer()) == viewer) {
                for (int i = opponentIdx; i < opponentRecord.size() && i < opponentIdx + 200; i++) {
                    if (!opponentUsed.contains(i) && ShadowCompare.sameBody(opponentRecord.get(i), e)) {
                        opponentUsed.add(i);
                        break;
                    }
                }
            }
            shadowEvents.add(e);
            if (beliefSamples) {
                libraryTakenDuringResolution(e);
            }
            Event real = rec.events.get(e.getSeq());
            if (beliefSamples && !shadowIdentity.pendingReveals.isEmpty() && e.getBodyCase() == Event.BodyCase.ZONE_MOVE) {
                shadowIdentity.applyPendingReveals(false);
            }
            // the real move of the object this move makes, found by its ID: the shadow's stream may hold a different
            // number of events before it (mana spent, passes), so the same sequence number is often another event
            // (final four-deck test 12-14 cover3 c3-6-3-g1 seat 1 turn 17, c3-9-1-g1 seat 1 turn 18: the cards
            // drawn kept their sampled identities, and the request built next offered a sampled spell)
            Event realMove = e.getBodyCase() == Event.BodyCase.ZONE_MOVE ? rec.movesTo.get(e.getZoneMove().getId()) : null;
            if (beliefSamples && realMove != null) {
                // a card the real game shows as it moves takes that identity at once (design: 턴 중에 카드가 공개되면
                // 손패·라이브러리 사이에서 카드 정체를 교환), before the next request is built; a shown card put into a
                // library (Endurance's random order: G5) takes its identity from the shown library cards only, once the
                // whole group is there (ShadowIdentity.libraryGroup, at the next decision or turn start): a trade now
                // would take a hidden library card's sampled identity
                if (ShadowIdentity.shownIntoLibrary(realMove.getZoneMove()) || realMove.getZoneMove().getOracleId().isEmpty()) {
                    // nothing to take now
                } else if (real != null && real.getBodyCase() == Event.BodyCase.ZONE_MOVE
                        && real.getZoneMove().getId() == e.getZoneMove().getId() || !game.getStack().isResolving()
                        || realMove.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_HAND) {
                    shadowIdentity.identity(realMove.getZoneMove().getId(), realMove.getZoneMove().getOracleId(), false);
                } else {
                    // inside an effect, found by ID only (the streams drifted), to a zone other than the hand (a
                    // card drawn, Day's Undoing's seven, takes its identity at once): the effect may hold the card it
                    // moved (Expressive Iteration's exiled card, ExiledCardIdentityLogTest); it waits as a reveal does
                    shadowIdentity.pendingReveals.add(magicdosa.protocol.v1.CardRevealed.newBuilder()
                        .setId(realMove.getZoneMove().getId()).setOracleId(realMove.getZoneMove().getOracleId()).build());
                }
            }
            if (beliefSamples && real != null) {
                if (real.getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                    // also when the shadow revealed another card at this point (a search shows the searcher the
                    // library: the real cards get their identities before the choice is asked); the whole run of
                    // real reveals from here, as the shadow may reveal fewer cards than the real game did
                    for (Event r : rec.events.tailMap(e.getSeq(), true).values()) {
                        if (r.getBodyCase() != Event.BodyCase.CARD_REVEALED) {
                            break;
                        }
                        shadowIdentity.identity(r.getCardRevealed().getId(), r.getCardRevealed().getOracleId(), false);
                        if (r.getCardRevealed().getRevealedToSeatsList().contains(viewer)) {
                            session.markSeen(r.getCardRevealed().getId());
                        }
                    }
                }
            }
            if (alignedEvent(e) != null) {
                result.eventsMatched++;
            } else {
                sample(result.eventSamples, "seq " + e.getSeq() + " real=" + text(real) + " shadow=" + text(e));
            }
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                // the real shuffle this one is (chosen when the session re-issued the library's IDs, protocol 26)
                int seat = e.getLibraryShuffled().getSeat();
                Long planned = shadowLibrary.plannedShuffle.remove(seat);
                int k = shadowLibrary.shuffles.merge(seat, 1, Integer::sum) - 1;
                long realSeq = planned != null ? planned : shadowLibrary.chooseRealShuffle(seat, e.getSeq(), k);
                List<Long> realSeqs = shadowLibrary.realShuffles.getOrDefault(seat, List.of());
                if (realSeq < 0) {
                    sample(result.samples, "shuffle " + (k + 1) + " of seat " + seat + " has no real counterpart");
                } else if (beliefSamples) {
                    shadowLibrary.shuffles.put(ShadowLibrary.SHUFFLE_USED_KEY + seat, realSeqs.indexOf(realSeq));
                    shadowLibrary.departuresOnTop(seat, realSeq);
                } else {
                    shadowLibrary.reorderLibrary(seat, realSeq);
                }
            }
        }

        private void snapshot(TurnStartSnapshot s) {
            int turn = s.getObservation().getGame().getTurn();
            if (turn == skipTestFrom) {
                skipTestFrom = -1;
                result.recoveries3++;
                throw new Unwind("test: skip to turn " + skipTestTo, Unwind.Kind.NEXT_TURN, skipTestTo - 1);
            }
            GameRecord.Snapshot real = shadowRecovery.snapshotOfTurn(turn);
            if (real == null && rec.gameOver != null && rec.gameOver.getReason() == magicdosa.protocol.v1.GameEndReason.GAME_END_REASON_TIME
                    && turn > rec.gameOver.getTurns()) {
                // the match clock ended the real game before this turn started (cover2 12-14, Azorius mirrors: turn 25's
                // untap was recorded, then the game was over on time): the shadow ends where the record does, without a
                // turn-start comparison the real game never made or a replay of a turn it never played
                throw new Unwind("the real game ended on time", Unwind.Kind.END);
            }
            result.snapshots++;
            shadowRecovery.lastComparedTurn = turn;
            if (real == null) {
                sample(result.samples, "turn " + turn + ": the real game has no snapshot for it");
            } else {
                shadowRecovery.compared();
                long tf = magicdosa.agent.Timing.start();
                if (beliefSamples) {
                    // the turn's reveals, before comparing: live, the record had not reached some at our last decision,
                    // or they waited for an effect to move the card it held (a card the other seat discarded in its
                    // turn, with no decision of ours until this turn start); after a memento restore the state is the one
                    // from before them. Taking an identity again changes nothing. The shadow's snapshot shows them then.
                    int swaps = result.identitySwaps;
                    GameRecord.Snapshot before = shadowRecovery.snapshotOfTurn(turn - 1);
                    shadowIdentity.revealsBetween(before == null ? -1 : before.snapshot().getSeq(), real.snapshot().getSeq());
                    shadowIdentity.libraryGroup(real.snapshot().getObservation());
                    if (result.identitySwaps != swaps) {
                        s = s.toBuilder().setObservation(session.reask(magicdosa.protocol.v1.DecisionRequest.newBuilder()
                            .setSeat(viewer).build()).getObservation()).build();
                    }
                } else if (shadowIdentity.libraryGroup(real.snapshot().getObservation())) {
                    // verification ①: shown cards put into a library in a random order take their identities here too,
                    // as at a decision; the turn start may be the first comparison after the move (Endurance on the
                    // other seat's library in combat, no decision of ours until the next turn: final four-deck test
                    // 12-14 c3-3-1-g3 seat 0 turn 10, L2 oracle_id at the turn start, then a rebuild)
                    s = s.toBuilder().setObservation(session.reask(magicdosa.protocol.v1.DecisionRequest.newBuilder()
                        .setSeat(viewer).build()).getObservation()).build();
                }
                int protocol = Fingerprint.recordProtocol(rec.header); // protocol 36: an older record lacks its fields
                var a = Fingerprint.forRecord(Fingerprint.normalise(real.snapshot()), protocol);
                var b = Fingerprint.forRecord(Fingerprint.normalise(s), protocol);
                if (beliefSamples) {
                    for (Player p : game.getRegisteredPlayers()) {
                        shadowLibrary.departuresOnTop(game.getRegisteredPlayers().indexOf(p), real.snapshot().getSeq());
                        shadowLibrary.knownPositions(game.getRegisteredPlayers().indexOf(p), real.snapshot().getObservation());
                    }
                }
                boolean same = Fingerprint.hash(a).equals(Fingerprint.hash(b));
                magicdosa.agent.Timing.add("shadow.fingerprint", tf);
                if (same) {
                    result.snapshotsMatched++;
                    // verification ①: hidden library order from the record at the turn start too (the other seat
                    // may draw before any decision of ours in its turn)
                    if (!beliefSamples) {
                        shadowLibrary.libraryCorrections += shadowLibrary.syncLibraries(rec.privilegedAt(real.snapshot().getSeq()), "turn " + turn + " start");
                    }
                    if (turn > shadowRecovery.stageTurn) {
                        shadowRecovery.stage = 0; // a new turn starts matching: tracking again (design: 다음 턴 시작에 ... 이어서 추적)
                    }
                } else {
                    List<Fingerprint.Diff> diffs = Fingerprint.diff(a, b);
                    for (Fingerprint.Diff d : diffs) {
                        sample(result.samples, "turn " + turn + " start: " + d);
                        if (Boolean.getBoolean("magicdosa.search.debug")) {
                            System.out.println("shadow debug: turn " + turn + " start differs: " + d); // diagnosis only
                        }
                    }
                    boolean critical = diffs.stream().anyMatch(Fingerprint.Diff::critical);
                    if (!critical && !forcedRegeneration) {
                        // minor differences only (as at a decision: recorded, no recovery)
                        if (!beliefSamples) {
                            shadowLibrary.libraryCorrections += shadowLibrary.syncLibraries(rec.privilegedAt(real.snapshot().getSeq()), "turn " + turn + " start");
                        }
                        if (turn > shadowRecovery.stageTurn) {
                            shadowRecovery.stage = 0;
                        }
                    } else if (!forcedRegeneration && turn != shadowRecovery.rebuiltTurn) {
                        shadowRecovery.stage = 2;
                        result.recoveries2++;
                        throw new Unwind("turn " + turn + " start does not match: rebuild", Unwind.Kind.REBUILD);
                    } else if (!forcedRegeneration) {
                        // rebuilt for this turn and still different: what the builder cannot express (a gap)
                        shadowRecovery.stage = 3;
                        result.recoveries3++;
                        String k = "rebuilt turn start differs: " + ShadowCompare.kind("turn " + turn + " start: " + diffs.stream()
                            .filter(Fingerprint.Diff::critical).findFirst().orElse(diffs.get(0)));
                        result.recovery2Failed.merge(k, 1, Integer::sum);
                        shadowRecovery.skipCause = "recovery 2 did not hold: " + k + shadowRecovery.rebuildGaps();
                        sample(result.samples, "search skipped for turn " + turn + ": the rebuilt turn start differs");
                    }
                }
            }
            if (beliefSamples && real != null) {
                // the reveals from the turn start up to our next decision (a decision's reveals ahead stop at the turn
                // start: ShadowIdentity.revealsAhead)
                shadowIdentity.revealsAhead(real.snapshot().getSeq());
            }
            if (forcedRegeneration && real != null && turn > shadowRecovery.rebuiltTurn) {
                throw new Unwind("regenerate at turn " + turn, Unwind.Kind.REBUILD);
            }
        }

        private int firstTurn() {
            return 1;
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            if (live != null && live.pending() != null && live.pending().getDecisionId() == ERROR_TEST_AT
                    && ERROR_TEST_FIRED.compareAndSet(false, true)) {
                throw new IllegalStateException("test error at decision " + ERROR_TEST_AT); // tests only
            }
            if (live != null && live.pending() != null && live.pending().getDecisionId() == HANG_TEST_AT
                    && HANG_TEST_FIRED.compareAndSet(false, true) && hangTestFirstTime()) {
                // test of the hang safeguard (-Dmagicdosa.shadowHangTestAt=<decision ID>): this thread spins at the
                // live decision until it is ended; with -Dmagicdosa.shadowHangTestStubborn=true it cannot be ended (it
                // keeps spinning through ThreadDeath), so agent-core is marked for a restart and the harness's restart
                // path runs end to end
                boolean stubborn = Boolean.getBoolean("magicdosa.shadowHangTestStubborn");
                while (true) {
                    try {
                        Thread.onSpinWait();
                    } catch (Throwable t) {
                        if (!stubborn) {
                            throw t;
                        }
                    }
                }
            }
            DecisionRequest real;
            DecisionResponse recorded;
            if (decisionIdx < rec.decisions.size()) {
                var d = rec.decisions.get(decisionIdx++).record();
                real = d.getRequest();
                recorded = d.getResponse();
                adoptClock(real);
            } else if (live != null && live.pending() != null) {
                // live: the newest real request, not answered yet
                real = live.pending();
                recorded = null;
                adoptClock(real);
            } else {
                throw new Unwind("the record has no more decisions", Unwind.Kind.END);
            }
            if (request.getRejectionsCount() > 0) {
                sample(result.samples, "shadow refused an answer before decision " + real.getDecisionId() + ": "
                    + request.getRejectionsList());
            }
            long id = real.getDecisionId();
            if (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && ShadowLibrary.searchingLibrary(game)
                    && shadowLibrary.inOwnLibrary(real)) {
                shadowLibrary.searchLooks.add(id);
                shadowLibrary.searchSeqs.add(real.getAppliedSeq());
            }
            // verification ①: hidden cards take their real values at every decision (library order is hidden; a
            // card put into a library in an order the stream does not show is placed as it really is)
            if (!beliefSamples) {
                shadowLibrary.libraryCorrections += shadowLibrary.syncLibraries(id);
                if (shadowIdentity.libraryGroup(real.getObservation())) {
                    request = session.reask(request);
                }
            } else {
                // the cards the real stream takes from each library from here on go on top (robust to a different
                // number of shuffles in the shadow, e.g. during mulligans)
                boolean moved = false;
                for (Player p : game.getRegisteredPlayers()) {
                    shadowLibrary.departuresOnTop(game.getRegisteredPlayers().indexOf(p), real.getAppliedSeq());
                    moved |= shadowLibrary.knownPositions(game.getRegisteredPlayers().indexOf(p), real.getObservation());
                }
                if (shadowIdentity.reconcile(real.getObservation()) || moved) {
                    request = session.reask(request);
                }
            }
            // mana pools take the real (public) order: the other seat's Forge AI, weighing its action, test-pays from
            // pools and the refund moves mana to the end (the replayed seat does not weigh)
            boolean reordered = false;
            for (var ps : real.getObservation().getPlayersList()) {
                reordered |= session.orderPool(ps.getSeat(), ps.getManaPoolList());
            }
            if (reordered) {
                result.poolOrders++;
                request = session.reask(request);
            }
            if (FAULT_AT > 0 && firstTry.size() + 1 == FAULT_AT && !firstTry.containsKey(id)) {
                // recovery test: corrupt the shadow silently; recovery ① must bring it back
                Player p = game.getRegisteredPlayers().get(opponent);
                p.setLife(p.getLife() - 1, null);
                request = session.reask(request);
            }
            if (beliefSamples && real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                    && shadowIdentity.searchIdentities(real, request)) {
                request = session.reask(request);
            }
            if (beliefSamples && real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                request = shadowIdentity.notQualifying(real, request);
            }
            shadowRecovery.compared();
            long tf = magicdosa.agent.Timing.start();
            int protocol = Fingerprint.recordProtocol(rec.header); // protocol 36: an older record lacks its fields
            DecisionRequest a = Fingerprint.forRecord(Fingerprint.normalise(real), protocol);
            DecisionRequest b = Fingerprint.forRecord(Fingerprint.normalise(reordered ? ShadowCompare.poolCandidatesInPoolOrder(request) : request), protocol);
            if (beliefSamples && real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                // verification ②: cards chosen from a hidden zone (a library search) come in that zone's order,
                // which is hidden: the candidates are compared as a set (answers are matched by candidate anyway)
                a = ShadowCompare.sortedCandidates(a);
                b = ShadowCompare.sortedCandidates(b);
                if (!a.getCandidatesList().equals(b.getCandidatesList()) && !firstTry.containsKey(real.getDecisionId())) {
                    sample(result.samples, "decision " + real.getDecisionId() + " choose cards (" + real.getContext().getEnginePrompt()
                        + "): real " + ShadowCompare.candidateIds(a) + " shadow " + ShadowCompare.candidateIds(b) + "; shadow library top " + shadowLibrary.libraryTop(viewer));
                }
            }
            boolean match = Fingerprint.hash(a).equals(Fingerprint.hash(b));
            magicdosa.agent.Timing.add("shadow.fingerprint", tf);
            boolean first = !firstTry.containsKey(id);
            if (first) {
                firstTry.put(id, match);
            }
            lastTry.put(id, match);
            if (ShadowCompare.DERIVED_PARITY && match && recorded != null && shadowRecovery.stage != 3) {
                shadowCompare.derivedParity(real, recorded);
            }
            if (shadowRecovery.stage == 3) {
                shadowRecovery.skipped(); // decided by the network alone: search skipped, cause recorded at the turn
            } else if (match) {
                // tracking
            } else {
                List<Fingerprint.Diff> diffs = Fingerprint.diff(a, b);
                boolean critical = false;
                Set<Fingerprint.Level> levels = new java.util.TreeSet<>();
                for (Fingerprint.Diff x : diffs) {
                    levels.add(x.level());
                    critical |= x.critical();
                }
                levels.forEach(l -> result.mismatchesByLevel.merge(l, 1, Integer::sum));
                if (critical) {
                    result.criticalMismatches++;
                } else {
                    result.minorOnlyMismatches++;
                }
                String where = "decision " + real.getDecisionId() + " " + real.getType() + " turn "
                    + real.getObservation().getGame().getTurn() + " " + real.getObservation().getGame().getStep();
                if (first) {
                    for (int i = 0; i < Math.min(4, diffs.size()); i++) {
                        sample(result.samples, where + ": " + diffs.get(i));
                    }
                    if (Boolean.getBoolean("magicdosa.search.debug")) {
                        diffs.stream().filter(Fingerprint.Diff::critical).limit(6)
                            .forEach(d -> System.out.println("shadow debug: " + where + " differs: " + d)); // diagnosis only
                    }
                }
                if (critical && !forcedRegeneration) {
                    shadowRecovery.escalate(real, where + ": " + diffs.get(0));
                    shadowRecovery.skipped();
                }
            }
            DecisionResponse resp = recorded;
            if (resp == null && shadowRecovery.stage != 3) {
                // protocol 21: the combat summary from the shadow, which stands where the real game does
                long tc = magicdosa.agent.Timing.start(); // measurement only
                real = magicdosa.agent.search.CombatFeatures.attach(real, game, session);
                magicdosa.agent.Timing.add("shadow.combatSummary", tc);
            }
            magicdosa.protocol.v1.SearchSkipReason unsearchable = resp == null && shadowRecovery.stage != 3 ? searchBridge.unsearchable(real) : null;
            if (unsearchable != null) {
                live.searched(null, java.util.Map.of("policy head: " + (unsearchable
                    == magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_STACK_NOT_COPYABLE
                        ? "stack holds what a copy cannot" : "no anchor in this step") + ": "
                    + real.getType().name().replace("DECISION_TYPE_", ""), 1));
            }
            if (resp == null && shadowRecovery.stage != 3 && live.search() != null) {
                String why = searchBridge.stackBlocks(real) ? GameCopier.stackNotCopyable(game) : null;
                if (why != null) {
                    live.searched(null, java.util.Map.of("stack not copyable: " + why, 1)); // its cause (full P4)
                } else if (java.util.stream.StreamSupport.stream(game.getStack().spliterator(), false)
                        .anyMatch(si -> si.getSpellAbility().isTrigger())) {
                    live.searched(null, java.util.Map.of("stack not in the way with a triggered ability on it", 1)); // full P4
                }
            }
            if (resp == null) {
                if (unsearchable == null && shadowRecovery.stage != 3 && live.search() != null && searchBridge.stackBlocks(real)) {
                    // a triggered ability (or a copy) on the stack: a search copy could not hold it; the shadow's Forge
                    // AI answers (an intended delegation), counted
                    live.searched(null, java.util.Map.of("delegated: stack holds what a copy cannot", 1));
                }
                if (unsearchable == null && shadowRecovery.stage != 3 && live.search() != null && !searchBridge.stackBlocks(real)
                        && magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType()) && !searchBridge.anchorValidFor(real)
                        && !magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real)) {
                    // inside an action whose priority decision the viewer was not asked in this step: no anchor to search
                    // from; the shadow's Forge AI answers (an intended delegation), counted
                    live.searched(null, java.util.Map.of("delegated: no anchor in this step: " + real.getType().name()
                        .replace("DECISION_TYPE_", ""), 1));
                    if (Boolean.getBoolean("magicdosa.search.debug")) {
                        System.out.println("search debug: no anchor for D" + real.getDecisionId() + ": " + searchBridge.anchorState(real));
                    }
                }
                DecisionResponse followDelegated = FOLLOW;
                if (shadowRecovery.stage != 3 && followDelegated != null && followDelegated.getDecisionId() == real.getDecisionId()
                        && (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MULLIGAN
                            || real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_BOTTOM_CARDS)) {
                    // measurement only (SearchReplay -Dfollow): the recorded mulligan and bottom cards, as the real
                    // game applied them (a log of the value-network pregame), in place of the shadow's Forge AI
                    resp = followDelegated;
                    live.answer(resp, "follow");
                } else if (shadowRecovery.stage != 3 && PregameValue.applies(real)) {
                    // 2026-11-29 directive item 4: the value network decides the mulligan and the bottom cards (never
                    // a search root: the answer goes to the real game and, below, to the shadow)
                    PregameValue pv = new PregameValue(magicdosa.agent.model.LeafNetwork.get(),
                        PregameValue.cardsOf(game, session, real.getSeat()));
                    pv.forcedMulligans(live.forcedMulligans(real.getSeat()));
                    resp = pv.answer(real);
                    live.searched(null, pv.counts);
                    live.answer(resp, "pregame value");
                } else if (shadowRecovery.stage != 3 && unsearchable != null) {
                    // P4′ (switch, default off): a search root the search cannot copy, the policy head's
                    resp = searchBridge.policyWhereUnsearchable(real, unsearchable);
                    resp = searchBridge.judgeCombat(real, resp);
                    live.answer(resp, "policy head (unsearchable)");
                } else if (shadowRecovery.stage != 3) {
                    if (live.search() == null || searchBridge.stackBlocks(real)
                            || !(magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real)
                                || magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType()) && searchBridge.anchorValidFor(real))) {
                        // live, tracking: the shadow game's Forge AI answers (the decision layer maps its answer back);
                        // with search, the roots search does not take yet (inside an action) are delegated the same way
                        pendingReal = real;
                        delegateNext = true;
                        return DecisionResponse.getDefaultInstance();
                    }
                    FOLLOW_OWN = null;
                    var searches = SEARCHES;
                    resp = searches == null ? searchBridge.searched(real) : searches.apply(real, searchBridge::searched);
                    DecisionResponse own = FOLLOW_OWN; // measurement only (SearchReplay -Dfollow): judge the search's answer
                    if (own != null && own.getDecisionId() == real.getDecisionId()) {
                        searchBridge.judgeCombat(real, own);
                    } else {
                        resp = searchBridge.judgeCombat(real, resp);
                    }
                    live.answer(resp, "search");
                } else {
                    resp = live.withoutShadow(real, "search skipped: " + shadowRecovery.stageCause);
                    resp = searchBridge.judgeCombat(real, resp);
                    live.answer(resp, "without shadow");
                }
                decisionIdx++;
                afterAnswer(real);
            } else if (resp.getDecisionId() == UNKNOWN_ANSWER) {
                lastTry.put(id, false);
                throw new Unwind("decision " + id + ": the real game's answer is unknown (unintended fallback)",
                    Unwind.Kind.NEXT_TURN, real.getObservation().getGame().getTurn());
            }
            // the real answer, by candidate where the lists differ
            DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(request.getGameId())
                .setDecisionId(request.getDecisionId());
            for (int i : resp.getChosenList()) {
                var c = real.getCandidates(i);
                // equal candidates (two abilities under one key) are matched by their rank among the equal ones
                int rank = 0;
                for (int k = 0; k < i; k++) {
                    if (real.getCandidates(k).equals(c)) {
                        rank++;
                    }
                }
                int j = -1;
                for (int k = 0, seen = 0; k < request.getCandidatesCount(); k++) {
                    if (request.getCandidates(k).equals(c) && seen++ == rank) {
                        j = k;
                        break;
                    }
                }
                if (j < 0) {
                    String why = "decision " + real.getDecisionId() + ": the real answer " + text(c) + " is not a shadow candidate";
                    if (Boolean.getBoolean("magicdosa.search.debug")) {
                        StringBuilder own = new StringBuilder();
                        for (var k : request.getCandidatesList()) {
                            own.append(" | ").append(text(k));
                        }
                        System.out.println("shadow debug: " + why + "; the shadow's candidates" + own); // diagnosis only
                    }
                    if (shadowRecovery.stage != 3 && !forcedRegeneration) {
                        shadowRecovery.escalate(real, why);
                    }
                    // the shadow cannot go on in this turn: this and the rest of the turn's decisions without search
                    lastTry.put(id, false);
                    throw new Unwind(why, Unwind.Kind.NEXT_TURN, real.getObservation().getGame().getTurn());
                }
                out.addChosen(j);
            }
            if (request.getType() != real.getType() || !ForgeGameSession.answerFits(request, out.build())) {
                // the real answer does not answer this shadow request (in recovery 3 the requests are paired in order,
                // without the fingerprint; an empty real answer passes the candidate mapping as it is): the shadow cannot
                // go on in this turn. Before, the decision layer refused the answer and the shadow ended in an error for
                // the rest of the game (audit-adapter S1: "answer [] breaks the request's constraints" against a
                // PRIORITY; gen0-c4, likely hgen0-47-g1)
                String why = "decision " + real.getDecisionId() + ": the real answer " + resp.getChosenList() + " to a "
                    + real.getType() + " does not answer the shadow's " + request.getType() + " "
                    + text(request.getConstraints());
                if (shadowRecovery.stage != 3 && !forcedRegeneration) {
                    shadowRecovery.escalate(real, why);
                }
                lastTry.put(id, false);
                throw new Unwind(why, Unwind.Kind.NEXT_TURN, real.getObservation().getGame().getTurn());
            }
            if (beliefSamples) {
                shadowIdentity.revealsAhead(real.getAppliedSeq());
            }
            return out.build();
        }
    }

    /** Live mode: the last real event taken into the other seat's record and the shuffle list. */
    long ingestedSeq;

    /** Live mode: the real events that came in since the last look join the other seat's record and the shuffles. */
    void extendRecord() {
        if (rec.events.isEmpty()) {
            return;
        }
        for (Event e : rec.events.tailMap(ingestedSeq, false).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                shadowLibrary.realShuffles.computeIfAbsent(e.getLibraryShuffled().getSeat(), k -> new ArrayList<>()).add(e.getSeq());
            }
            if (answerBearing(e, opponent)) {
                opponentRecord.add(e);
            }
        }
        ingestedSeq = Math.max(ingestedSeq, rec.events.lastKey());
    }

    /**
     * Live mode, after an answer went to the real game and the next request (or the end) came in: the new events join
     * the record, and what the real stream shows up to the next request is taken (draws on top, identities shown).
     */
    private void afterAnswer(DecisionRequest real) {
        extendRecord();
        for (Player p : game.getRegisteredPlayers()) {
            shadowLibrary.departuresOnTop(game.getRegisteredPlayers().indexOf(p), real.getAppliedSeq());
            // and, as before the decision, the cards the viewer was looking at keep their places above them: the answered
            // effect still holds the library's top (Birthing Ritual's seven), and a later draw put on top of them went to
            // the bottom in their last one's stead, which then stayed on top, known there, where the real game has it in
            // the bottom group (gen1a 101-g2 turn 13, 128-g2 turn 12: the turn start differed, rebuilt or skipped)
            shadowLibrary.knownPositions(game.getRegisteredPlayers().indexOf(p), real.getObservation());
        }
    }

    /** The sequence number the shadow's stream has reached. */
    private long lastSeq() {
        return lastShadowSeq;
    }

    // ---- the other seat's record ----

    final class Replay implements ReplaySource {
        @Override
        public Event peek(int seat) {
            if (stop) {
                throw new Unwind("stopped", Unwind.Kind.END);
            }
            while (opponentIdx < opponentRecord.size() && opponentUsed.contains(opponentIdx)) {
                opponentIdx++;
            }
            if (opponentIdx >= opponentRecord.size() && opponentRecord.size() > 0 && rec.events.lastKey() <= lastSeq()
                    && (live == null || live.over())) {
                throw new Unwind("the record of the other seat has no more", Unwind.Kind.END);
            }
            Event next = opponentIdx < opponentRecord.size() ? opponentRecord.get(opponentIdx) : null;
            if (beliefSamples && next != null) {
                // the card a recorded cast or land play uses is the card the record names
                switch (next.getBodyCase()) {
                    case CAST_SPELL -> {
                        shadowIdentity.identity(next.getCastSpell().getCardId(), next.getCastSpell().getSpell().getCard().getOracleId());
                        shadowIdentity.costIdentities(next.getSeq(), next.getCastSpell().getCostIdsList());
                    }
                    case ACTIVATE_ABILITY -> shadowIdentity.costIdentities(next.getSeq(), next.getActivateAbility().getCostIdsList());
                    case PLAY_LAND -> shadowIdentity.identity(next.getPlayLand().getCardId(), next.getPlayLand().getLand().getOracleId());
                    default -> { }
                }
            }
            return next;
        }

        @Override
        public void consume(int seat) {
            Event next = peek(seat);
            if (!beliefSamples && next != null) {
                // verification 1: the draws this action brings take the cards the record names
                // (ShadowLibrary.departuresUntilNextRecord); at the action, not at a peek, which can look past an effect
                // still on the stack
                shadowLibrary.departuresUntilNextRecord(next.getSeq() - 1);
            } else if (beliefSamples && next != null) {
                // verification 2: the same, where the draws only pick among a random-order group's members
                result.libraryReorders += shadowLibrary.beliefDeparturesUntilNextRecord(next.getSeq() - 1);
            }
            if (beliefSamples && !shadowIdentity.pendingReveals.isEmpty()) {
                // reveals taken ahead whose card the shadow made since (a library shuffled inside a fetch's resolution
                // gives the cards new IDs): before the effect the other seat's action lets resolve looks at them
                // (holdout gen1 round 1 hme12-gen0-89-g1 seat 0 turn 6: the fetched land's surveil put the shadow's
                // sampled top card into the graveyard, a permanent card that set off Moonshadow, and the recorded
                // sorcery could not be cast with that trigger on the stack: four turns without search)
                shadowIdentity.applyPendingReveals(false);
            }
            opponentIdx++;
        }

        @Override
        public Event takeChoice(int seat, String method) {
            return takeChoice(seat, method, r -> true);
        }

        @Override
        public boolean hasChoice(int seat, String method) {
            peek(seat);
            for (int i = opponentIdx; i < opponentRecord.size(); i++) {
                Event e = opponentRecord.get(i);
                if (e.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                    return false; // the seat's next action ends the window
                }
                if (!opponentUsed.contains(i) && e.getResolutionChoice().getEnginePrompt().equals(method)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public Event takeChoice(int seat, String method, java.util.function.Predicate<magicdosa.protocol.v1.ResolutionChoice> fits) {
            peek(seat);
            for (int i = opponentIdx; i < opponentRecord.size(); i++) {
                Event e = opponentRecord.get(i);
                if (e.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                    return null; // the seat's next action ends the window
                }
                if (!opponentUsed.contains(i) && e.getResolutionChoice().getEnginePrompt().equals(method)
                        && fits.test(e.getResolutionChoice())) {
                    opponentUsed.add(i);
                    if (beliefSamples && game.getStack().isResolving()) {
                        for (var c : e.getResolutionChoice().getChosenList()) {
                            shadowIdentity.heldByEffect.add(c.getEntityId());
                        }
                    }
                    if (beliefSamples) {
                        // a chosen hidden card (discard, search) is the card its later move shows
                        for (var c : e.getResolutionChoice().getChosenList()) {
                            Card chosen = session.cardOf(c.getEntityId());
                            if (game.getStack().isResolving() && chosen != null && chosen.isInZone(ZoneType.Library)) {
                                // a card a dig looked at: the effect holds the looked cards, and a swap would put
                                // another card under the chosen ID; its reveal waits until the effect moved it
                                continue;
                            }
                            for (Event m : rec.events.tailMap(e.getSeq(), false).values()) {
                                if (m.getBodyCase() == Event.BodyCase.ZONE_MOVE && m.getZoneMove().getPrevId() == c.getEntityId()) {
                                    shadowIdentity.identity(c.getEntityId(), m.getZoneMove().getOracleId());
                                    break;
                                }
                            }
                        }
                    }
                    return e;
                }
            }
            return null;
        }

        @Override
        public boolean noRecordMeansNone() {
            return beliefSamples;
        }

        @Override
        public Boolean spendsManaAhead(int seat) {
            long[] w = window(seat);
            if (w == null) {
                return null;
            }
            for (Event e : rec.events.subMap(w[0], false, w[1], false).values()) {
                if (e.getBodyCase() == Event.BodyCase.MANA_SPENT && e.getManaSpent().getSeat() == seat) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public long movedFrom(long id) {
            for (Event e : rec.events.values()) {
                if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getId() == id) {
                    return e.getZoneMove().getPrevId();
                }
            }
            return 0;
        }

        @Override
        public boolean ceased(long id) {
            for (Event e : rec.events.values()) {
                if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getPrevId() == id) {
                    return e.getZoneMove().getId() == 0;
                }
            }
            return false;
        }

        @Override
        public List<magicdosa.protocol.v1.PoolMana> manaAddedAhead(int seat) {
            long[] w = window(seat);
            List<magicdosa.protocol.v1.PoolMana> out = new ArrayList<>();
            if (w != null) {
                for (Event e : rec.events.subMap(w[0], false, w[1], false).values()) {
                    if (e.getBodyCase() == Event.BodyCase.MANA_ADDED && e.getManaAdded().getSeat() == seat) {
                        out.addAll(e.getManaAdded().getManaList());
                    }
                }
            }
            return out;
        }

        /** {@link #movesAhead}'s record window: after the seat's last entry taken, before its next action; null if none. */
        private long[] window(int seat) {
            peek(seat);
            long after = -1;
            for (int i = 0; i < opponentRecord.size(); i++) {
                if (i < opponentIdx || opponentUsed.contains(i)) {
                    after = Math.max(after, opponentRecord.get(i).getSeq());
                }
            }
            long until = Long.MAX_VALUE;
            for (int i = opponentIdx; i < opponentRecord.size(); i++) {
                Event e = opponentRecord.get(i);
                if (!opponentUsed.contains(i) && e.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                    until = e.getSeq();
                    break;
                }
            }
            return after < 0 ? null : new long[] {after, until};
        }

        @Override
        public List<Long> movesAhead(int seat, magicdosa.protocol.v1.Zone from) {
            peek(seat);
            // from the last of the seat's record entries taken (its action or a choice already used) to its next action
            long after = -1;
            for (int i = 0; i < opponentRecord.size(); i++) {
                if (i < opponentIdx || opponentUsed.contains(i)) {
                    after = Math.max(after, opponentRecord.get(i).getSeq());
                }
            }
            long until = Long.MAX_VALUE;
            for (int i = opponentIdx; i < opponentRecord.size(); i++) {
                Event e = opponentRecord.get(i);
                if (!opponentUsed.contains(i) && e.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                    until = e.getSeq();
                    break;
                }
            }
            if (after < 0) {
                return List.of();
            }
            List<Long> out = new ArrayList<>();
            for (Event e : rec.events.subMap(after, false, until, false).values()) {
                if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getFrom() == from
                        && e.getZoneMove().getOwnerSeat() == seat) {
                    out.add(e.getZoneMove().getPrevId());
                }
            }
            return out;
        }

        @Override
        public List<Long> libraryAfter(int seat, long seq) {
            if (beliefSamples) {
                // verification ②: the order the real stream later takes cards from the top is public (which
                // objects, not what they are); the rest is left to Forge AI's arrangement
                return shadowLibrary.departures(seat, seq);
            }
            // the next hidden-state record after the event, with the cards that left that library in between put
            // back in front, in the order they left (drawn, milled, ...)
            PrivilegedRecord next = null;
            for (PrivilegedRecord r : rec.privileged) {
                if (r.getSeq() >= seq) {
                    next = r;
                    break;
                }
            }
            if (next == null) {
                return List.of();
            }
            List<Long> lib = null;
            for (LibraryOrder l : next.getPrivileged().getLibrariesList()) {
                if (l.getSeat() == seat) {
                    lib = l.getIdsList();
                }
            }
            if (lib == null) {
                return List.of();
            }
            List<Long> out = new ArrayList<>();
            for (Event e : rec.events.subMap(seq, false, next.getSeq(), true).values()) {
                if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                        && e.getZoneMove().getOwnerSeat() == seat) {
                    out.add(e.getZoneMove().getPrevId());
                }
            }
            out.addAll(lib);
            return out;
        }

        @Override
        public void mismatch(int seat, String what) {
            if (result.replayMismatches.size() < 20) {
                result.replayMismatches.add("turn " + game.getPhaseHandler().getTurn() + " "
                    + game.getPhaseHandler().getPhase() + ": " + what);
            }
        }

        @Override
        public void refused(int seat, String what) {
            mismatch(seat, what);
            shadowRecovery.escalateReplay("other seat's replay refused: " + what);
        }

        @Override
        public List<String> castOptionalCosts(int seat, Event cast) {
            long spell = cast.getCastSpell().getSpellId();
            List<DecisionRequest> after = new ArrayList<>();
            for (GameRecord.Decision d : rec.decisions) {
                if (d.record().getRequest().getAppliedSeq() >= cast.getSeq()) {
                    after.add(d.record().getRequest());
                }
            }
            if (live != null && live.pending() != null) {
                after.add(live.pending());
            }
            for (DecisionRequest q : after) {
                for (var item : q.getObservation().getStackList()) {
                    if (item.getId() == spell) {
                        return item.getOptionalCostsList();
                    }
                }
            }
            return null;
        }

        @Override
        public void cannotApply(int seat, String what) {
            mismatch(seat, what);
            shadowRecovery.escalateReplay("other seat's replay cannot apply: " + what);
        }
    }

    private static String text(Message m) {
        if (m == null) {
            return "none";
        }
        String s = com.google.protobuf.TextFormat.shortDebugString(m);
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
