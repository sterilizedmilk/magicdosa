package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A spell cast for an alternative cost (Lava Dart's flashback, sacrificing a Mountain) is copied onto a search copy's
 * stack: the copier looked it up among the card's own abilities by its text, which a flashback cast does not match, and
 * left it out ("stack not copied: 0 of 1", about 3,200 failed simulations in gate 1 step 3).
 */
class GameCopierStackTest {

    @Test
    void flashbackSpellOnTheStackIsCopied() throws Exception {
        Scenario.keys(); // Forge, once per JVM
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copier-stack-test"); // a "Game" thread: GameAction.invoke runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    /**
     * 2026-11-29 pre-gen0 audit S2: a spell on the stack paid with mana. Putting it on the copy's stack is no cast: before,
     * MagicStack.add counted its paying mana (the original players' mana) as spent by the original player, queueing a
     * ManaExpend trigger in the original game and raising its expentThisTurn, and counted the spell cast once more in the
     * copy (spells_cast_this_turn).
     */
    @Test
    void copyingAPaidSpellLeavesTheOriginalAlone() throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                checkPaid();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copier-stack-paid-test");
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static void checkPaid() throws Exception {
        Game game = game("copier-stack-paid-test", "humanhand=Lightning Bolt", "humanbattlefield=Mountain;Island");
        Player human = game.getPlayers().get(0);
        Player ai = game.getPlayers().get(1);
        Card bolt = human.getCardsIn(ZoneType.Hand).get(0);
        Card mountain = human.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Mountain"))
            .findFirst().orElseThrow();
        SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(human);
        sa.getTargets().add(ai);
        mountain.tap(true, null, null);
        sa.getPayingMana().add(new forge.game.mana.Mana((byte) forge.card.MagicColor.RED, mountain, null, human));
        Card onStack = game.getAction().moveToStack(bolt, sa);
        sa.setHostCard(onStack);
        game.getStack().addAndUnfreeze(sa);
        assertEquals(1, game.getStack().size(), "Lightning Bolt is on the stack");
        java.lang.reflect.Field f = forge.game.trigger.TriggerHandler.class.getDeclaredField("waitingTriggers");
        f.setAccessible(true);
        int waiting = ((List<?>) f.get(game.getTriggerHandler())).size();
        int expent = human.getExpentThisTurn();
        int cast = human.getSpellsCastThisTurn();

        Game copy = new GameCopier(game).withStack(true).makeCopy();
        assertEquals(1, copy.getStack().size(), "Lightning Bolt is on the copy's stack");
        assertEquals(waiting, ((List<?>) f.get(game.getTriggerHandler())).size(), "the original's waiting triggers");
        assertEquals(expent, human.getExpentThisTurn(), "the original's mana spent this turn");
        assertEquals(cast, copy.getPlayers().get(0).getSpellsCastThisTurn(), "spells cast this turn in the copy");
        SpellAbility copied = copy.getStack().peekAbility();
        assertEquals(1, copied.getPayingMana().size(), "the copy's spell keeps its paying mana");
        assertSame(copy.getPlayers().get(0), copied.getPayingMana().get(0).getPlayer(), "as the copy's player's mana");
        assertSame(1, sa.getPayingMana().size(), "the original spell's paying mana is untouched");
    }

    /**
     * A spell on the stack whose target is gone: a Cori-Steel Cutter Monk token that died after Lightning Bolt targeted
     * it (a token that leaves the battlefield ceases to exist). Its target had no copy: "Couldn't map Monk Token", the
     * entry left out, the copy failed ("stack not copied: 0 of 1", F1 run 1, 2026-12-04). The copy now has the spell with
     * a stand-in target in no zone, and it resolves as with an illegal target.
     */
    @Test
    void aSpellWhoseTargetIsGoneIsCopiedAndResolves() throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                Game game = game("copier-stack-gone-test", "humanhand=Lightning Bolt", "humanbattlefield=Mountain");
                Player human = game.getPlayers().get(0);
                Player ai = game.getPlayers().get(1);
                Card bolt = human.getCardsIn(ZoneType.Hand).get(0);
                // Cori-Steel Cutter's Monk token
                Card monk = forge.game.card.CardFactory.getCard(
                    forge.StaticData.instance().getAllTokens().getToken("w_1_1_monk_prowess"), ai, game);
                monk = game.getAction().moveToPlay(monk, ai, null, null);
                SpellAbility sa = bolt.getFirstSpellAbility();
                sa.setActivatingPlayer(human);
                sa.getTargets().add(monk);
                Card onStack = game.getAction().moveToStack(bolt, sa);
                sa.setHostCard(onStack);
                game.getStack().addAndUnfreeze(sa);
                game.getAction().moveToGraveyard(monk, null, null); // the token dies: it is in no zone now
                assertEquals(1, game.getStack().size(), "Lightning Bolt is on the stack");

                Game copy = new GameCopier(game).withStack(true).makeCopy();
                assertEquals(1, copy.getStack().size(), "Lightning Bolt is on the copy's stack");
                Card target = copy.getStack().peekAbility().getTargets().getFirstTargetedCard();
                assertEquals(null, target == null ? null : target.getZone(), "its target is in no zone in the copy");
                int life = copy.getPlayers().get(1).getLife();
                copy.getStack().resolveStack();
                assertEquals(0, copy.getStack().size(), "the copy's Lightning Bolt resolved");
                assertEquals(life, copy.getPlayers().get(1).getLife(), "and did nothing");
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copier-stack-gone-test");
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    /**
     * An activated ability on the stack whose source is a token sacrificed as its cost: a Food token's "{2}, {T},
     * Sacrifice: gain 3 life" (Samwise Gamgee's Food, Yawgmoth deck). The token is in no zone of the game once it was
     * sacrificed, so the ability's source had no copy: "Couldn't map Food Token zone=Graveyard current=none" in copyStack
     * and the anchor copy failed (search-cost 12-06 Azorius vs Yawgmoth, seed 6480000, game 1 turn 11: the shadow
     * stopped). The copy now puts the ability on its stack with a last-known copy of the token as its source, and it
     * resolves as in the real game.
     */
    @Test
    void anAbilityWhoseSacrificedTokenSourceIsGoneIsCopiedAndResolves() throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                Game game = game("copier-stack-food-test", "humanbattlefield=Mountain;Island");
                Player human = game.getPlayers().get(0);
                Card food = forge.game.card.CardFactory.getCard(
                    forge.StaticData.instance().getAllTokens().getToken("c_a_food_sac"), human, game);
                food = game.getAction().moveToPlay(food, human, null, null);
                SpellAbility sa = food.getSpellAbilities().stream().filter(SpellAbility::isActivatedAbility)
                    .findFirst().orElseThrow();
                sa.setActivatingPlayer(human);
                game.getAction().moveToGraveyard(food, sa, null); // sacrificed as its cost: a token, gone
                game.getStack().addAndUnfreeze(sa);
                assertEquals(1, game.getStack().size(), "the Food ability is on the stack");
                assertEquals(null, game.getCardState(sa.getHostCard(), null), "its source is no object of the game");

                Game copy = new GameCopier(game).withStack(true).makeCopy();
                assertEquals(1, copy.getStack().size(), "the Food ability is on the copy's stack");
                assertEquals(null, copy.getStack().peekAbility().getHostCard().getZone(),
                    "its source is in no zone in the copy");
                int life = copy.getPlayers().get(0).getLife();
                copy.getStack().resolveStack();
                assertEquals(0, copy.getStack().size(), "the copy's Food ability resolved");
                assertEquals(life + 3, copy.getPlayers().get(0).getLife(), "and gained 3 life");
                assertEquals(20, human.getLife(), "the original is untouched");
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copier-stack-food-test");
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static Game game(String name, String... state) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, name));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        List<String> lines = new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1",
            "humanlife=20", "ailife=20", "humanlibrary=Island;Island;Island;Island", "ailibrary=Island;Island;Island;Island",
            "aibattlefield=Island"));
        lines.addAll(Arrays.asList(state));
        st.parse(lines);
        st.applyToGame(game);
        return game;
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
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "copier-stack-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Island;Island;Island", "ailibrary=Island;Island;Island;Island",
            "humangraveyard=Lava Dart", "humanbattlefield=Mountain;Island", "aibattlefield=Island"));
        st.applyToGame(game);
        Player human = game.getPlayers().get(0);
        Player ai = game.getPlayers().get(1);
        Card dart = human.getCardsIn(ZoneType.Graveyard).get(0);
        SpellAbility base = dart.getFirstSpellAbility();
        base.setActivatingPlayer(human);
        SpellAbility flashback = null;
        for (SpellAbility alt : GameActionUtil.getAlternativeCosts(base, human, false)) {
            if (alt.isFlashback()) {
                flashback = alt;
            }
        }
        assertTrue(flashback != null, "Lava Dart has a flashback cast from the graveyard");
        flashback.setActivatingPlayer(human);
        flashback.getTargets().add(ai);
        // mana it was paid with (the copy of an alternative-cost cast is a clone, which keeps the paying mana: the
        // path on which copying queued a ManaExpend trigger in the original game, audit S2)
        Card island = human.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Island"))
            .findFirst().orElseThrow();
        flashback.getPayingMana().add(new forge.game.mana.Mana((byte) forge.card.MagicColor.BLUE, island, null, human));
        Card onStack = game.getAction().moveToStack(dart, flashback);
        flashback.setHostCard(onStack);
        game.getStack().addAndUnfreeze(flashback);
        assertEquals(1, game.getStack().size(), "the flashback spell is on the stack");

        java.lang.reflect.Field f = forge.game.trigger.TriggerHandler.class.getDeclaredField("waitingTriggers");
        f.setAccessible(true);
        int waiting = ((List<?>) f.get(game.getTriggerHandler())).size();
        int expent = human.getExpentThisTurn();
        Game copy = new GameCopier(game).withStack(true).makeCopy();
        assertEquals(1, copy.getStack().size(), "the flashback spell is on the copy's stack");
        assertEquals(waiting, ((List<?>) f.get(game.getTriggerHandler())).size(), "the original's waiting triggers");
        assertEquals(expent, human.getExpentThisTurn(), "the original's mana spent this turn");
        SpellAbility copied = copy.getStack().peekAbility();
        assertTrue(copied.isFlashback(), "still the flashback cast");
        assertSame(copy, copied.getActivatingPlayer().getGame(), "cast by the copy's player");
        assertSame(copy.getPlayers().get(1), copied.getTargets().getFirstTargetedPlayer(), "aimed at the copy's player");

        // resolved in the copy, the flashback spell is exiled as in the original game (mxs-32-g2 turn 8: it went to
        // the copy's graveyard, so the copy offered flashback again where the real game passed: 36 roots that did not
        // match and 24 failed simulations at the scry that followed)
        copy.getStack().resolveStack();
        Player copyHuman = copy.getPlayers().get(0);
        assertEquals("[Lava Dart] []", names(copyHuman.getCardsIn(ZoneType.Exile)) + " "
            + names(copyHuman.getCardsIn(ZoneType.Graveyard)), "the copy's exile and graveyard after it resolved");
        game.getStack().resolveStack();
        assertEquals("[Lava Dart] []", names(human.getCardsIn(ZoneType.Exile)) + " "
            + names(human.getCardsIn(ZoneType.Graveyard)), "the original's exile and graveyard after it resolved");
    }

    private static List<String> names(Iterable<Card> cards) {
        List<String> out = new ArrayList<>();
        for (Card c : cards) {
            out.add(c.getName());
        }
        return out;
    }
}
