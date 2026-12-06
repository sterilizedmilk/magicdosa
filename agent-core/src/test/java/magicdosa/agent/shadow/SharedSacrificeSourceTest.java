package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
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
import magicdosa.adapter.forge.ManaPayments;
import magicdosa.agent.DeckFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gilded Geese share the Food they sacrifice for mana (convoke-1207 M, Yawgmoth mirror: two Geese and one Food were
 * counted as two units, so "cannot pay {1}" and Forge refused the action: cvm-0-g1 D253 Birthing Ritual {1}{G},
 * cvm-0-g3 D531 and cvm-4-g1 D1147 the Food's own "{2}, {T}, Sacrifice this: gain 3 life", which also takes the only
 * Food from the Geese).
 */
class SharedSacrificeSourceTest {

    @Test
    void geeseShareTheFoodTheySacrifice() throws Exception {
        Scenario.keys(); // Forge, once per JVM
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-shared-sacrifice-test"); // a "Game" thread: GameAction.invoke runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static Game game(String... battlefield) {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "Yawgmoth.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "shared-sacrifice-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=5", "activeplayer=human", "activephase=MAIN1", "humanlife=13", "ailife=19",
            "humanlibrary=Forest;Forest", "ailibrary=Forest;Forest", "humanhand=Birthing Ritual",
            "humanbattlefield=" + String.join(";", battlefield)));
        st.applyToGame(game);
        return game;
    }

    private static SpellAbility foodAbility(Player p) {
        Card food = p.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().contains("Food")).findFirst().orElseThrow();
        SpellAbility sa = food.getSpellAbilities().stream().filter(SpellAbility::isActivatedAbility).findFirst().orElseThrow();
        sa.setActivatingPlayer(p);
        return sa;
    }

    private static SpellAbility ritual(Player p) {
        SpellAbility sa = p.getCardsIn(ZoneType.Hand).get(0).getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        return sa;
    }

    private static void check() {
        // two Geese, one Food, nothing else: one unit of mana, and none for the Food's own ability (it is the Food)
        Game g = game("Gilded Goose", "Gilded Goose", "T:c_a_food_sac");
        Player p = g.getPlayers().get(0);
        assertFalse(ManaPayments.payableNow(p, ritual(p)), "Birthing Ritual {1}{G}: the Geese share one Food");
        assertFalse(ManaPayments.payableNow(p, foodAbility(p)), "Food {2}: the Food is sacrificed by its own ability");

        // a Forest more: Forest + one Goose pay {1}{G}; the Food's {2} still has the Forest only
        g = game("Gilded Goose", "Gilded Goose", "T:c_a_food_sac", "Forest");
        p = g.getPlayers().get(0);
        assertTrue(ManaPayments.payableNow(p, ritual(p)), "Forest and one Goose");
        assertFalse(ManaPayments.payableNow(p, foodAbility(p)), "the Geese cannot sacrifice the Food being sacrificed");

        // two Foods: both Geese make mana; the Food's ability leaves one Food for one Goose
        g = game("Gilded Goose", "Gilded Goose", "T:c_a_food_sac", "T:c_a_food_sac");
        p = g.getPlayers().get(0);
        assertTrue(ManaPayments.payableNow(p, ritual(p)), "two Foods, two Geese");
        assertFalse(ManaPayments.payableNow(p, foodAbility(p)), "one Food left: one unit for {2}");
        g = game("Gilded Goose", "Gilded Goose", "T:c_a_food_sac", "T:c_a_food_sac", "Forest");
        p = g.getPlayers().get(0);
        assertTrue(ManaPayments.payableNow(p, foodAbility(p)), "Forest and a Goose with the other Food");
    }
}
