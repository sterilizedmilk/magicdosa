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
}
