package magicdosa.runner.forge.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The matches of a HeadToHead run in the order lanes take them from the shared queue (2026-12-16): by expected duration,
 * longest first, so the long matchups start at once on different lanes and short matches fill the lanes that finish
 * early. The costs come from {@code -Dmagicdosa.h2hCosts=<file>} with lines {@code <deck0> <deck1> <minutes>} (a pair
 * counts in either seat order); without the file or a schedule the order is the match number's. A match's seed, seat and
 * ID follow its number, never its place in the queue.
 */
final class MatchQueue {
    private final int[] order;
    private final AtomicInteger next = new AtomicInteger();

    private MatchQueue(int[] order) {
        this.order = order;
    }

    /** The next match number, or -1 when every match has been handed out. Thread-safe. */
    int next() {
        int i = next.getAndIncrement();
        return i < order.length ? order[i] : -1;
    }

    int[] order() {
        return order.clone();
    }

    static MatchQueue of(int first, int matches, Map<Integer, String[]> schedule, String costFile) {
        Map<String, Double> cost = new HashMap<>();
        if (costFile != null && !costFile.isBlank()) {
            try {
                for (String line : Files.readAllLines(Path.of(costFile))) {
                    int hash = line.indexOf('#');   // "# n=87" after a line's numbers is a note
                    String t = (hash < 0 ? line : line.substring(0, hash)).strip();
                    if (t.isEmpty()) {
                        continue;
                    }
                    String[] f = t.split("\\s+");
                    if (f.length != 3) {
                        throw new IllegalArgumentException("h2hCosts " + costFile + ": expected '<deck0> <deck1> <minutes>', got: " + line);
                    }
                    cost.put(key(f[0], f[1]), Double.parseDouble(f[2]));
                }
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("h2hCosts " + costFile + ": " + e.getMessage(), e);
            }
        }
        List<Integer> numbers = new ArrayList<>();
        for (int m = first; m < first + matches; m++) {
            numbers.add(m);
        }
        if (schedule != null && !cost.isEmpty()) {
            double mean = cost.values().stream().mapToDouble(Double::doubleValue).average().orElse(0);
            // stable: equal costs keep the match-number order
            numbers.sort((a, b) -> Double.compare(of(cost, schedule.get(b), mean), of(cost, schedule.get(a), mean)));
        }
        return new MatchQueue(numbers.stream().mapToInt(Integer::intValue).toArray());
    }

    private static double of(Map<String, Double> cost, String[] decks, double mean) {
        return decks == null ? mean : cost.getOrDefault(key(decks[0], decks[1]), mean);
    }

    private static String key(String a, String b) {
        return a.compareTo(b) <= 0 ? a + " " + b : b + " " + a;
    }
}
