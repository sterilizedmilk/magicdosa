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
 * Recovery of the shadow game: the turn-start checkpoint (TurnPoint) and recovery 1's restore, the rebuild from a
 * real turn-start snapshot (recovery 2), the recovery stage of the turn and its escalation to a turn without search
 * (recovery 3). restore puts back the record cursors and the libraries' and identities' saved fields in the order it
 * always did.
 */
final class ShadowRecovery {
    private final ShadowGame shadowGame;

    ShadowRecovery(ShadowGame shadowGame) {
        this.shadowGame = shadowGame;
    }

    /** Everything a recovery ① needs to go back to the start of the turn. */
    private record TurnPoint(int turn, GameMemento memento, Runnable gaps, Runnable session, List<StateCopy> controllers, int decisionIdx,
                             int opponentIdx, Set<Integer> opponentUsed, Map<Integer, Integer> shuffles, long lastShadowSeq,
                             int shadowEvents, Set<Long> shownIds) {}

    private GameMemento.Recorder recorder = new GameMemento.Recorder();
    TurnPoint candidate;
    TurnPoint turnStart;
    /** Recovery stage of the current turn: 0 tracking, 1 after ①, 2 after ②, 3 search skipped for the rest of it. */
    int stage;
    String stageCause = "";
    /** The turn the recovery stage belongs to: replaying that turn after a restore keeps the stage. */
    int stageTurn = -1;
    int lastComparedTurn = -1;

    /** Handles an unwind of the shadow; true when the shadow ends. May throw another unwind (handled in turn). */
    boolean recover(ShadowGame.Unwind u, long firstSeq) {
        if (u.kind == ShadowGame.Unwind.Kind.END) {
            shadowGame.result.end = u.why;
            shadowGame.shadowCompare.eventCounts(firstSeq);
            return true;
        }
        if (u.kind == ShadowGame.Unwind.Kind.RESTORE && turnStart != null) {
            restore(turnStart);
            return false;
        }
        if (u.kind == ShadowGame.Unwind.Kind.NEXT_TURN) {
            String why = u.why.replaceAll("\\{.*", "").replaceAll("\\d+", "N");
            skipCause = "to the next turn start: " + (why.length() > 90 ? why.substring(0, 90) : why);
            GameRecord.Snapshot next = snapshotAfter(u.turn);
            while (next == null && shadowGame.live != null && shadowGame.live.pending() != null) {
                // live: the real game has not reached a later turn start yet; its requests until then are
                // decided without the shadow (search skipped)
                DecisionRequest p = shadowGame.live.pending();
                shadowGame.live.answer(shadowGame.live.withoutShadow(p, "search skipped: " + u.why), "without shadow");
                next = snapshotAfter(u.turn);
            }
            if (next == null) {
                // no later turn start: the rest of the game is decided without search
                skipDecisions(shadowGame.rec.decisions.size());
                shadowGame.result.end = u.why + " (no later turn start)";
                shadowGame.shadowCompare.eventCounts(firstSeq);
                return true;
            }
            int from = shadowGame.decisionIdx;
            rebuild(next);
            int to = shadowGame.decisionIdx;
            shadowGame.decisionIdx = from;
            skipDecisions(to);
            return false;
        }
        // recovery 2, a turn start that does not match, or forced per-turn regeneration (measurement):
        // rebuild from the real snapshot of the turn
        int turn = u.kind == ShadowGame.Unwind.Kind.RESTORE ? shadowGame.game.getPhaseHandler().getTurn() : lastComparedTurn;
        GameRecord.Snapshot snap = snapshotOfTurn(turn);
        if (snap == null) {
            shadowGame.result.end = "no snapshot for turn " + turn;
            return true;
        }
        int keep = stage;
        rebuild(snap);
        stage = keep;
        return false;
    }

