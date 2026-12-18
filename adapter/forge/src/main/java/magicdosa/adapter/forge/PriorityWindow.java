package magicdosa.adapter.forge;

import forge.LobbyPlayer;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilMana;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CounterType;
import forge.game.combat.AttackRequirement;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.cost.Cost;
import forge.game.cost.CostDecisionMakerBase;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPartWithList;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.player.DelayedReveal;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.trigger.WrappedAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;
import forge.game.ability.AbilityUtils;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.GameType;
import forge.item.PaperCard;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;
import magicdosa.protocol.v1.ActivateAbilityCandidate;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CastSpellCandidate;
import magicdosa.protocol.v1.DamageAssignment;
import magicdosa.protocol.v1.DamageShare;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.FallbackReason;
import magicdosa.protocol.v1.ManaSourceCandidate;
import magicdosa.protocol.v1.ManaUnit;
import magicdosa.protocol.v1.OptionCandidate;
import magicdosa.protocol.v1.PairLimit;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.PlayLandCandidate;
import magicdosa.protocol.v1.Rejection;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.SideboardSwap;
import magicdosa.protocol.v1.TriggerOrderChoice;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * One priority stop (collaborator of {@link AgentPlayerController}): the legal actions offered, the runaway-repeat
 * cap of a priority window, the refusals of the action being played, and Forge AI's own choice mapped onto the
 * candidates (the mana ability it would make first for the action it intends).
 */
final class PriorityWindow {
    private final AgentPlayerController owner;

    PriorityWindow(AgentPlayerController owner) {
        this.owner = owner;
    }

    /** The priority decision whose action is being played; recorded once Forge played or refused it. */
    ForgeGameSession.Asked pendingPriority;
    int pendingChosen;
    final List<Rejection> priorityRejections = new ArrayList<>();
    void clearPriorityRefusals() {
        priorityRejections.clear();
    }
    /** After the refusals of a priority decision are used up: pass once. */
    boolean forcePass;
    private int priorityAsks;
    private String repeatWindow = "";
    private final Map<String, Integer> repeats = new java.util.HashMap<>();

    /** Counts {@code action} in the current window; true when it went over the cap. */
    boolean overRepeatCap(String action) {
        Game g = owner.getPlayer().getGame();
        String window = g.getPhaseHandler().getTurn() + "/" + g.getPhaseHandler().getPhase();
        if (!window.equals(repeatWindow)) {
            repeatWindow = window;
            repeats.clear();
        }
        return repeats.merge(action, 1, Integer::sum) > owner.REPEAT_CAP;
    }

    // ---- priority (design: ?ㅺ퀎 寃??2, Q14) ----

    /**
     * Legal priority actions now: land plays, spells and abilities whose costs the pool, the mana sources the payment
     * may activate and the non-mana costs can pay (mana payment A′, 2026-12-01: {@link ManaSources}), and the mana
     * abilities that are not mana-only. (Potential casts are built with the observation since protocol 30, planning
     * decision 7.)
     */
    List<SpellAbility> legalActions() {
        if (!PhaseTimes.ON) {
            return legalActions0();
        }
        long tp = System.nanoTime();
        try {
            return legalActions0();
        } finally {
            PhaseTimes.add(0, System.nanoTime() - tp);
        }
    }

