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
    private static final SelectionConstraints ONE = SelectionConstraints.newBuilder().setMin(1).setMax(1).build();
    /** Engine refusals of one decision before it counts as an unintended fallback (Q15). */
    private static final int MAX_REJECTIONS = 3;

    /** While set, cost-change callbacks (delve) answer without asking: castability checks assume the largest reduction. */
    private boolean checkingCosts;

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
    /** The priority decision whose action is being played; recorded once Forge played or refused it. */
    private ForgeGameSession.Asked pendingPriority;
    private int pendingChosen;
    private final List<Rejection> priorityRejections = new ArrayList<>();
    private void clearPriorityRefusals() {
        priorityRejections.clear();
    }
    /** After the refusals of a priority decision are used up: pass once. */
    private boolean forcePass;
    private int priorityAsks;

    /**
     * Runaway-repeat safety cap (2026-11-06 plan, section 4): the same action chosen more than this many times in one
     * priority window (turn and phase) is not played; the seat passes and the decision is recorded as a safety cap.
     * Not a rule about combos; loop shortcuts (CR 732) are not modelled.
     */
    static final int REPEAT_CAP = 200;
    private String repeatWindow = "";
    private final Map<String, Integer> repeats = new java.util.HashMap<>();

    /** Counts {@code action} in the current window; true when it went over the cap. */
    private boolean overRepeatCap(String action) {
        Game g = player.getGame();
        String window = g.getPhaseHandler().getTurn() + "/" + g.getPhaseHandler().getPhase();
        if (!window.equals(repeatWindow)) {
            repeatWindow = window;
            repeats.clear();
        }
        return repeats.merge(action, 1, Integer::sum) > REPEAT_CAP;
    }

    /** The agent seat that decides: the player itself, or the agent seat that controls it (deck item 4). */
    private final Player decider;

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

    // ---- priority (design: ?ㅺ퀎 寃??2, Q14) ----

    /**
     * Legal priority actions now: land plays, spells and abilities whose costs the pool, the mana sources the payment
     * may activate and the non-mana costs can pay (mana payment A′, 2026-12-01: {@link ManaSources}), and the mana
     * abilities that are not mana-only. (Potential casts are built with the observation since protocol 30, planning
     * decision 7.)
     */
    private List<SpellAbility> legalActions() {
        Game game = player.getGame();
        CardCollection cards = ComputerUtilAbility.getAvailableCards(game, player);
        List<SpellAbility> all = ComputerUtilAbility.getSpellAbilities(cards, player);
        List<SpellAbility> out = new ArrayList<>();
        List<SpellAbility> considered = new ArrayList<>();
        checkingCosts = true;
        try {
            for (SpellAbility sa : ComputerUtilAbility.getOriginalAndAltCostAbilities(all, player)) {
                sa.setActivatingPlayer(player);
                if (!sa.checkRestrictions(sa.getHostCard(), player)) {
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
                if (ManaPayments.payableNow(player, sa)) {
                    out.add(sa);
                }
            }
        } finally {
            checkingCosts = false;
        }
        out = withoutRepeats(out);
        // mana payment A′ (2026-12-01 directive; decision 11-30 "마나 능력을 우선권 후보에서 빼고 지불로 옮김"): mana that does
        // nothing else is made while paying (601.2g), never as a priority action. Mana abilities that change something
        // else (Fiery Islet's life) or cost mana (a filter: Mystic Gate) stay priority actions.
        int before = out.size();
        out.removeIf(sa -> manaOnly(sa) || ManaSources.filterOnly(sa)); // filters too (planning decision 3, 12-01)
        if (out.size() < before) {
            session.stats().manaOnlyFiltered(out.isEmpty());
        }
        if (!out.isEmpty() && out.stream().allMatch(SpellAbility::isManaAbility) && exceptionStopSkipped(out)) {
            session.stats().note("priority: stop with only exception mana abilities skipped (decision 6)");
            out = new ArrayList<>();
        }
        priorityAsks++;
        session.priorityCheck().check(player, priorityAsks, out, considered, session.stats());
        return out;
    }

    /**
     * Planning decision 6 (12-01): a stop whose only actions are exception mana abilities (besides pass) is skipped when
     * the stack is empty and nothing public reacts to their side effects ({@link SideEffectReactions}).
     */
    private boolean exceptionStopSkipped(List<SpellAbility> manaAbilities) {
        if (!player.getGame().getStack().isEmpty()) {
            return false;
        }
        Set<SideEffectReactions.Effect> effects = java.util.EnumSet.noneOf(SideEffectReactions.Effect.class);
        manaAbilities.forEach(ma -> effects.addAll(SideEffectReactions.effects(ma)));
        return SideEffectReactions.reactors(player, effects).isEmpty();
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
                session.stats().note("chooseSpellAbilityToPlay: repeated action left out: " + sa.getHostCard().getName());
                continue;
            }
            if (!same.isEmpty()) {
                session.stats().note("chooseSpellAbilityToPlay: two actions under one candidate, different costs: "
                    + sa.getHostCard().getName() + " (" + same.get(0).getPayCosts() + " / " + sa.getPayCosts() + ")");
            }
            same.add(sa);
            out.add(sa);
        }
        return out;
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

    /**
     * Whether more mana could pay for {@code sa} (a potential cast). Forge AI's cost check counts the X and the targets
     * already on the ability (a target's ward), and Forge AI leaves the X and targets it weighed a spell with there;
     * only a seat whose answers come from Forge AI (the shadow) has them, so the check runs without them (as the real
     * game's ability has none) and puts them back.
     */
    private boolean payableWithMoreMana(SpellAbility sa) {
        SpellAbility root = sa.getRootAbility();
        Integer x = root.getXManaCostPaid();
        Map<SpellAbility, forge.game.spellability.TargetChoices> targets = new java.util.IdentityHashMap<>();
        for (SpellAbility part = root; part != null; part = part.getSubAbility()) {
            if (part.getTargets() != null && !part.getTargets().isEmpty()) {
                targets.put(part, part.getTargets());
                part.resetTargets();
            }
        }
        root.setXManaCostPaid(null);
        // and with no mana source held back for a later spell (ComputerUtilMana.isManaSourceReserved: Forge AI's own
        // memory, which only a seat whose answers come from Forge AI fills)
        forge.ai.AiCardMemory memory = getAi().getCardMemory();
        Map<forge.ai.AiCardMemory.MemorySet, List<Card>> held = new java.util.EnumMap<>(forge.ai.AiCardMemory.MemorySet.class);
        for (forge.ai.AiCardMemory.MemorySet m : HELD_MANA) {
            java.util.Set<Card> cards = forge.ai.AiCardMemory.getMemorySet(player, m);
            if (cards != null && !cards.isEmpty()) {
                held.put(m, new ArrayList<>(cards));
                memory.clearMemorySet(m);
            }
        }
        try {
            return ComputerUtilCost.canPayCost(sa, player, false);
        } finally {
            root.setXManaCostPaid(x);
            targets.forEach(SpellAbility::setTargets);
            held.forEach((m, cards) -> cards.forEach(c -> memory.rememberCard(c, m)));
        }
    }

    private static final forge.ai.AiCardMemory.MemorySet[] HELD_MANA = {
        forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_MAIN2, forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_DECLBLK,
        forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_ENEMY_DECLBLK,
        forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_NEXT_SPELL};

    /**
     * Runs Forge AI's logic for a part of a cast in progress with the X the cast announced kept: Forge AI sets X on
     * the ability while it weighs it (ComputerUtilCost.setMaxXValue), which would change the announced X of the shadow's
     * cast (Kozilek's Command announced X=0 and was paid as X=5) where the real game's cast, answered by agent-core,
     * keeps it.
     */
    private static <T> T keepingX(SpellAbility root, java.util.function.Supplier<T> forgeAi) {
        Integer x = root.getXManaCostPaid();
        try {
            return forgeAi.get();
        } finally {
            root.setXManaCostPaid(x);
        }
    }

    private PotentialCast potentialCast(SpellAbility sa) {
        PotentialCast.Builder p = PotentialCast.newBuilder().setSourceId(session.ids().idOf(sa.getHostCard()));
        if (sa.isSpell()) {
            p.setSpell(session.keys().spellKey(sa));
        } else {
            AbilityKey k = session.keys().abilityKey(sa);
            if (k != null) {
                p.setAbility(k);
            }
        }
        return p.build();
    }

    private Candidate candidate(SpellAbility sa) {
        return candidateOf(session, sa);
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
                    return use.apply(sa);
                }
            } finally {
                sa.setActivatingPlayer(was);
            }
        }
        return null;
    }

    private String poolText() {
        StringBuilder b = new StringBuilder();
        for (forge.game.mana.Mana m : player.getManaPool()) {
            b.append(ObservationBuilder.colorLetter(m.getColor()));
        }
        return b.toString();
    }


    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        session.syncZones();
        List<SpellAbility> actions = legalActions();
        if (forcePass) {
            forcePass = false;
            session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        if (actions.isEmpty()) {
            clearPriorityRefusals();
            session.stats().autoPass();
            session.action(player, true, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        List<Candidate> candidates = new ArrayList<>();
        candidates.add(pass());
        for (SpellAbility sa : actions) {
            candidates.add(candidate(sa));
        }
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_PRIORITY, candidates, ONE, null, List.copyOf(priorityRejections)),
            () -> forgeAiPriority(actions, candidates), "chooseSpellAbilityToPlay");
        if (!asked.ok()) {
            session.record(asked, List.of(), "chooseSpellAbilityToPlay", true, asked.failure());
            clearPriorityRefusals();
            return super.chooseSpellAbilityToPlay();
        }
        int chosen = asked.response().getChosen(0);
        if (chosen == 0) {
            session.record(asked, List.of(chosen), "chooseSpellAbilityToPlay", false, null);
            clearPriorityRefusals();
            session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        if (overRepeatCap(candidates.get(chosen).toString())) {
            session.recordSafetyCap(asked, "chooseSpellAbilityToPlay", candidates.get(chosen));
            session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
            return null;
        }
        pendingPriority = asked;
        pendingChosen = chosen;
        List<SpellAbility> out = new ArrayList<>();
        out.add(actions.get(chosen - 1));
        return out;
    }

    /**
     * Forge AI's priority action as a candidate index: pass (0), the action itself when it is offered, or, when Forge AI
     * would cast or activate something the pool cannot pay for yet, the first offered mana ability of Forge AI's own
     * payment plan for it (this protocol activates mana as priority actions; Forge AI taps while it pays). Null when
     * neither is offered.
     */
    private List<Integer> forgeAiPriority(List<SpellAbility> actions, List<Candidate> candidates) {
        if (intentStillOn()) {
            SpellAbility intent = forgeAiIntent;
            List<Integer> r = priorityFor(intent, actions, candidates);
            if (r != null) {
                return r;
            }
            // the remembered action cannot go on (no source left that helps): Forge AI decides again
            session.stats().note("chooseSpellAbilityToPlay(shadow Forge AI): remembered action dropped: "
                + intent.getHostCard().getName() + " (pool " + poolText() + ")");
        }
        forgeAiIntent = null;
        List<SpellAbility> ai = forgeAiAction();
        if (ai == null || ai.isEmpty()) {
            return List.of(0);
        }
        rememberPlan(ai.get(0));
        List<Integer> r = priorityFor(ai.get(0), actions, candidates);
        if (r == null) {
            // Forge AI's action cannot be played from what is offered (its castability check counts what this seat
            // cannot use now: a source it would fetch first, restricted mana, an alternative cost): in Forge its
            // attempt fails and the seat goes on; here it passes (an intended delegation, counted)
            session.stats().note("chooseSpellAbilityToPlay(shadow Forge AI): unplayable action, passes: "
                + ai.get(0).getHostCard().getName());
            session.substituted("unplayable action: " + ai.get(0).getHostCard().getName());
            return List.of(0);
        }
        return r;
    }

    /** Forge AI's action {@code want} as a candidate index (the action, or mana for it), or null. */
    private List<Integer> priorityFor(SpellAbility want, List<SpellAbility> actions, List<Candidate> candidates) {
        session.delegationDetail("Forge AI wants " + want + " [" + want.getApi() + ", cost " + want.getPayCosts() + "]");
        for (int i = 0; i < actions.size(); i++) {
            if (actions.get(i) == want) {
                forgeAiIntent = null;
                return List.of(i + 1);
            }
        }
        Candidate c = candidate(want);
        int same = candidates.indexOf(c);
        if (same > 0) {
            forgeAiIntent = null;
            return List.of(same);
        }
        // what the action still needs: its cost (X as Forge AI planned it, cost changes applied) less the pool mana it
        // can use (a priority mana activation adds to the pool; the spell is offered once the pool pays)
        // a spell's mana cost is not among its pay costs' parts until it is cast: Forge AI's own cost computation
        // (the mana cost for this ability, X as its play logic set it, cost changes)
        ManaCostBeingPaid cost;
        try {
            cost = ComputerUtilMana.calculateManaCost(want.getPayCosts(), want, player, true, 0, false);
        } catch (RuntimeException e) {
            cost = new ManaCostBeingPaid(ManaCost.ZERO);
        }
        for (forge.game.mana.Mana m : com.google.common.collect.Lists.newArrayList(player.getManaPool())) {
            if (!cost.isPaid() && m.meetsManaRestrictions(want) && cost.isNeeded(m, player.getManaPool())) {
                cost.payMana(m, player.getManaPool()); // the cost only (the pool keeps its mana)
            }
        }
        if (cost.isPaid()) {
            forgeAiIntent = null;
            return null; // the pool pays it and the action is not offered: nothing to map it to
        }
        // Forge AI's own sources for the rest first, each with an ability that makes a color the rest needs
        // (Forge pays the cost object it plans with: it gets a copy)
        CardCollection sources = ComputerUtilMana.getManaSourcesToPayCost(new ManaCostBeingPaid(cost), want, player, false);
        if (sources != null) {
            for (Card src : sources) {
                int i = bestManaAbility(session.ids().idOf(src), want, cost, actions, candidates);
                if (i > 0) {
                    // Forge AI pays for the action it chose, as it does when it taps while paying: the next priority
                    // asks go on paying for it (asking again with mana floating could choose something else)
                    rememberIntent(want);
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
                            rememberIntent(want);
                            return List.of(i);
                        }
                    }
                }
            }
        }
        // no planned source is offered (Forge AI's plan can come back empty for a part-paid cost): the sources in Forge
        // AI's own order of use (lands without drawbacks first; creatures, sacrifices and costs last)
        for (Card src : ComputerUtilMana.getAvailableManaSources(player, false)) {
            int i = bestManaAbility(session.ids().idOf(src), want, cost, actions, candidates);
            if (i > 0) {
                rememberIntent(want);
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
                session.stats().note("chooseSpellAbilityToPlay(shadow Forge AI): mana from a source outside Forge AI's plan");
                rememberIntent(want);
                return List.of(best > 0 ? best : i);
            }
        }
        forgeAiIntent = null;
        return null;
    }

    // Forge AI's plan for the action it chose: it sets targets, modes and X while it weighs the action; the play path
    // asks for them again (and resets them first), so the delegated answers take them from here
    private SpellAbility planned;
    private final Map<SpellAbility, List<GameObject>> plannedTargets = new java.util.IdentityHashMap<>();
    private List<AbilitySub> plannedModes;
    private Integer plannedX;

    private void rememberPlan(SpellAbility want) {
        planned = want;
        plannedTargets.clear();
        for (SpellAbility part = want; part != null; part = part.getSubAbility()) {
            if (part.usesTargeting() && !part.getTargets().isEmpty()) {
                plannedTargets.put(part, new ArrayList<>(part.getTargets()));
            }
        }
        plannedModes = want.getChosenList() == null ? null : new ArrayList<>(want.getChosenList());
        plannedX = want.getXManaCostPaid();
    }

    /** Forge AI's planned targets of {@code s} when it is a part of the planned action and they are offered. */
    private List<GameObject> plannedTargetsOf(SpellAbility s, List<GameObject> options, int min, int max) {
        if (planned == null || s.getRootAbility() != planned.getRootAbility()) {
            return null;
        }
        List<GameObject> t = plannedTargets.get(s);
        return t != null && t.size() >= min && t.size() <= max && options.containsAll(t) ? t : null;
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

    /** The action Forge AI chose and is making mana for (priority actions in the same window). */
    private SpellAbility forgeAiIntent;
    private int intentTurn;
    private forge.game.phase.PhaseType intentPhase;
    private int intentStack;
    private forge.game.zone.ZoneType intentZone;

    private void rememberIntent(SpellAbility want) {
        forgeAiIntent = want;
        intentTurn = game().getPhaseHandler().getTurn();
        intentPhase = game().getPhaseHandler().getPhase();
        intentStack = game().getStack().size();
        intentZone = want.getHostCard().getZone() == null ? null : want.getHostCard().getZone().getZoneType();
    }

    /** Whether the remembered action is still the one being paid for: same window, its card where it was. */
    private boolean intentStillOn() {
        if (forgeAiIntent == null) {
            return false;
        }
        Card host = game().getCardState(forgeAiIntent.getHostCard());
        return intentTurn == game().getPhaseHandler().getTurn() && intentPhase == game().getPhaseHandler().getPhase()
            && intentStack == game().getStack().size() && host != null && host.getZone() != null
            && host.getZone().getZoneType() == intentZone;
    }

    private forge.game.Game game() {
        return player.getGame();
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

    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        ForgeGameSession.Asked asked = pendingPriority;
        int chosen = pendingChosen;
        pendingPriority = null;
        if (asked == null || sa.isLandAbility()) {
            if (asked != null) {
                session.record(asked, List.of(chosen), "chooseSpellAbilityToPlay", false, null);
                clearPriorityRefusals();
            }
            return super.playChosenSpellAbility(sa); // a land, or Forge AI's choice after a fallback
        }
        session.beginAction();
        try {
            if (PlaySpellAbility.playSpellAbility(this, player, sa)) {
                session.record(asked, List.of(chosen), "chooseSpellAbilityToPlay", false, null);
                clearPriorityRefusals();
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
            if (priorityRejections.size() + 1 >= MAX_REJECTIONS) {
                session.record(asked, List.of(), "chooseSpellAbilityToPlay", true, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
                clearPriorityRefusals();
                forcePass = true;
            } else {
                session.recordRejected(asked, "chooseSpellAbilityToPlay", reason, DecisionStats.RejectionKind.MISSING_CONSTRAINT);
                priorityRejections.add(Rejection.newBuilder().setDecisionId(asked.request().getDecisionId())
                    .addChosen(chosen).setReason(reason).build());
            }
            return false;
        } finally {
            session.endAction();
        }
    }

    // ---- asking agent-core ----

    /** Asks agent-core; when it gives no usable answer, records the unintended fallback and returns null. */
    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx) {
        return decide(type, method, candidates, c, ctx, null, null);
    }

    /**
     * {@code forgeAi}: Forge AI's answer to this decision as candidate indices, used when the client delegates the
     * decision to Forge AI (the shadow game's Forge AI: {@link DelegatingClient}); null: not mappable here.
     */
    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx, java.util.function.Supplier<List<Integer>> forgeAi) {
        return decide(type, method, candidates, c, ctx, null, forgeAi);
    }

    /** {@code bundle}: the request is a step of a step bundle (Q18). */
    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx, ForgeGameSession.Bundle bundle) {
        return decide(type, method, candidates, c, ctx, bundle, null);
    }

    List<Integer> decide(DecisionType type, String method, List<Candidate> candidates, SelectionConstraints c,
                         DecisionContext ctx, ForgeGameSession.Bundle bundle, java.util.function.Supplier<List<Integer>> forgeAi) {
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, type, candidates, c, ctx, List.of(), bundle), forgeAi, method);
        if (!asked.ok()) {
            session.record(asked, List.of(), method, true, asked.failure());
            return null;
        }
        session.record(asked, asked.response().getChosenList(), method, false, null);
        return asked.response().getChosenList();
    }

    // ---- delegation to Forge AI: its answer as candidate indices (phase 2 shadow Forge AI policy, reused by phase 3) ----

    /** Indices of the answer's elements in {@code options} (the same object, else an equal one); null when one is missing. */
    static List<Integer> indicesOf(List<?> options, java.util.Collection<?> answer) {
        if (answer == null) {
            return List.of();
        }
        List<Integer> out = new ArrayList<>();
        for (Object a : answer) {
            int found = -1;
            for (int k = 0; k < options.size() && found < 0; k++) {
                if (options.get(k) == a && !out.contains(k)) {
                    found = k;
                }
            }
            for (int k = 0; k < options.size() && found < 0; k++) {
                if (java.util.Objects.equals(options.get(k), a) && !out.contains(k)) {
                    found = k;
                }
            }
            if (found < 0) {
                return null;
            }
            out.add(found);
        }
        return out;
    }

    /** A single answer as a list (none: empty). */
    static <T> List<T> one(T answer) {
        return answer == null ? List.of() : List.of(answer);
    }

    /**
     * Forge's own pick of pool mana for the next payment step: the first group that can pay the most demanding unpaid
     * shard (Forge pays the most difficult shards first); the first candidate otherwise.
     */
    private int forgePoolPick(ManaCostBeingPaid toPay, List<List<Mana>> groups, int candidates) {
        List<forge.card.mana.ManaCostShard> shards = new ArrayList<>(toPay.getUnpaidShards());
        java.util.Collections.sort(shards);
        // restricted mana first (it pays only some spells: Eldrazi Temple's), as Forge's payment spends it where it can
        for (boolean restrictedPass : new boolean[] {true, false}) {
            for (forge.card.mana.ManaCostShard shard : shards) {
                for (int g = 0; g < groups.size(); g++) {
                    Mana m = groups.get(g).get(0);
                    boolean restricted = m.getManaAbility() != null && m.getManaAbility().getManaRestrictions() != null
                        && !m.getManaAbility().getManaRestrictions().isEmpty();
                    if (restricted == restrictedPass && shard.canBePaidWithManaOfColor(m.getColor())) {
                        return g;
                    }
                }
            }
        }
        return candidates > 0 ? 0 : -1;
    }

    /**
     * Pool mana groups merged where the seat sees the same mana: ManaPayments groups by Forge's source card, but two
     * sources that are gone (two sacrificed Eldrazi Spawn) both show as source 0, which made two identical candidates
     * (audit 2026-11-29, S1). Groups keep their first appearance's place.
     */
    private List<List<Mana>> sameCandidateGroups(List<List<Mana>> groups) {
        Map<magicdosa.protocol.v1.PoolMana, List<Mana>> merged = new java.util.LinkedHashMap<>();
        for (List<Mana> g : groups) {
            magicdosa.protocol.v1.PoolMana shown = observations().poolMana(g.get(0));
            merged.computeIfAbsent(shown, k -> new ArrayList<>()).addAll(g);
        }
        return new ArrayList<>(merged.values());
    }

    /** The index of a single answer in {@code options}; null when it is not there (or no answer). */
    static List<Integer> indexOf(List<?> options, Object answer) {
        return answer == null ? null : indicesOf(options, List.of(answer));
    }

    /** The index of the option holding the same elements as {@code answer} (optional cost combinations). */
    static List<Integer> sameElements(List<? extends java.util.Collection<?>> options, java.util.Collection<?> answer) {
        java.util.Collection<?> a = answer == null ? List.of() : answer;
        for (int k = 0; k < options.size(); k++) {
            if (options.get(k).size() == a.size() && options.get(k).containsAll(a)) {
                return List.of(k);
            }
        }
        return null;
    }

    private static SelectionConstraints between(int min, int max) {
        return SelectionConstraints.newBuilder().setMin(min).setMax(max).build();
    }

    /** An option naming a spell or ability: its source and key (protocol 25, audit B4). */
    private Candidate option(int index, String label, SpellAbility sa) {
        OptionCandidate.Builder o = option(index, label).getOption().toBuilder();
        if (sa != null && sa.getHostCard() != null) {
            o.setSourceId(session.ids().idOf(sa.getHostCard()));
            if (sa.isSpell()) {
                o.setSpell(session.keys().spellKey(sa));
            } else {
                AbilityKey k = session.keys().abilityKey(sa);
                if (k != null) {
                    o.setAbility(k);
                }
            }
        }
        return Candidate.newBuilder().setOption(o).build();
    }

    /** An option with typed content (protocol 25, audit B4). */
    private static Candidate option(int index, String label, java.util.function.Consumer<OptionCandidate.Builder> typed) {
        OptionCandidate.Builder o = option(index, label).getOption().toBuilder();
        typed.accept(o);
        return Candidate.newBuilder().setOption(o).build();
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

    private static Candidate option(int index, String label) {
        // engine text names cards with Forge's own card number, "Name (45)": not part of the label (the number
        // differs between two games of the same state, e.g. a shadow game)
        return Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(index)
            .setLabel(label.replaceAll(" \\(\\d+\\)", ""))).build();
    }

    /** What a decision made while casting or paying is about (601.2 order: modes, X and costs, targets, payment). */
    DecisionContext.Builder context(SpellAbility sa) {
        DecisionContext.Builder b = DecisionContext.newBuilder();
        if (sa == null) {
            return b;
        }
        b.setSourceId(session.ids().idOf(sa.getHostCard()));
        if (sa.getHostCard().getName().isEmpty()) {
            return b; // Forge's placeholder ability for a choice no card makes (e.g. combat): no key
        }
        SpellAbility root = sa.getRootAbility(); // a resolving sub-ability is named by the spell or ability it belongs to
        if (root.isSpell()) {
            b.setSpell(session.keys().spellKey(root));
        } else {
            // a replacement effect's own ability (a shock land's "enters tapped" unless its life is paid) has only its
            // stack wording: it is named by the replacement effect's paragraph
            AbilityKey k = root.isReplacementAbility() && root.getReplacementEffect() != null
                ? session.keys().abilityKey(root.getReplacementEffect()) : session.keys().abilityKey(root);
            if (k != null) {
                b.setAbility(k);
            }
        }
        b.addAllTargets(session.targets(sa));
        b.addAllModes(session.modes(sa)); // protocol 25
        if (sa.getXManaCostPaid() != null) {
            b.setX(sa.getXManaCostPaid());
        }
        for (Mana m : sa.getPayingMana()) {
            b.addPaid(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
        }
        return b;
    }

    // ---- costs (2026-11-06: costs are paid from the pool; the cards a cost uses are chosen by agent-core) ----

    /** Cards for a non-mana cost, asked by {@link AgentCostDecision}; null when agent-core gave no usable answer. */
    List<Card> chooseCostCards(String costPart, CardCollectionView options, int amount, SpellAbility sa) {
        return chooseCostCards(costPart, options, amount, sa, null);
    }

    List<Card> chooseCostCards(String costPart, CardCollectionView options, int amount, SpellAbility sa,
                               java.util.function.Supplier<? extends java.util.Collection<Card>> forgeAiCards) {
        List<Card> cards = byEntityId(options);
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : cards) {
            candidates.add(Candidate.newBuilder().setCardId(session.ids().idOf(c)).build());
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, "cost:" + costPart, candidates,
            between(amount, amount), context(sa).setEnginePrompt(costPart).build(),
            () -> forgeAiCards == null ? null : indicesOf(cards, forgeAiCards.get()));
        if (chosen == null) {
            return null;
        }
        List<Card> out = new ArrayList<>();
        chosen.forEach(i -> out.add(cards.get(i)));
        return out;
    }

    void costDelegated(String costPart) {
        session.delegated(player, "cost:" + costPart, DecisionType.DECISION_TYPE_CHOOSE_CARDS, null);
    }

    @Override
    public CostDecisionMakerBase getCostDecisionMaker(Player p, SpellAbility ability, boolean effect, String prompt) {
        return new AgentCostDecision(this, p, ability, effect);
    }

    // ---- the order cost reductions apply in (601.2f; 2026-11-10 decision) ----

    /** Set while Forge adjusts the mana cost of a real payment (PlaySpellAbility.payManaCost, before the payment). */
    private boolean realCostAdjust;
    /** The order the reductions of the current real payment apply in; null when no order was planned. */
    private List<StaticAbility> costOrderPlan;
    /** While probing the final cost of one apply order: the order, and the reductions the first call listed. */
    private List<StaticAbility> probeOrder;
    private List<StaticAbility> probeSeen;

    /**
     * Cost increases apply first; the player orders the reductions (601.2f). Calls outside a real payment (castability
     * and look-ahead checks, Forge's test payments, Forge AI's estimates) only compute a cost: answered with Forge AI's
     * pick, neither a decision nor a delegation, counted. In a real payment the order was planned beforehand
     * ({@link #planCostOrder}).
     */
    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possible) {
        if (probeOrder != null) {
            if (probeSeen == null) {
                probeSeen = new ArrayList<>(possible);
            }
            for (StaticAbility s : probeOrder) {
                if (possible.contains(s)) {
                    return s;
                }
            }
            return possible.get(0);
        }
        if (!realCostAdjust || checkingCosts) {
            session.stats().costOrderComputations++;
            return possible.get(0); // Forge AI's own pick (PlayerControllerAi: the first)
        }
        session.stats().costOrderRealCalls++;
        if (possible.size() == 1) {
            return possible.get(0);
        }
        if (costOrderPlan != null) {
            for (StaticAbility s : costOrderPlan) {
                if (possible.contains(s)) {
                    return s;
                }
            }
        }
        // not foreseen by the plan (should not happen): Forge AI orders, recorded as an intended delegation
        session.delegated(player, "chooseSingleStaticAbility(unplanned)", DecisionType.DECISION_TYPE_CHOOSE_OPTION, null);
        return possible.get(0); // Forge AI's pick
    }

    /**
     * Before a real payment: the final mana cost of every order the reductions can apply in (Forge's own cost
     * adjustment in test mode, the order scripted here). One reduction, or all orders with the same final cost: no
     * choice. Different final costs: CHOOSE_OPTION over the distinct final costs (orders with the same result are one
     * candidate); Forge is then answered with an order that gives the chosen cost.
     */
    private void planCostOrder(ManaCost realCost, CostPartMana mc, SpellAbility ability, boolean effect) {
        costOrderPlan = null;
        if (effect) {
            return; // Forge applies no reductions to a cost paid while resolving
        }
        List<StaticAbility> all = probe(realCost, mc, ability, List.of());
        if (all == null || all.size() < 2) {
            return;
        }
        session.stats().costOrderMulti++;
        if (all.size() > 6) {
            costOrderPlan = null; // 720+ orders: not planned (none in the decks); Forge AI orders, recorded
            return;
        }
        Map<String, List<StaticAbility>> byCost = new java.util.LinkedHashMap<>();
        for (List<StaticAbility> order : permutations(all)) {
            String cost = finalCost(realCost, mc, ability, order);
            byCost.putIfAbsent(cost, order);
        }
        List<String> costs = new ArrayList<>(byCost.keySet());
        if (costs.size() == 1) {
            costOrderPlan = byCost.get(costs.get(0));
            return;
        }
        session.stats().costOrderDiffered++;
        session.stats().note("cost change order changes the cost: " + ability.getHostCard().getName() + " " + costs);
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < costs.size(); i++) {
            candidates.add(option(i, costs.get(i)));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSingleStaticAbility", candidates, ONE,
            context(ability).setEnginePrompt("cost change order: final cost").build(),
            () -> List.of(0) /* Forge applies the reductions in its own order: the first one listed */);
        costOrderPlan = chosen == null ? null : byCost.get(costs.get(chosen.get(0)));
    }

    /** Runs Forge's cost adjustment in test mode with the reductions applied in {@code order}; the reductions seen. */
    private List<StaticAbility> probe(ManaCost realCost, CostPartMana mc, SpellAbility ability, List<StaticAbility> order) {
        probeOrder = order;
        probeSeen = null;
        boolean wasChecking = checkingCosts;
        checkingCosts = true;
        try {
            forge.game.cost.CostAdjustment.adjust(toPayLike(realCost, mc, ability), ability, player, new CardCollection(),
                true, false);
            return probeSeen;
        } finally {
            probeOrder = null;
            checkingCosts = wasChecking;
        }
    }

    private String finalCost(ManaCost realCost, CostPartMana mc, SpellAbility ability, List<StaticAbility> order) {
        probeOrder = order;
        probeSeen = null;
        boolean wasChecking = checkingCosts;
        checkingCosts = true;
        try {
            ManaCostBeingPaid m = toPayLike(realCost, mc, ability);
            forge.game.cost.CostAdjustment.adjust(m, ability, player, new CardCollection(), true, false);
            return m.toString();
        } finally {
            probeOrder = null;
            checkingCosts = wasChecking;
        }
    }

    /** The cost PlaySpellAbility.payManaCost adjusts: the real cost with the announced or computed X. */
    private static ManaCostBeingPaid toPayLike(ManaCost realCost, CostPartMana mc, SpellAbility ability) {
        ManaCostBeingPaid toPay = new ManaCostBeingPaid(realCost);
        String xInCard = ability.getParamOrDefault("XAlternative", ability.getSVar("X"));
        if (mc != null && mc.getAmountOfX() > 0 && !"Count$xPaid".equals(xInCard)) {
            toPay.setXManaCostPaid(AbilityUtils.calculateAmount(ability.getHostCard(), xInCard, ability), ability.getXColor());
        } else if (ability.getXManaCostPaid() != null) {
            toPay.setXManaCostPaid(ability.getXManaCostPaid(), ability.getXColor());
        }
        return toPay;
    }

    private static List<List<StaticAbility>> permutations(List<StaticAbility> items) {
        List<List<StaticAbility>> out = new ArrayList<>();
        if (items.size() <= 1) {
            out.add(new ArrayList<>(items));
            return out;
        }
        for (int i = 0; i < items.size(); i++) {
            List<StaticAbility> rest = new ArrayList<>(items);
            StaticAbility first = rest.remove(i);
            for (List<StaticAbility> p : permutations(rest)) {
                p.add(0, first);
                out.add(p);
            }
        }
        return out;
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
        planCostOrder(toPay, costPartMana, sa, effect);
        realCostAdjust = true; // until applyManaToCost starts: Forge adjusts the cost of this payment in between
        try {
            return PlaySpellAbility.payManaCost(this, toPay, costPartMana, sa, player, prompt, matrix, effect);
        } finally {
            realCostAdjust = false;
            costOrderPlan = null;
        }
    }

    /** One step of a payment (mana payment A′): pool mana, a kind of mana source with the colour it makes, or 2 life. */
    private record PayOption(List<Mana> pool, List<ManaSources.Source> sources, List<Integer> units, boolean life,
                             String costAfter) {
        ManaSources.Source first() {
            return sources.get(0);
        }

        /** The colour of the first unit (the ability that makes it is the one activated). */
        int color() {
            return units.get(0);
        }
    }

    /**
     * Pays {@code toPay} one step at a time (Q6; mana payment A′, 2026-12-01 directive, docs/mana-payment.md). Each step
     * offers the pool mana, the kinds of mana source and Phyrexian life that leave a cost the rest can still pay
     * ({@link ManaSources}); a source is activated while paying (601.2g) and its mana pays at once. A step with one
     * candidate is made without asking. A cost paid while something resolves (605.3a: "unless its controller pays",
     * ward) is first asked "pay or not" (CHOOSE_OPTION, planning decision 8), then paid with the same steps.
     */
    @Override
    public boolean applyManaToCost(ManaCostBeingPaid toPay, SpellAbility ability, String prompt,
                                   ManaConversionMatrix matrix, boolean effect) {
        realCostAdjust = false; // the cost is adjusted; what follows is the payment itself
        player.pushPaidForSA(ability);
        ability.setManaCostBeingPaid(toPay);
        int lifeToPay = 0;
        ForgeGameSession.Bundle bundle = new ForgeGameSession.Bundle();
        boolean completed = false;
        List<Card> forgeAiPlan = null;
        List<Long> paidSources = new ArrayList<>();
        int lifePaidBySources = 0;
        int refusals = 0;
        try {
            boolean decided = unlessCostDecided;
            unlessCostDecided = false;
            if (effect && !toPay.isPaid() && !decided) {
                // 605.3a (planning decision 8, 12-01): "pay or not" is its own decision, asked only when the cost can be
                // paid; the sources are then chosen with the same steps as while casting
                int budget = ManaSources.lifeBudget(player, ability, true);
                if (payOptions(toPay, ability, budget).isEmpty()) {
                    completed = true;
                    return false; // nothing can pay it: not paid, nothing asked
                }
                List<Integer> pay = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "payOrNot",
                    List.of(option(0, "do not pay"), option(1, "pay")), ONE,
                    context(ability).setManaCost(toPay.toString()).setEnginePrompt(prompt == null ? "pay" : prompt).build(),
                    () -> List.of(1) /* Forge AI pays a cost it can pay (ComputerUtilMana.payManaCost while resolving) */);
                if (pay == null) {
                    return ComputerUtilMana.payManaCost(toPay, ability, player, effect);
                }
                if (pay.get(0) == 0) {
                    completed = true;
                    return false;
                }
            }
            while (!toPay.isPaid()) {
                int budget = ManaSources.lifeBudget(player, ability, effect) - lifeToPay;
                List<PayOption> options = payOptions(toPay, ability, budget);
                if (options.isEmpty()) {
                    if (!effect) {
                        StringBuilder why = new StringBuilder();
                        for (Mana m : player.getManaPool()) {
                            why.append(" ").append(ObservationBuilder.colorLetter(m.getColor()));
                        }
                        session.stats().note("cannot pay " + toPay + " for " + ability.getHostCard().getName() + " ("
                            + ability.getClass().getSimpleName() + "), pool" + why);
                    }
                    // during resolution nothing left can pay: the cost is not paid (the bundle ends by its rule); while
                    // casting the castability check rules this out, so a bundle ending here was cut short
                    completed = effect;
                    return false;
                }
                PayOption pick;
                if (options.size() == 1) {
                    pick = options.get(0); // one possible step: not asked
                } else {
                    List<Candidate> candidates = new ArrayList<>();
                    for (PayOption o : options) {
                        candidates.add(payCandidate(o));
                    }
                    if (forgeAiPlan == null) {
                        forgeAiPlan = forgeAiPaymentPlan(toPay, ability, effect);
                    }
                    List<Card> plan = forgeAiPlan;
                    List<Integer> chosen = decide(DecisionType.DECISION_TYPE_MANA_PAYMENT, "applyManaToCost", candidates, ONE,
                        context(ability).setManaCost(toPay.toString()).addAllPaidSourceIds(paidSources)
                            .setPaidManaUnits(ability.getPayingMana().size()).setPaidLife(lifeToPay + lifePaidBySources)
                            .setEnginePrompt(prompt == null ? "" : prompt).build(),
                        bundle, () -> List.of(forgeAiPaymentStep(toPay, options, plan)));
                    if (chosen == null) {
                        return ComputerUtilMana.payManaCost(toPay, ability, player, effect);
                    }
                    pick = options.get(chosen.get(0));
                }
                // the source of a chosen kind, decided once for the step (sourceInKind may answer only its first call:
                // a search copy's recorded card; audit-adapter G1)
                ManaSources.Source source = pick.life() || pick.pool() != null ? null : activated(pick);
                if (pick.life()) {
                    toPay.payPhyrexian();
                    ability.setSpendPhyrexianMana(true);
                    lifeToPay += 2;
                } else if (pick.pool() != null) {
                    Mana m = pick.pool().get(0);
                    payWith(toPay, ability, m);
                    noteSource(paidSources, m.getSourceCard());
                } else if (activateWhilePaying(toPay, ability, source, pick.units())) {
                    noteSource(paidSources, source.card);
                    lifePaidBySources += source.useFor(pick.color()).life;
                } else {
                    // Forge refused the activation the check allowed: counted as a refusal (target 0), asked again
                    session.stats().rejected("applyManaToCost", DecisionType.DECISION_TYPE_MANA_PAYMENT,
                        DecisionStats.RejectionKind.MISSING_CONSTRAINT);
                    session.stats().note("mana payment: source activation refused: " + source.card.getName());
                    if (++refusals >= MAX_REJECTIONS) {
                        return ComputerUtilMana.payManaCost(toPay, ability, player, effect);
                    }
                }
            }
            if (lifeToPay > 0) {
                player.payLife(lifeToPay, ability, effect);
            }
            completed = true;
            return true;
        } finally {
            session.endBundle(bundle, completed);
            ability.setManaCostBeingPaid(null);
            player.popPaidForSA();
        }
    }

    /** The source of a chosen kind that is activated: the one {@link #sourceInKind} names, else the kind's first. */
    private ManaSources.Source activated(PayOption pick) {
        List<Card> cards = new ArrayList<>();
        for (ManaSources.Source u : pick.sources()) {
            cards.add(u.card);
        }
        Card c = sourceInKind(cards);
        if (c != null) {
            for (ManaSources.Source u : pick.sources()) {
                if (u.card == c) {
                    return u;
                }
            }
        }
        return pick.first();
    }

    /**
     * Which card of a chosen kind of mana source (its cards in entity ID order) is tapped; null: the first. The sources
     * of a kind leave the same state, so the decision layer taps the first; a search copy replaying a recorded payment
     * taps the card the real game tapped, since its own entity IDs may order the kind otherwise (audit G8 (b)).
     */
    protected Card sourceInKind(List<Card> kind) {
        return null;
    }

    private void noteSource(List<Long> paid, Card source) {
        long id = source == null ? 0 : session.ids().idOf(source);
        if (id != 0 && !paid.contains(id)) {
            paid.add(id);
        }
    }

    /**
     * Outer payments a nested payment is made inside (decision 2, point 3): a filter's own cost is paid while the filter
     * is activated for an outer payment, so the nested steps are judged together with what the outer payments still need
     * (their phases), and the filters being activated are no sources (no self-payment, no loop between two filters).
     */
    private final java.util.ArrayDeque<ManaSources.Phase> outerPhases = new java.util.ArrayDeque<>();
    private final java.util.Set<Card> activating = new java.util.HashSet<>();

    /** The outer phases, innermost first. */
    private List<ManaSources.Phase> later() {
        return new ArrayList<>(outerPhases);
    }

    /** Whether, after this step, {@code after} (and the outer payments) can still be paid. */
    private boolean restPayable(ManaCostBeingPaid after, SpellAbility ability, List<Mana> spent, List<Integer> extra,
                                List<ManaSources.Use> uses, int life) {
        return ManaSources.payablePhased(player, ManaSources.needs(after, player.getManaPool()), ability, spent, extra,
            uses, life, later());
    }

    /**
     * The steps that leave a payable rest: pool mana groups (as the seat tells them apart), each kind of mana source
     * (docs/mana-payment.md: sources that leave the same state are one kind; exceptions never merge with ordinary
     * sources), and Phyrexian life. Inside a nested payment (a filter's own cost) the outer payments' needs count too.
     */
    private List<PayOption> payOptions(ManaCostBeingPaid toPay, SpellAbility ability, int budget) {
        ManaPool pool = player.getManaPool();
        List<ManaSources.Use> uses;
        boolean was = checkingCosts;
        checkingCosts = true;
        try {
            uses = new ArrayList<>(ManaSources.uses(player, ability));
        } finally {
            checkingCosts = was;
        }
        uses.removeIf(u -> activating.contains(u.card));
        List<PayOption> out = new ArrayList<>();
        List<List<Mana>> payable = new ArrayList<>();
        for (List<Mana> g : ManaPayments.groups(ManaPayments.usable(player, toPay, ability)).values()) {
            ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
            if (after.payMana(g.get(0), pool) && restPayable(after, ability, List.of(g.get(0)), List.of(), uses, budget)) {
                payable.add(g);
            }
        }
        for (List<Mana> g : sameCandidateGroups(payable)) {
            ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
            after.payMana(g.get(0), pool);
            out.add(new PayOption(g, null, List.of(), false, after.isPaid() ? "" : after.toString()));
        }
        boolean tracks = ability.tracksManaSpent();
        Map<String, List<ManaSources.Source>> kinds = new java.util.LinkedHashMap<>();
        List<ManaSources.Source> sorted = ManaSources.sources(uses);
        sorted.sort(java.util.Comparator.comparingLong(u -> session.ids().idOf(u.card)));
        for (ManaSources.Source u : sorted) {
            kinds.computeIfAbsent(kindKey(u), k -> new ArrayList<>()).add(u);
        }
        for (List<ManaSources.Source> kind : kinds.values()) {
            ManaSources.Source u = kind.get(0);
            List<ManaSources.Use> rest = ManaSources.without(uses, u.card);
            for (List<Integer> units : paymentColors(u, toPay, ability, rest, budget, tracks)) {
                ManaCostBeingPaid after = afterUnits(toPay, units);
                out.add(new PayOption(null, kind, units, false, after.isPaid() ? "" : after.toString()));
            }
        }
        if (toPay.containsPhyrexianMana() && budget >= 2) {
            ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
            if (after.payPhyrexian() && restPayable(after, ability, List.of(), List.of(), uses, budget - 2)) {
                out.add(new PayOption(null, null, List.of(), true, after.isPaid() ? "" : after.toString()));
            }
        }
        return out;
    }

    /**
     * The colour seam of mana payment A′ (planning decision 2, settled 12-01; docs/mana-payment.md "Colour"): the colour
     * of each unit a source kind is offered with in this step, one list per candidate, each passing the check on the cost
     * Forge leaves after placing the units (a copy of the cost is paid, ai_payMana) and, for a filter, with its own cost
     * paid first from the other resources. Empty: the kind is not offered.
     * <ul>
     * <li>One unit: one colour, automatic (it pays a coloured symbol, then the one the fewest other sources make); every
     * usable colour for a spell whose effect counts the colours spent ({@code tracksManaSpent}).</li>
     * <li>Several units (Mystic Gate's two): when some unit is left over (a spare), every usable colour combination is
     * its own candidate (option (a)); when all are spent, one combination, automatic (most coloured symbols paid);
     * every combination for {@code tracksManaSpent}.</li>
     * </ul>
     */
    private List<List<Integer>> paymentColors(ManaSources.Source u, ManaCostBeingPaid toPay, SpellAbility ability,
                                              List<ManaSources.Use> rest, int budget, boolean tracks) {
        ManaPool pool = player.getManaPool();
        List<List<Integer>> usable = new ArrayList<>();
        List<int[]> rank = new ArrayList<>(); // {pays coloured symbols, scarcity, spare}
        for (ManaSources.Use by : u.uses) {
            if (by.life > budget) {
                continue;
            }
            for (List<Integer> units : combos(ManaSources.colorsOf(by.colors), by.amount)) {
                if (usable.contains(units) || u.useFor(units.get(0)) != by) {
                    continue;
                }
                ManaCostBeingPaid after = afterUnits(toPay, units);
                List<Integer> spare = spareUnits(toPay, units);
                if (spare.size() == units.size()) {
                    continue; // pays nothing here
                }
                boolean ok = by.input.isEmpty()
                    ? restPayable(after, ability, List.of(), spare, rest, budget - by.life)
                    // a filter: its own cost first from the other resources, then its spare units float for the rest
                    : ManaSources.payablePhased(player, by.input, ability, List.of(), List.of(), rest, budget - by.life,
                        concat(new ManaSources.Phase(spare, ManaSources.needs(after, pool)), later()));
                if (!ok) {
                    continue;
                }
                int colored = 0;
                int scarce = 0;
                for (int c : units) {
                    colored += toPay.needsColor((byte) c, pool) ? 1 : 0;
                    for (ManaSources.Use o : rest) {
                        scarce += (o.colors & c) != 0 ? 1 : 0;
                    }
                }
                usable.add(units);
                rank.add(new int[] {colored, scarce, spare.size()});
            }
        }
        if (usable.size() <= 1 || tracks) {
            return usable;
        }
        boolean anySpare = rank.stream().anyMatch(r -> r[2] > 0);
        if (anySpare && u.amount > 1) {
            return usable; // option (a): a spare unit's colour is the player's choice
        }
        int best = 0;
        for (int i = 1; i < usable.size(); i++) {
            int[] a = rank.get(i);
            int[] b = rank.get(best);
            if (a[0] > b[0] || a[0] == b[0] && a[1] < b[1]) {
                best = i;
            }
        }
        return List.of(usable.get(best));
    }

    private static List<ManaSources.Phase> concat(ManaSources.Phase first, List<ManaSources.Phase> more) {
        List<ManaSources.Phase> out = new ArrayList<>();
        out.add(first);
        out.addAll(more);
        return out;
    }

    /** Every multiset of {@code amount} colours from {@code colors}, as colour lists in WUBRGC order. */
    static List<List<Integer>> combos(List<Integer> colors, int amount) {
        List<List<Integer>> out = new ArrayList<>();
        combo(colors, 0, amount, new ArrayList<>(), out);
        return out;
    }

    private static void combo(List<Integer> colors, int from, int left, List<Integer> cur, List<List<Integer>> out) {
        if (left == 0) {
            out.add(List.copyOf(cur));
            return;
        }
        for (int i = from; i < colors.size(); i++) {
            cur.add(colors.get(i));
            combo(colors, i, left - 1, cur, out);
            cur.remove(cur.size() - 1);
        }
    }

    /** {@code toPay} after the units pay what they can, in order (Forge's own placement on a copy: ai_payMana). */
    private ManaCostBeingPaid afterUnits(ManaCostBeingPaid toPay, List<Integer> units) {
        ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
        for (int c : units) {
            if (!after.isPaid() && after.isAnyPartPayableWith((byte) c, player.getManaPool())) {
                after.ai_payMana(ManaSources.letter(c), player.getManaPool());
            }
        }
        return after;
    }

    /** The units the cost does not take (they float). */
    private List<Integer> spareUnits(ManaCostBeingPaid toPay, List<Integer> units) {
        ManaCostBeingPaid after = new ManaCostBeingPaid(toPay);
        List<Integer> spare = new ArrayList<>();
        for (int c : units) {
            if (!after.isPaid() && after.isAnyPartPayableWith((byte) c, player.getManaPool())
                    && after.ai_payMana(ManaSources.letter(c), player.getManaPool())) {
                continue;
            }
            spare.add(c);
        }
        return spare;
    }

    /**
     * The A′ kind of a source (docs/mana-payment.md): an exception (a mana ability that changes something else) by card
     * name and ability; a creature or a source with other abilities (tapping it changes what it can still do) by card
     * name; any other land by the colours it makes, the amount and its restrictions; always with the same observed
     * state (planning decision 4: sources the observation can tell apart are not merged).
     */
    private String kindKey(ManaSources.Source u) {
        // what it makes, its life and its own mana cost (a filter), and what the seat sees of it (planning decision 4)
        String made = u.colors + "x" + u.amount + "l" + u.life + "a" + u.uses.size() + "i" + u.uses.get(0).input
            + "|" + ManaSources.observedState(u.card);
        if (u.exception) {
            AbilityKey k = session.keys().abilityKey(u.uses.get(0).ability);
            return "exception|" + u.card.getName() + "|" + (k == null ? "" : com.google.protobuf.TextFormat.shortDebugString(k)) + "|" + made;
        }
        boolean plain = u.card.isLand() && !u.card.isCreature();
        if (plain) {
            for (SpellAbility other : u.card.getSpellAbilities()) {
                if (!other.isManaAbility() && !other.isLandAbility() && other.isAbility()) {
                    plain = false;
                }
            }
        }
        StringBuilder restriction = new StringBuilder();
        for (ManaSources.Use a : u.uses) {
            restriction.append(a.ability.getManaPart() == null ? "" : a.ability.getManaPart().getManaRestrictions()).append(';');
        }
        return (plain ? "land" : "named|" + u.card.getName()) + "|" + made + "|" + restriction;
    }

    private Candidate payCandidate(PayOption o) {
        Candidate.Builder c = Candidate.newBuilder();
        if (o.life()) {
            c.setPayLife(true);
        } else if (o.pool() != null) {
            c.setPoolMana(observations().poolMana(o.pool().get(0)).toBuilder().setAmount(o.pool().size()));
        } else {
            ManaSourceCandidate.Builder ms = ManaSourceCandidate.newBuilder();
            for (ManaSources.Source u : o.sources()) {
                ms.addSourceIds(session.ids().idOf(u.card));
            }
            ManaSources.Use by = o.first().useFor(o.color());
            AbilityKey k = session.keys().abilityKey(by.ability);
            if (k != null) {
                ms.setAbility(k);
            }
            Map<Integer, Integer> byColor = new java.util.TreeMap<>();
            o.units().forEach(u -> byColor.merge(u, 1, Integer::sum));
            byColor.forEach((col, n) -> ms.addProduced(ManaUnit.newBuilder().setColor(ManaSources.letter(col)).setAmount(n)));
            ms.setLife(by.life);
            c.setManaSource(ms);
        }
        return c.setCostAfter(o.costAfter()).setSpendsMana(!o.life()).build();
    }

    /** While a source is activated inside a payment: the colours of its units (its colour choice is not asked). */
    private List<Integer> paymentUnits = List.of();

    @Override
    protected boolean colourInPayment(SpellAbility sa) {
        return !paymentUnits.isEmpty() || sa != null && sa.isManaAbility();
    }

    /**
     * Activates {@code u} for the payment with the colours {@code units} chosen (as Forge's own payment input does:
     * express choice, play, then pay with what it made) and pays with its mana; the activation is one of the payment's
     * mana abilities, so a payment that is not made undoes it. A filter's own cost is paid inside the activation (a nested
     * payment), judged with what this payment still needs once the filter's units are placed.
     */
    private boolean activateWhilePaying(ManaCostBeingPaid toPay, SpellAbility ability, ManaSources.Source u, List<Integer> units) {
        ManaSources.Use by = u.useFor(units.get(0));
        SpellAbility ma = by.ability;
        ma.setActivatingPlayer(player);
        int mask = 0;
        for (int c : units) {
            mask |= c;
        }
        ma.setManaExpressChoice(forge.card.ColorSet.fromMask(mask & 31));
        List<Integer> outer = paymentUnits; // a filter's own cost is paid inside this activation (a nested payment)
        paymentUnits = units;
        boolean nested = !by.input.isEmpty();
        if (nested) {
            outerPhases.push(new ManaSources.Phase(spareUnits(toPay, units),
                ManaSources.needs(afterUnits(toPay, units), player.getManaPool())));
            activating.add(u.card);
        }
        boolean played;
        try {
            played = PlaySpellAbility.playSpellAbility(this, player, ma);
        } finally {
            paymentUnits = outer;
            if (nested) {
                outerPhases.pop();
                activating.remove(u.card);
            }
        }
        if (!played) {
            return false;
        }
        ability.getPayingManaAbilities().add(ma);
        for (forge.game.spellability.AbilityManaPart mp : ma.getAllManaParts()) {
            for (Mana m : new ArrayList<>(mp.getLastManaProduced())) {
                if (!toPay.isPaid() && mp.meetsManaRestrictions(ability) && ability.allowsPayingWithShard(m.getSourceCard(), m.getColor())) {
                    payWith(toPay, ability, m);
                }
            }
        }
        return true;
    }

    /**
     * Forge AI's own sources for this payment (its payment plan, as it would tap them), for the delegated answer and
     * the imitation label (docs/mana-payment.md "모방 라벨"). Empty when it has none.
     */
    private List<Card> forgeAiPaymentPlan(ManaCostBeingPaid toPay, SpellAbility ability, boolean effect) {
        try {
            CardCollection plan = ComputerUtilMana.getManaSourcesToPayCost(new ManaCostBeingPaid(toPay), ability, player, effect);
            return plan == null ? List.of() : new ArrayList<>(plan);
        } catch (RuntimeException e) {
            session.stats().note("mana payment: Forge AI's payment plan failed: " + e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * Forge AI's step (the delegated answer and the imitation label): pool mana first, as Forge AI's payment spends the
     * pool before it taps (the most demanding symbol first); then the kind holding the first source of its plan not
     * used yet; then Phyrexian life where Forge AI pays life (no planned source left); else the first kind (counted).
     */
    private int forgeAiPaymentStep(ManaCostBeingPaid toPay, List<PayOption> options, List<Card> plan) {
        List<List<Mana>> pools = new ArrayList<>();
        List<Integer> poolAt = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).pool() != null) {
                pools.add(options.get(i).pool());
                poolAt.add(i);
            }
        }
        if (!pools.isEmpty()) {
            int g = forgePoolPick(toPay, pools, pools.size());
            return poolAt.get(Math.max(0, g));
        }
        for (Card planned : plan) {
            if (planned.isTapped()) {
                continue;
            }
            for (int i = 0; i < options.size(); i++) {
                PayOption o = options.get(i);
                if (o.sources() != null && o.sources().stream().anyMatch(u -> u.card.getId() == planned.getId())) {
                    return i;
                }
            }
        }
        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).life()) {
                return i;
            }
        }
        session.stats().note("mana payment (Forge AI): no planned source offered, first kind taken");
        return 0;
    }

    private void payWith(ManaCostBeingPaid toPay, SpellAbility ability, Mana mana) {
        // ManaPool.tryPayCostWithMana, except that the chosen unit itself leaves the pool: the pool removes the first
        // unit equal to the one given, and Mana.equals ignores the source of a basic land's mana, so with R from two
        // Mountains it could spend the other Mountain's R while the payment recorded this one (the record named one
        // source twice, and the other seat's shadow kept another unit than the real game; 2026-11-30, tm-12-g1)
        forge.game.mana.ManaPool pool = player.getManaPool();
        if (!toPay.isNeeded(mana, pool)) {
            return;
        }
        boolean removed = false;
        for (java.util.Iterator<Mana> it = pool.iterator(); it.hasNext(); ) {
            if (it.next() == mana) {
                it.remove();
                removed = true;
                break;
            }
        }
        if (!removed) {
            return;
        }
        player.updateManaForView();
        player.getGame().fireEvent(new forge.game.event.GameEventManaPool(player, forge.game.event.EventValueChangeType.Removed,
            java.util.EnumSet.of(forge.card.MagicColor.Color.fromByte(mana.getColor()))));
        toPay.payMana(mana, pool);
        ability.getPayingMana().add(mana);
    }

    private ObservationBuilder observations() {
        return session.observationBuilder();
    }

    /**
     * Set while an unless cost asked "payUnlessCost" is paid: its mana part (applyManaToCost, effect) is then paid without
     * asking "payOrNot" again, and a part's confirmPayment is not asked either.
     */
    private boolean unlessCostDecided;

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
        DecisionContext.Builder ctx = context(sa);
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
        List<Integer> pay = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "payUnlessCost",
            List.of(option(0, "do not pay"), option(1, "pay")), ONE, ctx.build(),
            () -> List.of(forgeAiPays.get() ? 1 : 0));
        if (pay == null ? !forgeAiPays.get() : pay.get(0) == 0) {
            return false;
        }
        unlessCostDecided = true;
        try {
            return PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, null);
        } finally {
            unlessCostDecided = false;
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
        if (unlessCostDecided) {
            // 12-03 audit B2: the unless cost was answered "pay" (payUnlessCost); Forge asks again for a part it does not
            // treat as mandatory (an UnlessCost never is: energy, discarding a hand or at random), as payOrNot is skipped
            return true;
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "confirmPayment",
            List.of(option(0, "do not pay"), option(1, "pay")), ONE, context(sa).setEnginePrompt(question).build(),
            () -> List.of(forgeAi(() -> super.answerConfirmPayment(costPart, question, sa)) ? 1 : 0));
        return chosen == null ? forgeAi(() -> super.answerConfirmPayment(costPart, question, sa)) : chosen.get(0) == 1;
    }

    @Override
    protected CardCollectionView answerChooseCardsForCost(CardCollectionView optionList, SpellAbility sa, CostPartWithList cpl,
                                                 int amount, boolean isOptional, String prompt) {
        if (optionList.size() <= amount && !isOptional) {
            return optionList;
        }
        List<Card> chosen = chooseCostCards(cpl.getClass().getSimpleName(), optionList, amount, sa,
            () -> forgeAi(() -> super.answerChooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt)) : new CardCollection(chosen);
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
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, "chooseCardsToDelve", candidates,
            between(min, max), context(player.getPaidForSA()).setEnginePrompt("delve").build(),
            () -> indicesOf(cards, forgeAi(() -> super.answerChooseCardsToDelve(genericAmount, grave))));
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
        if (!castingAnnouncement(ability, announce)) {
            return announceNumber(ability, min, max, announce, null);
        }
        List<String> later = laterAnnouncements(ability, announce);
        List<Integer> values = new ArrayList<>();
        checkingCosts = true;
        try {
            for (int v = min; v <= cap(min, max); v++) {
                if (feasible(ability, announce, v, later)) {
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
            for (int v = min; v <= cap(min, max); v++) {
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
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "announceRequirements", candidates, ONE,
            // the value being announced is not paid yet: the ability's X (and targets, 601.2c comes later) are ones left
            // from Forge AI weighing it earlier; so are a charm's modes (Forge announces a charm's X before its modes,
            // PlaySpellAbility: announceValuesLikeX, then CharmEffect.makeChoices)
            withoutCharmModes(context(ability).clearX().clearTargets(), ability).setEnginePrompt(announce)
                .setChoiceKind(announce.equals("X") ? "x" : announce.toLowerCase(java.util.Locale.ROOT)).build(),
            () -> indexOf(offeredValues, forgeAiAnnounce(ability, min, max, announce, offeredValues)));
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
            Integer x = planned != null && ability.getRootAbility() == planned.getRootAbility() && plannedX != null ? plannedX
                : ability.getRootAbility().getXManaCostPaid();
            v = x != null && offered.contains(x) ? x : offered.get(offered.size() - 1);
            session.stats().note("announceRequirements(shadow Forge AI): value from its play logic (" + announce + ")");
        }
        return v;
    }

    /** Upper end of an announced value worth offering: the pool and the hand bound what a cost can use. */
    private int cap(int min, int max) {
        long c = (long) min + player.getManaPool().totalMana() + player.getCardsIn(ZoneType.Hand).size() + 20;
        return (int) Math.min(max, c);
    }

    /** X, or a name of the Announce list, of a spell or ability being cast or activated (not a number while resolving). */
    private static boolean castingAnnouncement(SpellAbility ability, String announce) {
        return "X".equals(announce) || announceList(ability).contains(announce);
    }

    private static List<String> announceList(SpellAbility ability) {
        List<String> out = new ArrayList<>();
        String a = ability.getParam("Announce");
        if (a != null) {
            for (String v : a.split(",")) {
                out.add(v.trim());
            }
        }
        return out;
    }

    /** What Forge announces after {@code announce} for this cast: later names of the Announce list, then X. */
    private static List<String> laterAnnouncements(SpellAbility ability, String announce) {
        List<String> list = announceList(ability);
        List<String> out = new ArrayList<>();
        int i = list.indexOf(announce);
        if (i >= 0) {
            out.addAll(list.subList(i + 1, list.size()));
        }
        boolean xInList = list.stream().anyMatch("X"::equalsIgnoreCase);
        Cost cost = ability.getPayCosts();
        if (!"X".equals(announce) && !xInList && cost != null && cost.hasXInAnyCostPart()
                && "Count$xPaid".equals(ability.getParamOrDefault("XAlternative", ability.getSVar("X")))) {
            out.add("X");
        }
        return out;
    }

    /** With {@code var} = {@code value}: can some values of the {@code later} announcements make the cost payable? */
    private boolean feasible(SpellAbility ability, String var, int value, List<String> later) {
        Card host = ability.getHostCard();
        Integer oldX = ability.getXManaCostPaid();
        String oldSa = ability.hasSVar(var) ? ability.getSVar(var) : null;
        String oldCard = host.hasSVar(var) ? host.getSVar(var) : null;
        try {
            if ("X".equals(var)) {
                ability.setXManaCostPaid(value);
            } else {
                ability.setSVar(var, Integer.toString(value));
                host.setSVar(var, Integer.toString(value));
            }
            if (later.isEmpty()) {
                return costPayable(ability);
            }
            String next = later.get(0);
            org.apache.commons.lang3.Range<Integer> r = AbilityUtils.getAnnouncementBounds(ability, next);
            for (int v = r.getMinimum(); v <= cap(r.getMinimum(), r.getMaximum()); v++) {
                if (feasible(ability, next, v, later.subList(1, later.size()))) {
                    return true;
                }
            }
            return false;
        } finally {
            if ("X".equals(var)) {
                ability.setXManaCostPaid(oldX);
            } else {
                if (oldSa == null) {
                    ability.removeSVar(var);
                } else {
                    ability.setSVar(var, oldSa);
                }
                if (oldCard == null) {
                    host.removeSVar(var);
                } else {
                    host.setSVar(var, oldCard);
                }
            }
        }
    }

    /** The context without modes when {@code ability} is a charm: its modes are chosen after its announcements. */
    private static DecisionContext.Builder withoutCharmModes(DecisionContext.Builder b, SpellAbility ability) {
        return ability.getRootAbility().getApi() == forge.game.ability.ApiType.Charm ? b.clearModes() : b;
    }

    /** The whole cost with the values announced now: non-mana parts payable, the adjusted mana cost by pool and sources. */
    private boolean costPayable(SpellAbility ability) {
        Cost cost = ability.getPayCosts();
        if (cost == null) {
            return true;
        }
        Cost adjusted = forge.game.cost.CostAdjustment.adjust(cost, ability, false);
        if (!forge.game.cost.CostPayment.canPayAdditionalCosts(adjusted, ability, false)) {
            return false;
        }
        CostPartMana part = adjusted.getCostMana();
        if (part == null) {
            return true;
        }
        ManaCostBeingPaid m = new ManaCostBeingPaid(part.getManaCostFor(ability));
        if (m.getXcounter() > 0) {
            Integer x = ability.getXManaCostPaid();
            m.setXManaCostPaid(x == null ? 0 : x, ability.getXColor());
        }
        forge.game.cost.CostAdjustment.adjust(m, ability, player, null, true, false);
        return ManaPayments.payableWithSources(player, m, ability);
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
            candidates.add(option(oracle.isEmpty() ? i : oracle.get(0), possible.get(i).getDescription()));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseModeForAbility", candidates,
            between(min, Math.min(num, possible.size())), context(sa).clearTargets().clearModes().setEnginePrompt("modes").build(), // modes come before targets (601.2b, c); a list left from Forge AI weighing the card is not a choice
            () -> indicesOf(possible, asOffered(possible, forgeAiModes(sa, possible, min, num, allowRepeat))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseModeForAbility(sa, possible, min, num, allowRepeat));
        }
        List<AbilitySub> out = new ArrayList<>();
        chosen.forEach(i -> out.add(possible.get(i)));
        return out;
    }

    /** Forge AI's modes as the offered objects (its own list may hold copies): the same object, else the same text. */
    private static List<AbilitySub> asOffered(List<AbilitySub> possible, List<AbilitySub> chosen) {
        if (chosen == null) {
            return null;
        }
        List<AbilitySub> out = new ArrayList<>();
        for (AbilitySub c : chosen) {
            AbilitySub match = possible.contains(c) ? c : null;
            for (int i = 0; i < possible.size() && match == null; i++) {
                if (!out.contains(possible.get(i)) && possible.get(i).getDescription().equals(c.getDescription())) {
                    match = possible.get(i);
                }
            }
            out.add(match == null ? c : match);
        }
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
        if (fits(asOffered(possible, v), possible, min, num)) {
            return asOffered(possible, v);
        }
        SpellAbility root = sa.getRootAbility();
        List<List<AbilitySub>> tried = new ArrayList<>();
        if (planned != null && root == planned.getRootAbility() && plannedModes != null) {
            tried.add(asOffered(possible, plannedModes));
        }
        if (root.getChosenList() != null) {
            tried.add(asOffered(possible, new ArrayList<>(root.getChosenList())));
        }
        for (List<AbilitySub> t : tried) {
            if (fits(t, possible, min, num)) {
                return t;
            }
        }
        // weighed now (CharmAi chooses while it weighs the spell)
        keepingX(root, () -> forgeAi(() -> forge.ai.SpellApiToAi.Converter.get(forge.game.ability.ApiType.Charm).canPlayWithSubs(player, root)));
        List<AbilitySub> fresh = root.getChosenList() == null ? null : asOffered(possible, new ArrayList<>(root.getChosenList()));
        if (fits(fresh, possible, min, num)) {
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

    private static boolean fits(List<AbilitySub> modes, List<AbilitySub> possible, int min, int num) {
        return modes != null && modes.size() >= min && modes.size() <= num && possible.containsAll(modes)
            && new java.util.HashSet<>(modes).size() == modes.size();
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
            if (mask == 0 || payableWith(choosen, combo)) {
                combos.add(combo);
            }
        }
        if (combos.size() == 1) {
            return combos.get(0);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < combos.size(); i++) {
            List<OptionalCostValue> combo = combos.get(i);
            candidates.add(option(i, combo.isEmpty() ? "none" : combo.toString(),
                o -> combo.forEach(v -> o.addOptionalCosts(optionalCostName(v.getType())))));
        }
        // optional costs come before targets (601.2b, c): targets on the ability are ones Forge AI set weighing it
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseOptionalCosts", candidates, ONE,
            context(choosen).clearTargets().setEnginePrompt("optional costs").build(),
            () -> sameElements(combos, forgeAi(() -> super.answerChooseOptionalCosts(choosen, optionalCostValues))));
        return chosen == null ? forgeAi(() -> super.answerChooseOptionalCosts(choosen, optionalCostValues)) : combos.get(chosen.get(0));
    }

    private boolean payableWith(SpellAbility sa, List<OptionalCostValue> costs) {
        checkingCosts = true;
        try {
            return ManaPayments.payableNow(player, GameActionUtil.addOptionalCosts(sa, costs));
        } finally {
            checkingCosts = false;
        }
    }

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        if (abilities.size() <= 1) {
            return abilities.isEmpty() ? null : abilities.get(0);
        }
        List<SpellAbility> payable = new ArrayList<>();
        checkingCosts = true;
        try {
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
            candidates.add(option(i, payable.get(i).getDescription(), payable.get(i)));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "getAbilityToPlay", candidates, ONE,
            context(payable.get(0)).setEnginePrompt("additional cost").build(),
            () -> indexOf(payable, forgeAi(() -> super.getAbilityToPlay(hostCard, abilities, triggerEvent))));
        return chosen == null ? forgeAi(() -> super.getAbilityToPlay(hostCard, abilities, triggerEvent)) : payable.get(chosen.get(0));
    }

    @Override
    protected byte answerChooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (!paymentUnits.isEmpty() && sa != null && sa.isManaAbility() && colors.hasAnyColor(paymentUnits.get(0).byteValue())) {
            return paymentUnits.get(0).byteValue(); // a source activated while paying makes the colour the payment step chose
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
            candidates.add(option(i, letter, o -> o.addMana(ManaUnit.newBuilder().setColor(letter).setAmount(1))));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseColor", candidates, ONE,
            context(sa).setEnginePrompt(message == null ? "color" : message).build(),
            () -> {
                // the color a mana ability makes while this seat makes mana for Forge AI's action (Talisman of
                // Resilience: {B} or {G}): the one that pays what that action still needs, as Forge AI's payment does
                if (sa != null && sa.isManaAbility()) {
                    List<Map<Byte, Integer>> single = new ArrayList<>();
                    options.forEach(c -> single.add(Map.of(c, 1)));
                    int forAction = comboForIntent(single);
                    if (forAction >= 0) {
                        return List.of(forAction);
                    }
                }
                return indexOf(options, forgeAi(() -> super.answerChooseColor(message, sa, colors)));
            });
        return chosen == null ? forgeAi(() -> super.answerChooseColor(message, sa, colors)) : options.get(chosen.get(0));
    }

    @Override
    public Map<Byte, Integer> specifyManaCombo(SpellAbility sa, ColorSet colorSet, int manaAmount, boolean different) {
        if (paymentUnits.size() == manaAmount) {
            // made while paying: the colours the payment step chose (decision 2: a spare unit's colour is a candidate)
            Map<Byte, Integer> chosen = new java.util.TreeMap<>();
            paymentUnits.forEach(c -> chosen.merge(c.byteValue(), 1, Integer::sum));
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
        combos(colors, 0, manaAmount, different, new java.util.TreeMap<>(), combos);
        if (combos.size() <= 1 || combos.size() > 64) {
            return super.specifyManaCombo(sa, colorSet, manaAmount, different);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < combos.size(); i++) {
            StringBuilder label = new StringBuilder();
            combos.get(i).forEach((c, k) -> label.append(ObservationBuilder.colorLetter(c).repeat(k)));
            Map<Byte, Integer> combo = combos.get(i);
            candidates.add(option(i, label.toString(), o -> combo.forEach((c, k) -> o.addMana(ManaUnit.newBuilder()
                .setColor(ObservationBuilder.colorLetter(c)).setAmount(k)))));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "specifyManaCombo", candidates, ONE,
            context(sa).setEnginePrompt("mana combination").build(),
            () -> {
                // making mana for Forge AI's action (a filter land: Mystic Gate's {W}{W}, {W}{U} or {U}{U}): the
                // combination that pays most of what that action still needs, as Forge AI's own payment chooses it
                int forAction = comboForIntent(combos);
                return forAction >= 0 ? List.of(forAction)
                    : indexOf(combos, forgeAi(() -> super.specifyManaCombo(sa, colorSet, manaAmount, different)));
            });
        return chosen == null ? forgeAi(() -> super.specifyManaCombo(sa, colorSet, manaAmount, different)) : combos.get(chosen.get(0));
    }

    /** The combination that pays most of the remembered action's remaining cost (colored shards first); -1: none. */
    private int comboForIntent(List<Map<Byte, Integer>> combos) {
        if (!intentStillOn()) {
            return -1;
        }
        ManaCostBeingPaid rest = remainingCost(forgeAiIntent);
        if (rest == null || rest.isPaid()) {
            return -1;
        }
        int best = -1;
        int bestScore = -1;
        for (int i = 0; i < combos.size(); i++) {
            List<forge.card.mana.ManaCostShard> shards = new ArrayList<>(rest.getUnpaidShards());
            int score = 0;
            for (Map.Entry<Byte, Integer> e : combos.get(i).entrySet()) {
                for (int k = 0; k < e.getValue(); k++) {
                    forge.card.mana.ManaCostShard hit = null;
                    for (forge.card.mana.ManaCostShard sh : shards) {
                        if (sh != forge.card.mana.ManaCostShard.GENERIC && sh.canBePaidWithManaOfColor(e.getKey())) {
                            hit = sh;
                            break;
                        }
                    }
                    if (hit != null) {
                        score += 10;
                    } else if (shards.contains(forge.card.mana.ManaCostShard.GENERIC)) {
                        hit = forge.card.mana.ManaCostShard.GENERIC;
                        score += 1;
                    }
                    if (hit != null) {
                        shards.remove(hit);
                    }
                }
            }
            if (score > bestScore) {
                best = i;
                bestScore = score;
            }
        }
        return best;
    }

    /** What the action still needs: its cost as Forge AI computes it less the pool mana it can use; null if unknown. */
    private ManaCostBeingPaid remainingCost(SpellAbility want) {
        ManaCostBeingPaid cost;
        try {
            cost = ComputerUtilMana.calculateManaCost(want.getPayCosts(), want, player, true, 0, false);
        } catch (RuntimeException e) {
            return null;
        }
        for (forge.game.mana.Mana m : com.google.common.collect.Lists.newArrayList(player.getManaPool())) {
            if (!cost.isPaid() && m.meetsManaRestrictions(want) && cost.isNeeded(m, player.getManaPool())) {
                cost.payMana(m, player.getManaPool());
            }
        }
        return cost;
    }

    /** Every multiset of {@code left} mana over {@code colors} (each color at most once when {@code different}). */
    private static void combos(List<Byte> colors, int from, int left, boolean different, java.util.TreeMap<Byte, Integer> cur,
                               List<Map<Byte, Integer>> out) {
        if (left == 0) {
            out.add(new java.util.TreeMap<>(cur));
            return;
        }
        for (int i = from; i < colors.size(); i++) {
            byte c = colors.get(i);
            cur.merge(c, 1, Integer::sum);
            combos(colors, different ? i + 1 : i, left - 1, different, cur, out);
            cur.merge(c, -1, Integer::sum);
            if (cur.get(c) == 0) {
                cur.remove(c);
            }
        }
    }


    // ---- triggered abilities: order, optional triggers, their targets and costs ----

    /**
     * The order simultaneous triggers go on the stack (TRIGGER_ORDER, Q9 ordered selection): candidates are the IDs
     * issued when they triggered; the first one picked resolves first. Copies that nothing tells apart are put on in
     * Forge's order (no choice); other lists with an entry that has no trigger ID are left to Forge AI (an intended
     * delegation, watched by AllPairings).
     */
    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (activePlayerSAs.size() < 2) {
            return activePlayerSAs;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (SpellAbility sa : activePlayerSAs) {
            long id = session.triggerId(sa);
            if (!sa.isTrigger() || id == 0) {
                if (sameCopies(session, activePlayerSAs)) {
                    // copies of one spell or ability that do not differ yet (replicate: Consign to Memory's copies get
                    // their new targets after they are on the stack): every order is the same (audit 2026-11-29, S3)
                    return activePlayerSAs;
                }
                // intended delegation, watched by AllPairings; reported as stacked (last to first)
                List<SpellAbility> r = super.orderSimultaneousSa(activePlayerSAs);
                reportTriggerOrder(r, true);
                return r;
            }
            magicdosa.protocol.v1.TriggerSource.Builder src = magicdosa.protocol.v1.TriggerSource.newBuilder()
                .setSourceId(session.ids().idOf(sa.getHostCard())); // protocol 25
            AbilityKey key = session.keys().abilityKey(sa);
            if (key != null) {
                src.setAbility(key);
            }
            candidates.add(Candidate.newBuilder().setTriggeredAbilityId(id).setTriggerSource(src).build());
        }
        int n = activePlayerSAs.size();
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_TRIGGER_ORDER, "orderSimultaneousSa", candidates,
            SelectionConstraints.newBuilder().setMin(n).setMax(n).setOrdered(true).build(), null,
            () -> indicesOf(activePlayerSAs, forgeAi(() -> super.orderSimultaneousSa(new ArrayList<>(activePlayerSAs)))));
        if (chosen == null) {
            // AiController.orderPlaySa removes entries from the list it is given (upstream candidate): a copy
            List<SpellAbility> r = forgeAi(() -> super.orderSimultaneousSa(new ArrayList<>(activePlayerSAs)));
            reportTriggerOrder(r, true); // stacked last to first below (no event before 2026-12-02)
            return r;
        }
        List<SpellAbility> out = new ArrayList<>();
        for (int i : chosen) {
            out.add(activePlayerSAs.get(i));
        }
        // the event lists them in the order they go on the stack (TriggerOrderChoice: first = put on the stack first);
        // orderAndPlaySimultaneousSa puts this list on the stack from its last entry to its first (the first chosen ends
        // on top), so the event is the chosen order reversed (it was the chosen order: a shadow replaying this seat as
        // the other seat stacked them the other way round, gate 1 step 3 n30-g1)
        TriggerOrderChoice.Builder t = TriggerOrderChoice.newBuilder().setSeat(session.seat(player));
        for (int k = chosen.size() - 1; k >= 0; k--) {
            t.addAbilityIds(candidates.get(chosen.get(k)).getTriggeredAbilityId());
        }
        session.reportAction(b -> b.setTriggerOrder(t));
        return out;
    }

    /**
     * Whether every entry is a copy of the same spell or ability with the same choices so far (targets, X, modes, the
     * permission to choose new targets): nothing tells the copies apart, so their order is no choice.
     */
    static boolean sameCopies(ForgeGameSession session, List<SpellAbility> entries) {
        Object first = null;
        for (SpellAbility sa : entries) {
            if (!sa.isCopied()) {
                return false;
            }
            List<Object> shown = new ArrayList<>();
            shown.add(sa.isSpell() ? session.keys().spellKey(sa) : session.keys().abilityKey(sa));
            shown.add(session.targets(sa));
            shown.add(sa.getXManaCostPaid());
            shown.add(sa.isMayChooseNewTargets());
            List<String> modes = new ArrayList<>();
            for (SpellAbility sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
                modes.add(sub.getDescription());
            }
            shown.add(modes);
            if (first == null) {
                first = shown;
            } else if (!first.equals(shown)) {
                return false;
            }
        }
        return first != null;
    }

    /** This controller stacks the ordered list last to first and reports the order itself (orderSimultaneousSa). */
    @Override
    protected boolean stacksInListOrder() {
        return false;
    }

    /** Puts the seat's simultaneous triggers on the stack as a human player would: ordered, then each one set up. */
    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        List<SpellAbility> entries = List.copyOf(activePlayerSAs);
        session.beginStacking(entries);
        try {
            List<SpellAbility> ordered = orderSimultaneousSa(activePlayerSAs);
            for (int i = ordered.size() - 1; i >= 0; i--) {
                SpellAbility next = ordered.get(i);
                if (next.isTrigger() && !next.isCopied()) {
                    PlaySpellAbility.playSpellAbility(this, player, next);
                } else {
                    if (next.isCopied()) {
                        if (next.isSpell()) {
                            if (!next.getHostCard().isInZone(ZoneType.Stack)) {
                                next.setHostCard(player.getGame().getAction().moveToStack(next.getHostCard(), next));
                            } else {
                                player.getGame().getStackZone().add(next.getHostCard());
                            }
                        }
                        if (next.isMayChooseNewTargets()) {
                            next.setupNewTargets(player);
                        }
                    }
                    player.getGame().getStack().add(next);
                }
            }
        } finally {
            session.endStacking(entries);
        }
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
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "confirmTrigger",
            List.of(option(0, "no"), option(1, "yes")), ONE, context(wrapper).setEnginePrompt("optional trigger").build(),
            () -> List.of(forgeAi(() -> super.answerConfirmTrigger(wrapper)) ? 1 : 0));
        if (chosen == null) {
            return forgeAi(() -> super.answerConfirmTrigger(wrapper));
        }
        if (chosen.get(0) == 1 && overRepeatCap("trigger:" + sa.getHostCard().getId() + ":" + session.keys().abilityKey(sa))) {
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

    // ---- choices while something resolves (Q9 multi-selects; hidden cards are shown to the chooser first) ----

    /** Cards chosen from {@code options}, {@code min}..{@code max}; null when agent-core gave no usable answer. */
    private <T extends Card> List<T> chooseCards(String method, List<T> options, int min, int max, boolean ordered,
                                                 SpellAbility sa, String prompt,
                                                 java.util.function.Supplier<? extends java.util.Collection<?>> forgeAi) {
        session.showTo(decider, options);
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : options) {
            candidates.add(Candidate.newBuilder().setCardId(session.ids().idOf(c)).build());
        }
        List<Integer> chosen = session.whileShown(decider, options, () -> decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, method,
            candidates, SelectionConstraints.newBuilder().setMin(min).setMax(max).setOrdered(ordered).build(),
            context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> forgeAi == null ? null : indicesOf(options, forgeAi.get())));
        if (chosen == null) {
            return null;
        }
        List<T> out = new ArrayList<>();
        chosen.forEach(i -> out.add(options.get(i)));
        return out;
    }

    /** Players and cards chosen from {@code options}; candidates are object references. */
    private <T extends GameEntity> List<T> chooseEntities(String method, List<T> options, int min, int max,
                                                          SpellAbility sa, String prompt,
                                                          java.util.function.Supplier<? extends java.util.Collection<?>> forgeAi) {
        List<Card> cards = new ArrayList<>();
        options.forEach(o -> {
            if (o instanceof Card c) {
                cards.add(c);
            }
        });
        session.showTo(decider, cards);
        List<Candidate> candidates = new ArrayList<>();
        for (T o : options) {
            candidates.add(Candidate.newBuilder().setTarget(session.ref(o)).build());
        }
        List<Integer> chosen = session.whileShown(decider, cards, () -> decide(DecisionType.DECISION_TYPE_CHOOSE_CARDS, method,
            candidates, between(min, max), context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> forgeAi == null ? null : indicesOf(options, forgeAi.get())));
        if (chosen == null) {
            return null;
        }
        List<T> out = new ArrayList<>();
        chosen.forEach(i -> out.add(options.get(i)));
        return out;
    }

    private boolean yesNo(String method, SpellAbility sa, String prompt, java.util.function.BooleanSupplier forgeAi) {
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, method,
            List.of(option(0, "no"), option(1, "yes")), ONE, context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> List.of(forgeAi.getAsBoolean() ? 1 : 0));
        if (chosen == null) {
            throw new NoAnswer();
        }
        return chosen.get(0) == 1;
    }

    /** No usable answer from agent-core (already recorded as an unintended fallback): Forge AI answers. */
    private static final class NoAnswer extends RuntimeException {
        NoAnswer() {
            super(null, null, false, false);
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
        List<Card> chosen = chooseCards("chooseCardsForEffect", options, lo, hi, false, sa, title,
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
        if (options.isEmpty()) {
            return null;
        }
        if (options.size() == 1 && !isOptional) {
            return options.get(0);
        }
        List<T> chosen = chooseEntities("chooseSingleEntityForEffect", options, isOptional ? 0 : 1, 1, sa, title,
            () -> one(forgeAi(() -> super.answerChooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional,
                relatedPlayer, params))));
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
        int lo = Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new ArrayList<>(options.subList(0, hi));
        }
        List<T> chosen = chooseEntities("chooseEntitiesForEffect", options, lo, hi, sa, title,
            () -> forgeAi(() -> super.answerChooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params)));
        return chosen == null
            ? forgeAi(() -> super.answerChooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params))
            : chosen;
    }

    @Override
    protected Card answerChooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
                                              CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt,
                                              boolean isOptional, Player decider) {
        declinedZoneChange = false;
        List<Card> options = byEntityId(fetchList);
        if (options.isEmpty()) {
            return null;
        }
        if (options.size() == 1 && !isOptional) {
            return options.get(0);
        }
        List<Card> chosen = chooseCards("chooseSingleCardForZoneChange", options, isOptional ? 0 : 1, 1, false, sa, selectPrompt,
            () -> one(forgeAi(() -> super.answerChooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                selectPrompt, isOptional, decider))));
        if (chosen == null) {
            return forgeAi(() -> super.answerChooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                selectPrompt, isOptional, decider));
        }
        declinedZoneChange = chosen.isEmpty();
        return chosen.isEmpty() ? null : chosen.get(0);
    }

    /**
     * The seat just declined to take a card in a library search (answered "done" with none): Forge then asks "Cancel
     * search?" (ChangeZoneEffect, confirmAction ChangeZoneGeneral), and "no" only asks the same selection again, which
     * adds no outcome and let a search loop on the pair (gate 1 step 3, 2026-11-26: 168 rounds in one game). The
     * confirmation takes the seat's own answer: yes.
     */
    private boolean declinedZoneChange;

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
        List<Card> chosen = chooseCards("chooseCardsForZoneChange", options, lo, hi, false, sa, selectPrompt,
            () -> forgeAi(() -> super.answerChooseCardsForZoneChange(destination, origin, sa, fetchList, min, max,
                delayedReveal, selectPrompt, decider)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsForZoneChange(destination, origin, sa, fetchList, min, max,
            delayedReveal, selectPrompt, decider)) : chosen;
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                          String message) {
        return chooseGroup("choosePermanentsToSacrifice", validTargets, min, max, sa, message,
            () -> super.answerChoosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                        String message) {
        return chooseGroup("choosePermanentsToDestroy", validTargets, min, max, sa, message,
            () -> super.answerChoosePermanentsToDestroy(sa, min, max, validTargets, message));
    }

    private CardCollectionView chooseGroup(String method, CardCollectionView valid, int min, int max, SpellAbility sa,
                                           String prompt, java.util.function.Supplier<CardCollectionView> forgeAi) {
        List<Card> options = byEntityId(valid);
        int lo = Math.min(min, options.size());
        int hi = Math.min(max, options.size());
        if (hi == 0 || (lo == hi && hi == options.size())) {
            return new CardCollection(options.subList(0, hi));
        }
        List<Card> chosen = chooseCards(method, options, lo, hi, false, sa, prompt, () -> forgeAi(forgeAi));
        return chosen == null ? forgeAi(forgeAi) : new CardCollection(chosen);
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
        List<Card> chosen = chooseCards("chooseCardsToDiscardFrom", options, lo, hi, false, sa, "discard",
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
        List<Card> chosen = chooseCards("chooseCardsToDiscardToMaximumHandSize", hand, numDiscard, numDiscard, false, null, "cleanup discard",
            () -> forgeAi(() -> super.answerChooseCardsToDiscardToMaximumHandSize(numDiscard)));
        return chosen == null ? forgeAi(() -> super.answerChooseCardsToDiscardToMaximumHandSize(numDiscard)) : new CardCollection(chosen);
    }

    @Override
    protected boolean answerConfirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
                                 Card cardToShow, Map<String, Object> params) {
        boolean declined = declinedZoneChange;
        declinedZoneChange = false;
        if (declined && mode == PlayerActionConfirmMode.ChangeZoneGeneral) {
            return true; // "cancel search?" right after the seat took no card: its own answer
        }
        try {
            return yesNo("confirmAction", sa, message,
                () -> forgeAi(() -> super.answerConfirmAction(sa, mode, message, options, cardToShow, params)));
        } catch (NoAnswer e) {
            return forgeAi(() -> super.answerConfirmAction(sa, mode, message, options, cardToShow, params));
        }
    }

    @Override
    protected boolean answerConfirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA, GameEntity affected,
                                            String question) {
        try {
            return yesNo("confirmReplacementEffect", effectSA, question,
                () -> forgeAi(() -> super.answerConfirmReplacementEffect(replacementEffect, effectSA, affected, question)));
        } catch (NoAnswer e) {
            return forgeAi(() -> super.answerConfirmReplacementEffect(replacementEffect, effectSA, affected, question));
        }
    }

    @Override
    protected boolean answerChooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseBinary",
            List.of(option(0, kindOfChoice + ":first"), option(1, kindOfChoice + ":second")), ONE,
            context(sa).setEnginePrompt(question == null ? "binary" : question).build(),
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
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseNumber", candidates, ONE,
            context(sa).setEnginePrompt(title == null ? "number" : title).build(),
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
            candidates.add(option(i, kind, o -> o.setCounterKind(kind)));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseCounterType", candidates, ONE,
            context(sa).setEnginePrompt(prompt == null ? "counter" : prompt).build(),
            () -> indexOf(options, forgeAi(() -> super.answerChooseCounterType(options, sa, prompt, params))));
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
            candidates.add(option(i, spells.get(i).getDescription(), spells.get(i)));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSingleSpellForEffect", candidates, ONE,
            context(sa).setEnginePrompt(title == null ? "spell" : title).build(),
            () -> indexOf(spells, forgeAi(() -> super.answerChooseSingleSpellForEffect(spells, sa, title, params))));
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
            candidates.add(option(i, spells.get(i).getDescription(), spells.get(i)));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSpellAbilitiesForEffect", candidates,
            between(num, num), context(sa).setEnginePrompt(title == null ? "spells" : title).build(),
            () -> indicesOf(spells, forgeAi(() -> super.answerChooseSpellAbilitiesForEffect(spells, sa, title, num, params))));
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
            candidates.add(option(i, re.getHostCard().getName() + ": " + re, o -> {
                o.setSourceId(session.ids().idOf(re.getHostCard()));
                AbilityKey k = session.keys().abilityKey(re);
                if (k != null) {
                    o.setAbility(k);
                }
            }));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSingleReplacementEffect", candidates,
            ONE, context(null).setEnginePrompt("replacement effect").build(),
            () -> indexOf(possibleReplacers, forgeAi(() -> super.answerChooseSingleReplacementEffect(possibleReplacers))));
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
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_MANA_PAYMENT, "chooseManaFromPool", candidates, ONE,
            context(player.getPaidForSA()).setEnginePrompt("mana from pool").build(),
            () -> indexOf(manaChoices, forgeAiManaFromPool(manaChoices)));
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
        final int offeredMax = Math.min(hi, 30);
        return numberFrom("chooseNumberForKeywordCost", 0, hi, sa, prompt, () -> {
            int v = forgeAiNumberForKeywordCost(sa, cost, keyword, prompt, max);
            if (v > offeredMax) {
                // Forge AI counts its untapped sources too; this seat pays from the pool (mana activated first)
                session.stats().note("chooseNumberForKeywordCost(shadow Forge AI): " + v + " capped to " + offeredMax);
                v = offeredMax;
            }
            return v;
        });
    }

    @Override
    protected int answerChooseNumberForCostReduction(SpellAbility sa, int min, int max) {
        return numberFrom("chooseNumberForCostReduction", min, max, sa, "cost reduction",
            () -> super.answerChooseNumberForCostReduction(sa, min, max));
    }

    private int numberFrom(String method, int min, int max, SpellAbility sa, String prompt,
                           java.util.function.Supplier<Integer> forgeAi) {
        if (max <= min) {
            return min;
        }
        int hi = Math.min(max, min + 30);
        List<Candidate> candidates = new ArrayList<>();
        for (int v = min; v <= hi; v++) {
            candidates.add(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(v - min).setX(v)
                .setLabel("number")).build());
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, method, candidates, ONE,
            context(sa).setEnginePrompt(prompt == null ? method : prompt).build(),
            () -> { Integer v = forgeAi(forgeAi); return v == null || v < min || v - min >= candidates.size() ? null : List.of(v - min); });
        return chosen == null ? forgeAi(forgeAi) : min + chosen.get(0);
    }

    /** Opening-hand actions (Gemstone Caverns, Leylines): any of them, in the chosen order. */
    @Override
    protected List<SpellAbility> answerChooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        if (usableFromOpeningHand.isEmpty()) {
            return usableFromOpeningHand;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < usableFromOpeningHand.size(); i++) {
            candidates.add(option(i, usableFromOpeningHand.get(i).getHostCard().getName(), usableFromOpeningHand.get(i)));
        }
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseSaToActivateFromOpeningHand",
            candidates, between(0, candidates.size()), context(null).setEnginePrompt("opening hand").build(),
            () -> indicesOf(usableFromOpeningHand, forgeAi(() -> super.answerChooseSaToActivateFromOpeningHand(usableFromOpeningHand))));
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
        List<Card> leave = chooseCards(method + ":" + away, cards, 0, cards.size(), false, null, away, () -> ai.get().getRight());
        if (leave == null) {
            return forgeAi(forgeAi);
        }
        List<Card> stay = new ArrayList<>(cards);
        stay.removeAll(leave);
        // a delegated order is Forge AI's, narrowed to the cards this seat actually kept or set apart: when the first step
        // was not Forge AI's (a search tree's), its whole arrangement names other cards and matched no candidate (every
        // "rollout answer matched no candidate: CHOOSE_CARDS" in gate 1 step 1)
        List<Card> top = order(method + ":top", stay, () -> inOrderOf(stay, ai.get().getLeft(), ai.get().getRight()));
        List<Card> bottom = order(method + ":" + away + " order", leave, () -> inOrderOf(leave, ai.get().getRight(), ai.get().getLeft()));
        if (top == null || bottom == null) {
            return forgeAi(forgeAi);
        }
        // E3: the deciding seat knows where these cards are (surveil's pile goes to the graveyard instead)
        session.arranged(decider, top, away.equals("bottom") ? bottom : List.of());
        return ImmutablePair.of(new CardCollection(top), new CardCollection(bottom));
    }

    /** {@code cards} in the order the {@code preferred} lists give them (first list first), the rest after in their own order. */
    private static List<Card> inOrderOf(List<Card> cards, java.util.Collection<Card> first, java.util.Collection<Card> second) {
        List<Card> out = new ArrayList<>();
        for (java.util.Collection<Card> list : List.of(first, second)) {
            for (Card c : list) {
                if (cards.contains(c) && !out.contains(c)) {
                    out.add(c);
                }
            }
        }
        for (Card c : cards) {
            if (!out.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    /** The order of {@code cards}, asked when there is more than one; null when agent-core gave no usable answer. */
    private List<Card> order(String method, List<Card> cards,
                             java.util.function.Supplier<? extends java.util.Collection<?>> forgeAi) {
        if (cards.size() < 2) {
            return cards;
        }
        return chooseCards(method, cards, cards.size(), cards.size(), true, null, method, forgeAi);
    }

    @Override
    protected boolean answerWillPutCardOnTop(Card c) {
        session.showTo(decider, List.of(c));
        try {
            return session.whileShown(decider, List.of(c),
                () -> yesNo("willPutCardOnTop", null, "put on top", () -> forgeAi(() -> super.answerWillPutCardOnTop(c))));
        } catch (NoAnswer e) {
            return forgeAi(() -> super.answerWillPutCardOnTop(c));
        }
    }

    @Override
    protected CardCollectionView answerOrderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        if (cards.size() < 2 || (destinationZone != ZoneType.Library && destinationZone != ZoneType.Graveyard)) {
            return forgeAi(() -> super.answerOrderMoveToZoneList(cards, destinationZone, source));
        }
        List<Card> ordered = order("orderMoveToZoneList:" + destinationZone, toList(cards),
            () -> forgeAi(() -> super.answerOrderMoveToZoneList(cards, destinationZone, source)));
        if (ordered != null && destinationZone == ZoneType.Library) {
            session.facts().orderedBy(session.seat(decider), ordered);
        }
        return ordered == null ? forgeAi(() -> super.answerOrderMoveToZoneList(cards, destinationZone, source)) : new CardCollection(ordered);
    }

    // ---- targets ----

    private boolean chooseTargetsOf(SpellAbility s) {
        TargetRestrictions tgt = s.getTargetRestrictions();
        s.resetTargets(); // Forge may ask again for the same ability (e.g. after a cost changed it)
        if (s.isDividedAsYouChoose()) {
            // dividing damage is an option choice the protocol has no candidates for yet: Forge AI targets it
            session.delegated(player, "chooseTargetsFor(divided)", DecisionType.DECISION_TYPE_TARGET, null);
            return getAi().doTrigger(s, true);
        }
        List<GameObject> options = targetOptions(s);
        int min = tgt.getMinTargets(s.getHostCard(), s);
        int max = Math.min(tgt.getMaxTargets(s.getHostCard(), s), options.size());
        if (options.isEmpty() || max == 0) {
            return min == 0;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (GameObject o : options) {
            candidates.add(Candidate.newBuilder().setTarget(session.ref(o)).build());
        }
        SelectionConstraints c = SelectionConstraints.newBuilder().setMin(Math.min(min, max)).setMax(max).build();
        DecisionContext ctx = DecisionContext.newBuilder().setSourceId(session.ids().idOf(s.getHostCard())).build();
        ForgeGameSession.Asked asked;
        SpellAbility wasTargeting = session.targeting(s); // what the request's targets are for (encoder 10 item 1)
        try {
            asked = session.resolveDelegation(
                session.ask(decider, player, DecisionType.DECISION_TYPE_TARGET, candidates, c, ctx, List.of()),
                () -> {
                    List<GameObject> plan = plannedTargetsOf(s, options, Math.min(min, max), max);
                    if (plan != null) {
                        return indicesOf(options, plan);
                    }
                    s.resetTargets();
                    keepingX(s.getRootAbility(), () -> forgeAi(() -> getAi().doTrigger(s, true)));
                    List<Object> picked = new ArrayList<>(s.getTargets());
                    s.resetTargets();
                    return indicesOf(options, picked);
                }, "chooseTargetsFor");
        } finally {
            session.targeting(wasTargeting);
        }
        if (!asked.ok()) {
            session.record(asked, List.of(), "chooseTargetsFor", true, asked.failure());
            return getAi().doTrigger(s, true);
        }
        session.record(asked, asked.response().getChosenList(), "chooseTargetsFor", false, null);
        for (int i : asked.response().getChosenList()) {
            s.getTargets().add(options.get(i));
        }
        return true;
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        boolean ok = true;
        for (SpellAbility s = currentAbility; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                ok &= chooseTargetsOf(s);
            }
        }
        return ok;
    }

    /** What {@code s} may target now (its targets as they are taken into account by its restrictions). */
    private List<GameObject> targetOptions(SpellAbility s) {
        TargetRestrictions tgt = s.getTargetRestrictions();
        List<GameObject> options = new ArrayList<>(tgt.getAllCandidates(s));
        if (tgt.getZone().contains(ZoneType.Stack)) {
            // spells and abilities on the stack are targeted as SpellAbility objects, not as cards
            options.removeIf(o -> o instanceof Card c && c.getZone() != null && c.getZone().is(ZoneType.Stack));
            for (SpellAbilityStackInstance si : player.getGame().getStack()) {
                if (s.canTarget(si.getSpellAbility())) {
                    options.add(si.getSpellAbility());
                }
            }
        }
        options.removeIf(o -> o == s.getRootAbility() || o == s);
        return options;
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
        List<GameObject> options = targetOptions(s);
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
        try {
            asked = session.resolveDelegation(
                session.ask(decider, player, DecisionType.DECISION_TYPE_TARGET, candidates, c, ctx.build(), List.of()),
                () -> {
                    if (options.containsAll(current)) {
                        return indicesOf(options, current); // Forge AI keeps the targets of a copy it may retarget
                    }
                    // Forge AI picks new targets for a copy whose targets are no longer all legal (chooseNewTargetsForCopy)
                    keepingX(s.getRootAbility(), () -> forgeAi(() -> getAi().doTrigger(s, true)));
                    List<Object> picked = new ArrayList<>(s.getTargets());
                    s.resetTargets();
                    return indicesOf(options, picked);
                }, "chooseNewTargetsFor");
        } finally {
            session.targeting(wasTargeting);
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
        session.syncZones();
        List<Card> creatures = new ArrayList<>();
        List<GameEntity> defenders = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        for (Card c : attacker.getCreaturesInPlay()) {
            if (!CombatUtil.canAttack(c)) {
                continue;
            }
            for (GameEntity d : combat.getDefenders()) {
                if (CombatUtil.canAttack(c, d)) {
                    creatures.add(c);
                    defenders.add(d);
                    candidates.add(Candidate.newBuilder().setAttack(Attack.newBuilder()
                        .setAttackerId(session.ids().idOf(c)).setDefender(session.ref(d))).build());
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        // Q15: the combination rules single pairs cannot show
        SelectionConstraints.Builder c = SelectionConstraints.newBuilder().setMin(0).setMax(candidates.size());
        Map<Card, AttackRequirement> requirements = combat.getAttackConstraints().getRequirements();
        for (Card a : new LinkedHashSet<>(creatures)) {
            long id = session.ids().idOf(a);
            AttackRequirement req = requirements.get(a);
            if (req != null && req.hasRequirement()) {
                c.addRequiredIds(id);
            }
            c.addPairLimits(PairLimit.newBuilder().setId(id).setMax(1));
        }
        List<Rejection> rejections = new ArrayList<>();
        while (true) {
            ForgeGameSession.Asked asked = session.resolveDelegation(
                session.ask(decider, player, DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, candidates, c.build(), null, rejections),
                () -> {
                    forgeAi(() -> {
                        super.declareAttackers(attacker, combat);
                        return null;
                    });
                    List<Integer> pairs = new ArrayList<>();
                    for (Card a : new ArrayList<>(combat.getAttackers())) {
                        GameEntity d = combat.getDefenderByAttacker(a);
                        int k = -1;
                        for (int i = 0; i < creatures.size() && k < 0; i++) {
                            if (creatures.get(i) == a && defenders.get(i) == d) {
                                k = i;
                            }
                        }
                        combat.removeFromCombat(a);
                        if (k < 0) {
                            return null;
                        }
                        pairs.add(k);
                    }
                    return pairs;
                }, "declareAttackers");
            if (!asked.ok()) {
                session.record(asked, List.of(), "declareAttackers", true, asked.failure());
                break;
            }
            List<Integer> chosen = asked.response().getChosenList();
            String refused = null;
            Set<Card> used = new HashSet<>();
            for (int i : chosen) {
                if (!used.add(creatures.get(i))) {
                    refused = creatures.get(i) + " attacks twice";
                    break;
                }
                combat.addAttacker(creatures.get(i), defenders.get(i));
            }
            if (refused == null && !CombatUtil.validateAttackers(combat)) {
                refused = "attack requirements not met";
            }
            if (refused == null) {
                session.record(asked, chosen, "declareAttackers", false, null);
                return;
            }
            for (Card a : new ArrayList<>(combat.getAttackers())) {
                combat.removeFromCombat(a);
            }
            if (!rejected(asked, "declareAttackers", refused, rejections, kind(c.build(), candidates, chosen))) {
                break;
            }
        }
        super.declareAttackers(attacker, combat);
    }

    /**
     * Records a refused answer (Q15) and adds it to {@code rejections}; false when the refusals are used up, after
     * recording the unintended fallback.
     */
    private boolean rejected(ForgeGameSession.Asked asked, String method, String reason, List<Rejection> rejections,
                             DecisionStats.RejectionKind kind) {
        session.stats().note(method + " refused by Forge: "
            + reason.replaceAll(" \\(\\d+\\)", "").replaceAll("\\d+ creatures", "N creatures"));
        if (rejections.size() + 1 >= MAX_REJECTIONS) {
            session.record(asked, List.of(), method, true, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
            return false;
        }
        session.recordRejected(asked, method, reason, kind);
        rejections.add(Rejection.newBuilder().setDecisionId(asked.request().getDecisionId())
            .addAllChosen(asked.response().getChosenList()).setReason(reason).build());
        return true;
    }

    /**
     * Why a pair selection was refused (deck item 1): breaking a stated rule is agent-core's fault (an ignored
     * constraint); otherwise the request lacked the rule (a missing constraint).
     */
    private static DecisionStats.RejectionKind kind(SelectionConstraints c, List<Candidate> candidates, List<Integer> chosen) {
        Map<Long, Integer> uses = new java.util.HashMap<>();
        for (int i : chosen) {
            Candidate cand = candidates.get(i);
            List<Long> ids = cand.hasAttack() ? List.of(cand.getAttack().getAttackerId())
                : List.of(cand.getBlock().getBlockerId(), cand.getBlock().getAttackerId());
            ids.forEach(id -> uses.merge(id, 1, Integer::sum));
        }
        for (long id : c.getRequiredIdsList()) {
            if (!uses.containsKey(id)) {
                return DecisionStats.RejectionKind.IGNORED_CONSTRAINT;
            }
        }
        for (PairLimit l : c.getPairLimitsList()) {
            int n = uses.getOrDefault(l.getId(), 0);
            if ((l.getMax() > 0 && n > l.getMax()) || (n > 0 && n < l.getMinIfAny())) {
                return DecisionStats.RejectionKind.IGNORED_CONSTRAINT;
            }
        }
        return DecisionStats.RejectionKind.MISSING_CONSTRAINT;
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        session.syncZones();
        List<Card> blockers = new ArrayList<>();
        List<Card> attackers = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        for (Card b : defender.getCreaturesInPlay()) {
            if (!CombatUtil.canBlock(b, combat)) {
                continue;
            }
            for (Card a : combat.getAttackers()) {
                if (CombatUtil.canBlock(a, b, combat)) {
                    blockers.add(b);
                    attackers.add(a);
                    candidates.add(Candidate.newBuilder().setBlock(Block.newBuilder()
                        .setBlockerId(session.ids().idOf(b)).setAttackerId(session.ids().idOf(a))).build());
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        // Q15: blocks per blocker and blockers per attacker (menace and the like)
        SelectionConstraints.Builder c = SelectionConstraints.newBuilder().setMin(0).setMax(candidates.size());
        for (Card b : new LinkedHashSet<>(blockers)) {
            c.addPairLimits(PairLimit.newBuilder().setId(session.ids().idOf(b))
                .setMax(b.canBlockAny() ? 0 : 1 + b.canBlockAdditional()));
        }
        for (Card a : new LinkedHashSet<>(attackers)) {
            Pair<Integer, Integer> minMax = StaticAbilityCantAttackBlock.getMinMaxBlocker(a, defender);
            int min = minMax.getLeft() > 1 ? minMax.getLeft() : 0;
            int max = minMax.getRight() == Integer.MAX_VALUE ? 0 : minMax.getRight();
            if (min > 0 || max > 0) {
                c.addPairLimits(PairLimit.newBuilder().setId(session.ids().idOf(a)).setMinIfAny(min).setMax(max));
            }
        }
        List<Rejection> rejections = new ArrayList<>();
        while (true) {
            ForgeGameSession.Asked asked = session.resolveDelegation(
                session.ask(decider, player, DecisionType.DECISION_TYPE_DECLARE_BLOCKERS, candidates, c.build(), null, rejections),
                () -> {
                    forgeAi(() -> {
                        super.declareBlockers(defender, combat);
                        return null;
                    });
                    List<Integer> pairs = new ArrayList<>();
                    boolean ok = true;
                    for (Card a : new ArrayList<>(combat.getAttackers())) {
                        for (Card b : new ArrayList<>(combat.getBlockers(a))) {
                            int k = -1;
                            for (int i = 0; i < attackers.size() && k < 0; i++) {
                                if (attackers.get(i) == a && blockers.get(i) == b) {
                                    k = i;
                                }
                            }
                            combat.removeBlockAssignment(a, b);
                            if (k < 0) {
                                ok = false;
                            } else {
                                pairs.add(k);
                            }
                        }
                    }
                    return ok ? pairs : null;
                }, "declareBlockers");
            if (!asked.ok()) {
                session.record(asked, List.of(), "declareBlockers", true, asked.failure());
                break;
            }
            List<Integer> chosen = asked.response().getChosenList();
            for (int i : chosen) {
                combat.addBlocker(attackers.get(i), blockers.get(i));
            }
            String invalid = CombatUtil.validateBlocks(combat, defender);
            if (invalid == null) {
                session.record(asked, chosen, "declareBlockers", false, null);
                return;
            }
            for (int i : chosen) {
                combat.removeBlockAssignment(attackers.get(i), blockers.get(i));
            }
            if (!rejected(asked, "declareBlockers", invalid, rejections, kind(c.build(), candidates, chosen))) {
                break;
            }
        }
        super.declareBlockers(defender, combat);
    }

    // ---- combat damage division (deck item 3) ----

    /**
     * Divides a source's combat damage among several recipients (DAMAGE_ASSIGNMENT): one request per recipient in
     * entity ID order, 0 .. min(lethal, left); what is left goes to the defending player or planeswalker for a
     * trampler once every recipient has lethal damage, otherwise to the last recipient. A single recipient without
     * trample takes everything without asking.
     */
    @Override
    protected Map<Card, Integer> answerAssignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
                                                 int damageDealt, GameEntity defender, boolean overrideOrder) {
        boolean trample = attacker.hasKeyword(Keyword.TRAMPLE) && defender != null;
        List<Card> recipients = toList(blockers);
        recipients.sort(java.util.Comparator.comparingLong(c -> session.ids().idOf(c)));
        Map<Card, Integer> out = new java.util.LinkedHashMap<>();
        if (recipients.isEmpty()) {
            return out;
        }
        if (recipients.size() == 1 && !trample) {
            out.put(recipients.get(0), damageDealt);
            return out;
        }
        Map<Card, Integer> lethal = new java.util.LinkedHashMap<>();
        for (Card c : recipients) {
            int l = Math.max(0, c.getLethalDamage());
            lethal.put(c, attacker.hasKeyword(Keyword.DEATHTOUCH) ? Math.min(1, l) : l);
        }
        Map<Card, Integer> engine = forgeAi(() -> super.answerAssignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder));
        DamageAssignment.Builder base = DamageAssignment.newBuilder().setTotal(damageDealt).setTrample(trample);
        lethal.forEach((c, l) -> base.addLethal(DamageShare.newBuilder().setTo(session.ref(c)).setAmount(l)));
        if (engine != null) {
            // Forge AI's split is a hash map keyed by Forge's own card numbers: put in entity-ID order (the
            // recipients' order), the defender last
            for (Card c : recipients) {
                if (engine.containsKey(c)) {
                    base.addEngineDefault(DamageShare.newBuilder().setTo(session.ref(c)).setAmount(engine.get(c)));
                }
            }
            engine.forEach((c, n) -> {
                if (c == null || !recipients.contains(c)) {
                    base.addEngineDefault(DamageShare.newBuilder()
                        .setTo(c == null ? session.ref(defender) : session.ref(c)).setAmount(n));
                }
            });
        }
        int left = damageDealt;
        for (Card c : recipients) {
            int cap = Math.min(lethal.get(c), left);
            int amount = 0;
            if (cap > 0) {
                List<Candidate> candidates = new ArrayList<>();
                for (int v = 0; v <= cap; v++) {
                    candidates.add(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(v).setX(v)
                        .setLabel("damage")).build());
                }
                DecisionContext ctx = context(null).setSourceId(session.ids().idOf(attacker))
                    .setDamage(base.clone().setRecipient(session.ref(c)).setRemaining(left)).build();
                List<Integer> chosen = decide(DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT, "assignCombatDamage", candidates, ONE, ctx,
            () -> {
                if (engine == null) {
                    return null;
                }
                int v = engine.getOrDefault(c, 0);
                if (v >= candidates.size()) {
                    // Forge AI gives this blocker more than lethal damage; the protocol offers up to lethal (the rest
                    // goes on by 510.1c): the most offered (noted)
                    session.stats().note("assignCombatDamage(shadow Forge AI): more than lethal capped to lethal");
                    v = candidates.size() - 1;
                }
                return List.of(v);
            });
                if (chosen == null) {
                    return engine;
                }
                amount = chosen.get(0);
            }
            out.merge(c, amount, Integer::sum);
            left -= amount;
        }
        if (left > 0) {
            boolean allLethal = recipients.stream().allMatch(c -> out.getOrDefault(c, 0) >= lethal.get(c));
            if (trample && allLethal) {
                out.put(null, left);
            } else {
                Card to = recipients.get(recipients.size() - 1);
                for (Card c : recipients) {
                    if (out.getOrDefault(c, 0) < lethal.get(c)) {
                        to = c; // 510.1c: lethal damage to each before more to a later one or the player
                        break;
                    }
                }
                out.merge(to, left, Integer::sum);
            }
        }
        return out;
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
        return nameFrom("chooseCardName", names, sa, message, () -> super.answerChooseCardName(sa, cpp, valid, message));
    }

    @Override
    protected String answerChooseCardName(SpellAbility sa, List<ICardFace> faces, String message) {
        Map<String, String> names = new java.util.TreeMap<>();
        faces.forEach(f -> names.putIfAbsent(session.keys().oracleIdByName(f.getName()), f.getName()));
        return nameFrom("chooseCardName(faces)", names, sa, message, () -> super.answerChooseCardName(sa, faces, message));
    }

    private String nameFrom(String method, Map<String, String> names, SpellAbility sa, String message,
                            java.util.function.Supplier<String> forgeAi) {
        if (names.size() <= 1) {
            return names.isEmpty() ? forgeAi(forgeAi) : names.values().iterator().next();
        }
        List<String> oracles = new ArrayList<>(names.keySet());
        List<Candidate> candidates = new ArrayList<>();
        oracles.forEach(o -> candidates.add(Candidate.newBuilder().setNamedOracleId(o).build()));
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_NAME, method, candidates, ONE,
            context(sa).setEnginePrompt(message == null ? "name a card" : message).build(),
            () -> { String n = forgeAi(forgeAi);
                for (int k = 0; k < oracles.size(); k++) {
                    if (names.get(oracles.get(k)).equals(n)) {
                        return List.of(k);
                    }
                }
                return null; });
        return chosen == null ? forgeAi(forgeAi) : names.get(oracles.get(chosen.get(0)));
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
        List<Integer> chosen = decide(DecisionType.DECISION_TYPE_NAME, "chooseSomeType", candidates, ONE,
            context(sa).setEnginePrompt(kindOfType + " type").build(),
            () -> indexOf(options, forgeAi(() -> super.answerChooseSomeType(kindOfType, sa, validTypes, isOptional))));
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
            List<Integer> chosen = decide(DecisionType.DECISION_TYPE_SIDEBOARD, "sideboard", candidates, ONE, null, bundle,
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
        List<Candidate> candidates = List.of(
            Candidate.newBuilder().setKeep(true).build(), Candidate.newBuilder().setKeep(false).build());
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_MULLIGAN, candidates, ONE, null, List.of()),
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
            () -> indicesOf(cards, toList(forgeAiTuckCards(hand, cardsToReturn))), "tuckCardsViaMulligan");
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
    private List<Card> byEntityId(CardCollectionView view) {
        List<Card> out = toList(view);
        out.sort(java.util.Comparator.comparingLong((Card c) -> session.ids().idOf(c)).thenComparingInt(Card::getId));
        return out;
    }

    private static List<Card> toList(CardCollectionView view) {
        List<Card> out = new ArrayList<>();
        view.forEach(out::add);
        return out;
    }

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        List<Candidate> candidates = List.of(
            Candidate.newBuilder().setPlay(true).build(), Candidate.newBuilder().setPlay(false).build());
        ForgeGameSession.Asked asked = session.resolveDelegation(
            session.ask(decider, player, DecisionType.DECISION_TYPE_PLAY_OR_DRAW, candidates, ONE, null, List.of()),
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
