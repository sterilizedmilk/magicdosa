package magicdosa.runner.forge.harness;

import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;
import forge.LobbyPlayer;
import forge.ai.PlayerControllerAi;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.*;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.GameOutcome.AnteResult;
import forge.game.ability.AbilityUtils;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.*;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CounterType;
import forge.game.card.sticker.Sticker;
import forge.game.combat.Combat;
import forge.game.cost.*;
import forge.game.cost.CostPartWithList;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.*;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ObservedAiController;
import magicdosa.runner.forge.ForgeMatchRunner;
import mtgai.controller.PlayerControllerExternal;
import mtgai.controller.SeatStats;
import mtgai.humanseat.NeuralSeat;

/**
 * Sparring seat (claude/lyra-sparring, 2026-12-08; never merged: it links Lyra, GPL-3.0 code with AGPL-3.0 weights, ported
 * to Forge bb13cb2 / Java 17 in E:/magicdosa-runs/lyra/port). A non-agent seat whose choices come from Lyra's neural
 * controller ({@link PlayerControllerExternal}, its model from {@code -Dmtgai.neural.dir}, greedy by default) and go
 * through {@link ObservedAiController}'s reporting like a Forge AI seat's: the 41 {@code answer*} methods (each public
 * choice reported once) and the seat hooks (priority action, casting, payment, attackers, blockers, mulligan, trigger
 * order). Lyra decides what its model covers and leaves the rest to its own Forge AI (counted in its {@link SeatStats}).
 */
final class LyraController extends ObservedAiController {
    static final ForgeMatchRunner.SeatController SEAT = new ForgeMatchRunner.SeatController() {
        @Override
        public ObservedAiController create(Game game, Player player, ForgeGameSession session) {
            return new LyraController(game, player, session);
        }

        @Override
        public String kind() {
            return "lyra";
        }
    };

