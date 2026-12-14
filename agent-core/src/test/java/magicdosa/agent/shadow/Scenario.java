package magicdosa.agent.shadow;

import forge.game.Game;
import forge.game.player.Player;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.LogSink;
import magicdosa.adapter.forge.ObservedAiController;
import magicdosa.adapter.forge.SnapshotBuilder;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DeckList;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.HiddenIdentity;
import magicdosa.protocol.v1.LibraryOrder;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.TurnStartSnapshot;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A shadow scenario: a mid-game state written by hand (each seat's 60, library top first, hand, battlefield,
 * graveyard), built into a real Forge game by the rebuild path ({@link SnapshotBuilder}), played by Forge from the
 * turn start with seat 0 answered by a live shadow in this JVM (verification 2: the shadow samples what seat 0 cannot
 * see) and seat 1 by Forge AI. The shadow starts from the real game's own turn-start snapshot, by the same rebuild as
 * recovery 2, and its result is what a regression test asserts.
 */
final class Scenario {
    private static CardKeys keys;

    /** Forge and the card keys, once per JVM (Forge reads res/ from forge-gui, the tests' working directory). */
    static synchronized CardKeys keys() {
        if (keys == null) {
            keys = magicdosa.agent.ForgeTestSetup.keys(); // shared with the adapter tests: Forge initialises once per JVM
        }
        return keys;
    }

    static final class Seat {
        final Map<String, Integer> deck = new LinkedHashMap<>();
        /** The registered sideboard (outside the game; the game has these cards in its sideboard zone). */
        final Map<String, Integer> sideboard = new LinkedHashMap<>();
        final List<String> library = new ArrayList<>(); // top first
        final List<String> hand = new ArrayList<>();
        final List<String> battlefield = new ArrayList<>();
        final List<String> tapped = new ArrayList<>();
        final List<String> attacked = new ArrayList<>();
        final List<String> graveyard = new ArrayList<>();
        /** Counters on battlefield cards: card name -> (counter kind -> count), for every copy of that name. */
        final Map<String, Map<String, Integer>> counters = new LinkedHashMap<>();
        int life = 20;
        /** Mulligans this seat took (the turn-start state shows them). */
        int mulligans;
        /** Cards of {@link #hand} that seat 0 has seen there (other seats only: revealed from that hand). */
        final List<String> seenInHand = new ArrayList<>();

        /** In hand, and seen there by seat 0. */
        Seat seenInHand(String... names) {
            hand.addAll(List.of(names));
            seenInHand.addAll(List.of(names));
            return this;
        }

        /** On the battlefield with {@code count} {@code kind} counters (e.g. "lore"). */
        Seat battlefieldWith(String name, String kind, int count) {
            battlefield.add(name);
            counters.computeIfAbsent(name, k -> new LinkedHashMap<>()).put(kind, count);
            return this;
        }

        Seat deck(String name, int count) {
            deck.merge(name, count, Integer::sum);
            return this;
        }

        /**
         * The registered main deck (60) the match context shows, when it is not {@link #deck} (a game 2 or 3 after
         * sideboarding: {@link #deck} is the 60 in this game).
         */
        final Map<String, Integer> registeredMain = new LinkedHashMap<>();

        Seat registeredMain(String name, int count) {
            registeredMain.merge(name, count, Integer::sum);
            return this;
        }

        Seat sideboard(String name, int count) {
            sideboard.merge(name, count, Integer::sum);
            return this;
        }

        Seat library(String... names) {
            library.addAll(List.of(names));
            return this;
        }

        Seat hand(String... names) {
            hand.addAll(List.of(names));
            return this;
        }

        Seat battlefield(String... names) {
            battlefield.addAll(List.of(names));
            return this;
        }

        /** On the battlefield, tapped. */
        Seat tapped(String... names) {
            tapped.addAll(List.of(names));
            return this;
        }

        /** On the battlefield, tapped, having attacked in the turn this snapshot ends (attacked_this_turn). */
        Seat attacked(String... names) {
            attacked.addAll(List.of(names));
            return this;
        }

        Seat graveyard(String... names) {
            graveyard.addAll(List.of(names));
            return this;
        }

        /** Cards in exile until a permanent leaves the battlefield ({card, host seat, host name}; Seam Rip). */
        final List<String[]> exiledUntil = new ArrayList<>();

        Seat exiledUntilLeaves(String card, int hostSeat, String host) {
            exiledUntil.add(new String[] {card, String.valueOf(hostSeat), host});
            return this;
        }
    }

    final String name;
    final int turn;
    final int active;
    final Seat[] seats = {new Seat(), new Seat()};

