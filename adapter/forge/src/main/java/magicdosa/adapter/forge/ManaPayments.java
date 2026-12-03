package magicdosa.adapter.forge;

import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.cost.CostAdjustment;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayment;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.player.Player;
import forge.game.ability.AbilityUtils;
import forge.game.spellability.SpellAbility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Castability and pool checks for payments. Since mana payment A′ (2026-12-01) an action is payable when the pool and
 * the mana sources the payment may activate can pay it ({@link ManaSources}, exact); the pool-only helpers remain for
 * the pool steps of a payment. These checks never change the pool.
 */
public final class ManaPayments {
    private ManaPayments() {}

    /** Pool mana that can pay part of {@code cost} for {@code sa} now (restrictions such as Eldrazi Temple applied). */
    static List<Mana> usable(Player p, ManaCostBeingPaid cost, SpellAbility sa) {
        ManaPool pool = p.getManaPool();
        List<Mana> out = new ArrayList<>();
        for (Mana m : pool) {
            if (m.meetsManaRestrictions(sa) && sa.allowsPayingWithShard(m.getSourceCard(), m.getColor())
                    && cost.isNeeded(m, pool)) {
                out.add(m);
            }
        }
        return out;
    }

    /**
     * Whether {@code cost} can be paid with pool mana, leaving out {@code without}, plus up to {@code lifeBudget} life
     * for Phyrexian shards.
     */
    static boolean payable(Player p, ManaCostBeingPaid cost, SpellAbility sa, List<Mana> without, int lifeBudget) {
        ManaCostBeingPaid copy = new ManaCostBeingPaid(cost);
        ManaPool pool = p.getManaPool();
        List<Mana> left = new ArrayList<>();
        pool.forEach(left::add);
        // one occurrence per use: Forge may put the same Mana object into the pool more than once ({C}{C})
        for (Mana w : without) {
            for (int i = 0; i < left.size(); i++) {
                if (left.get(i) == w) {
                    left.remove(i);
                    break;
                }
            }
        }
        // repeated passes: payMana puts each mana on the most restrictive shard it can pay
        boolean progress = true;
        while (!copy.isPaid() && progress) {
            progress = false;
            for (Mana m : new ArrayList<>(left)) {
                if (copy.isPaid()) {
                    break;
                }
                if (m.meetsManaRestrictions(sa) && sa.allowsPayingWithShard(m.getSourceCard(), m.getColor())
                        && copy.isNeeded(m, pool) && copy.payMana(m, pool)) {
                    left.remove(m); // first occurrence
                    progress = true;
                }
            }
        }
        int life = lifeBudget;
        while (!copy.isPaid() && life >= 2 && copy.payPhyrexian()) {
            life -= 2;
        }
        return copy.isPaid();
    }

    /**
     * Whether {@code cost} can be paid for {@code sa} with the pool, the mana sources a payment may activate and the
     * life the player may pay (mana payment A′: the castability checks of announcements, delve and keyword costs).
     */
    public static boolean payableWithSources(Player p, ManaCostBeingPaid cost, SpellAbility sa) {
        return ManaSources.payable(p, cost, sa, List.of(), List.of(), ManaSources.uses(p, sa), ManaSources.lifeBudget(p, sa, false));
    }

    /** Life the player may spend on Phyrexian mana for {@code sa} now. */
    static int lifeBudget(Player p, SpellAbility sa, boolean effect) {
        int budget = 0;
        while (budget < 40 && p.canPayLife(budget + 2, effect, sa)) {
            budget += 2;
        }
        return budget;
    }

    /**
     * protocol 28 (encoder 8): the mana {@code sa} costs now, as {@link #payableNow} computes it (cost changes applied,
     * X at its least), or null without a cost.
     */
    public static ManaCostBeingPaid costNow(Player p, SpellAbility sa) {
        Cost cost = sa.getPayCosts();
        if (cost == null) {
            return null;
        }
        Cost adjusted = CostAdjustment.adjust(cost, sa, false);
        CostPartMana part = adjusted.getCostMana();
        ManaCostBeingPaid m = new ManaCostBeingPaid(part == null ? forge.card.mana.ManaCost.ZERO : part.getManaCostFor(sa));
        if (m.getXcounter() > 0) {
            int minX = Math.max(0, AbilityUtils.getAnnouncementBounds(sa, "X").getMinimum());
            m.setXManaCostPaid(minX, sa.getXColor());
        }
        CostAdjustment.adjust(m, sa, p, null, true, false);
        return m;
    }

    /**
     * Whether {@code sa} can be cast or activated now with its non-mana costs, pool mana and the mana sources a payment
     * may activate (the smallest X, cost changes as Forge computes them before payment). A mana ability's own mana cost
     * (a filter) may not be paid with its own source.
     */
    public static boolean payableNow(Player p, SpellAbility sa) {
        Cost cost = sa.getPayCosts();
        if (cost == null) {
            return true;
        }
        Cost adjusted = CostAdjustment.adjust(cost, sa, false);
        if (!CostPayment.canPayAdditionalCosts(adjusted, sa, false) || !evidenceWithoutItself(p, adjusted, sa)) {
            return false;
        }
        // a cost without mana is paid as {0} (Forge's CostPayment adds it): a "set cost" effect may still raise it
        // (Trinisphere: an evoked Solitude costs {3}; it was offered, its exile paid, then the {3} failed)
        CostPartMana part = adjusted.getCostMana();
        ManaCostBeingPaid m = new ManaCostBeingPaid(part == null ? forge.card.mana.ManaCost.ZERO : part.getManaCostFor(sa));
        if (m.getXcounter() > 0) {
            int minX = Math.max(0, AbilityUtils.getAnnouncementBounds(sa, "X").getMinimum());
            m.setXManaCostPaid(minX, sa.getXColor());
        }
        CostAdjustment.adjust(m, sa, p, null, true, false);
        Card host = sa.getHostCard();
        if (m.isPaid() && (host == null || !host.hasConverge())) {
            return true;
        }
        // mana payment A′ (2026-12-01): the pool and the mana sources the payment may activate (601.2g), exactly
        // (a source the action itself taps or sacrifices is not counted: ManaSources.uses)
        return ManaSources.payable(p, m, sa, List.of(), List.of(), ManaSources.uses(p, sa), ManaSources.lifeBudget(p, sa, false));
    }

