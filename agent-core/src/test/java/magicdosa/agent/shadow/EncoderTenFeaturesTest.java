package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.LogSink;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PotentialCast;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 10's inputs on Forge boards (directive 2026-12-02 "입력 계산값 추가: 인코더 10"): seat 0 is the agent seat (an
 * {@code AgentPlayerController}), seat 1 the opponent.
 */
class EncoderTenFeaturesTest {

    /** Runs {@code body} on a "Game" thread (GameAction.invoke runs inline there). */
    static void onGameThread(String name, ThrowingRunnable body) throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-" + name);
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---- item 5: alternative costs in the potential casts ----

    @Test
    void potentialCastsJudgeGraveyardCastsAndTheirOtherCosts() throws Exception {
        onGameThread("e10-altcost", () -> {
            // Lava Dart's flashback sacrifices a Mountain: castable from the graveyard with one, not without
            Board b = new Board(List.of("humanbattlefield=Mountain|Tapped", "humangraveyard=Lava Dart"));
            assertTrue(casts(b, "Lava Dart"), "flashback: sacrifice the (tapped) Mountain");
            b = new Board(List.of("humanbattlefield=Island", "humangraveyard=Lava Dart"));
            assertFalse(casts(b, "Lava Dart"), "flashback without a Mountain to sacrifice");

            // Detective's Phoenix: bestow from the graveyard, {R} and collect evidence 6 among the other graveyard cards
            b = new Board(List.of("humanbattlefield=Mountain",
                "humangraveyard=Detective's Phoenix;Murktide Regent;Expressive Iteration;Lightning Bolt"));
            assertTrue(casts(b, "Detective's Phoenix"), "evidence 7+2+1 without the Phoenix itself");
            b = new Board(List.of("humanbattlefield=Mountain", "humangraveyard=Detective's Phoenix;Lightning Bolt;Opt"));
            assertFalse(casts(b, "Detective's Phoenix"), "evidence 2 only (the Phoenix's own 3 does not count)");
            b = new Board(List.of("humanbattlefield=Island",
                "humangraveyard=Detective's Phoenix;Murktide Regent;Expressive Iteration"));
            assertFalse(casts(b, "Detective's Phoenix"), "no red mana for the bestow cost");

            // Nethergoyf's escape: {2}{B} and exiling other graveyard cards with four or more card types among them
            b = new Board(List.of("humanbattlefield=Swamp;Swamp;Swamp",
                "humangraveyard=Nethergoyf;Lightning Bolt;Grizzly Bears;Mountain;Opt;Mishra's Bauble;Preordain"));
            assertTrue(casts(b, "Nethergoyf"), "instant, creature, land, artifact among the others");
            b = new Board(List.of("humanbattlefield=Swamp;Swamp;Swamp", "humangraveyard=Nethergoyf;Lightning Bolt;Opt"));
            assertFalse(casts(b, "Nethergoyf"), "one card type among the others");

            // a hand card is still judged by its own cost
            b = new Board(List.of("humanbattlefield=Mountain", "humanhand=Lightning Bolt;Counterspell"));
            assertTrue(casts(b, "Lightning Bolt"));
            assertFalse(casts(b, "Counterspell"));
        });
    }

    private static boolean casts(Board b, String name) {
        Observation o = b.s.observe(0);
        for (PotentialCast pc : o.getPotentialCastsList()) {
            Card c = b.s.cardOf(pc.getSourceId());
            if (c != null && c.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    // ---- boards ----

    static final DecisionClient NO_CLIENT = new DecisionClient() {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new UnsupportedOperationException();
        }
    };

    /** A two-player game in seat 0's main phase 1 (turn 3) with the given Forge game-state lines, and its session. */
    static final class Board {
        final Game g;
        final ForgeGameSession s;
        final Player me;
        final Player opp;

        Board(List<String> extra) throws Exception {
            this(extra, List.of());
        }

        Board(List<String> extra, List<String> override) throws Exception {
            Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
            List<RegisteredPlayer> ps = new ArrayList<>();
            RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
            a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
            RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
            b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
            ps.add(a);
            ps.add(b);
            g = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "encoder10-test"));
            g.setNoGUIUser();
            forge.game.GameState st = new forge.game.GameState() { };
            List<String> lines = new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1",
                "humanlife=20", "ailife=20", "humanlibrary=Island;Island;Island", "ailibrary=Island;Island;Island"));
            lines.addAll(override);
            lines.addAll(extra);
            st.parse(lines);
            st.applyToGame(g);
            s = new ForgeGameSession(g, "encoder10-test", 1, List.of(deck, deck), new int[2], Set.of(0), NO_CLIENT,
                Scenario.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 1);
            s.attachToCopy();
            me = g.getRegisteredPlayers().get(0);
            opp = g.getRegisteredPlayers().get(1);
            me.dangerouslySetController(new magicdosa.adapter.forge.AgentPlayerController(g, me, me.getLobbyPlayer(), s));
            s.observe(0); // IDs for the board as it stands
        }

        Card card(Player p, String name) {
            for (ZoneType z : List.of(ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Library)) {
                for (Card c : p.getCardsIn(z)) {
                    if (c.getName().equals(name)) {
                        return c;
                    }
                }
            }
            throw new AssertionError("no " + name);
        }
    }
}
