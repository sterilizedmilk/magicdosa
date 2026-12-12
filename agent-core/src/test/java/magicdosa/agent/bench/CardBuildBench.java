package magicdosa.agent.bench;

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
import magicdosa.agent.ForgeTestSetup;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Cost of building cards from their scripts ({@code CardFactory.getCard}, what a game copy does per card): every card of
 * the four training decks (main and sideboard), built again and again into one game. Run it under JFR to see where the
 * time goes. Args: {@code <decks dir> [rounds]}.
 */
public final class CardBuildBench {
    public static void main(String[] args) throws Exception {
        ForgeTestSetup.keys();
        File dir = new File(args[0]);
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 2000;
        List<PaperCard> cards = new ArrayList<>();
        Deck first = null;
        for (String name : List.of("IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck")) {
            Deck d = DeckFiles.load(new File(dir, name));
            first = first == null ? d : first;
            for (DeckSection s : List.of(DeckSection.Main, DeckSection.Sideboard)) {
                if (d.has(s)) {
                    for (Map.Entry<PaperCard, Integer> e : d.get(s)) {
                        for (int i = 0; i < e.getValue(); i++) {
                            cards.add(e.getKey());
                        }
                    }
                }
            }
        }
        final Deck deck = first;
        Thread t = new Thread(() -> {
            List<RegisteredPlayer> ps = new ArrayList<>();
            RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
            a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
            RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
            b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
            ps.add(a);
            ps.add(b);
            Game game = null;
            Player owner = null;
            long sink = 0;
            int id = 100000;
            for (int r = 0; r < rounds; r++) {
                if (r % 20 == 0) {
                    // a fresh game now and then: the cards built stay registered with their game
                    game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "card-build-bench"));
                    game.setNoGUIUser(); // as a search copy is (GameCopier): dummy card views
                    owner = game.getPlayers().get(0);
                }
                long t0 = System.nanoTime();
                for (PaperCard pc : cards) {
                    Card c = CardFactory.getCard(pc, owner, id++, game);
                    sink += c.getSpellAbilities().size();
                }
                long dt = System.nanoTime() - t0;
                if (r % 200 == 0 || r == rounds - 1) {
                    System.out.printf("round %d: %d cards, %.3f ms, %.2f us/card%n", r, cards.size(), dt / 1e6, dt / 1e3 / cards.size());
                }
            }
            System.out.println("sink " + sink);
        }, "Game-card-build-bench");
        t.start();
        t.join();
    }
}
