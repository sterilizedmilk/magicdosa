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
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LibraryOrder;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A library's real order is hidden information: the observation lists library objects in entity ID order, so
 * reordering a library (a shuffle keeps every object's ID) leaves the observation unchanged while the privileged
 * order follows the real one (audit 2026-11-29, finding B1).
 */
class ObservationLibraryOrderTest {

    @Test
    void libraryOrderIsNotObservable() throws Exception {
        ForgeTestSetup.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-library-order-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static void check() throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "library-order-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Mountain;Lightning Bolt;Preordain;Steam Vents;Lava Dart",
            "ailibrary=Island;Mountain;Lightning Bolt;Preordain;Steam Vents;Lava Dart",
            "humanbattlefield=Mountain", "aibattlefield=Island"));
        st.applyToGame(game);
        ForgeGameSession session = new ForgeGameSession(game, "library-order-test", 1, List.of(new Deck(deck), new Deck(deck)),
            new int[2], Set.of(0), new NoClient(), ForgeTestSetup.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 1);
        session.syncZones();
        ObservationBuilder builder = new ObservationBuilder(session);
        List<Long> before0 = libraryIds(builder.build(0), 0);
        List<Long> before1 = libraryIds(builder.build(0), 1);
        List<Long> real0 = realOrder(builder, 0);
        assertEquals(6, before0.size());
        assertEquals(6, before1.size());

        for (Player p : game.getPlayers()) {
            List<Card> cards = new ArrayList<>();
            p.getCardsIn(ZoneType.Library).forEach(cards::add);
            Collections.reverse(cards);
            p.getZone(ZoneType.Library).setCards(cards); // a reorder: no zone change, the IDs stay
        }
        session.syncZones();
        Observation after = builder.build(0);
        assertEquals(before0, libraryIds(after, 0), "own library: the observation must not follow the real order");
        assertEquals(before1, libraryIds(after, 1), "opponent's library: the observation must not follow the real order");
        List<Long> sorted = new ArrayList<>(before0);
        Collections.sort(sorted);
        assertEquals(sorted, before0, "library objects are listed by entity ID");
        List<Long> realAfter = realOrder(builder, 0);
        assertNotEquals(real0, realAfter, "the privileged order follows the real one");
        List<Long> reversed = new ArrayList<>(real0);
        Collections.reverse(reversed);
        assertEquals(reversed, realAfter);
        assertTrue(after.getObjectsList().stream().anyMatch(g -> g.getZone() == Zone.ZONE_BATTLEFIELD));
    }

    private static List<Long> libraryIds(Observation o, int owner) {
        List<Long> out = new ArrayList<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_LIBRARY && g.getOwnerSeat() == owner) {
                out.add(g.getId());
            }
        }
        return out;
    }

    private static List<Long> realOrder(ObservationBuilder builder, int seat) {
        for (LibraryOrder lib : builder.privileged(0).getLibrariesList()) {
            if (lib.getSeat() == seat) {
                return new ArrayList<>(lib.getIdsList());
            }
        }
        return List.of();
    }

    private static final class NoClient implements DecisionClient {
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
