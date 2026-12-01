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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Copy-cost item 2: a card cloned from its prototype is the card {@code CardFactory.getCard} builds at the same point,
 * ability IDs and the counters it leaves included, for every card of our decks (training and retired, main and
 * sideboard), in the game the prototype was built in and in another game.
 */
class CardPrototypesTest {
    private static final File DECKS = new File(System.getProperty("magicdosa.decks", "../../decks"));

    private static Game game(Deck a, Deck b) {
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer p1 = new RegisteredPlayer(a);
        p1.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer p2 = new RegisteredPlayer(b);
        p2.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(p1);
        ps.add(p2);
        Game g = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "prototypes"));
        g.setNoGUIUser();
        return g;
    }

    @Test
    void clonesEqualFreshCardsWithTheirIds() throws Exception {
        magicdosa.agent.ForgeTestSetup.keys();
        Map<String, PaperCard> cards = new LinkedHashMap<>();
        List<Deck> decks = new ArrayList<>();
        for (String f : new String[] {"IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck",
                "retired/EsperBlink.dck", "retired/Broodscale.dck"}) {
            Deck d = DeckFiles.load(new File(DECKS, f));
            decks.add(d);
            for (DeckSection s : new DeckSection[] {DeckSection.Main, DeckSection.Sideboard, DeckSection.Commander}) {
                if (d.has(s)) {
                    d.get(s).toFlatList().forEach(pc -> cards.putIfAbsent(pc.getName(), pc));
                }
            }
        }
        Map<String, String> failures = new TreeMap<>();
        Map<String, Integer> shared = new TreeMap<>();
        Map<String, Integer> sharedWithProto = new TreeMap<>();
        Throwable[] thrown = {null};
        // on a game thread of its own: prototypes are kept per thread
        Thread t = new Thread(() -> {
            try {
                boolean on = CardPrototypes.ON;
                CardPrototypes.CLONED.reset();
                CardPrototypes.DIFFERED.reset();
                CardPrototypes.BUILT.reset();
                CardPrototypes.ON = true;
                try {
                    CardPrototypes.clear();
                    Game g1 = game(decks.get(0), decks.get(1));
                    Game g2 = game(decks.get(2), decks.get(3));
                    int id = 5000;
                    for (int round = 0; round < 3; round++) {
                        Game g = round == 2 ? g2 : g1;
                        Player owner = g.getPlayers().get(round % 2);
                        for (PaperCard pc : cards.values()) {
                            id++;
                            // move the counters on a little, so prototype and clone stand at different counters
                            AbilityIdCounters.advance(g, new int[] {round + 1, 2 * round, round, 1});
                            int[] base = AbilityIdCounters.read(g);
                            Card fresh = CardFactory.getCard(pc, owner, id, g);
                            int[] afterFresh = AbilityIdCounters.read(g);
                            for (int k = 0; k < AbilityIdCounters.KINDS; k++) {
                                AbilityIdCounters.set(g, k, base[k]);
                            }
                            Card clone = CardPrototypes.card(pc, owner, id, g);
                            int[] afterClone = AbilityIdCounters.read(g);
                            String why = !Arrays.equals(afterFresh, afterClone)
                                ? "counters " + Arrays.toString(afterFresh) + " vs " + Arrays.toString(afterClone)
                                : sameAs(fresh, clone, shared);
                            if (why == null) {
                                // what is built on first use (static and replacement lists, keywords, spells) takes the
                                // same IDs on both
                                int[] c0 = AbilityIdCounters.read(g);
                                use(fresh);
                                int[] c1 = AbilityIdCounters.read(g);
                                for (int k = 0; k < AbilityIdCounters.KINDS; k++) {
                                    AbilityIdCounters.set(g, k, c0[k]);
                                }
                                use(clone);
                                int[] c2 = AbilityIdCounters.read(g);
                                if (!Arrays.equals(AbilityIdCounters.delta(c0, c1), AbilityIdCounters.delta(c0, c2))) {
                                    why = "first use took " + Arrays.toString(AbilityIdCounters.delta(c0, c1)) + " vs "
                                        + Arrays.toString(AbilityIdCounters.delta(c0, c2));
                                } else {
                                    why = sameAs(fresh, clone, shared);
                                }
                            }
                            if (why != null) {
                                failures.putIfAbsent(pc.getName(), "round " + round + ": " + why);
                            }
                            Card proto = CardPrototypes.prototypeOf(pc);
                            if (proto != null && proto != clone) {
                                CardPrototypes.Pair pp = new CardPrototypes.Pair(false);
                                pp.shared = sharedWithProto;
                                pp.world.put(proto, clone);
                                pp.world.put(proto.getGame(), g);
                                pp.world.put(proto.getOwner(), owner);
                                for (var st : proto.getStates()) {
                                    pp.world.put(proto.getState(st), clone.getState(st));
                                }
                                pp.walkFields(proto, clone);
                            }
                        }
                    }
                    // a rough timing (not asserted): every card built from its script, then cloned, a few rounds
                    Game g = game(decks.get(0), decks.get(1));
                    Player owner = g.getPlayers().get(0);
                    long tFresh = 0, tClone = 0;
                    for (int r = 0; r < 6; r++) {
                        long t0 = System.nanoTime();
                        for (PaperCard pc : cards.values()) {
                            CardFactory.getCard(pc, owner, ++id, g);
                        }
                        long t1 = System.nanoTime();
                        for (PaperCard pc : cards.values()) {
                            CardPrototypes.card(pc, owner, ++id, g);
                        }
                        long t2 = System.nanoTime();
                        if (r >= 2) {
                            tFresh += t1 - t0;
                            tClone += t2 - t1;
                        }
                    }
                    System.out.printf("prototypes timing: getCard %.3f ms, clone %.3f ms per %d cards%n",
                        tFresh / 4e6, tClone / 4e6, cards.size());
                } finally {
                    CardPrototypes.ON = on;
                    CardPrototypes.clear();
                }
            } catch (Throwable e) {
                thrown[0] = e;
            }
        }, "Game-prototypes-test");
        t.start();
        t.join();
        if (thrown[0] != null) {
            throw new AssertionError(thrown[0]);
        }
        System.out.println("prototypes: " + cards.size() + " cards, " + CardPrototypes.line());
        System.out.println("objects shared by fresh card and clone: " + shared);
        System.out.println("objects shared by prototype and clone: " + sharedWithProto);
        failures.forEach((k, v) -> System.out.println("  differs: " + k + " -> " + v));
        assertEquals(Map.of(), failures);
        // every card is cloned in all three rounds (none fell back to its script)
        assertEquals(0, CardPrototypes.DIFFERED.sum(), CardPrototypes.line());
        assertTrue(CardPrototypes.CLONED.sum() >= 3L * cards.size(), CardPrototypes.line());
    }

    private static void use(Card c) {
        for (var st : c.getStates()) {
            var s = c.getState(st);
            s.getStaticAbilities();
            s.getReplacementEffects();
            s.getSpellAbilities();
            s.getTriggers();
            s.getCachedKeywords();
        }
        c.getStaticAbilities();
        c.getReplacementEffects();
        c.getSpellAbilities();
        c.getTriggers();
        c.getKeywords();
    }

    private static String sameAs(Card fresh, Card clone, Map<String, Integer> shared) throws ReflectiveOperationException {
        CardPrototypes.Pair pair = new CardPrototypes.Pair(false);
        pair.compareIds = true;
        pair.shared = shared;
        pair.world.put(fresh, clone);
        for (var st : fresh.getStates()) {
            if (clone.hasState(st)) {
                pair.world.put(fresh.getState(st), clone.getState(st));
            }
        }
        return pair.walkFields(fresh, clone) ? null : pair.difference;
    }
}