    /** {@code turn}: the turn that starts when the game is played ({@code active} has it). */
    Scenario(String name, int turn, int active) {
        this.name = name;
        this.turn = turn;
        this.active = active;
    }

    Seat seat(int s) {
        return seats[s];
    }

    private long nextId = 1;

    /**
     * Library IDs in a salted order (protocol 26, as in a real game): the IDs of a library are not in its order, so the
     * shadow cannot read a hidden library's order off its IDs. Off (default): IDs in library order, as before.
     */
    boolean saltedLibraryIds;

    /** The turn-start state as seat 0 sees it and the hidden state (every library in order, the hidden hand). */
    private TurnStartSnapshot snapshot;
    private Privileged hidden;

    /** Entity IDs of the battlefield objects written, by "seat:name" (the first of a name). */
    private final Map<String, Long> battlefieldIds = new java.util.HashMap<>();

    private void write() {
        CardKeys k = keys();
        battlefieldIds.clear();
        Observation.Builder o = Observation.newBuilder().setViewerSeat(0);
        MatchContext.Builder match = MatchContext.newBuilder().setMatchId(name).setGameNumber(gameNumber).setStartingSeat(0);
        Privileged.Builder h = Privileged.newBuilder();
        for (int s = 0; s < seats.length; s++) {
            Seat seat = seats[s];
            MatchPlayer.Builder mp = MatchPlayer.newBuilder().setSeat(s).setDeckName(name + "-" + s).setGamesWon(gamesWon[s]);
            DeckList.Builder current = DeckList.newBuilder().setSeat(s);
            for (Map.Entry<String, Integer> e : seat.deck.entrySet()) {
                CardCount c = CardCount.newBuilder().setOracleId(oracle(k, e.getKey())).setCount(e.getValue()).build();
                if (seat.registeredMain.isEmpty()) {
                    mp.addMain(c);
                }
                current.addCards(c);
            }
            for (Map.Entry<String, Integer> e : seat.registeredMain.entrySet()) {
                mp.addMain(CardCount.newBuilder().setOracleId(oracle(k, e.getKey())).setCount(e.getValue()));
            }
            for (Map.Entry<String, Integer> e : seat.sideboard.entrySet()) {
                mp.addSideboard(CardCount.newBuilder().setOracleId(oracle(k, e.getKey())).setCount(e.getValue()));
            }
            match.addPlayers(mp);
            h.addCurrentDecks(current);
            o.addPlayers(PlayerState.newBuilder().setSeat(s).setLife(seat.life).setHandSize(seat.hand.size())
                .setLibrarySize(seat.library.size()).setMulligans(seat.mulligans));
            // the library: the cards listed on top, then the rest of the 60 (every card of the deck is in the game, as
            // in a real one: the shadow's sample takes hidden identities from them)
            Map<String, Integer> rest = new LinkedHashMap<>(seat.deck);
            List<String> exiled = new ArrayList<>();
            seat.exiledUntil.forEach(x -> exiled.add(x[0]));
            for (List<String> zone : List.of(seat.library, seat.hand, seat.battlefield, seat.tapped, seat.attacked, seat.graveyard,
                    exiled)) {
                for (String c : zone) {
                    if (rest.merge(c, -1, Integer::sum) < 0) {
                        throw new IllegalArgumentException("seat " + s + ": more " + c + " than its deck has");
                    }
                }
            }
            List<String> library = new ArrayList<>(seat.library);
            rest.forEach((c, n) -> {
                for (int i = 0; i < n; i++) {
                    library.add(c);
                }
            });
            o.getPlayersBuilder(s).setLibrarySize(library.size());
            LibraryOrder.Builder lib = LibraryOrder.newBuilder().setSeat(s);
            List<Long> libraryIds = new ArrayList<>();
            for (int i = 0; i < library.size(); i++) {
                libraryIds.add(nextId++);
            }
            if (saltedLibraryIds) {
                java.util.Collections.shuffle(libraryIds, new java.util.Random((name + "-salt-" + s).hashCode()));
            }
            java.util.Iterator<Long> nextLibraryId = libraryIds.iterator();
            for (String c : library) {
                long id = nextLibraryId.next();
                lib.addIds(id);
                h.addIdentities(HiddenIdentity.newBuilder().setId(id).setOracleId(oracle(k, c)).setFace(1));
            }
            h.addLibraries(lib);
            List<String> seenHere = new ArrayList<>(seat.seenInHand);
            for (String c : seat.hand) {
                long id = nextId++;
                GameObject.Builder g = object(id, Zone.ZONE_HAND, s);
                if (s == 0 || seenHere.remove(c)) {
                    g.setOracleId(oracle(k, c)).setFace(1);
                } else {
                    h.addIdentities(HiddenIdentity.newBuilder().setId(id).setOracleId(oracle(k, c)).setFace(1));
                }
                o.addObjects(g);
            }
            for (String c : seat.battlefield) {
                battlefieldIds.putIfAbsent(s + ":" + c, nextId);
                GameObject.Builder g = object(nextId++, Zone.ZONE_BATTLEFIELD, s).setOracleId(oracle(k, c)).setFace(1);
                seat.counters.getOrDefault(c, Map.of()).forEach((kind, n) ->
                    g.addCounters(magicdosa.protocol.v1.Counter.newBuilder().setKind(kind).setCount(n)));
                o.addObjects(g);
            }
            for (String c : seat.tapped) {
                o.addObjects(object(nextId++, Zone.ZONE_BATTLEFIELD, s).setOracleId(oracle(k, c)).setFace(1).setTapped(true));
            }
            for (String c : seat.attacked) {
                o.addObjects(object(nextId++, Zone.ZONE_BATTLEFIELD, s).setOracleId(oracle(k, c)).setFace(1).setTapped(true)
                    .setAttackedThisTurn(true));
            }
            for (String c : seat.graveyard) {
                o.addObjects(object(nextId++, Zone.ZONE_GRAVEYARD, s).setOracleId(oracle(k, c)).setFace(1));
            }
        }
        for (int s = 0; s < seats.length; s++) {
            for (String[] x : seats[s].exiledUntil) {
                Long host = battlefieldIds.get(x[1] + ":" + x[2]);
                if (host == null) {
                    throw new IllegalArgumentException("no " + x[2] + " on seat " + x[1] + "'s battlefield");
                }
                o.addObjects(object(nextId++, Zone.ZONE_EXILE, s).setOracleId(oracle(k, x[0])).setFace(1)
                    .setExiledUntilLeavesId(host));
            }
        }
        o.setMatch(match);
        o.setGame(GameGlobal.newBuilder().setTurn(turn).setStep(Step.STEP_UNTAP).setActiveSeat(active));
        snapshot = TurnStartSnapshot.newBuilder().setGameId(name + "-g1").setSeat(0).setSeq(1).setObservation(o).build();
        hidden = h.build();
    }

