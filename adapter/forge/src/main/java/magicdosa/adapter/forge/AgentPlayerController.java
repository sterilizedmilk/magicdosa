package magicdosa.adapter.forge;

import forge.LobbyPlayer;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilCost;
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
import magicdosa.protocol.v1.AbilityKey;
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
import magicdosa.protocol.v1.PotentialCast;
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
 * Forge controller for a seat agent-core decides for: the decision layer of the adapter/forge library (2026-11-10
 * split; the design's RlPlayerController). Each Forge question becomes a request (or is answered without asking when
 * it has one outcome), and the chosen candidates go back to Forge. Requests go through the session's
 * {@link DecisionClient}: agent-core over gRPC in runner/forge.
 *
 * Spells and abilities are cast the way a human player casts them ({@link PlaySpellAbility}, 601.2: modes, X and
 * costs, targets, payment), with agent-core answering every choice the controller is asked: priority actions
 * including mana abilities, targets, modes, X, optional costs, the cards non-mana costs use ({@link AgentCostDecision})
 * and mana payment from the pool (no auto-tap, 2026-11-06), plus attackers, blockers, mulligan, cards to bottom and
 * play/draw. Everything else is left to Forge AI as an intended delegation and recorded by
 * {@link ObservedAiController}. When agent-core gives no usable answer, Forge AI decides and the decision is recorded
 * as an unintended fallback; nothing falls back silently.
 */
public class AgentPlayerController extends ObservedAiController {
    // collaborators: each holds the state and logic of one family (see checkpointParts())
    final CastPlan castPlan = new CastPlan(this);
    final PaymentSteps paymentSteps = new PaymentSteps(this);
    final CostOrder costOrder = new CostOrder(this);
    final PriorityWindow priorityWindow = new PriorityWindow(this);
    final CastChoices castChoices = new CastChoices(this);
    final CardChoices cardChoices = new CardChoices(this);
    final TargetRequests targetRequests = new TargetRequests(this);
    final TriggerOrder triggerOrder = new TriggerOrder(this);
    final CombatDeclarations combatDeclarations = new CombatDeclarations(this);
    final Asking asking = new Asking(this);
    /** Convoke, improvise, waterbend: asked one card at a time in a real payment. */
    final ConvokeSteps convoke = new ConvokeSteps(this);

    @Override
    protected List<Object> checkpointParts() {
        return List.of(castPlan, paymentSteps, costOrder, convoke, priorityWindow, castChoices, cardChoices, targetRequests, triggerOrder, combatDeclarations, asking);
    }
    /**
     * Search copies (lazy hand, agent-core {@code LazyHand}): the actions of {@code cards} that a priority request now would
     * offer, by the priority window's own check (restrictions, timing, targets, costs payable now), with cost callbacks
     * answered without asking and nothing reported. Changes nothing in the game.
     */
    public List<SpellAbility> playableNow(forge.game.card.CardCollection cards) {
        // the ID counters kept (review 12-13, finding 5): alternative-cost copies would advance the copy's counters
        return checkingCosts(() -> IdCounters.keeping(getGame(), () -> {
            List<SpellAbility> out = new ArrayList<>();
            priorityWindow.playable(cards, out, new ArrayList<>());
            return out;
        }));
    }

    /** Engine refusals of one decision before it counts as an unintended fallback (Q15). */
    static final int MAX_REJECTIONS = 3;

    /** While set, cost-change callbacks (delve) answer without asking: castability checks assume the largest reduction. */
    boolean checkingCosts;

    /**
     * Runs a castability check with cost callbacks answered without asking and without reporting a choice (the
     * observation's potential casts: built while a request is being made, so nothing may reach the event stream).
     */
    <T> T checkingCosts(java.util.function.Supplier<T> check) {
        boolean was = checkingCosts;
        checkingCosts = true;
        try {
            return weighing(check);
        } finally {
            checkingCosts = was;
        }
    }

    /**
     * Runaway-repeat safety cap (2026-11-06 plan, section 4): the same action chosen more than this many times in one
     * priority window (turn and phase) is not played; the seat passes and the decision is recorded as a safety cap.
     * Not a rule about combos; loop shortcuts (CR 732) are not modelled.
     */
    static final int REPEAT_CAP = 200;

    /** The agent seat that decides: the player itself, or the agent seat that controls it (deck item 4). */
    final Player decider;

    public AgentPlayerController(Game game, Player player, LobbyPlayer lobbyPlayer, ForgeGameSession session) {
        this(game, player, lobbyPlayer, session, player);
    }

    /** A controller for {@code player} while the agent seat {@code decider} controls it (Emrakul, the Promised End). */
    AgentPlayerController(Game game, Player player, LobbyPlayer lobbyPlayer, ForgeGameSession session, Player decider) {
        super(game, player, lobbyPlayer, session, true);
        this.decider = decider;
    }

