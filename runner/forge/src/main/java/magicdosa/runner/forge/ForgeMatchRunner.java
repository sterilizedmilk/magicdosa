package magicdosa.runner.forge;

import magicdosa.adapter.forge.AgentLobbyPlayer;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.DecisionStats;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.MatchClock;
import magicdosa.adapter.forge.ObservedAiController;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.protocol.v1.GameAborted;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.Mode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Plays one Bo3 match of real Forge games with agent-core deciding for {@code agentSeats} and Forge AI for the other
 * seats (design: forge-adapter 설계). Forge must be initialized (headless, FModel) and the working directory must be
 * forge/forge-gui.
 */
public final class ForgeMatchRunner {
    /** What a match produced. */
    public record Result(int[] gamesWon, int games, DecisionStats stats, List<String> logDigests, List<GameOver> overs) {}

    /**
     * A match that stopped before its end (agent-core gone, an exception in a game). Each game's log still ends with
     * its last record: {@code ended} holds the games Forge ended (their game-over records are written, even when
     * agent-core could not be told), {@code aborted} the game that stopped mid-play (a {@code GameAborted} record), if
     * any. The match has no result, so callers leave all of its games out of the win totals and count them here.
     */
    public static final class MatchFailed extends Exception {
        private final String matchId;
        private final List<GameOver> ended;
        private final GameAborted aborted;

        MatchFailed(String matchId, List<GameOver> ended, GameAborted aborted, Throwable cause) {
            super("match " + matchId + " failed after " + ended.size() + " ended game(s)"
                + (aborted == null ? "" : ", game aborted in turn " + aborted.getTurns()) + ": "
                + ForgeGameSession.causeText(cause), cause);
            this.matchId = matchId;
            this.ended = List.copyOf(ended);
            this.aborted = aborted;
        }

        public String matchId() {
            return matchId;
        }

        public List<GameOver> ended() {
            return ended;
        }

        /** The game that stopped before it ended, or null. */
        public GameAborted aborted() {
            return aborted;
        }
    }

    private final DecisionClient client;
    private final CardKeys keys;
    private final Mode mode;
    /**
     * The engine version written into game logs and shards: the pinned Forge commit (upstream master 6c75e33 plus the
     * local per-game ID patch, forge-patches/).
     */
    public static final String ENGINE = "forge@bb13cb2";
    private final String engineVersion;

    private final boolean reproducible;
    /** Forge AI seats that play with Forge's Flat Monte Carlo on (per-player override, Forge's FLAT_MC_* defaults). */
    private Set<Integer> flatMonteCarloSeats = Set.of();
    private int[] forcedMulligans;
    private String flatMonteCarloSettings;
    /** Called with each game before it starts (test harnesses). */
    private java.util.function.BiConsumer<Game, ForgeGameSession> onGame = (g, s) -> { };

    /**
     * @param reproducible regression runs: Forge AI gets a long wall-clock timeout so that load does not change its
     *                     decisions (the training path keeps Forge's default)
     */
    public ForgeMatchRunner(DecisionClient client, CardKeys keys, Mode mode, String engineVersion, boolean reproducible) {
        this.client = client;
        this.keys = keys;
        this.mode = mode;
        this.engineVersion = engineVersion;
        this.reproducible = reproducible;
        ForgeRandom.install();
    }

    /**
     * Seats whose Forge AI (not agent seats) plays with Flat Monte Carlo for the next matches. Our games come from
     * {@code GameCreation}, which leaves {@code Game.AI_FLAT_MONTE_CARLO} false (Forge's {@code HostedMatch} would set it
     * from a preference), so without this every Forge AI plays without it. The switch is
     * {@code AiController.setFlatMonteCarloOverride(true)} on that player only; its settings stay the AI profile's.
     */
    /** The next matches' handicap: mulligans each seat must take (index = seat; null: none), 2026-12-17 measurement. */
    public ForgeMatchRunner forcedMulligans(int[] perSeat) {
        this.forcedMulligans = perSeat;
        return this;
    }