    private static GameObject.Builder object(long id, Zone zone, int seat) {
        return GameObject.newBuilder().setId(id).setZone(zone).setOwnerSeat(seat).setControllerSeat(seat);
    }

    private static String oracle(CardKeys k, String name) {
        String o = k.oracleIdByName(name);
        if (o == null) {
            throw new IllegalArgumentException("no card " + name);
        }
        return o;
    }

    /** The scenario's game as the rebuild path builds it (no session, nothing played), with the builder's gaps. */
    SnapshotBuilder.Result build() throws Exception {
        CardKeys k = keys();
        write();
        SnapshotBuilder.Result[] out = {null};
        Throwable[] failure = {null};
        Thread t = new Thread(() -> {
            try {
                out[0] = new SnapshotBuilder(k).build(snapshot, hidden, nextId, id -> id);
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "Game-scenario-build-" + name);
        t.start();
        t.join();
        if (failure[0] != null) {
            throw new IllegalStateException("scenario " + name + " not built", failure[0]);
        }
        return out[0];
    }

    /** Seat 0's requests go to the live shadow, the game's stream as well (as agent-core gets them). */
    /** The real game's stream as seat 0 got it (a test checks the scenario still does what it is for). */
    final List<magicdosa.protocol.v1.Event> events = java.util.Collections.synchronizedList(new ArrayList<>());
    /** Seat 0's requests in the real game, as agent-core got them. */
    final List<DecisionRequest> requests = java.util.Collections.synchronizedList(new ArrayList<>());
    /**
     * With {@link #realReads}: the derived inputs read on the real game at each of seat 0's requests (as the imitation
     * runner's hook reads them), by decision ID, as the response fields that carry them.
     */
    final Map<Long, DecisionResponse> realAttached = new java.util.concurrent.ConcurrentHashMap<>();
    /** Reads the derived inputs on the real game too ({@link #realAttached}). */
    boolean realReads;
    private volatile Game realGame;
    private volatile ForgeGameSession realSession;

    /** The real game {@link #play} ran and its session (checkpoint guard test). */
    Game realGame() {
        return realGame;
    }

    ForgeGameSession realSession() {
        return realSession;
    }
    /** Seat 0's answers from the live shadow (with the searches' visits and values). */
    final List<DecisionResponse> responses = java.util.Collections.synchronizedList(new ArrayList<>());

    /** Every search's root as recorded (candidates' visits and values, root value): equal digests, equal searches. */
    String searchDigest() {
        StringBuilder b = new StringBuilder();
        synchronized (responses) {
            for (DecisionResponse r : responses) {
                b.append(r.getChosenList()).append(' ');
                r.getStepsList().forEach(st -> b.append(st.getVisitRatioList()).append(st.getCandidateStatsList())
                    .append(st.getMethod()).append(' '));
                b.append('\n');
            }
        }
        return b.toString();
    }

    private class ShadowClient implements DecisionClient {
        final LiveShadow shadow;

        ShadowClient(LiveShadow shadow) {
            this.shadow = shadow;
        }

        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.newBuilder().setAccepted(true).build();
        }

        @Override
        public void send(AdapterMessage m) throws Exception {
            if (m.hasEvent()) {
                events.add(m.getEvent());
                shadow.event(m.getEvent());
            } else if (m.hasSnapshot()) {
                shadow.snapshot(m.getSnapshot());
            } else if (m.hasGameOver()) {
                shadow.gameOver(m.getGameOver());
            }
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) throws Exception {
            requests.add(r);
            if (realReads && realSession != null) {
                // the runner's reads on the real game (ForgeAiClient.beforeDelegation's path), quiet as there
                ForgeGameSession rs = realSession;
                Game rg = realGame;
                realAttached.put(r.getDecisionId(), magicdosa.agent.search.CombatFeatures.record(
                    rs.reading(() -> magicdosa.agent.search.CombatFeatures.attach(r, rg, rs)),
                    DecisionResponse.getDefaultInstance()));
            }
            DecisionResponse scripted = script == null ? null : script.apply(r);
            if (scripted == null) {
                DecisionResponse out = shadow.decide(r);
                responses.add(out);
                return out;
            }
            // the search runs as usual, then the shadow plays the scripted answer (SearchReplay's follow)
            ShadowGame.FOLLOW = scripted;
            try {
                DecisionResponse out = shadow.decide(r);
                responses.add(out);
                return out;
            } finally {
                ShadowGame.FOLLOW = null;
            }
        }
    }

    /**
     * Seat 1 as an agent seat whose answers come from {@link #seat1Script} (null: Forge AI decides, an intended
     * delegation), so the real game can choose what Forge AI would not (as an agent-core seat of a head-to-head run does);
     * seat 0's stream and requests still go to the live shadow.
     */
    private final class ScriptedSeatClient extends ShadowClient implements magicdosa.adapter.forge.DelegatingClient {
        private boolean delegate;

        ScriptedSeatClient(LiveShadow shadow) {
            super(shadow);
        }

        @Override
        public void send(AdapterMessage m) throws Exception {
            if (m.hasEvent() && m.getEvent().getViewerSeat() != 0 || m.hasSnapshot() && m.getSnapshot().getSeat() != 0) {
                return; // seat 1's own stream
            }
            super.send(m);
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) throws Exception {
            delegate = false;
            if (r.getSeat() == 0) {
                return super.decide(r);
            }
            DecisionResponse scripted = seat1Script.apply(r);
            if (scripted == null) {
                delegate = true;
                return DecisionResponse.getDefaultInstance();
            }
            return scripted;
        }

        @Override
        public boolean delegateLast() {
            return delegate;
        }

        @Override
        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
            // an intended delegation of seat 1
        }

        @Override
        public void unmapped(DecisionRequest request, String engineDecision) {
            throw new IllegalStateException("seat 1: Forge AI's answer mapped to no candidate: " + engineDecision);
        }
    }

