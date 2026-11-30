package magicdosa.runner.forge.harness;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Seeds of our runs (leak audit L3, user decision 2026-11-30): seeds may be guessable, but no two games ever share one,
 * across matches, pairings and runs. Before this, AllPairings gave all 16 pairings the same range, so games of different
 * pairings shared their session seed and with it the entity order salt.
 * <p>
 * Scheme. A run has a seed base B. Match m has the session key B + m; game g (1-3) of the match has the session seed
 * key * 31 + g (entity order salt, request seeds), distinct for distinct keys. The deal (Forge's random, log header
 * {@code game_seed}) is B + m, or B + m / 2 with paired seeds, where matches 2k and 2k+1 play the same deal from both
 * seats but keep their own session keys. AllPairings gives pairing k (decks sorted by file name, deck 0 outer) the base
 * B + 1000 k, and its matches stay below 1000. So a run owns the keys B + first .. B + first + matches - 1, and runs with disjoint key ranges
 * share no session seed and no deal.
 * <p>
 * Checks: in one JVM a session key belongs to one match ID ({@link #claim}; a match played again, e.g. after an
 * agent-core restart, keeps its key). Across runs, {@code -Dmagicdosa.seedLedger=<file>} records each run's key range with
 * its identity (match prefix and seed base) and fails a run whose range overlaps a range of another identity; the same
 * identity is the same matches again (a resumed or reproduced run), which is allowed. {@code -Dmagicdosa.seedReuse=true}
 * lets a run reuse seeds on purpose (recorded in the ledger as such).
 */
final class Seeds {
    private Seeds() {
    }

    /** Deal seed of match m (Forge's random, log header game_seed). */
    static long deal(long base, int m, boolean paired) {
        return base + (paired ? m / 2 : m);
    }

    /** Session key of match m: distinct per match, paired seeds or not. */
    static long sessionKey(long base, int m) {
        return base + m;
    }

    /** Seeds per AllPairings pairing: pairing k's block starts at base + k * this; its matches stay below it. */
    static final int PAIRING_STRIDE = 1000;

    /** Seed base of pairing k in AllPairings (fixed stride, so a replay finds it from the pairing alone). */
    static long pairingBase(long base, int k) {
        return base + (long) k * PAIRING_STRIDE;
    }

    /** The scheme as the run summaries record it. */
    static String describe(long base, int first, int matches, boolean paired) {
        long lo = sessionKey(base, first);
        long hi = sessionKey(base, first + matches - 1);
        return "seeds: base " + base + ", session keys " + lo + "-" + hi + " (match m: key base + m, game g: session seed key*31 + g; deal "
            + (paired ? "base + m / 2, paired)" : "base + m)");
    }

    private static final Map<Long, String> CLAIMED = new HashMap<>();

    /** Claims a session key for a match in this JVM; another match with the same key fails the run. */
    static synchronized void claim(long key, String matchId) {
        String had = CLAIMED.putIfAbsent(key, matchId);
        if (had != null && !had.equals(matchId)) {
            throw new IllegalStateException("seed collision: session key " + key + " of match " + matchId
                + " was already used by match " + had + " in this JVM (leak audit L3: no two games share a seed)");
        }
    }

    /**
     * Records a run's key range in the ledger ({@code -Dmagicdosa.seedLedger}, none: no cross-run check) and fails when
     * it overlaps a range of another run. Ledger lines: lo, hi, identity, note (tab separated; '#' comments).
     * Synchronized: the file lock guards other JVMs, but within one JVM a second lock on the file throws
     * OverlappingFileLockException (HeadToHead lanes on threads record their blocks at the same time).
     */
    static synchronized void ledger(long lo, long hi, String identity, String note) throws IOException {
        String file = System.getProperty("magicdosa.seedLedger", "");
        if (file.isBlank() || hi < lo) {
            return;
        }
        boolean reuse = Boolean.getBoolean("magicdosa.seedReuse");
        Path path = Path.of(file);
        Files.createDirectories(path.toAbsolutePath().getParent());
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw"); FileChannel ch = raf.getChannel();
             FileLock lock = ch.lock()) {
            byte[] bytes = new byte[(int) raf.length()];
            raf.readFully(bytes);
            boolean recorded = false;
            for (String line : new String(bytes, StandardCharsets.UTF_8).split("\r?\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t");
                long l = Long.parseLong(f[0].trim());
                long h = Long.parseLong(f[1].trim());
                String id = f.length > 2 ? f[2] : "";
                if (l <= hi && lo <= h) {
                    if (id.equals(identity)) {
                        recorded |= l == lo && h == hi;
                    } else if (!reuse) {
                        throw new IllegalStateException("seed collision: keys " + lo + "-" + hi + " of " + identity
                            + " overlap " + l + "-" + h + " of " + id + " in " + file
                            + " (leak audit L3: pick a fresh seed range, or -Dmagicdosa.seedReuse=true on purpose)");
                    }
                }
            }
            if (!recorded) {
                raf.seek(raf.length());
                raf.write((lo + "\t" + hi + "\t" + identity + "\t" + (reuse ? "REUSE " : "") + note + "\t"
                    + java.time.LocalDateTime.now().withNano(0) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
    }
}
