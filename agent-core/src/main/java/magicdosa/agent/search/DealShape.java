package magicdosa.agent.search;

import magicdosa.protocol.v1.DealValues;

/**
 * The spread of per-deal simulation values (2026-12-14 user decision "측정에는 넣자", docs/value-shape.md): count, mean,
 * population variance (Welford), the shares below and above 0.5, and the share within {@link #EXTREME} of 0 or 1 (the
 * bimodality measure). Recording only: no search decision reads it.
 */
public final class DealShape {
    /** A value at most this far from 0 or 1 counts as decided ({@code extreme}). */
    public static final double EXTREME = 0.15;

    private long count;
    private long below;
    private long above;
    private long extreme;
    private double mean;
    private double m2;

    public void add(double v) {
        count++;
        double d = v - mean;
        mean += d / count;
        m2 += d * (v - mean);
        if (v < 0.5) {
            below++;
        } else if (v > 0.5) {
            above++;
        }
        if (v <= EXTREME || v >= 1 - EXTREME) {
            extreme++;
        }
    }

    public long count() {
        return count;
    }

    public DealValues proto() {
        if (count == 0) {
            return DealValues.getDefaultInstance();
        }
        double n = count;
        return DealValues.newBuilder().setCount((int) Math.min(Integer.MAX_VALUE, count)).setMean((float) mean)
            .setVariance((float) Math.max(0, m2 / n)).setBelowHalf((float) (below / n))
            .setAboveHalf((float) (above / n)).setExtreme((float) (extreme / n)).build();
    }
}