    /**
     * Plays the scenario through {@code turns} turns (or to the game end) and returns the shadow's result. Seeds are
     * fixed: the same scenario plays the same game.
     */
    /** Search settings for seat 0's priority decisions (phase 3), or null for the shadow Forge AI policy. */
    magicdosa.agent.search.SearchConfig search;
    /**
     * Seat 0's scripted answers (null: the search's or policy's own): a searched request is still searched, then its
     * scripted answer is played, so a scenario reaches the root it is for whatever the search would choose.
     */
    java.util.function.Function<DecisionRequest, DecisionResponse> script;
    /** Seat 1's scripted answers ({@link ScriptedSeatClient}); null keeps seat 1 plain Forge AI. */
    java.util.function.Function<DecisionRequest, DecisionResponse> seat1Script;
    /**
     * Seat 1's Forge AI controller in the real game (null: the plain {@link ObservedAiController}): a test that needs
     * Forge AI to do something it does only in rare states (an action abandoned after paying part of its cost) makes it.
     */
    Seat1Controller seat1Controller;

    interface Seat1Controller {
        ObservedAiController make(Game game, Player player, ForgeGameSession session);
    }
    /** The real game's decision counts (intended delegations, fallbacks, ...) after {@link #play}. */
    volatile magicdosa.adapter.forge.DecisionStats sessionStats;
    /** The live shadow's counts after {@link #play}. */
    LiveShadow.Stats stats;
    /**
     * The shadow errors {@link #play} accepts (12-07): a scenario whose shadow stopped on an error fails, unless the test
     * provokes the error and counts it itself (-1: not checked here). A shadow error is counted, not silent, in a
     * real run, but a scenario test that does not look at it passes (the Wrath of the Skies energy throw, 12-06).
     */
    int expectedShadowErrors = 0;
    /**
     * Added to the real game's random seed only (0: the shadow's seed, the record header's, is the real game's too, so
     * the shadow's random choices, a random order into a library, come out as the real game's).
     */
    int realSeedSalt;
    /** The game of the match (1: no sideboarding; 2 or 3 with {@link Seat#registeredMain} for a sideboarded 60). */
    int gameNumber = 1;
    /** The match score before this game, per seat. */
    int[] gamesWon = {0, 0};

