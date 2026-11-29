package magicdosa.adapter.forge;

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
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Protocol 26 (pre-gen0 audit B2): entity IDs carry no information about hidden cards. The first IDs follow a seeded
 * order, not the decklist: the same seed gives the same ID-to-card mapping, other seeds other ones. A shuffle gives the
 * library's cards new IDs and tells no stream which new ID a card had before.
 */
class EntityIdOrderTest {

    private static final List<String> LIBRARY = List.of("Island", "Mountain", "Lightning Bolt", "Preordain",
        "Steam Vents", "Lava Dart", "Monastery Swiftspear", "Dragon's Rage Channeler", "Unholy Heat", "Mishra's Bauble",
        "Expressive Iteration", "Scalding Tarn");

    @Test
    void firstIdsFollowTheSeedNotTheDecklist() throws Exception {
        onGameThread(() -> {
            Map<Long, String> a = mapping(1001L);
            Map<Long, String> again = mapping(1001L);
            Map<Long, String> b = mapping(2002L);
            Map<Long, String> c = mapping(3003L);
            assertEquals(a, again, "the same seed gives the same IDs");
            assertNotEquals(a, b, "another seed gives another ID-to-card mapping");
            assertNotEquals(a, c, "another seed gives another ID-to-card mapping");
            // the decklist order (Forge's card IDs) is not the ID order
            Map<Long, String> deckOrder = new TreeMap<>();
            long id = a.keySet().iterator().next();
            for (String name : LIBRARY) {
                deckOrder.put(id++, name);
            }
            assertTrue(!a.equals(deckOrder) || !b.equals(deckOrder), "IDs must not follow the decklist");
        });
    }

    @Test
    void aShuffleGivesNewIdsWithoutTheirPreviousOnes() throws Exception {
        onGameThread(() -> {
            List<Event> events = new ArrayList<>();
            Game game = game();
            ForgeGameSession session = session(game, 77L, events);
            session.syncZones();
            Player me = game.getPlayers().get(0);
            Set<Long> before = new HashSet<>();
            for (Card c : me.getCardsIn(ZoneType.Library)) {
                before.add(session.ids().idOf(c));
            }
            session.markSeen(before.iterator().next()); // a card the seat saw go in: still no way through the shuffle
            session.attachToCopy(); // listen to the game's events
            // nothing is streamed before the first turn-start snapshot
            session.onEvent(new forge.game.event.GameEventTurnBegan(me.getView(), game.getPhaseHandler().getTurn()));
            events.clear();
            me.shuffle(null);
            List<Long> after = new ArrayList<>();
            for (Card c : me.getCardsIn(ZoneType.Library)) {
                after.add(session.ids().idOf(c));
            }
            for (long id : after) {
                assertFalse(before.contains(id), "every library card gets a new ID");
            }
            List<Event> shuffled = events.stream().filter(e -> e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED).toList();
            assertEquals(1, shuffled.size());
            List<Long> sorted = new ArrayList<>(after);
            java.util.Collections.sort(sorted);
            assertEquals(sorted, shuffled.get(0).getLibraryShuffled().getIdsList(), "the event lists the new IDs, ascending");
            assertTrue(events.stream().noneMatch(e -> e.getBodyCase() == Event.BodyCase.ZONE_MOVE),
                "no ZoneMove (and so no previous ID) is sent for the re-issue");
        });
    }

    private static Map<Long, String> mapping(long seed) throws Exception {
        Game game = game();
        ForgeGameSession session = session(game, seed, new ArrayList<>());
        session.syncZones();
        Map<Long, String> out = new TreeMap<>();
        for (Card c : game.getPlayers().get(0).getCardsIn(ZoneType.Library)) {
            out.put(session.ids().idOf(c), c.getName());
        }
        // the same set of IDs whatever the seed (1..n for the first seat): only which card has which ID changes
        assertEquals(LIBRARY.size(), out.size());
        return out;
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
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "entity-id-order-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=" + String.join(";", LIBRARY), "ailibrary=Island;Mountain;Island", "humanbattlefield=Mountain",
            "aibattlefield=Island"));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game, long seed, List<Event> events) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        return new ForgeGameSession(game, "entity-id-order-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
            Set.of(0), new Client(events), ForgeTestSetup.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, seed);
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
        }, "Game-entity-id-order-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private record Client(List<Event> events) implements DecisionClient {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
            if (message.hasEvent()) {
                events.add(message.getEvent());
            }
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new UnsupportedOperationException("no decisions in this test");
        }
    }
}