    /**
     * Protocol 36 (encoder 11 item E2): whether {@code sa}'s cost can't be judged exactly from the other seat's public
     * view: cost changes Forge's adjustment would ask the controller about (delve, convoke, improvise, assist, offering,
     * emerge), affinity, X, or a cost part on hidden cards (discard, reveal or exile from the hand).
     */
    public static boolean approximateForOthers(SpellAbility sa) {
        Card host = sa.getHostCard();
        if (host != null && (host.hasKeyword(forge.game.keyword.Keyword.DELVE) || host.hasKeyword(forge.game.keyword.Keyword.CONVOKE)
                || host.hasKeyword(forge.game.keyword.Keyword.IMPROVISE) || host.hasKeyword(forge.game.keyword.Keyword.AFFINITY)
                || host.hasKeyword(forge.game.keyword.Keyword.ASSIST))) {
            return true;
        }
        if (sa.isSpell() && (sa.isOffering() || sa.isEmerge())) {
            return true;
        }
        Cost cost = sa.getPayCosts();
        if (cost == null) {
            return false;
        }
        for (forge.game.cost.CostPart part : cost.getCostParts()) {
            if (part instanceof forge.game.cost.CostDiscard || part instanceof forge.game.cost.CostReveal
                    || part instanceof forge.game.cost.CostExile ex && ex.getFrom().contains(forge.game.zone.ZoneType.Hand)) {
                return true;
            }
        }
        CostPartMana mana = cost.getCostMana();
        return mana != null && mana.getAmountOfX() > 0;
    }

    /**
     * Protocol 36 (E2): {@link #payableNow} for the other seat's view: with {@code approximate}, Forge's cost adjustment
     * is skipped (it may ask the controller), the printed cost judged as it is.
     */
    public static boolean payableFromPublic(Player p, SpellAbility sa, boolean approximate) {
        if (!approximate) {
            return payableNow(p, sa);
        }
        Cost cost = sa.getPayCosts();
        if (cost == null) {
            return true;
        }
        if (!CostPayment.canPayAdditionalCosts(cost, sa, false) || !evidenceWithoutItself(p, cost, sa)) {
            return false;
        }
        CostPartMana part = cost.getCostMana();
        ManaCostBeingPaid m = new ManaCostBeingPaid(part == null ? forge.card.mana.ManaCost.ZERO : part.getManaCostFor(sa));
        if (m.isPaid()) {
            return true;
        }
        return ManaSources.payable(p, m, sa, List.of(), List.of(), ManaSources.uses(p, sa), ManaSources.lifeBudget(p, sa, false));
    }

    /**
     * Collect evidence of a spell cast from the graveyard (12-02: Detective's Phoenix's bestow, "collect evidence 6"):
     * the spell is on the stack while its costs are paid, so it is not evidence for itself. Forge's
     * {@code CostCollectEvidence.canPay} counts every graveyard card, the spell's own card too, so the cast was offered
     * with exactly enough evidence counting itself, then Forge AI's evidence choice found too little and Forge refused it.
     */
    static boolean evidenceWithoutItself(Player p, Cost adjusted, SpellAbility sa) {
        Card host = sa.getHostCard();
        if (!sa.isSpell() || host == null || !host.isInZone(forge.game.zone.ZoneType.Graveyard)) {
            return true;
        }
        for (forge.game.cost.CostPart part : adjusted.getCostParts()) {
            if (part instanceof forge.game.cost.CostCollectEvidence evidence) {
                forge.game.card.CardCollection others = forge.game.card.CardLists.filter(
                    p.getCardsIn(forge.game.zone.ZoneType.Graveyard), forge.game.card.CardPredicates.canExiledBy(sa, false));
                others.remove(host);
                if (forge.game.card.CardLists.getTotalCMC(others) < evidence.getAbilityAmount(sa)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The usable pool mana grouped by what an engine-neutral observer can tell apart: color, source and spending
     * restriction. Paying with any member of a group gives the same result.
     */
    static Map<String, List<Mana>> groups(List<Mana> usable) {
        Map<String, List<Mana>> out = new LinkedHashMap<>();
        for (Mana m : usable) {
            String key = m.getColor() + "|" + (m.getSourceCard() == null ? 0 : m.getSourceCard().getId()) + "|"
                + Objects.toString(m.getManaAbility() == null ? null : m.getManaAbility().getManaRestrictions(), "")
                + "|" + m.isPersistentMana();
            out.computeIfAbsent(key, k -> new ArrayList<>()).add(m);
        }
        return out;
    }
}
