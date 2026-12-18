package magicdosa.adapter.forge;

/**
 * Measurement only ({@code -Dmagicdosa.simCost=true}, branch cost 2026-12-18; first version 12-12): engine-side
 * nanoseconds spent since the last request, per thread: legal-action enumeration, candidate protos, observation builds.
 * Off, it is never read and costs one static boolean test per call.
 */
public final class PhaseTimes {
    public static final boolean ON = Boolean.getBoolean("magicdosa.simCost");
    /** legalActions, candidate protos, observation builds. */
    public static final ThreadLocal<long[]> PENDING = ThreadLocal.withInitial(() -> new long[3]);

    private PhaseTimes() {
    }

    static void add(int kind, long nanos) {
        PENDING.get()[kind] += nanos;
    }
}
