package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.item.PaperCard;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which cards of the four training decks {@link CardPrototypes} can clone (and why not), and the time per card of a
 * clone against {@code getCard}, warm, one thread. Args: {@code <decks dir> [rounds]}.
 */
public final class CardPrototypeProbe {
    public static void main(String[] args) throws Exception {
        ForgeTestSetup.keys();
        File dir = new File(args[0]);
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 600;
        List<PaperCard> cards = new ArrayList<>();
        Set<PaperCard> distinct = new LinkedHashSet<>();
        Deck first = null;
        for (String name : List.of("IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck")) {
            Deck d = DeckFiles.load(new File(dir, name));
            first = first == null ? d : first;
            for (DeckSection s : List.of(DeckSection.Main, DeckSection.Sideboard)) {
                if (d.has(s)) {
                    for (Map.Entry<PaperCard, Integer> e : d.get(s)) {
                        distinct.add(e.getKey());
                        for (int i = 0; i < e.getValue(); i++) {
                            cards.add(e.getKey());
                        }
                    }
                }
            }
        }
        if (args.length > 2) {
            // only the first n distinct cards (a small working set)
            int keep = Integer.parseInt(args[2]);
            List<PaperCard> few = new ArrayList<>(distinct).subList(0, keep);
            cards.removeIf(c -> !few.contains(c));
            distinct.retainAll(few);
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
            Game game = newGame(ps);
            Player owner = game.getPlayers().get(0);
            long t0 = System.nanoTime();
            int id = 1000;
            for (PaperCard pc : distinct) {
                CardPrototypes.getCard(pc, owner, id++, game);
            }
            System.out.printf("plans for %d distinct cards in %.0f ms; unsupported %d%n", distinct.size(),
                (System.nanoTime() - t0) / 1e6, CardPrototypes.UNSUPPORTED_WHY.size());
            CardPrototypes.UNSUPPORTED_WHY.forEach((k, v) -> System.out.println("  unsupported " + k + ": " + v));
            double[] sum = new double[2];
            for (int r = 0; r < rounds; r++) {
                // a new game each round, as each copy is: the cards die with it
                game = newGame(ps);
                owner = game.getPlayers().get(0);
                boolean on = r % 2 == 0;
                CardPrototypes.ON = on;
                long s = java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
                for (PaperCard pc : cards) {
                    CardPrototypes.getCard(pc, owner, id++, game);
                }
                long dt = java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - s;
                if (r >= rounds / 2) {
                    sum[on ? 1 : 0] += dt;
                }
            }
            int n = rounds / 4 * cards.size();
            int[] kinds = new int[5];
            int plans = 0;
            for (CardPrototypes.Plan pl : CardPrototypes.plans()) {
                plans++;
                for (int k = 0; k < 5; k++) {
                    kinds[k] += CardPrototypes.count(pl, k);
                }
            }
            System.out.printf("objects per plan by kind (object, primitive array, reference array, constructed, set): %s over %d plans%n",
                java.util.Arrays.toString(java.util.Arrays.stream(kinds).map(x -> x / Math.max(1, 1)).toArray()), plans);
            System.out.printf("thread CPU per card (second half, %d cards each): getCard %.2f us, clone %.2f us%n", cards.size(),
                sum[0] / 1e3 / n, sum[1] / 1e3 / n);
        }, "Game-card-prototype-probe");
        t.start();
        t.join();
    }

    private static Game newGame(List<RegisteredPlayer> ps) {
        Match m = new Match(new GameRules(GameType.Constructed), ps, "card-prototype-probe");
        Game g = GameCreation.newGame(ps, m.getRules(), m);
        g.markAsSimulationCopy();
        g.setNoGUIUser();
        return g;
    }
}
