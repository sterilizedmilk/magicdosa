package magicdosa.agent.search;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/**
 * Measurement only (2026-11-29 directive item 3, the horizon lifted), never read by a decision: over the JVM, how deep
 * the simulations that reached the root went (tree decisions, the root's steps included, and turns from the root to
 * where the simulation ended), and the heap after each search (used, and the live set after the last collection).
 * {@link #line} goes into agent-core's summary line next to the timing line.
 */
public final class SearchDepth {
    private static final LongAdder SIMULATIONS = new LongAdder();
    private static final LongAdder DECISIONS = new LongAdder();
    private static final LongAccumulator DECISIONS_MAX = new LongAccumulator(Math::max, 0);
    private static final LongAdder TURNS = new LongAdder();
    private static final LongAccumulator TURNS_MAX = new LongAccumulator(Math::max, 0);
    private static final LongAdder PAST_TURN = new LongAdder();
    private static final LongAccumulator HEAP_MAX = new LongAccumulator(Math::max, 0);
    private static final LongAccumulator LIVE_MAX = new LongAccumulator(Math::max, 0);

    private SearchDepth() {
    }

    /** One simulation that reached the root: its tree decisions and the turns from the root to its end. */
    static void add(int decisions, int turns) {
        SIMULATIONS.increment();
        DECISIONS.add(decisions);
        DECISIONS_MAX.accumulate(decisions);
        TURNS.add(Math.max(0, turns));
        TURNS_MAX.accumulate(turns);
        if (turns > 0) {
            PAST_TURN.increment();
        }
    }

    /** After a search: the heap in use, and the heap pools' usage after their last collection (the live set). */
    public static void sampleHeap() {
        HEAP_MAX.accumulate(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        long live = 0;
        for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage u = p.getType() == MemoryType.HEAP ? p.getCollectionUsage() : null;
            if (u != null) {
                live += u.getUsed();
            }
        }
        LIVE_MAX.accumulate(live);
    }

    /** "depth sims=N decisions mean/max turns mean/max pastTurn% heapMaxMb liveMaxMb", or "" before any simulation. */
    public static String line() {
        long n = SIMULATIONS.sum();
        if (n == 0) {
            return "";
        }
        return String.format(java.util.Locale.ROOT,
            "depth sims=%d decisions=%.2f/%d turns=%.3f/%d pastTurn=%.1f%% heapMaxMb=%d liveMaxMb=%d", n,
            DECISIONS.sum() / (double) n, DECISIONS_MAX.get(), TURNS.sum() / (double) n, TURNS_MAX.get(),
            100.0 * PAST_TURN.sum() / n, HEAP_MAX.get() >> 20, LIVE_MAX.get() >> 20);
    }
}
