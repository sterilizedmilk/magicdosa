package magicdosa.agent.model;

import magicdosa.protocol.v1.DecisionRequest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * An exact cache of a network's answers inside one search (property {@code magicdosa.search.netCache}): the key is the
 * whole input the model reads ({@link NetworkInput}, compared in full), so a hit returns the answer the model gives that
 * input. Simulations that leave the tree through the same arm and play the same policy line ask the same questions
 * again; the cache answers them without inference. One instance per search, never shared between searches, games or
 * threads (its calls come from one search's walk, one at a time).
 * <p>
 * Modes: {@code on} returns the stored answer on a hit; {@code verify} (measurement and proof) runs the network on every
 * call and counts a hit whose fresh answer differs from the stored one by a single bit as a mismatch (non-determinism);
 * {@code off} uses no cache. On by default since 2026-12-06: off, on and verify gave identical searches (visits, values,
 * answers) on 212 replayed roots of run F with 0 verify mismatches (E:/magicdosa-runs/metrics/net-cache-1206/REPORT.md).
 * An evaluator that gives no input ({@link Evaluator#input} null) is passed through.
 */
public final class NetworkCache {
    public enum Mode { OFF, ON, VERIFY }

    public static final Mode MODE = mode(System.getProperty("magicdosa.search.netCache", "on"));

    /**
     * Carry-over between searches (2026-12-12, "다 진행하자", coordinator item 2): a search may start with the previous
     * search's stored answers ({@link #NetworkCache(Evaluator, Mode, NetworkCache)}) while they hold at most this many
     * megabytes of inputs; 0 turns carry-over off (every search starts empty, as before). Exact like the cache itself: the
     * key is the whole input, so a stored answer is the one the same network gives that input in any search.
     * {@code -Dmagicdosa.search.netCacheKeepMb}.
     */
    public static final long KEEP_BYTES = Long.getLong("magicdosa.search.netCacheKeepMb", 64) * 1024 * 1024;

    static Mode mode(String v) {
        return switch (v) {
            case "on", "true" -> Mode.ON;
            case "off", "false", "" -> Mode.OFF;
            case "verify" -> Mode.VERIFY;
            default -> throw new IllegalArgumentException("magicdosa.search.netCache: on, off or verify, not " + v);
        };
    }

    /** JVM totals per "caller type" (measurement): calls, hits, mismatches; entries and bytes over all searches. */
    private static final Map<String, LongAdder[]> TOTALS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final LongAdder SEARCHES = new LongAdder();
    private static final LongAdder ENTRIES = new LongAdder();
    private static final LongAdder BYTES = new LongAdder();
    private static final java.util.concurrent.atomic.AtomicLong MAX_BYTES = new java.util.concurrent.atomic.AtomicLong();
    private static final LongAdder MISMATCHES = new LongAdder();

    private final Evaluator network;
    private final Mode mode;
    private final Map<NetworkInput, Evaluator.Evaluation> answers;
    private long bytes;
    /** Entries this search started with (carried from earlier searches); a hit on one of them is counted as carried. */
    private final java.util.Set<NetworkInput> carried;
    private long carriedHits;
    private static final LongAdder CARRIED_HITS = new LongAdder();
    private static final LongAdder CARRIED_SEARCHES = new LongAdder();
    /** Per "caller type": {calls, hits}, this search only. */
    private final Map<String, long[]> counts = new TreeMap<>();

    public NetworkCache(Evaluator network, Mode mode) {
        this(network, mode, null);
    }

    /**
     * A search's cache that starts with {@code previous}'s stored answers when {@code previous} asked the same network in
     * the same mode and holds at most {@link #KEEP_BYTES} of inputs (else it starts empty). {@code previous} is done: its
     * entries move here and it must not be asked again.
     */
    public NetworkCache(Evaluator network, Mode mode, NetworkCache previous) {
        this.network = network;
        this.mode = mode;
        SEARCHES.increment();
        if (previous != null && mode != Mode.OFF && previous.network == network && previous.mode == mode
                && previous.bytes <= KEEP_BYTES && !previous.answers.isEmpty()) {
            answers = previous.answers;
            bytes = previous.bytes;
            carried = new java.util.HashSet<>(answers.keySet());
            CARRIED_SEARCHES.increment();
        } else {
            answers = new HashMap<>();
            carried = java.util.Set.of();
        }
    }

    /** Whether this search started with earlier searches' answers. */
    public boolean carriedOver() {
        return !carried.isEmpty();
    }

    /** Hits on answers carried from earlier searches (this search). */
    public synchronized long carriedHits() {
        return carriedHits;
    }

    /** The network as {@code caller} asks it: an evaluator that goes through this cache, its calls counted under that name. */
    /** Measurement only ({@code -Dmagicdosa.simCost}): input encoding and inference times go to SimCost. */
    private static final boolean MEASURE = magicdosa.adapter.forge.PhaseTimes.ON;

    public Evaluator view(String caller) {
        if (mode == Mode.OFF) {
            return network;
        }
        return new Evaluator() {
            @Override
            public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
                return answer(caller, request, candidates, chosen);
            }

            @Override
            public boolean hasMatchValue() {
                return network.hasMatchValue();
            }

            @Override
            public void close() {
                // the search does not own the network
            }
        };
    }

    private synchronized Evaluator.Evaluation answer(String caller, DecisionRequest request, List<Integer> candidates,
                                                     List<Integer> chosen) {
        long te = MEASURE ? System.nanoTime() : 0;
        NetworkInput x = network.input(request, candidates, chosen);
        if (MEASURE) {
            magicdosa.agent.search.SimCost.netTime(0, System.nanoTime() - te);
        }
        if (x == null) {
            return network.evaluate(request, candidates, chosen);
        }
        String what = caller + " " + request.getType().name().replace("DECISION_TYPE_", "");
        long[] c = counts.computeIfAbsent(what, k -> new long[2]);
        LongAdder[] t = TOTALS.computeIfAbsent(what, k -> new LongAdder[] {new LongAdder(), new LongAdder(), new LongAdder()});
        c[0]++;
        t[0].increment();
        Evaluator.Evaluation stored = answers.get(x);
        if (stored != null) {
            c[1]++;
            t[1].increment();
            if (carried.contains(x)) {
                carriedHits++;
                CARRIED_HITS.increment();
            }
            if (mode == Mode.VERIFY) {
                Evaluator.Evaluation fresh = network.evaluate(x);
                if (Double.doubleToLongBits(fresh.value()) != Double.doubleToLongBits(stored.value())
                        || !java.util.Arrays.equals(fresh.priors(), stored.priors())) {
                    t[2].increment();
                    MISMATCHES.increment();
                }
                return fresh;
            }
            return copy(stored);
        }
        long ti = MEASURE ? System.nanoTime() : 0;
        Evaluator.Evaluation fresh = network.evaluate(x);
        if (MEASURE) {
            magicdosa.agent.search.SimCost.netTime(1, System.nanoTime() - ti);
        }
        answers.put(x, copy(fresh));
        long b = x.bytes();
        bytes += b;
        ENTRIES.increment();
        BYTES.add(b);
        MAX_BYTES.accumulateAndGet(bytes, Math::max);
        return fresh;
    }

    /** The stored answer's own priors array: no caller can change what the cache holds. */
    private static Evaluator.Evaluation copy(Evaluator.Evaluation e) {
        return new Evaluator.Evaluation(e.priors().clone(), e.value(), e.matchValue());
    }

    /** This search's counts, "caller type" to {calls, hits}. */
    public synchronized Map<String, long[]> counts() {
        return new TreeMap<>(counts);
    }

    /** This search's stored answers and the bytes their inputs hold. */
    public synchronized long entries() {
        return answers.size();
    }

    public synchronized long bytes() {
        return bytes;
    }

    /** The JVM totals (measurement): one line per caller and type, then searches, entries, memory and mismatches. */
    public static String totals() {
        StringBuilder sb = new StringBuilder("net cache (" + MODE.name().toLowerCase() + "):");
        long calls = 0, hits = 0;
        for (Map.Entry<String, LongAdder[]> e : new TreeMap<>(TOTALS).entrySet()) {
            long n = e.getValue()[0].sum(), h = e.getValue()[1].sum();
            calls += n;
            hits += h;
            sb.append(String.format("%n  %-40s calls %8d hits %8d (%5.1f%%) mismatches %d", e.getKey(), n, h,
                n == 0 ? 0 : 100.0 * h / n, e.getValue()[2].sum()));
        }
        long s = SEARCHES.sum();
        sb.append(String.format("%n  all: calls %d hits %d (%.1f%%); searches %d, entries/search %.1f, bytes/search %.0f KB,"
                + " max bytes in one search %.0f KB; mismatches %d", calls, hits, calls == 0 ? 0 : 100.0 * hits / calls, s,
            s == 0 ? 0 : (double) ENTRIES.sum() / s, s == 0 ? 0 : BYTES.sum() / 1024.0 / s, MAX_BYTES.get() / 1024.0,
            MISMATCHES.sum()));
        sb.append(String.format("%n  carried over: searches %d, hits on carried answers %d (%.1f%% of hits)",
            CARRIED_SEARCHES.sum(), CARRIED_HITS.sum(), hits == 0 ? 0 : 100.0 * CARRIED_HITS.sum() / hits));
        return sb.toString();
    }

    /** Non-determinism found by {@link Mode#VERIFY} over the JVM. */
    public static long mismatches() {
        return MISMATCHES.sum();
    }
}
