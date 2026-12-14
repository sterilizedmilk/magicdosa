package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantBeCast;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;

/**
 * Static cast and activation restrictions (Gaddock Teeg, Voice of Victory, High Noon's one spell a turn, Silence and
 * Orim's Chant, and the like): Forge's own check ({@link SpellAbility#checkRestrictions}, the
 * {@code CantBeCast} / {@code CantBeActivated} statics), for the castable inputs computed outside the engine's
 * candidate list (encoder 13, 12-14). Timing is not part of it: a static that only limits when spells may be cast
 * (Teferi, Time Raveler: {@code OnlySorcerySpeed}, sorcery speed) is left out, as castable ignores timing (user 12-14,
 * option 가). A static that forbids every spell while it applies (Voice of Victory and Dragonlord Dromoka during their
 * controller's turn, Basandra in combat) is a lock.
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
            return sa.isSpell() ? spellLocked(p, c, sa) : !sa.checkRestrictions(c, p);
        } finally {
            sa.setActivatingPlayer(was);
            c.setCastSA(castWas);
        }
    }

    /** {@link StaticAbilityCantBeCast#cantBeCastAbility} without the statics that only limit timing. */
    private static boolean spellLocked(Player p, Card c, SpellAbility spell) {
        c.setCastSA(spell);
        CardCollection all = new CardCollection(p.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES));
        all.add(c);
        for (Card ca : all) {
            for (StaticAbility st : ca.getStaticAbilities()) {
                if (!st.hasParam("OnlySorcerySpeed") && st.checkConditions(StaticAbilityMode.CantBeCast)
                        && StaticAbilityCantBeCast.applyCantBeCastAbility(st, spell, c, p)) {
                    return true;
                }
            }
        }
        return false;
    }
}
