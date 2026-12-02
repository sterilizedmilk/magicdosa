package magicdosa.agent.search;

import forge.ai.ComputerUtilCombat;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostTap;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ManaSources;
import magicdosa.protocol.v1.DamageReach;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Encoder 10 item 2 (protocol 32, {@code DerivedInputs.my_reach / opponent_reach}): the most damage one player can deal
 * the other this turn by the rules on the board as it is, with the mana available now. Replaces Forge AI's estimate
 * ({@code ComputerUtil.possibleNonCombatDamage}, the largest single spell) of protocol 21.
 * <ul>
 *   <li>Combat: the attack's least damage with the defender's best blocks ({@link KillCheck}), while this turn's combat
 *       damage is still ahead for that player (its turn, before combat damage); else 0.</li>
 *   <li>Burn: spells and activated abilities that deal damage to the defending player or make it lose life: hand cards
 *       (the opponent's: only those the viewer knows), graveyard casts (flashback, escape), the battlefield's
 *       activated abilities. The best set whose mana costs fit together in the player's available mana (pool and
 *       untapped sources: the payment check {@link ManaSources#payable} on the costs combined), each set's other costs
 *       payable on their own. Timing ignored, as for potential casts.</li>
 *   <li>Cast triggers: each noncreature spell of the set gives each prowess instance of an attacker the best blocks
 *       leave unblocked +1 damage (approximate).</li>
 * </ul>
 * Approximate also for X (counted at 0), cost changes, costs other than mana that compete with the mana (tapping or
 * sacrificing a permanent), more than {@value #MAX_SOURCES} damage sources, and KillCheck's own factors. Read from a
 * Forge game that holds the request's state, without any player's controller; nothing here changes the rules state.
 */
public final class DamageReachFeatures {
    private DamageReachFeatures() {
    }

    static final int MAX_SOURCES = 8;

    /** One damage source: its damage to the defender, its mana cost, and what the check leaves out. */
    record Burn(SpellAbility sa, int damage, ManaCost mana, boolean noncreatureSpell, boolean approximate) {}

    /** {@code attacker}'s reach against {@code defender}; {@code knownOnly}: only the hand cards the viewer knows. */
    public static DamageReach reach(Game game, Player attacker, Player defender, DecisionType type, Observation o,
                                    ForgeGameSession session, boolean knownOnly) {
        boolean approximate = false;
        // combat
        int combatMin = 0;
        int combatMax = 0;
        int prowess = 0;
        int prowessAll = 0;
        var outlook = CombatFeatures.outlook(game, attacker, defender, type);
        if (outlook.getThisTurn()) {
            combatMin = outlook.getMinDamage();
            combatMax = outlook.getMaxDamage();
            approximate |= outlook.getApproximate();
            prowess = unblockedProwess(game, attacker, defender, false);
            prowessAll = unblockedProwess(game, attacker, defender, true);
        }
        // burn
        List<Burn> sources = sources(game, attacker, defender, o, session, knownOnly);
        if (sources.size() > MAX_SOURCES) {
            approximate = true;
            sources.sort((a, b) -> b.damage() - a.damage());
            sources = new ArrayList<>(sources.subList(0, MAX_SOURCES));
        }
        int bestBurn = 0;
        int bestSpells = 0;
        boolean bestApprox = false;
        int n = sources.size();
        for (int mask = 1; mask < 1 << n; mask++) {
            int dmg = 0;
            int spells = 0;
            boolean approx = false;
            ManaCost cost = ManaCost.ZERO;
            for (int i = 0; i < n; i++) {
                if ((mask & 1 << i) != 0) {
                    Burn s = sources.get(i);
                    dmg += s.damage();
                    spells += s.noncreatureSpell() ? 1 : 0;
                    approx |= s.approximate();
                    cost = ManaCost.combine(cost, s.mana());
                }
            }
            int value = dmg + spells * prowess;
            int best = bestBurn + bestSpells * prowess;
            if (value <= best || !payable(attacker, cost, sources.get(Integer.numberOfTrailingZeros(mask)).sa())) {
                continue;
            }
            bestBurn = dmg;
            bestSpells = spells;
            bestApprox = approx;
        }
        approximate |= bestApprox || bestSpells > 0 && prowessAll > 0;
        int totalMin = combatMin + bestBurn + bestSpells * prowess;
        int totalMax = combatMax + bestBurn + bestSpells * prowessAll;
        int life = defender.getLife();
        return DamageReach.newBuilder().setCombatMin(combatMin).setCombatMax(combatMax).setBurn(bestBurn)
            .setTotalMin(totalMin).setTotalMax(totalMax).setLethalConfirmed(totalMin >= life)
            .setLethalPossible(totalMax >= life).setApproximate(approximate).setDefenderLife(life).build();
    }

    /** Prowess instances on the attackers the defender's best blocks leave unblocked ({@code all}: on every attacker). */
    static int unblockedProwess(Game game, Player attacker, Player defender, boolean all) {
        PhaseHandler ph = game.getPhaseHandler();
        Combat combat = ph.getCombat();
        List<Card> attackers = combat == null ? List.of() : new ArrayList<>(combat.getAttackersOf(defender));
        Set<Card> blocked = new HashSet<>();
        if (attackers.isEmpty()) {
            attackers = new ArrayList<>();
            for (Card c : attacker.getCreaturesInPlay()) {
                if (CombatUtil.canAttack(c, defender)) {
                    attackers.add(c);
                }
            }
            blocked.addAll(KillCheck.evaluate(attackers, defender).bestBlocks().keySet());
        } else if (ph.getPhase() != null && ph.getPhase().isAfter(PhaseType.COMBAT_DECLARE_BLOCKERS)) {
            for (Card a : attackers) {
                if (!combat.getBlockers(a).isEmpty()) {
                    blocked.add(a);
                }
            }
        } else {
            blocked.addAll(KillCheck.evaluate(attackers, defender).bestBlocks().keySet());
        }
        int n = 0;
        for (Card a : attackers) {
            if (all || !blocked.contains(a)) {
                n += a.getAmountOfKeyword(Keyword.PROWESS);
            }
        }
        return n;
    }

    /** The attacker's damage sources against the defender that it could pay for on their own. */
    static List<Burn> sources(Game game, Player p, Player defender, Observation o, ForgeGameSession session,
                              boolean knownOnly) {
        List<Burn> out = new ArrayList<>();
        // hand
        List<Card> hand = new ArrayList<>();
        if (knownOnly) {
            int seat = game.getRegisteredPlayers().indexOf(p);
            for (GameObject g : o.getObjectsList()) {
                if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() == seat && !g.getOracleId().isEmpty() && session != null) {
                    Card c = session.cardOf(g.getId());
                    if (c != null && c.isInZone(ZoneType.Hand)) {
                        hand.add(c);
                    }
                }
            }
        } else {
            hand.addAll(p.getCardsIn(ZoneType.Hand));
        }
        for (Card c : hand) {
            Burn best = null;
            for (SpellAbility sa : c.getAllSpellAbilities()) {
                if (sa.isSpell() && !sa.isLandAbility()) {
                    best = better(best, burn(sa, p, defender));
                }
            }
            if (best != null) {
                out.add(best);
            }
        }
        // graveyard casts
        for (Card c : p.getCardsIn(ZoneType.Graveyard)) {
            Burn best = null;
            for (SpellAbility sa : c.getAllSpellAbilities()) {
                if (!sa.isSpell() || sa.isLandAbility()) {
                    continue;
                }
                Player was = sa.getActivatingPlayer();
                try {
                    sa.setActivatingPlayer(p);
                    for (SpellAbility alt : GameActionUtil.getAlternativeCosts(sa, p, false)) {
                        if (alt.getRestrictions().checkZoneRestrictions(c, alt)) {
                            best = better(best, burn(alt, p, defender));
                        }
                    }
                } finally {
                    sa.setActivatingPlayer(was);
                }
            }
            if (best != null) {
                out.add(best);
            }
        }
        // the battlefield's activated abilities
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
            for (SpellAbility sa : c.getAllSpellAbilities()) {
                if (sa.isSpell() || sa.isManaAbility() || sa.isLandAbility() || !sa.isActivatedAbility()) {
                    continue;
                }
                Cost cost = sa.getPayCosts();
                if (cost != null && cost.hasTapCost() && (c.isTapped() || c.isSick() && c.isCreature())) {
                    continue;
                }
                Burn b = burn(sa, p, defender);
                if (b != null) {
                    out.add(b);
                }
            }
        }
        return out;
    }

    private static Burn better(Burn a, Burn b) {
        return a == null || b != null && b.damage() > a.damage() ? b : a;
    }

    /** {@code sa}'s damage to {@code defender} with its cost, or null when none or its other costs cannot be paid. */
    static Burn burn(SpellAbility sa, Player p, Player defender) {
        Player was = sa.getActivatingPlayer();
        try {
            sa.setActivatingPlayer(p);
            boolean approximate = false;
            int damage = 0;
            boolean took = false;
            for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
                ApiType api = part.getApi();
                if (api != ApiType.DealDamage && api != ApiType.LoseLife) {
                    continue;
                }
                boolean hits;
                if (part.usesTargeting()) {
                    hits = part.canTarget(defender);
                } else {
                    String d = part.getParamOrDefault("Defined", "");
                    hits = d.contains("Opponent") || d.equals("TargetedPlayer") && took;
                }
                if (!hits) {
                    continue;
                }
                took = true;
                String param = api == ApiType.DealDamage ? "NumDmg" : "LifeAmount";
                String text = part.getParamOrDefault(param, "0");
                approximate |= text.contains("X") || part.hasParam("DividedAsYouChoose") || part.hasParam("ConditionCheckSVar");
                int n = Math.max(0, AbilityUtils.calculateAmount(part.getHostCard(), text, part));
                damage += api == ApiType.DealDamage
                    ? Math.max(0, ComputerUtilCombat.predictDamageTo(defender, n, part.getHostCard(), false))
                    : defender.canLoseLife() ? n : 0;
            }
            if (damage == 0) {
                return null;
            }
            Cost cost = sa.getPayCosts();
            ManaCost mana = ManaCost.ZERO;
            if (cost != null) {
                CostPartMana m = cost.getCostMana();
                if (m != null) {
                    mana = m.getMana();
                    approximate |= mana.countX() > 0;
                }
                for (CostPart part : cost.getCostParts()) {
                    if (!(part instanceof CostPartMana) && !(part instanceof CostTap)
                            || part instanceof CostTap && sa.getHostCard() != null && !sa.getHostCard().getManaAbilities().isEmpty()) {
                        approximate = true; // other costs (sacrifice, exile, discard, tapping a mana source) may
                                            // compete with the mana
                    }
                }
                if (!forge.game.cost.CostPayment.canPayAdditionalCosts(cost, sa, false)) {
                    return null;
                }
            }
            Card host = sa.getHostCard();
            approximate |= host != null && (host.hasKeyword(Keyword.DELVE) || host.hasKeyword(Keyword.CONVOKE)
                || host.hasKeyword(Keyword.AFFINITY) || host.hasKeyword(Keyword.IMPROVISE));
            if (!payable(p, mana, sa)) {
                return null;
            }
            boolean noncreatureSpell = sa.isSpell() && host != null && !host.isCreature();
            return new Burn(sa, damage, mana, noncreatureSpell, approximate);
        } catch (RuntimeException e) {
            return null;
        } finally {
            sa.setActivatingPlayer(was);
        }
    }

    /** Whether {@code mana} (X at 0) is payable from {@code p}'s pool and untapped sources now. */
    static boolean payable(Player p, ManaCost mana, SpellAbility sa) {
        forge.game.mana.ManaCostBeingPaid cost = new forge.game.mana.ManaCostBeingPaid(mana);
        if (cost.isPaid()) {
            return true;
        }
        Player was = sa.getActivatingPlayer();
        try {
            sa.setActivatingPlayer(p);
            return ManaSources.payable(p, cost, sa, List.of(), List.of(), ManaSources.uses(p, sa),
                ManaSources.lifeBudget(p, sa, false));
        } finally {
            sa.setActivatingPlayer(was);
        }
    }
}