    ShadowGame.Result play(int turns) throws Exception {
        CardKeys k = keys();
        write();
        Hello hello = Hello.newBuilder().setGameId(snapshot.getGameId()).setMatchId(name).setGameNumber(gameNumber)
            .setMode(Mode.MODE_TRAINING).addAgentSeats(0).build();
        RandomPolicy random = new RandomPolicy();
        LiveShadow shadow = new LiveShadow(hello, 0, k, new magicdosa.agent.policy.Policy() {
            @Override
            public String modelVersion() {
                return "scenario";
            }

            @Override
            public DecisionResponse decide(DecisionRequest request) {
                return random.decide(request);
            }
        }, search);
        Throwable[] failure = {null};
        Thread t = new Thread(() -> {
            try {
                ForgeRandom.install();
                ForgeRandom.seed(name.hashCode() + realSeedSalt);
                SnapshotBuilder.Result built = new SnapshotBuilder(k).build(snapshot, hidden, nextId, id -> id);
                if (!built.gaps().isEmpty()) {
                    throw new IllegalStateException("scenario not built: " + built.gaps());
                }
                Game game = built.game();
                game.AI_TIMEOUT = 600;
                List<forge.deck.Deck> decks = new ArrayList<>();
                built.match().getPlayers().forEach(rp -> decks.add(rp.getDeck()));
                ForgeGameSession session = new ForgeGameSession(game, name, gameNumber, decks, gamesWon.clone(),
                    seat1Script == null ? Set.of(0) : Set.of(0, 1),
                    seat1Script == null ? new ShadowClient(shadow) : new ScriptedSeatClient(shadow), k, LogSink.DISCARD,
                    Mode.MODE_TRAINING, name.hashCode());
                sessionStats = session.stats();
                realGame = game;
                realSession = session;
                for (Player p : game.getRegisteredPlayers()) {
                    if (game.getRegisteredPlayers().indexOf(p) == 0 || seat1Script != null) {
                        p.dangerouslySetController(new AgentPlayerController(game, p, p.getLobbyPlayer(), session));
                    } else {
                        p.dangerouslySetController(seat1Controller == null
                            ? new ObservedAiController(game, p, p.getLobbyPlayer(), session) : seat1Controller.make(game, p, session));
                    }
                }
                Set<Long> seen = new HashSet<>();
                snapshot.getObservation().getObjectsList().forEach(g -> {
                    if (!g.getOracleId().isEmpty()) {
                        seen.add(g.getId());
                    }
                });
                session.resume(snapshot, built.ids(), built.effectIds(), built.nextId(), seen);
                var ph = game.getPhaseHandler();
                while (!game.isGameOver() && ph.getTurn() < turn + turns) {
                    ph.mainLoopStep();
                }
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "Game-scenario-" + name);
        t.setDaemon(true);
        t.start();
        t.join(300_000);
        ShadowGame.Result r = shadow.stopAndResult();
        stats = shadow.stats();
        if (failure[0] != null) {
            throw new IllegalStateException("scenario " + name + " failed", failure[0]);
        }
        if (t.isAlive()) {
            throw new IllegalStateException("scenario " + name + " did not finish");
        }
        if (expectedShadowErrors >= 0 && stats.shadowErrors != expectedShadowErrors) {
            throw new AssertionError("scenario " + name + ": " + stats.shadowErrors + " shadow errors, expected "
                + expectedShadowErrors + "; first: " + shadow.shadowErrorLine());
        }
        return r;
    }
}
