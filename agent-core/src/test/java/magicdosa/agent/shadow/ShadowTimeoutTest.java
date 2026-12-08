package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-08: the offline shadow's time limit covered the whole game, so long games on a loaded machine failed as
 * timeouts that moved from game to game between runs. A shadow now counts as hung only when it emits no event for the
 * limit (or runs past a far larger cap).
 */
class ShadowTimeoutTest {

    private static Thread run(Runnable r) {
        Thread t = new Thread(r, "Game-shadow-test");
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Test
    void aSlowGameThatKeepsMovingIsNotAHang() {
        AtomicLong progress = new AtomicLong();
        // runs 4x the stall limit in all, never longer than a fifth of it without progress
        Thread t = run(() -> {
            for (int i = 0; i < 40; i++) {
                sleep(20);
                progress.incrementAndGet();
            }
        });
        assertNull(ShadowGame.awaitProgress(t, progress::get, 200, 60_000));
    }

    @Test
    void aShadowThatStopsMovingIsAHang() {
        AtomicLong progress = new AtomicLong();
        Thread t = run(() -> {
            progress.incrementAndGet();
            sleep(60_000);
        });
        long start = System.nanoTime();
        String why = ShadowGame.awaitProgress(t, progress::get, 200, 60_000);
        assertNotNull(why);
        assertTrue(why.startsWith("no event"), why);
        assertTrue((System.nanoTime() - start) / 1_000_000 < 10_000, "taken as hung soon after the stall limit");
        t.interrupt();
    }

    @Test
    void aShadowThatNeverEndsHitsTheCap() {
        AtomicLong progress = new AtomicLong();
        Thread t = run(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                progress.incrementAndGet();
                sleep(5);
            }
        });
        String why = ShadowGame.awaitProgress(t, progress::get, 200, 600);
        assertNotNull(why);
        assertTrue(why.startsWith("still running"), why);
        t.interrupt();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
