package magicdosa.runner.forge.harness;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionStats;
import magicdosa.runner.forge.ForgeMatchRunner;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.Mode;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Phase-1 gate (CLAUDE.md "지금 단계"): a uniform random policy in seat 0 against Forge AI plays N Bo3 matches through
 * the forge-adapter; there must be no unintended fallback, protocol error, ignored constraint, unmapped card or ability
 * and (with a log dir) no log problem. Sequential. By default agent-core runs as a separate JVM over gRPC (see
 * {@link AgentConnection} for the last argument: spawn, host:port or local). The summary is printed and saved as
 * {@code runs/<date>-RandomGames-<matches>/summary.txt} next to the decks directory. Main program in the test sources,
 * so mvn install does not run it:
 *
 * <pre>mvn -pl runner/forge exec:exec "-Dexec.args=&lt;abs decks dir&gt; IzzetProwess.dck retired/EsperBlink.dck 20 &lt;abs log dir or -&gt; [spawn]"</pre>
 */
public final class RandomGames {
    private RandomGames() {}

    /** One run's report and verdict, plus the totals AllPairings adds up. */
    record Summary(List<String> lines, boolean pass, DecisionStats stats, int matches, int games, int errors,
                   double seconds, int logProblems, Set<String> unmapped) implements java.io.Serializable {}

    /** Headless Forge; samples the priority candidates (CandidateCheck) unless set otherwise. Call once per JVM. */
    static void initForge() {
        if (System.getProperty("magicdosa.candidateCheck") == null) {
            System.setProperty("magicdosa.candidateCheck", "20");
        }
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
    }

    public static void main(String[] args) throws Exception {
        String deckDir = args[0];
        int matches = Integer.parseInt(args[3]);
        Path logDir = args.length > 4 && !args[4].equals("-") ? Path.of(args[4]) : null;
        String agentSpec = args.length > 5 ? args[5] : "spawn";
        if (logDir != null) {
            AgentConnection.defaultShards(logDir); // a run that keeps logs writes shards too (2026-11-25)
        }
        initForge();
        CardKeys keys = CardKeys.load();
        AgentConnection agent = AgentConnection.open(agentSpec);
        // optional 7th argument: match ID prefix (default "m"), as AllPairings names its matches
        Summary s = run(deckDir, args[1], args[2], matches, logDir, agent, keys, args.length > 6 ? args[6] : "m");
        agent.close(); // a spawned agent-core reports the protocol errors it saw when it stops
        int protocolErrors = agent.protocolErrorCount();
        List<String> lines = new ArrayList<>(s.lines());
        lines.add("protocol errors seen by agent-core: " + (protocolErrors < 0 ? "not reported" : protocolErrors) + " "
            + agent.protocolErrors().subList(0, Math.min(10, agent.protocolErrors().size())));
        if (agent.shardReport() != null) {
            lines.add("training shards (encoder E5; vocabulary misses must be 0): " + agent.shardReport());
        }
        boolean pass = s.pass() && protocolErrors == 0 && agent.shardsClean();
        lines.add("RESULT " + (pass ? "PASS" : "FAIL"));
        lines.forEach(System.out::println);
        save(Path.of(deckDir), "RandomGames", matches, lines);
        System.exit(pass ? 0 : 1);
    }

    /** Plays the matches and builds the report (without the RESULT line). */
    static Summary run(String deckDir, String deck0Name, String deck1Name, int matches, Path logDir, AgentConnection agent,
                       CardKeys keys) throws Exception {
        return run(deckDir, deck0Name, deck1Name, matches, logDir, agent, keys, "m");
    }

    /**
     * First match seed (default 1000): a pairing split over several workers gives each part its own range
     * ({@code -Dmagicdosa.seedBase}).
     */
    static final long SEED_BASE = Long.getLong("magicdosa.seedBase", 1000);
    /**
     * Index of the first match (default 0): {@code -Dmagicdosa.firstMatch=4} with one match plays match 4 of a run
     * again (its ID and seed), to regenerate one game of an earlier run.
     */
    static final int FIRST_MATCH = Integer.getInteger("magicdosa.firstMatch", 0);
    /**
     * Paired seeds (phase-4 gates, 2026-11-29): {@code -Dmagicdosa.pairedSeeds=true} gives matches 2k and 2k+1 the same
     * seed, base + k, so with seats alternating by match (HeadToHead) each deal is played from both seats. Default off:
     * match m has seed base + m.
     */
    static final boolean PAIRED_SEEDS = Boolean.getBoolean("magicdosa.pairedSeeds");

