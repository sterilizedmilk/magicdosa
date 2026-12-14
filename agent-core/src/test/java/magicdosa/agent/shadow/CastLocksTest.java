package magicdosa.agent.shadow;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import magicdosa.adapter.forge.CastLocks;
import magicdosa.adapter.forge.SnapshotBuilder;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Castable inputs and potential casts (encoder 13) count only the statics that forbid a cast outright, not those that
 * only limit timing (user 12-14, option 가). In seat 0's turn, with Teferi, Time Raveler, Gaddock Teeg and High Noon on
 * seat 0's battlefield: seat 1's Lightning Bolt stays castable (Teferi only makes it wait for sorcery speed, though
 * Forge's own check refuses it now), its Supreme Verdict does not (Teeg), and once seat 1 has cast a spell this turn
 * the Bolt does not either (High Noon's one spell a turn).
 */
class CastLocksTest {

    @Test
    void timingOnlyLocksAreIgnoredAndOutrightLocksCount() throws Exception {
        Scenario s = new Scenario("cast-locks", 5, 0);
        s.seat(0).deck("Plains", 30).deck("Forest", 18).deck("Teferi, Time Raveler", 4).deck("Gaddock Teeg", 4)
            .deck("High Noon", 4)
            .library("Plains", "Plains").hand("Plains")
            .battlefield("Teferi, Time Raveler", "Gaddock Teeg", "High Noon", "Plains", "Forest");
        s.seat(1).deck("Mountain", 20).deck("Plains", 20).deck("Lightning Bolt", 10).deck("Supreme Verdict", 10)
            .library("Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt", "Supreme Verdict")
            .battlefield("Mountain", "Plains", "Plains", "Plains");
        SnapshotBuilder.Result built = s.build();
        Game game = built.game();
        Player p1 = game.getPlayers().get(1);
        assertFalse(p1.canCastSorcery(), "seat 1 could cast a sorcery in seat 0's turn");
        Card bolt = inHand(p1, "Lightning Bolt", 0);
        Card verdict = inHand(p1, "Supreme Verdict", 0);
        SpellAbility boltSpell = bolt.getFirstSpellAbility();
        SpellAbility verdictSpell = verdict.getFirstSpellAbility();

        boltSpell.setActivatingPlayer(p1);
        assertFalse(boltSpell.checkRestrictions(bolt, p1), "Forge's own check does not refuse the Bolt under Teferi");
        assertFalse(CastLocks.locked(p1, bolt, boltSpell), "Teferi (sorcery speed only) locked the Bolt");
        assertTrue(CastLocks.locked(p1, verdict, verdictSpell), "Teeg did not lock Supreme Verdict");

        // seat 1 has cast its other Bolt this turn
        Card other = inHand(p1, "Lightning Bolt", 1);
        SpellAbility cast = other.getFirstSpellAbility();
        cast.setActivatingPlayer(p1);
        game.getStack().getSpellsCastThisTurn().add(cast);
        assertTrue(CastLocks.locked(p1, bolt, boltSpell), "High Noon did not lock a second spell this turn");
    }

    private static Card inHand(Player p, String name, int i) {
        return p.getCardsIn(ZoneType.Hand).stream().filter(c -> c.getName().equals(name)).skip(i).findFirst().orElseThrow();
    }
}
