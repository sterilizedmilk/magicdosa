package magicdosa.agent.shadow;

import forge.game.Game;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Measurement only (copy-cost study, 2026-12-01): where {@link GameCopier}'s time and allocation go, by part of the copy
 * and by zone. Off unless {@code -Dmagicdosa.copyCost=true}; when off, {@link #t()} and {@link #b()} return 0 and
 * {@link #add} does nothing. Nothing here is read by a decision. Parts nest (a zone's part contains its cards' part);
 * the report lists them as measured.
 */
public final class CopyCost {
    public static final boolean ON = Boolean.getBoolean("magicdosa.copyCost");
    private static final com.sun.management.ThreadMXBean THREADS =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    private static final Map<String, LongAdder> NANOS = new ConcurrentHashMap<>();
    private static final Map<String, LongAdder> BYTES = new ConcurrentHashMap<>();
    private static final Map<String, LongAdder> COUNTS = new ConcurrentHashMap<>();
    private static final Map<String, LongAdder> CARDS = new ConcurrentHashMap<>();

    /** Sees the game each copy is made from, before the copy starts (the study's side measurements). */
    public static volatile Consumer<Game> sourceHook;

    /** Side measurements run on this thread while set: their copies are not counted in the parts. */
    public static final ThreadLocal<boolean[]> MUTED = ThreadLocal.withInitial(() -> new boolean[1]);

    private CopyCost() {}

    /** A start time, or 0 when off. */
    public static long t() {
        return ON ? System.nanoTime() : 0;
    }

    /** This thread's allocated bytes so far, or 0 when off. */
    public static long b() {
        return ON ? THREADS.getCurrentThreadAllocatedBytes() : 0;
    }

    /** Adds the time and allocation since {@code t0} / {@code b0} to {@code part}. */
    public static void add(String part, long t0, long b0) {
        if (ON && t0 != 0 && !MUTED.get()[0]) {
            long dt = System.nanoTime() - t0;
            long db = THREADS.getCurrentThreadAllocatedBytes() - b0;
            NANOS.computeIfAbsent(part, k -> new LongAdder()).add(dt);
            BYTES.computeIfAbsent(part, k -> new LongAdder()).add(db);
            COUNTS.computeIfAbsent(part, k -> new LongAdder()).increment();
        }
    }

    /** Counts {@code n} cards copied for {@code part}. */
    public static void cards(String part, int n) {
        if (ON && !MUTED.get()[0]) {
            CARDS.computeIfAbsent(part, k -> new LongAdder()).add(n);
        }
    }

    /** Adds a value measured elsewhere (a side measurement). */
    public static void addValue(String part, long nanos, long bytes) {
        if (ON) {
            NANOS.computeIfAbsent(part, k -> new LongAdder()).add(nanos);
            BYTES.computeIfAbsent(part, k -> new LongAdder()).add(bytes);
            COUNTS.computeIfAbsent(part, k -> new LongAdder()).increment();
        }
    }

    public static long count(String part) {
        LongAdder a = COUNTS.get(part);
        return a == null ? 0 : a.sum();
    }

    /** Clears everything measured so far (after a warm-up). */
    public static void reset() {
        NANOS.clear();
        BYTES.clear();
        COUNTS.clear();
        CARDS.clear();
    }

    /** One line per part: count, ms per count, KB per count, share of the copy, cards per copy. */
    public static String report() {
        StringBuilder sb = new StringBuilder("copy cost (part: n, ms/each, KB/each, ms per copy, % of copy, cards/copy)\n");
        long copies = count("copy.total");
        LongAdder totalNs = NANOS.get("copy.total");
        double total = totalNs == null ? 0 : totalNs.sum();
        for (Map.Entry<String, LongAdder> e : new TreeMap<>(NANOS).entrySet()) {
            String k = e.getKey();
            long n = COUNTS.get(k).sum();
            double ns = e.getValue().sum();
            double bytes = BYTES.get(k).sum();
            LongAdder cards = CARDS.get(k);
            sb.append(String.format("  %-34s n=%8d  %8.3f ms  %9.1f KB  %8.3f ms/copy  %5.1f%%%s%n", k, n, ns / n / 1e6,
                bytes / n / 1024, copies == 0 ? 0 : ns / copies / 1e6, total == 0 ? 0 : 100 * ns / total,
                cards == null || copies == 0 ? "" : String.format("  %.1f cards/copy", cards.sum() / (double) copies)));
        }
        return sb.toString();
    }
}
