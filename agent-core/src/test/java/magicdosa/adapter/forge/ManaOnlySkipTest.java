package magicdosa.adapter.forge;

import forge.ai.ComputerUtilAbility;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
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
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Search cost 12-13: permanents whose every ability is a mana-only or filter-only mana ability are left out of Forge's
 * ability enumeration ({@link PriorityWindow#withoutManaOnlyPermanents}); the legal actions stay the same.
 */
class ManaOnlySkipTest {

    @Test
    void plainLandsAndFiltersAreLeftOutAndTheActionsAreTheSame() throws Exception {
        onGameThread(() -> {
            Game game = game(List.of("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
                "humanhand=Slickshot Show-Off;Mountain", "humanlibrary=Island;Mountain;Island", "ailibrary=Island;Mountain",
                "humanbattlefield=Mountain;Island;Mystic Gate;Fiery Islet;Dragon's Rage Channeler", "aibattlefield=Island"));
            Player human = game.getPlayers().get(0);
            AgentPlayerController controller = controller(game, human);
            CardCollection cards = ComputerUtilAbility.getAvailableCards(game, human);
            Set<String> left = new TreeSet<>();
            CardCollection kept = controller.priorityWindow.withoutManaOnlyPermanents(cards);
            for (Card c : cards) {
                if (!kept.contains(c)) {
                    left.add(c.getName());
                }
            }
            // Fiery Islet's mana costs life (a priority action); the creature and the hand cards are not mana-only
            assertEquals(Set.of("Island", "Mountain", "Mystic Gate"), left);
            assertTrue(controller.priorityWindow.manaSkipAgrees(cards, new ArrayList<>(), new ArrayList<>()),
                "the same actions with and without the skip");
        });
    }

    @Test
    void anAlternativeCostStaticTurnsTheSkipOff() throws Exception {
        onGameThread(() -> {
            // Jodah, Archmage Eternal has a static of the AlternativeCost mode (the opponent's: it is looked at anyway)
            Game game = game(List.of("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
                "humanhand=Slickshot Show-Off", "humanlibrary=Island;Mountain", "ailibrary=Island;Mountain",
                "humanbattlefield=Mountain;Island", "aibattlefield=Jodah, Archmage Eternal"));
            Player human = game.getPlayers().get(0);
            AgentPlayerController controller = controller(game, human);
            CardCollection cards = ComputerUtilAbility.getAvailableCards(game, human);
            assertEquals(cards.size(), controller.priorityWindow.withoutManaOnlyPermanents(cards).size());
            assertTrue(controller.priorityWindow.manaSkipAgrees(cards, new ArrayList<>(), new ArrayList<>()));
        });
    }

    private static AgentPlayerController controller(Game game, Player human) throws Exception {
        ForgeGameSession session = session(game);
        session.syncZones();
        AgentPlayerController controller = new AgentPlayerController(game, human, human.getLobbyPlayer(), session);
        human.dangerouslySetController(controller);
        return controller;
    }

    private static Game game(List<String> state) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "mana-only-skip-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(new ArrayList<>(state));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        return new ForgeGameSession(game, "mana-only-skip-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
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
        }, "Game-mana-only-skip-test"); // a "Game" thread: GameState.applyToGame runs inline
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
        public DecisionResponse decide(DecisionRequest r) {
            return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(0).build();
        }
    }
}