    /** The unwind behind {@code t}, also when Forge wrapped it on the way out (AbilityFactory wraps Errors). */
    static ShadowGame.Unwind unwind(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ShadowGame.Unwind u) {
                return u;
            }
        }
        return null;
    }

    /** Recovery ③ past the shadow: the real decisions up to {@code to} (exclusive) are decided without search. */
    private void skipDecisions(int to) {
        while (shadowGame.decisionIdx < to) {
            long id = shadowGame.rec.decisions.get(shadowGame.decisionIdx++).record().getRequest().getDecisionId();
            shadowGame.firstTry.putIfAbsent(id, false);
            shadowGame.lastTry.put(id, false);
            skipped();
        }
    }

    /** The builder's gaps at the last rebuild, as kinds (measurement only). */
    private java.util.Set<String> lastRebuildGaps = java.util.Set.of();

    String rebuildGaps() {
        return lastRebuildGaps.isEmpty() ? " (builder gaps: none)" : " (builder gaps: " + String.join("; ", lastRebuildGaps) + ")";
    }

    /** The cause the next search-skipped decisions are counted under (measurement only). */
    String skipCause = "unknown";

    void skipped() {
        shadowGame.result.searchSkipped++;
        shadowGame.result.skippedBy.merge(skipCause, 1, Integer::sum);
    }

    /** The first real turn-start snapshot after {@code turn}, or null. */
    private GameRecord.Snapshot snapshotAfter(int turn) {
        for (GameRecord.Snapshot x : shadowGame.rec.snapshots) {
            if (x.snapshot().getObservation().getGame().getTurn() > turn) {
                return x;
            }
        }
        return null;
    }

    GameRecord.Snapshot snapshotOfTurn(int turn) {
        if (turn == 0) {
            return startSnapshot;
        }
        for (GameRecord.Snapshot s : shadowGame.rec.snapshots) {
            if (s.snapshot().getObservation().getGame().getTurn() == turn) {
                return s;
            }
        }
        return null;
    }
    /** The turn the shadow was last rebuilt for: its own start of that turn is compared, not rebuilt again. */
    int rebuiltTurn = -1;
    GameRecord.Snapshot startSnapshot;

    TurnPoint checkpoint() {
        long t0 = System.nanoTime(); // measurement only
        GameMemento m = recorder.capture(shadowGame.game);
        List<StateCopy> ctl = new ArrayList<>();
        for (Player p : shadowGame.game.getRegisteredPlayers()) {
            ctl.addAll(((magicdosa.adapter.forge.ObservedAiController) p.getController()).stateCopies());
        }
        TurnPoint tp = new TurnPoint(shadowGame.game.getPhaseHandler().getTurn(), m, MementoGaps.capture(shadowGame.game), shadowGame.session.checkpoint(), ctl,
            shadowGame.decisionIdx, shadowGame.opponentIdx,
            new java.util.HashSet<>(shadowGame.opponentUsed), new java.util.HashMap<>(shadowGame.shadowLibrary.shuffles), shadowGame.lastShadowSeq, shadowGame.shadowEvents.size(),
            new java.util.HashSet<>(shadowGame.shadowIdentity.shownIds));
        shadowGame.result.mementos++;
        shadowGame.result.mementoNanos += System.nanoTime() - t0;
        magicdosa.agent.Timing.add("shadow.mementoCapture", t0);
        return tp;
    }

    /**
     * After a GameMemento restore, a card's (lazily rebuilt) keyword abilities can point to a copy of the card made
     * during the turn that was undone (seen: Solitude's evoke spell hosted by its battlefield copy, so Forge refuses to
     * cast it from hand). Every ability, trigger and static ability of every card is given back its own card as host.
     * A GameMemento issue (upstream candidate, see the report); our code only works around it.
     */
    private int repairHosts() {
        int repaired = 0;
        List<Card> all = new ArrayList<>();
        shadowGame.game.getCardsInGame().forEach(all::add);
        for (Player p : shadowGame.game.getRegisteredPlayers()) {
            p.getCardsIn(ZoneType.Sideboard).forEach(all::add);
        }
        for (Card c : all) {
            for (var sa : c.getSpellAbilities()) {
                if (sa.getHostCard() != c && sa.getHostCard() != null && sa.getHostCard().getId() == c.getId()) {
                    sa.setHostCard(c);
                    repaired++;
                }
            }
            for (var t : c.getTriggers()) {
                if (t.getHostCard() != c && t.getHostCard() != null && t.getHostCard().getId() == c.getId()) {
                    t.setHostCard(c);
                    repaired++;
                }
            }
            for (var st : c.getStaticAbilities()) {
                if (st.getHostCard() != c && st.getHostCard() != null && st.getHostCard().getId() == c.getId()) {
                    st.setHostCard(c);
                    repaired++;
                }
            }
        }
        return repaired;
    }

    /** Recovery ①: back to the turn-start checkpoint, the record cursors with it. */
    private void restore(TurnPoint tp) {
        long t0 = System.nanoTime(); // measurement only
        tp.memento().restore();
        tp.gaps().run(); // what the memento leaves out (until maps, cards added this / last turn)
        shadowGame.result.hostRepairs += repairHosts();
        tp.session().run();
        tp.controllers().forEach(StateCopy::restore);
        shadowGame.decisionIdx = tp.decisionIdx();
        shadowGame.shadowIdentity.revealedThrough = -1;
        shadowGame.opponentIdx = tp.opponentIdx();
        shadowGame.opponentUsed.clear();
        shadowGame.opponentUsed.addAll(tp.opponentUsed());
        shadowGame.shadowLibrary.shuffles.clear();
        shadowGame.shadowLibrary.plannedShuffle.clear();
        shadowGame.libraryTaken.clear();
        shadowGame.shadowLibrary.shuffles.putAll(tp.shuffles());
        shadowGame.lastShadowSeq = tp.lastShadowSeq();
        // ②: the identities shown up to the turn start; ones shown later in the turn are shown again as it replays (a
        // lock kept from the undone part would keep the card that has that identity now from trading it)
        shadowGame.shadowIdentity.shownIds.clear();
        shadowGame.shadowIdentity.shownIds.addAll(tp.shownIds());
        while (shadowGame.shadowEvents.size() > tp.shadowEvents()) {
            shadowGame.shadowEvents.remove(shadowGame.shadowEvents.size() - 1);
        }
        shadowGame.result.restoreNanos += System.nanoTime() - t0;
        magicdosa.agent.Timing.add("shadow.recovery1.restore", t0);
        reapplyKind = "shadow.recovery1.reapply";
        reapplyStart = magicdosa.agent.Timing.start();
    }

    /**
     * A rebuilt game: the cards plotted before the snapshot are plotted again (the snapshot's game state has no such
     * flag; Forge lets a plotted card be cast from exile only on a later turn than the one it was exiled on). The
     * record shows the plot: the activation of a card's plot keyword, then its move into exile.
     */
    private void plotted(long snapshotSeq) {
        java.util.Set<Long> plotting = new java.util.HashSet<>();
        for (Event e : shadowGame.rec.events.headMap(snapshotSeq, true).values()) {
            if (e.getBodyCase() == Event.BodyCase.ACTIVATE_ABILITY && e.getActivateAbility().getAbility().hasKeyword()
                    && e.getActivateAbility().getAbility().getKeyword().getName().equals("plot")) {
                plotting.add(e.getActivateAbility().getSourceId());
            } else if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && plotting.remove(e.getZoneMove().getPrevId())
                    && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_EXILE) {
                Card c = shadowGame.session.cardOf(e.getZoneMove().getId());
                if (c != null && c.isInZone(forge.game.zone.ZoneType.Exile)) {
                    c.setPlotted(true);
                    c.setTurnInZone(e.getTurn());
                }
            }
        }
    }

    /** A new shadow game from a real turn-start snapshot and the hidden state recorded with it. */
    void rebuild(GameRecord.Snapshot snap) {
        long t0 = magicdosa.agent.Timing.start();
        try {
            rebuildTimed(snap);
        } finally {
            magicdosa.agent.Timing.add("shadow.recovery2.rebuild", t0);
            reapplyKind = "shadow.recovery2.reapply";
            reapplyStart = magicdosa.agent.Timing.start();
        }
    }

    /** Measurement only: the recovery under way, timed until the shadow next compares with the real game. */
    private String reapplyKind;
    private long reapplyStart;

    void compared() {
        if (reapplyKind != null) {
            magicdosa.agent.Timing.add(reapplyKind, reapplyStart);
            reapplyKind = null;
        }
    }

    /**
     * Puzzle benchmark only ({@code docs/puzzle-bench.md}): builds the shadow's game for a snapshot in place of the
     * snapshot builder and its belief sample (a puzzle starts mid-turn, which a turn-start snapshot cannot express; the
     * benchmark builds the puzzle again, with the real game's entity IDs). Null in every other run.
     */
    public static volatile java.util.function.Function<TurnStartSnapshot, SnapshotBuilder.Result> BENCH_BUILD;

    private void rebuildTimed(GameRecord.Snapshot snap) {
        TurnStartSnapshot s = snap.snapshot();
        PrivilegedRecord hidden = shadowGame.rec.privilegedAt(s.getSeq());
        java.util.function.Function<TurnStartSnapshot, SnapshotBuilder.Result> bench = BENCH_BUILD;
        if (bench != null) {
            hidden = PrivilegedRecord.newBuilder().setSeq(s.getSeq()).setSeat(shadowGame.viewer).build();
        } else if (shadowGame.beliefSamples) {
            // cards from outside the game (a companion: in the command zone, or put into hand from there) are not
            // part of the 60
            Map<Integer, Set<String>> outside = new java.util.HashMap<>();
            Map<Long, String> known = new java.util.HashMap<>();
            for (var g : s.getObservation().getObjectsList()) {
                if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_COMMAND && !g.getOracleId().isEmpty()) {
                    outside.computeIfAbsent(g.getOwnerSeat(), k -> new java.util.HashSet<>()).add(g.getOracleId());
                }
            }
            // identities the viewer saw, followed through moves into hidden zones from public ones (the stream does
            // not repeat the identity there)
            Map<Long, String> oracleOf = new java.util.HashMap<>();
            for (var g : startSnapshot.snapshot().getObservation().getObjectsList()) {
                if (!g.getOracleId().isEmpty()) {
                    oracleOf.put(g.getId(), g.getOracleId());
                }
            }
            for (Event e : shadowGame.rec.events.headMap(s.getSeq(), true).values()) {
                if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED && !e.getCardRevealed().getOracleId().isEmpty()) {
                    oracleOf.put(e.getCardRevealed().getId(), e.getCardRevealed().getOracleId());
                }
                if (e.getBodyCase() != Event.BodyCase.ZONE_MOVE) {
                    continue;
                }
                var m = e.getZoneMove();
                String o = !m.getOracleId().isEmpty() ? m.getOracleId() : ShadowLibrary.publicZone(m.getFrom()) ? oracleOf.get(m.getPrevId()) : null;
                if (o == null) {
                    continue;
                }
                oracleOf.put(m.getId(), o);
                if (m.getOracleId().isEmpty()) {
                    known.put(m.getId(), o);
                }
                if (m.getFrom() == magicdosa.protocol.v1.Zone.ZONE_COMMAND) {
                    outside.computeIfAbsent(m.getOwnerSeat(), k -> new java.util.HashSet<>()).add(o);
                }
            }
            Privileged sampled = BeliefSampler.sample(s.getObservation(), outside, known,
                new java.util.Random(shadowGame.rec.header.getGameSeed() * 31 + s.getSeq()), 50);
            shadowGame.result.samples2++;
            if (sampled == null) {
                shadowGame.result.sampleFailures++;
                shadowGame.sample(shadowGame.result.samples, "no belief sample at turn " + s.getObservation().getGame().getTurn() + ": "
                    + BeliefSampler.lastFailure.get());
                shadowGame.result.recoveries3++;
                throw new ShadowGame.Unwind("no belief sample fits the snapshot at turn " + s.getObservation().getGame().getTurn(),
                    ShadowGame.Unwind.Kind.NEXT_TURN, s.getObservation().getGame().getTurn());
            }
            hidden = PrivilegedRecord.newBuilder().setSeq(s.getSeq()).setSeat(shadowGame.viewer).setPrivileged(sampled).build();
            shadowGame.shadowIdentity.shownIds.clear();
            shadowGame.shadowIdentity.pendingReveals.clear();
            shadowGame.shadowIdentity.heldByEffect.clear();
        }
        if (hidden == null) {
            throw new ShadowGame.Unwind("no hidden state recorded at the snapshot (seq " + s.getSeq() + ")", ShadowGame.Unwind.Kind.END);
        }
        long nextId = maxId(s, hidden) + 1;
        Map<Long, Long> prev = new java.util.HashMap<>();
        for (Event e : shadowGame.rec.events.headMap(s.getSeq(), true).values()) {
            if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getPrevId() != 0) {
                prev.put(e.getZoneMove().getId(), e.getZoneMove().getPrevId());
            }
        }
        SnapshotBuilder builder = new SnapshotBuilder(shadowGame.keys);
        SnapshotBuilder.Result built = bench != null ? bench.apply(s) : builder.build(s, hidden.getPrivileged(), nextId, id -> {
            long first = id;
            while (prev.containsKey(first)) {
                first = prev.get(first);
            }
            return first;
        });
        shadowGame.result.rebuilds++;
        built.gaps().forEach(g -> shadowGame.result.gaps.add("turn " + s.getObservation().getGame().getTurn() + ": " + g));
        lastRebuildGaps = new java.util.TreeSet<>();
        built.gaps().forEach(g -> lastRebuildGaps.add(g.replaceAll("\\d+", "#")));
        shadowGame.game = built.game();
        shadowGame.searchBridge.rebuilt();
        // Forge AI decides under a wall-clock limit; under load that changes its choices. Like the runner's
        // reproducible runs, the shadow gives it a long limit (a safeguard, never a decision budget)
        shadowGame.game.AI_TIMEOUT = 600;
        List<Deck> decks = new ArrayList<>();
        for (RegisteredPlayer rp : built.match().getPlayers()) {
            decks.add(rp.getDeck());
        }
        int[] won = new int[s.getObservation().getMatch().getPlayersCount()];
        for (MatchPlayer mp : s.getObservation().getMatch().getPlayersList()) {
            won[mp.getSeat()] = mp.getGamesWon();
        }
        shadowGame.gamesWon = won.clone();
        shadowGame.session = new ForgeGameSession(shadowGame.game, shadowGame.rec.header.getMatchId(), shadowGame.rec.header.getGameNumber(), decks, won, Set.of(shadowGame.viewer),
            shadowGame.new Client(), shadowGame.keys, LogSink.DISCARD, shadowGame.rec.header.getMode(), shadowGame.rec.header.getGameSeed());
        // an older record's seat answered unless costs as its protocol did (payUnlessCost from protocol 34)
        shadowGame.session.recordProtocol(Fingerprint.recordProtocol(shadowGame.rec.header));
        shadowGame.session.recordedTriggerTargets(shadowGame::recordedTriggerTargets);
        shadowGame.session.recordedShuffle(shadowGame.shadowLibrary::recordedShuffle);
        shadowGame.session.onAutoPass(p -> shadowGame.unaskedPriority(p));
        for (Player p : shadowGame.game.getRegisteredPlayers()) {
            if (p.getLobbyPlayer() instanceof magicdosa.adapter.forge.AgentLobbyPlayer lobby) {
                lobby.session(shadowGame.session); // the viewer controlling the other seat decides its choices, as in the real game
            }
        }
        for (Player p : shadowGame.game.getRegisteredPlayers()) {
            int seat = shadowGame.game.getRegisteredPlayers().indexOf(p);
            if (seat == shadowGame.viewer) {
                p.dangerouslySetController(new AgentPlayerController(shadowGame.game, p, p.getLobbyPlayer(), shadowGame.session));
            } else {
                p.dangerouslySetController(new ReplayAiController(shadowGame.game, p, p.getLobbyPlayer(), shadowGame.session, shadowGame.new Replay()));
            }
        }
        shadowGame.session.resume(s, built.ids(), built.effectIds(), built.nextId(), seenIds(s));
        shadowGame.eventsRebuiltAt(s.getSeq(), s.getObservation().getGame().getTurn());
        plotted(s.getSeq());
        shadowGame.pregame = s.getObservation().getGame().getTurn() == 0;
        rebuiltTurn = s.getObservation().getGame().getTurn();
        recorder = new GameMemento.Recorder();
        candidate = null;
        turnStart = null;
        stage = 0;
        if (!shadowGame.beliefSamples) {
            shadowGame.shadowLibrary.checkLibraries(hidden, "rebuild at turn " + s.getObservation().getGame().getTurn());
        } else {
            for (Player p : shadowGame.game.getRegisteredPlayers()) {
                shadowGame.shadowLibrary.departuresOnTop(shadowGame.game.getRegisteredPlayers().indexOf(p), s.getSeq());
            }
            shadowGame.shadowIdentity.revealsAheadAfterRebuild = s.getSeq();
            shadowGame.shadowIdentity.revealedThrough = s.getSeq();
        }
        // the record from here on
        long before = 0; // the last decision asked before the snapshot
        for (GameRecord.Decision d : shadowGame.rec.decisions) {
            if (d.at() < snap.at()) {
                before = Math.max(before, d.record().getRequest().getDecisionId());
            }
        }
        shadowGame.decisionIdx = 0;
        while (shadowGame.decisionIdx < shadowGame.rec.decisions.size()
                && shadowGame.rec.decisions.get(shadowGame.decisionIdx).record().getRequest().getDecisionId() <= before) {
            shadowGame.decisionIdx++;
        }
        shadowGame.shadowLibrary.shuffles.clear();
        shadowGame.shadowLibrary.plannedShuffle.clear();
        shadowGame.libraryTaken.clear();
        shadowGame.shadowLibrary.realShuffles.clear();
        for (Event e : shadowGame.rec.events.tailMap(s.getSeq(), false).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                shadowGame.shadowLibrary.realShuffles.computeIfAbsent(e.getLibraryShuffled().getSeat(), k -> new ArrayList<>()).add(e.getSeq());
            }
        }
        shadowGame.opponentRecord.clear();
        shadowGame.opponentUsed.clear();
        shadowGame.opponentIdx = 0;
        for (Event e : shadowGame.rec.events.tailMap(s.getSeq(), false).values()) {
            if (ShadowGame.answerBearing(e, shadowGame.opponent)) {
                shadowGame.opponentRecord.add(e);
            }
        }
        shadowGame.ingestedSeq = shadowGame.rec.events.isEmpty() ? s.getSeq() : Math.max(s.getSeq(), shadowGame.rec.events.lastKey());
        lastComparedTurn = s.getObservation().getGame().getTurn() - 1;
        if (shadowGame.shadowIdentity.revealsAheadAfterRebuild >= 0) {
            shadowGame.shadowIdentity.revealsAhead(shadowGame.shadowIdentity.revealsAheadAfterRebuild);
            shadowGame.shadowIdentity.revealsAheadAfterRebuild = -1;
        }
    }

    /**
     * The objects whose identity the seat has seen, as its stream shows it up to the snapshot: every ID the stream
     * named with an oracle_id, and the objects the snapshot shows outside libraries (a library card the seat knows is
     * one it saw before it went there, under an earlier ID, unless the stream named it).
     */
    private Set<Long> seenIds(TurnStartSnapshot s) {
        Set<Long> out = new java.util.HashSet<>();
        for (Event e : shadowGame.rec.events.headMap(s.getSeq(), true).values()) {
            switch (e.getBodyCase()) {
                case ZONE_MOVE -> {
                    // a card put into a library is named to a seat that saw it before, under its old ID
                    if (!e.getZoneMove().getOracleId().isEmpty()
                            && e.getZoneMove().getTo() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                        out.add(e.getZoneMove().getId());
                    }
                }
                case CARD_REVEALED -> {
                    if (!e.getCardRevealed().getOracleId().isEmpty()) {
                        out.add(e.getCardRevealed().getId());
                    }
                }
                case OBJECT_CREATED -> {
                    if (!e.getObjectCreated().getOracleId().isEmpty()) {
                        out.add(e.getObjectCreated().getId());
                    }
                }
                default -> { }
            }
        }
        for (var g : s.getObservation().getObjectsList()) {
            if (!g.getOracleId().isEmpty() && g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                out.add(g.getId());
            }
        }
        return out;
    }

    /** The largest entity ID the stream has named up to the snapshot, the snapshot and its hidden state included. */
    private long maxId(TurnStartSnapshot s, PrivilegedRecord hidden) {
        long[] max = {0};
        for (Event e : shadowGame.rec.events.headMap(s.getSeq(), true).values()) {
            maxId(e, max);
        }
        maxId(s, max);
        maxId(hidden, max);
        return max[0];
    }

    private static void maxId(Message m, long[] max) {
        for (Map.Entry<FieldDescriptor, Object> e : m.getAllFields().entrySet()) {
            FieldDescriptor f = e.getKey();
            String n = f.getName();
            if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                if (f.isRepeated()) {
                    for (Object o : (List<?>) e.getValue()) {
                        maxId((Message) o, max);
                    }
                } else {
                    maxId((Message) e.getValue(), max);
                }
            } else if (f.getJavaType() == FieldDescriptor.JavaType.LONG
                    && (n.equals("id") || n.endsWith("_id") || n.endsWith("_ids")) && !n.equals("decision_id")) {
                if (f.isRepeated()) {
                    for (Object o : (List<?>) e.getValue()) {
                        max[0] = Math.max(max[0], (Long) o);
                    }
                } else {
                    max[0] = Math.max(max[0], (Long) e.getValue());
                }
            }
        }
    }

    /**
     * Recovery after a critical mismatch at {@code real}: ① the turn again from its memento, ② a rebuild from the
     * real turn-start snapshot, ③ (returns) the rest of the turn without search.
     */
    void escalate(DecisionRequest real, String cause) {
        int turnNow = shadowGame.game.getPhaseHandler().getTurn();
        if (turnNow != stageTurn) {
            stage = 0;
            stageTurn = turnNow;
        }
        String where = "decision " + real.getDecisionId();
        if (stage == 0) {
            stage = 1;
            shadowGame.result.recoveries1++;
            stageCause = cause;
            throw new ShadowGame.Unwind("recovery 1 at " + where, ShadowGame.Unwind.Kind.RESTORE);
        } else if (stage == 1) {
            stage = 2;
            shadowGame.result.recoveries2++;
            shadowGame.result.recovery1Failed.merge(ShadowCompare.kind(cause), 1, Integer::sum);
            throw new ShadowGame.Unwind("recovery 2 at " + where, ShadowGame.Unwind.Kind.RESTORE);
        }
        stage = 3;
        shadowGame.result.recoveries3++;
        shadowGame.result.recovery2Failed.merge(ShadowCompare.kind(cause), 1, Integer::sum);
        skipCause = "recovery 2 did not hold: " + ShadowCompare.kind(cause) + rebuildGaps();
        shadowGame.sample(shadowGame.result.samples, "search skipped for the rest of turn " + real.getObservation().getGame().getTurn() + ": " + cause);
    }

    /**
     * Recovery after the engine refused the other seat's recorded answer (the shadow cannot go on as recorded): ① and ②
     * as for a critical mismatch at a decision; ③ gives up the rest of the turn (the shadow cannot play past it) and
     * tracking resumes from the real snapshot of the next turn.
     */
    void escalateReplay(String cause) {
        int turnNow = shadowGame.game.getPhaseHandler().getTurn();
        if (turnNow != stageTurn) {
            stage = 0;
            stageTurn = turnNow;
        }
        String where = "turn " + turnNow + " " + shadowGame.game.getPhaseHandler().getPhase();
        shadowGame.sample(shadowGame.result.samples, where + ": " + cause);
        if (stage == 0) {
            stage = 1;
            shadowGame.result.recoveries1++;
            stageCause = cause;
            throw new ShadowGame.Unwind("recovery 1 at " + where, ShadowGame.Unwind.Kind.RESTORE);
        } else if (stage == 1) {
            stage = 2;
            shadowGame.result.recoveries2++;
            shadowGame.result.recovery1Failed.merge(ShadowCompare.kind(cause), 1, Integer::sum);
            throw new ShadowGame.Unwind("recovery 2 at " + where, ShadowGame.Unwind.Kind.RESTORE);
        }
        stage = 3;
        shadowGame.result.recoveries3++;
        shadowGame.result.recovery2Failed.merge(ShadowCompare.kind(cause), 1, Integer::sum);
        throw new ShadowGame.Unwind(cause, ShadowGame.Unwind.Kind.NEXT_TURN, turnNow);
    }
}
