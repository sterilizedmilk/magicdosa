package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardState;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The copier makes the same copy of the same state (2026-12-13): Forge's Trigger.copy set the trigger's card state on
 * the original's overriding ability (a shallow clone still shares it), so copying a game holding Mishra's Bauble's
 * queued "next turn" draw cleared that draw's card state in the original, and the second copy of the game differed
 * from the first. Copying must leave the original as it was, and two copies must be alike. Also: the copier set a
 * player's descend count and then filled the graveyards, which counted the permanent cards there again.
 */
class GameCopierAlikeTest {

    @Test
    void copiesOfOneStateAreAlike() throws Exception {
        Scenario.keys(); // Forge, once per JVM
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copier-alike-test"); // a "Game" thread: GameAction.invoke runs inline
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
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "copier-alike-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN2", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Island;Island;Island", "ailibrary=Island;Island;Island;Island",
            "humangraveyard=Mishra's Bauble", "humanbattlefield=Island", "aibattlefield=Island"));
        st.applyToGame(game);
        Player human = game.getPlayers().get(0);
        Card bauble = human.getCardsIn(ZoneType.Graveyard).get(0);
        SpellAbility delayed = null;
        for (SpellAbility sa : bauble.getAllSpellAbilities()) {
            for (SpellAbility sub = sa.getSubAbility(); sub != null && delayed == null; sub = sub.getSubAbility()) {
                if (sub.getApi() == forge.game.ability.ApiType.DelayedTrigger) {
                    delayed = sub;
                }
            }
        }
        assertNotNull(delayed, "Mishra's Bauble has its delayed-trigger part");
        delayed.setActivatingPlayer(human);
        AbilityUtils.resolve(delayed);

        // queued at the cleanup: the command holds the trigger, whose draw keeps the Bauble's card state
        Trigger queued = queuedTrigger(game);
        CardState state = queued.getOverridingAbility().getCardState();
        assertNotNull(state, "the queued draw has its card state");
        assertAlike(game);
        assertSame(state, queued.getOverridingAbility().getCardState(), "copying left the original's draw as it was");

        // registered at the cleanup
        game.getCleanup().executeUntil();
        assertAlike(game);
        assertSame(state, queued.getOverridingAbility().getCardState(), "copying left the original's draw as it was");
    }

    private static void assertAlike(Game game) throws Exception {
        Game first = new GameCopier(game).withSideboards(true).makeCopy();
        Game second = new GameCopier(game).withSideboards(true).makeCopy();
        GameGraphDiff.Result twice = GameGraphDiff.games(first, second, 5);
        assertTrue(twice.same(), "two copies of one state: " + twice.differences);
        // a copy of a copy: its abilities take new IDs (the counters go on from the copy's), but the game is the same;
        // the descend count (the Bauble in the graveyard) was counted again by every copy
        Game ofCopy = new GameCopier(first).withSideboards(true).makeCopy();
        for (int i = 0; i < game.getPlayers().size(); i++) {
            int was = game.getPlayers().get(i).getDescended();
            assertEquals(was, first.getPlayers().get(i).getDescended(), "a copy keeps the descend count");
            assertEquals(was, ofCopy.getPlayers().get(i).getDescended(), "a copy of a copy keeps the descend count");
        }
    }

    private static Trigger queuedTrigger(Game g) throws Exception {
        Field f = forge.game.phase.Phase.class.getDeclaredField("until");
        f.setAccessible(true);
        Object cmd = ((List<?>) f.get(g.getCleanup())).get(0);
        for (Field c : cmd.getClass().getDeclaredFields()) {
            c.setAccessible(true);
            if (c.get(cmd) instanceof Trigger t) {
                return t;
            }
        }
        throw new AssertionError("the queued command holds no trigger");
    }
}
