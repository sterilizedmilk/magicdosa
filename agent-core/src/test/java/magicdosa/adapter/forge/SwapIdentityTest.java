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
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /**
     * audit-adapter P1 (2026-12-03): a card the shadow learns only once it is in exile takes its identity there, by
     * trading places with a library card of that name. What tied the exiled object to the game must stay with the
     * object under that entity ID: an effect that remembers it (Expressive Iteration's "you may play the exiled card"),
     * what exiled it, and plotted (a field of the card). Before, all three stayed with the card sent to the library.
     */
    @Test
    void anExiledCardsLinksFollowItsEntityIdThroughASwap() throws Exception {
        boolean[] ok = new boolean[6];
        onGameThread(() -> {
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
            Card host = human.getCardsIn(ZoneType.Battlefield).get(0);
            island = game.getAction().moveTo(ZoneType.Exile, island, null, null);
            session.syncZones();
            long id = session.ids().idOf(island);
            java.lang.reflect.Field plotted = Card.class.getDeclaredField("plotted");
            plotted.setAccessible(true);
            plotted.setBoolean(island, true);
            island.setExiledWith(host);
            island.setExiledBy(human);
            host.addExiledCard(island);
            host.addRemembered(island);
            island.setTurnInZone(2);
            int r = session.swapIdentity(id, session.keys().oracleIdByName("Mountain"), Set.of(), false);
            Card now = session.cardOf(id);
            ok[0] = r == 1 && now != island && now.getName().equals("Mountain") && now.isInZone(ZoneType.Exile);
            ok[1] = now.isPlotted() && !island.isPlotted() && now.getTurnInZone() == 2;
            ok[2] = now.getExiledWith() == host && island.getExiledWith() == null && now.getExiledBy() == human;
            ok[3] = host.getExiledCards().contains(now) && !host.getExiledCards().contains(island);
            ok[4] = host.isRemembered(now) && !host.isRemembered(island);
            ok[5] = island.isInZone(ZoneType.Library);
        });
        assertEquals("[true, true, true, true, true, true]", Arrays.toString(ok),
            "swapped, plotted and its turn in zone, exiledWith/by, the exiler's list, remembered, the other card in the library");
    }

    /**
     * 2026-12-14 e12 heap run (heap-2-g1 turn 17, a live shadow): an identity swap rewrote the battlefield, then the
     * library. The battlefield's zone event was handled in between: it reported a tap change (the card now under the
     * entity ID is untapped), the shadow reacted with another swap inside the library, rewritten from its list that
     * still held the card just put on the battlefield; the swap's own library rewrite then left that card on the
     * battlefield with the library as its zone, and the next observation threw (GameFacts.position). The session now
     * handles the swap's zone events once both lists are rewritten. Here the client rewrites the library whenever the
     * session sends something, as the shadow did.
     */
    @Test
    void aSwapBetweenTwoZonesIsOneChangeForTheSession() throws Exception {
        int[] result = new int[2];
        List<String> wrong = new ArrayList<>();
        onGameThread(() -> {
            Game game = game();
            ForgeGameSession session = session(game);
            Player human = game.getPlayers().get(0);
            Card tapped = null;
            for (Card c : human.getCardsIn(ZoneType.Battlefield)) {
                if (c.isTapped()) {
                    tapped = c;
                }
            }
            game.subscribeToEvents(session); // as after the handshake
            session.zoneSync.snapshot(); // the stream starts, as at a turn start
            long id = session.ids().idOf(tapped);
            Client.onSend = () -> {
                result[1]++;
                Zone lib = human.getZone(ZoneType.Library);
                List<Card> l = new ArrayList<>(lib.getCards());
                java.util.Collections.reverse(l);
                lib.setCards(l);
            };
            try {
                result[0] = session.swapIdentity(id, session.keys().oracleIdByName("Mountain"), Set.of(), false);
            } finally {
                Client.onSend = null;
            }
            for (Player p : game.getPlayers()) {
                for (ZoneType z : List.of(ZoneType.Library, ZoneType.Battlefield, ZoneType.Hand)) {
                    for (Card c : p.getCardsIn(z)) {
                        if (c.getZone() != p.getZone(z)) {
                            wrong.add(c + " listed in " + p.getZone(z) + ", its zone " + c.getZone());
                        }
                    }
                }
            }
            session.observation(0); // threw before: a card with the library as its zone that the library does not list
        });
        assertEquals(1, result[0], "the tapped Island and a library Mountain trade places");
        assertTrue(result[1] > 0, "the session told the client something during the swap (the tap change)");
        assertEquals(List.of(), wrong, "every card lists in the zone it says it is in");
    }

    /**
     * 2026-12-14 heap-2-g1 turn 17: the real game surveilled a Birthing Ritual into the graveyard, and its ID was a Food
     * token in the shadow, which was out of step. The identity swap traded the token with a library Birthing Ritual:
     * the token went into the library. A token never was a hidden card: the swap now fails (-1, counted by the caller).
     */
    @Test
    void aTokenNeverTradesIdentities() throws Exception {
        int[] result = new int[1];
        boolean[] stays = new boolean[1];
        onGameThread(() -> {
            Game game = game();
            ForgeGameSession session = session(game);
            Player human = game.getPlayers().get(0);
            Card food = null;
            for (Card c : human.getCardsIn(ZoneType.Battlefield)) {
                if (c.isToken()) {
                    food = c;
                }
            }
            session.syncZones();
            long id = session.ids().idOf(food);
            result[0] = session.swapIdentity(id, session.keys().oracleIdByName("Island"), Set.of(), false);
            stays[0] = session.cardOf(id) == food && food.isInZone(ZoneType.Battlefield)
                && human.getCardsIn(ZoneType.Library).stream().noneMatch(Card::isToken);
        });
        assertEquals(-1, result[0], "a swap failure");
        assertTrue(stays[0], "the token stays on the battlefield under its ID, no token in the library");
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
            "humanlibrary=Island;Mountain;Island", "ailibrary=Island;Mountain", "humanbattlefield=Mountain;Island|Tapped;T:c_a_food_sac",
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
        static Runnable onSend;

        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
            if (onSend != null) {
                onSend.run();
            }
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new UnsupportedOperationException("no decisions in this test");
        }
    }
}