    private List<SpellAbility> legalActions0() {
        Game game = owner.getPlayer().getGame();
        CardCollection cards = ComputerUtilAbility.getAvailableCards(game, owner.getPlayer());
        List<SpellAbility> out = new ArrayList<>();
        List<SpellAbility> considered = new ArrayList<>();
        manaOnlySkipped = false;
        if (CHECK_SKIP) {
            // the full path first (its side effects are the unskipped game's), then the skipping path on the same state
            playable(cards, out, considered);
            List<SpellAbility> skipOut = new ArrayList<>();
            List<SpellAbility> skipConsidered = new ArrayList<>();
            playable(withoutForeignPermanents(cards), skipOut, skipConsidered);
            // by candidate and cost: an alternative-cost ability is a new object at each call (GameActionUtil)
            boolean same = checkKeys(out).equals(checkKeys(skipOut)) && checkKeys(considered).equals(checkKeys(skipConsidered));
            SKIP_CHECKS.increment();
            if (!same) {
                SKIP_MISMATCHES.increment();
                System.out.println("legalActions skip check: different: full " + out + " / skipped " + skipOut);
            }
        } else if (CHECK_MANA_SKIP) {
            // the full path first (its side effects are the unskipped game's), then the skipping path on the same state;
            // compared after the mana-only filter below, the only list the skip promises to leave unchanged
            CardCollection base = SKIP_FOREIGN ? withoutForeignPermanents(cards) : cards;
            MANA_SKIP_CHECKS.increment();
            if (!manaSkipAgrees(base, out, considered)) {
                MANA_SKIP_MISMATCHES.increment();
            }
        } else {
            CardCollection base = SKIP_FOREIGN ? withoutForeignPermanents(cards) : cards;
            CardCollection played = SKIP_MANA_ONLY ? withoutManaOnlyPermanents(base) : base;
            playable(played, out, considered);
            manaOnlySkipped = played.size() < base.size();
        }
        out = withoutRepeats(out);
        // mana payment A′ (2026-12-01 directive; decision 11-30 "마나 능력을 우선권 후보에서 빼고 지불로 옮김"): mana that does
        // nothing else is made while paying (601.2g), never as a priority action. Mana abilities that change something
        // else (Fiery Islet's life) or cost mana (a filter: Mystic Gate) stay priority actions.
        int before = out.size();
        out.removeIf(sa -> owner.manaOnly(sa) || ManaSources.filterOnly(sa)); // filters too (planning decision 3, 12-01)
        // statistics only: a skipped mana-only permanent counts as filtered (its abilities may have been unplayable)
        if (out.size() < before || manaOnlySkipped) {
            owner.session.stats().manaOnlyFiltered(out.isEmpty());
        }
        if (!out.isEmpty() && out.stream().allMatch(SpellAbility::isManaAbility) && exceptionStopSkipped(out)) {
            owner.session.stats().note("priority: stop with only exception mana abilities skipped (decision 6)");
            out = new ArrayList<>();
        }
        priorityAsks++;
        owner.session.priorityCheck().check(owner.getPlayer(), priorityAsks, out, considered, owner.session.stats());
        return out;
    }

    /**
     * Search cost 12-06, lever (g): the cards of {@code cards} whose abilities the seat may be able to play. Left out:
     * permanents another player controls whose every ability (in its current state) is activated only by its
     * controller (Forge's default activator "You"), when the card is face up and no room. Such a card gives the seat
     * nothing: none of its abilities passes the activator check of {@code canPlay} (SpellAbilityRestriction), and a
     * spell cannot be cast from the battlefield. Forge's {@code getSpellAbilities} checked every ability of every such
     * permanent ({@code canPlay}, alternative costs) at each priority request of each search copy: about 12% of the
     * search thread. Off: {@code -Dmagicdosa.legalActions.skipForeign=false}; {@code -Dmagicdosa.check.legalActionsSkip=true}
     * computes both and counts differences ({@link #skipCheckLine}).
     */
    private CardCollection withoutForeignPermanents(CardCollection cards) {
        Player me = owner.getPlayer();
        CardCollection out = new CardCollection();
        for (Card c : cards) {
            if (!foreignOnly(c, me)) {
                out.add(c);
            }
        }
        return out;
    }

