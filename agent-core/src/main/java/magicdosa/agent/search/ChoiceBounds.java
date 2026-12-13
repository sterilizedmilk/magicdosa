package magicdosa.agent.search;

import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.ChoiceBound;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;


/**
 * Encoder 12 item 2b (protocol 49): choices whose later step checks a bound the earlier step sets. The engine filters
 * each step's candidates, so these only matter where the earlier choice must anticipate the later one (the precheck's
 * list in the four decks; casting order 601.2: X is announced before targets, payment comes last):
 * <ul>
 *   <li>Prismatic Ending: exiles its target only if the target's mana value is at most the colours of mana spent. X
 *       candidates: {@code hits} = nonland permanents it may target whose mana value is at most the colours an X+1
 *       payment can have now; TARGET candidates: {@code need} = the target's mana value, {@code reachable} = the
 *       payment can have that many colours.</li>
 *   <li>March of Otherworldly Light (targets with mana value X or less) and Chord of Calling (a library creature with
 *       mana value X or less) X candidates: {@code hits} = the targets or own library creatures that X lets it take.</li>
 *   <li>Mystical Dispute TARGET candidates: {@code cost_after_target} = its mana cost with that target ({2} less for a
 *       blue spell).</li>
 *   <li>Birthing Ritual's sacrifice (CHOOSE_CARDS): {@code hits} = creature cards among the seven it looked at, known to
 *       the seat, whose mana value is at most the sacrificed creature's plus one.</li>
 * </ul>
 * The colours a payment can have come from the request's available mana (Hall's condition over its colour sets); X
 * candidates' {@code reachable} = the mana total covers the cost (cost reductions and convoke not counted, for March of
 * Otherworldly Light and Chord of Calling a lower bound). Read through the session that names the game's objects (the
 * shadow's, a search copy's); nothing here changes the game.
 */
public final class ChoiceBounds {
    private ChoiceBounds() {
    }

    static final String PRISMATIC_ENDING = "Prismatic Ending";
    static final String MARCH = "March of Otherworldly Light";
    static final String CHORD = "Chord of Calling";
    static final String DISPUTE = "Mystical Dispute";
    static final String BIRTHING_RITUAL = "Birthing Ritual";

