package magicdosa.agent.search;

import forge.ai.ComputerUtilCombat;
import forge.game.GameEntity;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.TargetOutcome;

/**
 * Encoder 10 item 1 (protocol 32, {@code CandidateOutlook.target}): what the spell or ability being cast does to a
 * target candidate if chosen, by the rules on the board as it is now (as it would resolve with no response). Read from
 * a Forge game that holds the request's state; nothing here changes the game's rules state.
 * <p>
 * The ability's parts ({@code getSubAbility} chain) that may target the candidate, or act on the parent's targets
 * ({@code Defined$ Targeted}), are applied in order:
 * <ul>
 *   <li>DealDamage: the damage after prevention and protection ({@code ComputerUtilCombat.predictDamageTo}, the
 *       damage-prevention rules Forge applies); an object is removed when it reaches its lethal damage (deathtouch: any
 *       damage) and is not indestructible; a player's life goes down by it.</li>
 *   <li>Destroy: removed unless indestructible (stopped); a regeneration shield is approximate.</li>
 *   <li>ChangeZone from the target's zone: exile or graveyard is removed, hand or library is bounced.</li>
 *   <li>Pump with a toughness change: removed when its toughness goes to 0 or less.</li>
 *   <li>LoseLife and GainLife on a player; Counter on a spell (stopped when it cannot be countered by it).</li>
 * </ul>
 * Anything else marks the outcome approximate (and not known when no part was recognised). Also approximate: an amount
 * with X, divided damage, a condition on a part, several parts that may take the same target.
 */
public final class TargetFeatures {
    private TargetFeatures() {
    }

    /** The outcome for {@code target} under {@code root}, or null when nothing applies. */
    public static TargetOutcome outcome(SpellAbility root, GameEntity target) {
        if (root == null || target == null) {
            return null;
        }
        State st = new State(target);
        int targeting = 0;
        boolean prevTook = false;
        for (SpellAbility part = root; part != null; part = part.getSubAbility()) {
            boolean takes;
            if (part.usesTargeting()) {
                takes = part.canTarget(target);
                targeting += takes ? 1 : 0;
                prevTook = takes;
            } else {
                String d = part.getParamOrDefault("Defined", "");
                takes = prevTook && (d.equals("Targeted") || d.equals("ParentTarget"));
            }
            if (!takes) {
                continue;
            }
            if (part.hasParam("ConditionCheckSVar") || part.hasParam("ConditionDefined") || part.hasParam("Condition")) {
                st.approximate = true;
            }
            apply(part, st);
        }
        if (targeting == 0 && !st.known) {
            return null;
        }
        st.approximate |= targeting > 1;
        TargetOutcome.Builder b = TargetOutcome.newBuilder().setKnown(st.known).setApproximate(st.approximate || !st.known)
            .setDamage(st.damage).setLifeChange(st.life).setRemoved(st.removed).setBounced(st.bounced && !st.removed)
            .setStopped(st.known && st.stopped && !st.removed && !st.bounced && st.damage == 0 && st.life == 0);
        return b.build();
    }

    private static final class State {
        final GameEntity target;
        boolean known;
        boolean approximate;
        boolean removed;
        boolean bounced;
        boolean stopped;
        int damage;
        int life;

        State(GameEntity target) {
            this.target = target;
        }
    }

    private static int amount(SpellAbility part, String param, State st) {
        String text = part.getParamOrDefault(param, "0");
        if (text.contains("X") || part.hasParam("DividedAsYouChoose")) {
            st.approximate = true;
        }
        return AbilityUtils.calculateAmount(part.getHostCard(), text, part);
    }

    private static void apply(SpellAbility part, State st) {
        ApiType api = part.getApi();
        if (api == null) {
            st.approximate = true;
            return;
        }
        Card host = part.getHostCard();
        GameEntity t = st.target;
        switch (api) {
            case DealDamage -> {
                st.known = true;
                int n = Math.max(0, amount(part, "NumDmg", st));
                int dealt = Math.max(0, ComputerUtilCombat.predictDamageTo(t, n, host, false));
                if (t instanceof Card c) {
                    st.damage += dealt;
                    boolean deathtouch = host != null && host.hasKeyword(Keyword.DEATHTOUCH);
                    if (dealt > 0 && c.isCreature() && (dealt >= c.getLethalDamage() || deathtouch)
                            && !c.hasKeyword(Keyword.INDESTRUCTIBLE)) {
                        st.removed = true;
                    } else if (dealt > 0 && c.isPlaneswalker() && dealt >= c.getCurrentLoyalty()) {
                        st.removed = true;
                    }
                    if (c.getShieldCount() > 0) {
                        st.approximate = true; // a regeneration shield
                    }
                } else if (t instanceof Player) {
                    st.life -= dealt;
                }
                st.stopped |= n > 0 && dealt == 0;
            }
            case Destroy -> {
                st.known = true;
                if (t instanceof Card c) {
                    if (c.hasKeyword(Keyword.INDESTRUCTIBLE) || !c.canBeDestroyed()) {
                        st.stopped = true;
                    } else {
                        st.removed = true;
                        st.approximate |= c.getShieldCount() > 0 && !part.hasParam("NoRegen");
                    }
                }
            }
            case ChangeZone -> {
                st.known = true;
                if (t instanceof Card c) {
                    String dest = part.getParamOrDefault("Destination", "");
                    ZoneType from = c.getZone() == null ? null : c.getZone().getZoneType();
                    if (from != null && !dest.isEmpty() && !dest.equalsIgnoreCase(from.name())) {
                        if (dest.equalsIgnoreCase("Hand") || dest.equalsIgnoreCase("Library")) {
                            st.bounced = true;
                        } else {
                            st.removed = true;
                        }
                    } else {
                        st.approximate = true;
                    }
                }
            }
            case Pump -> {
                if (t instanceof Card c && part.hasParam("NumDef")) {
                    st.known = true;
                    int def = amount(part, "NumDef", st);
                    if (def < 0 && c.isCreature() && c.getNetToughness() + def <= 0) {
                        st.removed = true;
                    }
                } else {
                    st.known = true; // a keyword or power change: nothing this outcome measures
                }
            }
            case LoseLife -> {
                st.known = true;
                if (t instanceof Player p) {
                    int n = Math.max(0, amount(part, "LifeAmount", st));
                    st.life -= p.canLoseLife() ? n : 0;
                    st.stopped |= n > 0 && !p.canLoseLife();
                }
            }
            case GainLife -> {
                st.known = true;
                if (t instanceof Player p) {
                    int n = Math.max(0, amount(part, "LifeAmount", st));
                    st.life += p.canGainLife() ? n : 0;
                }
            }
            case Counter -> {
                st.known = true;
                if (t instanceof Card c) {
                    boolean counterable = true;
                    for (SpellAbilityStackInstance x : c.getGame().getStack()) {
                        if (x.getSourceCard() == c && x.isSpell()) {
                            counterable = x.getSpellAbility().isCounterableBy(part);
                        }
                    }
                    if (counterable) {
                        st.removed = true;
                    } else {
                        st.stopped = true;
                    }
                }
            }
            default -> st.approximate = true;
        }
    }
}
