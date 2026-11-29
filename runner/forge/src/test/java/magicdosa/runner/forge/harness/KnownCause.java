package magicdosa.runner.forge.harness;

import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogRecord;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Tells the reproducibility checks whether two protocol logs of the same seed differ for a known reason, so that a known
 * cause is reported on its own line and only differences of unknown cause fail the check (user decision 2026-11-30).
 *
 * <p>Known cause, upstream candidate 23 ({@code docs/upstream-candidates.md}): Forge AI adds the attackers that must attack
 * on a thread pool, so they enter combat in the order the threads finish. The two logs then first differ inside one attack
 * declaration: the attackers' tap events and the {@code declare_attackers} event name the same attacks in a different
 * order. Only the first difference counts. What follows it may differ in any way, since the games went apart there.
 * Heuristic attackers are added in a fixed order, so the same set in another order has no other source.
 */
public final class KnownCause {
    /** The label the checks print for this cause. */
    public static final String CANDIDATE_23 = "candidate 23";

    private KnownCause() {}

    /**
     * The known cause of the first difference between two logs of the same game, or null when there is none (identical
     * logs included).
     */
    public static String of(List<LogRecord> a, List<LogRecord> b) {
        int i = 0;
        while (i < a.size() && i < b.size() && a.get(i).equals(b.get(i))) {
            i++;
        }
        if (i == a.size() && i == b.size()) {
            return null;
        }
        int ea = declarationAt(a, i);
        int eb = declarationAt(b, i);
        if (ea < 0 || ea != eb) {
            return null;
        }
        Event da = a.get(ea).getEvent();
        Event db = b.get(eb).getEvent();
        if (da.getDeclareAttackers().getSeat() != db.getDeclareAttackers().getSeat()
            || da.getTurn() != db.getTurn() || da.getStep() != db.getStep()
            || !sorted(da).equals(sorted(db))) {
            return null;
        }
        // the records from the first difference to the declaration: the attackers' taps, in each run's own order
        List<String> ra = new ArrayList<>();
        List<String> rb = new ArrayList<>();
        for (int k = i; k < ea; k++) {
            ra.add(withoutSeq(a.get(k)));
            rb.add(withoutSeq(b.get(k)));
        }
        ra.sort(null);
        rb.sort(null);
        return ra.equals(rb) ? CANDIDATE_23 : null;
    }

    /**
     * The known cause of the first game that differs between two runs' log folders, for match {@code matchId}
     * ({@code <matchId>-g<n>.pb.gz}), or null.
     */
    public static String ofMatch(Path dirA, Path dirB, String matchId) throws IOException {
        List<Path> ga = games(dirA, matchId);
        List<Path> gb = games(dirB, matchId);
        for (int g = 0; g < Math.min(ga.size(), gb.size()); g++) {
            List<LogRecord> a = read(ga.get(g));
            List<LogRecord> b = read(gb.get(g));
            if (!a.equals(b)) {
                return of(a, b);
            }
        }
        return null; // the same games as far as both go: a missing game is not a known cause
    }

    static List<Path> games(Path dir, String matchId) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith(matchId + "-g")
                    && p.getFileName().toString().endsWith(".pb.gz"))
                .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
    }

    static List<LogRecord> read(Path file) throws IOException {
        List<LogRecord> out = new ArrayList<>();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                out.add(r);
            }
        }
        return out;
    }

    /** Index of the first attack declaration at or after {@code from}, if only tap events come before it; else -1. */
    private static int declarationAt(List<LogRecord> log, int from) {
        for (int k = from; k < log.size(); k++) {
            LogRecord r = log.get(k);
            if (!r.hasEvent()) {
                return -1;
            }
            if (r.getEvent().hasDeclareAttackers()) {
                return r.getEvent().getDeclareAttackers().getAttacksCount() >= 2 ? k : -1;
            }
            if (!r.getEvent().hasTap()) {
                return -1;
            }
        }
        return -1;
    }

    private static List<String> sorted(Event declaration) {
        List<String> attacks = new ArrayList<>();
        for (Attack at : declaration.getDeclareAttackers().getAttacksList()) {
            attacks.add(at.toString());
        }
        attacks.sort(null);
        return attacks;
    }

    private static String withoutSeq(LogRecord r) {
        return r.toBuilder().setEvent(r.getEvent().toBuilder().clearSeq()).build().toString();
    }
}