    /** Every game's Lyra statistics (one per game), printed in total when the run ends. */
    private static final List<SeatStats> GAMES = java.util.Collections.synchronizedList(new ArrayList<>());

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(LyraController::printTotals, "lyra-totals"));
    }

    private final PlayerControllerExternal lyra;

    LyraController(Game game, Player player, ForgeGameSession session) {
        super(game, player, player.getLobbyPlayer(), session);
        this.lyra = NeuralSeat.get().controller(game, player, player.getLobbyPlayer(), session.seat(player));
        GAMES.add(lyra.stats());
    }

    static void printTotals() {
        SeatStats t = new SeatStats();
        synchronized (GAMES) {
            GAMES.forEach(t::add);
        }
        long fallback = t.delegated + t.attackFallbacks + t.blockFallbacks + t.manaDelegated + t.damageDelegated + t.targetsDelegated;
        System.out.println("lyra-seat: games " + GAMES.size() + " network decisions " + t.decisions() + " (model answers "
            + NeuralSeat.DECISIONS.get() + "), forced single answers " + t.forcedSingle + ", Forge AI fallbacks " + fallback
            + " (delegated " + t.delegated + " " + t.delegatedByMethod + ", attack " + t.attackFallbacks + ", block "
            + t.blockFallbacks + ", mana " + t.manaDelegated + ", damage " + t.damageDelegated + ", targets " + t.targetsDelegated
            + "), delegate misses " + t.delegateMisses() + ", priority windows " + t.windows + " exposed " + t.windowsExposed
            + " auto-passed " + t.windowsAutoPassed + ", lands played " + t.landsPlayed + ", spells " + t.spellsPlayed
            + ", loop guard " + t.loopGuardBlocks + ", activation failures " + t.activationFailures
            + ", AI doTrigger outside targeting " + t.aiDoTriggerOutsideTargeting);
        t.notes.forEach(n -> System.out.println("lyra-seat note: " + n));
    }

    // ---- the seat's own play: Lyra's ----

    @Override
    protected void seatDeclareAttackers(Player attacker, forge.game.combat.Combat combat) {
        lyra.declareAttackers(attacker, combat);
    }

    @Override
    protected void seatDeclareBlockers(Player defender, forge.game.combat.Combat combat) {
        lyra.declareBlockers(defender, combat);
    }

    @Override
    protected boolean seatPayManaCost(forge.card.mana.ManaCost toPay, forge.game.cost.CostPartMana costPartMana, SpellAbility sa,
                                      String prompt, forge.game.mana.ManaConversionMatrix matrix, boolean effect) {
        return lyra.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
    }

    @Override
    protected List<SpellAbility> seatChooseSpellAbilityToPlay() {
        return lyra.chooseSpellAbilityToPlay();
    }

    @Override
    protected boolean seatPlayChosenSpellAbility(SpellAbility sa) {
        return lyra.playChosenSpellAbility(sa);
    }

    @Override
    protected boolean seatPlaySaFromPlayEffect(SpellAbility tgtSA) {
        return lyra.playSaFromPlayEffect(tgtSA);
    }

    @Override
    protected boolean seatMulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        return lyra.mulliganKeepHand(firstPlayer, cardsToReturn);
    }

    @Override
    protected CardCollectionView seatTuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        return lyra.tuckCardsViaMulligan(hand, cardsToReturn);
    }

    @Override
    protected Player seatChooseStartingPlayer(boolean isFirstGame) {
        return lyra.chooseStartingPlayer(isFirstGame);
    }

    @Override
    protected List<SpellAbility> seatOrderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        return lyra.orderSimultaneousSa(activePlayerSAs);
    }

    @Override
    protected void seatOrderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        lyra.orderAndPlaySimultaneousSa(activePlayerSAs);
    }

    @Override
    protected boolean seatPlayTrigger(Card host, WrappedAbility wrapperAbility, boolean isMandatory) {
        return lyra.playTrigger(host, wrapperAbility, isMandatory);
    }

    // Lyra's choices Forge asks the installed controller for that ObservedAiController leaves to PlayerControllerAi:
    // what they choose shows in the action they belong to (targets and cost cards of the cast)

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        return lyra.chooseTargetsFor(currentAbility);
    }

    @Override
    public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(Player p, SpellAbility ability, boolean effect, String prompt) {
        return lyra.getCostDecisionMaker(p, ability, effect, prompt);
    }

    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean canSetupTargets) {
        lyra.playSpellAbilityNoStack(effectSA, canSetupTargets);
    }

    // ---- the public choices: Lyra answers, ObservedAiController reports ----

    @Override
    protected Map<Card, Integer> answerAssignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining, int damageDealt, GameEntity defender, boolean overrideOrder) {
        return lyra.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        return lyra.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
    }

    @Override
    protected CardCollectionView answerChoosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        return lyra.choosePermanentsToDestroy(sa, min, max, validTargets, message);
    }

    @Override
    protected Integer answerAnnounceRequirements(SpellAbility ability, int min, int max, String announce) {
        return lyra.announceRequirements(ability, min, max, announce);
    }

    @Override
    protected CardCollectionView answerChooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional, Map<String, Object> params) {
        return lyra.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
    }

    @Override
    protected <T extends GameEntity> T answerChooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal, SpellAbility sa, String title, boolean isOptional, Player relatedPlayer, Map<String, Object> params) {
        return lyra.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
    }

    @Override
    protected <T extends GameEntity> List<T> answerChooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max, DelayedReveal delayedReveal, SpellAbility sa, String title, Player relatedPlayer, Map<String, Object> params) {
        return lyra.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params);
    }

    @Override
    protected List<SpellAbility> answerChooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title, int num, Map<String, Object> params) {
        return lyra.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
    }

    @Override
    protected SpellAbility answerChooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title, Map<String, Object> params) {
        return lyra.chooseSingleSpellForEffect(spells, sa, title, params);
    }

    @Override
    protected boolean answerConfirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow, Map<String, Object> params) {
        return lyra.confirmAction(sa, mode, message, options, cardToShow, params);
    }

    @Override
    protected boolean answerConfirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA, GameEntity affected, String question) {
        return lyra.confirmReplacementEffect(replacementEffect, effectSA, affected, question);
    }

    @Override
    protected boolean answerConfirmTrigger(WrappedAbility sa) {
        return lyra.confirmTrigger(sa);
    }

    @Override
    protected CardCollection answerOrderBlockers(Card attacker, CardCollection blockers) {
        return lyra.orderBlockers(attacker, blockers);
    }

    @Override
    protected ImmutablePair<CardCollection, CardCollection> answerArrangeForScry(CardCollection topN) {
        return lyra.arrangeForScry(topN);
    }

    @Override
    protected ImmutablePair<CardCollection, CardCollection> answerArrangeForSurveil(CardCollection topN) {
        return lyra.arrangeForSurveil(topN);
    }

    @Override
    protected boolean answerWillPutCardOnTop(Card c) {
        return lyra.willPutCardOnTop(c);
    }

    @Override
    protected CardCollectionView answerOrderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        return lyra.orderMoveToZoneList(cards, destinationZone, source);
    }

    @Override
    protected CardCollection answerChooseCardsToDiscardFrom(Player playerDiscard, SpellAbility sa, CardCollection validCards, int min, int max, DelayedReveal delayedReveal) {
        return lyra.chooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, delayedReveal);
    }

    @Override
    protected CardCollectionView answerChooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        return lyra.chooseCardsToDiscardToMaximumHandSize(numDiscard);
    }

    @Override
    protected CardCollectionView answerChooseCardsToDelve(int genericAmount, CardCollection grave) {
        return lyra.chooseCardsToDelve(genericAmount, grave);
    }

    @Override
    protected List<AbilitySub> answerChooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        return lyra.chooseModeForAbility(sa, possible, min, num, allowRepeat);
    }

    @Override
    protected int answerChooseNumber(SpellAbility sa, String title, int min, int max) {
        return lyra.chooseNumber(sa, title, min, max);
    }

    @Override
    protected boolean answerChooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
        return lyra.chooseBinary(sa, question, kindOfChoice, defaultChoice);
    }

    @Override
    protected byte answerChooseColor(String message, SpellAbility sa, ColorSet colors) {
        return lyra.chooseColor(message, sa, colors);
    }

    @Override
    protected CounterType answerChooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        return lyra.chooseCounterType(options, sa, prompt, params);
    }

    @Override
    protected forge.card.ICardFace answerChooseDungeon(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
        return lyra.chooseSingleCardFace(sa, faces, message);
    }

    @Override
    protected CardCollectionView answerChooseCardsForCost(CardCollectionView optionList, SpellAbility sa, CostPartWithList cpl, int amount, boolean isOptional, String prompt) {
        return lyra.chooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt);
    }

    @Override
    protected Card answerChooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        return lyra.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
    }

    @Override
    protected List<Card> answerChooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max, DelayedReveal delayedReveal, String selectPrompt, Player decider) {
        return lyra.chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, delayedReveal, selectPrompt, decider);
    }

    @Override
    protected boolean answerConfirmPayment(CostPart costPart, String string, SpellAbility sa) {
        return lyra.confirmPayment(costPart, string, sa);
    }

    @Override
    protected boolean answerPayCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        return lyra.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
    }

    @Override
    protected List<OptionalCostValue> answerChooseOptionalCosts(SpellAbility choosen, List<OptionalCostValue> optionalCostValues) {
        return lyra.chooseOptionalCosts(choosen, optionalCostValues);
    }

    @Override
    protected TargetChoices answerChooseNewTargetsFor(SpellAbility ability, Predicate<GameObject> filter, boolean optional) {
        return lyra.chooseNewTargetsFor(ability, filter, optional);
    }

    @Override
    protected Map<Card, ManaCostShard> answerChooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost, CardCollectionView untappedCards, boolean artifacts, boolean creatures, Integer maxReduction, boolean real) {
        return lyra.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction); // real: ours only (a cost check or the real payment)
    }

    @Override
    protected List<SpellAbility> answerChooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        return lyra.chooseSaToActivateFromOpeningHand(usableFromOpeningHand);
    }

    @Override
    protected String answerChooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        return lyra.chooseSomeType(kindOfType, sa, validTypes, isOptional);
    }

    @Override
    protected int answerChooseNumberForCostReduction(SpellAbility sa, int min, int max) {
        return lyra.chooseNumberForCostReduction(sa, min, max);
    }

    @Override
    protected int answerChooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        return lyra.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
    }

    @Override
    protected ReplacementEffect answerChooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        return lyra.chooseSingleReplacementEffect(possibleReplacers);
    }

    @Override
    protected String answerChooseCardName(SpellAbility sa, Predicate<ICardFace> cpp, String valid, String message) {
        return lyra.chooseCardName(sa, cpp, valid, message);
    }

    @Override
    protected String answerChooseCardName(SpellAbility sa, List<ICardFace> faces, String message) {
        return lyra.chooseCardName(sa, faces, message);
    }

    @Override
    protected int answerChooseNumber(SpellAbility sa, String title, List<Integer> values, Player relatedPlayer) {
        return lyra.chooseNumber(sa, title, values, relatedPlayer);
    }

}
