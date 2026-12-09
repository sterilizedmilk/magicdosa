package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A player who lost the initiative keeps Forge's effect card in a field, out of the command zone but still pointing at
 * it; copying that field failed ("Couldn't map The Initiative ... zone=Command current=none", Lyra sparring smoke
 * 12-09: every search after the initiative changed hands). The copy leaves that player without the effect card.
 */
class GameCopierInitiativeTest {

    @Test
    void theInitiativeCopiesAfterItChangedHands() throws Exception {
        Scenario.keys(); // Forge, once per JVM
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copier-initiative-test"); // a "Game" thread: GameAction.invoke runs inline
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
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "copier-initiative-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Island;Island;Island", "ailibrary=Island;Island;Island;Island",
            "humanbattlefield=Island", "aibattlefield=Island"));
        st.applyToGame(game);
        Player human = game.getPlayers().get(0);
        Player ai = game.getPlayers().get(1);
        game.getAction().takeInitiative(human, null);
        game.getAction().takeInitiative(ai, null);
        assertEquals(ai, game.getHasInitiative());
        assertTrue(human.getCardsIn(ZoneType.Command).stream().noneMatch(c -> c.getName().equals("The Initiative")),
            "the first holder's effect card left the command zone");

        Game copy = new GameCopier(game).makeCopy();
        Player copiedHuman = copy.getPlayers().get(0);
        Player copiedAi = copy.getPlayers().get(1);
        assertEquals(copiedAi, copy.getHasInitiative(), "the copy knows who has the initiative");
        assertEquals(1, copiedAi.getCardsIn(ZoneType.Command).stream().filter(c -> c.getName().equals("The Initiative")).count(),
            "the holder's effect card is in the copy's command zone");
        assertEquals(0, copiedHuman.getCardsIn(ZoneType.Command).stream().filter(c -> c.getName().equals("The Initiative")).count());
    }
}
