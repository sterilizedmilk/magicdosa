package magicdosa.agent.model;

import java.util.Arrays;

/**
 * Everything {@link OnnxEvaluator} feeds the model for one step: the encoded request's arrays, the step's candidate
 * arrays and flags, and the decision type. Two inputs are equal exactly when every array is equal element by element
 * (floats by their bits), so equal inputs give the model the same tensors. The hash is computed once; a hash match is
 * always confirmed by {@link #equals}.
 */
public final class NetworkInput {
    final float[] global;
    final int[] tokenKind, tokenCard, tokenKey;
    final float[] tokenFeat;
    final int[] attrToken, attrString;
    final float[] attrValue;
    final int[] relSrc, relDst, relKind, deckCard, deckCount, deckGroup;
    /** Encoder 12 item 3 (placement B): Encoder.DECK per deck token. */
    final float[] deckFeat;
    final int decisionType;
    final int candidates;
    final int[] candKind, candRef0, candRef1, candCard, candKey, candString;
    final float[] candFeat;
    private final int hash;

    NetworkInput(float[] global, int[] tokenKind, int[] tokenCard, int[] tokenKey, float[] tokenFeat, int[] attrToken,
                 int[] attrString, float[] attrValue, int[] relSrc, int[] relDst, int[] relKind, int[] deckCard,
                 int[] deckCount, int[] deckGroup, float[] deckFeat, int decisionType, int candidates, int[] candKind, int[] candRef0,
                 int[] candRef1, int[] candCard, int[] candKey, int[] candString, float[] candFeat) {
        this.global = global;
        this.tokenKind = tokenKind;
        this.tokenCard = tokenCard;
        this.tokenKey = tokenKey;
        this.tokenFeat = tokenFeat;
        this.attrToken = attrToken;
        this.attrString = attrString;
        this.attrValue = attrValue;
        this.relSrc = relSrc;
        this.relDst = relDst;
        this.relKind = relKind;
        this.deckCard = deckCard;
        this.deckCount = deckCount;
        this.deckGroup = deckGroup;
        this.deckFeat = deckFeat;
        this.decisionType = decisionType;
        this.candidates = candidates;
        this.candKind = candKind;
        this.candRef0 = candRef0;
        this.candRef1 = candRef1;
        this.candCard = candCard;
        this.candKey = candKey;
        this.candString = candString;
        this.candFeat = candFeat;
        int h = 31 * decisionType + candidates;
        h = 31 * h + Arrays.hashCode(global);
        for (int[] a : ints()) {
            h = 31 * h + Arrays.hashCode(a);
        }
        h = 31 * h + Arrays.hashCode(tokenFeat);
        h = 31 * h + Arrays.hashCode(attrValue);
        h = 31 * h + Arrays.hashCode(candFeat);
        h = 31 * h + Arrays.hashCode(deckFeat);
        hash = h;
    }

    private int[][] ints() {
        return new int[][] {tokenKind, tokenCard, tokenKey, attrToken, attrString, relSrc, relDst, relKind, deckCard,
            deckCount, deckGroup, candKind, candRef0, candRef1, candCard, candKey, candString};
    }

    /** The bytes the arrays hold (measurement: a cache's memory). */
    public long bytes() {
        long n = 4L * (global.length + tokenFeat.length + attrValue.length + candFeat.length + deckFeat.length);
        for (int[] a : ints()) {
            n += 4L * a.length;
        }
        return n;
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof NetworkInput x) || x.hash != hash || x.decisionType != decisionType || x.candidates != candidates) {
            return false;
        }
        // Arrays.equals on float[] compares bits (floatToIntBits): exact, NaN equal to NaN
        if (!Arrays.equals(global, x.global) || !Arrays.equals(tokenFeat, x.tokenFeat)
                || !Arrays.equals(attrValue, x.attrValue) || !Arrays.equals(candFeat, x.candFeat)
                || !Arrays.equals(deckFeat, x.deckFeat)) {
            return false;
        }
        int[][] a = ints(), b = x.ints();
        for (int i = 0; i < a.length; i++) {
            if (!Arrays.equals(a[i], b[i])) {
                return false;
            }
        }
        return true;
    }
}