    private static boolean foreignOnly(Card c, Player me) {
        if (!c.isInZone(forge.game.zone.ZoneType.Battlefield) || c.getController() == null || c.getController() == me
                || c.isFaceDown() || c.isRoom()) {
            return false;
        }
        for (SpellAbility sa : c.getSpellAbilities()) {
            if (!"You".equals(sa.getRestrictions().getActivator())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Search cost 12-13 (lever (g) of 12-05, coordinator "ㄱㄱ"): permanents whose every ability is a mana-only or
     * filter-only mana ability (lands, mostly) are left out of Forge's ability enumeration. Everything they could add is
     * removed by the mana-only filter of {@link #legalActions} (mana payment A′), so the list of legal actions is the
     * same; only Forge's work on them (canPlay, alternative costs, the payment check) is skipped. Applied only when the
     * enumeration could not create anything for them: no static ability of the AlternativeCost mode anywhere in the
     * zones Forge looks in ({@code StaticAbilityAlternativeCost}) and no Piracy on the seat
     * ({@code GameActionUtil.getAlternativeCosts}), so no ability copy (and no per-game ability ID) is skipped. Off:
     * {@code -Dmagicdosa.legalActions.skipManaOnly=false}; {@code -Dmagicdosa.check.manaOnlySkip=true} computes both and
     * counts differences ({@link #skipCheckLine}).
     */
    CardCollection withoutManaOnlyPermanents(CardCollection cards) {
        Player me = owner.getPlayer();
        if (me.hasKeyword("Piracy") || alternativeCostStatics(me.getGame())) {
            return cards;
        }
        CardCollection out = new CardCollection();
        Boolean stackStatics = null;
        for (Card c : cards) {
            if (manaOnlyPermanent(c, me)) {
                if (stackStatics == null) {
                    // GameActionUtil.getAlternativeCosts copies the card (LKI) to look for such statics: never skipped
                    stackStatics = me.getGame().getAction().hasStaticAbilityAffectingZone(ZoneType.Stack,
                        forge.game.staticability.StaticAbilityLayer.ABILITIES);
                }
                if (!stackStatics) {
                    continue;
                }
            }
            out.add(c);
        }
        return out.size() == cards.size() ? cards : out;
    }

    /** Whether any static ability of the AlternativeCost mode exists where StaticAbilityAlternativeCost looks. */
    private static boolean alternativeCostStatics(Game game) {
        for (Card c : game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (StaticAbility st : c.getStaticAbilities()) {
                if (st.checkMode(forge.game.staticability.StaticAbilityMode.AlternativeCost)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A face-up, non-modal permanent that is not a room and that no effect lets the seat play, whose abilities
     * ({@code Card.getSpellAbilities}, what {@code getAllPossibleAbilities} enumerates for it) are all mana-only or
     * filter-only mana abilities, or its land-play ability: a land on the battlefield can never be played
     * ({@code LandAbility.canPlay}), and with no play option ({@code mayPlay}) and no other state to play it as
     * ({@code LandAbility.getAlternateHost}) Forge makes no alternative of it.
     */
    private boolean manaOnlyPermanent(Card c, Player me) {
        if (!c.isInZone(ZoneType.Battlefield) || c.isFaceDown() || c.isRoom() || c.isModal()
                || c.hasState(forge.card.CardStateName.Backside) || c.hasState(forge.card.CardStateName.Secondary)
                || !c.mayPlay(me).isEmpty()) {
            return false;
        }
        for (SpellAbility sa : c.getSpellAbilities()) {
            if (sa.isLandAbility()) {
                if (sa.getCardState() != null && c.getCurrentStateName() != sa.getCardStateName()) {
                    return false;
                }
                continue;
            }
            if (!sa.isManaAbility() || !(owner.manaOnly(sa) || ManaSources.filterOnly(sa))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The mana-only skip check: the full enumeration of {@code base} into {@code out} and {@code considered} (first, so
     * its side effects are the unskipped game's), then the skipping one on the same state; whether the two agree after
     * the mana-only filter (the only list the skip promises to leave unchanged), by candidate and cost.
     */
    boolean manaSkipAgrees(CardCollection base, List<SpellAbility> out, List<SpellAbility> considered) {
        playable(base, out, considered);
        List<SpellAbility> skipOut = new ArrayList<>();
        playable(withoutManaOnlyPermanents(base), skipOut, new ArrayList<>());
        boolean same = checkKeys(withoutManaOnly(withoutRepeats(out))).equals(checkKeys(withoutManaOnly(withoutRepeats(skipOut))));
        if (!same) {
            System.out.println("legalActions mana skip check: different: full " + out + " / skipped " + skipOut);
        }
        return same;
    }

    private static List<SpellAbility> withoutManaOnly(List<SpellAbility> actions) {
        List<SpellAbility> out = new ArrayList<>(actions);
        out.removeIf(sa -> AgentPlayerController.manaOnly(sa) || ManaSources.filterOnly(sa));
        return out;
    }

    /** Statistics: this stop left out a mana-only permanent. */
    private boolean manaOnlySkipped;

    static final boolean SKIP_MANA_ONLY = Boolean.parseBoolean(System.getProperty("magicdosa.legalActions.skipManaOnly", "true"));
    static final boolean CHECK_MANA_SKIP = Boolean.getBoolean("magicdosa.check.manaOnlySkip");
    private static final java.util.concurrent.atomic.LongAdder MANA_SKIP_CHECKS = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder MANA_SKIP_MISMATCHES = new java.util.concurrent.atomic.LongAdder();

    static final boolean SKIP_FOREIGN = Boolean.parseBoolean(System.getProperty("magicdosa.legalActions.skipForeign", "true"));
    static final boolean CHECK_SKIP = Boolean.getBoolean("magicdosa.check.legalActionsSkip");
    private static final java.util.concurrent.atomic.LongAdder SKIP_CHECKS = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SKIP_MISMATCHES = new java.util.concurrent.atomic.LongAdder();

    private List<String> checkKeys(List<SpellAbility> actions) {
        List<String> out = new ArrayList<>();
        for (SpellAbility sa : actions) {
            out.add(candidate(sa) + " | " + sa.getPayCosts() + " | " + sa.getHostCard().getId());
        }
        return out;
    }

    /** "legalActions skip check: N requests, M different" (empty unless the check is on). */
    public static String skipCheckLine() {
        String foreign = !CHECK_SKIP ? "" : "legalActions skip check: " + SKIP_CHECKS.sum() + " requests, " + SKIP_MISMATCHES.sum() + " different";
        String mana = !CHECK_MANA_SKIP ? "" : "legalActions mana-only skip check: " + MANA_SKIP_CHECKS.sum() + " requests, "
            + MANA_SKIP_MISMATCHES.sum() + " different";
        String both = foreign.isEmpty() ? mana : mana.isEmpty() ? foreign : foreign + "; " + mana;
        String uses = ManaSources.cacheCheckLine();
        return both.isEmpty() ? uses : uses.isEmpty() ? both : both + "; " + uses;
    }

    /** The playable actions of {@code cards} into {@code out}, and every action that could be played but for its cost. */
    void playable(CardCollection cards, List<SpellAbility> out, List<SpellAbility> considered) {
        List<SpellAbility> all = ComputerUtilAbility.getSpellAbilities(cards, owner.getPlayer());
        owner.checkingCosts = true;
        try (ManaSources.Scope cache = ManaSources.scope(owner.getPlayer())) {
            for (SpellAbility sa : ComputerUtilAbility.getOriginalAndAltCostAbilities(all, owner.getPlayer())) {
                sa.setActivatingPlayer(owner.getPlayer());
                if (!sa.checkRestrictions(sa.getHostCard(), owner.getPlayer())) {
                    continue;
                }
                if (sa.isLandAbility()) {
                    if (sa.canPlay()) {
                        out.add(sa);
                    }
                    continue;
                }
                if (!sa.canPlay() || (!sa.isManaAbility() && !(sa.isLegalAfterStack() && ComputerUtilAbility.isFullyTargetable(sa)))) {
                    continue;
                }
                considered.add(sa);
                if (ManaPayments.payableNow(owner.getPlayer(), sa)) {
                    out.add(sa);
                }
            }
        } finally {
            owner.checkingCosts = false;
        }
    }

    /**
     * Planning decision 6 (12-01): a stop whose only actions are exception mana abilities (besides pass) is skipped when
     * the stack is empty and nothing public reacts to their side effects ({@link SideEffectReactions}).
     */
    private boolean exceptionStopSkipped(List<SpellAbility> manaAbilities) {
        if (!owner.getPlayer().getGame().getStack().isEmpty()) {
            return false;
        }
        Set<SideEffectReactions.Effect> effects = java.util.EnumSet.noneOf(SideEffectReactions.Effect.class);
        manaAbilities.forEach(ma -> effects.addAll(SideEffectReactions.effects(ma)));
        return SideEffectReactions.reactors(owner.getPlayer(), effects).isEmpty();
    }

    /**
     * The actions without repeats of one the seat cannot tell apart: Forge offers a card cast under a permission to play
     * it from exile twice (Quantum Riddler after warp, Brazen Borrower on an adventure, a card Expressive Iteration
     * exiled), with the same candidate and the same cost (audit 2026-11-29, S1; both copies paid the same in every
     * logged case). The first is kept. Two actions with the same candidate but different costs are both kept and
     * counted: the candidate list then cannot show the difference (an adapter defect to fix).
     */
    private List<SpellAbility> withoutRepeats(List<SpellAbility> actions) {
        List<SpellAbility> out = new ArrayList<>();
        Map<Candidate, List<SpellAbility>> byCandidate = new java.util.HashMap<>();
        for (SpellAbility sa : actions) {
            List<SpellAbility> same = byCandidate.computeIfAbsent(candidate(sa), k -> new ArrayList<>());
            boolean repeat = false;
            for (SpellAbility other : same) {
                if (String.valueOf(other.getPayCosts()).equals(String.valueOf(sa.getPayCosts()))) {
                    repeat = true;
                }
            }
            if (repeat) {
                owner.session.stats().note("chooseSpellAbilityToPlay: repeated action left out: " + sa.getHostCard().getName());
                continue;
            }
            if (!same.isEmpty()) {
                owner.session.stats().note("chooseSpellAbilityToPlay: two actions under one candidate, different costs: "
                    + sa.getHostCard().getName() + " (" + same.get(0).getPayCosts() + " / " + sa.getPayCosts() + ")");
            }
            same.add(sa);
            out.add(sa);
        }
        return out;
    }

    Candidate candidate(SpellAbility sa) {
        return owner.candidateOf(owner.session, sa);
    }

    private String poolText() {
        StringBuilder b = new StringBuilder();
        for (forge.game.mana.Mana m : owner.getPlayer().getManaPool()) {
            b.append(ObservationBuilder.colorLetter(m.getColor()));
        }
        return b.toString();
    }

    /**
     * Forge AI's priority action as a candidate index: pass (0), the action itself when it is offered, or, when Forge AI
     * would cast or activate something the pool cannot pay for yet, the first offered mana ability of Forge AI's own
     * payment plan for it (this protocol activates mana as priority actions; Forge AI taps while it pays). Null when
     * neither is offered.
     */
    List<Integer> forgeAiPriority(List<SpellAbility> actions, List<Candidate> candidates) {
        if (owner.castPlan.intentStillOn()) {
            SpellAbility intent = owner.castPlan.forgeAiIntent;
            List<Integer> r = priorityFor(intent, actions, candidates);
            if (r != null) {
                return r;
            }
            // the remembered action cannot go on (no source left that helps): Forge AI decides again
            owner.session.stats().note("chooseSpellAbilityToPlay(shadow Forge AI): remembered action dropped: "
                + intent.getHostCard().getName() + " (pool " + poolText() + ")");
        }
        owner.castPlan.forgeAiIntent = null;
        List<SpellAbility> ai = owner.forgeAiAction();
        if (ai == null || ai.isEmpty()) {
            return List.of(0);
        }
        owner.castPlan.rememberPlan(ai.get(0));
        List<Integer> r = priorityFor(ai.get(0), actions, candidates);
        if (r == null) {
            // Forge AI's action cannot be played from what is offered (its castability check counts what this seat
            // cannot use now: a source it would fetch first, restricted mana, an alternative cost): in Forge its
            // attempt fails and the seat goes on; here it passes (an intended delegation, counted)
            owner.session.stats().note("chooseSpellAbilityToPlay(shadow Forge AI): unplayable action, passes: "
                + ai.get(0).getHostCard().getName());
            owner.session.substituted("unplayable action: " + ai.get(0).getHostCard().getName());
            return List.of(0);
        }
        return r;
    }

    /** Forge AI's action {@code want} as a candidate index (the action, or mana for it), or null. */
    private List<Integer> priorityFor(SpellAbility want, List<SpellAbility> actions, List<Candidate> candidates) {
        owner.session.delegationDetail("Forge AI wants " + want + " [" + want.getApi() + ", cost " + want.getPayCosts() + "]");
        for (int i = 0; i < actions.size(); i++) {
            if (actions.get(i) == want) {
                owner.castPlan.forgeAiIntent = null;
                return List.of(i + 1);
            }
        }
        Candidate c = candidate(want);
        int same = candidates.indexOf(c);
        if (same > 0) {
            owner.castPlan.forgeAiIntent = null;
            return List.of(same);
        }
        // what the action still needs: its cost (X as Forge AI planned it, cost changes applied) less the pool mana it
        // can use (a priority mana activation adds to the pool; the spell is offered once the pool pays)
        // a spell's mana cost is not among its pay costs' parts until it is cast: Forge AI's own cost computation
        // (the mana cost for this ability, X as its play logic set it, cost changes)
        ManaCostBeingPaid cost;
        try {
            cost = ComputerUtilMana.calculateManaCost(want.getPayCosts(), want, owner.getPlayer(), true, 0, false);
        } catch (RuntimeException e) {
            cost = new ManaCostBeingPaid(ManaCost.ZERO);
        }
        for (forge.game.mana.Mana m : com.google.common.collect.Lists.newArrayList(owner.getPlayer().getManaPool())) {
            if (!cost.isPaid() && m.meetsManaRestrictions(want) && cost.isNeeded(m, owner.getPlayer().getManaPool())) {
                cost.payMana(m, owner.getPlayer().getManaPool()); // the cost only (the pool keeps its mana)
            }
        }
        if (cost.isPaid()) {
            owner.castPlan.forgeAiIntent = null;
            return null; // the pool pays it and the action is not offered: nothing to map it to
        }
        // Forge AI's own sources for the rest first, each with an ability that makes a color the rest needs
        // (Forge pays the cost object it plans with: it gets a copy)
        CardCollection sources = ComputerUtilMana.getManaSourcesToPayCost(new ManaCostBeingPaid(cost), want, owner.getPlayer(), false);
        if (sources != null) {
            for (Card src : sources) {
                int i = bestManaAbility(owner.session.ids().idOf(src), want, cost, actions, candidates);
                if (i > 0) {
                    // Forge AI pays for the action it chose, as it does when it taps while paying: the next priority
                    // asks go on paying for it (asking again with mana floating could choose something else)
                    owner.castPlan.rememberIntent(want);
                    return List.of(i);
                }
            }
        }
        // a planned source makes the color only with a mana ability that costs mana itself (a filter land: Mystic
        // Gate's {W/U}, {T}: add two): the input for it first, from another offered source
        if (sources != null) {
            for (Card src : sources) {
                for (SpellAbility filter : src.getManaAbilities()) {
                    if (!makesNeeded(filter, cost) || filter.getPayCosts() == null || filter.getPayCosts().getTotalMana() == null
                            || filter.getPayCosts().getTotalMana().isNoCost() || filter.getPayCosts().getTotalMana().getCMC() == 0) {
                        continue;
                    }
                    ManaCostBeingPaid input = new ManaCostBeingPaid(filter.getPayCosts().getTotalMana());
                    for (int i = 1; i < candidates.size(); i++) {
                        Candidate k = candidates.get(i);
                        if (k.hasActivateAbility() && k.getActivateAbility().getManaAbility() && i - 1 < actions.size()
                                && actions.get(i - 1).getHostCard() != src && makesNeeded(actions.get(i - 1), input)
                                && !tapsOwnSource(want, actions.get(i - 1))) {
                            owner.castPlan.rememberIntent(want);
                            return List.of(i);
                        }
                    }
                }
            }
        }
        // no planned source is offered (Forge AI's plan can come back empty for a part-paid cost): the sources in Forge
        // AI's own order of use (lands without drawbacks first; creatures, sacrifices and costs last)
        for (Card src : ComputerUtilMana.getAvailableManaSources(owner.getPlayer(), false)) {
            int i = bestManaAbility(owner.session.ids().idOf(src), want, cost, actions, candidates);
            if (i > 0) {
                owner.castPlan.rememberIntent(want);
                return List.of(i);
            }
        }
        // no offered source of Forge AI's plan makes what is still needed (it counts pool mana the action cannot use,
        // restricted mana): another offered mana ability that does
        for (int i = 1; i < candidates.size(); i++) {
            Candidate k = candidates.get(i);
            if (k.hasActivateAbility() && k.getActivateAbility().getManaAbility() && i - 1 < actions.size()
                    && makesNeeded(actions.get(i - 1), cost) && !tapsOwnSource(want, actions.get(i - 1))) {
                int best = bestManaAbility(k.getActivateAbility().getSourceId(), want, cost, actions, candidates);
                owner.session.stats().note("chooseSpellAbilityToPlay(shadow Forge AI): mana from a source outside Forge AI's plan");
                owner.castPlan.rememberIntent(want);
                return List.of(best > 0 ? best : i);
            }
        }
        owner.castPlan.forgeAiIntent = null;
        return null;
    }

    /**
     * Whether making mana with {@code mana} would tap the source the action itself must tap (Monumental Henge's
     * {2}{W}{W}, {T}): that mana would leave the action unplayable.
     */
    private static boolean tapsOwnSource(SpellAbility want, SpellAbility mana) {
        return mana.getHostCard() == want.getHostCard() && want.getPayCosts() != null && want.getPayCosts().hasTapCost();
    }

    /**
     * Of a source's offered mana abilities that make what the cost still needs, the one that makes the most mana the
     * action may spend (Eldrazi Temple: {C}{C} for a colorless Eldrazi spell rather than {C}); 0 when none.
     */
    private int bestManaAbility(long sourceId, SpellAbility want, ManaCostBeingPaid cost, List<SpellAbility> actions,
                                List<Candidate> candidates) {
        int best = 0;
        int bestAmount = -1;
        int bestScarcity = Integer.MAX_VALUE;
        for (int i = 1; i < candidates.size(); i++) {
            Candidate k = candidates.get(i);
            if (!k.hasActivateAbility() || !k.getActivateAbility().getManaAbility() || k.getActivateAbility().getSourceId() != sourceId
                    || i - 1 >= actions.size()) {
                continue;
            }
            SpellAbility m = actions.get(i - 1);
            if (!makesNeeded(m, cost) || m.getManaPart() == null || !m.getManaPart().meetsManaRestrictions(want)
                    || tapsOwnSource(want, m)) {
                continue;
            }
            int amount = m.amountOfManaGenerated(true);
            int scarce = scarcity(m, cost, actions, candidates);
            // the color the fewest other offered sources can make first (a dual land makes the color only it has:
            // Godless Shrine's {B} for Ketramose when the other lands make {W}), then the most mana
            if (best == 0 || scarce < bestScarcity || (scarce == bestScarcity && amount > bestAmount)) {
                best = i;
                bestAmount = amount;
                bestScarcity = scarce;
            }
        }
        return best;
    }

    /**
     * For the colored shards the cost still needs that {@code mana} can pay: the fewest other offered sources (other
     * cards) that can pay one of them; a large number when it pays generic mana only.
     */
    private int scarcity(SpellAbility mana, ManaCostBeingPaid cost, List<SpellAbility> actions, List<Candidate> candidates) {
        int least = 1000;
        for (forge.card.mana.ManaCostShard shard : cost.getUnpaidShards()) {
            if (shard == forge.card.mana.ManaCostShard.GENERIC || shard.isPhyrexian() || !pays(mana, shard)) {
                continue;
            }
            Set<Card> others = new java.util.HashSet<>();
            for (int i = 1; i < candidates.size() && i - 1 < actions.size(); i++) {
                Candidate k = candidates.get(i);
                SpellAbility o = actions.get(i - 1);
                if (k.hasActivateAbility() && k.getActivateAbility().getManaAbility() && o.getHostCard() != mana.getHostCard()
                        && o.getManaPart() != null && pays(o, shard)) {
                    others.add(o.getHostCard());
                }
            }
            least = Math.min(least, others.size());
        }
        return least;
    }

    /**
     * Whether the mana ability makes {@code color} now: each part of it whose condition holds (River of Tears: {U}, or
     * {B} by its sub-ability once a land was played this turn).
     */
    private static boolean produces(SpellAbility mana, String color) {
        for (SpellAbility part = mana; part != null; part = part.getSubAbility()) {
            if (part.getManaPart() != null && part.metConditions() && part.getManaPart().canProduce(color, part)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the mana ability can make a color that pays the shard ({C} only with colorless mana). */
    private static boolean pays(SpellAbility mana, forge.card.mana.ManaCostShard shard) {
        if (mana.getManaPart() == null) {
            return false;
        }
        for (String color : List.of("W", "U", "B", "R", "G", "C")) {
            boolean ok = color.equals("C") ? shard == forge.card.mana.ManaCostShard.COLORLESS
                || shard.canBePaidWithManaOfColor(forge.card.MagicColor.COLORLESS)
                : shard.canBePaidWithManaOfColor(forge.card.MagicColor.fromName(color));
            if (ok && produces(mana, color)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a mana ability makes a color some unpaid shard of the cost can take. */
    private static boolean makesNeeded(SpellAbility mana, ManaCostBeingPaid cost) {
        if (mana.getManaPart() == null) {
            return false;
        }
        // colored shards decide (any color pays generic); generic only when no colored shard is left
        List<forge.card.mana.ManaCostShard> shards = new ArrayList<>();
        for (forge.card.mana.ManaCostShard shard : cost.getUnpaidShards()) {
            // Phyrexian shards can be paid with life (the payment offers it): no color has to be made for them
            if (shard != forge.card.mana.ManaCostShard.GENERIC && !shard.isPhyrexian()) {
                shards.add(shard);
            }
        }
        if (shards.isEmpty()) {
            return true;
        }
        for (forge.card.mana.ManaCostShard shard : shards) {
            for (String color : List.of("W", "U", "B", "R", "G", "C")) {
                // {C} takes colorless mana only (canBePaidWithManaOfColor has no colorless code for it)
                boolean pays = color.equals("C") ? shard == forge.card.mana.ManaCostShard.COLORLESS
                    || shard.canBePaidWithManaOfColor(forge.card.MagicColor.COLORLESS)
                    : shard.canBePaidWithManaOfColor(forge.card.MagicColor.fromName(color));
                if (produces(mana, color) && pays) {
                    return true;
                }
            }
        }
        return false;
    }
}
