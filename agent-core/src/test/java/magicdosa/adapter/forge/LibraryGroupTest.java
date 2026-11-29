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
import magicdosa.protocol.v1.LibraryPosition;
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
 * New Forge (2.0.17) shadow class, seeds 85000+: the other seat's dig ("put the rest on the bottom in a random order")
 * moved a card seat 0 had seen (Mishra's Bauble looked at it) to the bottom together with a card seat 0 had not seen.
 * Only the seen card was counted, so it got an exact place, from_bottom 0 or none, depending on the random order Forge
 * drew. The real game and the shadow draw different random orders, so their observations differed (and the real
 * game's from_bottom 0 told the seat the outcome of an order it did not see). Every card moved to an end together counts
 * now: the seen card is in a bottom group of two, whichever way the order fell.
 */
class LibraryGroupTest {

    private static final List<String> LIBRARY = List.of("Island", "Mountain", "Lightning Bolt", "Preordain", "Steam Vents");

    @Test
    void aSeenCardPutOnTheBottomWithAnUnseenOneIsInABottomGroup() throws Exception {
        for (boolean seenFirst : new boolean[] {true, false}) {
            LibraryPosition pos = positionAfterDig(seenFirst);
            assertTrue(pos.hasBottomGroup(), "seen card moved " + (seenFirst ? "first" : "second") + ": " + pos);
            assertEquals(2, pos.getBottomGroup().getSize(), "the group counts the unseen card too");
        }
    }

    private static LibraryPosition positionAfterDig(boolean seenFirst) throws Exception {
        AtomicReference<LibraryPosition> out = new AtomicReference<>();
        onGameThread(() -> {
            Game game = game();
            ForgeGameSession session = session(game);
            session.syncZones();
            session.attachToCopy();
            Player other = game.getPlayers().get(1);
            session.onEvent(new forge.game.event.GameEventTurnBegan(other.getView(), game.getPhaseHandler().getTurn()));
            List<Card> lib = new ArrayList<>();
            other.getCardsIn(ZoneType.Library).forEach(lib::add);
            Card seen = lib.get(0); // the top card, looked at by seat 0
            Card unseen = lib.get(1);
            long seenId = session.ids().idOf(seen);
            session.markSeen(seenId);
            // the dig's rest, put on the bottom one by one in the order Forge drew
            for (Card c : seenFirst ? List.of(seen, unseen) : List.of(unseen, seen)) {
                game.getAction().moveToBottomOfLibrary(c, null);
            }
            for (GameObject g : session.observe(0).getObjectsList()) {
                if (g.getId() == seenId) {
                    out.set(g.getLibraryPosition());
                }
            }
        });
        if (out.get() == null) {
            throw new AssertionError("the seen card is not in the observation");
        }
        return out.get();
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
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "library-group-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=ai", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Mountain;Island", "ailibrary=" + String.join(";", LIBRARY), "humanbattlefield=Mountain",
            "aibattlefield=Island"));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        return new ForgeGameSession(game, "library-group-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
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
        }, "Game-library-group-test"); // a "Game" thread: GameState.applyToGame runs inline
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
