package magicdosa.adapter.forge;

import forge.LobbyPlayer;
import forge.ai.ComputerUtilAbility;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;
import magicdosa.protocol.v1.ActivateAbility;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.CastSpell;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.PlayLand;
import magicdosa.protocol.v1.ResolutionChoice;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Shadow game (phase 2): a Forge AI seat replayed from what its events recorded. At each priority stop it plays the
 * recorded action (the spell or ability with the recorded targets, modes and X) or passes; attackers, blockers,
 * trigger order and every public choice come from the record. What the record leaves to the engine (paying mana,
 * the cards a cost uses) is left to Forge AI's own play path, as in the real game: in the same state it chooses the
 * same. A question the record does not answer is reported as a mismatch and Forge AI answers it.
 */
public class ReplayAiController extends ObservedAiController {
    private final ReplaySource source;
    private final int seat;

    public ReplayAiController(Game game, Player player, LobbyPlayer lobbyPlayer, ForgeGameSession session, ReplaySource source) {
        super(game, player, lobbyPlayer, session, false);
        this.source = source;
        this.seat = session.seat(player);
    }

    // ---- the record ----

    /** The next recorded event of the seat if it is of the wanted kind (consumed), else null (left in place). */
    private Event take(Event.BodyCase kind) {
        Event e = source.peek(seat);
        if (e == null || e.getBodyCase() != kind) {
            return null;
        }
        source.consume(seat);
        return e;
    }

    /** The next recorded choice made by {@code method}, or null (a mismatch, reported). */
    private ResolutionChoice choice(String method) {
        if (answering > 1) {
            return null; // asked while answering another choice: Forge AI's own way of answering, never recorded
        }
        Event e = source.takeChoice(seat, method);
        if (e != null) {
            return e.getResolutionChoice();
        }
        source.mismatch(seat, method + " asked; next recorded: " + describe(source.peek(seat)));
        return null;
    }

    private static String describe(Event e) {
        if (e == null) {
            return "nothing";
        }
        if (e.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE) {
            return "choice " + e.getResolutionChoice().getEnginePrompt() + " (seq " + e.getSeq() + ")";
        }
        return e.getBodyCase() + " (seq " + e.getSeq() + ")";
    }

    private Card card(long id) {
        return session.ids().cardOf(id);
    }

    private GameEntity entity(ObjectRef r) {
        if (r.hasPlayerSeat()) {
            return session.player(r.getPlayerSeat());
        }
        return card(r.getEntityId());
    }

    // ---- priority ----

