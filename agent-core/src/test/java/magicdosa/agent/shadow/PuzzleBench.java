package magicdosa.agent.shadow;

import forge.StaticData;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameState;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import magicdosa.adapter.forge.AgentLobbyPlayer;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeLogNoise;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.LogSink;
import magicdosa.adapter.forge.ObservedAiController;
import magicdosa.adapter.forge.SnapshotBuilder;
import magicdosa.agent.AgentCore;
import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.model.LeafNetwork;
import magicdosa.agent.model.OnnxEvaluator;
import magicdosa.agent.policy.NetworkPolicy;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.Versions;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.TurnStartSnapshot;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Search benchmark on Forge's puzzles ({@code docs/puzzle-bench.md}, user 12-18): each puzzle's state is set up in a real
 * Forge game (Forge's own {@link GameState} loader), seat 0 (the puzzle's human) answered by a live shadow that searches
 * as agent-core does (the leaf model of {@code -Dmagicdosa.search.leafModel}, the search settings of the system
 * properties), seat 1 by Forge AI. The goal is judged here, not by Forge's goal effect (which needs a GUI player): the
 * puzzle is solved when seat 0 wins before the turn limit.
 *
 * A puzzle starts mid-turn, which a turn-start snapshot cannot express: the shadow's game is the same puzzle set up again
 * ({@link ShadowRecovery#BENCH_BUILD}), its objects named by the real game's entity IDs (matched by Forge card number,
 * the same in both games). The shadow therefore knows the hidden cards' places; their identities stay hidden in its
 * observations and searches as usual.
 *
 * <pre>PuzzleBench &lt;puzzle dir&gt; &lt;out dir&gt; --multiplier M [--per-candidate 12] [--seed-base 9840000] [--only a.pzl,b.pzl]
 *   [--from N --to N] [--per-jvm N] [--classify-only]</pre>
 * <p>{@code --per-jvm N}: at most N puzzles in this JVM, then exit code 3 (more left; the caller starts a new JVM, the
 * results file resumes). Also exit 3 right after a puzzle that hit the safeguard: its game thread cannot be stopped and
 * would keep searching beside the next puzzles. A JVM per few puzzles also bounds native memory (12-18: one JVM grew to
 * 11.8 GB private over about 90 puzzles).
 * Writes {@code puzzles.tsv} (classification, every puzzle) and {@code results-<M>x.tsv} (one row per puzzle run, appended
 * as each finishes; a puzzle already in the file is skipped, so a stopped run resumes).
 */
public final class PuzzleBench {
    private PuzzleBench() {
    }

    /** One puzzle file: its metadata, state lines and what the benchmark needs to know of it. */
    static final class Puzzle {
        final String file;
        final Map<String, String> meta = new LinkedHashMap<>();
        final List<String> state = new ArrayList<>();
        final Map<String, String> stateKeys = new LinkedHashMap<>();
        /** Non-token cards by owner seat (0: the human, 1: the AI), name -> count; and sideboards. */
        final List<Map<String, Integer>> cards = List.of(new TreeMap<>(), new TreeMap<>());
        final List<Map<String, Integer>> sideboards = List.of(new TreeMap<>(), new TreeMap<>());
        int tokens;
        String excluded = "";

        Puzzle(String file) {
            this.file = file;
        }

        String goal() {
            return meta.getOrDefault("goal", "").trim().toLowerCase(Locale.ROOT);
        }

        int turns() {
            try {
                return Integer.parseInt(meta.getOrDefault("turns", "").trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        /** The state's value for a player key ({@code hand}, {@code library}, ...), human/p0 or ai/p1. */
        String zone(int seat, String zone) {
            String v = stateKeys.get((seat == 0 ? "human" : "ai") + zone);
            return v != null ? v : stateKeys.getOrDefault("p" + seat + zone, "");
        }

        int count(int seat, String zone) {
            String v = zone(seat, zone).trim();
            return v.isEmpty() ? 0 : v.split(";").length;
        }

        int seatOf(String who) {
            String w = who.trim().toLowerCase(Locale.ROOT);
            return w.equals("human") || w.equals("p0") ? 0 : 1;
        }

        int active() {
            return seatOf(stateKeys.getOrDefault("activeplayer", "human"));
        }

        String phase() {
            return stateKeys.getOrDefault("activephase", "main1").trim().toLowerCase(Locale.ROOT);
        }

        int startTurn() {
            try {
                return Integer.parseInt(stateKeys.getOrDefault("turn", "1").trim());
            } catch (NumberFormatException e) {
                return 1;
            }
        }

        int cardCount() {
            int n = tokens;
            for (Map<String, Integer> m : cards) {
                for (int c : m.values()) {
                    n += c;
                }
            }
            return n;
        }

        /** Hidden from seat 0 at the start: the AI's hand and both libraries (their order). */
        String hidden() {
            int hand = count(1, "hand");
            int lib0 = count(0, "library");
            int lib1 = count(1, "library");
            return hand + lib0 + lib1 == 0 ? "none" : "oppHand=" + hand + " ownLib=" + lib0 + " oppLib=" + lib1;
        }
    }

    static Puzzle read(Path file) throws IOException {
        Puzzle p = new Puzzle(file.getFileName().toString());
        String section = "";
        for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = raw.replace("﻿", "").strip(); // a byte order mark
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length() - 1).trim().toLowerCase(Locale.ROOT);
                continue;
            }
            if (section.equals("metadata")) {
                int c = line.indexOf(':');
                if (c > 0) {
                    p.meta.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
                }
            } else if (section.equals("state")) {
                p.state.add(line);
                int e = line.indexOf('=');
                if (e > 0) {
                    p.stateKeys.put(line.substring(0, e).trim().toLowerCase(Locale.ROOT), line.substring(e + 1).trim());
                }
            }
        }
        for (int seat = 0; seat < 2; seat++) {
            for (String zone : List.of("hand", "library", "battlefield", "graveyard", "exile", "command", "precast", "sideboard")) {
                String v = p.zone(seat, zone);
                if (v.isBlank()) {
                    continue;
                }
                for (String spec : v.split(";")) {
                    String[] parts = spec.split("\\|");
                    String name = parts[0].trim();
                    if (name.isEmpty()) {
                        continue;
                    }
                    boolean token = name.regionMatches(true, 0, "t:", 0, 2);
                    if (name.contains("->")) {
                        name = name.substring(0, name.lastIndexOf("->")).trim(); // a precast spell's target
                    }
                    name = name.replace('^', ','); // GameState writes a name's commas as ^
                    int owner = seat;
                    for (int i = 1; i < parts.length; i++) {
                        String opt = parts[i].trim();
                        if (opt.equalsIgnoreCase("IsToken")) {
                            token = true;
                        } else if (opt.regionMatches(true, 0, "Owner:", 0, 6)) {
                            owner = p.seatOf(opt.substring(6));
                        }
                    }
                    if (zone.equals("precast")) {
                        name = name.contains(":") ? name.substring(0, name.indexOf(':')) : name; // "Card:ability"
                    }
                    if (token) {
                        p.tokens++;
                    } else {
                        (zone.equals("sideboard") ? p.sideboards : p.cards).get(owner).merge(name, 1, Integer::sum);
                    }
                }
            }
        }
        p.excluded = exclusion(p);
        return p;
    }

    /** Why the benchmark leaves a puzzle out, or "" (docs/puzzle-bench.md, exclusions). */
    static String exclusion(Puzzle p) {
        String goal = p.goal();
        if (!goal.equals("win") && !goal.equals("win before opponent's next turn")) {
            return "goal '" + goal + "' (only win goals are judged)";
        }
        if ("true".equalsIgnoreCase(p.meta.getOrDefault("humancontrol", ""))) {
            return "HumanControl: the human controls the AI seat";
        }
        if (p.meta.containsKey("hidegoal") && "true".equalsIgnoreCase(p.meta.get("hidegoal"))) {
            return "HideGoal: a practice game, not a puzzle";
        }
        int turns = p.turns();
        if (turns < 1 || turns > 3) {
            return "turn limit " + p.meta.getOrDefault("turns", "?") + " (1 to 3 judged)";
        }
        return "";
    }

    /**
     * The last turn of the puzzle: Turns counted from the start turn (Forge's goal effect counts game turns from 1, so a
     * puzzle starting on turn 2 with "Turns:1, win this turn" never loses there; the descriptions mean this turn).
     */
    static int lastTurn(Puzzle p) {
        return p.startTurn() + p.turns() - 1 + (p.phase().equals("cleanup") ? 1 : 0);
    }

    /** Cards of the puzzle Forge or our card table does not know ("" when all are known). */
    static String unknownCards(Puzzle p, CardKeys keys) {
        List<String> out = new ArrayList<>();
        for (int seat = 0; seat < 2; seat++) {
            for (String name : p.cards.get(seat).keySet()) {
                PaperCard pc = paper(name);
                if (pc == null) {
                    out.add(name + " (no Forge card)");
                } else if (keys.oracleIdByName(pc.getName()) == null) {
                    out.add(name + " (no oracle_id)");
                }
            }
        }
        return String.join(", ", out);
    }

    static PaperCard paper(String name) {
        PaperCard pc = StaticData.instance().getCommonCards().getCard(name);
        return pc != null ? pc : StaticData.instance().getVariantCards().getCard(name);
    }

    /** The puzzle's match: each seat's registered deck holds its puzzle cards (what the observations' deck lists show). */
    static Match match(Puzzle p, String matchId) {
        GameRules rules = new GameRules(GameType.Constructed);
        rules.setGamesPerMatch(3);
        List<RegisteredPlayer> players = new ArrayList<>();
        for (int seat = 0; seat < 2; seat++) {
            Deck deck = new Deck(p.file + "-" + seat);
            p.cards.get(seat).forEach((name, n) -> {
                PaperCard pc = paper(name);
                if (pc != null) {
                    deck.getMain().add(pc, n);
                }
            });
            p.sideboards.get(seat).forEach((name, n) -> {
                PaperCard pc = paper(name);
                if (pc != null) {
                    deck.getOrCreate(DeckSection.Sideboard).add(pc, n);
                }
            });
            RegisteredPlayer rp = new RegisteredPlayer(deck);
            rp.setPlayer(new AgentLobbyPlayer("seat" + seat));
            players.add(rp);
        }
        return new Match(rules, players, matchId);
    }

    /** The puzzle set up in a new game (on a thread whose name starts with "Game"); real and shadow both. */
    static Game setUp(Puzzle p, Match match) {
        Game game = GameCreation.createGame(match);
        game.setNoGUIUser();
        game.AI_TIMEOUT = 600; // reproducible: Forge AI's wall-clock limit off (a safeguard only)
        game.setAge(forge.game.GameStage.Play);
        game.setStartingPlayer(game.getPlayers().get(p.active()));
        for (Player pl : game.getPlayers()) {
            pl.setStartingHandSize(7);
            pl.setMaxHandSize(7); // as Forge's puzzle mode
        }
        GameState state = new GameState();
        state.parse(p.state);
        ForgeLogNoise.whileApplyingSnapshot(() -> state.applyToGame(game));
        return game;
    }

    /** The game's objects as the session names them (EntityIds.allCards: Forge's effect cards in the command zone are not objects). */
    static List<Card> allCards(Game game) {
        List<Card> out = new ArrayList<>();
        for (Player pl : game.getRegisteredPlayers()) {
            for (ZoneType z : List.of(ZoneType.Hand, ZoneType.Library, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile,
                    ZoneType.Command, ZoneType.Sideboard)) {
                for (Card c : pl.getCardsIn(z)) {
                    if (z != ZoneType.Command || !c.isImmutable() || c.isEmblem()) {
                        out.add(c);
                    }
                }
            }
        }
        game.getStackZone().getCards().forEach(out::add);
        return out;
    }

    /** A failed puzzle's stack in the log: the top frames, and for a deep recursion the frames that repeat. */
    static void printStack(String file, Throwable e) {
        StackTraceElement[] st = e.getStackTrace();
        StringBuilder sb = new StringBuilder("puzzle-bench " + file + " failure: " + e + "\n");
        int top = Math.min(st.length, 40);
        for (int i = 0; i < top; i++) {
            sb.append("    at ").append(st[i]).append('\n');
        }
        if (st.length > top) {
            sb.append("    ... ").append(st.length - top).append(" more; the bottom:\n");
            for (int i = Math.max(top, st.length - 40); i < st.length; i++) {
                sb.append("    at ").append(st[i]).append('\n');
            }
        }
        for (Throwable c = e.getCause(); c != null && c != c.getCause(); c = c.getCause()) {
            sb.append("  caused by ").append(c).append('\n');
            for (StackTraceElement f : java.util.Arrays.copyOf(c.getStackTrace(), Math.min(c.getStackTrace().length, 25))) {
                sb.append("    at ").append(f).append('\n');
            }
        }
        System.out.print(sb);
    }

    /**
     * {@code -Dmagicdosa.puzzleBench.captureRejects=true} (diagnosis only): the session logs to a sink that keeps the
     * decisions the engine refused or that fell back, printed after the puzzle (request type and constraints, the chosen
     * candidates, the engine decision, the reason). Off by default: a logging session also records the hidden state at
     * the game end, which nothing else here needs.
     */
    static final boolean CAPTURE_REJECTS = Boolean.getBoolean("magicdosa.puzzleBench.captureRejects");

    static void captureReject(magicdosa.protocol.v1.LogRecord rec, List<String> out) {
        if (!rec.hasDecision()) {
            return;
        }
        var d = rec.getDecision();
        boolean fell = d.getDecider() == Decider.DECIDER_UNINTENDED_FALLBACK;
        if (!fell && d.getRejection().isEmpty()) {
            return;
        }
        DecisionRequest req = d.getRequest();
        StringBuilder sb = new StringBuilder(fell ? "FALLBACK " + d.getFallbackReason() : "REFUSED " + d.getRejection());
        sb.append(" | ").append(d.getEngineDecision()).append(" | ").append(req.getType()).append(" constraints ")
            .append(com.google.protobuf.TextFormat.shortDebugString(req.getConstraints())).append(" candidates ")
            .append(req.getCandidatesCount());
        if (d.hasResponse()) {
            sb.append(" | chosen ").append(d.getResponse().getChosenList());
            for (int i : d.getResponse().getChosenList()) {
                if (i >= 0 && i < req.getCandidatesCount()) {
                    String c = com.google.protobuf.TextFormat.shortDebugString(req.getCandidates(i));
                    sb.append(" [").append(c.length() > 300 ? c.substring(0, 300) + "..." : c).append(']');
                }
            }
            if (d.getResponse().getStepsCount() > 0) {
                sb.append(" decider ").append(d.getResponse().getSteps(0).getDecider());
            }
        } else {
            sb.append(" | no response");
        }
        out.add(sb.toString().replace('\n', ' '));
    }

    /** One puzzle's outcome. */
    static final class Outcome {
        String status = "";       // solved, failed (lost or turn limit), invalid, setup-error
        String detail = "";
        int requests, searched, skipped, delegated, singles, fallbacks, shadowErrors, recoveries, gaps;
        long simulations, nodes, cpuMs, wallMs;
        double depthSum;          // tree depth (SearchRun.depth_mean) weighted by each search's simulations
        int depthMax, actions;
        // failure classes (measurement only, IsMcts.ROOT_WINS): searches where a simulation reached a seat-0 win inside the
        // tree / only after leaving it; of those, the searches whose chosen first move had no such win
        int winTree, winAfter, missedTree, missedAfter;    // actions: seat 0's chosen land plays, spells, activations and attackers
        long oovLookups;
        int oovValues, unmappedAbilities;
        int endTurn;
        String endPhase = "";
        boolean hung;              // the game thread outlived the safeguard or the memory guard
        long memoryLimit;          // private MB when the memory guard ended the puzzle, else 0
        long privateMb0, peakPrivateMb; // the process's private memory at the start and its peak (the log line)
    }

    /** Counts one search's wins for the failure classes and prints the searches whose chosen first move had none. */
    static void rootWins(Outcome out, DecisionRequest req, DecisionStep first, magicdosa.agent.search.IsMcts.RootWins w, String file) {
        if (w == null || !first.getMethod().hasRan()) {
            return;
        }
        long tree = 0, after = 0;
        for (long[] a : w.byArm().values()) {
            tree += a[1];
            after += a[2];
        }
        if (tree + after == 0) {
            return;
        }
        String chosen = first.getChosen() < w.rootActions().size() && first.getCandidatesCount() == w.rootActions().size()
            ? w.rootActions().get(first.getChosen()) : null;
        long[] mine = chosen == null ? null : w.byArm().get(w.arms().getOrDefault(chosen, chosen));
        boolean missed;
        if (tree > 0) {
            out.winTree++;
            missed = mine == null || mine[1] == 0;
            if (missed) {
                out.missedTree++;
            }
        } else {
            out.winAfter++;
            missed = mine == null || mine[2] == 0;
            if (missed) {
                out.missedAfter++;
            }
        }
        if (missed) {
            StringBuilder b = new StringBuilder("puzzle-bench win-missed " + file + " " + req.getType().name().replace("DECISION_TYPE_", "")
                + " turn " + req.getObservation().getGame().getTurn() + " " + req.getObservation().getGame().getStep()
                + ": chose " + (chosen == null ? "?" : chosen) + " (n=" + (mine == null ? 0 : mine[0]) + ")");
            w.byArm().forEach((a, c) -> {
                if (c[1] + c[2] > 0) {
                    b.append(" | win arm ").append(a).append(" n=").append(c[0]).append(" tree=").append(c[1]).append(" after=").append(c[2]);
                }
            });
            System.out.println(b);
        }
    }

    /** Solution steps in one answer: land plays, spells, activated abilities and declared attackers its steps chose. */
    static int actions(DecisionRequest req, DecisionResponse resp) {
        int n = 0;
        for (DecisionStep step : resp.getStepsList()) {
            int index = step.getChosen();
            if (step.getCandidatesCount() > 0) {
                if (index >= step.getCandidatesCount() || !step.getCandidates(index).hasIndex()) {
                    continue;
                }
                index = step.getCandidates(index).getIndex();
            }
            if (index < req.getCandidatesCount()) {
                magicdosa.protocol.v1.Candidate c = req.getCandidates(index);
                if (c.hasPlayLand() || c.hasCastSpell() || c.hasActivateAbility() || c.hasAttack()) {
                    n++;
                }
            }
        }
        return n;
    }

    /** The in-process agent-core of one puzzle: the live shadow, its answers recorded. */
    private static final class Client implements DecisionClient {
        final CardKeys keys;
        final SearchConfig search;
        final magicdosa.agent.policy.Policy alone;
        LiveShadow shadow;
        final List<DecisionResponse> responses = Collections.synchronizedList(new ArrayList<>());
        final List<DecisionRequest> requests = Collections.synchronizedList(new ArrayList<>()); // parallel to responses
        final List<magicdosa.agent.search.IsMcts.RootWins> wins = Collections.synchronizedList(new ArrayList<>()); // parallel, null: no search
        final List<magicdosa.agent.search.IsMcts.RootWins> searches = Collections.synchronizedList(new ArrayList<>());
        volatile Map<Integer, Long> realIds; // Forge card number -> entity ID, at the start snapshot
        volatile Map<Integer, String> realNames; // Forge card number -> name, at the start snapshot (a later rebuild: tokens gone since)

        Client(CardKeys keys, SearchConfig search, magicdosa.agent.policy.Policy alone) {
            this.keys = keys;
            this.search = search;
            this.alone = alone;
        }

        ForgeGameSession real;
        Game realGame;

        @Override
        public HelloReply hello(Hello hello) {
            shadow = new LiveShadow(hello, 0, keys, alone, search);
            return HelloReply.newBuilder().setAccepted(true).setProtocolVersion(Versions.PROTOCOL)
                .setEncoderVersion(AgentCore.ENCODER_VERSION).setModelVersion(alone.modelVersion()).build();
        }

        @Override
        public void send(AdapterMessage m) throws Exception {
            if (m.hasEvent()) {
                shadow.event(m.getEvent());
            } else if (m.hasSnapshot()) {
                if (realIds == null) {
                    // on the real game's thread: its IDs as the snapshot names them
                    Map<Integer, Long> ids = new HashMap<>();
                    Map<Integer, String> names = new HashMap<>();
                    for (Card c : allCards(realGame)) {
                        long id = real.idOf(c);
                        if (id != 0) {
                            ids.put(c.getId(), id);
                            names.put(c.getId(), c.getName());
                        }
                    }
                    realNames = names;
                    realIds = ids;
                }
                shadow.snapshot(m.getSnapshot());
            } else if (m.hasGameOver()) {
                shadow.gameOver(m.getGameOver());
            }
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) throws Exception {
            searches.clear();
            DecisionResponse out = shadow.decide(r);
            synchronized (responses) {
                requests.add(r);
                responses.add(out);
                wins.add(searches.isEmpty() ? null : searches.get(searches.size() - 1));
            }
            return out;
        }
    }

    /** The shadow's game: the puzzle set up again, its cards named by the real game's IDs. */
    static SnapshotBuilder.Result shadowBuild(Puzzle p, Client client, TurnStartSnapshot s) {
        Match match = match(p, s.getObservation().getMatch().getMatchId() + "-shadow");
        Game game = setUp(p, match);
        Map<Integer, Long> real = client.realIds;
        Map<Card, Long> ids = new HashMap<>();
        List<String> gaps = new ArrayList<>();
        Map<Integer, String> realNames = client.realNames == null ? Map.of() : client.realNames;
        long max = 0;
        for (Card c : allCards(game)) {
            Long id = real == null ? null : real.get(c.getId());
            if (id == null) {
                if (c.isInZone(ZoneType.Sideboard)) {
                    continue; // outside the game (a Lesson to learn): the session names it when it comes in
                }
                gaps.add("shadow card " + c.getId() + " " + c.getName() + " has no real ID");
                continue;
            }
            if (!c.getName().equals(realNames.get(c.getId()))) {
                gaps.add("card " + c.getId() + ": shadow " + c.getName() + ", real " + realNames.get(c.getId()));
            }
            ids.put(c, id);
            max = Math.max(max, id);
        }
        for (var g : s.getObservation().getObjectsList()) {
            max = Math.max(max, g.getId());
        }
        return new SnapshotBuilder.Result(game, match, ids, new HashMap<>(), max + 1, gaps);
    }

    static Outcome run(Puzzle p, long seed, CardKeys keys, SearchConfig search, magicdosa.agent.policy.Policy alone, Vocab vocab) throws Exception {
        Outcome out = new Outcome();
        Client client = new Client(keys, search, alone);
        ShadowRecovery.BENCH_BUILD = s -> shadowBuild(p, client, s);
        magicdosa.agent.search.IsMcts.ROOT_WINS = client.searches::add; // measurement only
        com.sun.management.OperatingSystemMXBean os =
            (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        long cpu0 = os.getProcessCpuTime();
        long wall0 = System.nanoTime();
        long oov0 = vocab.oovCount();
        Set<String> oovBefore = vocab.oovValues().keySet();
        int unmapped0 = keys.unmapped().size();
        String matchId = "pzl-" + p.file.replace(".pzl", "");
        Throwable[] failure = {null};
        boolean[] won = {false};
        boolean[] setUpDone = {false};
        String[] end = {""};
        ForgeGameSession[] sessionOut = {null};
        List<String> captured = Collections.synchronizedList(new ArrayList<>());
        LogSink capture = rec -> captureReject(rec, captured);
        Thread t = new Thread(() -> {
            try {
                ForgeRandom.install();
                ForgeRandom.seed(seed);
                Match match = match(p, matchId);
                Game game = setUp(p, match);
                setUpDone[0] = true;
                List<Deck> decks = new ArrayList<>();
                match.getPlayers().forEach(rp -> decks.add(rp.getDeck()));
                ForgeGameSession session = new ForgeGameSession(game, matchId, 1, decks, new int[] {0, 0}, Set.of(0), client, keys,
                    CAPTURE_REJECTS ? capture : LogSink.DISCARD, Mode.MODE_TRAINING, seed);
                sessionOut[0] = session;
                client.real = session;
                client.realGame = game;
                List<String> kinds = new ArrayList<>();
                for (Player pl : game.getRegisteredPlayers()) {
                    if (game.getRegisteredPlayers().indexOf(pl) == 0) {
                        pl.dangerouslySetController(new AgentPlayerController(game, pl, pl.getLobbyPlayer(), session));
                        kinds.add("agent");
                    } else {
                        pl.dangerouslySetController(new ObservedAiController(game, pl, pl.getLobbyPlayer(), session));
                        kinds.add("forge-ai");
                    }
                }
                session.start("puzzle-bench", kinds, seed);
                session.snapshotNow();
                Player me = game.getRegisteredPlayers().get(0);
                Player them = game.getRegisteredPlayers().get(1);
                int limit = lastTurn(p);
                boolean beforeTheirTurn = p.goal().equals("win before opponent's next turn");
                int startTurn = game.getPhaseHandler().getTurn();
                var ph = game.getPhaseHandler();
                while (!game.isGameOver()) {
                    ph.mainLoopStep();
                    if (game.isGameOver()) {
                        break;
                    }
                    if (beforeTheirTurn) {
                        if (ph.getTurn() > startTurn && ph.getPlayerTurn() == them) {
                            end[0] = "opponent's next turn";
                            break;
                        }
                    } else if (ph.getTurn() > limit || ph.getTurn() == limit && ph.getPhase() == PhaseType.CLEANUP) {
                        end[0] = "turn limit";
                        break;
                    }
                }
                if (game.isGameOver()) {
                    won[0] = !me.hasLost() && them.hasLost();
                    end[0] = won[0] ? "won" : me.hasLost() ? "lost" : "game over, no winner";
                    session.finish();
                }
                out.endTurn = ph.getTurn();
                out.endPhase = String.valueOf(ph.getPhase());
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "Game-puzzle-" + p.file);
        t.setDaemon(true);
        t.start();
        // a hang safeguard and a memory guard, never a budget: the process's private memory (committed virtual memory,
        // Windows private bytes) is looked at every few seconds; past the limit the puzzle ends as "memory limit" and
        // the JVM exits after its row (12-18: bench JVMs grew to 7-12 GB private with a 3 GB heap)
        long safetyMs = Long.getLong("magicdosa.puzzleBench.safetyMs", 1_800_000L);
        long limitMb = Long.getLong("magicdosa.puzzleBench.privateLimitMb", 5_120L);
        long until = System.currentTimeMillis() + safetyMs;
        long privateMb0 = os.getCommittedVirtualMemorySize() >> 20;
        while (t.isAlive() && System.currentTimeMillis() < until) {
            t.join(Math.min(5_000L, Math.max(1L, until - System.currentTimeMillis())));
            long mb = os.getCommittedVirtualMemorySize() >> 20;
            out.peakPrivateMb = Math.max(out.peakPrivateMb, mb);
            if (mb > limitMb) {
                out.memoryLimit = mb;
                break;
            }
        }
        out.peakPrivateMb = Math.max(out.peakPrivateMb, os.getCommittedVirtualMemorySize() >> 20);
        out.privateMb0 = privateMb0;
        ShadowGame.Result r = client.shadow == null ? null : client.shadow.stopAndResult();
        LiveShadow.Stats st = client.shadow == null ? null : client.shadow.stats();
        ShadowRecovery.BENCH_BUILD = null;
        magicdosa.agent.search.IsMcts.ROOT_WINS = null;
        out.cpuMs = (os.getProcessCpuTime() - cpu0) / 1_000_000;
        out.wallMs = (System.nanoTime() - wall0) / 1_000_000;
        out.oovLookups = vocab.oovCount() - oov0;
        Set<String> oovNew = new java.util.HashSet<>(vocab.oovValues().keySet());
        oovNew.removeAll(oovBefore);
        out.oovValues = oovNew.size();
        out.unmappedAbilities = keys.unmapped().size() - unmapped0;
        synchronized (client.responses) {
            for (int k = 0; k < client.responses.size(); k++) {
                DecisionResponse resp = client.responses.get(k);
                out.requests++;
                if (resp.getStepsCount() == 0) {
                    continue;
                }
                DecisionStep first = resp.getSteps(0);
                out.actions += actions(client.requests.get(k), resp);
                rootWins(out, client.requests.get(k), first, client.wins.get(k), p.file);
                if (first.getDecider() == Decider.DECIDER_INTENDED_DELEGATION) {
                    out.delegated++;
                } else if (first.getMethod().hasRan()) {
                    out.searched++;
                    out.simulations += first.getMethod().getRan().getSimulations();
                    out.nodes += first.getMethod().getRan().getNodes();
                    out.depthSum += (double) first.getMethod().getRan().getDepthMean() * first.getMethod().getRan().getSimulations();
                    out.depthMax = Math.max(out.depthMax, first.getMethod().getRan().getDepthMax());
                } else if (first.getMethod().hasSkipped()) {
                    if (first.getMethod().getSkipped() == magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SINGLE_CANDIDATE) {
                        out.singles++;
                    } else {
                        out.skipped++;
                    }
                }
            }
        }
        if (sessionOut[0] != null) {
            out.fallbacks = sessionOut[0].stats().fallbacks().size();
        }
        if (st != null) {
            out.shadowErrors = st.shadowErrors;
        }
        if (r != null) {
            out.recoveries = r.recoveries1 + r.recoveries2 + r.recoveries3;
            out.gaps = r.gaps.size();
        }
        List<String> invalid = new ArrayList<>();
        if (failure[0] != null) {
            invalid.add("error " + failure[0]);
            printStack(p.file, failure[0]);
        }
        if (out.memoryLimit > 0) {
            out.hung = true;
            invalid.add("memory limit (private " + out.memoryLimit + " MB)");
        } else if (t.isAlive()) {
            out.hung = true;
            invalid.add("did not finish within the safeguard");
        }
        if (!captured.isEmpty()) {
            System.out.println("puzzle-bench " + p.file + " refused answers and fallbacks:");
            captured.forEach(c -> System.out.println("    " + c));
        }
        if (out.fallbacks > 0) {
            invalid.add("unintended fallbacks " + out.fallbacks + " (" + sessionOut[0].stats().fallbacks().get(0) + ")");
        }
        if (out.shadowErrors > 0) {
            invalid.add("shadow errors " + out.shadowErrors + " (" + client.shadow.shadowErrorLine() + ")");
        }
        if (out.gaps > 0) {
            invalid.add("shadow build gaps " + r.gaps);
        }
        if (failure[0] != null && !setUpDone[0]) {
            // Forge's own puzzle setup (GameState) threw: the puzzle cannot be played here, not a defect of ours
            out.status = "setup-error";
            out.detail = ("Forge puzzle setup: " + failure[0]).replace('\t', ' ').replace('\n', ' ');
        } else if (invalid.isEmpty()) {
            out.status = won[0] ? "solved" : "failed";
            out.detail = end[0];
        } else {
            out.status = "invalid";
            out.detail = String.join("; ", invalid).replace('\t', ' ').replace('\n', ' ');
            if (out.detail.length() > 600) {
                out.detail = out.detail.substring(0, 600);
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Path outDir = Path.of(args[1]);
        int multiplier = 1;
        int perCandidate = 12;
        long seedBase = 9_840_000L;
        Set<String> only = null;
        int from = 0;
        int to = Integer.MAX_VALUE;
        int perJvm = Integer.MAX_VALUE;
        boolean classifyOnly = false;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--multiplier" -> multiplier = Integer.parseInt(args[++i]);
                case "--per-candidate" -> perCandidate = Integer.parseInt(args[++i]);
                case "--seed-base" -> seedBase = Long.parseLong(args[++i]);
                case "--only" -> only = Set.of(args[++i].split(","));
                case "--from" -> from = Integer.parseInt(args[++i]);
                case "--to" -> to = Integer.parseInt(args[++i]);
                case "--per-jvm" -> perJvm = Integer.parseInt(args[++i]);
                case "--classify-only" -> classifyOnly = true;
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        Files.createDirectories(outDir);
        CardKeys keys = magicdosa.agent.ForgeTestSetup.keys();
        List<Path> files = new ArrayList<>();
        try (var s = Files.list(dir)) {
            s.filter(f -> f.toString().endsWith(".pzl")).sorted().forEach(files::add);
        }
        List<Puzzle> puzzles = new ArrayList<>();
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(outDir.resolve("puzzles.tsv"), StandardCharsets.UTF_8))) {
            w.println("index\tfile\tname\tdifficulty\tgoal\tturns\tstart_turn\tactive\tphase\tcards\ttokens\thidden\tincluded\texclusion");
            for (int i = 0; i < files.size(); i++) {
                Puzzle p = read(files.get(i));
                if (p.excluded.isEmpty()) {
                    String unknown = unknownCards(p, keys);
                    if (!unknown.isEmpty()) {
                        p.excluded = "unknown cards: " + unknown;
                    }
                }
                puzzles.add(p);
                w.println(i + "\t" + p.file + "\t" + p.meta.getOrDefault("name", "") + "\t" + p.meta.getOrDefault("difficulty", "")
                    + "\t" + p.goal() + "\t" + p.turns() + "\t" + p.startTurn() + "\t" + p.active() + "\t" + p.phase() + "\t"
                    + p.cardCount() + "\t" + p.tokens + "\t" + p.hidden() + "\t" + (p.excluded.isEmpty() ? "yes" : "no") + "\t"
                    + p.excluded);
            }
        }
        if (classifyOnly) {
            return;
        }
        // the leaf model (prior and leaf value); "none": the model-free baseline (uniform prior, Forge's static leaf score)
        String model = System.getProperty("magicdosa.search.leafModel", "");
        if (model.isEmpty()) {
            throw new IllegalArgumentException("-Dmagicdosa.search.leafModel=<model.onnx> or =none is required");
        }
        Vocab vocab = Vocab.load();
        magicdosa.agent.policy.Policy alone;
        if (model.equals("none")) {
            LeafNetwork.use(null, "");
            alone = new magicdosa.agent.policy.RandomPolicy();
        } else {
            OnnxEvaluator net = new OnnxEvaluator(Path.of(model), new Encoder(vocab));
            LeafNetwork.use(net, Path.of(model).getFileName().toString());
            alone = new NetworkPolicy(net, Path.of(model).getFileName().toString());
        }
        SearchConfig search = SearchConfig.fromSystemProperties(1).perCandidate(perCandidate, multiplier);
        Path results = outDir.resolve("results-" + multiplier + "x.tsv");
        Set<String> done = new java.util.HashSet<>();
        if (Files.exists(results)) {
            for (String line : Files.readAllLines(results, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t");
                if (f.length > 1 && !f[0].equals("index")) {
                    done.add(f[1]);
                }
            }
        } else {
            Files.writeString(results, "index\tfile\tseed\tstatus\tdetail\trequests\tsearched\tsimulations\tnodes\tskipped\tsingle"
                + "\tdelegated\tfallbacks\tshadow_errors\trecoveries\tgaps\toov_lookups\toov_values\tunmapped_abilities\tend_turn"
                + "\tend_phase\tcpu_ms\twall_ms\tdepth_mean\tdepth_max\tactions\twin_tree\twin_after\tmissed_tree\tmissed_after\n", StandardCharsets.UTF_8);
        }
        System.out.println("puzzle-bench: " + search + " model " + model + " multiplier " + multiplier);
        int ran = 0;
        for (int i = 0; i < puzzles.size(); i++) {
            Puzzle p = puzzles.get(i);
            if (!p.excluded.isEmpty() || done.contains(p.file) || i < from || i > to || only != null && !only.contains(p.file)) {
                continue;
            }
            if (ran == perJvm) {
                System.out.println("puzzle-bench: " + ran + " puzzles in this JVM, more left");
                System.exit(3);
            }
            ran++;
            long seed = seedBase + i;
            Outcome o = run(p, seed, keys, search, alone, vocab);
            String row = i + "\t" + p.file + "\t" + seed + "\t" + o.status + "\t" + o.detail + "\t" + o.requests + "\t" + o.searched + "\t"
                + o.simulations + "\t" + o.nodes + "\t" + o.skipped + "\t" + o.singles + "\t" + o.delegated + "\t" + o.fallbacks + "\t"
                + o.shadowErrors + "\t" + o.recoveries + "\t" + o.gaps + "\t" + o.oovLookups + "\t" + o.oovValues + "\t"
                + o.unmappedAbilities + "\t" + o.endTurn + "\t" + o.endPhase + "\t" + o.cpuMs + "\t" + o.wallMs + "\t"
                + String.format(java.util.Locale.ROOT, "%.3f", o.simulations == 0 ? 0 : o.depthSum / o.simulations) + "\t" + o.depthMax
                + "\t" + o.actions + "\t" + o.winTree + "\t" + o.winAfter + "\t" + o.missedTree + "\t" + o.missedAfter + "\n";
            Files.writeString(results, row, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            System.out.println("puzzle-bench " + i + " " + p.file + ": " + o.status + " (" + o.detail + ") searched=" + o.searched
                + " sims=" + o.simulations + " cpu=" + o.cpuMs + "ms private=" + o.privateMb0 + "->" + o.peakPrivateMb + "MB");
            if (o.hung) {
                System.out.println("puzzle-bench: " + p.file + " hit the safeguard or the memory guard; a new JVM goes on");
                System.out.flush();
                Runtime.getRuntime().halt(3); // the hung game thread would keep running
            }
        }
        System.out.println("puzzle-bench: done");
        System.exit(0);
    }
}
