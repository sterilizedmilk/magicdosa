package magicdosa.adapter.forge;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Leak re-audit L1: a decision request's seed must not give back the session seed (and from it the match seed, Forge's
 * shuffles and the entity order salt). Before the fix the seeds were the session seed's SplittableRandom stream, whose
 * first output inverts exactly; they are now a keyed hash of the session seed and the decision number.
 */
class RequestSeedTest {
    private static final long GOLDEN_GAMMA = 0x9e3779b97f4a7c15L;

    @Test
    void theOldStreamInvertedToTheSessionSeed() {
        for (long seed : new long[] {84_000L * 31 + 1, 1001L, -7L}) {
            assertEquals(seed, invertFirst(new SplittableRandom(seed).nextLong()), "the inversion this test uses works");
        }
    }

    @Test
    void requestSeedsDoNotInvertToTheSessionSeed() {
        Set<Long> seen = new HashSet<>();
        for (long seed : new long[] {84_000L * 31 + 1, 1001L, -7L}) {
            for (long d = 1; d <= 50; d++) {
                long r = ForgeGameSession.requestSeed(seed, d);
                assertEquals(r, ForgeGameSession.requestSeed(seed, d), "the same seed and decision give the same seed");
                assertNotEquals(seed, invertFirst(r));
                assertNotEquals(seed, unmix64(r), "not a bijection of the session seed");
                seen.add(r);
            }
            assertNotEquals(ForgeGameSession.entityOrderSalt(seed), ForgeGameSession.requestSeed(seed, 0));
        }
        assertEquals(150, seen.size(), "each request gets its own seed");
    }

    /** The session seed of a SplittableRandom whose first nextLong() is {@code out}. */
    private static long invertFirst(long out) {
        return unmix64(out) - GOLDEN_GAMMA;
    }

    /** Inverse of SplittableRandom's mix64 (Stafford variant 13). */
    private static long unmix64(long z) {
        z = unxorshift(z, 31);
        z *= inverse(0x94d049bb133111ebL);
        z = unxorshift(z, 27);
        z *= inverse(0xbf58476d1ce4e5b9L);
        return unxorshift(z, 30);
    }

    private static long unxorshift(long x, int s) {
        long y = x;
        for (int i = 0; i < 64 / s + 1; i++) {
            y = x ^ (y >>> s);
        }
        return y;
    }

    /** Multiplicative inverse of an odd number mod 2^64 (Newton). */
    private static long inverse(long a) {
        long x = a;
        for (int i = 0; i < 6; i++) {
            x *= 2 - a * x;
        }
        return x;
    }
}
