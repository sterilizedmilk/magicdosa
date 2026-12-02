package magicdosa.agent.shadow;

import com.google.common.eventbus.EventBus;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameLog;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.ForgeRandom;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Copy-cost study 2 (2026-12-02, item A, measurement only): does a game copied by {@link GraphClone} play as one copied
 * by {@link GameCopier}? From the same search root, a copy of each kind (and a second {@link GameCopier} copy, the
 * baseline) is played on with Forge AI on both seats and the same random seed to the next turn's start, and the
 * resulting states are compared. The graph copy gets the fixes a real copier would need first: its own event bus, log
 * and controllers (those are shared with the source otherwise).
 */
final class GraphFidelity {
    static final Map<String, Integer> RESULTS = new TreeMap<>();
    static int firstDiffs;
    private static int seed;

    private GraphFidelity() {}

    static void study(Game source) {
        long s = 7919L * ++seed;
        String a = playOn(new GameCopier(source).withStack(true).makeCopy(), s);
        String a2 = playOn(new GameCopier(source).withStack(true).makeCopy(), s);
        Game g;
        try {
            g = GraphClone.copy(source, true, new GraphClone(false));
            fix(g);
        } catch (RuntimeException | ReflectiveOperationException e) {
            RESULTS.merge("graph copy failed: " + e, 1, Integer::sum);
            return;
        }
        String b = playOn(g, s);
        RESULTS.merge("getCard copy vs getCard copy " + (a.equals(a2) ? "same" : "different"), 1, Integer::sum);
        RESULTS.merge("graph copy vs getCard copy " + (b.equals(a) ? "same" : "different"), 1, Integer::sum);
        if (!b.equals(a) && a.equals(a2) && firstDiffs++ < 5) {
            System.out.println("fidelity diff, getCard copy:\n" + a + "\ngraph copy:\n" + b);
        }
    }

    /** What a copier would have to give the copy of its own: event bus, log, controllers. */
    static void fix(Game g) throws ReflectiveOperationException {
        set(g, "events", new EventBus("game events"));
        set(g, "gameLog", new GameLog());
        for (Player p : g.getRegisteredPlayers()) {
            p.dangerouslySetController(new PlayerControllerAi(g, p, new LobbyPlayerAi(p.getName(), Collections.emptySet())));
        }
    }

    private static void set(Object o, String name, Object v) throws ReflectiveOperationException {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, v);
    }

    static String playOn(Game copy, long s) {
        for (Player p : copy.getRegisteredPlayers()) {
            p.dangerouslySetController(new PlayerControllerAi(copy, p, new LobbyPlayerAi(p.getName(), Collections.emptySet())));
        }
        String[] out = {null};
        Thread t = new Thread(() -> {
            ForgeRandom.seed(s);
            PhaseHandler ph = copy.getPhaseHandler();
            int rootTurn = ph.getTurn();
            int steps = 0;
            try {
                while (!copy.isGameOver() && ph.getTurn() == rootTurn && steps++ < 20000) {
                    ph.mainLoopStep();
                }
                out[0] = digest(copy);
            } catch (RuntimeException e) {
                out[0] = "failed: " + e;
            }
        }, "Game-fidelity");
        t.start();
        try {
            t.join(120_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out[0] == null ? "timed out" : out[0];
    }

    static String digest(Game g) {
        StringBuilder b = new StringBuilder();
        b.append("turn ").append(g.getPhaseHandler().getTurn()).append(' ').append(g.getPhaseHandler().getPhase())
            .append(" over ").append(g.isGameOver()).append('\n');
        for (Player p : g.getRegisteredPlayers()) {
            b.append(p.getName()).append(" life ").append(p.getLife()).append(" poison ").append(p.getPoisonCounters()).append('\n');
            for (ZoneType z : new ZoneType[] {ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile,
                    ZoneType.Library}) {
                b.append("  ").append(z).append(':');
                for (Card c : p.getCardsIn(z)) {
                    b.append(' ').append(c.getName());
                    if (z == ZoneType.Battlefield) {
                        b.append(c.isTapped() ? "(T" : "(").append(c.getNetPower()).append('/').append(c.getNetToughness())
                            .append(c.getCounters().isEmpty() ? "" : " " + c.getCounters()).append(')');
                    }
                }
                b.append('\n');
            }
        }
        return b.toString();
    }

    static void report() {
        RESULTS.forEach((k, v) -> System.out.println("fidelity " + v + " " + k));
    }
}
