package magicdosa.runner.forge.harness;

import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.runner.forge.ForgeMatchRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Two agent-cores against each other (gate 1 step 3, 2026-11-26: search at 1x against search at 4x): each seat's
 * requests and stream go to its own agent-core, which is told it plays that seat alone, so each keeps its own shadow
 * game and writes its own shards ({@code <logs>/shards-<label>}). Agent-core A takes seat 0 in even matches and seat 1 in
 * odd ones, so neither side always sits in the same seat (the first game's starting player comes from the seed, later
 * games from Forge's loser-chooses rule). Settings of A and B: the run's system properties, with
 * {@code -Dmagicdosa.agentBudgetMultiplierA/B} and {@code -Dmagicdosa.agentPolicyA/B} replacing the shared ones, and
 * {@code -Dmagicdosa.sideA.<key>=<value>} (or {@code sideB}) setting any agent-core setting for one side only, e.g.
 * {@code -Dmagicdosa.sideA.magicdosa.search.algorithm=ucb1} or {@code -Dmagicdosa.sideA.magicdosa.agentBudgetPerCandidate=1}.
 * Phase-4 gates (2026-11-29): {@code -Dmagicdosa.agentPolicyA=forge-ai} (or B) makes that side plain Forge AI with no
 * agent-core (the seat is not an agent seat: Forge's own AI plays it, as RandomGames' Forge AI seat), and
 * {@code -Dmagicdosa.flatMonteCarloA=true} turns Flat Monte Carlo on for that plain Forge AI side (Forge's FLAT_MC_*
 * defaults, recorded in the summary). {@code -Dmagicdosa.pairedSeeds=true}: matches 2k and 2k+1 share a seed, so each
 * deal is played from both seats. {@code -Dmagicdosa.h2hFixedSeats=true} (multi-deck self-play, 2026-12-07): A always
 * sits in seat 0, so A always plays deck0 and B deck1 (decks belong to seats), and a side's own settings (its deck's
 * budget randomization) follow its deck; the caller alternates the decks' seats by swapping deck0 and deck1 itself.
 *
 * {@code -Dmagicdosa.h2hSchedule=<file>} (four-deck operation, 2026-12-07): the decks of each match come from the file,
 * one line per match "{@code <match> <deck0> <deck1>}" (match = the absolute match number, as {@code firstMatch} counts
 * it), so one run plays several matchups (the league's matchup mix for promotion and champion cells, and several
 * self-play matchups in one JVM). Every match the run plays must have a line; the deck arguments are then unused.
 * Decks still belong to seats, so side A plays deck0 when it sits in seat 0.
 *
 * {@code -Dmagicdosa.h2hThreads=N} plays matches on N lanes (threads of this JVM) at once, against the same two
 * agent-cores (needs a Forge with per-game ability IDs, forge-patches/; one JVM per game stays the default). The lanes
 * share one queue (2026-12-16): a lane that is free takes the next match, the matches of the longest expected matchups
 * first when {@code -Dmagicdosa.h2hCosts=<file>} gives lines "{@code <deck0> <deck1> <minutes>}" (with a schedule),
 * otherwise in match-number order. Seeds, seats and IDs follow the match number, so which lane plays a match changes
 * nothing; each lane logs to its own folder and has its own summary section. {@code -Dmagicdosa.h2hBlocks=true} gives
 * the earlier fixed blocks of ceil(matches / lanes) consecutive matches per lane (one lane could be left with all the
 * long matches while the others idled).
 *
 * <pre>HeadToHead &lt;abs decks dir&gt; deck0 deck1 matches &lt;abs log dir&gt; [match prefix]</pre>
 */
public final class HeadToHead {
    private HeadToHead() {
    }

    /** Whether a side is plain Forge AI (no agent-core). */
    static boolean plainForgeAi(String side) {
        return "forge-ai".equals(System.getProperty("magicdosa.agentPolicy" + side));
    }

    /** A's seat in a match: seat 0 in even matches and seat 1 in odd ones, or always seat 0 with h2hFixedSeats. */
    static int seatOfA(int match) {
        return Boolean.getBoolean("magicdosa.h2hFixedSeats") ? 0 : match % 2;
    }

