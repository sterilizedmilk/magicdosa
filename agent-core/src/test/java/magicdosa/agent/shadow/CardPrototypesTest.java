package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.item.PaperCard;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Card prototypes (2026-12-12): a cloned card is the card {@code getCard} builds, IDs and counters included, and a game
 * copy made with clones is the copy made without them.
 */
class CardPrototypesTest {
    private static final File DECKS = new File(System.getProperty("magicdosa.decks", "../../decks"));

    /** Every card of the four training decks (main and sideboard) is cloned, and each clone is the fresh build. */
    @Test
    void everyDeckCardClonesToTheFreshBuild() throws Exception {
        List<String> unsupported = new ArrayList<>();
        String[] diff = new String[1];
        CopyFidelityTest.onGameThread(() -> {
            Set<PaperCard> cards = deckCards();
            Game warm = game();
            int id = 100;
            for (PaperCard pc : cards) {
                CardPrototypes.getCard(pc, warm.getPlayers().get(0), id++, warm); // builds the plan
            }
            CardPrototypes.UNSUPPORTED_WHY.forEach((k, v) -> unsupported.add(k + ": " + v));
            // two games made alike: one gets every card from getCard, the other the clones, in the same order
            Game fresh = game();
            Game cloned = game();
            long clones = CardPrototypes.CLONES.get();
            id = 100;
            for (PaperCard pc : cards) {
                Player of = fresh.getPlayers().get(id % 2);
                Player oc = cloned.getPlayers().get(id % 2);
                Card a = CardFactory.getCard(pc, of, id, fresh);
                Card b = CardPrototypes.getCard(pc, oc, id, cloned);
                String d = CardPrototypes.Compare.graphs(a, b, fresh, of, cloned, oc, pc);
                if (d != null && diff[0] == null) {
                    diff[0] = pc.getName() + ": " + d;
                }
                id++;
            }
            assertEquals(cards.size(), CardPrototypes.CLONES.get() - clones, "every card cloned");
            String games = CardPrototypes.Compare.games(fresh, cloned);
            if (games != null && diff[0] == null) {
                diff[0] = "games: " + games;
            }
        });
        assertTrue(unsupported.isEmpty(), "unsupported: " + unsupported);
        assertNull(diff[0]);
    }

    /** A copy of a game with cards in every zone, tokens and a sideboard: the same with and without prototypes. */
    @Test
    void aGameCopyIsTheSameWithPrototypes() throws Exception {
        String[] diff = new String[1];
        CopyFidelityTest.onGameThread(() -> {
            Game game = CopyFidelityTest.game("turn=4", "activeplayer=human", "activephase=MAIN1",
                "humanbattlefield=Monastery Swiftspear;Steam Vents;Spirebluff Canal;T:r_1_1_monk_prowess;T:c_a_food_sac;Cori-Steel Cutter",
                "humanhand=Lightning Bolt;Murktide Regent;Expressive Iteration",
                "humangraveyard=Unholy Heat;Preordain",
                "aibattlefield=Dragon's Rage Channeler;Island;Mountain",
                "aihand=Counterspell;Spell Pierce", "aiexile=Brazen Borrower");
            boolean on = CardPrototypes.ON;
            try {
                CardPrototypes.ON = false;
                Game plain = new GameCopier(game).withStack(true).withSideboards(true).makeCopy();
                CardPrototypes.ON = true;
                new GameCopier(game).withStack(true).withSideboards(true).makeCopy(); // plans built
                Game withClones = new GameCopier(game).withStack(true).withSideboards(true).makeCopy();
                CardPrototypes.ON = false;
                Game plainAgain = new GameCopier(game).withStack(true).withSideboards(true).makeCopy();
                assertNull(CardPrototypes.Compare.games(plain, plainAgain), "copies without prototypes alike");
                diff[0] = CardPrototypes.Compare.games(plain, withClones);
            } finally {
                CardPrototypes.ON = on;
            }
        });
        assertNull(diff[0]);
    }

    private static Set<PaperCard> deckCards() {
        Set<PaperCard> cards = new LinkedHashSet<>();
        for (String name : List.of("IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck")) {
            Deck d = DeckFiles.load(new File(DECKS, name));
            for (DeckSection s : List.of(DeckSection.Main, DeckSection.Sideboard)) {
                if (d.has(s)) {
                    for (Map.Entry<PaperCard, Integer> e : d.get(s)) {
                        cards.add(e.getKey());
                    }
                }
            }
        }
        return cards;
    }

    private static Game game() {
        Deck deck = DeckFiles.load(new File(DECKS, "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "card-prototypes-test"));
        game.setNoGUIUser();
        return game;
    }
}