    /** The bound candidate {@code i} sets or meets, or null when its choice has none. */
    static ChoiceBound bound(DecisionRequest r, int i, ForgeGameSession session, Player me,
                             java.util.function.Supplier<AvailableMana> mana) {
        Card host = session.cardOf(r.getContext().getSourceId());
        if (host == null) {
            return null;
        }
        String name = host.getName();
        Candidate c = r.getCandidates(i);
        boolean x = r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION && c.hasOption() && c.getOption().hasX()
            && "x".equals(r.getContext().getChoiceKind());
        AvailableMana avail = x || name.equals(PRISMATIC_ENDING) ? mana.get() : null;
        if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION && c.hasOption() && c.getOption().hasX()
                && "x".equals(r.getContext().getChoiceKind())) {
            int xv = (int) Math.max(0, c.getOption().getX());
            SpellAbility sa = session.abilityOf(r.getContext());
            switch (name) {
                case PRISMATIC_ENDING -> {
                    int colours = avail == null ? 0 : colours(avail, xv + 1);
                    return ChoiceBound.newBuilder().setKnown(avail != null).setReachable(payable(avail, xv + 1))
                        .setHits(targets(me, sa, true, colours)).build();
                }
                case MARCH -> {
                    return ChoiceBound.newBuilder().setKnown(true).setReachable(payable(avail, xv + 1))
                        .setHits(targets(me, sa, false, xv)).build();
                }
                case CHORD -> {
                    int hits = 0;
                    for (Card l : me.getCardsIn(ZoneType.Library)) {
                        if (l.isCreature() && l.getCMC() <= xv) {
                            hits++;
                        }
                    }
                    return ChoiceBound.newBuilder().setKnown(true).setReachable(payable(avail, xv + 3)).setHits(hits).build();
                }
                default -> {
                    return null;
                }
            }
        }
        if (r.getType() == DecisionType.DECISION_TYPE_TARGET && c.hasTarget() && c.getTarget().hasEntityId()) {
            Card target = session.cardOf(c.getTarget().getEntityId());
            if (target == null) {
                return null;
            }
            switch (name) {
                case PRISMATIC_ENDING -> {
                    if (avail == null || !r.getContext().hasX()) {
                        return null;
                    }
                    int need = target.getCMC();
                    int colours = colours(avail, (int) r.getContext().getX() + 1);
                    return ChoiceBound.newBuilder().setKnown(true).setNeed(need).setReachable(need <= colours).build();
                }
                case DISPUTE -> {
                    boolean blueSpell = target.getZone() != null && target.getZone().is(ZoneType.Stack)
                        && target.getColor().hasBlue();
                    return ChoiceBound.newBuilder().setKnown(true).setCostAfterTarget(blueSpell ? 1 : 3).build();
                }
                default -> {
                    return null;
                }
            }
        }
        if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_CARDS && name.equals(BIRTHING_RITUAL) && c.getCardId() != 0) {
            Card sacrificed = session.cardOf(c.getCardId());
            if (sacrificed == null || !sacrificed.isInPlay() || !sacrificed.isCreature()) {
                return null;
            }
            int bound = sacrificed.getCMC() + 1;
            int seat = r.hasActingSeat() ? r.getActingSeat() : r.getSeat();
            forge.game.card.CardCollectionView library = me.getCardsIn(ZoneType.Library);
            int hits = 0;
            for (int k = 0; k < Math.min(7, library.size()); k++) {
                Card l = library.get(k);
                if (session.knowsNow(seat, l) && l.isCreature() && l.getCMC() <= bound) {
                    hits++;
                }
            }
            return ChoiceBound.newBuilder().setKnown(true).setNeed(bound).setHits(hits).build();
        }
        return null;
    }

    /** The mana total covers {@code amount}. */
    private static boolean payable(AvailableMana avail, int amount) {
        return avail != null && avail.getTotal() >= amount;
    }

    /**
     * The most colours a payment of {@code amount} mana can have: the largest set of colours that Hall's condition over
     * the available mana's colour sets lets the seat make one each of, at most {@code amount}.
     */
    static int colours(AvailableMana avail, int amount) {
        int[] most = new int[32]; // by WUBRG bit set: the most mana of a colour in the set
        for (var s : avail.getColorSetsList()) {
            int bits = 0;
            for (char ch : s.getColors().toUpperCase(java.util.Locale.ROOT).toCharArray()) {
                int k = ManaFeatures.COLORS.indexOf(ch);
                if (k >= 0) {
                    bits |= 1 << k;
                }
            }
            most[bits] = Math.max(most[bits], s.getAmount());
        }
        int best = 0;
        for (int set = 1; set < 32; set++) {
            int size = Integer.bitCount(set);
            if (size <= best) {
                continue;
            }
            boolean ok = true;
            for (int sub = set; sub > 0 && ok; sub = (sub - 1) & set) {
                ok = most[sub] >= Integer.bitCount(sub);
            }
            if (ok) {
                best = size;
            }
        }
        return Math.min(best, Math.max(0, amount));
    }

    /**
     * Permanents {@code sa} may target with mana value at most {@code max}: nonland permanents (Prismatic Ending) or
     * artifacts, creatures and enchantments (March of Otherworldly Light), that it can target.
     */
    private static int targets(Player me, SpellAbility sa, boolean nonland, int max) {
        int n = 0;
        for (Card p : me.getGame().getCardsIn(ZoneType.Battlefield)) {
            boolean kind = nonland ? !p.isLand() : p.isArtifact() || p.isCreature() || p.isEnchantment();
            if (kind && p.getCMC() <= max && (sa == null || p.canBeTargetedBy(sa))) {
                n++;
            }
        }
        return n;
    }
}