    /** Agent seats of a match: the seats of the sides that have an agent-core (A sits in seat {@link #seatOfA}). */
    static Set<Integer> agentSeats(int match, boolean plainA, boolean plainB) {
        int seatOfA = seatOfA(match);
        Set<Integer> seats = new java.util.TreeSet<>();
        if (!plainA) {
            seats.add(seatOfA);
        }
        if (!plainB) {
            seats.add(1 - seatOfA);
        }
        return seats;
    }

    /**
     * The per-match decks of {@code -Dmagicdosa.h2hSchedule} (match -> {deck0, deck1}), or null without it. Refuses a
     * schedule that misses a match of {@code first..first+matches-1} or has a malformed line.
     */
    static Map<Integer, String[]> schedule(String file, int first, int matches) throws Exception {
        if (file == null || file.isBlank()) {
            return null;
        }
        Map<Integer, String[]> out = new java.util.HashMap<>();
        for (String line : Files.readAllLines(Path.of(file))) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            String[] f = t.split("\\s+");
            if (f.length != 3 && f.length != 5) {
                throw new IllegalArgumentException("h2hSchedule " + file
                    + ": expected '<match> <deck0> <deck1> [<forced mulligans seat 0> <forced mulligans seat 1>]', got: " + line);
            }
            if (f.length == 5) {
                for (int i = 3; i < 5; i++) {
                    int n = Integer.parseInt(f[i]);
                    if (n < 0 || n > 4) {
                        throw new IllegalArgumentException("h2hSchedule " + file + ": forced mulligans " + n + " not in 0..4: " + line);
                    }
                }
            }
            // decks in [0], [1]; the optional handicap columns (forced mulligans of seat 0 and seat 1) in [2], [3]
            if (out.put(Integer.parseInt(f[0]), f.length == 3 ? new String[] {f[1], f[2]} : new String[] {f[1], f[2], f[3], f[4]}) != null) {
                throw new IllegalArgumentException("h2hSchedule " + file + ": match " + f[0] + " twice");
            }
        }
        for (int m = first; m < first + matches; m++) {
            if (!out.containsKey(m)) {
                throw new IllegalArgumentException("h2hSchedule " + file + " has no line for match " + m);
            }
        }
        return out;
    }

    /** Routes each seat's messages to the agent-core playing it. */
    static final class SeatRouter implements DecisionClient {
        private final DecisionClient[] bySeat = new DecisionClient[2];

        void assign(DecisionClient seat0, DecisionClient seat1) {
            bySeat[0] = seat0;
            bySeat[1] = seat1;
        }

        @Override
        public HelloReply hello(Hello hello) throws Exception {
            HelloReply last = null;
            for (int seat : hello.getAgentSeatsList()) {
                last = bySeat[seat].hello(hello.toBuilder().clearAgentSeats().addAgentSeats(seat).build());
                if (!last.getAccepted()) {
                    return last;
                }
            }
            return last;
        }

        @Override
        public void send(AdapterMessage m) throws Exception {
            switch (m.getMessageCase()) {
                case EVENT -> bySeat[m.getEvent().getViewerSeat()].send(m);
                case SNAPSHOT -> bySeat[m.getSnapshot().getSeat()].send(m);
                case DECISION_REQUEST -> bySeat[m.getDecisionRequest().getSeat()].send(m);
                case GAME_OVER -> {
                    for (int seat = 0; seat < 2; seat++) {
                        if (bySeat[seat] == null) {
                            continue; // a plain Forge AI seat has no agent-core
                        }
                        GameOver o = m.getGameOver();
                        List<PrivilegedRecord> own = new ArrayList<>();
                        for (PrivilegedRecord r : o.getPrivilegedList()) {
                            if (r.getSeat() == seat) {
                                own.add(r);
                            }
                        }
                        bySeat[seat].send(m.toBuilder().setGameOver(o.toBuilder().clearPrivileged().addAllPrivileged(own)).build());
                    }
                }
                default -> throw new IllegalArgumentException("unknown message " + m.getMessageCase());
            }
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) throws Exception {
            return bySeat[request.getSeat()].decide(request);
        }
    }

    public static void main(String[] args) throws Exception {
        String deckDir = args[0];
        int matches = Integer.parseInt(args[3]);
        Path logDir = Path.of(args[4]);
        String prefix = args.length > 5 ? args[5] : "h";
        boolean same = label("A", "1").equals(label("B", "4"));
        // self-play (1x vs 1x): each side keeps its own shards folder and its own name in the report
        String labelA = label("A", "1") + (same ? "-A" : "");
        String labelB = label("B", "4") + (same ? "-B" : "");
        boolean plainA = plainForgeAi("A");
        boolean plainB = plainForgeAi("B");
        if (plainA && plainB) {
            throw new IllegalArgumentException("both sides are plain Forge AI: use RandomGames -Dmagicdosa.agentSeats=none");
        }
        boolean flatA = plainA && Boolean.getBoolean("magicdosa.flatMonteCarloA");
        boolean flatB = plainB && Boolean.getBoolean("magicdosa.flatMonteCarloB");
        RandomGames.initForge();
        CardKeys keys = CardKeys.load();
        AgentConnection a = plainA ? null : AgentConnection.spawn(settings(logDir, "A", labelA));
        AgentConnection b = plainB ? null : AgentConnection.spawn(settings(logDir, "B", labelB));
        AgentConnection any = a != null ? a : b;
        // -Dmagicdosa.h2hThreads=N (2026-11-29, with Forge's per-game IDs): N lanes on threads of this JVM, each playing
        // its own block of matches with its own seat router; both agent-cores serve the lanes' games at the same time.
        // An agent-core restart would cut every lane's game, so lanes > 1 do not restart (a stuck thread fails the match).
        // With paired seeds, keep blocks even-sized (matches a multiple of 2 x lanes) so a pair stays in one lane.
        int lanes = Math.max(1, Math.min(Integer.getInteger("magicdosa.h2hThreads", 1), matches));
        Map<Integer, String[]> schedule = schedule(System.getProperty("magicdosa.h2hSchedule"), RandomGames.FIRST_MATCH, matches);
        int[] gamesWon = new int[2]; // A, B
        int[] matchesWon = new int[2];
        int[] gamesAsSeat0 = new int[2];
        int[] wonAsSeat0 = new int[2];
        java.util.TreeMap<Integer, String> perMatch = new java.util.TreeMap<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(lanes);
        List<java.util.concurrent.Future<RandomGames.Summary>> laneRuns = new ArrayList<>();
        List<String> laneNames = new ArrayList<>();
        // Shared queue (2026-12-16): every lane takes the next match of the run when it is free, the matches of the longest
        // expected matchups first (-Dmagicdosa.h2hCosts), so no lane idles while another still has a block of long
        // matches (the Azorius mirror, 37 minutes against a few for the rest). -Dmagicdosa.h2hBlocks=true: the earlier
        // fixed blocks of ceil(matches / lanes) consecutive matches per lane. Seeds, seats and IDs follow the match
        // number, so the results do not depend on which lane plays a match.
        boolean blocks = Boolean.getBoolean("magicdosa.h2hBlocks") || lanes == 1;
        int per = (matches + lanes - 1) / lanes;
        MatchQueue queue = blocks ? null : MatchQueue.of(RandomGames.FIRST_MATCH, matches, schedule, System.getProperty("magicdosa.h2hCosts"));
        if (!blocks) {
            RandomGames.ledgerRange(args[1], args[2], RandomGames.FIRST_MATCH, matches, logDir, prefix);
        }
        for (int lane = 0; lane < lanes; lane++) {
            int first = RandomGames.FIRST_MATCH + lane * per;
            int count = blocks ? Math.min(per, matches - lane * per) : matches;
            if (count <= 0) {
                break;
            }
            laneNames.add(blocks ? "lane " + lane + ": matches " + first + "-" + (first + count - 1)
                : "lane " + lane + ": shared queue of matches " + RandomGames.FIRST_MATCH + "-"
                    + (RandomGames.FIRST_MATCH + matches - 1));
            SeatRouter router = new SeatRouter();
            RandomGames.Agents both = new RandomGames.Agents() {
                @Override
                public DecisionClient client() {
                    return router;
                }

                @Override
                public boolean restartable() {
                    return lanes == 1;
                }

                @Override
                public void restart() throws Exception {
                    if (a != null) {
                        a.restart();
                    }
                    if (b != null) {
                        b.restart();
                    }
                }

                @Override
                public int restarts() {
                    return any.restarts();
                }
            };
            RandomGames.Seating seating = new RandomGames.Seating() {
                @Override
                public Set<Integer> seats(int match) {
                    return agentSeats(match, plainA, plainB);
                }

                @Override
                public Set<Integer> flatMonteCarloSeats(int match) {
                    Set<Integer> seats = new java.util.TreeSet<>();
                    if (flatA) {
                        seats.add(seatOfA(match));
                    }
                    if (flatB) {
                        seats.add(1 - seatOfA(match));
                    }
                    return seats;
                }

                @Override
                public String[] decks(int match) {
                    return schedule == null ? null : schedule.get(match);
                }

                @Override
                public int[] forcedMulligans(int match) {
                    String[] d = schedule == null ? null : schedule.get(match);
                    return d == null || d.length < 4 ? null : new int[] {Integer.parseInt(d[2]), Integer.parseInt(d[3])};
                }

                @Override
                public void beforeMatch(int match) {
                    DecisionClient ca = a == null ? null : a.client();
                    DecisionClient cb = b == null ? null : b.client();
                    if (seatOfA(match) == 0) {
                        router.assign(ca, cb);
                    } else {
                        router.assign(cb, ca);
                    }
                }

                @Override
                public void afterMatch(int match, ForgeMatchRunner.Result r) {
                    int seatOfA = seatOfA(match);
                    int wa = r.gamesWon()[seatOfA];
                    int wb = r.gamesWon()[1 - seatOfA];
                    synchronized (perMatch) {
                        gamesWon[0] += wa;
                        gamesWon[1] += wb;
                        if (wa != wb) {
                            matchesWon[wa > wb ? 0 : 1]++;
                        }
                        gamesAsSeat0[seatOfA == 0 ? 0 : 1] += r.games();
                        wonAsSeat0[seatOfA == 0 ? 0 : 1] += r.gamesWon()[0];
                        String[] d = schedule == null ? new String[] {args[1], args[2]} : schedule.get(match);
                        perMatch.put(match, String.format("match %s%d: %s in seat 0 (%s vs %s); games won %s %d, %s %d", prefix,
                            match, seatOfA == 0 ? labelA : labelB, d[0], d[1], labelA, wa, labelB, wb));
                    }
                }
            };
            // each lane logs to its own folder: a lane checks its folder's logs when it ends, while others still write
            Path laneLogs = lanes == 1 ? logDir : logDir.resolve("lane" + lane);
            Files.createDirectories(laneLogs);
            laneRuns.add(pool.submit(() -> blocks
                ? RandomGames.run(deckDir, args[1], args[2], first, count, laneLogs, both, keys, prefix, seating)
                : RandomGames.run(deckDir, args[1], args[2], first, count, laneLogs, both, keys, prefix, seating,
                    RandomGames.SEED_BASE, queue::next)));
        }
        pool.shutdown();
        List<RandomGames.Summary> summaries = new ArrayList<>();
        for (java.util.concurrent.Future<RandomGames.Summary> f : laneRuns) {
            summaries.add(f.get());
        }
        for (AgentConnection c : new AgentConnection[] {a, b}) {
            if (c != null) {
                c.close();
            }
        }
        List<String> lines = new ArrayList<>(perMatch.values());
        lines.add(String.format("HEAD TO HEAD %s (A) vs %s (B): games won %d / %d, matches won %d / %d", labelA, labelB,
            gamesWon[0], gamesWon[1], matchesWon[0], matchesWon[1]));
        double[] ci = wilson(gamesWon[1], gamesWon[0] + gamesWon[1]);
        lines.add(String.format("%s game win rate %.1f%% (95%% Wilson %.1f-%.1f%%)", labelB,
            100.0 * gamesWon[1] / Math.max(1, gamesWon[0] + gamesWon[1]), 100 * ci[0], 100 * ci[1]));
        lines.add(String.format("seat 0 won %d of %d games with %s in it, %d of %d with %s in it", wonAsSeat0[0],
            gamesAsSeat0[0], labelA, wonAsSeat0[1], gamesAsSeat0[1], labelB));
        for (String side : List.of("A", "B")) {
            String leaf = System.getProperty("magicdosa.search.leafModel" + side, System.getProperty("magicdosa.search.leafModel"));
            if (leaf != null) {
                lines.add("leaf " + (side.equals("A") ? labelA : labelB) + ": " + leaf);
            }
        }
        boolean pass = true;
        for (int k = 0; k < summaries.size(); k++) {
            if (summaries.size() > 1) {
                lines.add("== " + laneNames.get(k) + " (" + summaries.size() + " lanes on threads of one JVM)");
            }
            lines.addAll(summaries.get(k).lines());
            pass &= summaries.get(k).pass();
        }
        if (plainA || plainB) {
            lines.add("plain Forge AI side (no agent-core): " + (plainA ? labelA : labelB)
                + ((flatA || flatB) ? ", Flat Monte Carlo on" : ", Flat Monte Carlo off"));
        }
        for (AgentConnection c : new AgentConnection[] {a, b}) {
            if (c == null) {
                continue;
            }
            int errors = c.protocolErrorCount();
            lines.add("protocol errors seen by agent-core " + (c == a ? labelA : labelB) + ": "
                + (errors < 0 ? "not reported" : errors));
            if (c.shardReport() != null) {
                lines.add("training shards " + (c == a ? labelA : labelB) + ": " + c.shardReport());
            }
            int shadowErrors = c.shadowErrorCount();
            lines.add("shadow errors seen by agent-core " + (c == a ? labelA : labelB) + ": " + shadowErrors);
            pass &= errors == 0 && c.shardsClean() && shadowErrors == 0;
        }
        lines.add("RESULT " + (pass ? "PASS" : "FAIL"));
        lines.forEach(System.out::println);
        Files.write(logDir.resolve("summary.txt"), lines);
        System.exit(pass ? 0 : 1);
    }

    /** "random" or "network" for a side on that policy (gates 2 and 1), else its budget multiplier ("x4"). */
    private static String label(String side, String multiplier) {
        String policy = System.getProperty("magicdosa.agentPolicy" + side, System.getProperty("magicdosa.agentPolicy", "random"));
        if (policy.equals("forge-ai")) {
            return Boolean.getBoolean("magicdosa.flatMonteCarlo" + side) ? "forge-ai-flatmc" : "forge-ai";
        }
        return policy.equals("random") || policy.equals("network") ? policy
            : "x" + System.getProperty("magicdosa.agentBudgetMultiplier" + side, multiplier);
    }

    static Map<String, String> settings(Path logDir, String side, String label) throws Exception {
        Map<String, String> m = new java.util.HashMap<>();
        m.put("magicdosa.agentLabel", label);
        String sidePrefix = "magicdosa.side" + side + ".";
        for (String k : new java.util.TreeSet<>(System.getProperties().stringPropertyNames())) {
            if (k.startsWith(sidePrefix)) {
                m.put(k.substring(sidePrefix.length()), System.getProperty(k)); // one side's own setting
            }
        }
        String multiplier = System.getProperty("magicdosa.agentBudgetMultiplier" + side);
        if (multiplier != null) {
            m.put("magicdosa.agentBudgetMultiplier", multiplier);
        }
        String policy = System.getProperty("magicdosa.agentPolicy" + side);
        if (policy != null) {
            m.put("magicdosa.agentPolicy", policy);
        }
        String leaf = System.getProperty("magicdosa.search.leafModel" + side);
        if (leaf != null) {
            m.put("magicdosa.search.leafModel", leaf); // one model against another (evaluation)
        }
        if (!Boolean.getBoolean("magicdosa.noShards")) {
            Path dir = logDir.resolve("shards-" + label);
            Files.createDirectories(dir);
            m.put("magicdosa.shards", dir.toAbsolutePath().toString());
        }
        return m;
    }

    private static double[] wilson(int k, int n) {
        if (n == 0) {
            return new double[] {0, 0};
        }
        double z = 1.96, p = (double) k / n, d = 1 + z * z / n;
        double c = (p + z * z / (2 * n)) / d, h = z * Math.sqrt(p * (1 - p) / n + z * z / (4.0 * n * n)) / d;
        return new double[] {c - h, c + h};
    }
}
