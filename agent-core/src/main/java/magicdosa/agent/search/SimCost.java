package magicdosa.agent.search;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Measurement only ({@code -Dmagicdosa.simCost=true}, branch cost 2026-12-18): where a simulation's time goes. Every
 * copy request is put in a bucket "label | phase | decision type" (phase: before the root, root, tree root seat, tree
 * other seat, playout, the valued request, after the last request), with the engine time before it (Forge stepping
 * the copy since the last answer) split into legal actions, candidate protos and observation builds
 * ({@link magicdosa.adapter.forge.PhaseTimes}), and the answer time split into network input encoding and inference.
 * The copy and the deal are timed per simulation. The tree decisions are counted by kind: forced (one action),
 * symmetric (every action with the same content name), partly symmetric, a real choice. Off, nothing is recorded and no
 * search reads any of it.
 */
public final class SimCost {
    public static final boolean ON = magicdosa.adapter.forge.PhaseTimes.ON;
    /** Set by a measurement driver before a search: the variant's name, prefixed to every bucket. */
    public static volatile String label = "";

    /** encode, infer, node key, derived features (CombatFeatures.attach), this measurement's own classification nanos since the last request, per thread. */
    static final ThreadLocal<long[]> NET = ThreadLocal.withInitial(() -> new long[5]);

    /** bucket -> {requests, engine ns, legalActions ns, candidates ns, observation ns, answer ns, encode ns, infer ns, node key ns, features ns}. */
    private static final Map<String, long[]> BUCKETS = new ConcurrentHashMap<>();
    /** label -> {simulations, copy ns, deal ns, whole simulation ns, setup ns}. */
    private static final Map<String, long[]> SIMS = new ConcurrentHashMap<>();
    /** label | where | kind -> count; kind: forced / symmetric / partly / choice. */
    private static final Map<String, long[]> KINDS = new ConcurrentHashMap<>();

    private SimCost() {
    }

    public static void netTime(int kind, long nanos) {
        NET.get()[kind] += nanos;
    }

    static void sim(long copyNs, long dealNs) {
        long[] s = SIMS.computeIfAbsent(label, k -> new long[5]);
        synchronized (s) {
            s[0]++;
            s[1] += copyNs;
            s[2] += dealNs;
        }
    }

    static void simEnd(long wholeNs, long setupNs) {
        long[] s = SIMS.computeIfAbsent(label, k -> new long[5]);
        synchronized (s) {
            s[3] += wholeNs;
            s[4] += setupNs;
        }
    }

    static void request(String phase, String type, long engineNs, long answerNs) {
        long[] p = magicdosa.adapter.forge.PhaseTimes.PENDING.get();
        long[] n = NET.get();
        long[] b = BUCKETS.computeIfAbsent(label + " | " + phase + " | " + type, k -> new long[11]);
        synchronized (b) {
            b[0]++;
            b[1] += engineNs;
            b[2] += p[0];
            b[3] += p[1];
            b[4] += p[2];
            b[5] += answerNs;
            b[6] += n[0];
            b[7] += n[1];
            b[8] += n[2];
            b[9] += n[3];
            b[10] += n[4];
        }
        p[0] = p[1] = p[2] = 0;
        n[0] = n[1] = n[2] = n[3] = n[4] = 0;
    }

    static void resetPending() {
        long[] p = magicdosa.adapter.forge.PhaseTimes.PENDING.get();
        p[0] = p[1] = p[2] = 0;
        long[] n = NET.get();
        n[0] = n[1] = n[2] = n[3] = n[4] = 0;
    }

    static void kind(String where, String type, String kind) {
        long[] k = KINDS.computeIfAbsent(label + " | " + where + " | " + type + " | " + kind, z -> new long[1]);
        synchronized (k) {
            k[0]++;
        }
    }

    public static void reset() {
        BUCKETS.clear();
        SIMS.clear();
        KINDS.clear();
    }

    /** Tab-separated lines: "@simcost sims", "@simcost req", "@simcost kind". */
    public static String lines() {
        StringBuilder b = new StringBuilder();
        new TreeMap<>(SIMS).forEach((k, s) -> b.append(String.format("@simcost\tsims\t%s\t%d\t%.1f\t%.1f\t%.1f\t%.1f%n", k, s[0],
            s[1] / 1e6, s[2] / 1e6, s[3] / 1e6, s[4] / 1e6)));
        new TreeMap<>(BUCKETS).forEach((k, s) -> b.append(String.format("@simcost\treq\t%s\t%d\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f%n",
            k.replace(" | ", "\t"), s[0], s[1] / 1e6, s[2] / 1e6, s[3] / 1e6, s[4] / 1e6, s[5] / 1e6, s[6] / 1e6, s[7] / 1e6, s[8] / 1e6,
            s[9] / 1e6, s[10] / 1e6)));
        new TreeMap<>(KINDS).forEach((k, s) -> b.append(String.format("@simcost\tkind\t%s\t%d%n", k.replace(" | ", "\t"), s[0])));
        return b.toString();
    }
}