    public ForgeMatchRunner flatMonteCarloSeats(Set<Integer> seats) {
        this.flatMonteCarloSeats = java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(seats)); // seat order
        return this;
    }

    /** The FLAT_MC_* settings of the first Forge AI that played with Flat Monte Carlo, or null if none did. */
    public String flatMonteCarloSettings() {
        return flatMonteCarloSettings;
    }

    static String flatMonteCarloSettings(forge.ai.AiController ai) {
        // our lobby players carry no AI profile file, so these are Forge's AiProps defaults unless a profile sets them
        List<String> parts = new ArrayList<>();
        for (forge.ai.AiProps p : forge.ai.AiProps.values()) {
            if (p.name().startsWith("FLAT_MC_")) {
                parts.add(p.name() + "=" + ai.getProperty(p));
            }
        }
        return String.join(", ", parts);
    }

    private java.util.function.Supplier<MatchClock> matchClock = MatchClock::standard;

    /** The clock of each match ({@link MatchClock#standard()} by default; a supplier of null: no clock). */
    public ForgeMatchRunner matchClock(java.util.function.Supplier<MatchClock> clock) {
        this.matchClock = clock;
        return this;
    }

    public ForgeMatchRunner onGame(java.util.function.BiConsumer<Game, ForgeGameSession> hook) {
        this.onGame = hook;
        return this;
    }

    /**
     * Plays the match; one gzipped log per game in {@code logDir} (null: no logs).
     *
     * @throws MatchFailed when a game throws; the game's log ends with its game-over or {@code GameAborted} record
     */
    public Result playMatch(String matchId, Deck deck0, Deck deck1, Set<Integer> agentSeats, long seed, Path logDir) throws Exception {
        return playMatch(matchId, deck0, deck1, agentSeats, seed, seed, logDir);
    }

    /**
     * Plays the match with the deal from {@code seed} (Forge's random, log header game_seed) and session seeds
     * {@code sessionKey * 31 + game number} (entity order salt, request seeds): runs give every match its own session
     * key, also when two matches share a deal (paired seeds, leak audit L3).
     */
    public Result playMatch(String matchId, Deck deck0, Deck deck1, Set<Integer> agentSeats, long seed, long sessionKey,
                            Path logDir) throws Exception {
        for (int seat : flatMonteCarloSeats) {
            if (agentSeats.contains(seat)) {
                throw new IllegalArgumentException("Flat Monte Carlo is for Forge AI seats; seat " + seat + " is an agent seat");
            }
        }
        ForgeRandom.seed(seed);
        GameRules rules = new GameRules(GameType.Constructed);
        rules.setGamesPerMatch(3);
        List<RegisteredPlayer> players = new ArrayList<>();
        List<AgentLobbyPlayer> lobbies = new ArrayList<>();
        List<Deck> decks = List.of(deck0, deck1);
        for (int seat = 0; seat < 2; seat++) {
            // Forge changes the registered deck in place when sideboarding: each match plays its own copy
            RegisteredPlayer rp = new RegisteredPlayer(new Deck(decks.get(seat)));
            AgentLobbyPlayer lobby = new AgentLobbyPlayer("seat" + seat);
            lobbies.add(lobby);
            rp.setPlayer(lobby);
            players.add(rp);
        }
        Match match = new Match(rules, players, matchId);
        int[] won = new int[2];
        DecisionStats stats = new DecisionStats();
        List<String> digests = new ArrayList<>();
        List<GameOver> overs = new ArrayList<>();
        Map<Integer, Map<String, Integer>> seenEarlier = new HashMap<>();
        int gameNumber = 0;
        // the match clock (protocol 46, user decision 2026-12-09): once it ran out, no later game is played and the
        // match goes to whoever won more games
        MatchClock clock = matchClock.get();
        while (!match.isMatchOver() && gameNumber < 3 && (clock == null || !clock.expired())) {
            gameNumber++;
            Game game = GameCreation.createGame(match);
            game.setNoGUIUser();
            if (reproducible) {
                game.AI_TIMEOUT = 600;
            }
            try (GameLogWriter log = logDir == null ? GameLogWriter.discard()
                    : GameLogWriter.open(logDir.resolve(matchId + "-g" + gameNumber + ".pb.gz"))) {
                ForgeGameSession session = new ForgeGameSession(game, matchId, gameNumber, decks, won.clone(), agentSeats,
                    client, keys, log, mode, sessionKey * 31 + gameNumber);
                session.forcedMulligans(forcedMulligans);
                session.seenInEarlierGames(seenEarlier);
                session.matchClock(clock);
                session.priorityCheck(CandidateCheck.HOOK);
                for (AgentLobbyPlayer l : lobbies) {
                    l.session(session);
                }
                List<String> kinds = new ArrayList<>();
                for (Player p : game.getRegisteredPlayers()) {
                    int seat = session.seat(p);
                    if (agentSeats.contains(seat)) {
                        p.dangerouslySetController(new AgentPlayerController(game, p, p.getLobbyPlayer(), session));
                        kinds.add("agent");
                    } else {
                        ObservedAiController ai = new ObservedAiController(game, p, p.getLobbyPlayer(), session);
                        if (flatMonteCarloSeats.contains(seat)) {
                            ai.getAi().setFlatMonteCarloOverride(true);
                            if (flatMonteCarloSettings == null) {
                                flatMonteCarloSettings = flatMonteCarloSettings(ai.getAi());
                            }
                        }
                        p.dangerouslySetController(ai);
                        kinds.add(flatMonteCarloSeats.contains(seat) ? "forge-ai-flatmc" : "forge-ai");
                    }
                }
                GameOver over;
                try {
                    session.start(engineVersion, kinds, seed);
                    onGame.accept(game, session);
                    match.startGame(game);
                    over = session.finish();
                } catch (Exception | Error e) {
                    GameAborted aborted = session.abort(e);
                    if (aborted == null) { // finish() logged the game end, then could not tell agent-core
                        overs.add(session.outcome());
                    }
                    throw new MatchFailed(matchId, overs, aborted, e);
                }
                overs.add(over);
                if (over.hasWinnerSeat()) {
                    won[over.getWinnerSeat()]++;
                }
                stats.add(session.stats());
                for (int seat : agentSeats) {
                    session.seenOpponentCards(seat).forEach((oracle, n) ->
                        seenEarlier.computeIfAbsent(seat, k -> new HashMap<>()).merge(oracle, n, Math::max));
                }
                digests.add(log.digest());
            }
        }
        return new Result(won, gameNumber, stats, digests, overs);
    }
}