    /**
     * Agent seats of a run ({@code -Dmagicdosa.agentSeats}): "0" (default), "1", "both" (seats 0 and 1 answer through
     * the decision layer, one agent connection for both: the imitation teacher records both seats) or "none" (plain
     * Forge AI in both seats, win-rate reference, no decision layer).
     */
    static Set<Integer> agentSeats(String spec) {
        return switch (spec.trim()) {
            case "none" -> Set.of();
            case "0" -> Set.of(0);
            case "1" -> Set.of(1);
            case "both", "0,1" -> Set.of(0, 1);
            default -> throw new IllegalArgumentException("magicdosa.agentSeats: none, 0, 1 or both, not " + spec);
        };
    }

    /** Deal seed of match m ({@link Seeds#deal}). */
    static long seedOf(long base, int m, boolean paired) {
        return Seeds.deal(base, m, paired);
    }

    /** {@code matchPrefix} keeps match and game IDs unique when one agent-core serves several runs (shard file names). */
    static Summary run(String deckDir, String deck0Name, String deck1Name, int matches, Path logDir, AgentConnection agent,
                       CardKeys keys, String matchPrefix) throws Exception {
        return run(deckDir, deck0Name, deck1Name, matches, logDir, agent, keys, matchPrefix, seating());
    }

    /** The seating of a RandomGames run: {@code -Dmagicdosa.agentSeats} and {@code -Dmagicdosa.flatMonteCarlo}. */
    static Seating seating() {
        Set<Integer> seats = agentSeats(System.getProperty("magicdosa.agentSeats", "0"));
        // -Dmagicdosa.flatMonteCarlo=true: the Forge AI in seat 1 plays with Flat Monte Carlo
        Set<Integer> flat = Boolean.getBoolean("magicdosa.flatMonteCarlo") ? Set.of(1) : Set.of();
        return new Seating() {
            @Override
            public Set<Integer> seats(int match) {
                return seats;
            }

            @Override
            public Set<Integer> flatMonteCarloSeats(int match) {
                return flat;
            }
        };
    }

    /** What agent-core a run talks to: one agent-core, or one per seat ({@link HeadToHead}). */
    interface Agents {
        magicdosa.adapter.forge.DecisionClient client();

        boolean restartable();

        void restart() throws Exception;

        int restarts();
    }

    /** The agent seats of each match, and calls around it (HeadToHead gives each seat its agent-core). */
    interface Seating {
        Set<Integer> seats(int match);

        default void beforeMatch(int match) {
        }

        /** Forge AI seats of this match that play with Flat Monte Carlo (none by default). */
        default Set<Integer> flatMonteCarloSeats(int match) {
            return Set.of();
        }

        default void afterMatch(int match, ForgeMatchRunner.Result result) {
        }

        /**
         * The decks of a match as {deck0, deck1} file names under the decks directory, or null for the run's own two
         * (HeadToHead's {@code -Dmagicdosa.h2hSchedule}: several matchups in one run, 2026-12-07).
         */
        default String[] decks(int match) {
            return null;
        }

        /** Mulligans each seat must take in a match (index = seat), or null for none (handicap measurement, 2026-12-17). */
        default int[] forcedMulligans(int match) {
            return null;
        }
    }

    static Summary run(String deckDir, String deck0Name, String deck1Name, int matches, Path logDir, Agents agent,
                       CardKeys keys, String matchPrefix, Seating seating) throws Exception {
        return run(deckDir, deck0Name, deck1Name, FIRST_MATCH, matches, logDir, agent, keys, matchPrefix, seating);
    }

    /** Plays matches {@code firstMatch} to {@code firstMatch + matches - 1} (HeadToHead lanes give each its own block). */
    static Summary run(String deckDir, String deck0Name, String deck1Name, int firstMatch, int matches, Path logDir,
                       Agents agent, CardKeys keys, String matchPrefix, Seating seating) throws Exception {
        return run(deckDir, deck0Name, deck1Name, firstMatch, matches, logDir, agent, keys, matchPrefix, seating, SEED_BASE);
    }

    /** Plays the matches on seed base {@code seedBase} ({@link Seeds}: AllPairings gives each pairing its own block). */
    static Summary run(String deckDir, String deck0Name, String deck1Name, int firstMatch, int matches, Path logDir,
                       Agents agent, CardKeys keys, String matchPrefix, Seating seating, long seedBase) throws Exception {
        Seeds.ledger(Seeds.sessionKey(seedBase, firstMatch), Seeds.sessionKey(seedBase, firstMatch + matches - 1),
            matchPrefix + "@" + seedBase, deck0Name + " vs " + deck1Name + (logDir == null ? "" : " " + logDir));
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger(firstMatch);
        int end = firstMatch + matches;
        return run(deckDir, deck0Name, deck1Name, firstMatch, matches, logDir, agent, keys, matchPrefix, seating, seedBase,
            () -> {
                int m = next.getAndIncrement();
                return m < end ? m : -1;
            });
    }

