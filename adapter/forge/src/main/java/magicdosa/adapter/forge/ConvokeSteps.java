package magicdosa.adapter.forge;

import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Convoke, improvise and waterbend for an agent seat (Forge's cost adjustment asks the controller which untapped
 * creatures or artifacts pay part of a mana cost; 2026-12-07, previously an unclassified Forge AI answer).
 *
 * <p>A real payment asks one card at a time (CHOOSE_CARDS, at most one card, in one bundle): each step offers the cards
 * that leave a cost the rest can still pay, and choosing none ends the steps once the rest is payable with the mana
 * sources the tapped cards leave ({@link ManaSources}). The shard a card pays is not asked: a coloured shard of the
 * card's colour when one is left (convoke), else generic, the first that keeps the rest payable. A cost check (Forge's
 * test mode: castability, potential casts, X bounds) is no decision: it assumes the largest reduction from the cards
 * that are not mana sources now (a creature tapped for convoke makes no mana, so those are counted as mana sources
 * instead), as delve's checks do. A card whose mana ability cannot be activated now (summoning sick, Gilded Goose
 * without a Food) is not a mana source and convokes (12-14: two Forests and a Goose without a Food read Chord of
 * Calling uncastable).
 */
final class ConvokeSteps {
    static final String METHOD = "chooseCardsForConvokeOrImprovise";

    private final AgentPlayerController owner;
    /**
     * Cards tapped by the current real payment's convoke (DecisionContext.paid_convoke of its mana payment steps); reset
     * when a real payment starts.
     */
    int paid;

    ConvokeSteps(AgentPlayerController owner) {
        this.owner = owner;
    }

    /** A cost check's answer: the largest reduction, cards that are not mana sources now in entity ID order. */
    Map<Card, ManaCostShard> largest(SpellAbility sa, ManaCost manaCost, CardCollectionView untapped, boolean artifacts,
                                     boolean creatures, Integer maxReduction) {
        ManaCostBeingPaid rest = new ManaCostBeingPaid(manaCost);
        Map<Card, ManaCostShard> out = new LinkedHashMap<>();
        java.util.Set<Card> sources = manaSources(owner.getPlayer(), sa);
        for (Card c : owner.byEntityId(untapped)) {
            if (full(out, maxReduction)) {
                break;
            }
            if (sources.contains(c)) {
                continue;
            }
            List<ManaCostShard> shards = shardsFor(c, rest, artifacts, creatures);
            if (!shards.isEmpty()) {
                rest.decreaseShard(shards.get(0), 1);
                out.put(c, shards.get(0));
            }
        }
        return out;
    }

