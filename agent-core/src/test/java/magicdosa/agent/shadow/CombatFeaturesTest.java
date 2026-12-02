package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.search.CombatFeatures;
import magicdosa.agent.search.ManaFeatures;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.CombatOutlook;
import magicdosa.protocol.v1.CombatSummary;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Protocol 21's combat summary on Forge boards: this turn's attack before combat (best blocks and no blocks), the
 * opponent's next turn, the attack after combat damage moving to the next turn, and Forge AI's burn estimate from the
 * seat's own hand. Also the request and answer plumbing (attach, record, asEncoded).
 */
class CombatFeaturesTest {

    @Test
    void summariesOnForgeBoards() throws Exception {
        Scenario.keys(); // Forge, once per JVM
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-combat-features-test"); // a "Game" thread: GameAction.invoke runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static void check() throws Exception {
        // seat 0 (active, main 1): Craw Wurm 6/4 and Grizzly Bears 2/2 against Llanowar Elves; Lightning Bolt in hand
        Game g = newGame("MAIN1", "Craw Wurm;Grizzly Bears;Mountain", "Llanowar Elves", "Lightning Bolt", 5);
        CombatSummary s = CombatFeatures.summary(g, 0, DecisionType.DECISION_TYPE_PRIORITY);
        CombatOutlook mine = s.getMyAttack();
        assertTrue(mine.getThisTurn());
        assertEquals(2, mine.getMinDamage(), "the Elves block the Wurm");
        assertEquals(8, mine.getMaxDamage());
        assertEquals(5, mine.getDefenderLife());
        assertFalse(mine.getApproximate());
        // encoder 10 item 2: the reach this turn, the Elves' block and Lightning Bolt paid by the Mountain: 2 + 3 >= 5
        var reach = magicdosa.agent.search.DamageReachFeatures.reach(g, g.getRegisteredPlayers().get(0),
            g.getRegisteredPlayers().get(1), DecisionType.DECISION_TYPE_PRIORITY,
            magicdosa.protocol.v1.Observation.getDefaultInstance(), null, false);
        assertEquals(2, reach.getCombatMin());
        assertEquals(8, reach.getCombatMax());
        assertEquals(3, reach.getBurn(), "Lightning Bolt, paid by the Mountain");
        assertEquals(5, reach.getTotalMin());
        assertEquals(11, reach.getTotalMax());
        assertTrue(reach.getLethalConfirmed());
        assertTrue(reach.getLethalPossible());
        CombatOutlook theirs = s.getOpponentAttack();
        assertFalse(theirs.getThisTurn(), "the opponent attacks next turn");
        assertEquals(1, theirs.getMaxDamage());
        assertEquals(0, theirs.getMinDamage(), "the Bears or the Wurm block the Elves");
        // the other seat's view: the same attacks, mirrored; its hand holds no burn
        CombatSummary other = CombatFeatures.summary(g, 1, DecisionType.DECISION_TYPE_PRIORITY);
        assertEquals(mine, other.getOpponentAttack());
        assertEquals(theirs, other.getMyAttack());
        var otherReach = magicdosa.agent.search.DamageReachFeatures.reach(g, g.getRegisteredPlayers().get(1),
            g.getRegisteredPlayers().get(0), DecisionType.DECISION_TYPE_PRIORITY,
            magicdosa.protocol.v1.Observation.getDefaultInstance(), null, false);
        assertEquals(0, otherReach.getBurn());
        assertEquals(0, otherReach.getCombatMax(), "not its turn");

        // after combat (main 2): seat 0's next attack is its next turn
        Game after = newGame("MAIN2", "Craw Wurm;Grizzly Bears", "Llanowar Elves", "", 5);
        CombatOutlook next = CombatFeatures.summary(after, 0, DecisionType.DECISION_TYPE_PRIORITY).getMyAttack();
        assertFalse(next.getThisTurn());
        assertEquals(8, next.getMaxDamage());

        // plumbing: attached to the request, recorded on the answer, restored from a logged pair
        DecisionRequest r = DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY).build();
        DecisionRequest withSummary = CombatFeatures.attach(r, g);
        assertEquals(s, withSummary.getObservation().getCombatSummary());
        DecisionResponse resp = CombatFeatures.record(withSummary, DecisionResponse.getDefaultInstance());
        assertEquals(s, resp.getCombatSummary());
        assertEquals(withSummary, CombatFeatures.asEncoded(r, resp));
        assertEquals(r, CombatFeatures.asEncoded(r, DecisionResponse.getDefaultInstance()));
        assertTrue(withSummary.getObservation().hasAvailableMana(), "protocol 25: attached with the combat summary");
        assertEquals(withSummary.getObservation().getAvailableMana(), resp.getAvailableMana());

        // available mana (protocol 25): Mountain, Island and a Llanowar Elves able to tap; the tapped Forest does not count
        Game mana = newGame("MAIN1", "Mountain;Island;Llanowar Elves;Forest|Tapped", "", "", 20);
        AvailableMana m = ManaFeatures.summary(mana, 0);
        assertEquals(3, m.getTotal());
        assertFalse(m.getApproximate());
        Map<String, Integer> sets = new HashMap<>();
        m.getColorSetsList().forEach(cs -> sets.put(cs.getColors(), cs.getAmount()));
        assertEquals(1, sets.get("U"));
        assertEquals(1, sets.get("R"));
        assertEquals(1, sets.get("G"));
        assertEquals(2, sets.get("UR"));
        assertEquals(3, sets.get("UBRG"));
        assertFalse(sets.containsKey("W"), "no white source");
        assertEquals(0, ManaFeatures.summary(mana, 1).getTotal(), "the other seat has no sources");
    }

    private static Game newGame(String phase, String mine, String theirs, String myHand, int theirLife) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "combat-features-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        List<String> lines = new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=" + phase,
            "humanlife=20", "ailife=" + theirLife, "humanlibrary=Island;Island;Island", "ailibrary=Island;Island;Island",
            "humanbattlefield=" + mine));
        if (!theirs.isEmpty()) {
            lines.add("aibattlefield=" + theirs);
        }
        if (!myHand.isEmpty()) {
            lines.add("humanhand=" + myHand);
        }
        st.parse(lines);
        st.applyToGame(game);
        return game;
    }
}
