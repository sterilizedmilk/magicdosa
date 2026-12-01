package magicdosa.agent.shadow;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.LogSink;
import magicdosa.adapter.forge.SnapshotBuilder;
import magicdosa.agent.search.CombatFeatures;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.PrivilegedRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Measurement (mana payment A′ merge report, coordinator 12-02): the time of one priority request on the same roots for
 * two builds. Each turn-start snapshot of the given logs is rebuilt (SnapshotBuilder, hidden state from the log), set
 * to the active player's first main phase, and the active player's agent controller is asked for its priority action
 * with a client that passes at once: that time is the legal actions, the observation (with its potential casts) and the
 * ask. Then agent-core's derived features on that request (CombatFeatures.attach: combat summary, available mana,
 * candidate outlooks with mana after) are timed. Uses only APIs present before and after A′, so the same source runs
 * against both builds' classes.
 *
 * <pre>ObservationCost &lt;log dir&gt; &lt;games&gt; &lt;repeats&gt;</pre>
 */
public final class ObservationCost {
    private ObservationCost() {
    }

    static long askNanos;
    static long featureNanos;
    static long asks;
    static long candidates;
    static DecisionRequest last;

    public static void main(String[] args) throws Exception {
        CardKeys keys = Scenario.keys();
        List<Path> logs = new ArrayList<>();
        try (var w = Files.walk(Path.of(args[0]))) {
            w.filter(p -> p.toString().endsWith(".pb.gz")).sorted().forEach(logs::add);
        }
        int games = Integer.parseInt(args[1]);
        int repeats = Integer.parseInt(args[2]);
        int roots = 0;
        int failed = 0;
        for (Path log : logs.subList(0, Math.min(games, logs.size()))) {
            List<LogRecord> records = GameRecord.read(log);
            GameRecord rec = GameRecord.of(log, records, 0);
            for (GameRecord.Snapshot s : rec.snapshots) {
                PrivilegedRecord hidden = rec.privilegedAt(s.snapshot().getSeq());
                Throwable[] err = {null};
                Thread t = new Thread(() -> {
                    try {
                        one(keys, s, hidden, repeats);
                    } catch (Throwable e) {
                        err[0] = e;
                    }
                }, "Game-observation-cost");
                t.start();
                t.join(120_000);
                if (err[0] != null || t.isAlive()) {
                    failed++;
                } else {
                    roots++;
                }
            }
        }
        System.out.printf("OBSCOST roots=%d failed=%d asks=%d candidatesPerAsk=%.2f askMs=%.3f featuresMs=%.3f%n", roots, failed,
            asks, asks == 0 ? 0.0 : (double) candidates / asks, asks == 0 ? 0.0 : askNanos / 1e6 / asks,
            asks == 0 ? 0.0 : featureNanos / 1e6 / asks);
        System.exit(0);
    }

    private static void one(CardKeys keys, GameRecord.Snapshot s, PrivilegedRecord hidden, int repeats) {
        var o = s.snapshot().getObservation();
        if (o.getGame().getTurn() < 2) {
            return;
        }
        SnapshotBuilder.Result built = new SnapshotBuilder(keys).build(s.snapshot(), hidden.getPrivileged(), 1_000_000L, id -> id);
        if (!built.gaps().isEmpty()) {
            throw new IllegalStateException("gaps");
        }
        Game game = built.game();
        game.AI_TIMEOUT = 600;
        int seat = o.getGame().getActiveSeat();
        Player active = game.getPlayers().get(seat);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, active, o.getGame().getTurn());
        List<forge.deck.Deck> decks = new ArrayList<>();
        built.match().getPlayers().forEach(rp -> decks.add(rp.getDeck()));
        DecisionClient pass = new DecisionClient() {
            @Override
            public HelloReply hello(Hello hello) {
                return HelloReply.newBuilder().setAccepted(true).build();
            }

            @Override
            public void send(AdapterMessage m) {
            }

            @Override
            public DecisionResponse decide(DecisionRequest r) {
                last = r;
                return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(0).build();
            }
        };
        ForgeGameSession session = new ForgeGameSession(game, "obscost", 1, decks, new int[2], Set.of(0, 1), pass, keys,
            LogSink.DISCARD, Mode.MODE_TRAINING, 1);
        AgentPlayerController c = new AgentPlayerController(game, active, active.getLobbyPlayer(), session);
        active.dangerouslySetController(c);
        Set<Long> seen = new HashSet<>();
        o.getObjectsList().forEach(g -> {
            if (!g.getOracleId().isEmpty()) {
                seen.add(g.getId());
            }
        });
        session.resume(s.snapshot(), built.ids(), built.effectIds(), built.nextId(), seen);
        c.chooseSpellAbilityToPlay(); // warm the caches of this root
        for (int i = 0; i < repeats; i++) {
            last = null;
            long t0 = System.nanoTime(); // measurement only
            c.chooseSpellAbilityToPlay();
            long t1 = System.nanoTime();
            if (last == null) {
                continue; // nothing to ask (auto pass)
            }
            CombatFeatures.attach(last, game, session);
            long t2 = System.nanoTime();
            askNanos += t1 - t0;
            featureNanos += t2 - t1;
            asks++;
            candidates += last.getCandidatesCount();
        }
    }
}
