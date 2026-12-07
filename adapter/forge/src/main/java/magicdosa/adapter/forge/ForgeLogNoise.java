package magicdosa.adapter.forge;

import java.util.logging.Filter;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Drops one known, harmless log record and nothing else (2026-11-29 log review, finding: 200-400 lines per worker log).
 * <p>
 * Rebuilding a game-start snapshot (turn 0, {@code activephase=NONE}) makes Forge's {@code PhaseHandler.devModeSet}
 * fire a {@code GameEventTurnPhase} whose phase is null. Forge's game-log formatter
 * ({@code GameLogFormatter.visit(GameEventTurnPhase)}) dereferences the phase and throws; Guava's EventBus catches that
 * per subscriber (the others, our session's included, still get the event), and its logging handler then throws again
 * in the event's {@code toString()} (the same null phase), which EventBus logs at SEVERE with the second exception's
 * stack. The only loss is Forge's game-log line for the pregame state. Upstream candidate (docs/upstream-candidates.md 20).
 * <p>
 * The filter drops a record of logger {@code com.google.common.eventbus.EventBus} only when its exception is a
 * NullPointerException thrown from {@code GameEventTurnPhase.toString}; every other EventBus record is logged as before.
 * <p>
 * Once the JIT compiles that {@code toString}, HotSpot throws a preallocated NullPointerException with no stack trace
 * (OmitStackTraceInFastThrow), so the stack cannot tell where it came from (2026-12-05 error sweep: 15,280 unfiltered
 * records from about 16 minutes into a 6-thread imitation conversion on). EventBus logs on the thread that posted the
 * event, so a stackless NullPointerException is also dropped while this thread applies a snapshot
 * ({@link #whileApplyingSnapshot}); one with a stack is still judged by its stack.
 */
public final class ForgeLogNoise {
    static final String EVENT_BUS_LOGGER = "com.google.common.eventbus.EventBus";
    /** Kept referenced: java.util.logging holds loggers weakly, and a collected logger would lose the filter. */
    private static final Logger LOGGER = Logger.getLogger(EVENT_BUS_LOGGER);
    private static volatile boolean installed;
    /** Whether this thread is inside {@link #whileApplyingSnapshot}. */
    private static final ThreadLocal<Boolean> APPLYING = ThreadLocal.withInitial(() -> false);

    private ForgeLogNoise() {
    }

    /** Installs the filter once per JVM (idempotent; an existing filter is kept and asked as well). */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        Filter previous = LOGGER.getFilter();
        LOGGER.setFilter(r -> !nullPhaseTurnEvent(r) && (previous == null || previous.isLoggable(r)));
        installed = true;
    }

    /** Runs {@code apply} (a snapshot's {@code GameState.applyToGame}) with the filter installed and this thread marked. */
    public static void whileApplyingSnapshot(Runnable apply) {
        install();
        boolean outer = APPLYING.get();
        APPLYING.set(true);
        try {
            apply.run();
        } finally {
            APPLYING.set(outer);
        }
    }

    /** Whether the record is EventBus's report of the null-phase turn event's {@code toString()} failure. */
    static boolean nullPhaseTurnEvent(LogRecord r) {
        Throwable t = r.getThrown();
        if (!(t instanceof NullPointerException)) {
            return false;
        }
        if (t.getStackTrace().length == 0) {
            return APPLYING.get(); // the JIT's stackless fast throw, see the class comment
        }
        for (StackTraceElement e : t.getStackTrace()) {
            if (e.getClassName().equals("forge.game.event.GameEventTurnPhase") && e.getMethodName().equals("toString")) {
                return true;
            }
        }
        return false;
    }
}
