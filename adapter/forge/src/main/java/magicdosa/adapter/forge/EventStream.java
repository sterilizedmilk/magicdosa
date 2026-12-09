package magicdosa.adapter.forge;

import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogRecord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The per-seat event streams of {@link ForgeGameSession}: sequence numbers, sending and logging an event, the events
 * of one action held back until the action's own event is out, and the switches that silence the streams (a quiet
 * session, one that stopped listening, a read that must not report).
 */
final class EventStream {
    private final ForgeGameSession session;

    EventStream(ForgeGameSession session) {
        this.session = session;
    }

    final Map<Integer, Long> seq = new HashMap<>();
    /** While a controller plays something, state changes wait here until its action event is out (see events.proto). */
    int actionDepth;
    /** An action event was emitted since the outermost action began. */
    boolean actionEventSeen;
    private final List<Event.Builder> deferred = new ArrayList<>();

    /** See {@link #quiet()}. */
    boolean quiet;

    /**
     * From now on nothing is streamed or observed: no events, reveals, facts, observations or turn-start snapshots
     * are built, and requests carry no observation. Entity, ability and trigger IDs are still issued as before, so
     * candidates stay what they were. For a search copy whose remaining decisions all go to Forge AI (a rollout): its
     * client discards the stream and never reads the observation. Cannot be undone.
     */
    public void quiet() {
        quiet = true;
    }

    /** See {@link #stopListening()}. */
    boolean deaf;

    /**
     * From now on the game's events are ignored (Forge has no way to unsubscribe). For a search copy whose players
     * were handed to plain Forge AI controllers: nothing asks this session again, so its IDs need not follow the game.
     * Cannot be undone.
     */
    public void stopListening() {
        quiet = true;
        deaf = true;
    }

    // ---- event streams ----

    /** Builds an event body per agent seat ({@code body} may leave the builder untouched to skip that seat). */
    void emit(boolean engineHandled, BiConsumer<Integer, Event.Builder> body) {
        if (quiet) {
            return;
        }
        if (session.agentSeats.isEmpty()) {
            // no agent seat, no stream: the match clock still counts the decisions, as seat 0 would see them
            // (protocol 46: Forge AI vs Forge AI matches play by the same clock as agent matches)
            Event.Builder b = Event.newBuilder();
            body.accept(0, b);
            if (b.getBodyCase() != Event.BodyCase.BODY_NOT_SET) {
                session.clockEvent(b.setTurn(session.game.getPhaseHandler().getTurn()).build());
            }
            return;
        }
        for (int viewer : session.agentSeats) {
            Event.Builder b = Event.newBuilder();
            body.accept(viewer, b);
            if (b.getBodyCase() == Event.BodyCase.BODY_NOT_SET) {
                continue;
            }
            b.setGameId(session.gameId).setViewerSeat(viewer).setTurn(session.game.getPhaseHandler().getTurn())
                .setStep(ObservationBuilder.step(session.game)).setEngineHandled(engineHandled);
            if (actionDepth > 0) {
                deferred.add(b); // built now, numbered when published
            } else {
                publish(b);
            }
        }
    }

    private void publish(Event.Builder b) {
        Event e = b.setSeq(seq.merge(b.getViewerSeat(), 1L, Long::sum)).build();
        session.clockEvent(e);
        session.log.write(LogRecord.newBuilder().setEvent(e).build()); // the log first: it keeps what the engine did if agent-core is gone
        send(AdapterMessage.newBuilder().setEvent(e).build());
    }

    /** An action event: published before the state changes held back since the action began, which follow it. */
    void emitAction(Consumer<Event.Builder> body) {
        actionEventSeen = true;
        emitNow(body);
        flushDeferred();
    }

    /** An action a controller reports in the middle of playing something (e.g. the order it puts triggers in). */
    void reportAction(Consumer<Event.Builder> body) {
        session.zoneSync.syncZones();
        emitAction(body);
    }

    /** Published at once, ahead of anything held back. */
    void emitNow(Consumer<Event.Builder> body) {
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
            session.zoneSync.syncZones(); // what happened before belongs to no action
            actionEventSeen = false;
        }
        actionDepth++;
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
        session.zoneSync.syncZones();
        if (--actionDepth == 0) {
            flushDeferred();
            session.zoneSync.idsAtActionStart.clear();
        }
    }

    /** Same body for every seat. */
    void emitAll(boolean engineHandled, Consumer<Event.Builder> body) {
        emit(engineHandled, (viewer, b) -> body.accept(b));
    }

    /** The log's last record (game over or aborted) is written. */
    boolean ended;

    void send(AdapterMessage m) {
        try {
            session.client.send(m);
        } catch (Exception e) {
            session.stats.sendFailures++;
            throw new IllegalStateException("could not send to agent-core", e);
        }
    }

    /**
     * Depth of {@link #reading} scopes. A read of the game state (agent-core's derived inputs read on the real game by
     * the runner's imitation hook, 2026-12-03) may make Forge ask a controller (a payment check asks for convoke cards);
     * those calls are no decisions of the game and are neither logged nor counted.
     */
    int reading;

    /** Runs a read of the game with the controller calls it makes left out of the log and the counts. */
    public <T> T reading(java.util.function.Supplier<T> read) {
        reading++;
        try {
            return read.get();
        } finally {
            reading--;
        }
    }

    /** Whether the log already ends with the game's last record ({@link #finish()} or {@link #abort(Throwable)}). */
    public boolean ended() {
        return ended;
    }
}
