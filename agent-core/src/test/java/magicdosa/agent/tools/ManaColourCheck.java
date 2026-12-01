package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaPayability.Kind;
import magicdosa.agent.tools.ManaPayability.Src;
import magicdosa.agent.tools.ManaPayability.Sym;
import magicdosa.agent.tools.ManaPayability.Walk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Re-solves every recorded payment in A′ order (user addendum 2026-12-01 "마나 지불 A′: 구현 전 확인(결정 2 근거)",
 * check 3): the sources and cost of each payment as {@link ManaPaymentSurvey} reads them, then every sequence of
 * source-kind picks the exact checker allows ({@link ManaPayability#explore}), with the colour of a multicolour source
 * assigned by the matching and placed on the cost as Forge places it. Counts dead ends (a kind offered whose assigned
 * colour leaves the rest unpayable) and what a placement-blind check would have offered wrongly.
 *
 * <p>Usage: {@code ManaColourCheck --cards <cardsfolder> [--out report.txt] [--cap N] [--threads N] label=<log dir>...}
 */
public final class ManaColourCheck {
    private ManaColourCheck() {}

    /** Totals of one dataset and deck. */
    static final class Tally {
        final AtomicLong payments = new AtomicLong();
        final AtomicLong walked = new AtomicLong();
        final AtomicLong unpayableStart = new AtomicLong();
        final AtomicLong converge = new AtomicLong();
        final AtomicLong states = new AtomicLong();
        final AtomicLong steps = new AtomicLong();
        final AtomicLong deadM = new AtomicLong();
        final AtomicLong deadMPayments = new AtomicLong();
        final AtomicLong deadNaive = new AtomicLong();
        final AtomicLong deadNaivePayments = new AtomicLong();
        final AtomicLong placedElsewhere = new AtomicLong();
        final AtomicLong ties = new AtomicLong();
        final AtomicLong stuck = new AtomicLong();
        final AtomicLong capped = new AtomicLong();
        final AtomicLong maxCandidates = new AtomicLong();
        final Map<String, AtomicLong> symbols = new ConcurrentHashMap<>();
    }

    static List<Src> sources(List<ManaPaymentSurvey.Group> groups) {
        List<Src> out = new ArrayList<>();
        for (ManaPaymentSurvey.Group g : groups) {
            List<ManaPayability.Opt> opts = new ArrayList<>();
            for (ManaPaymentSurvey.Opt o : g.opts()) {
                opts.add(new ManaPayability.Opt(o.mask(), o.amount(), o.feed(), o.exception() ? o.sig() : ""));
            }
            out.add(new Src(g.label(), opts, g.n()));
        }
        return out;
    }

    static ManaPayability.Cost cost(ManaPaymentSurvey.Cost c) {
        List<Sym> syms = new ArrayList<>();
        for (int m : c.specific()) {
            if (m == ManaPayability.C) {
                syms.add(new Sym(Kind.COLORLESS, m));
            } else if (Integer.bitCount(m) == 1) {
                syms.add(new Sym(Kind.MONO, m));
            } else {
                syms.add(new Sym(Kind.HYBRID, m));
            }
        }
        for (int m : c.phyrexian()) {
            syms.add(new Sym(Kind.PHYREXIAN, m));
        }
        return new ManaPayability.Cost(syms, c.generic());
    }

    /** Symbol kinds of a cost, for the coverage table: generic, mono, {C}, hybrid, Phyrexian. */
    static List<String> symbolKinds(ManaPayability.Cost c, String card) {
        List<String> out = new ArrayList<>();
        if (c.generic() > 0) {
            out.add("generic");
        }
        for (Sym s : c.syms()) {
            out.add(s.kind().name().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /** What makes a card's cost special for this check (X, hybrid, Phyrexian, {C}, convoke, converge), or empty. */
    static String special(ManaPaymentSurvey.Scripts scripts, String name) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (String l : scripts.script(name)) {
            if (l.startsWith("ManaCost:")) {
                for (String t : l.substring(9).trim().split("\s+")) {
                    if (t.equals("X")) {
                        out.add("X");
                    } else if (t.equals("C")) {
                        out.add("{C}");
                    } else if (t.matches("[WUBRG]/?P")) {
                        out.add("Phyrexian");
                    } else if (t.matches("[WUBRG]/?[WUBRG]")) {
                        out.add("hybrid");
                    }
                }
            }
            if (l.startsWith("K:Convoke")) {
                out.add("convoke");
            }
            if (l.contains("Count$Converge") || l.contains("was spent to cast")) {
                out.add("converge");
            }
        }
        return String.join(",", out);
    }

    public static void main(String[] args) throws IOException {
        Path cards = Path.of("res/cardsfolder");
        Path out = null;
        int cap = 200_000;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        List<String[]> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--cards" -> cards = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--cap" -> cap = Integer.parseInt(args[++i]);
                case "--threads" -> threads = Integer.parseInt(args[++i]);
                default -> {
                    String a = args[i];
                    int eq = a.indexOf('=');
                    inputs.add(eq > 1 ? new String[] {a.substring(0, eq), a.substring(eq + 1)} : new String[] {"run", a});
                }
            }
        }
        if (inputs.isEmpty() || !Files.isDirectory(cards)) {
            System.err.println("usage: ManaColourCheck --cards <cardsfolder> [--out report.txt] [--cap N] [--threads N]"
                + " label=<log dir>...");
            System.exit(2);
        }
        ManaPaymentSurvey.Scripts scripts = new ManaPaymentSurvey.Scripts(cards);
        Map<String, Tally> tallies = new ConcurrentHashMap<>();
        Map<String, Boolean> tracks = new ConcurrentHashMap<>();
        List<String> examples = java.util.Collections.synchronizedList(new ArrayList<>());
        Map<String, AtomicLong> symbolExamples = new ConcurrentHashMap<>(); // symbol kind -> payments with it
        Map<String, String> symbolCards = new ConcurrentHashMap<>();
        Map<String, String> specials = new ConcurrentHashMap<>();
        AtomicLong tieExamples = new AtomicLong();
        Map<String, AtomicLong> specialCounts = new ConcurrentHashMap<>();
        final int stateCap = cap;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        Map<String, Integer> logs = new TreeMap<>();
        for (String[] in : inputs) {
            List<Path> files;
            try (Stream<Path> s = Files.walk(Path.of(in[1]))) {
                files = s.filter(p -> p.toString().endsWith(".pb.gz") && !p.toString().contains("aborted")).sorted()
                    .toList();
            }
            logs.merge(in[0], files.size(), Integer::sum);
            for (Path f : files) {
                futures.add(pool.submit(() -> {
                    try {
                        ManaPaymentSurvey.game(LogText.read(f), in[0], scripts, (payment, groups, c, card) -> {
                            Tally t = tallies.computeIfAbsent(in[0] + "\t" + payment.deck(), k -> new Tally());
                            t.payments.incrementAndGet();
                            ManaPayability.Cost cost = cost(c);
                            for (String k : new java.util.LinkedHashSet<>(symbolKinds(cost, card))) {
                                t.symbols.computeIfAbsent(k, x -> new AtomicLong()).incrementAndGet();
                                symbolExamples.computeIfAbsent(k, x -> new AtomicLong()).incrementAndGet();
                                symbolCards.merge(k, card + " " + cost, (a, b) -> a.contains(card) || a.split("; ").length >= 6
                                    ? a : a + "; " + b);
                            }
                            String special = specials.computeIfAbsent(card, n -> special(scripts, n));
                            if (!special.isEmpty()) {
                                specialCounts.computeIfAbsent(card + " (" + special + ")", x -> new AtomicLong()).incrementAndGet();
                            }
                            boolean bySpent = tracks.computeIfAbsent(card, n -> {
                                for (String l : scripts.face(n, 1)) {
                                    if (l.contains("Converge") || l.contains("was spent to cast")) {
                                        return true;
                                    }
                                }
                                return false;
                            });
                            if (bySpent) {
                                t.converge.incrementAndGet();
                            }
                            List<Src> srcs = sources(groups);
                            int life = 2 * cost.phyrexian();
                            Walk w = ManaPayability.explore(srcs, cost, life, bySpent, stateCap);
                            if (w == null) {
                                t.unpayableStart.incrementAndGet();
                                return;
                            }
                            t.walked.incrementAndGet();
                            t.states.addAndGet(w.states);
                            t.steps.addAndGet(w.steps);
                            t.deadM.addAndGet(w.deadM);
                            t.deadNaive.addAndGet(w.deadNaive);
                            t.placedElsewhere.addAndGet(w.mPlacedElsewhere);
                            t.ties.addAndGet(w.ties);
                            t.stuck.addAndGet(w.stuck);
                            t.maxCandidates.accumulateAndGet(w.maxCandidates, Math::max);
                            if (w.capped) {
                                t.capped.incrementAndGet();
                            }
                            if (w.deadM > 0) {
                                t.deadMPayments.incrementAndGet();
                            }
                            if (w.deadNaive > 0) {
                                t.deadNaivePayments.incrementAndGet();
                            }
                            boolean tieOnly = w.deadM == 0 && w.deadNaive == 0 && w.stuck == 0;
                            if ((w.deadM > 0 || w.deadNaive > 0 || w.stuck > 0 || w.ties > 0)
                                    && (tieOnly ? tieExamples.incrementAndGet() <= 10 : examples.size() < 200)) {
                                examples.add(in[0] + " " + payment.deck() + " " + payment.gameId() + " t" + payment.turn() + " "
                                    + payment.what() + " " + cost + " | " + payment.sources() + " | deadM " + w.deadM
                                    + " naive " + w.deadNaive + " ties " + w.ties + " stuck " + w.stuck + " | " + w.examples);
                            }
                        });
                    } catch (IOException e) {
                        System.err.println("unreadable " + f + ": " + e);
                    }
                }));
            }
        }
        for (var fu : futures) {
            try {
                fu.get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        pool.shutdown();
        List<String> lines = new ArrayList<>();
        lines.add("Logs: " + logs + ". Not measured (survey): " + ManaPaymentSurvey.SKIPPED + ". State cap " + cap + ".");
        lines.add("");
        lines.add("| set | deck | payments | walked | unpayable at start | converge | states | candidate steps | max cand."
            + " | dead ends (matching colour) | payments | placement-blind wrong offers | payments | placed elsewhere"
            + " | ties | stuck | capped |");
        lines.add("| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
            + " ---: | ---: |");
        Tally total = new Tally();
        for (Map.Entry<String, Tally> e : new TreeMap<>(tallies).entrySet()) {
            Tally t = e.getValue();
            String[] k = e.getKey().split("\t");
            lines.add(row(k[0], k[1], t));
            add(total, t);
        }
        lines.add(row("all", "", total));
        lines.add("");
        lines.add("Payments by symbol kind (a payment counts once per kind it has):");
        new TreeMap<>(symbolExamples).forEach((k, v) -> lines.add("- " + k + ": " + v + " (e.g. " + symbolCards.get(k) + ")"));
        lines.add("");
        lines.add("Payments of cards with X, hybrid, Phyrexian, {C}, convoke or converge in their script:");
        new TreeMap<>(specialCounts).forEach((k, v) -> lines.add("- " + k + ": " + v));
        lines.add("");
        lines.add("Cases (dead ends, placement-blind wrong offers, stuck: up to 200; ties only: first 10):");
        synchronized (examples) {
            examples.stream().sorted().forEach(x -> lines.add("- " + x));
        }
        lines.forEach(System.out::println);
        if (out != null) {
            Files.write(out, lines, StandardCharsets.UTF_8);
        }
    }

    private static void add(Tally to, Tally t) {
        to.payments.addAndGet(t.payments.get());
        to.walked.addAndGet(t.walked.get());
        to.unpayableStart.addAndGet(t.unpayableStart.get());
        to.converge.addAndGet(t.converge.get());
        to.states.addAndGet(t.states.get());
        to.steps.addAndGet(t.steps.get());
        to.deadM.addAndGet(t.deadM.get());
        to.deadMPayments.addAndGet(t.deadMPayments.get());
        to.deadNaive.addAndGet(t.deadNaive.get());
        to.deadNaivePayments.addAndGet(t.deadNaivePayments.get());
        to.placedElsewhere.addAndGet(t.placedElsewhere.get());
        to.ties.addAndGet(t.ties.get());
        to.stuck.addAndGet(t.stuck.get());
        to.capped.addAndGet(t.capped.get());
        to.maxCandidates.accumulateAndGet(t.maxCandidates.get(), Math::max);
    }

    private static String row(String set, String deck, Tally t) {
        return String.format(Locale.ROOT, "| %s | %s | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d |",
            set, deck, t.payments.get(), t.walked.get(), t.unpayableStart.get(), t.converge.get(), t.states.get(),
            t.steps.get(), t.maxCandidates.get(), t.deadM.get(), t.deadMPayments.get(), t.deadNaive.get(),
            t.deadNaivePayments.get(), t.placedElsewhere.get(), t.ties.get(), t.stuck.get(), t.capped.get());
    }
}
