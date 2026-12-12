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
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** How big is the object graph a built card owns (what a clone would have to copy)? Args: {@code <decks dir>}. */
public final class CardGraphProbe {
    static final List<String> STOP = List.of("forge.game.Game", "forge.game.player.", "forge.item.", "forge.card.CardRules",
        "forge.card.ICardFace", "forge.card.CardFace", "forge.trackable.Tracker", "forge.StaticData", "java.lang.Class",
        "forge.card.CardEdition", "forge.game.zone.", "forge.ai.", "forge.LobbyPlayer", "forge.card.mana.ManaCost",
        "forge.card.CardType", "forge.card.ColorSet", "java.lang.String", "java.lang.Integer", "java.lang.Boolean",
        "java.lang.Long", "java.lang.Thread", "java.util.concurrent.locks", "java.lang.ref.", "forge.game.GameRules",
        "forge.game.Match", "forge.game.event.");

    public static void main(String[] args) throws Exception {
        ForgeTestSetup.keys();
        File dir = new File(args[0]);
        List<PaperCard> cards = new ArrayList<>();
        Deck first = null;
        for (String name : List.of("IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck")) {
            Deck d = DeckFiles.load(new File(dir, name));
            first = first == null ? d : first;
            for (DeckSection s : List.of(DeckSection.Main, DeckSection.Sideboard)) {
                if (d.has(s)) {
                    for (Map.Entry<PaperCard, Integer> e : d.get(s)) {
                        cards.add(e.getKey());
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
            Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "card-graph-probe"));
            Player owner = game.getPlayers().get(0);
            Map<String, Integer> byClass = new TreeMap<>();
            long total = 0;
            int id = 100000;
            for (PaperCard pc : cards) {
                Card c = CardFactory.getCard(pc, owner, id++, game);
                int n = walk(c, byClass);
                total += n;
                System.out.println(n + " " + pc.getName());
            }
            System.out.println("distinct cards " + cards.size() + ", objects per card " + total / cards.size());
            byClass.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(60)
                .forEach(e -> System.out.println(e.getValue() / cards.size() + "\t" + e.getKey()));
        }, "Game-card-graph-probe");
        t.start();
        t.join();
    }

    static boolean stop(Object o) {
        if (o.getClass().isEnum()) {
            return true;
        }
        String n = o.getClass().getName();
        for (String s : STOP) {
            if (n.startsWith(s)) {
                return true;
            }
        }
        return false;
    }

    static int walk(Object root, Map<String, Integer> byClass) {
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        ArrayDeque<Object> q = new ArrayDeque<>();
        q.add(root);
        seen.put(root, true);
        while (!q.isEmpty()) {
            Object o = q.poll();
            byClass.merge(o.getClass().getName(), 1, Integer::sum);
            List<Object> refs = new ArrayList<>();
            if (o.getClass().isArray()) {
                if (!o.getClass().getComponentType().isPrimitive()) {
                    for (int i = 0; i < Array.getLength(o); i++) {
                        refs.add(Array.get(o, i));
                    }
                }
            } else {
                for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
                    for (Field f : k.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                            continue;
                        }
                        try {
                            f.setAccessible(true);
                            refs.add(f.get(o));
                        } catch (Exception e) {
                            // module-closed JDK internals: not ours
                        }
                    }
                }
            }
            for (Object r : refs) {
                if (r != null && !stop(r) && seen.put(r, true) == null) {
                    q.add(r);
                }
            }
        }
        return seen.size();
    }
}
