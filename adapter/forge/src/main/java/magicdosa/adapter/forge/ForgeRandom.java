package magicdosa.adapter.forge;

import forge.util.MyRandom;

import java.util.Random;

/**
 * Seeds Forge's global random per match thread (CLAUDE.md 재현: "스레드별 난수는 InheritableThreadLocal").
 *
 * Forge's {@link MyRandom} keeps one Random per thread (inheritable; it was one static Random for the whole JVM before
 * Forge 2.0.17). This points it at a Random that draws from the calling thread's own seeded stream; inheritable because
 * Forge AI evaluates on threads it spawns per decision. Because MyRandom's source is per thread too, every seeded thread
 * sets it ({@link #seed}): a thread that was created before {@link #install} ran, or by a thread that never installed
 * (pool threads of a run with several games on threads, gRPC threads that start shadow games) would otherwise keep
 * Forge's own unseeded SecureRandom and play a different game for the same seed.
 */
public final class ForgeRandom {
    private static final InheritableThreadLocal<Random> CURRENT = new InheritableThreadLocal<>() {
        @Override
        protected Random initialValue() {
            return new Random();
        }
    };

    private static final class PerThread extends Random {
        PerThread() {
            super(0);
        }

        @Override
        protected int next(int bits) {
            return CURRENT.get().nextInt() >>> (32 - bits);
        }

        @Override
        public int nextInt() {
            return CURRENT.get().nextInt();
        }

        @Override
        public void setSeed(long seed) {
            // seeds are set per thread through seed()
        }
    }

    private static final PerThread SOURCE = new PerThread();

    private ForgeRandom() {}

    /** Points Forge's random for the calling thread (and the threads it spawns from now on) at the per-thread streams. */
    public static void install() {
        MyRandom.setRandom(SOURCE);
    }

    /** Seeds the calling thread's stream (and the threads it spawns from now on), and points Forge's random at it. */
    public static void seed(long seed) {
        CURRENT.set(new Random(seed));
        install();
    }

    /** The calling thread's stream, to put back with {@link #restore} (a search seeds its simulations on the shadow thread). */
    public static Random current() {
        return CURRENT.get();
    }

    /** Puts back a stream {@link #current} returned. */
    public static void restore(Random r) {
        CURRENT.set(r);
    }
}
