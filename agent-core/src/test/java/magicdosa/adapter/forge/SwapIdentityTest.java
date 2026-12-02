package magicdosa.adapter.forge;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 12-02 (Rakdos mirror self-play on cee4ffb): a shadow identity swap ran while Nethergoyf was moving to the battlefield.
 * Forge sets a moving card's new zone before the zone lists it, so the swap found index -1 and threw out of the event
 * handler. A card not listed in its zone is now an identity-swap failure (-1), the path the shadow already handles.
 */
class SwapIdentityTest {

    @Test
    void aCardInTheMiddleOfAMoveFailsTheSwapInsteadOfThrowing() throws Exception {
        int[] results = new int[2];
        onGameThread(() -> {
            for (int k = 0; k < 2; k++) {
                boolean moving = k == 1;
                Game game = game();
                ForgeGameSession session = session(game);
                session.syncZones();
                Player human = game.getPlayers().get(0);
                Card island = null;
                for (Card c : human.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals("Island")) {
                        island = c;
                        break;
                    }
                }
                long id = session.ids().idOf(island);
                if (moving) {
                    // the zone is set, the list does not have the card yet (as during GameAction.moveTo)
                    Zone lib = island.getZone();
                    List<Card> rest = new ArrayList<>(lib.getCards());
                    rest.remove(island);
                    lib.setCards(rest);
                }
                results[k] = session.swapIdentity(id, session.keys().oracleIdByName("Mountain"), Set.of(), false);
            }
        });
        assertEquals(1, results[0], "a listed card swaps");
        assertEquals(-1, results[1], "a card in the middle of a move is a swap failure");
    }

    private static Game game() throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "swap-identity-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=ai", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Mountain;Island", "ailibrary=Island;Mountain", "humanbattlefield=Mountain",
            "aibattlefield=Island"));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        return new ForgeGameSession(game, "swap-identity-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
            Set.of(0), new Client(), ForgeTestSetup.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 5L);
    }

    private interface Check {
        void run() throws Exception;
    }

    private static void onGameThread(Check check) throws Exception {
        ForgeTestSetup.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check.run();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-swap-identity-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static final class Client implements DecisionClient {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new UnsupportedOperationException("no decisions in this test");
        }
    }
}
