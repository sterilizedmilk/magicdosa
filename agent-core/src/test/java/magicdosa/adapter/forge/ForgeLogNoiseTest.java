package magicdosa.adapter.forge;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The EventBus log filter drops only the report of a null-phase turn event's toString() failure (a game-start snapshot
 * rebuild); any other EventBus error is still logged.
 */
class ForgeLogNoiseTest {

    private static NullPointerException npeFrom(String cls, String method) {
        NullPointerException e = new NullPointerException("Cannot read field \"nameForUi\" because \"this.phase\" is null");
        e.setStackTrace(new StackTraceElement[] {new StackTraceElement(cls, method, "X.java", 1),
            new StackTraceElement("com.google.common.eventbus.EventBus", "handleSubscriberException", "EventBus.java", 2)});
        return e;
    }

    private static LogRecord record(Throwable t) {
        LogRecord r = new LogRecord(Level.SEVERE, "Exception thrown while handling exception");
        r.setThrown(t);
        return r;
    }

    @Test
    void onlyTheNullPhaseTurnEventRecordIsDropped() {
        assertTrue(ForgeLogNoise.nullPhaseTurnEvent(record(npeFrom("forge.game.event.GameEventTurnPhase", "toString"))));
        assertFalse(ForgeLogNoise.nullPhaseTurnEvent(record(npeFrom("forge.game.GameLogFormatter", "visit"))));
        assertFalse(ForgeLogNoise.nullPhaseTurnEvent(record(new IllegalStateException("a real error"))));
        assertFalse(ForgeLogNoise.nullPhaseTurnEvent(record(null)));

        ForgeLogNoise.install();
        ForgeLogNoise.install(); // idempotent
        Logger bus = Logger.getLogger(ForgeLogNoise.EVENT_BUS_LOGGER);
        AtomicInteger seen = new AtomicInteger();
        Handler h = new Handler() {
            @Override
            public void publish(LogRecord r) {
                seen.incrementAndGet();
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        bus.addHandler(h);
        try {
            bus.log(record(npeFrom("forge.game.event.GameEventTurnPhase", "toString")));
            assertEquals(0, seen.get(), "the known record is dropped");
            bus.log(record(new IllegalStateException("a real subscriber error")));
            assertEquals(1, seen.get(), "other errors still reach the handlers");
        } finally {
            bus.removeHandler(h);
        }
    }

    /**
     * Once compiled, the turn event's toString() throws the JIT's preallocated NullPointerException with no stack
     * (2026-12-05 error sweep, 15,280 records in a 10k conversion). It is dropped only while this thread applies a
     * snapshot.
     */
    @Test
    void theStacklessFastThrowIsDroppedOnlyWhileApplyingASnapshot() {
        NullPointerException stackless = new NullPointerException();
        stackless.setStackTrace(new StackTraceElement[0]);
        assertFalse(ForgeLogNoise.nullPhaseTurnEvent(record(stackless)), "outside a snapshot apply it is logged");
        boolean[] inside = new boolean[3];
        ForgeLogNoise.whileApplyingSnapshot(() -> {
            inside[0] = ForgeLogNoise.nullPhaseTurnEvent(record(stackless));
            inside[1] = ForgeLogNoise.nullPhaseTurnEvent(record(npeFrom("forge.game.GameLogFormatter", "visit")));
            ForgeLogNoise.whileApplyingSnapshot(() -> { }); // nested: the mark stays
            inside[2] = ForgeLogNoise.nullPhaseTurnEvent(record(stackless));
        });
        assertTrue(inside[0], "a stackless NullPointerException while applying is the known record");
        assertFalse(inside[1], "a NullPointerException with another stack is still logged");
        assertTrue(inside[2]);
        assertFalse(ForgeLogNoise.nullPhaseTurnEvent(record(stackless)), "the mark is cleared afterwards");
    }
}
