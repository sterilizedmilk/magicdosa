package magicdosa.runner.forge.harness;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MatchQueueTest {
    @Test
    void aScheduleLineMayCarryTheForcedMulligansOfBothSeats(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("schedule.txt");
        Files.writeString(f, "0 A.dck B.dck\n1 A.dck B.dck 0 3\n");
        Map<Integer, String[]> s = HeadToHead.schedule(f.toString(), 0, 2);
        assertArrayEquals(new String[] {"A.dck", "B.dck"}, s.get(0));
        assertArrayEquals(new String[] {"A.dck", "B.dck", "0", "3"}, s.get(1));
        Files.writeString(f, "0 A.dck B.dck 0 5\n");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> HeadToHead.schedule(f.toString(), 0, 1));
        Files.writeString(f, "0 A.dck B.dck 2\n");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> HeadToHead.schedule(f.toString(), 0, 1));
    }

    @Test
    void withoutCostsTheOrderIsTheMatchNumbers() {
        assertArrayEquals(new int[] {5, 6, 7, 8}, MatchQueue.of(5, 4, null, null).order());
    }

    @Test
    void longestMatchupsComeFirstAndEqualCostsKeepTheirNumbers(@TempDir Path dir) throws Exception {
        Path costs = dir.resolve("costs.txt");
        Files.writeString(costs, "# deck0 deck1 minutes\nA.dck A.dck 37.0  # n=87\nA.dck B.dck 12\nB.dck B.dck 5 # n=2\n");
        Map<Integer, String[]> schedule = Map.of(0, new String[] {"B.dck", "B.dck"}, 1, new String[] {"B.dck", "A.dck"},
            2, new String[] {"A.dck", "A.dck"}, 3, new String[] {"B.dck", "B.dck"}, 4, new String[] {"A.dck", "B.dck"});
        // 2 (37), then 1 and 4 (12, either seat order, number order), then 0 and 3 (5)
        assertArrayEquals(new int[] {2, 1, 4, 0, 3}, MatchQueue.of(0, 5, schedule, costs.toString()).order());
    }

    @Test
    void everyMatchIsHandedOutOnceAcrossThreads() throws Exception {
        MatchQueue q = MatchQueue.of(100, 200, null, null);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<List<Integer>>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            Callable<List<Integer>> c = () -> {
                List<Integer> got = new ArrayList<>();
                for (int m = q.next(); m >= 0; m = q.next()) {
                    got.add(m);
                }
                return got;
            };
            fs.add(pool.submit(c));
        }
        Set<Integer> all = new HashSet<>();
        int total = 0;
        for (Future<List<Integer>> f : fs) {
            total += f.get().size();
            all.addAll(f.get());
        }
        pool.shutdown();
        assertEquals(200, total);
        assertEquals(200, all.size());
        assertEquals(-1, q.next());
    }
}
