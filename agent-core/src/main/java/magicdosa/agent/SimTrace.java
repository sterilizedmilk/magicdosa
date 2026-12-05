package magicdosa.agent;

/**
 * Measurement only (search-noise study 2026-12-05, {@code -Dmagicdosa.search.simTrace=true}): a per-simulation trace of
 * the search, printed one block per simulation: the deal, every request the copy asked and who answered it, every network
 * evaluation with a digest of the encoded inputs, the leaf and the value backed up. One search at a time (a replay);
 * never read by a decision.
 */
public final class SimTrace {
    public static final boolean ON = Boolean.getBoolean("magicdosa.search.simTrace");
    private static final StringBuilder BUF = new StringBuilder();

    private SimTrace() {
    }

    public static synchronized void begin(String head) {
        if (BUF.length() > 0) {
            System.out.print(BUF.append("  (not backed up)\n"));
            BUF.setLength(0);
        }
        BUF.append("sim ").append(head).append('\n');
    }

    public static synchronized void add(String line) {
        BUF.append("  ").append(line).append('\n');
    }

    public static synchronized void end(String tail) {
        BUF.append("  ").append(tail).append('\n');
        System.out.print(BUF);
        BUF.setLength(0);
    }

    /** A digest of int / float arrays (the encoded network inputs). */
    public static String digest(Object... arrays) {
        long h = 1125899906842597L;
        for (Object a : arrays) {
            int x = a instanceof int[] i ? java.util.Arrays.hashCode(i)
                : a instanceof float[] f ? java.util.Arrays.hashCode(f)
                : a instanceof long[] l ? java.util.Arrays.hashCode(l) : java.util.Objects.hashCode(a);
            h = 31 * h + x;
        }
        return Long.toHexString(h);
    }
}