    /** Recorded casts, activations and land plays; the SpellAbility set up as the record says. */
    private CastSpell pendingCast;
    private ActivateAbility pendingActivation;

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        // the optional costs taken for the last recorded cast belong to that cast only: one never asked for them (no
        // optional cost offered: Kaheera's companion action) left them set, and a later kicked Orim's Chant took that
        // empty choice and was cast without its kicker (random-sideboard coverage 12-14, Azorius)
        recordedOptionalCosts = null;
        while (true) {
            Event e = source.peek(seat);
            if (e == null) {
                source.mismatch(seat, "priority asked; the record has no more");
                passed(false);
                return null;
            }
            switch (e.getBodyCase()) {
                case PASS_PRIORITY -> {
                    source.consume(seat);
                    // as recorded: the real seat's pass was the engine's when it had nothing but pass
                    passed(e.getEngineHandled());
                    return null;
                }
                case CAST_SPELL, ACTIVATE_ABILITY, PLAY_LAND, ACTIVATE_MANA_ABILITY -> {
                    // a cost that uses cards (discard, exile, sacrifice) is paid with the recorded cards: Forge AI would
                    // pick its own, which are not public when hidden (from a hand)
                    List<Long> costIds = e.getBodyCase() == Event.BodyCase.CAST_SPELL ? e.getCastSpell().getCostIdsList()
                        : e.getBodyCase() == Event.BodyCase.ACTIVATE_ABILITY ? e.getActivateAbility().getCostIdsList() : List.of();
                    long sourceId = e.getBodyCase() == Event.BodyCase.CAST_SPELL ? e.getCastSpell().getCardId()
                        : e.getBodyCase() == Event.BodyCase.ACTIVATE_ABILITY ? e.getActivateAbility().getSourceId() : 0;
                    boolean costCards = false;
                    for (long id : costIds) {
                        Card c = card(id);
                        // a card from the hand, or any card other than the action's own source (a permanent sacrificed
                        // for Lava Dart's flashback): which one is the seat's choice, and Forge AI's may differ from
                        // the agent's (2026-11-30, sf-4-g1: Steam Vents sacrificed for the recorded Mountain, recovery 3).
                        // Its own source (a fetch land, Mishra's Bauble) leaves Forge AI's way unchanged
                        costCards |= c != null && (c.isInZone(ZoneType.Hand) || id != sourceId);
                    }
                    if ((e.getBodyCase() == Event.BodyCase.CAST_SPELL || e.getBodyCase() == Event.BodyCase.ACTIVATE_ABILITY)
                            && !costCards) {
                        // Forge AI first: in the same state it chooses the same action, prepared its own way (costs it
                        // chose while weighing it); otherwise the recorded action is set up here
                        List<SpellAbility> own = forgeAiAction();
                        if (own != null && own.size() == 1 && sameAction(own.get(0), e)
                                && !(costIds.contains(sourceId) && choosesCards(own.get(0).getPayCosts()))) {
                            source.consume(seat);
                            // the modes Forge AI chose while weighing are the recorded ones (sameAction): their
                            // recorded choice belongs to this cast
                            source.takeChoice(seat, "chooseModeForAbility");
                            Event oc = e.getBodyCase() == Event.BodyCase.CAST_SPELL
                                ? source.takeChoice(seat, "chooseOptionalCosts") : null;
                            ResolutionChoice costs = e.getBodyCase() == Event.BodyCase.CAST_SPELL ? castCosts(e, oc) : null;
                            if (costs != null && !optionalCostNames(own.get(0)).equals(optionalCostNames(costs))) {
                                // Forge AI weighed another kicker combination: the recorded cast is played the
                                // human way, with the recorded optional costs
                                recordedOptionalCosts = costs;
                                SpellAbility sa = action(e);
                                if (sa == null) {
                                    source.cannotApply(seat, "recorded " + describe(e) + " not found among the seat's abilities");
                                    continue;
                                }
                                List<SpellAbility> out = new ArrayList<>();
                                out.add(sa);
                                return out;
                            }
                            aiPrepared = own.get(0);
                            // the recorded X: Forge AI sizes X by the mana it counts while weighing, which can differ
                            // from the real game's count (gen1 re-judge Yawgmoth mirror, Chord of Calling: real X=4 with a
                            // Gilded Goose's Food mana, the shadow's X=3 and that mana left floating; 2026-12-08)
                            boolean castX = e.getBodyCase() == Event.BodyCase.CAST_SPELL && e.getCastSpell().hasX();
                            boolean activateX = e.getBodyCase() == Event.BodyCase.ACTIVATE_ABILITY && e.getActivateAbility().hasX();
                            if (castX || activateX) {
                                aiPrepared.setXManaCostPaid((int) (castX ? e.getCastSpell().getX() : e.getActivateAbility().getX()));
                                // an agent seat also recorded its X announcement (Forge AI is not asked): it belongs
                                // to this cast, as on the scripted path (answerAnnounceRequirements)
                                source.takeChoice(seat, "announceRequirements");
                            }
                            preparedPayment = e.getBodyCase() == Event.BodyCase.CAST_SPELL ? e.getCastSpell().getPaymentList()
                                : e.getActivateAbility().getPaymentList();
                            return own;
                        }
                    }
                    if (e.getBodyCase() == Event.BodyCase.CAST_SPELL && recordedOptionalCosts == null) {
                        // the cast's recorded optional costs (recorded right after it) choose the ability: Forge lists
                        // one ability per optional-cost combination, the one this controller prefers, and spell keys do
                        // not tell kicker apart (Consult the Star Charts cast without its kicker was replayed kicked;
                        // Orim's Chant; encoder-11 verification 2026-12-04)
                        source.consume(seat);
                        Event oc = source.takeChoice(seat, "chooseOptionalCosts");
                        recordedOptionalCosts = castCosts(e, oc);
                        SpellAbility sa = action(e);
                        if (sa == null) {
                            recordedOptionalCosts = null;
                            source.cannotApply(seat, "recorded " + describe(e) + " not found among the seat's abilities");
                            continue;
                        }
                        List<SpellAbility> out = new ArrayList<>();
                        out.add(sa);
                        return out;
                    }
                    SpellAbility sa = action(e);
                    if (sa == null) {
                        source.cannotApply(seat, "recorded " + describe(e) + " not found among the seat's abilities");
                        source.consume(seat);
                        continue;
                    }
                    source.consume(seat);
                    List<SpellAbility> out = new ArrayList<>();
                    out.add(sa);
                    return out;
                }
                default -> {
                    if (e.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE
                            && e.getResolutionChoice().getEnginePrompt().equals("chooseOptionalCosts")) {
                        // the optional costs of the cast before (recorded after it): a cast played the human way
                        // through the ability that already is its alternative cost (Force of Negation exiling a card)
                        // is not asked for them again
                        source.consume(seat);
                        continue;
                    }
                    source.mismatch(seat, "priority asked; next recorded: " + describe(e) + " (skipped)");
                    source.consume(seat);
                }
            }
        }
    }

    private void passed(boolean engineHandled) {
        session.action(player, engineHandled, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(seat)));
    }

    private SpellAbility action(Event e) {
        Game game = player.getGame();
        long cardId;
        switch (e.getBodyCase()) {
            case CAST_SPELL -> cardId = e.getCastSpell().getCardId();
            case ACTIVATE_ABILITY -> cardId = e.getActivateAbility().getSourceId();
            case PLAY_LAND -> cardId = e.getPlayLand().getCardId();
            default -> cardId = e.getActivateManaAbility().getSourceId();
        }
        Card c = card(cardId);
        if (c == null) {
            return null;
        }
        List<SpellAbility> all = ComputerUtilAbility.getSpellAbilities(new CardCollection(c), player);
        // Forge lists one ability per optional-cost combination, the one this controller prefers: with the recorded
        // optional costs known (Forge AI weighed another combination), that is the recorded one
        listingOptionalCosts = recordedOptionalCosts;
        List<SpellAbility> options;
        try {
            options = ComputerUtilAbility.getOriginalAndAltCostAbilities(all, player);
        } finally {
            listingOptionalCosts = null;
        }
        // first the ones whose cost uses other cards exactly when the recorded one did (mana cost or alternative cost)
        for (boolean strict : new boolean[] {true, false}) {
            SpellAbility found = action(e, c, options, strict);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private SpellAbility action(Event e, Card c, List<SpellAbility> options, boolean strict) {
        for (SpellAbility sa : options) {
            sa.setActivatingPlayer(player);
            switch (e.getBodyCase()) {
                case PLAY_LAND -> {
                    PlayLand pl = e.getPlayLand();
                    if (sa.isLandAbility() && session.keys().faceKey(c, sa.getCardState() == null ? c.getCurrentState()
                            : sa.getCardState()).equals(pl.getLand())) {
                        return sa;
                    }
                }
                case CAST_SPELL -> {
                    if (sa.isSpell() && session.keys().spellKey(sa).equals(e.getCastSpell().getSpell())
                            && (!strict || usesCards(sa) == e.getCastSpell().getCostIdsCount() > 0)) {
                        pendingCast = e.getCastSpell();
                        pendingActivation = null;
                        if (e.getCastSpell().hasX()) {
                            sa.setXManaCostPaid((int) e.getCastSpell().getX());
                        }
                        return sa;
                    }
                }
                case ACTIVATE_ABILITY -> {
                    if (!sa.isSpell() && !sa.isManaAbility() && !sa.isLandAbility()
                            && e.getActivateAbility().getAbility().equals(session.keys().abilityKey(sa))
                            && (!strict || usesCards(sa) == e.getActivateAbility().getCostIdsCount() > 0)) {
                        pendingActivation = e.getActivateAbility();
                        pendingCast = null;
                        if (e.getActivateAbility().hasX()) {
                            sa.setXManaCostPaid((int) e.getActivateAbility().getX());
                        }
                        return sa;
                    }
                }
                default -> {
                    if (sa.isManaAbility() && e.getActivateManaAbility().getAbility().equals(session.keys().abilityKey(sa))) {
                        expressChoice(sa, e.getActivateManaAbility().getProducedList());
                        return sa;
                    }
                }
            }
        }
        return null;
    }

    /** An action Forge AI chose and prepared itself, the same as the recorded one. */
    private SpellAbility aiPrepared;
    /** The recorded payment of the action Forge AI prepared. */
    private List<magicdosa.protocol.v1.ManaPayment> preparedPayment;
    /** While Forge AI plays the action it prepared: its recorded payment, made and spent when Forge AI pays its mana. */
    private List<magicdosa.protocol.v1.ManaPayment> preparedPaying;

    private boolean sameAction(SpellAbility sa, Event e) {
        Card host = player.getGame().getCardState(sa.getHostCard());
        if (e.getBodyCase() == Event.BodyCase.CAST_SPELL) {
            CastSpell c = e.getCastSpell();
            return sa.isSpell() && host == card(c.getCardId()) && session.keys().spellKey(sa).equals(c.getSpell())
                && session.targets(sa).equals(c.getTargetsList()) && session.modes(sa).equals(c.getModesList())
                && usesCards(sa) == c.getCostIdsCount() > 0;
        }
        ActivateAbility a = e.getActivateAbility();
        return !sa.isSpell() && host == card(a.getSourceId()) && a.getAbility().equals(session.keys().abilityKey(sa))
            && session.targets(sa).equals(a.getTargetsList()) && usesCards(sa) == a.getCostIdsCount() > 0;
    }

    /**
     * Whether the action's cost uses other cards (exile, discard, sacrifice, tap or return them): the same spell can be
     * cast by its mana cost or by an alternative cost that exiles a card (Force of Negation), under one spell key.
     */
    private static boolean usesCards(SpellAbility sa) {
        if (sa.getPayCosts() == null) {
            return false;
        }
        for (forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostPartWithList && !part.payCostFromSource()
                    && !(part instanceof forge.game.cost.CostPartMana)) {
                return true;
            }
        }
        return false;
    }

    /** Casts or activates the recorded action the way Forge AI does, with the recorded targets. */
    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        if (sa == aiPrepared) {
            aiPrepared = null;
            // the recorded mana sources make their mana when Forge AI pays (payManaCost), and Forge AI pays from the
            // pool before it taps anything itself (otherwise it may tap other sources than the real game did: a
            // Talisman instead of a land)
            List<magicdosa.protocol.v1.ManaPayment> payment = preparedPayment;
            preparedPayment = null;
            preparedPaying = payment;
            boolean played;
            try {
                played = super.playChosenSpellAbility(sa); // as in the real game
            } finally {
                preparedPaying = null;
            }
            if (played && payment != null) {
                settlePayment(paidVersion(sa), payment);
            }
            return played;
        }
        if (sa.isLandAbility() || sa.isManaAbility() && (sa.getPayCosts() == null || !usesCards(sa.getPayCosts()))) {
            return super.playChosenSpellAbility(sa);
        }
        // a mana ability whose cost uses cards (Gilded Goose's Food) goes the human way: its cost cards are the ones
        // the record moves next (getCostDecisionMaker)
        List<ObjectRef> targets = pendingCast != null ? pendingCast.getTargetsList()
            : pendingActivation != null ? pendingActivation.getTargetsList() : List.of();
        List<magicdosa.protocol.v1.ManaPayment> payment = pendingCast != null ? pendingCast.getPaymentList()
            : pendingActivation != null ? pendingActivation.getPaymentList() : List.of();
        recordedCosts = new ArrayList<>(pendingCast != null ? pendingCast.getCostIdsList()
            : pendingActivation != null ? pendingActivation.getCostIdsList() : List.of());
        recordedTargets = new ArrayList<>();
        for (ObjectRef t : targets) {
            // the record names a target by its ID after the costs were paid: a target sacrificed for the cost (Goblin
            // Bombardment sacrificing the Dryad Arbor it targets) has its graveyard ID there, unknown before the cost
            // is paid (random-sideboard cover2 12-14, Yawgmoth): the cost card it was is the target
            // (a token has no ID after the cost: the record names it 0, and the cost's one token is the target. Read as
            // no target, Yawgmoth's "up to one" ability drew its card where the real one had lost its target: se12-gen1a
            // 125-g2 turn 18, 418-g1 turn 20)
            long before = t.hasPlayerSeat() || recordedCosts.isEmpty() ? 0
                : t.getEntityId() == 0 ? onlyCeased(recordedCosts) : source.movedFrom(t.getEntityId());
            recordedTargets.add(before != 0 && recordedCosts.contains(before)
                ? t.toBuilder().setEntityId(before).build() : t);
        }
        recordedModes = pendingCast != null ? pendingCast.getModesList()
            : pendingActivation != null ? pendingActivation.getModesList() : List.of();
        pendingX = pendingCast != null && pendingCast.hasX() ? Long.valueOf(pendingCast.getX())
            : pendingActivation != null && pendingActivation.hasX() ? Long.valueOf(pendingActivation.getX()) : null;
        session.beginAction();
        try {
            recordedPayment = new ArrayList<>(payment);
            // the human play path: Forge asks this controller for modes, X, targets and the cards costs use,
            // and every answer comes from the recorded action (Forge AI pays the mana, from the pool first)
            scripted = true;
            boolean r;
            try {
                r = forge.game.player.PlaySpellAbility.playSpellAbility(this, player, sa);
            } finally {
                scripted = false;
            }
            session.playedWithoutStack(player, sa);
            if (!r) {
                source.mismatch(seat, "recorded " + (pendingCast != null ? "cast" : "activation") + " of " + sa.getHostCard()
                    + " (" + sa + ") was not played; last log: " + lastLog());
            }
            return r;
        } finally {
            session.endAction();
            pendingCast = null;
            pendingActivation = null;
        }
    }

    /** The one card of {@code ids} that ceased to exist as the cost was paid (a token); 0 when none or several did. */
    private long onlyCeased(List<Long> ids) {
        List<Long> ceased = ids.stream().filter(source::ceased).toList();
        return ceased.size() == 1 ? ceased.get(0) : 0;
    }

    private String lastLog() {
        var entries = player.getGame().getGameLog().getLogEntries(null);
        return entries.isEmpty() ? "-" : entries.get(0).message();
    }

    /** The recorded colors for a mana ability that lets its controller choose them. */
    private static void expressChoice(SpellAbility m, List<magicdosa.protocol.v1.ManaUnit> produced) {
        if (m.getManaPart() == null || !(m.getManaPart().isAnyMana() || m.getManaPart().isComboMana())) {
            return;
        }
        List<String> units = new ArrayList<>();
        produced.forEach(u -> {
            for (int i = 0; i < Math.max(1, u.getAmount()); i++) {
                units.add(u.getColor());
            }
        });
        m.getManaPart().setExpressChoice(String.join(" ", units));
    }

    /** Whether the mana ability can make each of the colors (letters, "C" colorless). */
    private static boolean makes(SpellAbility m, List<String> colors) {
        if (m.getManaPart() == null) {
            return false;
        }
        for (String c : colors) {
            if (!m.getManaPart().canProduce(c, m)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The recorded payment's mana ability uses, one per source and ability with all the units it made: the record has
     * a piece per unit spent, and a source that makes two units of a choice of colors (Mystic Gate's {W}{U}) is
     * activated once, with both.
     */
    private static List<magicdosa.protocol.v1.ManaAbilityUse> mergedUses(List<magicdosa.protocol.v1.ManaPayment> payment) {
        java.util.LinkedHashMap<String, magicdosa.protocol.v1.ManaAbilityUse.Builder> uses = new java.util.LinkedHashMap<>();
        java.util.Set<String> withMade = new java.util.HashSet<>();
        for (magicdosa.protocol.v1.ManaPayment piece : payment) {
            if (!piece.hasAbility()) {
                continue;
            }
            var u = piece.getAbility();
            String key = u.getSourceId() + " " + u.getAbility();
            if (u.getMadeCount() > 0) {
                // all the activation made (protocol 10): its colours, the units the payment did not spend included
                uses.put(key, u.toBuilder().clearProduced().addAllProduced(u.getMadeList()).clearMade());
                withMade.add(key);
                continue;
            }
            var b = uses.get(key);
            if (b == null) {
                uses.put(key, u.toBuilder());
            } else if (!withMade.contains(key)) {
                b.addAllProduced(u.getProducedList());
            }
        }
        List<magicdosa.protocol.v1.ManaAbilityUse> out = new ArrayList<>();
        uses.values().forEach(b -> out.add(b.build()));
        return out;
    }

    /**
     * The mana that paid the filters' own costs in this payment, in record order: the record names a filter (Mystic
     * Gate's {W/U}, {T}: Add two) among the payment's sources, not the source that paid its cost, which shows only as
     * mana the seat added. Forge AI chose another source for it (a Plains for the {W/U} the real game paid with
     * Theorist's Sanctum's {U}; random-sideboard coverage 12-14, Azorius).
     */
    private java.util.ArrayDeque<magicdosa.protocol.v1.PoolMana> filterMana = new java.util.ArrayDeque<>();

    private void filterMana(List<magicdosa.protocol.v1.ManaPayment> payment) {
        java.util.Set<Long> named = new java.util.HashSet<>();
        for (magicdosa.protocol.v1.ManaPayment piece : payment) {
            if (piece.hasAbility()) {
                named.add(piece.getAbility().getSourceId());
            } else if (piece.hasPool()) {
                named.add(piece.getPool().getSourceId());
            }
        }
        filterMana = new java.util.ArrayDeque<>();
        for (magicdosa.protocol.v1.PoolMana m : source.manaAddedAhead(seat)) {
            if (!named.contains(m.getSourceId())) {
                filterMana.add(m);
            }
        }
    }

    /** Makes the recorded mana that paid a filter's own cost ({@link #filterMana}), as many units as the cost has. */
    private void makeFilterCostMana(SpellAbility filter) {
        int units = filter.getPayCosts().getTotalMana().getCMC();
        for (int i = 0; i < units && !filterMana.isEmpty(); i++) {
            magicdosa.protocol.v1.PoolMana m = filterMana.poll();
            Card c = card(m.getSourceId());
            if (c == null || c.isTapped()) {
                continue;
            }
            List<magicdosa.protocol.v1.ManaUnit> unit = List.of(magicdosa.protocol.v1.ManaUnit.newBuilder()
                .setColor(m.getColor()).setAmount(1).build());
            for (SpellAbility a : c.getManaAbilities()) {
                a.setActivatingPlayer(player);
                if (a.canPlay() && (a.getPayCosts() == null || !a.getPayCosts().hasManaCost()) && makes(a, List.of(m.getColor()))) {
                    expressChoice(a, unit);
                    if (forge.ai.ComputerUtil.playNoStack(player, a, player.getGame(), false)) {
                        break;
                    }
                }
            }
        }
    }

    /**
     * Plays a mana ability as Forge AI does (ComputerUtil.playNoStack), its cost cards (Gilded Goose's Food) taken from
     * the record's next moves: the record names the ability, not the Food it sacrificed, and Forge AI sacrificed another
     * one (random-sideboard cover2 12-14, Yawgmoth: the newer Food gone instead of the older).
     */
    private boolean playMana(SpellAbility m) {
        forge.game.cost.Cost cost = m.getPayCosts();
        if (cost == null || !usesCards(cost)) {
            return forge.ai.ComputerUtil.playNoStack(player, m, player.getGame(), false);
        }
        if (!forge.ai.ComputerUtilCost.canPayCost(m, player, false)) {
            return false;
        }
        forge.game.cost.CostPayment pay = new forge.game.cost.CostPayment(cost, m);
        if (pay.payComputerCosts(new RecordedCost(player, m, false, true))) {
            forge.game.ability.AbilityUtils.resolve(m);
            return true;
        }
        return false;
    }

    /** Activates the recorded mana ability of a source for the recorded mana (it goes to the pool). */
    private void makeMana(magicdosa.protocol.v1.ManaAbilityUse use) {
        Card c = card(use.getSourceId());
        if (c == null) {
            source.mismatch(seat, "mana source " + use.getSourceId() + " unknown");
            return;
        }
        List<String> units = new ArrayList<>(); // one color letter per unit of mana, as Forge's express choice wants
        use.getProducedList().forEach(m -> {
            for (int i = 0; i < Math.max(1, m.getAmount()); i++) {
                units.add(m.getColor());
            }
        });
        // abilities under the recorded key; one printed "Add {W} or {U}" is one Forge ability per color: the one that
        // makes the recorded colors first
        List<SpellAbility> abilities = new ArrayList<>(c.getManaAbilities());
        abilities.sort(java.util.Comparator.comparing(m -> !makes(m, units)));
        for (SpellAbility m : abilities) {
            m.setActivatingPlayer(player);
            if (!use.getAbility().equals(session.keys().abilityKey(m)) || !m.canPlay()) {
                continue;
            }
            expressChoice(m, use.getProducedList());
            // a filter (Mystic Gate's {W/U}, {T}: Add two) pays its own cost: Forge AI spends each unit as it makes it,
            // so the pool is empty when it activates the filter in the real game, and it pays the cost by tapping a
            // source (that mana goes to the filter, so the record does not name it). The mana made before stays
            // aside meanwhile (the pool's own iterator removes the exact units).
            List<forge.game.mana.Mana> aside = new ArrayList<>();
            if (m.getPayCosts() != null && m.getPayCosts().hasManaCost()) {
                for (java.util.Iterator<forge.game.mana.Mana> it = player.getManaPool().iterator(); it.hasNext(); ) {
                    aside.add(it.next());
                    it.remove();
                }
                makeFilterCostMana(m); // the recorded source pays the filter's cost from the pool
            }
            boolean made;
            makingColors = new java.util.ArrayDeque<>(units);
            try {
                made = playMana(m);
            } finally {
                makingColors = null;
                aside.forEach(player.getManaPool()::addManaNoEvent);
            }
            if (made) {
                return;
            }
        }
        for (forge.game.mana.Mana m : player.getManaPool()) {
            if (m.getSourceCard() != null && m.getSourceCard().getId() == c.getId()) {
                return; // made earlier (a priority action) and floating: the payment takes it from the pool
            }
        }
        if (c.isTapped()) {
            // already tapped for this payment (Forge AI tapped it while weighing how to pay): the payment goes on with
            // what is there; a payment that ends differently shows in the decisions and the game end
            return;
        }
        source.mismatch(seat, "mana ability " + use.getAbility() + " of " + c + " could not be activated");
    }

    /**
     * A spell cast while something resolves ("you may cast it"): Forge AI casts it as in the real game; its recorded
     * cast is used up here so that the record stays aligned.
     */
    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        Event e = source.peek(seat);
        if (e != null && e.getBodyCase() == Event.BodyCase.CAST_SPELL) {
            Card recorded = card(e.getCastSpell().getCardId());
            if (recorded != null && recorded == player.getGame().getCardState(tgtSA.getHostCard())) {
                source.consume(seat);
            }
        }
        return super.playSaFromPlayEffect(tgtSA);
    }

    /** While a recorded action is played the human way: answers come from it. */
    private boolean scripted;
    private List<ObjectRef> recordedTargets = List.of();
    private List<Long> recordedCosts = List.of();
    private List<Integer> recordedModes = List.of();
    private Long pendingX;
    /** The recorded action's payment until its mana payment takes it (null then): empty when it paid with life alone. */
    private List<magicdosa.protocol.v1.ManaPayment> recordedPayment;

    /**
     * Paying the mana of a recorded action: the recorded sources make their mana first (where the real game tapped
     * them, after the spell went on the stack), and Forge AI pays from the pool before it taps anything itself.
     */
    @Override
    public boolean payManaCost(forge.card.mana.ManaCost toPay, forge.game.cost.CostPartMana costPartMana, SpellAbility sa,
                               String prompt, forge.game.mana.ManaConversionMatrix matrix, boolean effect) {
        if (effect && !scripted && answering == 0 && costsMana(toPay)) {
            // a cost of mana alone paid while something resolves, outside an unless cost's answer: an agent seat's
            // "payOrNot" (protocol 50), declined: not paid
            Event e = source.takeChoice(seat, "payOrNot");
            if (e != null && !flag(e.getResolutionChoice(), true)) {
                return false;
            }
        }
        List<magicdosa.protocol.v1.ManaPayment> payment = null;
        if (scripted && recordedPayment != null) {
            payment = recordedPayment;
            recordedPayment = null; // taken first: making the mana pays the mana abilities' own costs here too
            filterMana(payment);
            mergedUses(payment).forEach(this::makeMana);
            // also with no recorded mana: a cost paid with life alone (Mutagenic Growth's {G/P} at 2 life, where Forge
            // AI gives up on it; 2026-12-03 audit G5) is paid with life as recorded
            toPay = phyrexianLife(toPay, payment, sa);
        } else if (!scripted && preparedPaying != null && !effect) {
            // Forge AI paying the action it prepared: the recorded sources make their mana now, where the real game
            // tapped them (a spell is on the stack already, so a mana source's trigger, City of Brass's, takes its ID
            // after the spell's, as in the real game; 2026-12-08). Taken first: making the mana pays the mana
            // abilities' own costs through here too (a second pass would sacrifice an Eldrazi Spawn already gone)
            List<magicdosa.protocol.v1.ManaPayment> prepared = preparedPaying;
            preparedPaying = null;
            filterMana(prepared);
            mergedUses(prepared).forEach(this::makeMana);
            // the same phyrexian shards are paid with life first (Forge AI would give up on them, the pool's mana being
            // made already: Dismember paid {B}, {G}, 2 life)
            toPay = phyrexianLife(toPay, prepared, sa);
        }
        boolean paid = super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
        if (paid && payment != null && !payment.isEmpty()) {
            settlePayment(sa, payment);
        }
        return paid;
    }

    /**
     * Phyrexian shards the real game paid with life: as many as the cost has mana symbols beyond the recorded units
     * (Dismember paid with {B}, {G} and 2 life). They are paid with life here, before Forge AI pays the rest from the
     * pool: with the recorded mana already made, Forge AI finds no untapped source and gives up on a phyrexian shard
     * left over (ComputerUtilMana only pays life while it still has sources, unless the whole cost is phyrexian).
     */
    private forge.card.mana.ManaCost phyrexianLife(forge.card.mana.ManaCost toPay,
                                                   List<magicdosa.protocol.v1.ManaPayment> payment, SpellAbility sa) {
        if (!toPay.hasPhyrexian() || toPay.countX() > 0) {
            return toPay;
        }
        int units = 0;
        for (magicdosa.protocol.v1.ManaPayment piece : payment) {
            if (piece.hasAbility()) {
                for (magicdosa.protocol.v1.ManaUnit u : piece.getAbility().getProducedList()) {
                    units += Math.max(1, u.getAmount());
                }
            } else {
                units++;
            }
        }
        int life = Math.min(toPay.getPhyrexianCount(), toPay.getCMC() - units);
        if (life <= 0 || !player.canPayLife(2 * life, false, sa)) {
            return toPay;
        }
        forge.game.mana.ManaCostBeingPaid rest = new forge.game.mana.ManaCostBeingPaid(toPay);
        for (int i = 0; i < life; i++) {
            rest.payPhyrexian();
        }
        player.payLife(2 * life, sa, false);
        sa.setSpendPhyrexianMana(true);
        return rest.toManaCost();
    }

    /**
     * After Forge AI paid a recorded action: the mana it spent becomes the recorded mana. The recorded sources made all
     * their mana first ({C}{C} from an Eldrazi Temple, of which the real game spent one), so Forge AI may have spent
     * another unit and left a recorded one floating (a {G} instead of the Temple's second {C}). Such units trade places:
     * the recorded unit leaves the pool for the paying mana, the other one goes back to the pool. Units are told apart
     * by color and source (the public view of the pool); Forge's Mana.equals compares by value, so the pool's own
     * iterator removes the exact unit.
     */
    /** Whether the pool holds a unit of {@code colorSource} ("R/352"). */
    private boolean poolHas(ObservationBuilder observations, String colorSource) {
        for (forge.game.mana.Mana m : player.getManaPool()) {
            magicdosa.protocol.v1.PoolMana pm = observations.poolMana(m);
            if ((pm.getColor() + "/" + pm.getSourceId()).equals(colorSource)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The spell or ability as it was paid: a cast with a keyword cost chosen (replicate) is paid as another SpellAbility
     * object, the one on the stack, so the chosen one spent nothing ("payment of Consign to Memory: recorded [U/118,
     * U/119], spent []", 12-03 audit D).
     */
    private SpellAbility paidVersion(SpellAbility sa) {
        if (!sa.getPayingMana().isEmpty()) {
            return sa;
        }
        for (var si : player.getGame().getStack()) {
            SpellAbility x = si.getSpellAbility();
            if (x != sa && x.getHostCard() == sa.getHostCard() && !x.getPayingMana().isEmpty()) {
                return x;
            }
        }
        return sa;
    }

    private void settlePayment(SpellAbility sa, List<magicdosa.protocol.v1.ManaPayment> payment) {
        ObservationBuilder observations = session.observationBuilder();
        List<String> recorded = new ArrayList<>();
        for (magicdosa.protocol.v1.ManaPayment piece : payment) {
            // a source gone since (a sacrificed Eldrazi Spawn) shows as no source on its mana
            if (piece.hasAbility()) {
                long id = piece.getAbility().getSourceId();
                for (magicdosa.protocol.v1.ManaUnit u : piece.getAbility().getProducedList()) {
                    for (int i = 0; i < Math.max(1, u.getAmount()); i++) {
                        recorded.add(u.getColor() + "/" + (card(id) == null ? 0 : id));
                    }
                }
            } else {
                long id = piece.getPool().getSourceId();
                recorded.add(piece.getPool().getColor() + "/" + (card(id) == null ? 0 : id));
            }
        }
        List<forge.game.mana.Mana> paying = sa.getPayingMana();
        List<String> missing = new ArrayList<>(recorded); // recorded units Forge AI did not spend
        List<forge.game.mana.Mana> wrong = new ArrayList<>(); // units it spent that the record does not have
        for (forge.game.mana.Mana m : paying) {
            magicdosa.protocol.v1.PoolMana pm = observations.poolMana(m);
            if (!missing.remove(pm.getColor() + "/" + pm.getSourceId())) {
                wrong.add(m);
            }
        }
        // a spent unit of a recorded color from another source than the record names pays alike (the record's source of
        // a color can be wrong, see below): it stands for that recorded unit when the record's source has none left
        for (java.util.Iterator<forge.game.mana.Mana> it = wrong.iterator(); it.hasNext(); ) {
            String color = observations.poolMana(it.next()).getColor();
            String named = null;
            for (String r : missing) {
                if (r.startsWith(color + "/") && !poolHas(observations, r)) {
                    named = r;
                    break;
                }
            }
            if (named != null) {
                missing.remove(named);
                it.remove();
            }
        }
        for (forge.game.mana.Mana w : wrong) {
            forge.game.mana.Mana swap = null;
            for (forge.game.mana.Mana m : player.getManaPool()) {
                magicdosa.protocol.v1.PoolMana pm = observations.poolMana(m);
                if (missing.contains(pm.getColor() + "/" + pm.getSourceId())) {
                    swap = m;
                    break;
                }
            }
            String taken = null;
            if (swap == null) {
                // a recorded unit of this color whose source is not in the pool: the record can name the wrong one of
                // two units of a color (Forge's pool removes the first equal unit, so the real game spent R from one
                // Mountain and recorded the other's; 2026-11-30, tm-12-g1: "R from 352" twice). Units of one color
                // pay alike, so a pool unit of a missing recorded color takes its place
                for (forge.game.mana.Mana m : player.getManaPool()) {
                    String color = observations.poolMana(m).getColor();
                    for (String r : missing) {
                        if (r.startsWith(color + "/")) {
                            swap = m;
                            taken = r;
                            break;
                        }
                    }
                    if (swap != null) {
                        break;
                    }
                }
            }
            if (swap == null) {
                List<String> spent = new ArrayList<>();
                paying.forEach(m -> spent.add(observations.poolMana(m).getColor() + "/" + observations.poolMana(m).getSourceId()));
                source.mismatch(seat, "payment of " + sa.getHostCard() + ": recorded " + recorded + ", spent " + spent);
                return;
            }
            magicdosa.protocol.v1.PoolMana pm = observations.poolMana(swap);
            missing.remove(taken != null ? taken : pm.getColor() + "/" + pm.getSourceId());
            for (java.util.Iterator<forge.game.mana.Mana> it = player.getManaPool().iterator(); it.hasNext(); ) {
                if (it.next() == swap) {
                    it.remove();
                    break;
                }
            }
            player.getManaPool().addManaNoEvent(w);
            for (int i = 0; i < paying.size(); i++) {
                if (paying.get(i) == w) {
                    paying.set(i, swap);
                    break;
                }
            }
        }
        if (!missing.isEmpty()) {
            List<String> spent = new ArrayList<>();
            paying.forEach(m -> spent.add(observations.poolMana(m).getColor() + "/" + observations.poolMana(m).getSourceId()));
            source.mismatch(seat, "payment of " + sa.getHostCard() + ": recorded " + recorded + ", spent " + spent);
        }
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        if (!scripted) {
            return super.chooseTargetsFor(currentAbility);
        }
        currentAbility.resetTargets();
        int max = Math.max(1, currentAbility.getMaxTargets());
        while (!recordedTargets.isEmpty() && currentAbility.getTargets().size() < max) {
            GameObject o = targetOf(recordedTargets.get(0));
            if (o == null || (o instanceof GameEntity ge && !currentAbility.canTarget(ge))) {
                break;
            }
            currentAbility.getTargets().add(o);
            recordedTargets.remove(0);
        }
        return currentAbility.isTargetNumberValid();
    }

    @Override
    public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(Player p, SpellAbility ability, boolean effect, String prompt) {
        if (recordedCosts.isEmpty() && ability != null && ability.isManaAbility() && ability.getPayCosts() != null
                && usesCards(ability.getPayCosts())) {
            // a mana ability played as a recorded action or within a payment (Gilded Goose): its cost cards (the Food)
            // are the ones the record moves next, not Forge AI's pick (random-sideboard cover2 12-14, Yawgmoth)
            return new RecordedCost(p, ability, effect, true);
        }
        if (!scripted || recordedCosts.isEmpty()) {
            return super.getCostDecisionMaker(p, ability, effect, prompt);
        }
        return new RecordedCost(p, ability, effect, false);
    }

    /**
     * A triggered ability with a cost, played as it resolves (Pia, Aether Ascetic's "you may discard a card. If you do,
     * ..."): no recorded action lists the cards its cost used, but the record moves them next. Forge AI would pick its
     * own (ComputerUtil.playNoStack), which are not public when hidden (Yawgmoth mirror m5-g1 turn 8, 2026-12-12: it
     * discarded another card of the sampled hand). Paid here as Forge AI pays it, with the record's cards.
     */
    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean canSetupTargets) {
        forge.game.cost.Cost cost = effectSA.getPayCosts();
        if (!canSetupTargets && !scripted && cost != null && cost.hasManaCost() && costsMana(cost.getTotalMana())
                && Boolean.FALSE.equals(recordedPayOrNot())) {
            return; // the seat declined to pay (Nihil Spellbomb's {B}): nothing is paid, the ability does nothing
        }
        if (canSetupTargets || cost == null || !usesCards(cost)) {
            super.playSpellAbilityNoStack(effectSA, canSetupTargets);
            return;
        }
        // as ComputerUtil.playNoStack (an effect: nothing moves to the stack)
        if (!forge.ai.ComputerUtilCost.canPayCost(effectSA, player, true)) {
            return;
        }
        forge.game.cost.CostPayment pay = new forge.game.cost.CostPayment(cost, effectSA);
        if (pay.payComputerCosts(new RecordedCost(player, effectSA, true, true))) {
            forge.game.ability.AbilityUtils.resolve(effectSA);
        }
    }

    /**
     * Whether the seat paid a cost of mana alone asked while something resolves ("payOrNot", protocol 50), or null when
     * the record does not say: nothing was asked (the seat could not pay), or a Forge AI seat paid it its own way. A
     * record from before protocol 50 does not hold the answer: the seat paid when the record spends its mana before the
     * seat's next action (random-sideboard coverage 12-14: Nihil Spellbomb's {B} declined, the replay's Forge AI paid it
     * and drew).
     */
    private Boolean recordedPayOrNot() {
        Event e = source.takeChoice(seat, "payOrNot");
        if (e != null) {
            return flag(e.getResolutionChoice(), true);
        }
        return session.recordsPayOrNot() ? null : source.spendsManaAhead(seat);
    }

    /**
     * A cost's card type without the conditions on the whole set of cards (CostExile.canPay strips them the same way):
     * Nethergoyf's escape exiles "Card.Other+withTypesGE4", other cards with four or more card types among them. As a
     * per-card property no card matched, so the recorded cards were not taken and Forge AI found none either: the
     * recorded escape cast was not played (random-sideboard coverage 12-14, Rakdos).
     */
    static String perCard(String type) {
        return type.replaceAll("\\+with(TypesGE|TotalCMCEQ|TotalCMCGE)[^;+]*", "").replace("+withSharedCardType", "");
    }

    /** Whether a mana cost asks for any mana: not {0} (a delayed trigger's free draw, Mishra's Bauble) or no cost. */
    private static boolean costsMana(forge.card.mana.ManaCost m) {
        return m != null && !m.isNoCost() && !m.isZero();
    }

    /**
     * Whether a cost chooses its cards (a sacrifice, exile or discard that is not of the source itself): its own source
     * chosen for "sacrifice a creature" (Carrion Feeder sacrificing itself) is the seat's choice, where Forge AI picked
     * another creature (Cauldron Familiar; random-sideboard cover2 12-14, Yawgmoth).
     */
    private static boolean choosesCards(forge.game.cost.Cost cost) {
        if (cost == null) {
            return false;
        }
        for (forge.game.cost.CostPart part : cost.getCostParts()) {
            if ((part instanceof forge.game.cost.CostDiscard || part instanceof forge.game.cost.CostExile
                    || part instanceof forge.game.cost.CostSacrifice) && !part.payCostFromSource()) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesCards(forge.game.cost.Cost cost) {
        for (forge.game.cost.CostPart part : cost.getCostParts()) {
            if (part instanceof forge.game.cost.CostDiscard || part instanceof forge.game.cost.CostExile
                    || part instanceof forge.game.cost.CostSacrifice) {
                return true;
            }
        }
        return false;
    }

    /**
     * The cards a cost uses, from the recorded action (those valid for this cost), or while something resolves from the
     * record's next moves out of the cost's zone; else Forge AI's choice.
     */
    private final class RecordedCost extends forge.ai.AiCostDecision {
        private final SpellAbility ability;
        private final boolean ahead;
        /** The record's next moves by zone, read before the payment's own choice was taken; null: read when asked. */
        private final Map<ZoneType, List<Long>> moves;

        RecordedCost(Player p, SpellAbility ability, boolean effect, boolean ahead) {
            this(p, ability, effect, ahead, null);
        }

        RecordedCost(Player p, SpellAbility ability, boolean effect, boolean ahead, Map<ZoneType, List<Long>> moves) {
            super(p, ability, effect);
            this.ability = ability;
            this.ahead = ahead;
            this.moves = moves;
        }

        private forge.game.cost.PaymentDecision recorded(forge.game.cost.CostPartWithList cost, CardCollectionView valid,
                                                          int amount, java.util.function.Supplier<forge.game.cost.PaymentDecision> ai,
                                                          ZoneType from) {
            CardCollection out = new CardCollection();
            if (ahead) {
                magicdosa.protocol.v1.Zone zone = from == ZoneType.Hand ? magicdosa.protocol.v1.Zone.ZONE_HAND
                    : from == ZoneType.Battlefield ? magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
                    : from == ZoneType.Graveyard ? magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
                    : from == ZoneType.Library ? magicdosa.protocol.v1.Zone.ZONE_LIBRARY : null;
                if (zone == null) {
                    return ai.get();
                }
                for (long id : moves != null ? moves.getOrDefault(from, List.of())
                        : ReplayAiController.this.source.movesAhead(seat, zone)) {
                    Card c = card(id);
                    if (c != null && valid.contains(c) && !out.contains(c) && out.size() < amount) {
                        out.add(c);
                    }
                }
                return out.size() == amount ? forge.game.cost.PaymentDecision.card(out) : ai.get();
            }
            for (long id : new ArrayList<>(recordedCosts)) {
                Card c = card(id);
                if (c != null && valid.contains(c) && out.size() < amount) {
                    out.add(c);
                    recordedCosts.remove(id);
                }
            }
            return out.size() == amount ? forge.game.cost.PaymentDecision.card(out) : ai.get();
        }

        private CardCollectionView valid(forge.game.cost.CostPartWithList cost, Iterable<ZoneType> zones) {
            CardCollection all = new CardCollection();
            for (ZoneType z : zones) {
                all.addAll(player.getCardsIn(z));
            }
            return forge.game.card.CardLists.getValidCards(all, perCard(cost.getType()).split(";"), player, ability.getHostCard(), ability);
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostExile cost) {
            if (cost.payCostFromSource() || ahead && cost.getFrom().size() != 1) {
                return super.visit(cost);
            }
            return recorded(cost, valid(cost, cost.getFrom()), cost.getAbilityAmount(ability), () -> super.visit(cost),
                cost.getFrom().get(0));
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostDiscard cost) {
            if (cost.payCostFromSource()) {
                return super.visit(cost);
            }
            return recorded(cost, valid(cost, List.of(ZoneType.Hand)), cost.getAbilityAmount(ability), () -> super.visit(cost),
                ZoneType.Hand);
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostSacrifice cost) {
            if (cost.payCostFromSource()) {
                return super.visit(cost);
            }
            return recorded(cost, valid(cost, List.of(ZoneType.Battlefield)), cost.getAbilityAmount(ability), () -> super.visit(cost),
                ZoneType.Battlefield);
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostTapType cost) {
            if (ahead) {
                return super.visit(cost); // tapping moves nothing the record would show
            }
            return recorded(cost, valid(cost, List.of(ZoneType.Battlefield)), cost.getAbilityAmount(ability), () -> super.visit(cost),
                ZoneType.Battlefield);
        }
    }

    /** The recorded targets, in order, over the parts of the ability that target (each up to its maximum). */
    private void setTargets(SpellAbility root, List<ObjectRef> targets) {
        int next = 0;
        for (SpellAbility s = root; s != null; s = s.getSubAbility()) {
            if (!s.usesTargeting()) {
                continue;
            }
            s.resetTargets();
            int max = s.getMaxTargets();
            int taken = 0;
            while (next < targets.size() && taken < Math.max(1, max)) {
                GameObject o = targetOf(targets.get(next));
                if (o == null || (o instanceof GameEntity ge && !s.canTarget(ge))) {
                    break;
                }
                s.getTargets().add(o);
                next++;
                taken++;
            }
        }
        if (next < targets.size()) {
            source.mismatch(seat, "targets " + targets + " not all placed on " + root);
        }
    }

    /** A target: a player, a card, or a spell / ability on the stack by its entity ID. */
    private GameObject targetOf(ObjectRef r) {
        if (r.hasPlayerSeat()) {
            return session.player(r.getPlayerSeat());
        }
        Card c = card(r.getEntityId());
        if (c != null && c.isInZone(ZoneType.Stack)) {
            for (var si : player.getGame().getStack()) {
                if (si.getSpellAbility().isSpell() && si.getSpellAbility().getHostCard() == c) {
                    return si.getSpellAbility();
                }
            }
        }
        if (c != null) {
            return c;
        }
        for (var si : player.getGame().getStack()) {
            if (!si.getSpellAbility().isSpell() && session.ids().hasAbilityId(si) && session.ids().abilityId(si) == r.getEntityId()) {
                return si.getSpellAbility();
            }
        }
        return null;
    }

    // ---- before the game ----

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        Event e = take(Event.BodyCase.MULLIGAN);
        if (e == null) {
            source.mismatch(seat, "mulligan asked; none recorded");
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }
        reportMulligan(e.getMulligan().getKeep());
        return e.getMulligan().getKeep();
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        Event e = take(Event.BodyCase.BOTTOM_CARDS);
        if (e == null) {
            source.mismatch(seat, "cards to bottom asked; none recorded");
            return super.tuckCardsViaMulligan(hand, cardsToReturn);
        }
        CardCollection out = new CardCollection();
        for (long id : e.getBottomCards().getCardIdsList()) {
            Card c = card(id);
            if (c != null) {
                out.add(c);
            }
        }
        reportBottom(out);
        return out;
    }

    // ---- combat ----

    /** Forge's "Attack declaration invalid" notices in a row (one per ask), and whether one came since the last ask. */
    private int invalidAttacks;
    private boolean invalidSinceAsk;

    @Override
    public void notifyOfValue(SpellAbility sa, forge.game.GameObject target, String value) {
        if (sa == null && target == null && "Attack declaration invalid".equals(value)) {
            invalidAttacks++;
            invalidSinceAsk = true;
        }
        super.notifyOfValue(sa, target, value);
    }

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        if (!invalidSinceAsk) {
            invalidAttacks = 0; // a new declaration, not a re-ask
        }
        invalidSinceAsk = false;
        if (invalidAttacks > 0) {
            // Forge asks again until the declaration is legal (PhaseHandler.declareAttackersTurnBasedAction): the
            // record's attack (or none, when its next event is no attack) does not fit this game, e.g. a creature that
            // must attack (Dragon's Rage Channeler with delirium). Answering the same again spun forever (sgen1-101-g3,
            // 2026-12-03: every later decision hit the 10-minute hang guard). The shadow differs from the real game
            // here: a critical mismatch, recovered as any other (the replay never declares an attack of its own).
            source.refused(seat, "the recorded attack is not legal here (turn " + player.getGame().getPhaseHandler().getTurn()
                + "); next recorded: " + describe(source.peek(seat)));
            throw new IllegalStateException("the replay went on after a refused attack");
        }
        Event e = take(Event.BodyCase.DECLARE_ATTACKERS);
        if (e == null) {
            return; // no attack recorded: nobody attacks
        }
        for (Attack a : e.getDeclareAttackers().getAttacksList()) {
            Card c = card(a.getAttackerId());
            GameEntity defender = entity(a.getDefender());
            if (c == null || defender == null) {
                source.mismatch(seat, "attack " + a + " names an unknown object");
                continue;
            }
            combat.addAttacker(c, defender);
        }
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        Event e = take(Event.BodyCase.DECLARE_BLOCKERS);
        if (e == null) {
            return;
        }
        for (Block b : e.getDeclareBlockers().getBlocksList()) {
            Card blocker = card(b.getBlockerId());
            Card attacker = card(b.getAttackerId());
            if (blocker == null || attacker == null) {
                source.mismatch(seat, "block " + b + " names an unknown object");
                continue;
            }
            combat.addBlocker(attacker, blocker);
        }
    }

    // ---- trigger order ----

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (activePlayerSAs.size() < 2) {
            return activePlayerSAs;
        }
        Event e = take(Event.BodyCase.TRIGGER_ORDER);
        if (e == null) {
            source.mismatch(seat, "trigger order asked; none recorded");
            return super.orderSimultaneousSa(activePlayerSAs);
        }
        List<SpellAbility> out = new ArrayList<>();
        for (long id : e.getTriggerOrder().getAbilityIdsList()) {
            for (SpellAbility sa : activePlayerSAs) {
                if (!out.contains(sa) && session.triggerId(sa) == id) {
                    out.add(sa);
                }
            }
        }
        for (SpellAbility sa : activePlayerSAs) {
            if (!out.contains(sa)) {
                out.add(sa); // entries without a trigger ID keep Forge's order after the recorded ones
            }
        }
        // the event the real Forge AI made is reproduced by the shadow game's own session
        session.reportAction(b -> b.setTriggerOrder(e.getTriggerOrder()));
        return out;
    }

    // ---- public choices: from the record ----

    private List<Card> cards(ResolutionChoice r) {
        List<Card> out = new ArrayList<>();
        for (ObjectRef o : r.getChosenList()) {
            GameEntity e = entity(o);
            if (e instanceof Card c) {
                out.add(c);
            }
        }
        return out;
    }

    private <T extends GameEntity> List<T> entities(ResolutionChoice r, Iterable<T> offered) {
        List<T> out = new ArrayList<>();
        for (ObjectRef o : r.getChosenList()) {
            GameEntity e = entity(o);
            for (T t : offered) {
                if (t == e) {
                    out.add(t);
                }
            }
        }
        return out;
    }

    private static boolean flag(ResolutionChoice r, boolean otherwise) {
        return r == null || r.getValuesCount() == 0 ? otherwise : r.getValues(0).getFlag();
    }

    private static Integer number(ResolutionChoice r) {
        return r == null || r.getValuesCount() == 0 ? null : (int) r.getValues(0).getNumber();
    }

    private static String text(ResolutionChoice r) {
        return r == null || r.getValuesCount() == 0 ? null : r.getValues(0).getText();
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        ResolutionChoice r = choice("choosePermanentsToSacrifice");
        return r == null ? super.answerChoosePermanentsToSacrifice(sa, min, max, validTargets, message) : new CardCollection(cards(r));
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        ResolutionChoice r = choice("choosePermanentsToDestroy");
        return r == null ? super.answerChoosePermanentsToDestroy(sa, min, max, validTargets, message) : new CardCollection(cards(r));
    }

    @Override
    protected Integer answerAnnounceRequirements(SpellAbility ability, int min, int max, String announce) {
        if (scripted && "X".equals(announce)) {
            Long x = pendingX;
            if (x != null) {
                // the cast names X; an agent seat also recorded its X announcement (Forge AI does not ask): taken, so the
                // record has nothing left over (12-03, Wrath of the Skies: "next recorded: choice announceRequirements")
                source.takeChoice(seat, "announceRequirements");
                return (int) (long) x;
            }
        }
        ResolutionChoice r = choice("announceRequirements");
        Integer n = number(r);
        if (n == null && scripted && !"X".equals(announce) && session.inAction()) {
            // another number announced while casting the recorded spell, not recorded: Forge AI sets it on its own play
            // path without asking. The ones our decks have count cards a cost takes from the hand (March of
            // Otherworldly Light: how many white cards to exile): the recorded cost cards still in the hand.
            int inHand = 0;
            for (long id : recordedCosts) {
                Card c = card(id);
                if (c != null && c.isInZone(ZoneType.Hand)) {
                    inHand++;
                }
            }
            if (inHand >= min && inHand <= max) {
                return inHand;
            }
        }
        return n == null ? super.answerAnnounceRequirements(ability, min, max, announce) : n;
    }

    @Override
    protected CardCollectionView answerChooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max,
                                                             boolean isOptional, Map<String, Object> params) {
        ResolutionChoice r = choice("chooseCardsForEffect");
        if (r == null && min == 0 && source.noRecordMeansNone()) {
            return new CardCollection();
        }
        return r == null ? super.answerChooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params) : new CardCollection(cards(r));
    }

    @Override
    protected <T extends GameEntity> T answerChooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal, SpellAbility sa,
                                                                         String title, boolean isOptional, Player relatedPlayer, Map<String, Object> params) {
        ResolutionChoice r = choice("chooseSingleEntityForEffect");
        if (r == null) {
            return super.answerChooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
        }
        List<T> chosen = entities(r, optionList);
        return chosen.isEmpty() ? null : chosen.get(0);
    }

    @Override
    protected <T extends GameEntity> List<T> answerChooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max, DelayedReveal delayedReveal,
                                                                           SpellAbility sa, String title, Player relatedPlayer, Map<String, Object> params) {
        ResolutionChoice r = choice("chooseEntitiesForEffect");
        if (r == null && min == 0 && source.noRecordMeansNone()) {
            return new ArrayList<>();
        }
        return r == null ? super.answerChooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params)
            : entities(r, optionList);
    }

    @Override
    protected List<SpellAbility> answerChooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title, int num,
                                                                    Map<String, Object> params) {
        ResolutionChoice r = choice("chooseSpellAbilitiesForEffect");
        if (r == null) {
            return super.answerChooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        }
        List<SpellAbility> out = new ArrayList<>();
        r.getOptionsList().forEach(i -> out.add(spells.get(i)));
        return out;
    }

    @Override
    protected SpellAbility answerChooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title, Map<String, Object> params) {
        if (spells.size() <= 1) {
            return super.answerChooseSingleSpellForEffect(spells, sa, title, params);
        }
        ResolutionChoice r = choice("chooseSingleSpellForEffect");
        return r == null || r.getOptionsCount() == 0 ? super.answerChooseSingleSpellForEffect(spells, sa, title, params)
            : spells.get(r.getOptions(0));
    }

    @Override
    protected boolean answerConfirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow,
                                          Map<String, Object> params) {
        ResolutionChoice r = choice("confirmAction");
        return r == null ? super.answerConfirmAction(sa, mode, message, options, cardToShow, params) : flag(r, false);
    }

    @Override
    protected boolean answerConfirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA, GameEntity affected, String question) {
        ResolutionChoice r = choice("confirmReplacementEffect");
        return r == null ? super.answerConfirmReplacementEffect(replacementEffect, effectSA, affected, question) : flag(r, false);
    }

    @Override
    protected boolean answerConfirmTrigger(WrappedAbility sa) {
        ResolutionChoice r = choice("confirmTrigger");
        return r == null ? super.answerConfirmTrigger(sa) : flag(r, false);
    }

    @Override
    protected boolean answerWillPutCardOnTop(Card c) {
        ResolutionChoice r = choice("willPutCardOnTop");
        return r == null ? super.answerWillPutCardOnTop(c) : flag(r, true);
    }

    @Override
    protected CardCollection answerChooseCardsToDiscardFrom(Player playerDiscard, SpellAbility sa, CardCollection validCards, int min, int max,
                                                            DelayedReveal delayedReveal) {
        ResolutionChoice r = choice("chooseCardsToDiscardFrom");
        return r == null ? super.answerChooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, delayedReveal) : new CardCollection(cards(r));
    }

    @Override
    protected CardCollectionView answerChooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        ResolutionChoice r = choice("chooseCardsToDiscardToMaximumHandSize");
        return r == null ? super.answerChooseCardsToDiscardToMaximumHandSize(numDiscard) : new CardCollection(cards(r));
    }

    @Override
    protected CardCollectionView answerChooseCardsToDelve(int genericAmount, CardCollection grave) {
        if (isWeighing()) {
            // Forge AI weighing the recorded cast checks whether it can pay (CostAdjustment in a test): not the cast's
            // delve, which the record holds after the cast. Asked for the record, the check found the cast next and
            // counted a replay mismatch (cover2 12-14, Murktide Regent: cov0-1-g2, cov6-0-g2, cov6-1-g2)
            return super.answerChooseCardsToDelve(genericAmount, grave);
        }
        ResolutionChoice r = choice("chooseCardsToDelve");
        return r == null ? super.answerChooseCardsToDelve(genericAmount, grave) : new CardCollection(cards(r));
    }

    /** A real payment's convoke: the recorded cards with the recorded shards (a cost check: Forge AI's own answer). */
    @Override
    protected Map<Card, forge.card.mana.ManaCostShard> answerChooseCardsForConvokeOrImprovise(SpellAbility sa,
            forge.card.mana.ManaCost manaCost, CardCollectionView untappedCards, boolean artifacts, boolean creatures,
            Integer maxReduction, boolean real) {
        if (!real) {
            return super.answerChooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction, false);
        }
        ResolutionChoice r = choice("chooseCardsForConvokeOrImprovise");
        if (r != null) {
            List<Card> cards = cards(r);
            List<forge.card.mana.ManaCostShard> shards = convokeShards(r.getValuesList());
            if (shards != null && shards.size() == cards.size() && cards.size() == r.getChosenCount()
                    && cards.stream().allMatch(untappedCards::contains)) {
                Map<Card, forge.card.mana.ManaCostShard> out = new java.util.LinkedHashMap<>();
                for (int i = 0; i < cards.size(); i++) {
                    out.put(cards.get(i), shards.get(i));
                }
                return out;
            }
            source.mismatch(seat, "chooseCardsForConvokeOrImprovise: recorded cards or shards not usable here");
        }
        return super.answerChooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction, true);
    }

    @Override
    protected List<AbilitySub> answerChooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        if (scripted && !recordedModes.isEmpty()) {
            List<AbilitySub> all = sa.getRootAbility().getAdditionalAbilityList("Choices");
            List<AbilitySub> out = new ArrayList<>();
            for (int i : recordedModes) {
                for (AbilitySub p : possible) {
                    if (i < all.size() && (p == all.get(i) || p.getDescription().equals(all.get(i).getDescription()))) {
                        out.add(p);
                        break;
                    }
                }
            }
            return out;
        }
        ResolutionChoice r = choice("chooseModeForAbility");
        if (r == null) {
            return super.answerChooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        List<AbilitySub> all = sa.getRootAbility().getAdditionalAbilityList("Choices");
        List<AbilitySub> out = new ArrayList<>();
        for (int i : r.getOptionsList()) {
            AbilitySub mode = i < all.size() ? all.get(i) : null;
            for (AbilitySub p : possible) {
                if (mode != null && (p == mode || p.getDescription().equals(mode.getDescription()))) {
                    out.add(p);
                    break;
                }
            }
        }
        return out;
    }

    @Override
    protected int answerChooseNumber(SpellAbility sa, String title, int min, int max) {
        if (max <= min) {
            return super.answerChooseNumber(sa, title, min, max);
        }
        Integer n = number(choice("chooseNumber"));
        return n == null ? super.answerChooseNumber(sa, title, min, max) : n;
    }

    @Override
    protected int answerChooseNumber(SpellAbility sa, String title, List<Integer> values, Player relatedPlayer) {
        if (values.size() <= 1) {
            return super.answerChooseNumber(sa, title, values, relatedPlayer);
        }
        Integer n = number(choice("chooseNumber"));
        return n == null ? super.answerChooseNumber(sa, title, values, relatedPlayer) : n;
    }

    @Override
    protected boolean answerChooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
        ResolutionChoice r = choice("chooseBinary");
        return r == null ? super.answerChooseBinary(sa, question, kindOfChoice, defaultChoice) : flag(r, false);
    }

    /**
     * While a recorded mana activation is replayed ({@link #makeMana}): the colours it made, in order. A source that
     * asks its controller for the colour as it makes the mana (Gemstone Caverns with a luck counter: "Add one mana of
     * any color") takes the recorded one; Forge AI chose it inside its payment without a public choice, so the record
     * has no chooseColor for it.
     */
    private java.util.Deque<String> makingColors;

    @Override
    protected boolean colourInPayment(SpellAbility sa) {
        return makingColors != null; // a recorded payment's colours: no separate choice (as in the real game)
    }

    @Override
    protected byte answerChooseColor(String message, SpellAbility sa, forge.card.ColorSet colors) {
        if (makingColors != null && !makingColors.isEmpty()) {
            byte made = forge.card.MagicColor.fromName(makingColors.peekFirst());
            if (made != 0 && colors.hasAnyColor(made)) {
                makingColors.pollFirst();
                return made;
            }
        }
        if (colors.countColors() <= 1) {
            return super.answerChooseColor(message, sa, colors);
        }
        // a mana ability replayed from its record (ActivateManaAbility.produced, set as its express choice): the real
        // game reports no separate colour choice for it since mana payment A′
        if (sa != null && sa.isManaAbility() && sa.getManaPart() != null && !sa.getManaPart().getExpressChoice().isEmpty()) {
            byte made = forge.card.MagicColor.fromName(sa.getManaPart().getExpressChoice().split(" ")[0]);
            if (made != 0 && colors.hasAnyColor(made)) {
                return made;
            }
        }
        String t = text(choice("chooseColor"));
        if (t == null) {
            return super.answerChooseColor(message, sa, colors);
        }
        return forge.card.MagicColor.fromName(t);
    }

    @Override
    protected CounterType answerChooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        if (options.size() <= 1) {
            return super.answerChooseCounterType(options, sa, prompt, params);
        }
        String t = text(choice("chooseCounterType"));
        for (CounterType o : options) {
            if (ObservationBuilder.counterName(o).equals(t)) {
                return o;
            }
        }
        return super.answerChooseCounterType(options, sa, prompt, params);
    }

    @Override
    protected CardCollectionView answerChooseCardsForCost(CardCollectionView optionList, SpellAbility sa, forge.game.cost.CostPartWithList cpl,
                                                          int amount, boolean isOptional, String prompt) {
        ResolutionChoice r = choice("chooseCardsForCost");
        return r == null ? super.answerChooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt) : new CardCollection(cards(r));
    }

    @Override
    protected Card answerChooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList,
                                                       DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        ResolutionChoice r = choice("chooseSingleCardForZoneChange");
        if (r == null) {
            return super.answerChooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
        }
        List<Card> c = cards(r);
        return c.isEmpty() ? null : c.get(0);
    }

    @Override
    protected List<Card> answerChooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList,
                                                        int min, int max, DelayedReveal delayedReveal, String selectPrompt, Player decider) {
        ResolutionChoice r = choice("chooseCardsForZoneChange");
        return r == null ? super.answerChooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, delayedReveal, selectPrompt, decider)
            : cards(r);
    }

    @Override
    protected CardCollection answerOrderBlockers(Card attacker, CardCollection blockers) {
        ResolutionChoice r = choice("orderBlockers");
        return r == null ? super.answerOrderBlockers(attacker, blockers) : new CardCollection(cards(r));
    }

    @Override
    protected ReplacementEffect answerChooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        if (possibleReplacers.size() <= 1) {
            return super.answerChooseSingleReplacementEffect(possibleReplacers);
        }
        ResolutionChoice r = choice("chooseSingleReplacementEffect");
        return r == null || r.getOptionsCount() == 0 ? super.answerChooseSingleReplacementEffect(possibleReplacers)
            : possibleReplacers.get(r.getOptions(0));
    }

    @Override
    protected int answerChooseNumberForCostReduction(SpellAbility sa, int min, int max) {
        if (max <= min) {
            return super.answerChooseNumberForCostReduction(sa, min, max);
        }
        Integer n = number(choice("chooseNumberForCostReduction"));
        return n == null ? super.answerChooseNumberForCostReduction(sa, min, max) : n;
    }

    @Override
    protected int answerChooseNumberForKeywordCost(SpellAbility sa, forge.game.cost.Cost cost, forge.game.keyword.KeywordInterface keyword,
                                                   String prompt, int max) {
        if (max <= 0) {
            return super.answerChooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
        }
        Integer n = number(choice("chooseNumberForKeywordCost"));
        return n == null ? super.answerChooseNumberForKeywordCost(sa, cost, keyword, prompt, max) : n;
    }

    @Override
    protected List<forge.game.spellability.OptionalCostValue> answerChooseOptionalCosts(SpellAbility choosen,
                                                                                      List<forge.game.spellability.OptionalCostValue> optionalCostValues) {
        if (listingOptionalCosts != null) {
            List<String> names = optionalCostNames(listingOptionalCosts);
            List<forge.game.spellability.OptionalCostValue> out = new ArrayList<>();
            for (forge.game.spellability.OptionalCostValue v : optionalCostValues) {
                if (names.contains(v.getType().name())) {
                    out.add(v);
                }
            }
            return out;
        }
        if (!session.inAction() || optionalCostValues.isEmpty()) {
            return super.answerChooseOptionalCosts(choosen, optionalCostValues);
        }
        ResolutionChoice r = recordedOptionalCosts != null ? recordedOptionalCosts : choice("chooseOptionalCosts");
        recordedOptionalCosts = null;
        if (r == null) {
            return super.answerChooseOptionalCosts(choosen, optionalCostValues);
        }
        List<forge.game.spellability.OptionalCostValue> out = new ArrayList<>();
        if (r.getValuesCount() > 0 || r.getOptionsCount() == 0) {
            // a Forge AI seat's cast names its optional costs (ForgeGameSession.optionalCosts)
            // the ability found for the recorded cast may already be one with optional costs (Forge lists each
            // combination as an ability): those are not added again
            List<String> names = optionalCostNames(r);
            names.removeAll(optionalCostNames(choosen));
            for (forge.game.spellability.OptionalCostValue v : optionalCostValues) {
                if (names.contains(v.getType().name())) {
                    out.add(v);
                }
            }
            return out;
        }
        r.getOptionsList().forEach(i -> out.add(optionalCostValues.get(i)));
        return out;
    }

    /**
     * The optional costs a recorded cast was made with: as the cast's spell shows them on the stack in the record's next
     * observation (protocol 36 StackItem.optional_costs; an agent seat chooses its kicker while Forge lists the
     * abilities, so its recorded chooseOptionalCosts says nothing either way: a kicked Consult the Star Charts was
     * replayed without its kicker, encoder-11 verification 2026-12-04), else the recorded choice ({@code oc}).
     */
    private ResolutionChoice castCosts(Event e, Event oc) {
        List<String> seen = source.castOptionalCosts(seat, e);
        if (seen == null) {
            return oc == null ? null : named(e, oc.getResolutionChoice());
        }
        ResolutionChoice.Builder b = ResolutionChoice.newBuilder().setEnginePrompt("chooseOptionalCosts");
        for (String n : seen) {
            String forge = switch (n) {
                case "kicker" -> "Kicker1";
                case "kicker_2" -> "Kicker2";
                case "bargain" -> "Bargain";
                case "buyback" -> "Buyback";
                case "entwine" -> "Entwine";
                case "gift" -> "PromiseGift";
                case "retrace" -> "Retrace";
                case "jump_start" -> "Jumpstart";
                case "offering" -> "Offering";
                case "teamwork" -> "Teamwork";
                case "flash" -> "Flash";
                case "generic" -> "Generic";
                default -> null; // multikicker: not an optional cost of the listing
            };
            if (forge != null) {
                b.addValues(magicdosa.protocol.v1.ChoiceValue.newBuilder().setText(forge));
            }
        }
        return b.build();
    }

    /**
     * An agent seat's recorded chooseOptionalCosts names its costs by index into the spell's optional costs
     * (ObservedAiController#chooseOptionalCosts); the cast's comparisons go by name (Forge AI's own action, the listed
     * ability), where an index-only choice read as no optional cost (gen1 round 1 holdout, Azorius mirror
     * hme12-gen0-61-g1 turn 11 and hme12-gen0-52-g1 turn 63: the other seat's kicked Orim's Chant was replayed by
     * Forge AI's unkicked cast when the viewer had no decision with the spell on the stack; IDs then ran one behind,
     * search skipped). The names come from the card's spell whose optional costs the indices fit.
     */
    private ResolutionChoice named(Event e, ResolutionChoice r) {
        if (r.getValuesCount() > 0 || r.getOptionsCount() == 0) {
            return r;
        }
        Card c = card(e.getCastSpell().getCardId());
        if (c == null) {
            return r;
        }
        for (SpellAbility sa : c.getSpells()) {
            List<forge.game.spellability.OptionalCostValue> costs = forge.game.GameActionUtil.getOptionalCostValues(sa);
            if (costs.isEmpty() || r.getOptionsList().stream().anyMatch(i -> i < 0 || i >= costs.size())) {
                continue;
            }
            ResolutionChoice.Builder b = r.toBuilder().clearOptions();
            r.getOptionsList().forEach(i -> b.addValues(
                magicdosa.protocol.v1.ChoiceValue.newBuilder().setText(costs.get(i).getType().name())));
            return b.build();
        }
        return r;
    }

    /** The recorded optional costs of a Forge AI seat's cast, taken with it when Forge AI weighed another combination. */
    private ResolutionChoice recordedOptionalCosts;
    /** Set while the abilities of a recorded cast are listed: the optional costs the listing takes. */
    private ResolutionChoice listingOptionalCosts;

    private static List<String> optionalCostNames(ResolutionChoice r) {
        List<String> out = new ArrayList<>();
        r.getValuesList().forEach(v -> out.add(v.getText()));
        java.util.Collections.sort(out);
        return out;
    }

    private static List<String> optionalCostNames(SpellAbility sa) {
        List<String> out = new ArrayList<>();
        sa.getOptionalCosts().forEach(c -> out.add(c.name()));
        java.util.Collections.sort(out);
        return out;
    }

    @Override
    protected List<SpellAbility> answerChooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        ResolutionChoice r = choice("chooseSaToActivateFromOpeningHand");
        if (r == null && source.noRecordMeansNone()) {
            return new ArrayList<>(); // the real seat revealed nothing from its opening hand (its hand is a sample here)
        }
        if (r == null) {
            return super.answerChooseSaToActivateFromOpeningHand(usableFromOpeningHand);
        }
        List<SpellAbility> out = new ArrayList<>();
        if (r.getChosenCount() > 0) {
            // by the cards the abilities belong to: with a sampled hand (verification 2) the list holds other cards'
            // abilities and the recorded index points at another one
            for (ObjectRef ref : r.getChosenList()) {
                Card host = card(ref.getEntityId());
                for (SpellAbility sa : usableFromOpeningHand) {
                    if (host != null && player.getGame().getCardState(sa.getHostCard()) == host && !out.contains(sa)) {
                        out.add(sa);
                        break;
                    }
                }
            }
            return out;
        }
        r.getOptionsList().forEach(i -> out.add(usableFromOpeningHand.get(i)));
        return out;
    }

    /** While an unless cost the record says was paid is paid here after Forge AI declined it (answerPayCostToPreventEffect). */
    private boolean payingRecordedUnlessCost;

    @Override
    protected boolean answerConfirmPayment(forge.game.cost.CostPart costPart, String string, SpellAbility sa) {
        ResolutionChoice r = choice("confirmPayment");
        if (r == null && payingRecordedUnlessCost) {
            // the record says the unless cost was paid and this controller pays it (below): the agent seat's controller
            // answers Forge's second question for a part it does not treat as mandatory (an UnlessCost never is: Wrath of
            // the Skies' energy) without asking (AgentPlayerController.answerConfirmPayment), so the record has no
            // answer here; Forge AI's confirmPayment is not implemented (it throws)
            return true;
        }
        if (r == null && scripted) {
            // a cost of the recorded action played here: the real game paid it (Forge AI pays without being asked; its
            // own answer here weighs its life, e.g. a fetch land's 1 life at low life, and could cancel the action)
            return true;
        }
        return r == null ? super.answerConfirmPayment(costPart, string, sa) : flag(r, false);
    }

    @Override
    protected boolean answerPayCostToPreventEffect(forge.game.cost.Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        // the cards the payment uses move before the record's choice event: read ahead while the choice is not taken
        Map<ZoneType, List<Long>> moves = choosesCards(cost) ? movesAhead() : null;
        ResolutionChoice r = choice("payCostToPreventEffect");
        if (r != null && !flag(r, false)) {
            return false;
        }
        if (r != null && moves != null && !cost.hasManaCost() && forge.ai.ComputerUtilCost.canPayCost(cost, sa, player, true)) {
            // "unless they discard a card" (Ob Nixilis, the Adversary): paid with the card the record moves, where Forge
            // AI picked its own from the hand, another object and, in verification 2, a sampled one (se12-gen1a-38-g2
            // turn 9: the real seat discarded Pia, Aether Ascetic, the shadow another card)
            return new forge.game.cost.CostPayment(cost, sa).payComputerCosts(new RecordedCost(player, sa, true, true, moves));
        }
        // the payment itself is Forge AI's, as in the real game
        boolean paid = super.answerPayCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        if (!paid && r != null && flag(r, false) && payLifeOnly(cost, sa)) {
            // the record says it paid; Forge AI declined here (its decision weighs what it holds, which is a sample in
            // verification 2): a cost of life alone (a shock land's 2 life) is paid as recorded
            return true;
        }
        if (!paid && r != null && flag(r, false)) {
            // 12-03 audit (payUnlessCost): an agent seat chooses to pay costs Forge AI declines (Wrath of the Skies'
            // energy, a behold): paid as the agent seat pays it, its questions answered from the record
            payingRecordedUnlessCost = true;
            try {
                return forge.game.player.PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, null);
            } finally {
                payingRecordedUnlessCost = false;
            }
        }
        return paid;
    }

    /** The cards the record moves next out of each zone a cost takes cards from ({@link ReplaySource#movesAhead}). */
    private Map<ZoneType, List<Long>> movesAhead() {
        Map<ZoneType, List<Long>> out = new java.util.EnumMap<>(ZoneType.class);
        out.put(ZoneType.Hand, source.movesAhead(seat, magicdosa.protocol.v1.Zone.ZONE_HAND));
        out.put(ZoneType.Battlefield, source.movesAhead(seat, magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD));
        out.put(ZoneType.Graveyard, source.movesAhead(seat, magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD));
        out.put(ZoneType.Library, source.movesAhead(seat, magicdosa.protocol.v1.Zone.ZONE_LIBRARY));
        return out;
    }

    /** Pays {@code cost} when it is only life; false (nothing paid) otherwise. */
    private boolean payLifeOnly(forge.game.cost.Cost cost, SpellAbility sa) {
        int life = 0;
        for (forge.game.cost.CostPart part : cost.getCostParts()) {
            if (!(part instanceof forge.game.cost.CostPayLife pl)) {
                return false;
            }
            life += pl.getAbilityAmount(sa);
        }
        if (life <= 0 || !player.canPayLife(life, false, sa)) {
            return false;
        }
        return player.payLife(life, sa, false);
    }

    @Override
    protected Map<Card, Integer> answerAssignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
                                                          int damageDealt, GameEntity defender, boolean overrideOrder) {
        // Forge asks once per creature that deals combat damage, in its combat's order, which the shadow game need not
        // share (two blockers): the recorded answer is the one whose recipients this creature can damage
        java.util.Set<Long> mayHit = new java.util.HashSet<>();
        for (Card b : blockers) {
            mayHit.add(session.ids().idOf(b));
        }
        ResolutionChoice r = null;
        if (answering <= 1) {
            Event e = source.takeChoice(seat, "assignCombatDamage", rc -> rc.getChosenList().stream()
                .allMatch(o -> o.hasPlayerSeat() || defender instanceof Card d && session.ids().idOf(d) == o.getEntityId()
                    || mayHit.contains(o.getEntityId())));
            if (e == null) {
                e = source.takeChoice(seat, "assignCombatDamage");
            }
            if (e != null) {
                r = e.getResolutionChoice();
            } else {
                source.mismatch(seat, "assignCombatDamage asked; next recorded: " + describe(source.peek(seat)));
            }
        }
        if (r == null) {
            return super.answerAssignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        Map<Card, Integer> out = new java.util.LinkedHashMap<>();
        for (int i = 0; i < r.getChosenCount(); i++) {
            GameEntity e = entity(r.getChosen(i));
            int amount = i < r.getValuesCount() ? (int) r.getValues(i).getNumber() : 0;
            out.put(e instanceof Card c ? c : null, amount);
        }
        return out;
    }

    /**
     * gen0 acceptance c4 (2026-12-03): copies stacked by an agent seat (replicate: Consign to Memory's) are stacked here
     * the way that seat did it, so each copy takes its recorded new targets. Forge AI's own stacking
     * (PlayerControllerAi.orderAndPlaySimultaneousSa) retargets a copy inside chooseNewTargetsForCopy without asking, so
     * the replay ignored the record and Forge AI picked another trigger as the copy's target (real 622, shadow 623). A
     * Forge AI seat (no such choice recorded, a trigger order recorded) keeps Forge AI's stacking.
     */
    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (stackedAsAgent(activePlayerSAs)) {
            // 12-03 audit A-C: as AgentPlayerController.orderAndPlaySimultaneousSa does it: identical copies take no
            // order (none recorded), go on the stack last to first, and each copy's new targets are chosen as it goes
            // on (a later copy may target an earlier one; each takes its own recorded choice in turn)
            List<SpellAbility> entries = List.copyOf(activePlayerSAs);
            session.beginStacking(entries);
            try {
                for (int i = entries.size() - 1; i >= 0; i--) {
                    SpellAbility next = entries.get(i);
                    if (next.isSpell()) {
                        if (!next.getHostCard().isInZone(ZoneType.Stack)) {
                            next.setHostCard(player.getGame().getAction().moveToStack(next.getHostCard(), next));
                        } else {
                            player.getGame().getStackZone().add(next.getHostCard());
                        }
                    }
                    if (next.isMayChooseNewTargets()) {
                        next.setupNewTargets(player); // chooseNewTargetsFor: the recorded targets
                    }
                    player.getGame().getStack().add(next);
                }
            } finally {
                session.endStacking(entries);
            }
            return;
        }
        if (keepsRecordedTriggers(activePlayerSAs)) {
            return;
        }
        super.orderAndPlaySimultaneousSa(activePlayerSAs);
    }

    /**
     * Random-sideboard coverage 12-14 (Azorius' evoked Solitude on turn 1, no creature in play): a triggered ability that
     * may have no target ("exile up to one other target creature") is dropped by Forge AI when it finds no target it
     * wants, mandatory or not (AiController.doTrigger false, so PlayerControllerAi.orderAndPlaySimultaneousSa never
     * stacks it), where the agent seat stacked it with no target. The shadow lost a stack item, the record's passes for
     * it were taken for later priorities, and the other seat's next land play fell into combat. Such a trigger the record
     * shows stacked is stacked here with no target when Forge AI declines it (the recorded targets, if any, are then
     * taken as for every replayed trigger), the rest as Forge AI does, in the recorded order. Lists with copies, modes,
     * another targeting player or Valakut keep Forge AI's own handling. Returns whether the entries were stacked here.
     */
    private boolean keepsRecordedTriggers(List<SpellAbility> entries) {
        List<SpellAbility> keep = new ArrayList<>();
        for (SpellAbility sa : entries) {
            if (sa.isCopied() || !sa.isTrigger() || sa.getApi() == forge.game.ability.ApiType.Charm
                    || sa.hasParam("TargetingPlayer") || "Valakut, the Molten Pinnacle".equals(sa.getHostCard().getName())) {
                return false;
            }
            if (mayHaveNoTarget(sa) && session.stackedInRecord(seat, sa)) {
                keep.add(sa);
            }
        }
        if (keep.isEmpty()) {
            return false;
        }
        List<SpellAbility> stacking = List.copyOf(entries);
        session.beginStacking(stacking);
        try {
            for (SpellAbility sa : orderSimultaneousSa(new ArrayList<>(entries))) {
                boolean play = getAi().doTrigger(sa, true);
                if (!play && keep.contains(sa)) {
                    for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                        if (s.usesTargeting()) {
                            s.resetTargets();
                        }
                    }
                    play = true;
                    session.stats().note("replayed seat's trigger: stacked with no target, as recorded");
                }
                if (play) {
                    forge.ai.ComputerUtil.playStack(sa, player, player.getGame());
                }
            }
        } finally {
            session.endStacking(stacking);
        }
        return true;
    }

    /** A triggered ability with a target whose every targeting part allows none ("up to one"). */
    private static boolean mayHaveNoTarget(SpellAbility sa) {
        boolean targeting = false;
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                targeting = true;
                if (s.getMinTargets() > 0) {
                    return false;
                }
            }
        }
        return targeting;
    }

    /**
     * Whether the seat stacked these entries as an agent seat: copies (an agent seat's copy that may choose new targets
     * records chooseNewTargetsFor; identical copies record no trigger order, which a Forge AI seat always records for two
     * or more entries).
     */
    private boolean stackedAsAgent(List<SpellAbility> entries) {
        if (entries.isEmpty() || entries.stream().anyMatch(sa -> !sa.isCopied())) {
            return false;
        }
        if (entries.size() == 1) {
            return source.hasChoice(seat, "chooseNewTargetsFor");
        }
        Event next = source.peek(seat);
        return TriggerOrder.sameCopies(session, entries)
            && (next == null || next.getBodyCase() != Event.BodyCase.TRIGGER_ORDER);
    }

    @Override
    protected forge.game.spellability.TargetChoices answerChooseNewTargetsFor(SpellAbility ability, java.util.function.Predicate<GameObject> filter,
                                                                              boolean optional) {
        ResolutionChoice r = choice("chooseNewTargetsFor");
        SpellAbility s = ability instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : ability;
        if (r == null || !s.usesTargeting()) {
            return super.answerChooseNewTargetsFor(ability, filter, optional);
        }
        // the record holds the targets the ability had afterwards (protocol 11): the same ones means they were kept
        List<GameObject> chosen = new ArrayList<>();
        for (ObjectRef o : r.getChosenList()) {
            GameObject t = targetOf(o);
            if (t == null) {
                source.mismatch(seat, "chooseNewTargetsFor: recorded target " + o + " not found");
                return null;
            }
            chosen.add(t);
        }
        if (chosen.equals(new ArrayList<>(s.getTargets()))) {
            return null;
        }
        s.resetTargets();
        for (GameObject t : chosen) {
            s.getTargets().add(t);
        }
        return s.getTargets();
    }

    // Library arrangements keep their hidden part out of the stream: where the source knows the real library
    // (verification 1) the arrangement is taken from it, else Forge AI arranges (a belief sample in 2).

    /** Positions of the cards in the real library right after the recorded choice; null when unknown. */
    private java.util.Map<Card, Integer> realPositions(Event choice) {
        if (choice == null) {
            return null;
        }
        List<Long> lib = source.libraryAfter(seat, choice.getSeq());
        if (lib.isEmpty()) {
            return null;
        }
        java.util.Map<Card, Integer> out = new java.util.HashMap<>();
        for (int i = 0; i < lib.size(); i++) {
            Card c = card(lib.get(i));
            if (c != null) {
                out.putIfAbsent(c, i);
            }
        }
        return out;
    }

    /** Puts the library cards named by {@code ids} (in that order) right under {@code top}, which stays on top. */
    private void placeUnder(CardCollection top, List<Long> ids) {
        forge.game.zone.PlayerZone lib = player.getZone(ZoneType.Library);
        List<Card> rest = new ArrayList<>();
        lib.getCards().forEach(rest::add);
        rest.removeAll(top);
        List<Card> next = new ArrayList<>();
        for (long id : ids) {
            Card c = id < 0 ? null : card(id);
            if (c == null || !rest.contains(c)) {
                break; // a slot whose card is hidden, or one not in this library: the order past it is not known
            }
            next.add(c);
            rest.remove(c);
        }
        if (next.isEmpty()) {
            return;
        }
        List<Card> order = new ArrayList<>();
        lib.getCards().forEach(c -> {
            if (top.contains(c)) {
                order.add(c);
            }
        });
        order.addAll(next);
        order.addAll(rest);
        lib.setCards(order);
    }

    private static CardCollection byPosition(Iterable<Card> cards, java.util.Map<Card, Integer> pos) {
        List<Card> out = new ArrayList<>();
        cards.forEach(out::add);
        out.sort(java.util.Comparator.comparingInt(c -> pos.getOrDefault(c, Integer.MAX_VALUE)));
        return new CardCollection(out);
    }

    @Override
    protected org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> answerArrangeForScry(CardCollection topN) {
        Event e = answering > 1 ? null : source.takeChoice(seat, "arrangeForScry");
        if (e == null || e.getResolutionChoice().getValuesCount() < 1) {
            return super.answerArrangeForScry(topN);
        }
        java.util.Map<Card, Integer> pos = realPositions(e);
        // how many stay on top is public (the recorded choice), which ones is hidden
        int onTop = Math.min((int) e.getResolutionChoice().getValues(0).getNumber(), topN.size());
        CardCollection ordered = pos == null ? new CardCollection(topN) : byPosition(topN, pos);
        if (source.noRecordMeansNone()) {
            // verification 2: the cards the record takes from this library after the scry (a draw right after it, with
            // no decision of the viewer in between to put them on top) go just under the scried cards
            List<Long> after = source.libraryAfter(seat, e.getSeq());
            placeUnder(topN, after.size() > topN.size() ? after.subList(topN.size(), after.size()) : List.of());
        }
        CardCollection top = new CardCollection(ordered.subList(0, onTop));
        CardCollection bottom = new CardCollection(ordered.subList(onTop, ordered.size()));
        return org.apache.commons.lang3.tuple.ImmutablePair.of(top, bottom);
    }

    @Override
    protected org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> answerArrangeForSurveil(CardCollection topN) {
        Event e = answering > 1 ? null : source.takeChoice(seat, "arrangeForSurveil");
        if (e == null) {
            return super.answerArrangeForSurveil(topN);
        }
        java.util.Map<Card, Integer> pos = realPositions(e);
        CardCollection graveyard = new CardCollection(cards(e.getResolutionChoice()));
        List<Card> rest = new ArrayList<>();
        topN.forEach(rest::add);
        rest.removeAll(graveyard);
        CardCollection top = pos == null ? new CardCollection(rest) : byPosition(rest, pos);
        return org.apache.commons.lang3.tuple.ImmutablePair.of(top, graveyard);
    }

    @Override
    protected CardCollectionView answerOrderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility sa) {
        Event e = answering > 1 ? null : source.takeChoice(seat, "orderMoveToZoneList");
        if (e != null && destinationZone != ZoneType.Library && e.getResolutionChoice().getChosenCount() == cards.size()) {
            return new CardCollection(cards(e.getResolutionChoice()));
        }
        if (e != null && destinationZone == ZoneType.Library) {
            java.util.Map<Card, Integer> pos = realPositions(e);
            if (pos != null) {
                // the order Forge then puts them in is checked against the real library at the next decision
                return byPosition(cards, pos);
            }
        }
        return super.answerOrderMoveToZoneList(cards, destinationZone, sa);
    }
}
