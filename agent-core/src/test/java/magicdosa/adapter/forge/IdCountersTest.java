package magicdosa.adapter.forge;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 12-02 (no-delegation session, Yawgmoth vs Rakdos on 1448ff8): a read under {@link IdCounters#keeping} made an
 * ability that stayed (a hand card's spell), the counters were rewound, and a later ability took the same ID. Forge tells
 * abilities apart by ID, so Godless Shrine's {W} counted as Ajani's spell being paid (605.3c) and Forge refused the cast.
 */
class IdCountersTest {

    @Test
    void anAbilityMadeInAReadNeverSharesAnIdWithOneMadeLater() throws Exception {
        onGameThread(() -> {
            Game game = game();
            Card host = game.getPlayers().get(0).getCardsIn(ZoneType.Battlefield).get(0);
            int before = new SpellAbility.EmptySa(host).getId();
            SpellAbility inRead = IdCounters.keeping(game, () -> new SpellAbility.EmptySa(host));
            SpellAbility inSecondRead = IdCounters.keeping(game, () -> new SpellAbility.EmptySa(host));
            SpellAbility after = new SpellAbility.EmptySa(host);
            assertEquals(before + 1, after.getId(), "the game's own IDs are as if the reads had not happened");
            assertNotEquals(inRead.getId(), after.getId(), "a read's ability and a later one share an ID");
            assertNotEquals(inRead.getId(), inSecondRead.getId(), "two reads' abilities share an ID");
            assertNotEquals(inSecondRead.getId(), after.getId(), "a read's ability and a later one share an ID");
        });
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
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "id-counters-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanlibrary=Island;Mountain", "ailibrary=Island;Mountain", "humanbattlefield=Mountain",
            "aibattlefield=Island"));
        st.applyToGame(game);
        return game;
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
        }, "Game-id-counters-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }
}
