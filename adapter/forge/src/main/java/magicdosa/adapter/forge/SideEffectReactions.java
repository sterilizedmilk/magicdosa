package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.cost.CostPart;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostSacrifice;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Planning decision 6 (12-01), priority stops once mana-only abilities are gone: a stop whose only actions are pass and
 * exception mana abilities (a mana ability that changes something else: Fiery Islet's life, City of Brass's damage,
 * Gilded Goose's Food) is asked while the stack holds anything; with an empty stack it is asked only when something in
 * a public zone (both battlefields, both graveyards, the stack, the seat's own hand) reacts to such a side effect.
 * "Reacts" is read mechanically from the card scripts, no card lists: a trigger on life loss, life payment, damage,
 * sacrifice or a permanent going to a graveyard, or a script value or static ability parameter that reads the life
 * total, life lost, damage or sacrifices.
 */
public final class SideEffectReactions {
    private SideEffectReactions() {}

    /** The side effects a mana ability has besides its mana. */
    public enum Effect { LIFE, DAMAGE, SACRIFICE }

    /** The side effects of {@code ma}: its costs (life, sacrifice), its sub-abilities and its source's tap triggers. */
    public static Set<Effect> effects(SpellAbility ma) {
        Set<Effect> out = EnumSet.noneOf(Effect.class);
        if (ma.getPayCosts() != null) {
            for (CostPart part : ma.getPayCosts().getCostParts()) {
                if (part instanceof CostPayLife) {
                    out.add(Effect.LIFE);
                } else if (part instanceof CostSacrifice) {
                    out.add(Effect.SACRIFICE);
                }
            }
        }
        for (SpellAbility sub = ma.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
            api(sub, out);
        }
        for (Trigger t : ma.getHostCard().getTriggers()) {
            if (t.getMode() == TriggerType.Taps || t.getMode() == TriggerType.TapsForMana) {
                SpellAbility o = t.ensureAbility();
                for (SpellAbility part = o; part != null; part = part.getSubAbility()) {
                    api(part, out);
                }
            }
        }
        return out;
    }

    private static void api(SpellAbility sa, Set<Effect> out) {
        if (sa.getApi() == null) {
            return;
        }
        switch (sa.getApi()) {
            case LoseLife -> out.add(Effect.LIFE);
            case DealDamage, DamageAll -> out.add(Effect.DAMAGE);
            case Sacrifice, SacrificeAll -> out.add(Effect.SACRIFICE);
            default -> { }
        }
    }

    private static final Set<TriggerType> LIFE_TRIGGERS = EnumSet.of(TriggerType.LifeLost, TriggerType.LifeLostAll,
        TriggerType.PayLife);
    private static final Set<TriggerType> DAMAGE_TRIGGERS = EnumSet.of(TriggerType.DamageDone, TriggerType.DamageDoneOnce,
        TriggerType.DamageAll, TriggerType.DamageDealtOnce, TriggerType.DamageDoneOnceByController);
    private static final Set<TriggerType> SACRIFICE_TRIGGERS = EnumSet.of(TriggerType.Sacrificed, TriggerType.SacrificedOnce,
        TriggerType.Exploited);
    private static final List<String> LIFE_WORDS = List.of("lifetotal", "lifelost", "lifeyoulost", "lifeopplost", "yourlife",
        "lifepaid", "life_lost");
    private static final List<String> DAMAGE_WORDS = List.of("damagedone", "damagethisturn", "damagedealt");
    private static final List<String> SACRIFICE_WORDS = List.of("sacrificed");

    /** Whether {@code c}'s script reacts to {@code e} (see the class comment). */
    public static boolean reacts(Card c, Effect e) {
        for (Trigger t : c.getTriggers()) {
            TriggerType m = t.getMode();
            if (e == Effect.LIFE && LIFE_TRIGGERS.contains(m)
                    || e == Effect.DAMAGE && (DAMAGE_TRIGGERS.contains(m) || LIFE_TRIGGERS.contains(m))
                    || e == Effect.SACRIFICE && (SACRIFICE_TRIGGERS.contains(m) || dies(t))) {
                return true;
            }
        }
        List<String> words = new ArrayList<>(switch (e) {
            case LIFE -> LIFE_WORDS;
            case DAMAGE -> DAMAGE_WORDS;
            case SACRIFICE -> SACRIFICE_WORDS;
        });
        if (e == Effect.DAMAGE) {
            words.addAll(LIFE_WORDS); // damage to the seat is life loss
        }
        StringBuilder text = new StringBuilder();
        c.getSVars().values().forEach(v -> text.append(v).append('\n'));
        for (StaticAbility st : c.getStaticAbilities()) {
            st.getMapParams().values().forEach(v -> text.append(v).append('\n'));
        }
        String all = text.toString().toLowerCase(Locale.ROOT);
        for (String w : words) {
            if (all.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /** A trigger on a permanent going from the battlefield to a graveyard (a sacrificed source dies). */
    private static boolean dies(Trigger t) {
        if (t.getMode() != TriggerType.ChangesZone && t.getMode() != TriggerType.ChangesZoneAll) {
            return false;
        }
        String valid = t.getParam("ValidCard");
        if (valid != null && valid.startsWith("Card.Self")) {
            return false; // the card's own death: a source sacrificed for mana is another card
        }
        String o = t.getParam("Origin");
        String d = t.getParam("Destination");
        return (o == null || o.contains("Battlefield") || o.equals("Any")) && d != null && d.contains("Graveyard");
    }

    /** The public cards that react to one of {@code effects}, as seen by {@code p}; empty when none. */
    public static List<Card> reactors(Player p, Set<Effect> effects) {
        List<Card> out = new ArrayList<>();
        if (effects.isEmpty()) {
            return out;
        }
        List<Card> cards = new ArrayList<>();
        for (Player q : p.getGame().getPlayers()) {
            cards.addAll(q.getCardsIn(ZoneType.Battlefield));
            cards.addAll(q.getCardsIn(ZoneType.Graveyard));
        }
        cards.addAll(p.getGame().getStackZone().getCards());
        cards.addAll(p.getCardsIn(ZoneType.Hand));
        for (Card c : cards) {
            for (Effect e : effects) {
                if (reacts(c, e)) {
                    out.add(c);
                    break;
                }
            }
        }
        return out;
    }
}
