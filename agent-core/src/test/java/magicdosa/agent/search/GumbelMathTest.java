package magicdosa.agent.search;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The completed-Q formulas give the numbers of python/magicdosa/targets.py on the shared fixtures
 * python/tests/data/completed_q_fixtures.json (also checked by python tests/test_targets.py).
 */
class GumbelMathTest {

    private static Path fixtures() {
        return Path.of(System.getProperty("magicdosa.repo", "../.."), "python", "tests", "data", "completed_q_fixtures.json");
    }

    private static double[] doubles(JsonElement e) {
        if (e == null || e.isJsonNull()) {
            return null;
        }
        JsonArray a = e.getAsJsonArray();
        double[] out = new double[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).isJsonNull() ? Double.NaN : a.get(i).getAsDouble();
        }
        return out;
    }

    @Test
    void javaMatchesPythonOnTheSharedFixtures() throws Exception {
        JsonObject root = JsonParser.parseString(Files.readString(fixtures(), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonArray cases = root.getAsJsonArray("cases");
        assertTrue(cases.size() >= 10, "fixture cases: " + cases.size());
        for (JsonElement c : cases) {
            JsonObject o = c.getAsJsonObject();
            double[] nd = doubles(o.get("n"));
            long[] n = new long[nd.length];
            for (int i = 0; i < n.length; i++) {
                n[i] = (long) nd[i];
            }
            double[] q = doubles(o.get("q"));
            double v = o.get("root_value").isJsonNull() ? Double.NaN : o.get("root_value").getAsDouble();
            double[] logits = doubles(o.get("prior_logits"));
            double[] expected = doubles(o.get("target"));
            double[] got = GumbelMath.improvedPolicy(logits, n, q, v, null, o.get("c_visit").getAsDouble(),
                o.get("c_scale").getAsDouble(), o.get("q_normalize").getAsBoolean());
            for (int i = 0; i < expected.length; i++) {
                assertEquals(expected[i], got[i], 1e-6, o.get("name").getAsString());
            }
        }
    }

    @Test
    void closeValuesAreStretchedAndEqualOnesStayZero() {
        double[] stretched = GumbelMath.normalized(new double[] {0.50, 0.51, 0.52}, null);
        assertEquals(0, stretched[0], 1e-6);
        assertEquals(0.5, stretched[1], 1e-6);
        assertEquals(1, stretched[2], 1e-6);
        double[] equal = GumbelMath.normalized(new double[] {0.5, 0.5, 0.5}, null);
        for (double x : equal) {
            assertEquals(0, x, 0, "no division by zero");
        }
    }

    @Test
    void unvisitedCandidatesTakeVMix() {
        // v 0.3, visited Q 0.7 (N 10) and 0.4 (N 2), uniform prior: Q_bar 0.55, v_mix (0.3 + 12 * 0.55) / 13
        double[] qHat = GumbelMath.completedQ(null, new long[] {10, 0, 2}, new double[] {0.7, Double.NaN, 0.4}, 0.3, null);
        assertEquals((0.3 + 12 * 0.55) / 13, qHat[1], 1e-12);
        assertEquals(0.7, qHat[0], 0);
        // no network value: the visit-weighted mean Q stands in for v
        double[] noNet = GumbelMath.completedQ(null, new long[] {5, 0, 1}, new double[] {0.6, Double.NaN, 0.2}, Double.NaN, null);
        double mean = (5 * 0.6 + 0.2) / 6;
        assertEquals((mean + 6 * 0.4) / 7, noNet[1], 1e-12);
    }

    /** Floor 0 is the plain stretch bit for bit: the formula before the floor, on random rows with a mask. */
    @Test
    void floorZeroIsThePlainStretchBitForBit() {
        java.util.SplittableRandom rng = new java.util.SplittableRandom(5);
        for (int row = 0; row < 2000; row++) {
            int k = 1 + rng.nextInt(8);
            double[] q = new double[k];
            boolean[] mask = new boolean[k];
            double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < k; i++) {
                q[i] = row % 3 == 0 ? 0.5 + rng.nextInt(3) * 1e-3 : rng.nextDouble();
                mask[i] = i == 0 || rng.nextInt(4) > 0;
                if (mask[i]) {
                    lo = Math.min(lo, q[i]);
                    hi = Math.max(hi, q[i]);
                }
            }
            double[] got = GumbelMath.normalized(q, mask, 0);
            double[] plain = GumbelMath.normalized(q, mask);
            for (int i = 0; i < k; i++) {
                double before = (q[i] - lo) / (hi - lo + GumbelMath.EPSILON); // the formula before 2026-12-03
                assertEquals(Double.doubleToRawLongBits(before), Double.doubleToRawLongBits(got[i]));
                assertEquals(Double.doubleToRawLongBits(before), Double.doubleToRawLongBits(plain[i]));
            }
        }
    }

    /**
     * The floor keeps nearly equal Q nearly equal (the numbers of python test_targets.py
     * test_q_floor_keeps_nearly_equal_q_nearly_equal), and a spread of the floor or more is the plain stretch.
     */
    @Test
    void theFloorKeepsNearlyEqualQNearlyEqual() {
        long[] n = {12, 12, 12};
        double[] q = {0.990, 0.991, 0.992};
        double[] plain = GumbelMath.improvedPolicy(null, n, q, 0.99, null, 50, 0.1, true, 0);
        double[] floored = GumbelMath.improvedPolicy(null, n, q, 0.99, null, 50, 0.1, true, 0.03);
        assertTrue(plain[2] > 0.9, "the plain stretch: near one-hot");
        for (double p : floored) {
            assertTrue(p > 0.25 && p < 0.45, "near uniform: " + p);
        }
        assertEquals(6.2 * 0.002 / 0.03, Math.log(floored[2] / floored[0]), 1e-6);
        double[] two = GumbelMath.improvedPolicy(null, new long[] {12, 12}, new double[] {0.60, 0.61}, 0.6, null, 50,
            0.1, true, 0.03);
        assertTrue(two[0] > 0.1 && two[0] < 0.2, "a 0.01 difference keeps the other arm above 10 %: " + two[0]);
        double[] wide = {0.2, 0.25, 0.9};
        double[] a = GumbelMath.normalized(wide, null, 0);
        double[] b = GumbelMath.normalized(wide, null, 0.03);
        for (int i = 0; i < wide.length; i++) {
            assertEquals(a[i], b[i], 0, "a spread over the floor is the plain stretch");
        }
    }
}
