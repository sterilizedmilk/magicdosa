package magicdosa.agent.shadow;

import forge.game.Game;

/**
 * Copy time on real search states (measurement only, 2026-12-13): runs {@link SearchReplay} and copies every new game
 * the searches copy from {@code -DcopyTime.reps=N} more times (default 5, stack and sideboards as the search does),
 * timing each copy. Compare two builds on the same logs and settings: the searches are the same, so the sources are.
 * Arguments are {@link SearchReplay}'s.
 */
public final class CopyTimeCheck {
    private static final int REPS = Integer.getInteger("copyTime.reps", 5);
    private static Game lastSource;
    private static int sources;
    private static long copies;
    private static long nanos;
    private static long first;

    public static void main(String[] args) throws Exception {
        CopyCost.sourceHook = CopyTimeCheck::onCopy;
        Runtime.getRuntime().addShutdownHook(new Thread(CopyTimeCheck::report));
        SearchReplay.main(args);
    }

    private static synchronized void report() {
        System.out.printf("copy time check: sources %d, copies %d, total %.3f s, mean %.1f us per copy (first copy of each"
            + " source %.1f us)%n", sources, copies, nanos / 1e9, copies == 0 ? 0 : nanos / 1e3 / copies,
            sources == 0 ? 0 : first / 1e3 / sources);
    }

    private static synchronized void onCopy(Game source) {
        boolean[] muted = CopyCost.MUTED.get();
        if (muted[0] || source == lastSource) {
            return;
        }
        lastSource = source;
        sources++;
        muted[0] = true;
        try {
            for (int i = 0; i < REPS; i++) {
                long t0 = System.nanoTime();
                new GameCopier(source).withStack(true).withSideboards(true).makeCopy();
                long dt = System.nanoTime() - t0;
                nanos += dt;
                copies++;
                if (i == 0) {
                    first += dt;
                }
            }
        } finally {
            muted[0] = false;
        }
    }
}