    /** Records a whole run's session keys in the seed ledger once (HeadToHead's shared queue: its lanes share one run). */
    static void ledgerRange(String deck0Name, String deck1Name, int firstMatch, int matches, Path logDir, String matchPrefix)
        throws java.io.IOException {
        long seedBase = SEED_BASE;
        Seeds.ledger(Seeds.sessionKey(seedBase, firstMatch), Seeds.sessionKey(seedBase, firstMatch + matches - 1),
            matchPrefix + "@" + seedBase, deck0Name + " vs " + deck1Name + (logDir == null ? "" : " " + logDir));
    }

    /**
     * Plays the matches the {@code source} hands out, one after the other, until it returns -1 (HeadToHead's shared
     * queue gives every lane the next match of the whole run, so no lane idles while another still has a block left).
     * {@code firstMatch} and {@code matches} describe the whole run for the report; the seed ledger is the caller's.
     */
    static Summary run(String deckDir, String deck0Name, String deck1Name, int firstMatch, int matches, Path logDir,
                       Agents agent, CardKeys keys, String matchPrefix, Seating seating, long seedBase,
                       java.util.function.IntSupplier source) throws Exception {
        Map<String, Deck> loaded = new java.util.HashMap<>();
        loaded.put(deck0Name, DeckFiles.load(new File(deckDir, deck0Name)));
        loaded.putIfAbsent(deck1Name, DeckFiles.load(new File(deckDir, deck1Name)));
        // per seated matchup (deck0, deck1): matches, games, errors, in the order first played
        Map<String, int[]> byMatchup = new java.util.LinkedHashMap<>();
        ForgeMatchRunner runner = new ForgeMatchRunner(agent.client(), keys, Mode.MODE_TRAINING, ForgeMatchRunner.ENGINE,
            Boolean.getBoolean("magicdosa.reproducible")); // debugging: Forge AI without its wall-clock limit
        DecisionStats total = new DecisionStats();
        int[] matchWins = new int[2];
        int[] gameWins = new int[2];
        int games = 0;
        int errors = 0;
        List<String> failed = new ArrayList<>();
        int failedEnded = 0;
        int failedAborted = 0;
        long turns = 0;
        Map<String, Integer> reasons = new TreeMap<>();
        Set<String> unmappedBefore = new TreeSet<>(keys.unmapped());
        long start = System.nanoTime();
        Set<Integer> retried = new java.util.HashSet<>();
        int m = source.getAsInt();
        while (m >= 0) {
            Seeds.claim(Seeds.sessionKey(seedBase, m), matchPrefix + m); // a collision fails the run, not the match
            String[] names = seating.decks(m);
            if (names == null) {
                names = new String[] {deck0Name, deck1Name};
            }
            int[] tally = byMatchup.computeIfAbsent(names[0] + " " + names[1], k -> new int[3]);
            try {
                Deck deck0 = deck(loaded, deckDir, names[0]);
                Deck deck1 = deck(loaded, deckDir, names[1]);
                seating.beforeMatch(m);
                runner.flatMonteCarloSeats(seating.flatMonteCarloSeats(m));
                runner.forcedMulligans(seating.forcedMulligans(m));
                ForgeMatchRunner.Result r = runner.playMatch(matchPrefix + m, deck0, deck1, seating.seats(m),
                    seedOf(seedBase, m, PAIRED_SEEDS), Seeds.sessionKey(seedBase, m), logDir);
                seating.afterMatch(m, r);
                total.add(r.stats());
                gameWins[0] += r.gamesWon()[0];
                gameWins[1] += r.gamesWon()[1];
                if (r.gamesWon()[0] != r.gamesWon()[1]) {
                    matchWins[r.gamesWon()[0] > r.gamesWon()[1] ? 0 : 1]++;
                }
                games += r.games();
                tally[0]++;
                tally[1] += r.games();
                for (GameOver o : r.overs()) {
                    turns += o.getTurns();
                    reasons.merge(o.getReason().name().replace("GAME_END_REASON_", "").toLowerCase(), 1, Integer::sum);
                }
            } catch (Exception | Error e) {
                if (AgentConnection.needsRestart(e) && agent.restartable() && !retried.contains(m)) {
                    // agent-core could not end a stuck Forge thread: a new agent-core, and the match again
                    System.out.println("MATCH " + m + ": agent-core must be restarted; restarting it and playing the match again");
                    agent.restart();
                    abandon(logDir, matchPrefix + m);
                    retried.add(m);
                    continue; // the same match again
                }
                errors++;
                tally[0]++;
                tally[2]++;
                if (e instanceof ForgeMatchRunner.MatchFailed f) {
                    failedEnded += f.ended().size();
                    failedAborted += f.aborted() == null ? 0 : 1;
                }
                failed.add(matchPrefix + m + ": " + magicdosa.adapter.forge.ForgeGameSession.causeText(e));
                System.out.println("MATCH " + m + " FAILED: " + e);
                e.printStackTrace(System.out);
            }
            m = source.getAsInt();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        int played = byMatchup.values().stream().mapToInt(t -> t[0]).sum();
        List<String> out = new ArrayList<>();
        if (!retried.isEmpty()) {
            out.add("agent-core restarts (a stuck Forge thread it could not end): " + agent.restarts() + ", matches played again "
                + retried);
        }
        // one line per seated matchup (one line as before for a run of one matchup); league.unit_matchup reads them
        for (Map.Entry<String, int[]> e : byMatchup.entrySet()) {
            String[] d = e.getKey().split(" ");
            out.add(String.format("%s (agent, random) vs %s (Forge AI): matches=%d games=%d errors=%d", d[0], d[1],
                e.getValue()[0], e.getValue()[1], e.getValue()[2]));
        }
        if (byMatchup.isEmpty()) {
            out.add(String.format("%s (agent, random) vs %s (Forge AI): matches=%d games=%d errors=%d", deck0Name, deck1Name,
                played, games, errors));
        }
        // a failed match has no result: its games are in no total above (logs keep a game-over or aborted record each)
        out.add("Forge AI profile: " + magicdosa.adapter.forge.ForgeAiProfile.NAME + ", "
            + magicdosa.adapter.forge.ForgeAiProfile.describe() + " (every Forge AI of this runner JVM; agent-core gets "
            + "-Dmagicdosa.forgeAi.* too)");
        out.add(Seeds.describe(seedBase, firstMatch, matches, PAIRED_SEEDS));
        if (runner.flatMonteCarloSettings() != null) {
            out.add("Flat Monte Carlo Forge AI settings: " + runner.flatMonteCarloSettings());
            out.add("Flat Monte Carlo stats (this JVM): " + forge.ai.simulation.FlatMonteCarloStats.summary().replace('\n', ' '));
        }
        out.add(String.format("failed matches: %d, their games left out of the totals: %d ended, %d aborted %s", failed.size(),
            failedEnded, failedAborted, failed));
        out.add(String.format("match wins agent/forge-ai: %d/%d; game wins: %d/%d; end reasons %s; avg turns %.1f",
            matchWins[0], matchWins[1], gameWins[0], gameWins[1], reasons, games == 0 ? 0.0 : (double) turns / games));
        int decided = total.decided().values().stream().mapToInt(Integer::intValue).sum();
        out.add(String.format("throughput: %.1f s, %.2f s/game, %.2f ms/decision waiting for agent-core (gRPC + agent-core),"
                + " 1 match at a time on 1 thread, heap used %d MB", seconds, games == 0 ? 0.0 : seconds / games,
            decided == 0 ? 0.0 : total.decideNanos() / 1e6 / decided,
            (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20));
        out.add(String.format("priority stops (Q14): %d requests (%.1f per game), %d auto passes, %.0f%% with an action other"
                + " than pass and mana abilities", total.priorityAsks(), games == 0 ? 0.0 : (double) total.priorityAsks() / games,
            total.autoPasses(), total.priorityAsks() == 0 ? 0.0 : 100.0 * total.priorityAsksWithAction() / total.priorityAsks()));
        out.add("mulligans with keep only (another would leave no cards; kept, not asked): " + total.mulliganFloorKeeps());
        out.add("by decision type (decided / intended delegations / refusals):");
        Set<DecisionType> types = new TreeSet<>(total.decided().keySet());
        types.addAll(total.delegatedByType().keySet());
        types.addAll(total.rejectedByType().keySet());
        for (DecisionType t : types) {
            out.add(String.format("  %-34s %7d %5d %5d", t.name().replace("DECISION_TYPE_", ""),
                total.decided().getOrDefault(t, 0), total.delegatedByType().getOrDefault(t, 0),
                total.rejectedByType().getOrDefault(t, 0)));
        }
        out.add("intended delegations: " + total.delegated());
        out.add("unclassified decisions (Forge AI answered, see docs/player-controller-methods.md): " + total.unclassified());
        Map<String, Long> fallbacks = new TreeMap<>();
        total.fallbacks().forEach(f -> fallbacks.merge(f, 1L, Long::sum));
        out.add("unintended fallbacks: " + total.fallbacks().size() + " " + fallbacks);
        out.add("engine refusals asked again (not fallbacks): " + total.rejected());
        int ignored = total.rejections(DecisionStats.RejectionKind.IGNORED_CONSTRAINT);
        out.add("refusals of answers that broke a stated constraint (agent-core bug): " + ignored);
        out.add("safety caps (runaway repeats): " + total.safetyCaps());
        total.notes().forEach((k, v) -> out.add("  " + v + "x " + k));
        out.add("candidate omissions (sampled pool checks): " + total.candidateOmissions() + " in " + total.candidateChecks() + " checks");
        out.add(costOrderLine(total));
        out.add("game copies (agent-core GameCopier, candidate and copy checks): " + total.copyFailures() + " failed of "
            + total.copies());
        out.add("tokens identified by their creating ability (Q3 fallback): " + keys.tokenFallbacks());
        Set<String> unmapped = new TreeSet<>(keys.unmapped());
        unmapped.removeAll(unmappedBefore);
        out.add("unmapped: " + unmapped.size());
        unmapped.forEach(u -> out.add("  " + u));
        List<String> logProblems = logDir == null ? List.of() : LogCheck.check(logDir);
        if (logDir != null) {
            out.add("log problems: " + logProblems.size() + " " + logProblems.subList(0, Math.min(10, logProblems.size())));
        }
        boolean pass = logProblems.isEmpty() && errors == 0 && total.fallbacks().isEmpty() && ignored == 0
            && unmapped.isEmpty() && total.errors() == 0 && total.unclassified().isEmpty() && total.copyFailures() == 0;
        return new Summary(out, pass, total, played, games, errors, seconds, logProblems.size(), unmapped);
    }

    /**
     * The match played again after an agent-core restart writes the same game logs and shards: the abandoned attempt's
     * files for it (logs {@code <match>-g*.pb.gz}, shards {@code <match>-g*.arrow}) are moved to an {@code abandoned}
     * folder beside them, kept for diagnosis (before, the new shard of game 1 failed on the old one's name).
     */
    static void abandon(Path logDir, String matchId) throws java.io.IOException {
        List<Path> dirs = new ArrayList<>();
        if (logDir != null) {
            dirs.add(logDir);
        }
        String shards = System.getProperty("magicdosa.shards");
        if (shards != null) {
            dirs.add(Path.of(shards));
        }
        if (logDir != null) {
            try (var s = Files.list(logDir)) {
                s.filter(Files::isDirectory).filter(d -> d.getFileName().toString().startsWith("shards"))
                    .filter(d -> !dirs.contains(d)).forEach(dirs::add);
            }
        }
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            List<Path> old;
            try (var s = Files.list(dir)) {
                old = s.filter(f -> f.getFileName().toString().startsWith(matchId + "-g")).toList();
            }
            for (Path f : old) {
                Path to = dir.resolve("abandoned");
                Files.createDirectories(to);
                Files.move(f, to.resolve(f.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** chooseSingleStaticAbility (601.2f reduction order): where the calls came from and whether the order mattered. */
    static String costOrderLine(DecisionStats s) {
        return "cost change order (chooseSingleStaticAbility): " + s.costOrderComputations()
            + " cost-computation calls (not decisions), " + s.costOrderRealCalls() + " calls in real payments, "
            + s.costOrderMulti() + " real payments with 2+ reductions, " + s.costOrderDiffered()
            + " where the final cost depended on the order";
    }

    private static Deck deck(Map<String, Deck> loaded, String deckDir, String name) {
        return loaded.computeIfAbsent(name, n -> DeckFiles.load(new File(deckDir, n)));
    }

    /** Writes {@code runs/<date>-<harness>-<matches>/summary.txt} beside the decks directory. */
    static void save(Path deckDir, String harness, int matches, List<String> lines) throws Exception {
        Path dir = deckDir.toAbsolutePath().getParent().resolve("runs").resolve(LocalDate.now() + "-" + harness + "-" + matches);
        Files.createDirectories(dir);
        Files.write(dir.resolve("summary.txt"), lines, StandardCharsets.UTF_8);
        System.out.println("summary: " + dir.resolve("summary.txt"));
    }
}