    private static Candidate pass() {
        return Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()).build();
    }

    /**
     * Cards whose mana abilities do something besides the mana that this check does not see (3단계 기획 쟁점 3: none in
     * the target decks yet; Secret of Bloodbending would go here if a deck took it). By oracle name.
     */
    public static final java.util.Set<String> MANA_WITH_SIDE_EFFECTS = java.util.Set.of();

    /**
     * A mana ability that does nothing but make mana: its only cost is tapping its source ({T}), it has no further
     * effect (sub-abilities that make mana only are allowed), and its source has no trigger on being tapped. Any other cost (mana, as a filter land's; sacrifice, life,
     * tapping other permanents, counters) or effect (painlands) keeps it a candidate.
     */
    public static boolean manaOnly(SpellAbility sa) {
        if (!sa.isManaAbility()) {
            return false;
        }
        if (!onlyMana(sa)) {
            return false;
        }
        Card host = sa.getHostCard();
        if (MANA_WITH_SIDE_EFFECTS.contains(host.getName())) {
            return false;
        }
        Cost cost = sa.getPayCosts();
        if (cost != null) {
            for (CostPart part : cost.getCostParts()) {
                if (!(part instanceof forge.game.cost.CostTap)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether the mana ability's effect is mana only: its sub-abilities only make mana too (River of Tears' {B},
     * Gemstone Caverns: survey 11-30), it is not listed in {@link #MANA_WITH_SIDE_EFFECTS} and its source has no
     * trigger on being tapped. Costs are not looked at.
     */
    public static boolean onlyMana(SpellAbility sa) {
        for (SpellAbility sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
            if (sub.getApi() != forge.game.ability.ApiType.Mana || sub.getManaPart() == null) {
                return false;
            }
        }
        Card host = sa.getHostCard();
        if (MANA_WITH_SIDE_EFFECTS.contains(host.getName())) {
            return false;
        }
        for (forge.game.trigger.Trigger t : host.getTriggers()) {
            forge.game.trigger.TriggerType mode = t.getMode();
            if (mode == forge.game.trigger.TriggerType.Taps || mode == forge.game.trigger.TriggerType.TapsForMana
                    || mode == forge.game.trigger.TriggerType.ManaAdded) {
                return false;
            }
        }
        return true;
    }

    /** The priority candidate the session names {@code sa} by (land play, cast, activation). */
    public static Candidate candidateOf(ForgeGameSession session, SpellAbility sa) {
        Card host = sa.getHostCard();
        long id = session.ids().idOf(host);
        if (sa.isLandAbility()) {
            return Candidate.newBuilder().setPlayLand(PlayLandCandidate.newBuilder().setCardId(id)
                .setLand(session.keys().faceKey(host, sa.getCardState() != null ? sa.getCardState() : host.getCurrentState()))).build();
        }
        if (sa.isSpell()) {
            return Candidate.newBuilder().setCastSpell(CastSpellCandidate.newBuilder().setCardId(id)
                .setSpell(session.keys().spellKey(sa))).build();
        }
        ActivateAbilityCandidate.Builder a = ActivateAbilityCandidate.newBuilder().setSourceId(id).setManaAbility(sa.isManaAbility());
        var key = session.keys().abilityKey(sa);
        if (key != null) {
            a.setAbility(key);
        }
        return Candidate.newBuilder().setActivateAbility(a).build();
    }

    /**
     * protocol 28 (encoder 8): the spell or ability of {@code p} a CAST_SPELL or ACTIVATE_ABILITY candidate names, as
     * {@link #candidateOf} names it, among its card's own abilities (every face), or null; for agent-core's derived
     * numbers only. Read-only: Forge AI's ability lists are not used (they make alternative and optional cost copies
     * and change the card's abilities, and the shadow game read here goes on with Forge AI deciding: AllPairings 16x3,
     * 25 more games played differently), so a cast by an alternative cost or a granted ability is not found. The
     * abilities' activating player is put back; {@code use} gets the ability with {@code p} activating it.
     */
    public static <T> T withActionFor(ForgeGameSession session, Player p, Candidate c,
                                      java.util.function.Function<SpellAbility, T> use) {
        if (!c.hasCastSpell() && !c.hasActivateAbility()) {
            return null;
        }
        if (c.hasCastSpell() && c.getCastSpell().getSpell().hasCastMethod()) {
            return null; // an alternative cost: a copy of the spell Forge would make
        }
        long id = c.hasCastSpell() ? c.getCastSpell().getCardId() : c.getActivateAbility().getSourceId();
        Card host = session.cardOf(id);
        if (host == null) {
            return null;
        }
        for (SpellAbility sa : host.getAllSpellAbilities()) {
            if (sa.isLandAbility() || sa.isSpell() != c.hasCastSpell()) {
                continue;
            }
            Player was = sa.getActivatingPlayer();
            try {
                sa.setActivatingPlayer(p);
                if (candidateOf(session, sa).equals(c)) {
                    // a read: cost callbacks (delve) are answered without asking, as in the castability checks. Asked,
                    // the shadow's seat was sent a delve choice of its own while the features of a priority request were
                    // read (final four-deck test 12-14 cover3 c3-6-3-g2 seat 0 turn 9, Murktide Regent in hand: the
                    // request did not match the real priority, and the turn went on without search)
                    if (p.getController() instanceof AgentPlayerController agent) {
                        SpellAbility found = sa;
                        return agent.checkingCosts(() -> use.apply(found));
                    }
                    return use.apply(sa);
                }
            } finally {
                sa.setActivatingPlayer(was);
            }
        }
        return null;
    }


    /**
     * Whether a priority with nothing but passing is still asked (default false: passed without a request, Q14). Search
     * copies (lazy hand, agent-core) ask the other seat's in-tree priorities anyway, so "holds no answer" and "holds one
     * but passes" reach the same tree node.
     */
    protected boolean askWhenOnlyPass() {
        return false;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        session.syncZones();
        List<SpellAbility> actions = priorityWindow.legalActions();
        if (priorityWindow.forcePass) {
            priorityWindow.forcePass = false;
            session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        if (actions.isEmpty() && !askWhenOnlyPass()) {
            priorityWindow.clearPriorityRefusals();
            session.stats().autoPass();
            session.autoPassed(player);
            session.action(player, true, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        long tpc = PhaseTimes.ON ? System.nanoTime() : 0;
        List<Candidate> candidates = new ArrayList<>();
        candidates.add(pass());
        for (SpellAbility sa : actions) {
            candidates.add(priorityWindow.candidate(sa));
        }
        if (PhaseTimes.ON) {
            PhaseTimes.add(1, System.nanoTime() - tpc);
        }
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_PRIORITY, candidates, Asking.ONE, null, List.copyOf(priorityWindow.priorityRejections)),
            () -> priorityWindow.forgeAiPriority(actions, candidates), "chooseSpellAbilityToPlay");
        if (!asked.ok()) {
            session.record(asked, List.of(), "chooseSpellAbilityToPlay", true, asked.failure());
            priorityWindow.clearPriorityRefusals();
            return super.chooseSpellAbilityToPlay();
        }
        int chosen = asked.response().getChosen(0);
        if (chosen == 0) {
            session.record(asked, List.of(chosen), "chooseSpellAbilityToPlay", false, null);
            priorityWindow.clearPriorityRefusals();
            session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        if (priorityWindow.overRepeatCap(candidates.get(chosen).toString())) {
            session.recordSafetyCap(asked, "chooseSpellAbilityToPlay", candidates.get(chosen));
            session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        priorityWindow.pendingPriority = asked;
        priorityWindow.pendingChosen = chosen;
        List<SpellAbility> out = new ArrayList<>();
        out.add(actions.get(chosen - 1));
        return out;
    }

    forge.game.Game game() {
        return player.getGame();
    }

    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        ForgeGameSession.Asked asked = priorityWindow.pendingPriority;
        int chosen = priorityWindow.pendingChosen;
        priorityWindow.pendingPriority = null;
        if (asked == null || sa.isLandAbility()) {
            if (asked != null) {
                session.record(asked, List.of(chosen), "chooseSpellAbilityToPlay", false, null);
                priorityWindow.clearPriorityRefusals();
            }
            return super.playChosenSpellAbility(sa); // a land, or Forge AI's choice after a fallback
        }
        session.beginAction();
        try {
            if (PlaySpellAbility.playSpellAbility(this, player, sa)) {
                session.record(asked, List.of(chosen), "chooseSpellAbilityToPlay", false, null);
                priorityWindow.clearPriorityRefusals();
                if (sa.isManaAbility()) {
                    session.manaAbilityActivated(player, sa);
                } else {
                    session.playedWithoutStack(player, sa);
                }
                return true;
            }
            // Forge refused the action (a cost or target the candidate check did not foresee): ask again (Q15)
            String reason = "could not be played: " + sa.getHostCard().getName();
            session.stats().note("chooseSpellAbilityToPlay refused by Forge: " + reason);
            if (priorityWindow.priorityRejections.size() + 1 >= MAX_REJECTIONS) {
                session.record(asked, List.of(), "chooseSpellAbilityToPlay", true, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
                priorityWindow.clearPriorityRefusals();
                priorityWindow.forcePass = true;
            } else {
                session.recordRejected(asked, "chooseSpellAbilityToPlay", reason, DecisionStats.RejectionKind.MISSING_CONSTRAINT);
                priorityWindow.priorityRejections.add(Rejection.newBuilder().setDecisionId(asked.request().getDecisionId())
                    .addChosen(chosen).setReason(reason).build());
            }
            return false;
        } finally {
            session.endAction();
        }
    }

    /** Engine-neutral name of an optional cost: "kicker", "buyback", "reduce_w", ... */
    public static String optionalCostName(forge.game.spellability.OptionalCost c) {
        String n = c.name();
        if (n.startsWith("Kicker")) {
            return "kicker";
        }
        if (n.startsWith("Reduce")) {
            return "reduce_" + n.substring(6).toLowerCase(java.util.Locale.ROOT);
        }
        return n.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public CostDecisionMakerBase getCostDecisionMaker(Player p, SpellAbility ability, boolean effect, String prompt) {
        return new AgentCostDecision(this, p, ability, effect);
    }

    /**
     * Cost increases apply first; the player orders the reductions (601.2f). Calls outside a real payment (castability
     * and look-ahead checks, Forge's test payments, Forge AI's estimates) only compute a cost: answered with Forge AI's
     * pick, neither a decision nor a delegation, counted. In a real payment the order was planned beforehand
     * ({@link #planCostOrder}).
     */
    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possible) {
        if (costOrder.probeOrder != null) {
            if (costOrder.probeSeen == null) {
                costOrder.probeSeen = new ArrayList<>(possible);
            }
            for (StaticAbility s : costOrder.probeOrder) {
                if (possible.contains(s)) {
                    return s;
                }
            }
            return possible.get(0);
        }
        if (!costOrder.realCostAdjust || checkingCosts) {
            session.stats().costOrderComputations++;
            return possible.get(0); // Forge AI's own pick (PlayerControllerAi: the first)
        }
        session.stats().costOrderRealCalls++;
        if (possible.size() == 1) {
            return possible.get(0);
        }
        if (costOrder.costOrderPlan != null) {
            for (StaticAbility s : costOrder.costOrderPlan) {
                if (possible.contains(s)) {
                    return s;
                }
            }
        }
        // not foreseen by the plan (should not happen): Forge AI orders, recorded as an intended delegation
        session.delegated(player, "chooseSingleStaticAbility(unplanned)", DecisionType.DECISION_TYPE_CHOOSE_OPTION, null);
        return possible.get(0); // Forge AI's pick
    }

    @Override
    public boolean payManaCost(ManaCost toPay, CostPartMana costPartMana, SpellAbility sa, String prompt,
                               ManaConversionMatrix matrix, boolean effect) {
        // X, cost changes, delve: as for a human player; the mana itself goes through applyManaToCost
        if (checkingCosts) {
            return PlaySpellAbility.payManaCost(this, toPay, costPartMana, sa, player, prompt, matrix, effect);
        }
        if (effect) {
            ObservedAiController.forgetCastPayment(sa);
        }
        convoke.paid = 0;
        costOrder.planCostOrder(toPay, costPartMana, sa, effect);
        costOrder.realCostAdjust = true; // until applyManaToCost starts: Forge adjusts the cost of this payment in between
        try {
            return PlaySpellAbility.payManaCost(this, toPay, costPartMana, sa, player, prompt, matrix, effect);
        } finally {
            costOrder.realCostAdjust = false;
            costOrder.costOrderPlan = null;
        }
    }

    @Override
    public boolean applyManaToCost(ManaCostBeingPaid toPay, SpellAbility ability, String prompt,
                                   ManaConversionMatrix matrix, boolean effect) {
        return paymentSteps.applyManaToCost(toPay, ability, prompt, matrix, effect);
    }

    /**
     * Which card of a chosen kind of mana source (its cards in entity ID order) is tapped; null: the first. The sources
     * of a kind leave the same state, so the decision layer taps the first; a search copy replaying a recorded payment
     * taps the card the real game tapped, since its own entity IDs may order the kind otherwise (audit G8 (b)).
     */
    protected Card sourceInKind(List<Card> kind) {
        return null;
    }

    @Override
    protected boolean colourInPayment(SpellAbility sa) {
        return !paymentSteps.paymentUnits.isEmpty() || sa != null && sa.isManaAbility();
    }

    ObservationBuilder observations() {
        return session.observationBuilder();
    }

    /**
     * A cost paid while something resolves (605.3a "unless", a shock land's life; Forge's UnlessCost, Echo). A cost of
     * mana alone is asked "payOrNot" by {@link #applyManaToCost} and a zero cost by confirmPayment, as before. Any other
     * cost (2026-12-03 fix: a shock land's 2 life was always paid, nothing asked) is asked "payUnlessCost" (CHOOSE_OPTION,
     * do not pay / pay) before any part is paid, when every part can be paid; the request names the parts
     * ({@code DecisionContext.unless_cost}, mana in {@code mana_cost}). Forge AI's answer (the imitation teacher's
     * label) is its own: {@code willPayUnlessCost} and the cost payable, as {@code PlayerControllerAi.payCostToPreventEffect}.
     * Once another payer has paid ({@code alreadyPaid}), paying again changes nothing: not asked, not paid.
     */
    @Override
    protected boolean answerPayCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        if (!asksUnlessCost(cost) || !session.asksUnlessCost()) {
            // a record from before protocol 34 (replayed by a shadow): such a cost was paid unasked, as here
            return PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, null);
        }
        if (alreadyPaid) {
            return false;
        }
        for (CostPart part : cost.getCostParts()) {
            if (!part.canPay(sa, player, true)) {
                return false; // nothing asked: Forge's own check before paying (payCostDuringAbilityResolve)
            }
        }
        // the prompt from the parts, not Cost.toSimpleString: a part with a variable amount (Wrath of the Skies'
        // PayEnergy<Y>) fails in its toString (Integer.parseInt("Y"), 12-03 audit B1); getAbilityAmount computes it
        DecisionContext.Builder ctx = asking.context(sa);
        StringBuilder prompt = new StringBuilder("unless");
        for (CostPart part : cost.getCostParts()) {
            if (part instanceof CostPartMana) {
                String mana = ((CostPartMana) part).getManaCostFor(sa).toString();
                ctx.setManaCost(mana);
                prompt.append(' ').append(mana);
            } else {
                String kind = unlessCostKind(part);
                int amount = Math.max(0, part.getAbilityAmount(sa));
                ctx.addUnlessCost(magicdosa.protocol.v1.UnlessCostPart.newBuilder().setKind(kind).setAmount(amount));
                prompt.append(' ').append(kind).append(' ').append(amount);
            }
        }
        ctx.setEnginePrompt(prompt.toString());
        java.util.function.Supplier<Boolean> forgeAiPays = () -> forgeAi(() ->
            forge.ai.SpellApiToAi.Converter.get(sa).willPayUnlessCost(player, sa, cost, alreadyPaid, allPayers)
                && ComputerUtilCost.canPayCost(cost, sa, player, true));
        List<Integer> pay = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "payUnlessCost",
            List.of(Asking.option(0, "do not pay"), Asking.option(1, "pay")), Asking.ONE, ctx.build(),
            () -> List.of(forgeAiPays.get() ? 1 : 0));
        if (pay == null ? !forgeAiPays.get() : pay.get(0) == 0) {
            return false;
        }
        paymentSteps.unlessCostDecided = true;
        try {
            return PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, null);
        } finally {
            paymentSteps.unlessCostDecided = false;
        }
    }

    /** Whether an unless cost is asked "payUnlessCost": it has a part other than mana, and is not Forge's zero-cost confirm. */
    static boolean asksUnlessCost(Cost cost) {
        List<CostPart> parts = cost.getCostParts();
        if (parts.isEmpty() || (parts.get(0).getAmount().equals("0") && parts.size() < 2)) {
            return false; // confirmPayment, already a decision
        }
        return parts.stream().anyMatch(p -> !(p instanceof CostPartMana));
    }

    /** The engine-neutral name of an unless cost's non-mana part (protocol 34, UnlessCostPart.kind). */
    static String unlessCostKind(CostPart part) {
        if (part instanceof forge.game.cost.CostPayLife) return "pay_life";
        if (part instanceof forge.game.cost.CostDiscard) return "discard";
        if (part instanceof forge.game.cost.CostSacrifice) return "sacrifice";
        if (part instanceof forge.game.cost.CostExile) return "exile";
        if (part instanceof forge.game.cost.CostReturn) return "return";
        if (part instanceof forge.game.cost.CostReveal) return "reveal"; // behold too
        if (part instanceof forge.game.cost.CostTapType || part instanceof forge.game.cost.CostTap) return "tap";
        if (part instanceof forge.game.cost.CostMill) return "mill";
        if (part instanceof forge.game.cost.CostPayEnergy) return "pay_energy";
        if (part instanceof forge.game.cost.CostRemoveCounter || part instanceof forge.game.cost.CostRemoveAnyCounter) {
            return "remove_counter";
        }
        if (part instanceof forge.game.cost.CostPutCounter) return "put_counter";
        return "other";
    }

    @Override
    protected boolean answerConfirmPayment(CostPart costPart, String question, SpellAbility sa) {
        if (paymentSteps.unlessCostDecided) {
            // 12-03 audit B2: the unless cost was answered "pay" (payUnlessCost); Forge asks again for a part it does not
            // treat as mandatory (an UnlessCost never is: energy, discarding a hand or at random), as payOrNot is skipped
            return true;
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "confirmPayment",
            List.of(Asking.option(0, "do not pay"), Asking.option(1, "pay")), Asking.ONE, asking.context(sa).setEnginePrompt(question).build(),
            () -> List.of(forgeAi(() -> super.answerConfirmPayment(costPart, question, sa)) ? 1 : 0));
        return chosen == null ? forgeAi(() -> super.answerConfirmPayment(costPart, question, sa)) : chosen.get(0) == 1;
    }

    @Override
    protected CardCollectionView answerChooseCardsForCost(CardCollectionView optionList, SpellAbility sa, CostPartWithList cpl,
                                                 int amount, boolean isOptional, String prompt) {
        if (optionList.size() <= amount && !isOptional) {
            return optionList;
        }
        List<Card> chosen = costOrder.chooseCostCards(cpl.getClass().getSimpleName(), optionList, amount, sa,
            () -> forgeAi(() -> super.answerChooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt)) : new CardCollection(chosen);
    }

    /** Convoke in a real payment: the cost being adjusted by {@link #payManaCost} itself, not a check inside it. */
    @Override
    protected boolean convokeIsReal() {
        return costOrder.realCostAdjust && !checkingCosts && !isWeighing();
    }

    @Override
    protected Map<Card, forge.card.mana.ManaCostShard> answerChooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost,
            CardCollectionView untappedCards, boolean artifacts, boolean creatures, Integer maxReduction, boolean real) {
        if (!real) {
            return convoke.largest(sa, manaCost, untappedCards, artifacts, creatures, maxReduction);
        }
        java.util.function.Supplier<Map<Card, forge.card.mana.ManaCostShard>> forgeAiAnswer = () -> forgeAi(
            () -> super.answerChooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction, true));
        Map<Card, forge.card.mana.ManaCostShard> chosen = convoke.choose(sa, manaCost, untappedCards, artifacts, creatures,
            maxReduction, forgeAiAnswer);
        if (chosen == null) {
            chosen = forgeAiAnswer.get();
        }
        convoke.paid = chosen.size();
        return chosen;
    }

    @Override
    protected boolean checkingCostsOnly() {
        return checkingCosts;
    }

    @Override
    protected CardCollectionView answerChooseCardsToDelve(int genericAmount, CardCollection grave) {
        int max = Math.min(genericAmount, grave.size());
        if (checkingCosts || max == 0) {
            return new CardCollection(grave.subList(0, max)); // castability checks assume the largest reduction
        }
        int min = delveMinimum(player, player.getPaidForSA(), genericAmount, max);
        List<Card> cards = byEntityId(grave);
        List<Candidate> candidates = new ArrayList<>();
        cards.forEach(c -> candidates.add(Candidate.newBuilder().setCardId(session.ids().idOf(c)).build()));
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, "chooseCardsToDelve", candidates,
            Asking.between(min, max), asking.context(player.getPaidForSA()).setEnginePrompt("delve").build(),
            () -> Asking.indicesOf(cards, forgeAi(() -> super.answerChooseCardsToDelve(genericAmount, grave))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseCardsToDelve(genericAmount, grave));
        }
        CardCollection out = new CardCollection();
        chosen.forEach(i -> out.add(cards.get(i)));
        return out;
    }

    /**
     * The fewest graveyard cards to exile for delve so that the rest of the cost can be paid: the smallest n for which
     * the spell's colored shards plus {@code genericAmount - n} generic can be paid with pool mana and the mana sources
     * the payment may activate (mana payment A′; restrictions and Phyrexian life as the payment checks them). Counting the pool's total mana against the generic part alone
     * offered too few (diag-gen2c n0 d3u0-33-g2 D71-D76: Murktide Regent {5}{U}{U}, pool R U U, offered 2..5 where only
     * 4 or 5 can be paid, refused three times and an unintended fallback). {@code max} when nothing smaller pays (the
     * castability check assumed the largest reduction).
     */
    public static int delveMinimum(Player player, SpellAbility sa, int genericAmount, int max) {
        if (sa == null || sa.getPayCosts() == null || sa.getPayCosts().getTotalMana() == null) {
            return Math.max(0, Math.min(max, genericAmount - player.getManaPool().totalMana()));
        }
        ManaCostBeingPaid base = new ManaCostBeingPaid(sa.getPayCosts().getTotalMana());
        // the generic part as Forge has it now (after cost changes), the colored shards as printed
        int now = base.getGenericManaAmount();
        if (genericAmount > now) {
            base.increaseGenericMana(genericAmount - now);
        } else if (genericAmount < now) {
            base.decreaseGenericMana(now - genericAmount);
        }
        for (int n = 0; n < max; n++) {
            ManaCostBeingPaid rest = new ManaCostBeingPaid(base);
            rest.decreaseGenericMana(n);
            if (ManaPayments.payableWithSources(player, rest, sa)) {
                return n;
            }
        }
        return max;
    }

    // ---- choices while casting: X, modes, optional and alternative costs, mana colors ----

    /**
     * X and the other values announced while casting (601.2b: March of Otherworldly Light's number of white cards to
     * exile, then X). Only values for which the whole cost can still be paid are offered: with the values announced so
     * far, this value, and some value of each announcement still to come (2026-11-10: no refusals). The resources do not
     * change while the spell is cast, so the check is the castability check's own (non-mana costs payable, the pool
     * pays the adjusted mana cost), whichever order Forge asks in. A number asked while resolving is offered as is.
     */
    @Override
    protected Integer answerAnnounceRequirements(SpellAbility ability, int min, int max, String announce) {
        if (!CastChoices.castingAnnouncement(ability, announce)) {
            return announceNumber(ability, min, max, announce, null);
        }
        List<String> later = CastChoices.laterAnnouncements(ability, announce);
        List<Integer> values = new ArrayList<>();
        checkingCosts = true;
        try {
            for (int v = min; v <= castChoices.cap(min, max); v++) {
                if (castChoices.feasible(ability, announce, v, later)) {
                    values.add(v);
                }
            }
        } finally {
            checkingCosts = false;
        }
        if (values.isEmpty()) {
            return null; // cannot be cast now (the castability check rules this out)
        }
        return announceNumber(ability, min, max, announce, values);
    }

    private Integer announceNumber(SpellAbility ability, int min, int max, String announce, List<Integer> allowed) {
        List<Integer> values = allowed;
        if (values == null) {
            values = new ArrayList<>();
            for (int v = min; v <= castChoices.cap(min, max); v++) {
                values.add(v);
            }
        }
        if (values.size() == 1) {
            return values.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            candidates.add(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(i).setX(values.get(i))
                .setLabel(announce)).build());
        }
        final List<Integer> offeredValues = values;
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "announceRequirements", candidates, Asking.ONE,
            // the value being announced is not paid yet: the ability's X (and targets, 601.2c comes later) are ones left
            // from Forge AI weighing it earlier; so are a charm's modes (Forge announces a charm's X before its modes,
            // PlaySpellAbility: announceValuesLikeX, then CharmEffect.makeChoices)
            CastChoices.withoutCharmModes(asking.context(ability).clearX().clearTargets(), ability).setEnginePrompt(announce)
                .setChoiceKind(announce.equals("X") ? "x" : announce.toLowerCase(java.util.Locale.ROOT)).build(),
            () -> Asking.indexOf(offeredValues, forgeAiAnnounce(ability, min, max, announce, offeredValues)));
        final List<Integer> offered = values;
        return chosen == null ? forgeAi(() -> super.answerAnnounceRequirements(ability, min, max, announce))
            : offered.get(chosen.get(0));
    }

    /**
     * Forge AI's announced value. Forge AI announces most values (X) in its own play logic, not here (it answers null):
     * then the X its play logic set on the ability, or else the largest value offered (its play logic takes the most it
     * can pay, ComputerUtilMana.determineLeftoverMana; the offered values are the payable ones).
     */
    private Integer forgeAiAnnounce(SpellAbility ability, int min, int max, String announce, List<Integer> offered) {
        Integer v = forgeAi(() -> super.answerAnnounceRequirements(ability, min, max, announce));
        if (v == null) {
            Integer x = castPlan.planned != null && ability.getRootAbility() == castPlan.planned.getRootAbility() && castPlan.plannedX != null ? castPlan.plannedX
                : ability.getRootAbility().getXManaCostPaid();
            v = x != null && offered.contains(x) ? x : offered.get(offered.size() - 1);
            session.stats().note("announceRequirements(shadow Forge AI): value from its play logic (" + announce + ")");
        }
        return v;
    }

    @Override
    protected List<AbilitySub> answerChooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num,
                                                 boolean allowRepeat) {
        if (!allowRepeat && possible.size() == min) {
            return new ArrayList<>(possible); // one possible outcome (Kozilek's Command with two modes left)
        }
        if (allowRepeat || possible.size() < min) {
            return super.answerChooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < possible.size(); i++) {
            // the mode's oracle index (0-based), as stack items and DecisionContext.modes number it (audit B3); the
            // answer is a position in this list, so it maps back to possible.get(position)
            List<Integer> oracle = session.modeIndices(sa, List.of(possible.get(i)));
            candidates.add(Asking.option(oracle.isEmpty() ? i : oracle.get(0), possible.get(i).getDescription()));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseModeForAbility", candidates,
            Asking.between(min, Math.min(num, possible.size())), asking.context(sa).clearTargets().clearModes().setEnginePrompt("modes").build(), // modes come before targets (601.2b, c); a list left from Forge AI weighing the card is not a choice
            () -> Asking.indicesOf(possible, CastChoices.asOffered(possible, forgeAiModes(sa, possible, min, num, allowRepeat))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseModeForAbility(sa, possible, min, num, allowRepeat));
        }
        List<AbilitySub> out = new ArrayList<>();
        chosen.forEach(i -> out.add(possible.get(i)));
        return out;
    }

    /**
     * Forge AI's modes. Forge AI chooses a charm's modes while it weighs the spell (CharmAi sets the chosen list) and
     * answers null here: then the modes its weighing chose, weighing it now when it has not.
     * <p>
     * CharmAi also chains the modes it chose onto a spell while weighing it ("prebuild chain"). Asked here, inside
     * CharmEffect.makeChoices after it cleared the chain, that chain would stay and makeChoices would append the
     * chosen modes again: the spell would carry every mode twice (more targets asked than the real game asked, and
     * each mode resolving twice). The spell's chain is kept as it was before the weighing.
     */
    private List<AbilitySub> forgeAiModes(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        SpellAbility root = sa.getRootAbility();
        AbilitySub chain = root.getSubAbility();
        try {
            return weighedModes(sa, possible, min, num, allowRepeat);
        } finally {
            root.setSubAbility(chain);
        }
    }

    private List<AbilitySub> weighedModes(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        List<AbilitySub> v = forgeAi(() -> super.answerChooseModeForAbility(sa, possible, min, num, allowRepeat));
        if (CastChoices.fits(CastChoices.asOffered(possible, v), possible, min, num)) {
            return CastChoices.asOffered(possible, v);
        }
        SpellAbility root = sa.getRootAbility();
        List<List<AbilitySub>> tried = new ArrayList<>();
        if (castPlan.planned != null && root == castPlan.planned.getRootAbility() && castPlan.plannedModes != null) {
            tried.add(CastChoices.asOffered(possible, castPlan.plannedModes));
        }
        if (root.getChosenList() != null) {
            tried.add(CastChoices.asOffered(possible, new ArrayList<>(root.getChosenList())));
        }
        for (List<AbilitySub> t : tried) {
            if (CastChoices.fits(t, possible, min, num)) {
                return t;
            }
        }
        // weighed now (CharmAi chooses while it weighs the spell)
        CastPlan.keepingX(root, () -> forgeAi(() -> forge.ai.SpellApiToAi.Converter.get(forge.game.ability.ApiType.Charm).canPlayWithSubs(player, root)));
        List<AbilitySub> fresh = root.getChosenList() == null ? null : CastChoices.asOffered(possible, new ArrayList<>(root.getChosenList()));
        if (CastChoices.fits(fresh, possible, min, num)) {
            return fresh;
        }
        // Forge AI's choice names a mode that is not offered now, or too few: its offered modes, the rest in the
        // offered order up to the minimum (noted)
        List<AbilitySub> out = new ArrayList<>();
        List<AbilitySub> base = fresh != null ? fresh : !tried.isEmpty() ? tried.get(0) : List.of();
        for (AbilitySub m : base) {
            if (possible.contains(m) && !out.contains(m) && out.size() < num) {
                out.add(m);
            }
        }
        for (int i = 0; i < possible.size() && out.size() < min; i++) {
            if (!out.contains(possible.get(i))) {
                out.add(possible.get(i));
            }
        }
        session.stats().note("chooseModeForAbility(shadow Forge AI): its modes completed from the offered ones");
        return out;
    }

    @Override
    protected List<OptionalCostValue> answerChooseOptionalCosts(SpellAbility choosen, List<OptionalCostValue> offered) {
        // 2026-12-04 audit R2 (kicker charged twice): Forge's listing of the seat's abilities
        // (ComputerUtilAbility.getOriginalAndAltCostAbilities, used by legalActions) asks this too and keeps only the
        // ability with the chosen costs. Answered there, a kicked candidate was asked again when cast
        // (PlaySpellAbility.chooseOptionalAdditionalCosts), and getOptionalCostValues still offers the costs it carries,
        // so "kick" twice added the kicker twice. A listing or cost check gets no optional cost (the candidate is the
        // base spell, the cast asks once), and a cost the ability already carries is never offered again.
        // a record from before protocol 38 (replayed by a shadow) was asked while listing and never filtered: as then
        boolean before = !session.optionalCostsOnceOnly();
        if (checkingCosts && !before) {
            return List.of();
        }
        List<OptionalCostValue> optionalCostValues = new ArrayList<>();
        for (OptionalCostValue v : offered) {
            if (before || !choosen.isOptionalCostPaid(v.getType())) {
                optionalCostValues.add(v);
            }
        }
        if (optionalCostValues.isEmpty()) {
            return List.of();
        }
        // each payable combination is one option (there are at most a few optional costs)
        List<List<OptionalCostValue>> combos = new ArrayList<>();
        int n = Math.min(optionalCostValues.size(), 4);
        for (int mask = 0; mask < (1 << n); mask++) {
            List<OptionalCostValue> combo = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) {
                    combo.add(optionalCostValues.get(i));
                }
            }
            if (mask == 0 || castChoices.payableWith(choosen, combo)) {
                combos.add(combo);
            }
        }
        if (combos.size() == 1) {
            return combos.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < combos.size(); i++) {
            List<OptionalCostValue> combo = combos.get(i);
            candidates.add(Asking.option(i, combo.isEmpty() ? "none" : combo.toString(),
                o -> combo.forEach(v -> o.addOptionalCosts(optionalCostName(v.getType())))));
        }
        // optional costs come before targets (601.2b, c): targets on the ability are ones Forge AI set weighing it
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseOptionalCosts", candidates, Asking.ONE,
            asking.context(choosen).clearTargets().setEnginePrompt("optional costs").build(),
            () -> Asking.sameElements(combos, forgeAi(() -> super.answerChooseOptionalCosts(choosen, optionalCostValues))));
        return chosen == null ? forgeAi(() -> super.answerChooseOptionalCosts(choosen, optionalCostValues)) : combos.get(chosen.get(0));
    }

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        if (abilities.size() <= 1) {
            return abilities.isEmpty() ? null : abilities.get(0);
        }
        List<SpellAbility> payable = new ArrayList<>();
        checkingCosts = true;
        try (ManaSources.Scope cache = ManaSources.scope(player)) { // 12-15 perf: mana abilities read once
            for (SpellAbility sa : abilities) {
                sa.setActivatingPlayer(player);
                if (ManaPayments.payableNow(player, sa)) {
                    payable.add(sa);
                }
            }
        } finally {
            checkingCosts = false;
        }
        if (payable.size() <= 1) {
            return payable.isEmpty() ? abilities.get(0) : payable.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < payable.size(); i++) {
            candidates.add(asking.option(i, payable.get(i).getDescription(), payable.get(i)));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "getAbilityToPlay", candidates, Asking.ONE,
            asking.context(payable.get(0)).setEnginePrompt("additional cost").build(),
            () -> Asking.indexOf(payable, forgeAi(() -> super.getAbilityToPlay(hostCard, abilities, triggerEvent))));
        return chosen == null ? forgeAi(() -> super.getAbilityToPlay(hostCard, abilities, triggerEvent)) : payable.get(chosen.get(0));
    }

    @Override
    protected byte answerChooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (!paymentSteps.paymentUnits.isEmpty() && sa != null && sa.isManaAbility() && colors.hasAnyColor(paymentSteps.paymentUnits.get(0).byteValue())) {
            return paymentSteps.paymentUnits.get(0).byteValue(); // a source activated while paying makes the colour the payment step chose
        }
        List<Byte> options = new ArrayList<>();
        for (byte c : MagicColor.WUBRG) {
            if (colors.hasAnyColor(c)) {
                options.add(c);
            }
        }
        if (options.size() <= 1) {
            return options.isEmpty() ? super.answerChooseColor(message, sa, colors) : options.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            String letter = ObservationBuilder.colorLetter(options.get(i));
            candidates.add(Asking.option(i, letter, o -> o.addMana(ManaUnit.newBuilder().setColor(letter).setAmount(1))));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseColor", candidates, Asking.ONE,
            asking.context(sa).setEnginePrompt(message == null ? "color" : message).build(),
            () -> {
                // the color a mana ability makes while this seat makes mana for Forge AI's action (Talisman of
                // Resilience: {B} or {G}): the one that pays what that action still needs, as Forge AI's payment does
                if (sa != null && sa.isManaAbility()) {
                    List<Map<Byte, Integer>> single = new ArrayList<>();
                    options.forEach(c -> single.add(Map.of(c, 1)));
                    int forAction = castPlan.comboForIntent(single);
                    if (forAction >= 0) {
                        return List.of(forAction);
                    }
                }
                return Asking.indexOf(options, forgeAi(() -> super.answerChooseColor(message, sa, colors)));
            });
        return chosen == null ? forgeAi(() -> super.answerChooseColor(message, sa, colors)) : options.get(chosen.get(0));
    }

    @Override
    public Map<Byte, Integer> specifyManaCombo(SpellAbility sa, ColorSet colorSet, int manaAmount, boolean different) {
        if (paymentSteps.paymentUnits.size() == manaAmount) {
            // made while paying: the colours the payment step chose (decision 2: a spare unit's colour is a candidate)
            Map<Byte, Integer> chosen = new java.util.TreeMap<>();
            paymentSteps.paymentUnits.forEach(c -> chosen.merge(c.byteValue(), 1, Integer::sum));
            if (chosen.keySet().stream().allMatch(colorSet::hasAnyColor) && (!different || chosen.size() == manaAmount)) {
                return chosen;
            }
        }
        List<Byte> colors = new ArrayList<>();
        for (byte c : MagicColor.WUBRG) {
            if (colorSet.hasAnyColor(c)) {
                colors.add(c);
            }
        }
        List<Map<Byte, Integer>> combos = new ArrayList<>();
        PaymentSteps.combos(colors, 0, manaAmount, different, new java.util.TreeMap<>(), combos);
        if (combos.size() <= 1 || combos.size() > 64) {
            return super.specifyManaCombo(sa, colorSet, manaAmount, different);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < combos.size(); i++) {
            StringBuilder label = new StringBuilder();
            combos.get(i).forEach((c, k) -> label.append(ObservationBuilder.colorLetter(c).repeat(k)));
            Map<Byte, Integer> combo = combos.get(i);
            candidates.add(Asking.option(i, label.toString(), o -> combo.forEach((c, k) -> o.addMana(ManaUnit.newBuilder()
                .setColor(ObservationBuilder.colorLetter(c)).setAmount(k)))));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "specifyManaCombo", candidates, Asking.ONE,
            asking.context(sa).setEnginePrompt("mana combination").build(),
            () -> {
                // making mana for Forge AI's action (a filter land: Mystic Gate's {W}{W}, {W}{U} or {U}{U}): the
                // combination that pays most of what that action still needs, as Forge AI's own payment chooses it
                int forAction = castPlan.comboForIntent(combos);
                return forAction >= 0 ? List.of(forAction)
                    : Asking.indexOf(combos, forgeAi(() -> super.specifyManaCombo(sa, colorSet, manaAmount, different)));
            });
        return chosen == null ? forgeAi(() -> super.specifyManaCombo(sa, colorSet, manaAmount, different)) : combos.get(chosen.get(0));
    }


    // ---- triggered abilities: order, optional triggers, their targets and costs ----

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        return triggerOrder.orderSimultaneousSa(activePlayerSAs);
    }

    /** Forge AI's own orderSimultaneousSa (the super call of the body that moved to TriggerOrder). */
    final List<SpellAbility> forgeAiOrderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        return super.orderSimultaneousSa(activePlayerSAs);
    }

    /** This controller stacks the ordered list last to first and reports the order itself (orderSimultaneousSa). */
    @Override
    protected boolean stacksInListOrder() {
        return false;
    }

    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        triggerOrder.orderAndPlaySimultaneousSa(activePlayerSAs);
    }

    /** A static trigger (resolved at once, without the stack): its targets and costs are chosen like a cast's. */
    @Override
    public boolean playTrigger(Card host, WrappedAbility wrapperAbility, boolean isMandatory) {
        return PlaySpellAbility.playSpellAbilityNoStack(this, player, wrapperAbility, false);
    }

    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean canSetupTargets) {
        PlaySpellAbility.playSpellAbilityNoStack(this, player, effectSA, !canSetupTargets);
    }

    /** "You may" triggers (OptionalDecider): asked when they resolve. A trigger with a cost is declined by not paying. */
    @Override
    protected boolean answerConfirmTrigger(WrappedAbility wrapper) {
        SpellAbility sa = wrapper.getWrappedAbility();
        if (sa.hasParam("Cost") && !sa.getParam("Cost").equals("0")) {
            return true;
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "confirmTrigger",
            List.of(Asking.option(0, "no"), Asking.option(1, "yes")), Asking.ONE, asking.context(wrapper).setEnginePrompt("optional trigger").build(),
            () -> List.of(forgeAi(() -> super.answerConfirmTrigger(wrapper)) ? 1 : 0));
        if (chosen == null) {
            return forgeAi(() -> super.answerConfirmTrigger(wrapper));
        }
        if (chosen.get(0) == 1 && priorityWindow.overRepeatCap("trigger:" + sa.getHostCard().getId() + ":" + session.keys().abilityKey(sa))) {
            session.safetyCap("confirmTrigger: " + sa.getHostCard().getName());
            return false; // declined past the cap
        }
        return chosen.get(0) == 1;
    }

    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        session.beginAction();
        try {
            return PlaySpellAbility.playSpellAbility(this, player, tgtSA);
        } finally {
            session.endAction();
        }
    }

    @Override
    protected CardCollectionView answerChooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
                                                   int max, boolean isOptional, Map<String, Object> params) {
        List<Card> options = byEntityId(sourceList);
        int lo = isOptional ? 0 : Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new CardCollection(options.subList(0, hi));
        }
        List<Card> chosen = cardChoices.chooseCards("chooseCardsForEffect", options, lo, hi, false, sa, title,
            () -> forgeAi(() -> super.answerChooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params))
            : new CardCollection(chosen);
    }

    @Override
    protected <T extends GameEntity> T answerChooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
                                                               SpellAbility sa, String title, boolean isOptional,
                                                               Player relatedPlayer, Map<String, Object> params) {
        List<T> options = new ArrayList<>();
        optionList.forEach(options::add);
        List<Card> dug = session.knowsDugCardsWhileChoosing() ? showDug(delayedReveal, options) : showDugOnly(delayedReveal, options);
        if (options.isEmpty()) {
            return null;
        }
        if (options.size() == 1 && !isOptional) {
            return options.get(0);
        }
        List<T> chosen = session.whileShown(decider, dug, () -> cardChoices.chooseEntities("chooseSingleEntityForEffect", options,
            isOptional ? 0 : 1, 1, sa, title,
            () -> Asking.one(forgeAi(() -> super.answerChooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional,
                relatedPlayer, params)))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params));
        }
        return chosen.isEmpty() ? null : chosen.get(0);
    }

    @Override
    protected <T extends GameEntity> List<T> answerChooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
                                                                 DelayedReveal delayedReveal, SpellAbility sa, String title,
                                                                 Player relatedPlayer, Map<String, Object> params) {
        List<T> options = new ArrayList<>();
        optionList.forEach(options::add);
        List<Card> dug = session.knowsDugCardsWhileChoosing() ? showDug(delayedReveal, options) : showDugOnly(delayedReveal, options);
        int lo = Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new ArrayList<>(options.subList(0, hi));
        }
        List<T> chosen = session.whileShown(decider, dug, () -> cardChoices.chooseEntities("chooseEntitiesForEffect", options, lo, hi,
            sa, title,
            () -> forgeAi(() -> super.answerChooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params))));
        return chosen == null
            ? forgeAi(() -> super.answerChooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params))
            : chosen;
    }

    /**
     * A dig's looked-at cards (Narset's -2, Monumental Henge, Consult the Star Charts: "look at the top N, you may put
     * one of a kind into your hand"): the digger sees them all, the ones it cannot take too (Forge's human controller
     * shows them; its AI controller has no screen). Before protocol 45 only the takeable ones were told, so the seat did
     * not know what went to the bottom, and its shadow filled those places from a belief sample: a sampled card that
     * could be taken was a candidate the real request did not have, and the recovery failed (2026-12-08 gen1 re-judge,
     * Azorius: 1,428 decisions without search, most turns starting at such a choice). The candidates are shown by the
     * choice itself.
     */
    /**
     * The dug cards that are not among the options (looked at, not choosable), shown to the decider; returned so the
     * choice runs with them shown too ({@link SeatKnowledge#whileShown}): the seat knows them while it chooses. Before,
     * only the options were, so a search at this choice dealt the other looked-at cards anew and every copy offered
     * other cards (Narset, Parter of Veils' -2, gen1 Azorius search cell 2026-12-12: 2 "search failed").
     */
    private List<Card> showDug(DelayedReveal dug, java.util.Collection<?> options) {
        if (dug == null || !session.showsDugCards() || !dug.getZone().contains(ZoneType.Library)) {
            return List.of();
        }
        Set<Integer> ids = new java.util.HashSet<>();
        dug.getCards().forEach(v -> ids.add(v.getId()));
        List<Card> others = new ArrayList<>();
        for (Player p : getGame().getPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Library)) {
                if (ids.contains(c.getId()) && !options.contains(c)) {
                    others.add(c);
                }
            }
        }
        if (!others.isEmpty()) {
            session.showTo(decider, others);
        }
        return others;
    }

    /** A record from before protocol 47: the dug cards are shown, but not kept known while the seat chooses. */
    private List<Card> showDugOnly(DelayedReveal dug, java.util.Collection<?> options) {
        showDug(dug, options);
        return List.of();
    }

    @Override
    protected Card answerChooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
                                              CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt,
                                              boolean isOptional, Player decider) {
        cardChoices.declinedZoneChange = false;
        List<Card> options = byEntityId(fetchList);
        if (options.isEmpty()) {
            return null;
        }
        if (options.size() == 1 && !isOptional) {
            return options.get(0);
        }
        List<Card> chosen = cardChoices.chooseCards("chooseSingleCardForZoneChange", options, isOptional ? 0 : 1, 1, false, sa, selectPrompt,
            () -> Asking.one(forgeAi(() -> super.answerChooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                selectPrompt, isOptional, decider))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                selectPrompt, isOptional, decider));
        }
        cardChoices.declinedZoneChange = chosen.isEmpty();
        return chosen.isEmpty() ? null : chosen.get(0);
    }

    @Override
    protected List<Card> answerChooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
                                               CardCollection fetchList, int min, int max, DelayedReveal delayedReveal,
                                               String selectPrompt, Player decider) {
        List<Card> options = byEntityId(fetchList);
        int lo = Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new ArrayList<>(options.subList(0, hi));
        }
        List<Card> chosen = cardChoices.chooseCards("chooseCardsForZoneChange", options, lo, hi, false, sa, selectPrompt,
            () -> forgeAi(() -> super.answerChooseCardsForZoneChange(destination, origin, sa, fetchList, min, max,
                delayedReveal, selectPrompt, decider)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsForZoneChange(destination, origin, sa, fetchList, min, max,
            delayedReveal, selectPrompt, decider)) : chosen;
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                          String message) {
        return cardChoices.chooseGroup("choosePermanentsToSacrifice", validTargets, min, max, sa, message,
            () -> super.answerChoosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                        String message) {
        return cardChoices.chooseGroup("choosePermanentsToDestroy", validTargets, min, max, sa, message,
            () -> super.answerChoosePermanentsToDestroy(sa, min, max, validTargets, message));
    }

    @Override
    protected CardCollection answerChooseCardsToDiscardFrom(Player playerDiscard, SpellAbility sa, CardCollection validCards, int min,
                                                   int max, DelayedReveal delayedReveal) {
        List<Card> options = byEntityId(validCards);
        int lo = Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new CardCollection(options.subList(0, hi));
        }
        List<Card> chosen = cardChoices.chooseCards("chooseCardsToDiscardFrom", options, lo, hi, false, sa, "discard",
            () -> forgeAi(() -> super.answerChooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, delayedReveal)));
        return chosen == null
            ? forgeAi(() -> super.answerChooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, delayedReveal))
            : new CardCollection(chosen);
    }

    @Override
    protected CardCollectionView answerChooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        List<Card> hand = toList(player.getCardsIn(ZoneType.Hand));
        if (numDiscard >= hand.size()) {
            return new CardCollection(hand);
        }
        List<Card> chosen = cardChoices.chooseCards("chooseCardsToDiscardToMaximumHandSize", hand, numDiscard, numDiscard, false, null, "cleanup discard",
            () -> forgeAi(() -> super.answerChooseCardsToDiscardToMaximumHandSize(numDiscard)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsToDiscardToMaximumHandSize(numDiscard)) : new CardCollection(chosen);
    }

    @Override
    protected boolean answerConfirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
                                 Card cardToShow, Map<String, Object> params) {
        boolean declined = cardChoices.declinedZoneChange;
        cardChoices.declinedZoneChange = false;
        if (declined && mode == PlayerActionConfirmMode.ChangeZoneGeneral) {
            return true; // "cancel search?" right after the seat took no card: its own answer
        }
        try {
            return cardChoices.yesNo("confirmAction", sa, message,
                () -> forgeAi(() -> super.answerConfirmAction(sa, mode, message, options, cardToShow, params)));
        } catch (CardChoices.NoAnswer e) {
            return forgeAi(() -> super.answerConfirmAction(sa, mode, message, options, cardToShow, params));
        }
    }

    @Override
    protected boolean answerConfirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA, GameEntity affected,
                                            String question) {
        try {
            return cardChoices.yesNo("confirmReplacementEffect", effectSA, question,
                () -> forgeAi(() -> super.answerConfirmReplacementEffect(replacementEffect, effectSA, affected, question)));
        } catch (CardChoices.NoAnswer e) {
            return forgeAi(() -> super.answerConfirmReplacementEffect(replacementEffect, effectSA, affected, question));
        }
    }

    @Override
    protected boolean answerChooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseBinary",
            List.of(Asking.option(0, kindOfChoice + ":first"), Asking.option(1, kindOfChoice + ":second")), Asking.ONE,
            asking.context(sa).setEnginePrompt(question == null ? "binary" : question).build(),
            () -> List.of(forgeAi(() -> super.answerChooseBinary(sa, question, kindOfChoice, defaultChoice)) ? 0 : 1));
        return chosen == null ? forgeAi(() -> super.answerChooseBinary(sa, question, kindOfChoice, defaultChoice)) : chosen.get(0) == 0;
    }

    @Override
    protected int answerChooseNumber(SpellAbility sa, String title, int min, int max) {
        if (min >= max) {
            return min;
        }
        int hi = Math.min(max, min + 30);
        List<Candidate> candidates = new ArrayList<>();
        for (int v = min; v <= hi; v++) {
            candidates.add(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(v - min).setX(v)
                .setLabel("number")).build());
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseNumber", candidates, Asking.ONE,
            asking.context(sa).setEnginePrompt(title == null ? "number" : title).build(),
            () -> { Integer v = forgeAi(() -> super.answerChooseNumber(sa, title, min, max)); return v == null || v < min || v - min >= candidates.size() ? null : List.of(v - min); });
        return chosen == null ? forgeAi(() -> super.answerChooseNumber(sa, title, min, max)) : min + chosen.get(0);
    }

    @Override
    protected CounterType answerChooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        if (options.size() <= 1) {
            return options.isEmpty() ? null : options.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            String kind = ObservationBuilder.counterName(options.get(i));
            candidates.add(Asking.option(i, kind, o -> o.setCounterKind(kind)));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseCounterType", candidates, Asking.ONE,
            asking.context(sa).setEnginePrompt(prompt == null ? "counter" : prompt).build(),
            () -> Asking.indexOf(options, forgeAi(() -> super.answerChooseCounterType(options, sa, prompt, params))));
        return chosen == null ? forgeAi(() -> super.answerChooseCounterType(options, sa, prompt, params)) : options.get(chosen.get(0));
    }

    @Override
    protected SpellAbility answerChooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
                                                   Map<String, Object> params) {
        if (spells.size() <= 1) {
            return spells.isEmpty() ? null : spells.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < spells.size(); i++) {
            candidates.add(asking.option(i, spells.get(i).getDescription(), spells.get(i)));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSingleSpellForEffect", candidates, Asking.ONE,
            asking.context(sa).setEnginePrompt(title == null ? "spell" : title).build(),
            () -> Asking.indexOf(spells, forgeAi(() -> super.answerChooseSingleSpellForEffect(spells, sa, title, params))));
        return chosen == null ? forgeAi(() -> super.answerChooseSingleSpellForEffect(spells, sa, title, params)) : spells.get(chosen.get(0));
    }

    @Override
    protected List<SpellAbility> answerChooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title, int num,
                                                           Map<String, Object> params) {
        if (spells.size() <= num) {
            return new ArrayList<>(spells);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < spells.size(); i++) {
            candidates.add(asking.option(i, spells.get(i).getDescription(), spells.get(i)));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSpellAbilitiesForEffect", candidates,
            Asking.between(num, num), asking.context(sa).setEnginePrompt(title == null ? "spells" : title).build(),
            () -> Asking.indicesOf(spells, forgeAi(() -> super.answerChooseSpellAbilitiesForEffect(spells, sa, title, num, params))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseSpellAbilitiesForEffect(spells, sa, title, num, params));
        }
        List<SpellAbility> out = new ArrayList<>();
        chosen.forEach(i -> out.add(spells.get(i)));
        return out;
    }

    /** Which replacement effect applies first (616.1). */
    @Override
    protected ReplacementEffect answerChooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        if (possibleReplacers.size() <= 1) {
            return possibleReplacers.isEmpty() ? null : possibleReplacers.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < possibleReplacers.size(); i++) {
            ReplacementEffect re = possibleReplacers.get(i);
            candidates.add(Asking.option(i, re.getHostCard().getName() + ": " + re, o -> {
                o.setSourceId(session.ids().idOf(re.getHostCard()));
                AbilityKey k = session.keys().abilityKey(re);
                if (k != null) {
                    o.setAbility(k);
                }
            }));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSingleReplacementEffect", candidates,
            Asking.ONE, asking.context(null).setEnginePrompt("replacement effect").build(),
            () -> Asking.indexOf(possibleReplacers, forgeAi(() -> super.answerChooseSingleReplacementEffect(possibleReplacers))));
        return chosen == null ? forgeAi(() -> super.answerChooseSingleReplacementEffect(possibleReplacers))
            : possibleReplacers.get(chosen.get(0));
    }

    /** Whether Forge AI of another seat is weighing its own action right now. */
    private boolean otherSeatWeighing() {
        for (Player p : player.getGame().getPlayers()) {
            if (p != player && p.getController() instanceof ObservedAiController o && o.isWeighing()) {
                return true;
            }
        }
        return false;
    }

    /** One of several pool mana an effect may use (MANA_PAYMENT). */
    @Override
    public Mana chooseManaFromPool(List<Mana> manaChoices) {
        if (manaChoices.size() <= 1) {
            return manaChoices.isEmpty() ? null : manaChoices.get(0);
        }
        if (otherSeatWeighing()) {
            // Forge AI of another seat estimates whether this seat can pay (a test payment from this seat's pool,
            // undone at once): part of that AI's own weighing, not a choice in the game. Intended delegation.
            session.delegated(player, "chooseManaFromPool(estimate)", DecisionType.DECISION_TYPE_MANA_PAYMENT, null);
            return forgeAiManaFromPool(manaChoices);
        }
        List<Candidate> candidates = new ArrayList<>();
        manaChoices.forEach(m -> candidates.add(Candidate.newBuilder().setPoolMana(observations().poolMana(m)).build()));
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_MANA_PAYMENT, "chooseManaFromPool", candidates, Asking.ONE,
            asking.context(player.getPaidForSA()).setEnginePrompt("mana from pool").build(),
            () -> Asking.indexOf(manaChoices, forgeAiManaFromPool(manaChoices)));
        return chosen == null ? forgeAi(() -> super.chooseManaFromPool(manaChoices)) : manaChoices.get(chosen.get(0));
    }

    @Override
    protected int answerChooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        // replicate and the like: only as many times as the pool and the sources can pay on top of the spell
        int payable = 0;
        if (cost != null && cost.getTotalMana() != null && sa.getPayCosts() != null) {
            checkingCosts = true;
            try {
                ManaCostBeingPaid m = new ManaCostBeingPaid(sa.getPayCosts().getTotalMana());
                while (payable < max) {
                    m.addManaCost(cost.getTotalMana());
                    if (!ManaPayments.payableWithSources(player, m, sa)) {
                        break;
                    }
                    payable++;
                }
            } finally {
                checkingCosts = false;
            }
        }
        int hi = cost == null || cost.getTotalMana() == null || cost.getTotalMana().isNoCost() ? max : payable;
        hi = Math.min(hi, otherPartsPayable(sa, cost, Math.min(hi, 30)));
        final int offeredMax = Math.min(hi, 30);
        return cardChoices.numberFrom("chooseNumberForKeywordCost", 0, hi, sa, prompt, () -> {
            int v = forgeAiNumberForKeywordCost(sa, cost, keyword, prompt, max);
            if (v > offeredMax) {
                // Forge AI counts its untapped sources too; this seat pays from the pool (mana activated first)
                session.stats().note("chooseNumberForKeywordCost(shadow Forge AI): " + v + " capped to " + offeredMax);
                v = offeredMax;
            }
            return v;
        });
    }

    /**
     * How many times (up to {@code max}) the keyword cost's other parts (a sacrifice, a tap) can be paid on top of the
     * spell's own: casualty with no creature to sacrifice is 0 (random sideboarding 12-14, Ob Nixilis, the Adversary:
     * paying casualty with no creature undid the cast three times, then the action was refused as illegal).
     */
    private int otherPartsPayable(SpellAbility sa, Cost cost, int max) {
        if (cost == null || max <= 0) {
            return max;
        }
        boolean was = checkingCosts;
        checkingCosts = true;
        try {
            Cost total = sa.getPayCosts() == null ? new Cost("", sa.isAbility()) : sa.getPayCosts().copy();
            for (int n = 1; n <= max; n++) {
                total.add(cost);
                if (!forge.game.cost.CostPayment.canPayAdditionalCosts(total, sa, false, player)) {
                    return n - 1;
                }
            }
            return max;
        } finally {
            checkingCosts = was;
        }
    }

    @Override
    protected int answerChooseNumberForCostReduction(SpellAbility sa, int min, int max) {
        return cardChoices.numberFrom("chooseNumberForCostReduction", min, max, sa, "cost reduction",
            () -> super.answerChooseNumberForCostReduction(sa, min, max));
    }

    /** Opening-hand actions (Gemstone Caverns, Leylines): any of them, in the chosen order. */
    @Override
    protected List<SpellAbility> answerChooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        if (usableFromOpeningHand.isEmpty()) {
            return usableFromOpeningHand;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < usableFromOpeningHand.size(); i++) {
            candidates.add(asking.option(i, usableFromOpeningHand.get(i).getHostCard().getName(), usableFromOpeningHand.get(i)));
        }
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSaToActivateFromOpeningHand",
            candidates, Asking.between(0, candidates.size()), asking.context(null).setEnginePrompt("opening hand").build(),
            () -> Asking.indicesOf(usableFromOpeningHand, forgeAi(() -> super.answerChooseSaToActivateFromOpeningHand(usableFromOpeningHand))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseSaToActivateFromOpeningHand(usableFromOpeningHand));
        }
        List<SpellAbility> out = new ArrayList<>();
        chosen.forEach(i -> out.add(usableFromOpeningHand.get(i)));
        return out;
    }

    // ---- library order: scry, surveil, cards put on top or bottom (lists are top to bottom) ----

    @Override
    protected ImmutablePair<CardCollection, CardCollection> answerArrangeForScry(CardCollection topN) {
        return arrange("arrangeForScry", topN, "bottom", () -> super.answerArrangeForScry(topN));
    }

    @Override
    protected ImmutablePair<CardCollection, CardCollection> answerArrangeForSurveil(CardCollection topN) {
        return arrange("arrangeForSurveil", topN, "graveyard", () -> super.answerArrangeForSurveil(topN));
    }

    /**
     * Two steps: which cards leave the top (to the bottom, or the graveyard), then the order of each pile that has more
     * than one card (ordered selections, top to bottom; the graveyard pile in the order the cards are put there).
     */
    private ImmutablePair<CardCollection, CardCollection> arrange(String method, CardCollection topN, String away,
                                                                 java.util.function.Supplier<ImmutablePair<CardCollection, CardCollection>> forgeAi) {
        List<Card> cards = toList(topN);
        // Forge AI's arrangement (when delegated): computed once, it answers each step
        java.util.function.Supplier<ImmutablePair<CardCollection, CardCollection>> ai = new java.util.function.Supplier<>() {
            private ImmutablePair<CardCollection, CardCollection> pair;

            @Override
            public ImmutablePair<CardCollection, CardCollection> get() {
                if (pair == null) {
                    pair = forgeAi(forgeAi);
                }
                return pair;
            }
        };
        List<Card> leave = cardChoices.chooseCards(method + ":" + away, cards, 0, cards.size(), false, null, away, () -> ai.get().getRight());
        if (leave == null) {
            return forgeAi(forgeAi);
        }
        List<Card> stay = new ArrayList<>(cards);
        stay.removeAll(leave);
        // a delegated order is Forge AI's, narrowed to the cards this seat actually kept or set apart: when the first step
        // was not Forge AI's (a search tree's), its whole arrangement names other cards and matched no candidate (every
        // "rollout answer matched no candidate: CHOOSE_CARDS" in gate 1 step 1)
        List<Card> top = cardChoices.order(method + ":top", stay, () -> CardChoices.inOrderOf(stay, ai.get().getLeft(), ai.get().getRight()));
        List<Card> bottom = cardChoices.order(method + ":" + away + " order", leave, () -> CardChoices.inOrderOf(leave, ai.get().getRight(), ai.get().getLeft()));
        if (top == null || bottom == null) {
            return forgeAi(forgeAi);
        }
        // E3: the deciding seat knows where these cards are (surveil's pile goes to the graveyard instead)
        session.arranged(decider, top, away.equals("bottom") ? bottom : List.of());
        return ImmutablePair.of(new CardCollection(top), new CardCollection(bottom));
    }

    @Override
    protected boolean answerWillPutCardOnTop(Card c) {
        session.showTo(decider, List.of(c));
        try {
            return session.whileShown(decider, List.of(c),
                () -> cardChoices.yesNo("willPutCardOnTop", null, "put on top", () -> forgeAi(() -> super.answerWillPutCardOnTop(c))));
        } catch (CardChoices.NoAnswer e) {
            return forgeAi(() -> super.answerWillPutCardOnTop(c));
        }
    }

    @Override
    protected CardCollectionView answerOrderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        if (cards.size() < 2 || (destinationZone != ZoneType.Library && destinationZone != ZoneType.Graveyard)) {
            return forgeAi(() -> super.answerOrderMoveToZoneList(cards, destinationZone, source));
        }
        List<Card> ordered = cardChoices.order("orderMoveToZoneList:" + destinationZone, toList(cards),
            () -> forgeAi(() -> super.answerOrderMoveToZoneList(cards, destinationZone, source)));
        if (ordered != null && destinationZone == ZoneType.Library) {
            session.facts().orderedBy(session.seat(decider), ordered);
        }
        return ordered == null ? forgeAi(() -> super.answerOrderMoveToZoneList(cards, destinationZone, source)) : new CardCollection(ordered);
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        boolean ok = true;
        for (SpellAbility s = currentAbility; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                ok &= targetRequests.chooseTargetsOf(s);
            }
        }
        return ok;
    }

    /**
     * New targets for a spell or ability that already has them: a copy that may choose new targets (707.10c) or a
     * redirect. The number of targets stays; keeping the current ones is choosing them again. Null keeps them.
     */
    @Override
    protected forge.game.spellability.TargetChoices answerChooseNewTargetsFor(SpellAbility ability, Predicate<GameObject> filter,
                                                                              boolean optional) {
        SpellAbility s = ability instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : ability;
        if (!s.usesTargeting()) {
            return null;
        }
        forge.game.spellability.TargetChoices old = s.getTargets();
        int count = old.size();
        if (count == 0) {
            return null;
        }
        if (s.isDividedAsYouChoose()) {
            // the division stays with the targets; choosing it anew is an option choice the protocol has no candidates for
            session.delegated(player, "chooseNewTargetsFor(divided)", DecisionType.DECISION_TYPE_TARGET, null);
            return null;
        }
        List<GameObject> current = new ArrayList<>(old);
        s.resetTargets(); // restrictions on other targets of the same ability (TargetUnique) look at the chosen ones
        List<GameObject> options = targetRequests.targetOptions(s);
        if (filter != null) {
            options.removeIf(o -> !filter.test(o));
        }
        if (options.size() < count) {
            s.setTargets(old); // no other choice than the current targets
            return null;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (GameObject o : options) {
            candidates.add(Candidate.newBuilder().setTarget(session.ref(o)).build());
        }
        SelectionConstraints c = SelectionConstraints.newBuilder().setMin(count).setMax(count).build();
        DecisionContext.Builder ctx = DecisionContext.newBuilder().setSourceId(session.ids().idOf(s.getHostCard()))
            .setNewTargets(true);
        for (GameObject o : current) {
            ctx.addTargets(session.ref(o));
        }
        ForgeGameSession.Asked asked;
        SpellAbility wasTargeting = session.targeting(s); // what the request's targets are for (encoder 10 item 1)
        session.askingMethod = "chooseNewTargetsFor"; // as Asking.decide sets it (the shadow's per-method switches)
        try {
            asked = session.resolveDelegation(
                session.ask(decider, player, DecisionType.DECISION_TYPE_TARGET, candidates, c, ctx.build(), List.of()),
                () -> {
                    if (options.containsAll(current)) {
                        return Asking.indicesOf(options, current); // Forge AI keeps the targets of a copy it may retarget
                    }
                    // Forge AI picks new targets for a copy whose targets are no longer all legal (chooseNewTargetsForCopy)
                    CastPlan.keepingX(s.getRootAbility(), () -> forgeAi(() -> getAi().doTrigger(s, true)));
                    List<Object> picked = new ArrayList<>(s.getTargets());
                    s.resetTargets();
                    return Asking.indicesOf(options, picked);
                }, "chooseNewTargetsFor");
        } finally {
            session.targeting(wasTargeting);
            session.askingMethod = "";
        }
        if (!asked.ok()) {
            session.record(asked, List.of(), "chooseNewTargetsFor", true, asked.failure());
            s.setTargets(old);
            return null;
        }
        session.record(asked, asked.response().getChosenList(), "chooseNewTargetsFor", false, null);
        s.resetTargets();
        for (int i : asked.response().getChosenList()) {
            s.getTargets().add(options.get(i));
        }
        return s.getTargets();
    }

    // ---- combat ----

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        combatDeclarations.declareAttackers(attacker, combat);
    }

    /** Forge AI's own declareAttackers (the super call of the body that moved to CombatDeclarations). */
    final void forgeAiDeclareAttackers(Player attacker, Combat combat) {
        super.declareAttackers(attacker, combat);
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        combatDeclarations.declareBlockers(defender, combat);
    }

    /** Forge AI's own declareBlockers (the super call of the body that moved to CombatDeclarations). */
    final void forgeAiDeclareBlockers(Player defender, Combat combat) {
        super.declareBlockers(defender, combat);
    }

    // ---- combat damage division (deck item 3) ----

    @Override
    protected Map<Card, Integer> answerAssignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
                                                 int damageDealt, GameEntity defender, boolean overrideOrder) {
        return combatDeclarations.answerAssignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
    }

    /** Forge AI's own answerAssignCombatDamage (the super call of the body that moved to CombatDeclarations). */
    final Map<Card, Integer> forgeAiAnswerAssignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
                                                 int damageDealt, GameEntity defender, boolean overrideOrder) {
        return super.answerAssignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
    }

    // ---- naming (deck item 6) ----

    /** Card names from both players' 75 (Disruptor Flute and the like), by oracle_id. */
    @Override
    protected String answerChooseCardName(SpellAbility sa, Predicate<ICardFace> cpp, String valid, String message) {
        Map<String, String> names = new java.util.TreeMap<>(); // oracle_id -> face name
        for (int seat = 0; seat < session.seatCount(); seat++) {
            Deck deck = session.registeredDeck(seat);
            List<PaperCard> cards = new ArrayList<>(deck.getMain().toFlatList());
            if (deck.has(DeckSection.Sideboard)) {
                cards.addAll(deck.get(DeckSection.Sideboard).toFlatList());
            }
            for (PaperCard pc : cards) {
                ICardFace face = pc.getRules().getMainPart();
                if (cpp == null || cpp.test(face)) {
                    names.putIfAbsent(session.keys().oracleIdByName(pc.getName()), face.getName());
                }
            }
        }
        return cardChoices.nameFrom("chooseCardName", names, sa, message, () -> super.answerChooseCardName(sa, cpp, valid, message));
    }

    @Override
    protected String answerChooseCardName(SpellAbility sa, List<ICardFace> faces, String message) {
        Map<String, String> names = new java.util.TreeMap<>();
        faces.forEach(f -> names.putIfAbsent(session.keys().oracleIdByName(f.getName()), f.getName()));
        return cardChoices.nameFrom("chooseCardName(faces)", names, sa, message, () -> super.answerChooseCardName(sa, faces, message));
    }

    /** A type: for creature types, those of the creatures in the deciding player's 75 (Cavern of Souls). */
    @Override
    protected String answerChooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        List<String> options = new ArrayList<>();
        if ("Creature".equals(kindOfType)) {
            Deck deck = session.registeredDeck(session.seat(player));
            List<PaperCard> cards = new ArrayList<>(deck.getMain().toFlatList());
            if (deck.has(DeckSection.Sideboard)) {
                cards.addAll(deck.get(DeckSection.Sideboard).toFlatList());
            }
            java.util.TreeSet<String> types = new java.util.TreeSet<>();
            for (PaperCard pc : cards) {
                if (pc.getRules().getType().isCreature()) {
                    for (String t : pc.getRules().getType().getCreatureTypes()) {
                        if (validTypes.contains(t)) {
                            types.add(t);
                        }
                    }
                }
            }
            options.addAll(types);
        } else if (validTypes.size() <= 40) {
            options.addAll(new java.util.TreeSet<>(validTypes));
        }
        if (options.isEmpty()) {
            return super.answerChooseSomeType(kindOfType, sa, validTypes, isOptional); // counted as unclassified
        }
        if (options.size() == 1 && !isOptional) {
            return options.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        options.forEach(t -> candidates.add(Candidate.newBuilder().setNamedType(t).build()));
        List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_NAME, "chooseSomeType", candidates, Asking.ONE,
            asking.context(sa).setEnginePrompt(kindOfType + " type").build(),
            () -> Asking.indexOf(options, forgeAi(() -> super.answerChooseSomeType(kindOfType, sa, validTypes, isOptional))));
        return chosen == null ? forgeAi(() -> super.answerChooseSomeType(kindOfType, sa, validTypes, isOptional)) : options.get(chosen.get(0));
    }

    // ---- between games ----

    /**
     * Sideboarding (2026-11-06: decided by agent-core, no fixed guide): one (in, out) swap per request until "done",
     * at most 15; each request lists the swaps the deck as changed so far allows.
     */
    @Override
    public List<PaperCard> sideboard(Deck deck, GameType gameType, String message) {
        if (!deck.has(DeckSection.Sideboard)) {
            return null;
        }
        List<PaperCard> main = new ArrayList<>(deck.get(DeckSection.Main).toFlatList());
        List<PaperCard> side = new ArrayList<>(deck.get(DeckSection.Sideboard).toFlatList());
        int swaps = 0;
        ForgeGameSession.Bundle bundle = new ForgeGameSession.Bundle();
        boolean completed = true; // done, the swap limit, or no swap left
        while (swaps < 15) {
            Map<String, PaperCard> ins = new java.util.TreeMap<>();
            Map<String, PaperCard> outs = new java.util.TreeMap<>();
            side.forEach(c -> ins.putIfAbsent(session.keys().oracleIdByName(c.getName()), c));
            main.forEach(c -> outs.putIfAbsent(session.keys().oracleIdByName(c.getName()), c));
            List<Candidate> candidates = new ArrayList<>();
            List<PaperCard[]> pairs = new ArrayList<>();
            candidates.add(pass()); // done
            for (Map.Entry<String, PaperCard> in : ins.entrySet()) {
                for (Map.Entry<String, PaperCard> out : outs.entrySet()) {
                    if (in.getKey().equals(out.getKey())) {
                        continue;
                    }
                    candidates.add(Candidate.newBuilder().setSideboardSwap(SideboardSwap.newBuilder()
                        .setInOracleId(in.getKey()).setOutOracleId(out.getKey())).build());
                    pairs.add(new PaperCard[] {in.getValue(), out.getValue()});
                }
            }
            if (pairs.isEmpty()) {
                break;
            }
            // Forge AI keeps its main deck between games (as the Forge AI seats do, 2026-11-06): done
            List<Integer> chosen = asking.decide(DecisionType.DECISION_TYPE_SIDEBOARD, "sideboard", candidates, Asking.ONE, null, bundle,
                () -> List.of(0));
            if (chosen == null || chosen.get(0) == 0) {
                completed = chosen != null;
                break;
            }
            PaperCard[] swap = pairs.get(chosen.get(0) - 1);
            side.remove(swap[0]);
            main.add(swap[0]);
            main.remove(swap[1]);
            side.add(swap[1]);
            swaps++;
        }
        session.endBundle(bundle, completed);
        return swaps == 0 ? null : main;
    }

    // ---- game start ----

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        if (noMulliganLeft(cardsToReturn)) {
            // keep is the only option: not asked (a single-option decision), counted
            session.stats.mulliganFloorKeep();
            reportMulligan(true);
            return true;
        }
        List<Candidate> candidates = List.of(
            Candidate.newBuilder().setKeep(true).build(), Candidate.newBuilder().setKeep(false).build());
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_MULLIGAN, candidates, Asking.ONE, null, List.of()),
            () -> List.of(forgeAiMulliganKeepHand(firstPlayer, cardsToReturn) ? 0 : 1), "mulliganKeepHand");
        boolean keep;
        if (asked.ok()) {
            keep = asked.response().getChosen(0) == 0;
            session.record(asked, List.of(asked.response().getChosen(0)), "mulliganKeepHand", false, null);
        } else {
            session.record(asked, List.of(), "mulliganKeepHand", true, asked.failure());
            keep = forgeAiMulliganKeepHand(firstPlayer, cardsToReturn);
        }
        reportMulligan(keep);
        return keep;
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        List<Card> cards = toList(hand);
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : cards) {
            candidates.add(Candidate.newBuilder().setCardId(session.ids().idOf(c)).build());
        }
        SelectionConstraints c = SelectionConstraints.newBuilder().setMin(cardsToReturn).setMax(cardsToReturn).setOrdered(true).build();
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_BOTTOM_CARDS, candidates, c, null, List.of()),
            () -> Asking.indicesOf(cards, toList(forgeAiTuckCards(hand, cardsToReturn))), "tuckCardsViaMulligan");
        CardCollection chosen = new CardCollection();
        if (asked.ok()) {
            for (int i : asked.response().getChosenList()) {
                chosen.add(cards.get(i));
            }
            session.record(asked, asked.response().getChosenList(), "tuckCardsViaMulligan", false, null);
        } else {
            session.record(asked, List.of(), "tuckCardsViaMulligan", true, asked.failure());
            chosen.addAll(forgeAiTuckCards(hand, cardsToReturn));
        }
        reportBottom(chosen);
        return chosen;
    }

    /**
     * The cards of a choice among a set (search, effect, cost, sacrifice, discard), by entity ID (protocol 26): Forge
     * lists them by its own card IDs, which follow the decklist; entity IDs carry no information, and the shadow game,
     * which cannot know Forge's order of equal cards it has not seen created, lists them the same way. Lists whose order
     * means something (the top of a library, a hand) keep the engine's order ({@link #toList}).
     */
    List<Card> byEntityId(CardCollectionView view) {
        List<Card> out = toList(view);
        out.sort(java.util.Comparator.comparingLong((Card c) -> session.ids().idOf(c)).thenComparingInt(Card::getId));
        return out;
    }

    static List<Card> toList(CardCollectionView view) {
        List<Card> out = new ArrayList<>();
        view.forEach(out::add);
        return out;
    }

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        List<Candidate> candidates = List.of(
            Candidate.newBuilder().setPlay(true).build(), Candidate.newBuilder().setPlay(false).build());
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_PLAY_OR_DRAW, candidates, Asking.ONE, null, List.of()),
            () -> List.of(forgeAiStartingPlayer(isFirstGame) == player ? 0 : 1), "chooseStartingPlayer");
        boolean play;
        if (asked.ok()) {
            play = asked.response().getChosen(0) == 0;
            session.record(asked, List.of(asked.response().getChosen(0)), "chooseStartingPlayer", false, null);
        } else {
            session.record(asked, List.of(), "chooseStartingPlayer", true, asked.failure());
            play = forgeAiStartingPlayer(isFirstGame) == player;
        }
        reportPlayOrDraw(play);
        if (play) {
            return player;
        }
        for (Player p : player.getGame().getPlayers()) {
            if (p != player) {
                return p;
            }
        }
        return player;
    }
}
