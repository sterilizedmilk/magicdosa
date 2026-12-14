package magicdosa.agent.search;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A heartbeat for the shadow's hang safeguard ({@code LiveShadow}): each simulation a search finishes on a thread adds
 * one to the counter set for that thread. The safeguard watches it and fires only when the search stopped moving, not
 * when a long search is still working (fourdeck-q005-1213 fqyawgmoth-16-g2 turn 28: a 132-simulation search on a
 * Yawgmoth board, about one minute alone, ran past the 10-minute safeguard with four games in one agent-core and lost
 * the decision's search). Nothing reads it to decide anything: it only tells the safeguard the thread is alive.
 */
public final class SearchProgress {
    private static final ThreadLocal<AtomicLong> COUNTER = new ThreadLocal<>();

    private SearchProgress() {
    }

    /** The counter this thread's searches report to (null: none). */
    public static void set(AtomicLong counter) {
        if (counter == null) {
            COUNTER.remove();
        } else {
            COUNTER.set(counter);
        }
    }

    /** Tests only: each simulation on this thread takes at least this long (0: off). */
    private static final ThreadLocal<long[]> TEST_SLOW_MS = ThreadLocal.withInitial(() -> new long[1]);

    /** Tests only: makes this thread's simulations slow ({@code ms} 0 turns it off). */
    public static void slowForTests(long ms) {
        TEST_SLOW_MS.get()[0] = ms;
    }

    /** One simulation finished on this thread. */
    static void beat() {
        long slow = TEST_SLOW_MS.get()[0];
        if (slow > 0) {
            try {
                Thread.sleep(slow);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        AtomicLong c = COUNTER.get();
        if (c != null) {
            c.incrementAndGet();
        }
    }
}