    /** A real payment: asked one card at a time. Null when agent-core gave no usable answer (the caller falls back). */
    Map<Card, ManaCostShard> choose(SpellAbility sa, ManaCost manaCost, CardCollectionView untapped, boolean artifacts,
                                    boolean creatures, Integer maxReduction,
                                    java.util.function.Supplier<Map<Card, ManaCostShard>> forgeAi) {
        Player p = owner.getPlayer();
        List<Card> cards = owner.byEntityId(untapped);
        ManaCostBeingPaid rest = new ManaCostBeingPaid(manaCost);
        Map<Card, ManaCostShard> out = new LinkedHashMap<>();
        String prompt = creatures && !artifacts ? "convoke" : artifacts && !creatures ? "improvise" : "waterbend";
        ForgeGameSession.Bundle bundle = new ForgeGameSession.Bundle();
        boolean completed = false;
        Map<Card, ManaCostShard> forgeAiPlan = null;
        try {
            while (true) {
                boolean doneOk = payable(p, sa, rest, out.keySet());
                List<Card> offer = new ArrayList<>();
                List<ManaCostShard> offerShard = new ArrayList<>();
                if (!full(out, maxReduction)) {
                    for (Card c : cards) {
                        if (out.containsKey(c)) {
                            continue;
                        }
                        for (ManaCostShard s : shardsFor(c, rest, artifacts, creatures)) {
                            ManaCostBeingPaid next = new ManaCostBeingPaid(rest);
                            next.decreaseShard(s, 1);
                            List<Card> tapped = new ArrayList<>(out.keySet());
                            tapped.add(c);
                            if (completable(p, sa, next, tapped, cards, artifacts, creatures, maxReduction)) {
                                offer.add(c);
                                offerShard.add(s);
                                break;
                            }
                        }
                    }
                }
                if (offer.isEmpty()) {
                    if (!doneOk) {
                        owner.session.stats().note(prompt + ": no card leaves a payable cost: " + sa.getHostCard().getName()
                            + " " + rest);
                    }
                    completed = doneOk;
                    return out;
                }
                int pick;
                if (!doneOk && offer.size() == 1) {
                    pick = 0; // one possible step: not asked
                } else {
                    List<Candidate> candidates = new ArrayList<>();
                    offer.forEach(c -> candidates.add(Candidate.newBuilder().setCardId(owner.session.ids().idOf(c)).build()));
                    if (forgeAiPlan == null) {
                        forgeAiPlan = forgeAi.get();
                    }
                    Map<Card, ManaCostShard> plan = forgeAiPlan;
                    List<Integer> chosen = owner.asking.decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, METHOD, candidates,
                        Asking.between(doneOk ? 0 : 1, 1),
                        owner.asking.context(sa).setManaCost(rest.toString()).setEnginePrompt(prompt).build(), bundle,
                        () -> forgeAiStep(plan, offer, doneOk));
                    if (chosen == null) {
                        return null;
                    }
                    if (chosen.isEmpty()) {
                        completed = true;
                        return out;
                    }
                    pick = chosen.get(0);
                }
                rest.decreaseShard(offerShard.get(pick), 1);
                out.put(offer.get(pick), offerShard.get(pick));
            }
        } finally {
            owner.session.endBundle(bundle, completed);
        }
    }

    /** Forge AI's plan as one step: its next planned card on offer, else none (or the first card when none may end). */
    private static List<Integer> forgeAiStep(Map<Card, ManaCostShard> plan, List<Card> offer, boolean doneOk) {
        for (int i = 0; i < offer.size(); i++) {
            if (plan != null && plan.containsKey(offer.get(i))) {
                return List.of(i);
            }
        }
        return doneOk ? List.of() : List.of(0);
    }

    private static boolean full(Map<Card, ManaCostShard> out, Integer maxReduction) {
        return maxReduction != null && out.size() >= maxReduction;
    }

    /**
     * The shards {@code c} may pay in {@code rest}, in the order they are tried: convoke, a coloured shard of one of its
     * colours (as Forge AI's convoke: not snow or colourless), then generic; improvise and waterbend, generic only.
     */
    static List<ManaCostShard> shardsFor(Card c, ManaCostBeingPaid rest, boolean artifacts, boolean creatures) {
        List<ManaCostShard> out = new ArrayList<>();
        if (creatures && !artifacts) {
            int colors = c.getColor().getColor();
            for (ManaCostShard s : rest.toManaCost()) {
                if (!s.isGeneric() && !s.isSnow() && !s.isColorless() && (s.getColorMask() & colors) != 0 && !out.contains(s)) {
                    out.add(s);
                }
            }
        }
        if (rest.getGenericManaAmount() > 0) {
            out.add(ManaCostShard.GENERIC);
        }
        return out;
    }

    /** Whether {@code rest} can be paid with the pool and the mana sources other than the tapped cards. */
    static boolean payable(Player p, SpellAbility sa, ManaCostBeingPaid rest, Collection<Card> tapped) {
        if (rest.isPaid()) {
            return true;
        }
        List<ManaSources.Use> uses = new ArrayList<>();
        for (ManaSources.Use u : ManaSources.uses(p, sa)) {
            if (!tapped.contains(u.card)) {
                uses.add(u);
            }
        }
        return ManaSources.payable(p, rest, sa, List.of(), List.of(), uses, ManaSources.lifeBudget(p, sa, false));
    }

    /** The cards {@code p} may pay {@code sa} with as mana sources now ({@link ManaSources#uses}). */
    static java.util.Set<Card> manaSources(Player p, SpellAbility sa) {
        java.util.Set<Card> out = new java.util.HashSet<>();
        for (ManaSources.Use u : ManaSources.uses(p, sa)) {
            out.add(u.card);
        }
        return out;
    }

    /**
     * Whether {@code rest} can still be paid after tapping {@code tapped}: as it is, or after tapping more of the cards
     * that are not mana sources now (their first shard each, entity ID order).
     */
    private static boolean completable(Player p, SpellAbility sa, ManaCostBeingPaid rest, List<Card> tapped, List<Card> cards,
                                       boolean artifacts, boolean creatures, Integer maxReduction) {
        if (payable(p, sa, rest, tapped)) {
            return true;
        }
        ManaCostBeingPaid r = new ManaCostBeingPaid(rest);
        List<Card> more = new ArrayList<>(tapped);
        java.util.Set<Card> sources = manaSources(p, sa);
        for (Card c : cards) {
            if (maxReduction != null && more.size() >= maxReduction) {
                break;
            }
            if (more.contains(c) || sources.contains(c)) {
                continue;
            }
            List<ManaCostShard> shards = shardsFor(c, r, artifacts, creatures);
            if (shards.isEmpty()) {
                continue;
            }
            r.decreaseShard(shards.get(0), 1);
            more.add(c);
            if (payable(p, sa, r, more)) {
                return true;
            }
        }
        return false;
    }
}
