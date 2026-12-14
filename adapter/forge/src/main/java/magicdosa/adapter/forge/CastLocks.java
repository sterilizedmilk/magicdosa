package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * Static cast and activation restrictions (Gaddock Teeg, Voice of Victory, High Noon's one spell a turn, Silence and
 * Orim's Chant, and the like): Forge's own check ({@link SpellAbility#checkRestrictions}, the
 * {@code CantBeCast} / {@code CantBeActivated} statics), for the castable inputs computed outside the engine's
 * candidate list (encoder 13, 12-14). Timing is not part of it.
 */
public final class CastLocks {

    private CastLocks() {}

    /** Whether a static ability now forbids {@code p} to cast (a spell) or activate {@code sa} of {@code c}. */
    public static boolean locked(Player p, Card c, SpellAbility sa) {
        // a spell's check sets the card's cast ability; leave it as it was
        SpellAbility castWas = c.getCastSA();
        Player was = sa.getActivatingPlayer();
        try {
            sa.setActivatingPlayer(p);
            return !sa.checkRestrictions(c, p);
        } finally {
            sa.setActivatingPlayer(was);
            c.setCastSA(castWas);
        }
    }
}
