package magicdosa.runner.forge.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Leak audit L3: no two games of a run, of its pairings or of two runs share a session seed. */
class SeedsTest {
    @Test
    void everyGameOfEveryPairingHasItsOwnSessionSeed() {
        Set<Long> seen = new HashSet<>();
        for (boolean paired : new boolean[] {false, true}) {
            seen.clear();
            for (int k = 0; k < 16; k++) {
                long base = Seeds.pairingBase(1000, k);
                for (int m = 0; m < 800; m++) {
                    for (int g = 1; g <= 3; g++) {
                        assertTrue(seen.add(Seeds.sessionKey(base, m) * 31 + g), "pairing " + k + " match " + m + " game " + g);
                    }
                }
            }
        }
    }

    @Test
    void pairedMatchesShareTheDealButNotTheSessionKey() {
        assertEquals(Seeds.deal(5000, 6, true), Seeds.deal(5000, 7, true));
        assertTrue(Seeds.sessionKey(5000, 6) != Seeds.sessionKey(5000, 7));
        assertEquals(5007, Seeds.deal(5000, 7, false)); // unpaired runs: the deal is the session key, as before
        assertEquals(5007, Seeds.sessionKey(5000, 7));
    }

    @Test
    void aKeyBelongsToOneMatchInAJvm() {
        Seeds.claim(-77_000_001L, "t-m1");
        Seeds.claim(-77_000_001L, "t-m1"); // the same match again (agent-core restart)
        assertThrows(IllegalStateException.class, () -> Seeds.claim(-77_000_001L, "other-m1"));
    }

    @Test
    void lanesOnThreadsRecordTheirBlocksAtOnce(@TempDir Path dir) throws Exception {
        Path ledger = dir.resolve("seed-ledger.tsv");
        System.setProperty("magicdosa.seedLedger", ledger.toString());
        try {
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
            java.util.List<java.util.concurrent.Future<?>> lanes = new java.util.ArrayList<>();
            for (int lane = 0; lane < 8; lane++) {
                long lo = 70_000 + lane * 10L;
                lanes.add(pool.submit(() -> {
                    Seeds.ledger(lo, lo + 9, "tr-@70000", "lane");
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> f : lanes) {
                f.get(); // a lock taken twice in one JVM would throw OverlappingFileLockException here
            }
            pool.shutdown();
            assertEquals(8, Files.readAllLines(ledger).size());
        } finally {
            System.clearProperty("magicdosa.seedLedger");
        }
    }

    @Test
    void theLedgerRefusesOverlappingRangesOfAnotherRun(@TempDir Path dir) throws Exception {
        Path ledger = dir.resolve("seed-ledger.tsv");
        Files.writeString(ledger, "# history\n60000\t60439\thistory:gate1-gumbel-vs-greedy\treserved\n");
        System.setProperty("magicdosa.seedLedger", ledger.toString());
        try {
            Seeds.ledger(70_000, 70_039, "g-@70000", "a");
            Seeds.ledger(70_040, 70_079, "g-@70000", "next chunk of the same run");
            Seeds.ledger(70_000, 70_039, "g-@70000", "reproduced"); // same run again: allowed, not recorded twice
            assertThrows(IllegalStateException.class, () -> Seeds.ledger(70_030, 70_031, "h-@70030", "b"));
            assertThrows(IllegalStateException.class, () -> Seeds.ledger(60_400, 60_500, "i-@60400", "c"));
            assertEquals(4, Files.readAllLines(ledger).size());
        } finally {
            System.clearProperty("magicdosa.seedLedger");
        }
    }
}
