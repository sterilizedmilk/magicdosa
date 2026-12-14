package magicdosa.agent.shadow;

import magicdosa.adapter.forge.GameCreation;
import forge.ai.simulation.*;

import com.google.common.collect.*;
import forge.LobbyPlayer;
import forge.ai.AIOption;
import forge.ai.LobbyPlayerAi;
import forge.card.CardRarity;
import forge.card.CardRules;
import forge.card.CardType;
import forge.card.CardStateName;
import forge.game.*;
import forge.game.ability.effects.DetachedCardEffect;
import forge.game.card.Card;
import forge.game.card.CardCloneStates;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardCopyService;
import forge.game.card.CardFactory;
import forge.game.card.CounterType;
import forge.game.card.token.TokenInfo;
import forge.game.combat.Combat;
import forge.game.mana.Mana;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.TriggerType;
import forge.game.zone.PlayerZoneBattlefield;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class GameCopier {
    /** Experiment knob: -1 copies whole libraries, n >= 0 only the top n cards of each. */
    public static int LIBRARY_LIMIT = -1;
    private static final ZoneType[] ZONES = new ZoneType[] {
        ZoneType.Battlefield,
        ZoneType.Hand,
        ZoneType.Graveyard,
        ZoneType.Library,
        ZoneType.Exile,
        ZoneType.Stack,
        ZoneType.Command,
        // Static abilities that work in every zone (devoid: Thief of Existence, Sowing Mycospawn) are registered as
        // static effects of sideboard cards too; without their source copied, mapping the effects fails ("Couldn't
        // map", 2026-11-10). Forge's own GameCopier (forge-ai simulation) has the same gap: upstream PR candidate.
        ZoneType.Sideboard,
    };

    private Game origGame;
    private BiMap<Player, Player> playerMap = HashBiMap.create();
    private BiMap<Card, Card> cardMap = HashBiMap.create();
    private CopiedGameObjectMap gameObjectMap;
    private GameSnapshot snapshot = null;
    /** Copy the spells on the stack too (see {@link GameSimulator#COPY_STACK}); decided per copier. */
    private boolean copyStack = GameSimulator.COPY_STACK;
    private final java.util.Map<SpellAbility, SpellAbility> stackMap = new java.util.HashMap<>();

    public GameCopier(Game origGame) {
        this.origGame = origGame;
        if (origGame.EXPERIMENTAL_RESTORE_SNAPSHOT) {
            this.snapshot = new GameSnapshot(origGame);
        }
    }

    /** Makes {@link #makeCopy} copy the spells on the stack, so that a decision with a spell on the stack can be simulated. */
    public GameCopier withStack(final boolean copy) {
        this.copyStack = copy;
        return this;
    }

    /** Copy the sideboards whatever {@link #SKIP_SIDEBOARD} says (see {@link #withSideboards}). */
    private boolean keepSideboards;

    /**
     * Makes {@link #makeCopy} copy the sideboards too: an anchor of a search, and a search copy from it that needs a
     * sideboard card (games 2 and 3: a card the record shows later may be one the shadow's sampled 60 did not have).
     */
    public GameCopier withSideboards(final boolean keep) {
        this.keepSideboards = keep;
        return this;
    }

    public Game getOriginalGame() {
        return origGame;
    }

    /**
     * Cuts every link to the game this copy was made from (and the maps between the two). Only the copied game stays
     * alive. For search nodes that are kept for a long time; after this {@link #find} and {@link #reverseFind} find
     * nothing, and {@link #makeCopy} must not be called again. (Upstream Forge cec1aaea3c5.)
     */
    public void release() {
        if (gameObjectMap != null) {
            releasedGame = gameObjectMap.getGame();
        }
        origGame = null;
        playerMap = HashBiMap.create();
        cardMap = HashBiMap.create();
        stackMap.clear();
        gameObjectMap = null;
        snapshot = null;
    }

    private Game releasedGame;

    /** Tests only: sees every copy this class makes (to check that finished copies can be freed). */
    static volatile java.util.function.Consumer<Game> copyWatcher;

    public Game getCopiedGame() {
        return gameObjectMap != null ? gameObjectMap.getGame() : releasedGame;
    }

    public Game makeCopy() {
        return makeCopy(null, null);
    }
    public Game makeCopy(PhaseType advanceToPhase, Player aiPlayer) {
        if (origGame.EXPERIMENTAL_RESTORE_SNAPSHOT) {
            // How do we advance to phase when using restores?
            return snapshot.makeCopy();
        }
        java.util.function.Consumer<Game> hook = CopyCost.sourceHook;
        if (hook != null) {
            hook.accept(origGame);
        }
        final long ct0 = CopyCost.t(), cb0 = CopyCost.b();
        long pt = ct0, pb = cb0;

        List<RegisteredPlayer> origPlayers = origGame.getMatch().getPlayers();
        List<RegisteredPlayer> newPlayers = new ArrayList<>();
        for (RegisteredPlayer p : origPlayers) {
            newPlayers.add(clonePlayer(p));
        }

        GameRules currentRules = origGame.getRules();
        Match newMatch = new Match(currentRules, newPlayers, origGame.getView().getTitle());
        Game newGame = GameCreation.newGame(newPlayers, currentRules, newMatch);
        newGame.markAsSimulationCopy();
        java.util.function.Consumer<Game> watcher = copyWatcher;
        if (watcher != null) {
            watcher.accept(newGame);
        }
        newGame.setNoGUIUser();
        newGame.dangerouslySetTimestamp(origGame.getTimestamp());

        for (int i = 0; i < origGame.getPlayers().size(); i++) {
            Player origPlayer = origGame.getPlayers().get(i);
            Player newPlayer = newGame.getPlayer(origPlayer.getId());
            newPlayer.setTeam(origPlayer.getTeam());
            newPlayer.setLife(origPlayer.getLife(), null);
            newPlayer.setLifeLostLastTurn(origPlayer.getLifeLostLastTurn());
            newPlayer.setLifeLostThisTurn(origPlayer.getLifeLostThisTurn());
            newPlayer.setLifeGainedThisTurn(origPlayer.getLifeGainedThisTurn());
            newPlayer.setCommitedCrimeThisTurn(origPlayer.getCommittedCrimeThisTurn());
            newPlayer.setDilemmasFacedThisTurn(origPlayer.getDilemmasFacedThisTurn());
            newPlayer.setLifeStartedThisTurnWith(origPlayer.getLifeStartedThisTurnWith());
            newPlayer.setDamageReceivedThisTurn(origPlayer.getDamageReceivedThisTurn());
            newPlayer.setLandsPlayedThisTurn(origPlayer.getLandsPlayedThisTurn());
            newPlayer.setCounters(HashMultiset.create(origPlayer.getCounters()));
            newPlayer.setSpeed(origPlayer.getSpeed());
            // Blessing state travels with the copied command-zone effect card
            // (wired via copyEffectCardsToSnapshot below); calling setBlessing
            // here would create a second effect card the zone copy duplicates.
            newPlayer.setDescended(origPlayer.getDescended());
            newPlayer.setLibrarySearched(origPlayer.getLibrarySearched());
            newPlayer.setSpellsCastLastTurn(origPlayer.getSpellsCastLastTurn());
            for (int j = 0; j < origPlayer.getSpellsCastThisTurn(); j++) {
                newPlayer.addSpellCastThisTurn();
            }
            // per-turn counters Forge's copier left out (pre-gen0 audit B1 check: cards_drawn_this_turn read 0 in every
            // copy; "second card drawn this turn" and draw-step triggers count them too)
            copyDrawCounts(origPlayer, newPlayer);
            newPlayer.setNumDrawnLastTurn(origPlayer.getNumDrawnLastTurn());
            newPlayer.setNumCardsInHandStartedThisTurnWith(origPlayer.getNumCardsInHandStartedThisTurnWith());
            for (int j = 0; j < origPlayer.getNumExploredThisTurn(); j++) {
                newPlayer.addExploredThisTurn();
            }
            newPlayer.setMaxHandSize(origPlayer.getMaxHandSize());
            newPlayer.setUnlimitedHandSize(origPlayer.isUnlimitedHandSize());
            newPlayer.setCrankCounter(origPlayer.getCrankCounter());
            // creatures attacked this turn: copyCombatHistory, once the cards exist
            // the pool is copied once the cards exist (copyManaPools): its mana must belong to the copy
            playerMap.put(origPlayer, newPlayer);
        }

        CopyCost.add("c01.newGame+players", pt, pb);
        PhaseHandler origPhaseHandler = origGame.getPhaseHandler();
        Player newPlayerTurn = playerMap.get(origPhaseHandler.getPlayerTurn());
        newGame.getPhaseHandler().devModeSet(origPhaseHandler.getPhase(), newPlayerTurn, origPhaseHandler.getTurn());
        newGame.getTriggerHandler().suppressMode(TriggerType.ChangesZone);
        for (Player p : newGame.getPlayers()) {
            ((PlayerZoneBattlefield) p.getZone(ZoneType.Battlefield)).setTriggers(false);
        }

        pt = CopyCost.t(); pb = CopyCost.b();
        copyGameState(newGame, aiPlayer);
        for (Card[] pair : traitCards) {
            rebindCardTraits(pair[0], pair[1]);
        }
        traitCards.clear();
        // Zone.add counts a nontoken permanent card put into a graveyard as descended; the copy's graveyards are
        // filled after the count was copied, so each copy (and each copy of a copy) counted them again
        for (Map.Entry<Player, Player> e : playerMap.entrySet()) {
            e.getValue().setDescended(e.getKey().getDescended());
        }
        CopyCost.add("c02.gameState(cards)", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();
        copyManaPools(newGame);
        CopyCost.add("c03.manaPools", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();

        for (Player origPlayer : playerMap.keySet()) {
            Player newPlayer = playerMap.get(origPlayer);
            origPlayer.copyCommandersToSnapshot(newPlayer, gameObjectMap::map);
            // An effect card its player lost (the initiative, the monarch passed on) left the command zone but still
            // points at it; it is not in the copy, and the copy's player creates a new one if it comes back, as Forge does
            // (Lyra sparring smoke 12-09: "Couldn't map The Initiative ... current=none").
            origPlayer.copyEffectCardsToSnapshot(newPlayer,
                c -> c.getZone() != null && !c.getZone().contains(c) ? null : gameObjectMap.map(c));
            ((PlayerZoneBattlefield) newPlayer.getZone(ZoneType.Battlefield)).setTriggers(true);
        }
        newGame.getTriggerHandler().clearSuppression(TriggerType.ChangesZone);
        CopyCost.add("c04.commandersAndEffects", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();

        for (Card c : newGame.getCardsInGame()) {
            Card origCard = (Card) reverseFind(c);
            if (origCard.hasRemembered()) {
                for (Object o : origCard.getRemembered()) {
                    if (o instanceof GameObject) {
                        // Sometimes, a spell can "remember" a token card that's not in any zone
                        // (and thus wouldn't have been copied) - for example Swords to Plowshares
                        // remembering its target for LKI. Skip these to not crash in find().
                        if (o instanceof Card && ((Card)o).getZone() == null) {
                           continue;
                        }
                        // The same for an ability (a spell remembering itself or the ability that created it): the copy of
                        // the stack is only made below, so there is nothing to map it to yet.
                        if (o instanceof SpellAbility) {
                            continue;
                        }
                        c.addRemembered(find((GameObject) o));
                    } else {
                        System.err.println(c + " Remembered: " + o + "/" + o.getClass());
                        c.addRemembered(o);
                    }
                }
            }
            for (SpellAbility sa : c.getSpellAbilities()) {
                Player activatingPlayer = sa.getActivatingPlayer();
                if (activatingPlayer != null && activatingPlayer.getGame() != newGame) {
                    sa.setActivatingPlayer(gameObjectMap.map(activatingPlayer));
                }
            }
        }

        // Undo effects first before calculating them below, to avoid them applying twice.
        // The effects hold the card they came from as it was when the state was last checked, and GameAction checks
        // with the copies a zone change made: such a source is a different object than the card in the zone, with the
        // same id. Find it by id too, and skip an effect whose card is no longer in the game at all, there is nothing
        // to undo for it in the copy. (Upstream Forge 9c77436427f.)
        CopyCost.add("c05.remembered+activators", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();
        final IEntityMap lenient = lenientMap(newGame);
        for (StaticEffect effect : origGame.getStaticEffects().getEffects()) {
            if (lenient.map(effect.getSource()) != null) {
                effect.removeMapped(lenient);
            }
        }

        CopyCost.add("c06.staticEffectsUndo", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();
        if (origPhaseHandler.getCombat() != null) {
            newGame.getPhaseHandler().setCombat(new Combat(origPhaseHandler.getCombat(), new CombatObjectMap(newGame)));
        }
        CopyCost.add("c07.combat", pt, pb);

        pt = CopyCost.t(); pb = CopyCost.b();
        newGame.getAction().checkStateEffects(true); //ensure state based effects and triggers are updated
        CopyCost.add("c08.checkStateEffects", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();
        newGame.getTriggerHandler().resetActiveTriggers();
        CopyCost.add("c09.resetActiveTriggers", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();

        if (copyStack) {
            // putting a spell back on the stack is no cast: MagicStack.add would run the cast triggers (prowess) again
            newGame.getTriggerHandler().setSuppressAllTriggers(true);
            // a frozen stack (the copy's, while it is set up) holds additions back in its frozen part, which
            // copyStack would then lose ("stack not copied: 0 of 1"): the entries go on the stack itself
            boolean frozen = newGame.getStack().isFrozen();
            newGame.getStack().setFrozen(false);
            // MagicStack.add also records a cast: the copy's cast lists (rebuilt from the original's by copyCastLists)
            // and each player's spells cast this game are put back as they were (2026-11-29 audit: a spell on the stack
            // counted twice in spells_cast_this_turn)
            Map<Player, Integer> castThisGame = new java.util.HashMap<>();
            for (Player p : newGame.getPlayers()) {
                castThisGame.put(p, p.getSpellsCastThisGame());
            }
            try {
                copyStack(origGame, newGame, gameObjectMap);
            } finally {
                newGame.getStack().getSpellsCastThisTurn().clear();
                newGame.getStack().getAbilityActivatedThisTurn().clear();
                castThisGame.forEach((p, n) -> {
                    p.resetSpellCastThisGame();
                    for (int i = 0; i < n; i++) {
                        p.addSpellCastThisTurn();
                    }
                });
                newGame.getStack().setFrozen(frozen);
                newGame.getTriggerHandler().setSuppressAllTriggers(false);
            }
        }

        CopyCost.add("c10.stack", pt, pb);
        pt = CopyCost.t(); pb = CopyCost.b();
        copyDelayedTriggers(newGame);
        copyPhaseCommands(newGame);
        copyCastLists(newGame);
        copyCombatHistory(newGame);
        copyUntilLeaves(newGame);
        CopyCost.add("c11.delayed+phase+castLists", pt, pb);
        CopyCost.add("copy.total", ct0, cb0);

        if (advanceToPhase != null) {
            newGame.getPhaseHandler().devAdvanceToPhase(advanceToPhase, () -> GameSimulator.resolveStack(newGame, aiPlayer.getWeakestOpponent()));
        }

        return newGame;
    }

    private void copyStack(Game origGame, Game newGame, IEntityMap map) {
        stackGame = newGame;
        // The stack is listed from the top; copy it from the bottom up, because a spell that targets another spell
        // (a counterspell) can only be pointed at the copy of that spell once the copy exists.
        final List<SpellAbilityStackInstance> entries = new ArrayList<>();
        for (SpellAbilityStackInstance origEntry : origGame.getStack()) {
            entries.add(origEntry);
        }
        Collections.reverse(entries);
        for (SpellAbilityStackInstance origEntry : entries) {
            SpellAbility origSa = origEntry.getSpellAbility();
            Card origHostCard = origSa.getHostCard();
            // a triggered ability's source may be its last known information: mapped loosely below (full P4)
            Card newCard = copyStackTriggers() && origSa instanceof forge.game.trigger.WrappedAbility && !origSa.isCopied()
                ? null : stackHost(origSa, origHostCard, map);
            SpellAbility newSa = null;
            boolean triggered = false;
            if (copyStackTriggers() && origSa instanceof forge.game.trigger.WrappedAbility w && !origSa.isCopied()) {
                // full P4: a triggered ability (stackCopyable checked that its objects are all in the game)
                newSa = copyTriggered(w, mapLoose(origHostCard));
                triggered = true;
            } else if (origSa.isSpell() || (origSa.isActivatedAbility() && !origSa.isTrigger() && !origSa.isCopied())) {
                // an activated ability on the stack (Mishra's Bauble's, its source sacrificed as a cost) is found on
                // the copied source by its text, as a spell is; triggered abilities are not copied (stackCopyable)
                newSa = origSa.getAlternativeCost() != null ? null : findSAInCard(origSa, newCard);
                if (newSa == null && newCard != null) {
                    // cast for an alternative cost (Lava Dart's flashback reads as the card's own spell but is exiled
                    // as it resolves), or no ability of the card reads as it: the spell itself is copied onto the
                    // copy's card for the copy's player
                    newSa = origSa.copy(newCard, map.map(origSa.getActivatingPlayer()), false);
                    newSa.resetTargets(); // the original's targets: mapped to the copy below
                    rebind(newSa, null, null);
                }
            }
            if (newSa != null && triggered) {
                // the stack instance keeps the original's id (the entity ID the copy's session inherited for it)
                newGame.getStack().add(newSa, origEntry.getId());
                stackMap.put(origSa, newSa);
            } else if (newSa != null) {
                newSa.setActivatingPlayer(map.map(origSa.getActivatingPlayer()));
                castChoices(origSa, newSa);
                if (origSa.usesTargeting()) {
                    try {
                        for (GameObject o : origSa.getTargets()) {
                            newSa.getTargets().add(stackTarget(o, map, newGame));
                        }
                    } catch (final RuntimeException e) {
                        // a target that is not in the copy (it left the game meanwhile): leave this entry out rather
                        // than lose the whole copy
                        newSa.resetTargets();
                        continue;
                    }
                }
                // the paying mana is the original's (its players are the original game's): MagicStack.add would count
                // it as spent by the original players and queue ManaExpend triggers in the original game (2026-11-29
                // audit S2: copying changed the shadow's waiting triggers and expentThisTurn). The add sees none; the
                // copy's spell then holds the original's paying mana (a "mana spent to cast it" check on resolution),
                // as mana of the copy's players.
                List<Mana> paid = new ArrayList<>(origSa.getPayingMana());
                setPayingMana(newSa, new ArrayList<>());
                newGame.getStack().add(newSa);
                List<Mana> mapped = new ArrayList<>();
                for (Mana m : paid) {
                    mapped.add(copyMana(m, newGame));
                }
                setPayingMana(newSa, mapped);
                stackMap.put(origSa, newSa);
                castAs(origHostCard, origSa, newCard, newSa);
            }
        } 
    }

    /**
     * The copy of a spell's or activated ability's source. An activated ability whose source was a token sacrificed as
     * its cost (a Food token's "Sacrifice: gain 3 life") has a source that is no object of the game any more (a token
     * that leaves the battlefield ceases to exist, rule 111.7): it gets a last-known-information copy in no zone, as a
     * triggered ability's gone source does ({@link #mapLoose}), and the ability is found on it by its text. Before, the
     * copy failed ("Couldn't map Food Token zone=Graveyard current=none", search-cost 12-06 four-deck match, seed
     * 6480000: the shadow stopped).
     */
    private Card stackHost(SpellAbility sa, Card host, IEntityMap map) {
        if (host != null && sa.isActivatedAbility() && !cardMap.containsKey(host)) {
            return mapLoose(host);
        }
        return map.map(host);
    }

    /**
     * A spell's card keeps how it was cast: the zone it was cast from and the casting ability, which rules read as it
     * resolves. Flashback's "exile it instead" replacement matches the spell only while the card's cast ability is the
     * flashback one (Spell.Flashback+castKeyword); the copy's card had none, so a flashback Lava Dart resolved into the
     * copy's graveyard and could be cast again (mxs-32-g2 turn 8: the copy offered flashback where the real game passed,
     * 36 roots that did not match and 24 failed simulations at the scry that followed).
     */
    /**
     * What was chosen when the spell or ability was cast or activated and is read as it resolves: X and the optional
     * costs paid (kicker). The copy's ability is the copied card's own (found by its text), which holds neither. Before,
     * a Chord of Calling cast for X=1 resolved in every copy with X=0 and offered only the mana value 0 creatures, so
     * the search root never matched (gen1 Yawgmoth search cell, 2026-12-12: all 10 "search failed").
     */
    /** What a spell paid for its optional keywords (replicate, multikicker, casualty): no public getter for the whole table. */
    private static final java.lang.reflect.Field OPTIONAL_KEYWORD_AMOUNT = declared(SpellAbility.class, "optionalKeywordAmount");

    @SuppressWarnings("unchecked")
    private static void castChoices(SpellAbility origSa, SpellAbility newSa) {
        if (origSa.getXManaCostPaid() != null) {
            newSa.setXManaCostPaid(origSa.getXManaCostPaid());
        }
        for (forge.game.spellability.OptionalCost c : origSa.getOptionalCosts()) {
            if (!newSa.isOptionalCostPaid(c)) {
                newSa.addOptionalCost(c);
            }
        }
        // the times an optional keyword cost was paid (cover3 c3-5-2-g2 decision 175: a Consign to Memory replicated
        // twice, on the stack at the anchor, was copied as replicated 0 times, so its replicate trigger made no copies and
        // the copies' new targets, the root, were never asked). Keyed by keyword and (instance index, static ability id):
        // an intrinsic keyword's key (-1, 0) is the same on the copied card.
        try {
            var from = (com.google.common.collect.Table<forge.game.keyword.Keyword, ?, Integer>) OPTIONAL_KEYWORD_AMOUNT.get(origSa);
            var to = (com.google.common.collect.Table<forge.game.keyword.Keyword, Object, Integer>) OPTIONAL_KEYWORD_AMOUNT.get(newSa);
            if (from != null && to != null && !from.isEmpty()) {
                to.clear();
                for (var cell : from.cellSet()) {
                    to.put(cell.getRowKey(), cell.getColumnKey(), cell.getValue());
                }
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private void castAs(Card origCard, SpellAbility origSa, Card newCard, SpellAbility newSa) {
        if (newCard == null || !origSa.isSpell() || origCard.getCastSA() == null) {
            return;
        }
        newCard.setCastSA(newSa);
        forge.game.zone.Zone from = origCard.getCastFrom();
        if (from != null && from.getPlayer() != null && playerMap.get(from.getPlayer()) != null) {
            newCard.setCastFrom(playerMap.get(from.getPlayer()).getZone(from.getZoneType()));
        }
    }

    /**
     * A spell's target in the copy. A card target that is no longer the object the spell targeted (a token that died: it
     * left the game, rule 111.7; a card that changed zones: a new object, 400.7) has no copy: it becomes a stand-in in no
     * zone, an illegal target in the copy as in the original (the spell does on resolution what Forge does with an
     * illegal target). Before, the entry was left out and the copy failed ("Couldn't map Monk Token", then "stack not
     * copied: 0 of 1": a Cori-Steel Cutter Monk that died with a spell on it; 24 failed copies in F1 run 1, 2026-12-04).
     */
    private GameObject stackTarget(GameObject o, IEntityMap map, Game newGame) {
        if (o instanceof Card c && !cardMap.containsKey(c)) {
            Card current = origGame.getCardState(c, null);
            Card mapped = current == null ? null : cardMap.get(current);
            if (mapped != null && c.equalsWithGameTimestamp(current)) {
                return mapped; // the same object, its last known state named
            }
            return standIn(c, newGame);
        }
        if (o instanceof SpellAbility sa && !stackMap.containsKey(sa)
                && origGame.getStack().getInstanceMatchingSpellAbilityID(sa) == null) {
            return goneAbility(sa);
        }
        return map.map(o);
    }

    /**
     * A spell's target that was a spell or ability on the stack and has left it (a triggered ability already countered:
     * Consign to Memory whose replicate copy countered the trigger it also targets, cover3 c3-7-1-g2 decision 471,
     * 2026-12-14). It becomes a last-known-information copy of that ability, which keeps its id (no id counter moves)
     * and is on no stack: an illegal target in the copy as in the original, so the spell fizzles on resolution. Its
     * source is the source's copy (the copy's session names the target by it, as the original's does), else a stand-in.
     * Before, the entry was left out and the copy failed ("stack not copied: 0 of 1").
     */
    private SpellAbility goneAbility(SpellAbility sa) {
        SpellAbility inner = sa instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : sa;
        Card host = sa.getHostCard();
        Card current = host == null ? null : origGame.getCardState(host, null);
        Card newHost = current == null ? null : cardMap.get(current);
        if (newHost == null && host != null) {
            newHost = standIn(host, stackGame);
        }
        Player activator = sa.getActivatingPlayer() == null ? null : playerMap.get(sa.getActivatingPlayer());
        return inner.copy(newHost, activator, true);
    }

    private final Map<Card, Card> standIns = new java.util.IdentityHashMap<>();

    /** A card of the original that is no object of the copy: id -1, its name and controller, in no zone. */
    private Card standIn(Card k, Game copiedGame) {
        return standIns.computeIfAbsent(k, x -> {
            Card fake = new Card(-1, copiedGame);
            fake.setName(x.getName());
            if (x.getController() != null) {
                fake.setController(playerMap.get(x.getController()), 0);
            }
            return fake;
        });
    }

    private RegisteredPlayer clonePlayer(RegisteredPlayer p) {
        RegisteredPlayer clone = new RegisteredPlayer(p.getDeck());
        LobbyPlayer lp = p.getPlayer();
        if (!(lp instanceof LobbyPlayerAi)) {
            // TODO should probably also override them if they're normal AI
            lp = new LobbyPlayerAi(p.getPlayer().getName(), Sets.newHashSet(AIOption.USE_FULL_SIMULATION));
        }
        clone.setPlayer(lp);
        return clone;
    }

    /**
     * Each player's mana pool, in order, as new mana of the copy: its player is the copied player, its source the copied
     * card (else the original's last known state) and its mana ability the copied card's matching one. Forge's copier
     * puts the original Mana objects into the copy's pool; spending them there counts the mana on the original player
     * (Player.addExpentThisTurn queues a ManaExpend trigger in the original game, which then holds the copy until it runs
     * its waiting triggers: phase-3 search ran out of heap). Upstream candidate.
     */
    private static final java.lang.reflect.Field PAYING_MANA;

    static {
        try {
            PAYING_MANA = SpellAbility.class.getDeclaredField("payingMana");
            PAYING_MANA.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Player's draw counters (private, no setter): this turn's, the extra draws, the draw step's. Upstream candidate. */
    private static final java.lang.reflect.Field[] DRAW_COUNTS;

    static {
        try {
            DRAW_COUNTS = new java.lang.reflect.Field[] {Player.class.getDeclaredField("numDrawnThisTurn"),
                Player.class.getDeclaredField("numExtraDrawnThisTurn"), Player.class.getDeclaredField("numDrawnThisDrawStep")};
            for (java.lang.reflect.Field f : DRAW_COUNTS) {
                f.setAccessible(true);
            }
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void copyDrawCounts(Player from, Player to) {
        try {
            for (java.lang.reflect.Field f : DRAW_COUNTS) {
                f.setInt(to, f.getInt(from));
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Gives {@code sa} its own paying-mana list (a copied ability may share the original's). */
    private static void setPayingMana(SpellAbility sa, List<Mana> mana) {
        try {
            PAYING_MANA.set(sa, mana);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code m} as mana of the copy: the copied player, the copied source card and its matching mana ability. */
    private Mana copyMana(Mana m, Game newGame) {
        Player owner = m.getPlayer() == null ? null : playerMap.get(m.getPlayer());
        Card src = m.getSourceCard();
        Card copySrc = src == null ? null : newGame.findById(src.getId());
        forge.game.spellability.AbilityManaPart part = m.getManaAbility();
        if (copySrc != null && part != null && part.getSourceSA() != null) {
            SpellAbility found = findSAInCard(part.getSourceSA(), copySrc);
            if (found != null && found.getManaPart() != null) {
                part = found.getManaPart();
            }
        }
        if (owner == null || (copySrc == null && src == null)) {
            return m; // nothing to rebuild it from
        }
        return new Mana(m.getColor(), copySrc != null ? copySrc : src, part, owner);
    }

    private void copyManaPools(Game newGame) {
        for (Map.Entry<Player, Player> e : playerMap.entrySet()) {
            Player origPlayer = e.getKey();
            Player newPlayer = e.getValue();
            for (Mana m : origPlayer.getManaPool()) {
                Card src = m.getSourceCard();
                Card copySrc = src == null ? null : newGame.findById(src.getId());
                forge.game.spellability.AbilityManaPart part = m.getManaAbility();
                if (copySrc != null && part != null && part.getSourceSA() != null) {
                    SpellAbility found = findSAInCard(part.getSourceSA(), copySrc);
                    if (found != null && found.getManaPart() != null) {
                        part = found.getManaPart();
                    }
                }
                Card source = copySrc != null ? copySrc : src;
                if (source == null) {
                    newPlayer.getManaPool().addManaNoEvent(m); // no source to rebuild it from: as Forge's copier does
                    continue;
                }
                newPlayer.getManaPool().addManaNoEvent(new Mana(m.getColor(), source, part, newPlayer));
            }
        }
    }

    private void copyGameState(Game newGame, Player aiPlayer) {
        // Copied cards keep their original ids (id order is AI-visible via
        // Card.compareTo and id-keyed collections; renumbering makes forked
        // games deterministically diverge from the mainline). Sync the fresh-id
        // counters first so ids created during or after the copy cannot collide.
        newGame.dangerouslySyncCardIdCounters(origGame);
        newGame.EXPERIMENTAL_RESTORE_SNAPSHOT = origGame.EXPERIMENTAL_RESTORE_SNAPSHOT;
        newGame.AI_TIMEOUT = origGame.AI_TIMEOUT;
        newGame.setAge(origGame.getAge());

        // TODO countersAddedThisTurn

        if (origGame.getStartingPlayer() != null) {
            newGame.setStartingPlayer(playerMap.get(origGame.getStartingPlayer()));
        }
        if (origGame.getMonarch() != null) {
            newGame.setMonarch(playerMap.get(origGame.getMonarch()));
        }
        if (origGame.getMonarchBeginTurn() != null) {
            newGame.setMonarchBeginTurn(playerMap.get(origGame.getMonarchBeginTurn()));
        }
        if (origGame.getHasInitiative() != null) {
            newGame.setHasInitiative(playerMap.get(origGame.getHasInitiative()));
        }
        if (origGame.getDayTime() != null) {
            newGame.setDayTime(origGame.getDayTime());
        }

        for (ZoneType zone : ZONES) {
            costZone = zone.name();
            final long zt = CopyCost.t(), zb = CopyCost.b();
            try {
            if (zone == ZoneType.Library && LIBRARY_LIMIT >= 0) {
                // experiment: copy only the top LIBRARY_LIMIT cards of each library
                for (Player op : origGame.getPlayers()) {
                    List<Card> lib = new ArrayList<>(op.getCardsIn(ZoneType.Library));
                    for (int i = 0; i < Math.min(LIBRARY_LIMIT, lib.size()); i++) {
                        addCard(newGame, zone, lib.get(i), aiPlayer);
                    }
                }
                continue;
            }
            if (zone == ZoneType.Library) {
                // a library is filled in one go: Zone.add updates the owner's view of the whole zone (and its flashback
                // view) after each card, which made copying a library quadratic in its size
                for (Player op : origGame.getPlayers()) {
                    Player np = playerMap.get(op);
                    List<Card> cards = new ArrayList<>();
                    for (Card card : op.getCardsIn(ZoneType.Library)) {
                        Card newCard = createCardCopy(newGame, playerMap.get(card.getOwner()), card, aiPlayer);
                        cardMap.put(card, newCard);
                        newCard.setTurnInController(np); // as Zone.add does for a card from outside the zone
                        newCard.setTapped(false);
                        cards.add(newCard);
                    }
                    np.getZone(ZoneType.Library).setCards(cards);
                    for (Card card : op.getCardsIn(ZoneType.Library)) {
                        Card newCard = cardMap.get(card);
                        newCard.setTurnInZone(card.getTurnInZone());
                        if (card.isPlotted()) {
                            setPlotted(newCard);
                        }
                    }
                }
                continue;
            }
            if (zone == ZoneType.Sideboard) {
                copySideboards(newGame, aiPlayer);
                continue;
            }
            for (Card card : origGame.getCardsIn(zone)) {
                addCard(newGame, zone, card, aiPlayer);
            }
            // TODO CardsAddedThisTurn is now messed up
            } finally {
                CopyCost.add("c02.zone." + zone.name(), zt, zb);
            }
        }
        costZone = "LeftThisTurn";
        long lt = CopyCost.t(), lb = CopyCost.b();
        gameObjectMap = new CopiedGameObjectMap(newGame);

        for (Card card : origGame.getCardsIn(ZoneType.Battlefield)) {
            Card otherCard = cardMap.get(card);
            otherCard.setGameTimestamp(card.getGameTimestamp());
            otherCard.setLayerTimestamp(card.getLayerTimestamp());
            otherCard.setSickness(card.hasSickness());
            otherCard.setState(card.getCurrentStateName(), false);
            if (card.isAttachedToEntity()) {
                GameEntity ge = gameObjectMap.map(card.getEntityAttachedTo());
                otherCard.setEntityAttachedTo(ge);
                ge.addAttachedCard(otherCard);
            }
            if (card.getCrewedByThisTurn() != null) {
                otherCard.setCrewedByThisTurn(card.getCrewedByThisTurn());
            }
            if (card.getCloneOrigin() != null) {
                otherCard.setCloneOrigin(cardMap.get(card.getCloneOrigin()));
            }
            if (card.getHaunting() != null) {
                otherCard.setHaunting(cardMap.get(card.getHaunting()));
            }
            if (card.getSaddledByThisTurn() != null) {
                otherCard.setSaddledByThisTurn(card.getSaddledByThisTurn());
            }
            if (card.isPaired()) {
                otherCard.setPairedWith(cardMap.get(card.getPairedWith()));
            }
            if (card.getCopiedPermanent() != null) {
                // TODO would it be safe to simply reuse the prototype?
                otherCard.setCopiedPermanent(new CardCopyService(card.getCopiedPermanent()).copyCard(false));
            }
            // TODO: Verify that the above relationships are preserved bi-directionally or not.
        }

        for (Card card : origGame.getCardsIn(ZoneType.Command)) {
            Card otherCard = cardMap.get(card);
            if (card.getEffectSource() != null) {
                // this matters for correct MayPlay matching
                otherCard.setEffectSource(cardMap.get(card.getEffectSource()));
            }
        }

        // Planechase: the planes sit in the command zone, but which of them are face up is a field of the game
        // (upstream Forge f818e4b2751)
        if (origGame.getActivePlanes() != null) {
            final List<Card> planes = new ArrayList<>();
            for (Card plane : origGame.getActivePlanes()) {
                planes.add(plane == null ? null : cardMap.get(plane));
            }
            newGame.setActivePlanes(planes);
        }

        CopyCost.add("c02.battlefieldLinks", lt, lb);
        lt = CopyCost.t(); lb = CopyCost.b();
        copyLeftThisTurn(newGame, aiPlayer);
        CopyCost.add("c02.leftThisTurn", lt, lb);
    }

    /**
     * Leaves the sideboards out of the copy when nothing in the game can reach them ({@link SideboardReach}; copy-cost
     * study 2026-12-01, item 1): a third of the cards a copy builds, and nothing the copy plays reads them. The ability ID
     * counters still move on by what the sideboard cards would have taken, so every later ID equals a full copy's. A
     * card's take is learned the first time a full copy builds it ({@link #SIDEBOARD_IDS}); until every sideboard card's
     * take is known, the sideboards are copied. Off with {@code -Dmagicdosa.copy.skipSideboard=false}.
     */
    static volatile boolean SKIP_SIDEBOARD = !"false".equals(System.getProperty("magicdosa.copy.skipSideboard"));
    /** IDs (per {@link AbilityIdCounters} kind) one card of this script takes when a copy builds it. */
    private static final Map<forge.item.IPaperCard, int[]> SIDEBOARD_IDS = new java.util.concurrent.ConcurrentHashMap<>();
    /** Copies that left the sideboards out / copied them (diagnostics). */
    static final java.util.concurrent.atomic.LongAdder SIDEBOARD_SKIPPED = new java.util.concurrent.atomic.LongAdder(),
        SIDEBOARD_COPIED = new java.util.concurrent.atomic.LongAdder();

    private void copySideboards(Game newGame, Player aiPlayer) {
        final List<Card> side = new ArrayList<>(origGame.getCardsIn(ZoneType.Sideboard));
        if (side.isEmpty()) {
            return;
        }
        int[] skip = SKIP_SIDEBOARD && !keepSideboards ? sideboardTake(side) : null;
        if (skip != null && !SideboardReach.anyIn(origGame) && !leftToSideboard()) {
            AbilityIdCounters.advance(newGame, skip);
            SIDEBOARD_SKIPPED.increment();
            return;
        }
        SIDEBOARD_COPIED.increment();
        for (Card card : side) {
            int[] before = AbilityIdCounters.read(newGame);
            addCard(newGame, ZoneType.Sideboard, card, aiPlayer);
            if (card.getPaperCard() != null && !card.isToken()) {
                SIDEBOARD_IDS.putIfAbsent(card.getPaperCard(), AbilityIdCounters.delta(before, AbilityIdCounters.read(newGame)));
            }
        }
    }

    /** What the sideboard cards together take, or null if a card's take is not known yet (or it is no plain card). */
    private static int[] sideboardTake(List<Card> side) {
        int[] sum = new int[AbilityIdCounters.KINDS];
        for (Card c : side) {
            if (c.getPaperCard() == null || c.isToken() || c.isImmutable()) {
                return null;
            }
            int[] d = SIDEBOARD_IDS.get(c.getPaperCard());
            if (d == null) {
                return null;
            }
            for (int k = 0; k < sum.length; k++) {
                sum[k] += d[k];
            }
        }
        return sum;
    }

    /** A card that left the battlefield or a graveyard this turn and is in a sideboard now: its history needs the card. */
    private boolean leftToSideboard() {
        for (List<Card> l : List.of(origGame.getLeftBattlefieldThisTurn(), origGame.getLeftGraveyardThisTurn())) {
            for (Card lki : l) {
                Card now = origGame.findById(lki.getId());
                if (now != null && now.isInZone(ZoneType.Sideboard)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Measurement only ({@link CopyCost}): the zone whose cards are being copied. */
    private String costZone = "";

    /**
     * What left the battlefield and the graveyard this turn: revolt (Fatal Push, Narnam Renegade), morbid and the like
     * read it. Without it a play that depends on it is judged in a game where nothing has happened this turn.
     */
    private void copyLeftThisTurn(Game newGame, Player aiPlayer) {
        for (int pass = 0; pass < 2; pass++) {
            final List<Card> origList = pass == 0 ? origGame.getLeftBattlefieldThisTurn() : origGame.getLeftGraveyardThisTurn();
            for (Card lki : new ArrayList<>(origList)) {
                try {
                    final Card now = origGame.findById(lki.getId());
                    Card base = now == null ? null : cardMap.get(now);
                    final boolean rebuilt = base == null;
                    if (rebuilt) {
                        // a token (it ceased to exist): rebuild it from the last known information
                        final Player owner = playerMap.get(lki.getOwner());
                        if (owner == null) {
                            continue;
                        }
                        base = createCardCopy(newGame, owner, lki, aiPlayer);
                    }
                    final Card copy = CardCopyService.getLKICopy(base);
                    if (rebuilt) {
                        // made from the rebuilt token before its abilities were bound to the copy (see traitCards)
                        traitCards.add(new Card[] {lki, copy});
                    }
                    final Player controller = lki.getController() == null ? null : playerMap.get(lki.getController());
                    if (controller != null && !controller.equals(copy.getController())) {
                        copy.setController(controller, copy.getGameTimestamp());
                    }
                    if (pass == 0) {
                        newGame.addLeftBattlefieldThisTurn(copy);
                    } else {
                        newGame.addLeftGraveyardThisTurn(copy);
                    }
                } catch (final RuntimeException e) {
                    // history is a refinement: a card that cannot be rebuilt is left out
                }
            }
        }
    }

    private static PaperCard hidden_info_card = new PaperCard(CardRules.fromScript(Lists.newArrayList("Name:hidden", "Types:Artifact", "Oracle:")), "", CardRarity.Common);
    private static final boolean PRUNE_HIDDEN_INFO = false;
    private static final boolean USE_FROM_PAPER_CARD = true;
    private Card createCardCopy(Game newGame, Player newOwner, Card c, Player aiPlayer) {
        if (!CopyCost.ON) {
            return createCardCopy0(newGame, newOwner, c, aiPlayer);
        }
        final long t0 = CopyCost.t(), b0 = CopyCost.b();
        try {
            return createCardCopy0(newGame, newOwner, c, aiPlayer);
        } finally {
            String part = "c02.card." + costZone + (c.isToken() && !c.isImmutable() ? ".token" : "");
            CopyCost.add(part, t0, b0);
            CopyCost.cards("c02.zone." + costZone, 1);
        }
    }

    private Card createCardCopy0(Game newGame, Player newOwner, Card c, Player aiPlayer) {
        if (c.isToken() && !c.isImmutable()) {
            // a token made from a token script keeps that script (its PaperToken): the copy's session identifies it
            // by it, as the real game's does (oracle_id, face); without it a copy showed every such token by its
            // fallback key (2026-12-02 root-observation check: Monk, Food tokens)
            Card result = c.getPaperCard() instanceof forge.item.PaperToken token
                ? CardFactory.getCard(token, newOwner, c.getId(), newGame)
                : new TokenInfo(c).makeOneToken(newOwner, c.getId());
            new CardCopyService(c).copyCopiableCharacteristics(result, null, null);
            // a token copy of a transforming (or otherwise multi-faced) permanent has its other faces too, and may be
            // showing one of them: without them it cannot be put back in the state it is in
            for (final CardStateName state : c.getStates()) {
                if (!result.hasState(state)) {
                    result.addAlternateState(state, false);
                    result.getState(state).copyFrom(c.getState(state), false);
                }
            }
            result.setBackSide(c.isBackSide());
            traitCards.add(new Card[] {c, result}); // its characteristics were copied from the original's
            return result;
        }
        if (USE_FROM_PAPER_CARD && !c.isImmutable() && c.getPaperCard() != null) {
            Card newCard;
            if (PRUNE_HIDDEN_INFO && aiPlayer != null && !c.getView().canBeShownTo(aiPlayer.getView())) {
                // TODO also check REVEALED_CARDS memory
                newCard = new Card(c.getId(), hidden_info_card, newGame);
                newCard.setOwner(newOwner);
            } else {
                newCard = CardFactory.getCard(c.getPaperCard(), newOwner, c.getId(), newGame);
            }
            newCard.setCommander(c.isCommander());
            return newCard;
        }

        // TODO: The above is very expensive and accounts for the vast majority of GameCopier execution time.
        // The issue is that it requires parsing the original card from scratch from the paper card. We should
        // improve the copier to accurately copy the card from its actual state, so that the paper card shouldn't
        // be needed. Once the below code accurately copies the card, remove the USE_FROM_PAPER_CARD code path.
        Card newCard;
        if (c instanceof DetachedCardEffect)
            newCard = new DetachedCardEffect((DetachedCardEffect) c, newGame, false);
        else
            newCard = new Card(c.getId(), c.getPaperCard(), newGame);
        newCard.setGamePieceType(c.getGamePieceType());
        newCard.setOwner(newOwner);
        newCard.setName(c.getName());
        newCard.setCommander(c.isCommander());
        newCard.setType(new CardType(c.getType()));
        for (StaticAbility stAb : c.getStaticAbilities()) {
            newCard.addStaticAbility(stAb.copy(newCard, true));
        }
        for (SpellAbility sa : c.getSpellAbilities()) {
            SpellAbility saCopy = sa.copy(newCard, true);
            if (saCopy != null) {
                newCard.addSpellAbility(saCopy);
            } else {
                System.err.println(sa.toString());
            }
        }
        if (c.isImmutable() && COPY_EFFECT_TRIGGERS) {
            // an effect's own triggers and replacements (copy fidelity 2026-12-02): Expressive Iteration's play
            // permission ends when the exiled card leaves exile (its ForgetOnMoved / ForgetOnCast triggers); without
            // them a copy kept the effect after the card was cast, and its root showed an effect the real one had not
            final Card effect = newCard;
            for (forge.game.trigger.Trigger t : c.getTriggers()) {
                newCard.addTrigger(keepOverridingState(t, () -> t.copy(effect, false)));
            }
            for (forge.game.replacement.ReplacementEffect re : c.getReplacementEffects()) {
                newCard.addReplacementEffect(keepOverridingState(re, () -> re.copy(effect, false)));
            }
        }
        traitCards.add(new Card[] {c, newCard}); // its abilities were copied from the original's

        return newCard;
    }

    /**
     * Effect cards keep their triggers and replacement effects in a copy (default); {@code
     * -Dmagicdosa.copy.effectTriggers=false}: only their static and spell abilities, as before.
     */
    public static volatile boolean COPY_EFFECT_TRIGGERS =
        Boolean.parseBoolean(System.getProperty("magicdosa.copy.effectTriggers", "true"));

    private void addCard(Game newGame, ZoneType zone, Card c, Player aiPlayer) {
        final Player owner = playerMap.get(c.getOwner());
        final Card newCard = createCardCopy(newGame, owner, c, aiPlayer);
        cardMap.put(c, newCard);

        // TODO ExiledWith

        Player zoneOwner = owner;
        // everything the CreatureEvaluator checks must be set here
        if (zone == ZoneType.Battlefield) {
            // TODO: Controllers' list with timestamps should be copied.
            zoneOwner = playerMap.get(c.getController());
            newCard.setController(zoneOwner, 0);

            if (c.isBattle()) {
                newCard.setProtectingPlayer(playerMap.get(c.getProtectingPlayer()));
            }

            newCard.setCameUnderControlSinceLastUpkeep(c.cameUnderControlSinceLastUpkeep());

            newCard.setPTTable(c.getSetPTTable());
            newCard.setPTCharacterDefiningTable(c.getSetPTCharacterDefiningTable());

            newCard.setPTBoost(c.getPTBoostTable());
            // TODO copy by map
            newCard.setDamage(c.getDamage());
            newCard.setDamageReceivedThisTurn(c.getDamageReceivedThisTurn());

            newCard.copyFrom(c);
            newCard.updateKeywordsCache();
            if (!c.getChangedCardTraits().isEmpty() || !c.getChangedCardKeywords().isEmpty()
                    || !c.getChangedCardTraitsByText().isEmpty() || !c.getChangedCardKeywordsByText().isEmpty()
                    || !c.getCloneStates().isEmpty() || !c.getCounters().isEmpty()) {
                traitCards.add(new Card[] {c, newCard}); // granted abilities, keywords, clone states copied from c
            }

            if (c.isTapped()) {
                newCard.setTapped(true);
            }
            if (c.isFaceDown()) {
                newCard.turnFaceDown(true);
                if (c.isManifested()) {
                    newCard.setManifested(c.getManifestedSA());
                }
                if (c.isCloaked()) {
                    newCard.setCloaked(c.getCloakedSA());
                }
            }
            if (c.isMonstrous()) {
                newCard.setMonstrous(true);
            }
            if (c.isRenowned()) {
                newCard.setRenowned(true);
            }
            if (c.isSolved()) {
                newCard.setSolved(true);
            }
            if (c.isSaddled()) {
                newCard.setSaddled(true);
            }
            if (c.isSuspected()) {
                newCard.setSuspected(true);
            }
            if (c.isPlaneswalker()) {
                for (SpellAbility sa : c.getAllSpellAbilities()) {
                    int active = sa.getActivationsThisTurn();
                    if (sa.isPwAbility() && active > 0) {
                        SpellAbility newSa = findSAInCard(sa, newCard);
                        if (newSa != null) {
                            for (int i = 0; i < active; i++) {
                                newCard.addAbilityActivated(newSa);
                            }
                        }
                    }
                }
            }

            newCard.setFlipped(c.isFlipped());
            for (Map.Entry<Long, CardCloneStates> e : c.getCloneStates().entrySet()) {
                newCard.addCloneState(e.getValue().copy(newCard, true), e.getKey());
            }

            Multiset<CounterType> counters = c.getCounters();
            if (!counters.isEmpty()) {
                newCard.setCounters(HashMultiset.create(counters));
            }
            if (c.hasChosenPlayer()) {
                newCard.setChosenPlayer(playerMap.get(c.getChosenPlayer()));
            }
            if (c.hasChosenType()) {
                newCard.setChosenType(c.getChosenType());
            }
            if (c.hasChosenType2()) {
                newCard.setChosenType2(c.getChosenType2());
            }
            if (c.hasChosenColor()) {
                newCard.setChosenColors(Lists.newArrayList(c.getChosenColors()));
            }
            if (c.hasNamedCard()) {
                newCard.setNamedCards(Lists.newArrayList(c.getNamedCards()));
            }

            newCard.setSprocket(c.getSprocket());

            newCard.setSVars(c.getSVars());
            newCard.copyChangedSVarsFrom(c);
        }

        if (zone == ZoneType.Exile && c.isFaceDown()) {
            // Face-down exile state (foretell, "exile face down" effects) must
            // survive the copy: cards rebuilt from their paper card default to
            // face up, leaking hidden information into the copied game.
            newCard.turnFaceDownNoUpdate();
            if (c.isForetold()) {
                newCard.setForetold(true);
                if (c.isForetoldCostByEffect()) {
                    newCard.setForetoldCostByEffect(true);
                }
            }
        }

        if (zone == ZoneType.Stack) {
            newGame.getStackZone().add(newCard);
        } else {
            zoneOwner.getZone(zone).add(newCard);
        }
        // adding to a zone stamps the copy's current turn: keep the original's ("entered this turn" decides, e.g., whether
        // a plotted card may be cast)
        newCard.setTurnInZone(c.getTurnInZone());
        if (c.isPlotted()) {
            // the field itself: setPlotted(true) runs a BecomesPlotted trigger
            setPlotted(newCard);
        }
    }

    private static final java.lang.reflect.Field DELAYED = declared(forge.game.trigger.TriggerHandler.class, "delayedTriggers");
    private static final java.lang.reflect.Field THIS_TURN_DELAYED = declared(forge.game.trigger.TriggerHandler.class, "thisTurnDelayedTriggers");
    private static final java.lang.reflect.Field PLAYER_DEFINED_DELAYED = declared(forge.game.trigger.TriggerHandler.class, "playerDefinedDelayedTriggers");
    private static final java.lang.reflect.Field PHASE_UNTIL = declared(forge.game.phase.Phase.class, "until");

    private static java.lang.reflect.Field declared(Class<?> c, String name) {
        try {
            java.lang.reflect.Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Delayed triggers the copy could not take over (their source has no copy); diagnostics. */
    private int delayedTriggersLeftOut;

    public int delayedTriggersLeftOut() {
        return delayedTriggersLeftOut;
    }

    /**
     * Registered delayed triggers (this turn's, later turns', a player's next turn), which Forge's copier leaves out
     * (upstream candidate), each bound to the copy's source card and players. The ones still queued as a phase command
     * (Mishra's Bauble's "next turn") are carried by {@link #copyPhaseCommands}.
     */
    @SuppressWarnings("unchecked")
    private void copyDelayedTriggers(Game newGame) {
        forge.game.trigger.TriggerHandler from = origGame.getTriggerHandler();
        forge.game.trigger.TriggerHandler to = newGame.getTriggerHandler();
        try {
            List<forge.game.trigger.Trigger> thisTurn = (List<forge.game.trigger.Trigger>) THIS_TURN_DELAYED.get(from);
            for (forge.game.trigger.Trigger t : new ArrayList<>((List<forge.game.trigger.Trigger>) DELAYED.get(from))) {
                forge.game.trigger.Trigger c = copyTrigger(t);
                if (c == null) {
                    continue;
                }
                if (thisTurn.stream().anyMatch(x -> x == t)) {
                    to.registerThisTurnDelayedTrigger(c);
                } else {
                    to.registerDelayedTrigger(c);
                }
            }
            Multimap<Player, forge.game.trigger.Trigger> byPlayer =
                (Multimap<Player, forge.game.trigger.Trigger>) PLAYER_DEFINED_DELAYED.get(from);
            for (Map.Entry<Player, forge.game.trigger.Trigger> e : new ArrayList<>(byPlayer.entries())) {
                forge.game.trigger.Trigger c = copyTrigger(e.getValue());
                Player p = playerMap.get(e.getKey());
                if (c != null && p != null) {
                    to.registerPlayerDefinedDelayedTrigger(p, c);
                }
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Cast and activation history the copy could not take over (its card has no copy); diagnostics. */
    private int castHistoryLeftOut;

    public int castHistoryLeftOut() {
        return castHistoryLeftOut;
    }

    /**
     * The spells cast this turn and last turn and the abilities activated this turn (storm counts, "your second spell
     * each turn" such as Cori-Steel Cutter's trigger, cost changes), which Forge's copier leaves out ("TODO update
     * thisTurnCast"): each entry is put on the copy's stack history with a last-known copy of the copy's card and the
     * copy's player, as MagicStack records them.
     */
    private void copyCastLists(Game newGame) {
        forge.game.zone.MagicStack from = origGame.getStack();
        forge.game.zone.MagicStack to = newGame.getStack();
        for (SpellAbility sa : from.getSpellsCastThisTurn()) {
            SpellAbility c = copyHistory(sa);
            if (c != null) {
                to.getSpellsCastThisTurn().add(c);
            }
        }
        for (Card c : from.getSpellsCastLastTurn()) {
            Card mapped = currentCopy(c);
            if (mapped == null) {
                castHistoryLeftOut++;
            } else {
                to.getSpellsCastLastTurn().add(CardCopyService.getLKICopy(mapped));
            }
        }
        for (SpellAbility sa : from.getAbilityActivatedThisTurn()) {
            SpellAbility c = copyHistory(sa);
            if (c != null) {
                to.getAbilityActivatedThisTurn().add(c);
            }
        }
    }

    private SpellAbility copyHistory(SpellAbility sa) {
        Card mapped = currentCopy(sa.getHostCard());
        if (mapped == null) {
            castHistoryLeftOut++;
            return null;
        }
        Card lki = CardCopyService.getLKICopy(mapped);
        Player activator = sa.getActivatingPlayer() == null ? null : playerMap.get(sa.getActivatingPlayer());
        SpellAbility out = activator == null ? sa.copy(lki, true) : sa.copy(lki, activator, true);
        rebind(out, null, null);
        return out;
    }

    /** The copy's card for {@code c} (an object of the original game or a last-known copy of one), or null. */
    private Card currentCopy(Card c) {
        if (c == null) {
            return null;
        }
        Card mapped = cardMap.get(c);
        if (mapped == null) {
            Card current = origGame.getCardState(c, null);
            mapped = current == null ? null : cardMap.get(current);
        }
        return mapped;
    }

    private static final java.lang.reflect.Field EXTRA_PHASES = declared(PhaseHandler.class, "extraPhases");
    private static final java.lang.reflect.Field COMBATS_THIS_TURN = declared(PhaseHandler.class, "nCombatsThisTurn");
    private static final java.lang.reflect.Field ATTACKED_THIS_TURN = declared(forge.game.card.CardDamageHistory.class, "attackedThisTurn");
    private static final java.lang.reflect.Field ATTACKS_THIS_GAME = declared(forge.game.card.CardDamageHistory.class, "attacksThisGame");
    private static final java.lang.reflect.Field ATTACKED_THIS_COMBAT = declared(forge.game.card.CardDamageHistory.class, "creatureAttackedThisCombat");
    private static final java.lang.reflect.Field ATTACKED_BATTLE = declared(forge.game.card.CardDamageHistory.class, "attackedBattleThisTurn");

    /** Extra phases and combat history the copy could not take over (an extra phase with its own delayed trigger). */
    private int combatHistoryLeftOut;

    public int combatHistoryLeftOut() {
        return combatHistoryLeftOut;
    }

    /**
     * The turn's combat history (encoder-11 survey E5, 2026-12-04): the extra phases still to come (Fear of Missing Out's
     * extra combat after this one), the number of combats this turn (first combat), each player's creatures attacked
     * this turn and with what, and each creature's attacks this turn and this game (Fear of Missing Out: "attacks for
     * the first time each turn"). Without them a copy played no extra combat and counted every attack as the first.
     */
    @SuppressWarnings("unchecked")
    private void copyCombatHistory(Game newGame) {
        PhaseHandler from = origGame.getPhaseHandler();
        PhaseHandler to = newGame.getPhaseHandler();
        try {
            COMBATS_THIS_TURN.setInt(to, COMBATS_THIS_TURN.getInt(from));
            Map<forge.game.phase.PhaseType, java.util.Stack<forge.game.phase.ExtraPhase>> src =
                (Map<forge.game.phase.PhaseType, java.util.Stack<forge.game.phase.ExtraPhase>>) EXTRA_PHASES.get(from);
            Map<forge.game.phase.PhaseType, java.util.Stack<forge.game.phase.ExtraPhase>> dst =
                (Map<forge.game.phase.PhaseType, java.util.Stack<forge.game.phase.ExtraPhase>>) EXTRA_PHASES.get(to);
            dst.clear();
            src.forEach((after, stack) -> {
                java.util.Stack<forge.game.phase.ExtraPhase> copy = new java.util.Stack<>();
                for (forge.game.phase.ExtraPhase x : stack) {
                    if (!x.getDelayedTriggers().isEmpty()) {
                        combatHistoryLeftOut++; // its "at the beginning of that phase" trigger is not copied
                    }
                    copy.push(new forge.game.phase.ExtraPhase(x.getPhase()));
                }
                dst.put(after, copy);
            });
            for (Player p : origGame.getPlayers()) {
                Player q = find(p);
                // by defender: the player's map is private; it is read through getCreaturesAttackedThisTurn(defender)
                List<GameEntity> defenders = new ArrayList<>();
                for (Player d : origGame.getPlayers()) {
                    defenders.add(d);
                }
                for (Card d : origGame.getCardsIn(ZoneType.Battlefield)) {
                    if (d.isPlaneswalker() || d.isBattle()) {
                        defenders.add(d);
                    }
                }
                for (GameEntity d : defenders) {
                    GameEntity dq = d instanceof Player dp ? find(dp) : currentCopy((Card) d);
                    for (Card c : p.getCreaturesAttackedThisTurn(d)) {
                        Card cq = currentCopy(c);
                        if (cq == null || dq == null) {
                            combatHistoryLeftOut++;
                            continue;
                        }
                        q.addCreaturesAttackedThisTurn(cq, dq);
                    }
                }
            }
            for (Map.Entry<Card, Card> e : cardMap.entrySet()) {
                forge.game.card.CardDamageHistory a = e.getKey().getDamageHistory();
                forge.game.card.CardDamageHistory b = e.getValue().getDamageHistory();
                if (a == null || b == null || a == b) {
                    continue;
                }
                ATTACKS_THIS_GAME.setInt(b, ATTACKS_THIS_GAME.getInt(a));
                ATTACKED_THIS_COMBAT.setInt(b, ATTACKED_THIS_COMBAT.getInt(a));
                ATTACKED_BATTLE.setBoolean(b, ATTACKED_BATTLE.getBoolean(a));
                List<GameEntity> was = (List<GameEntity>) ATTACKED_THIS_TURN.get(a);
                List<GameEntity> now = (List<GameEntity>) ATTACKED_THIS_TURN.get(b);
                now.clear();
                for (GameEntity d : was) {
                    GameEntity dq = d instanceof Player dp ? find(dp) : currentCopy((Card) d);
                    if (dq == null) {
                        combatHistoryLeftOut++;
                        continue;
                    }
                    now.add(dq);
                }
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * "Exile ... until this leaves the battlefield" (Seam Rip; encoder-11 survey E6, 2026-12-04): Forge keeps the exiled
     * cards in the host's until-leaves list and returns them by a command on the host, a closure over the original
     * game's objects that no copy can take over. The copy's host gets the copied cards in its list and a command of its
     * own that, when it leaves, puts each card still in exile back where the exiling ability took it from (its Origin,
     * the battlefield by default) under its owner's control. Their exiled-with links are set too. Before, removing the
     * host in a copy left the card in exile for good.
     */
    private void copyUntilLeaves(Game newGame) {
        for (Map.Entry<Card, Card> e : cardMap.entrySet()) {
            Card host = e.getKey();
            Card hostCopy = e.getValue();
            if (host.getUntilLeavesBattlefield().isEmpty()) {
                continue;
            }
            List<Card> held = new ArrayList<>();
            List<ZoneType> origins = new ArrayList<>();
            for (Card c : host.getUntilLeavesBattlefield()) {
                Card cq = currentCopy(c);
                if (cq == null) {
                    combatHistoryLeftOut++;
                    continue;
                }
                Card now = origGame.getCardState(c, null);
                forge.game.spellability.SpellAbility by = now == null ? null : now.getExiledSA();
                String origin = by == null ? null : by.getParam("Origin");
                ZoneType z = origin == null || origin.contains(",") ? ZoneType.Battlefield : ZoneType.smartValueOf(origin);
                held.add(cq);
                origins.add(z == null ? ZoneType.Battlefield : z);
            }
            magicdosa.adapter.forge.UntilLeaves.link(newGame, hostCopy, held, origins);
        }
    }

    private static final java.lang.reflect.Field PHASE_AT = declared(forge.game.phase.Phase.class, "at");
    private static final java.lang.reflect.Field[] PHASE_MAPS = {declared(forge.game.phase.Phase.class, "untilMap"),
        declared(forge.game.phase.Phase.class, "untilEndMap"), declared(forge.game.phase.Phase.class, "registerMap")};

    /** Phase commands the copy could not take over, by command class and the value it could not map (diagnostics). */
    private final Map<String, Integer> phaseCommandsLeftOut = new java.util.TreeMap<>();

    public Map<String, Integer> phaseCommandsLeftOut() {
        return phaseCommandsLeftOut;
    }

    /**
     * The commands queued on the phases ("until end of turn": a pump's revert; a delayed trigger registered at the
     * cleanup; "until your next turn"), which Forge's copier leaves out, so a copied creature kept an end-of-turn pump
     * into the next turn. A command is an opaque object (a lambda or an anonymous class): a new one of the same class is
     * made with each captured value mapped to the copy ({@link #mapCaptured}); a command holding something the copy
     * cannot map is left out and counted. Read-only reflection over Forge's fields; nothing in Forge is replaced.
     */
    @SuppressWarnings("unchecked")
    private void copyPhaseCommands(Game newGame) {
        java.util.function.Function<Game, List<forge.game.phase.Phase>> phases = g -> List.of(g.getUntap(), g.getUpkeep(),
            g.getBeginOfCombat(), g.getEndOfCombat(), g.getEndOfTurn(), g.getCleanup());
        List<forge.game.phase.Phase> from = phases.apply(origGame);
        List<forge.game.phase.Phase> to = phases.apply(newGame);
        try {
            for (int i = 0; i < from.size(); i++) {
                for (java.lang.reflect.Field list : new java.lang.reflect.Field[] {PHASE_UNTIL, PHASE_AT}) {
                    List<forge.GameCommand> src = (List<forge.GameCommand>) list.get(from.get(i));
                    List<forge.GameCommand> dst = (List<forge.GameCommand>) list.get(to.get(i));
                    for (forge.GameCommand cmd : new ArrayList<>(src)) {
                        forge.GameCommand c = remapCommand(cmd, newGame);
                        if (c != null) {
                            dst.add(c);
                        }
                    }
                }
                for (java.lang.reflect.Field map : PHASE_MAPS) {
                    Multimap<Player, forge.GameCommand> src = (Multimap<Player, forge.GameCommand>) map.get(from.get(i));
                    Multimap<Player, forge.GameCommand> dst = (Multimap<Player, forge.GameCommand>) map.get(to.get(i));
                    for (Map.Entry<Player, forge.GameCommand> e : new ArrayList<>(src.entries())) {
                        Player p = playerMap.get(e.getKey());
                        forge.GameCommand c = p == null ? null : remapCommand(e.getValue(), newGame);
                        if (c != null) {
                            dst.put(p, c);
                        }
                    }
                }
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A value with no counterpart in the copy. */
    private static final Object UNMAPPED = new Object();

    /** A command of the same class with its captured values mapped to the copy; null (counted) when one cannot be. */
    private forge.GameCommand remapCommand(forge.GameCommand cmd, Game newGame) {
        Class<?> k = cmd.getClass();
        List<java.lang.reflect.Field> fields = new ArrayList<>();
        for (java.lang.reflect.Field f : k.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                fields.add(f);
            }
        }
        Object[] values = new Object[fields.size()];
        try {
            for (int i = 0; i < fields.size(); i++) {
                fields.get(i).setAccessible(true);
                Object v = mapCaptured(fields.get(i).get(cmd), newGame);
                if (v == UNMAPPED) {
                    leftOut(k, fields.get(i).getType().getSimpleName());
                    return null;
                }
                values[i] = v;
            }
            for (java.lang.reflect.Constructor<?> c : k.getDeclaredConstructors()) {
                if (fits(c.getParameterTypes(), values)) {
                    c.setAccessible(true);
                    return (forge.GameCommand) c.newInstance(values);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            leftOut(k, e.getClass().getSimpleName());
            return null;
        }
        leftOut(k, "no constructor");
        return null;
    }

    private void leftOut(Class<?> k, String why) {
        String name = k.getName();
        int lambda = name.indexOf("$$Lambda");
        if (lambda >= 0) {
            name = name.substring(0, lambda) + "$$Lambda";
        }
        phaseCommandsLeftOut.merge(name + " (" + why + ")", 1, Integer::sum);
    }

    private static boolean fits(Class<?>[] types, Object[] values) {
        if (types.length != values.length) {
            return false;
        }
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (values[i] == null) {
                if (t.isPrimitive()) {
                    return false;
                }
                continue;
            }
            if (t.isPrimitive()) {
                t = java.lang.invoke.MethodType.methodType(t).wrap().returnType();
            }
            if (!t.isAssignableFrom(values[i].getClass())) {
                return false;
            }
        }
        return true;
    }

    /**
     * A command's captured value in the copy: cards and players to their copies, the game and its trigger handler to the
     * copy's, a delayed trigger to its copy, collections element by element, commands recursively, plain values (numbers,
     * text, enums, effect singletons) as they are; anything else is {@link #UNMAPPED}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object mapCaptured(Object v, Game newGame) {
        if (v == null || v instanceof Number || v instanceof String || v instanceof Boolean || v instanceof Character
                || v instanceof Enum) {
            return v;
        }
        if (v instanceof Card c) {
            Card m = currentCopy(c);
            return m == null ? UNMAPPED : m;
        }
        if (v instanceof Player p) {
            Player m = playerMap.get(p);
            return m == null ? UNMAPPED : m;
        }
        if (v instanceof Game) {
            return v == origGame ? newGame : UNMAPPED;
        }
        if (v instanceof forge.game.trigger.TriggerHandler) {
            return v == origGame.getTriggerHandler() ? newGame.getTriggerHandler() : UNMAPPED;
        }
        if (v instanceof forge.game.trigger.Trigger t) {
            forge.game.trigger.Trigger m = copyTrigger(t);
            return m == null ? UNMAPPED : m;
        }
        if (v instanceof forge.GameCommand g) {
            forge.GameCommand m = remapCommand(g, newGame);
            return m == null ? UNMAPPED : m;
        }
        if (v instanceof forge.game.ability.SpellAbilityEffect) {
            return v; // effect classes hold no game state
        }
        if (v instanceof java.util.Collection<?> col) {
            java.util.Collection out;
            if (v instanceof forge.game.card.CardCollection) {
                out = new forge.game.card.CardCollection();
            } else if (v instanceof java.util.Set) {
                out = new java.util.LinkedHashSet<>();
            } else {
                out = new ArrayList<>();
            }
            for (Object o : col) {
                Object m = mapCaptured(o, newGame);
                if (m == UNMAPPED) {
                    return UNMAPPED;
                }
                out.add(m);
            }
            return out;
        }
        return UNMAPPED;
    }

    /**
     * Forge's {@code Trigger.copy} and {@code ReplacementEffect.copy} clone the trait shallowly and then set the card
     * state on the clone, which {@code TriggerReplacementBase.setCardState} passes on to the overriding ability: still
     * the original's at that point. So a copy wrote the trait's card state into the original game's overriding ability
     * (a "next turn" delayed trigger's Execute lost its card state on the first copy, and later copies of the same game
     * differed from the first; upstream candidate). The original's value is put back after the copy.
     */
    static <T> T keepOverridingState(forge.game.TriggerReplacementBase from, java.util.function.Supplier<T> copy) {
        SpellAbility over = from.getOverridingAbility();
        forge.game.card.CardState saved = over == null ? null : over.getCardState();
        try {
            return copy.get();
        } finally {
            if (over != null && over.getCardState() != saved) {
                over.setCardState(saved);
            }
        }
    }

    private static final java.lang.reflect.Field CARD_CONTROLLERS =
        declared(forge.game.spellability.TargetChoices.class, "cardControllers");
    private static final java.lang.reflect.Field DIVIDED = declared(forge.game.spellability.TargetChoices.class, "dividedMap");

    /** Card states, targets and players of the original game a copied ability could not be bound to; diagnostics. */
    private int sourceRefsLeft;

    public int sourceRefsLeft() {
        return sourceRefsLeft;
    }

    /** Card states of cards outside the original game (token prototypes) left as they are; diagnostics. */
    private int outsideGameStates;

    public int outsideGameStates() {
        return outsideGameStates;
    }

    /** The first unbound references, for diagnostics. */
    private final List<String> sourceRefsSample = new ArrayList<>();

    public List<String> sourceRefsSample() {
        return sourceRefsSample;
    }

    private void leftUnbound(Object what) {
        sourceRefsLeft++;
        if (sourceRefsSample.size() < 5) {
            sourceRefsSample.add(String.valueOf(what));
        }
    }

    private boolean ofOrigin(Card c) {
        return c != null && c.getGame() == origGame;
    }

    /**
     * The copy's counterpart of a card state of the original game: the same state (by name; the original state when it
     * was the card's original one) of the copy's card. Forge's ability and trigger copies keep the original's card
     * state, so a copy's {@code getOriginalHost} ("Defined$ OriginalHost", exiled-with, copied-trait checks) was a
     * card of the original game (2026-12-13). {@code self}, when given, is the original card being copied as {@code
     * selfCopy} (not in the card map yet, or gone from the original game).
     */
    private forge.game.card.CardState mapState(forge.game.card.CardState cs, Card self, Card selfCopy) {
        if (cs == null || !ofOrigin(cs.getCard())) {
            return cs;
        }
        Card c = cs.getCard();
        // the card being copied, or another object of it (a token that left the game: its last-known information)
        Card m = self != null && (c == self || c.getId() == self.getId()) ? selfCopy : currentCopy(c);
        if (m == null && c.getZone() == null && origGame.findById(c.getId()) == null) {
            // a card that is no object of the game: the prototype a token was made from (Forge's
            // resetOriginalHost leaves a token's keyword traits, a Monk's prowess, on it). It never changes, and
            // the original's traits point at it too, so the copy keeps it.
            outsideGameStates++;
            return cs;
        }
        if (m == null) {
            leftUnbound("card state of " + c + " in " + c.getZone());
            return cs;
        }
        CardStateName name = cs.getStateName();
        forge.game.card.CardState out = null;
        if (c.getOriginalState(name) == cs && m.hasState(name)) {
            out = m.getOriginalState(name);
        } else if (m.hasState(name)) {
            out = m.getState(name);
        }
        return out == null ? m.getCurrentState() : out;
    }

    private Player mapPlayer(Player p) {
        if (p == null || p.getGame() != origGame) {
            return p;
        }
        Player m = playerMap.get(p);
        if (m == null) {
            leftUnbound("player " + p);
            return p;
        }
        return m;
    }

    private GameObject mapTarget(GameObject o) {
        if (o instanceof Player p) {
            return mapPlayer(p);
        }
        if (o instanceof Card c && ofOrigin(c)) {
            Card m = currentCopy(c);
            if (m == null) {
                leftUnbound("target " + c);
                return c;
            }
            return m;
        }
        if (o instanceof SpellAbility sa) {
            SpellAbility m = stackMap.get(sa);
            return m == null ? sa : m;
        }
        return o;
    }

    /**
     * Binds a copied ability (with its sub-abilities and additional abilities) to the copy: its card state, targets
     * (with the controllers and divisions recorded for them), targeting player and granting ability. Forge's {@code
     * SpellAbility.copy} keeps all of these from the original, so copies of history entries, delayed triggers and
     * effects pointed into the game they were copied from.
     */
    @SuppressWarnings("unchecked")
    private void rebind(SpellAbility sa, Card self, Card selfCopy) {
        java.util.Set<SpellAbility> seen = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<SpellAbility> todo = new java.util.ArrayDeque<>();
        if (sa != null) {
            todo.add(sa);
        }
        while (!todo.isEmpty()) {
            SpellAbility x = todo.poll();
            if (!seen.add(x)) {
                continue;
            }
            x.setCardState(mapState(x.getCardState(), self, selfCopy));
            Player activator = x.getActivatingPlayer();
            if (activator != null && activator.getGame() == origGame) {
                try {
                    // the field itself: setActivatingPlayer passes the player down to every sub-ability
                    ACTIVATING.set(x, mapPlayer(activator));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
            if (x.getTargetingPlayer() != null) {
                x.setTargetingPlayer(mapPlayer(x.getTargetingPlayer()));
            }
            forge.game.spellability.TargetChoices tc = x.getTargets();
            if (tc != null && !tc.isEmpty()) {
                try {
                    forge.game.spellability.TargetChoices out = new forge.game.spellability.TargetChoices();
                    for (GameObject o : tc) {
                        out.add(mapTarget(o));
                    }
                    Map<Card, Player> controllers = (Map<Card, Player>) CARD_CONTROLLERS.get(out);
                    controllers.clear();
                    for (Map.Entry<Card, Player> e : ((Map<Card, Player>) CARD_CONTROLLERS.get(tc)).entrySet()) {
                        controllers.put((Card) mapTarget(e.getKey()), mapPlayer(e.getValue()));
                    }
                    Map<GameObject, Integer> divided = (Map<GameObject, Integer>) DIVIDED.get(out);
                    for (Map.Entry<GameObject, Integer> e : ((Map<GameObject, Integer>) DIVIDED.get(tc)).entrySet()) {
                        divided.put(mapTarget(e.getKey()), e.getValue());
                    }
                    x.setTargets(out);
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
            SpellAbility grantor = x.getOriginalAbility() == null ? null : grantorOriginal(x);
            if (grantor != null && grantor.getHostCard() != null && ofOrigin(grantor.getHostCard())) {
                Card host = currentCopy(grantor.getHostCard());
                SpellAbility m = host == null ? null : findSAInCard(grantor, host);
                if (m == null) {
                    leftUnbound("granting ability " + grantor);
                } else {
                    x.setOriginalAbility(m);
                }
            }
            if (x.getSubAbility() != null) {
                todo.add(x.getSubAbility());
            }
            for (String k : new java.util.TreeSet<>(x.getAdditionalAbilities().keySet())) {
                todo.add(x.getAdditionalAbilities().get(k));
            }
            for (String k : new java.util.TreeSet<>(x.getAdditionalAbilityLists().keySet())) {
                todo.addAll(x.getAdditionalAbilityLists().get(k));
            }
        }
    }

    private static final java.lang.reflect.Field GRANTOR_ORIGINAL = declared(SpellAbility.class, "grantorOriginal");
    private static final java.lang.reflect.Field ACTIVATING = declared(SpellAbility.class, "activatingPlayer");

    private static SpellAbility grantorOriginal(SpellAbility sa) {
        try {
            return (SpellAbility) GRANTOR_ORIGINAL.get(sa);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Binds a copied trigger or replacement effect to the copy: its own card state (set without passing it on to its
     * overriding ability, which keeps its own) and its overriding ability.
     */
    private void rebindTrait(forge.game.TriggerReplacementBase t, Card self, Card selfCopy) {
        SpellAbility over = t.getOverridingAbility();
        forge.game.card.CardState overState = over == null ? null : over.getCardState();
        t.setCardState(mapState(t.getCardState(), self, selfCopy));
        if (over != null) {
            over.setCardState(overState);
            rebind(over, self, selfCopy);
        }
    }

    /** Copied cards whose abilities may still hold the original's card states (original, copy); bound after the cards. */
    private final List<Card[]> traitCards = new ArrayList<>();

    /**
     * Binds the abilities of a card copied from the original's characteristics (a token, an effect, a permanent's
     * granted abilities, keywords and clone states, which {@code Card.copyFrom} copies) to the copy: Forge's trait copies
     * keep the original's card state (a Monk token's prowess trigger pointed at the original token's state).
     */
    private void rebindCardTraits(Card orig, Card copy) {
        java.util.Set<Object> traits = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (CardStateName n : copy.getStates()) {
            forge.game.card.CardState st = copy.getState(n);
            if (st == null) {
                continue;
            }
            traits.addAll(st.getTriggers());
            traits.addAll(st.getReplacementEffects());
            traits.addAll(st.getStaticAbilities());
            traits.addAll(st.getSpellAbilities());
            // the keywords the state's keyword cache is rebuilt from (a token's prowess)
            for (forge.game.keyword.KeywordInterface k : st.getIntrinsicKeywords()) {
                keywordTraits(k, traits);
            }
        }
        // granted abilities and keywords, as kept in the change tables the views are built from
        java.util.List<forge.game.card.ICardTraitChanges> changes = new ArrayList<>(copy.getChangedCardTraits().values());
        changes.addAll(copy.getChangedCardTraitsByText().values());
        for (forge.game.card.ICardTraitChanges ch : changes) {
            traits.addAll(ch.applyTrigger(new ArrayList<>()));
            traits.addAll(ch.applyReplacementEffect(new ArrayList<>()));
            traits.addAll(ch.applyStaticAbility(new ArrayList<>()));
            traits.addAll(ch.applySpellAbility(new ArrayList<>()));
        }
        java.util.List<forge.game.keyword.IKeywordsChange> kwChanges = new ArrayList<>(copy.getChangedCardKeywords().values());
        kwChanges.addAll(copy.getChangedCardKeywordsByText().values());
        for (forge.game.keyword.IKeywordsChange ch : kwChanges) {
            forge.game.keyword.KeywordCollection kws = new forge.game.keyword.KeywordCollection();
            ch.applyKeywords(kws);
            for (forge.game.keyword.KeywordInterface k : kws) {
                keywordTraits(k, traits);
            }
        }
        for (Object t : traits) {
            if (t instanceof forge.game.TriggerReplacementBase tr) {
                rebindTrait(tr, orig, copy);
            } else if (t instanceof SpellAbility sa) {
                rebind(sa, orig, copy);
            } else if (t instanceof StaticAbility sa) {
                sa.setCardState(mapState(sa.getCardState(), orig, copy));
            }
        }
    }

    private static void keywordTraits(forge.game.keyword.KeywordInterface k, java.util.Set<Object> traits) {
        traits.addAll(k.getTriggers());
        traits.addAll(k.getReplacements());
        traits.addAll(k.getStaticAbilities());
        traits.addAll(k.getAbilities());
    }

    /**
     * A copy of a delayed trigger's spawning ability. Forge's is a last-known copy of the ability that made the trigger
     * (DelayedTriggerEffect), whose parent is still that ability's parent: the copy's gets the copy of that parent,
     * found in a copy of the root ability (a copy of the sub-ability alone kept the original's parent).
     */
    private SpellAbility copySpawning(SpellAbility spawning, Card newHost) {
        SpellAbility spawn = spawning.copy(newHost, true);
        rebind(spawn, null, null);
        SpellAbility parent = spawning.getParent();
        if (parent != null && spawn instanceof forge.game.spellability.AbilitySub sub) {
            SpellAbility root = parent.getRootAbility();
            SpellAbility rootCopy = root.copy(newHost, true);
            rebind(rootCopy, null, null);
            SpellAbility parentCopy = counterpart(parent, root, rootCopy);
            if (parentCopy == null) {
                leftUnbound("parent of " + spawning);
            } else {
                sub.setParent(parentCopy);
            }
        }
        return spawn;
    }

    /** The ability at the place in {@code toRoot}'s tree where {@code from} is in {@code fromRoot}'s; null if none. */
    private static SpellAbility counterpart(SpellAbility from, SpellAbility fromRoot, SpellAbility toRoot) {
        if (fromRoot == from) {
            return toRoot;
        }
        if (fromRoot == null || toRoot == null) {
            return null;
        }
        SpellAbility m = fromRoot.getSubAbility() == null ? null : counterpart(from, fromRoot.getSubAbility(), toRoot.getSubAbility());
        if (m != null) {
            return m;
        }
        for (Map.Entry<String, SpellAbility> e : fromRoot.getAdditionalAbilities().entrySet()) {
            m = counterpart(from, e.getValue(), toRoot.getAdditionalAbilities().get(e.getKey()));
            if (m != null) {
                return m;
            }
        }
        for (Map.Entry<String, List<forge.game.spellability.AbilitySub>> e : fromRoot.getAdditionalAbilityLists().entrySet()) {
            List<forge.game.spellability.AbilitySub> to = toRoot.getAdditionalAbilityLists().get(e.getKey());
            for (int i = 0; to != null && i < e.getValue().size() && i < to.size(); i++) {
                m = counterpart(from, e.getValue().get(i), to.get(i));
                if (m != null) {
                    return m;
                }
            }
        }
        return null;
    }

    /** A copy of a delayed trigger bound to the copy's source card and players; null when its source has no copy. */
    private forge.game.trigger.Trigger copyTrigger(forge.game.trigger.Trigger t) {
        Card host = t.getHostCard();
        Card newHost = host == null ? null : cardMap.get(host);
        if (newHost == null && host != null) {
            Card current = origGame.getCardState(host, null);
            newHost = current == null ? null : cardMap.get(current);
        }
        if (newHost == null) {
            delayedTriggersLeftOut++;
            return null;
        }
        SpellAbility over = t.getOverridingAbility();
        SpellAbility newOver = null;
        if (over != null) {
            Player activator = over.getActivatingPlayer() == null ? null : playerMap.get(over.getActivatingPlayer());
            newOver = activator == null ? over.copy(newHost, true) : over.copy(newHost, activator, true);
        }
        final Card host0 = newHost;
        final SpellAbility over0 = newOver;
        forge.game.trigger.Trigger c = keepOverridingState(t, () -> t.copy(host0, true, false, over0));
        rebindTrait(c, null, null);
        if (t.getSpawningAbility() != null) {
            SpellAbility spawn = copySpawning(t.getSpawningAbility(), newHost);
            Player activator = spawn.getActivatingPlayer() == null ? null : playerMap.get(spawn.getActivatingPlayer());
            if (activator != null) {
                spawn.setActivatingPlayer(activator);
            }
            c.setSpawningAbility(spawn);
        }
        c.setActiveZone(null);
        return c;
    }

    private static final java.lang.reflect.Field PLOTTED;

    static {
        try {
            PLOTTED = Card.class.getDeclaredField("plotted");
            PLOTTED.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void setPlotted(Card c) {
        try {
            PLOTTED.setBoolean(c, true);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Full P4 (2026-12-02, delegation removal): triggered abilities on the stack are copied (rebuilt on the copied
     * source with their triggering objects, targets and paid lists mapped). Off ({@code
     * -Dmagicdosa.copy.stackTriggers=false}): a stack holding one cannot be copied, as before.
     */
    public static boolean copyStackTriggers() {
        return Boolean.parseBoolean(System.getProperty("magicdosa.copy.stackTriggers", "true"));
    }

    /**
     * Whether {@link #withStack} copies every item of this game's stack: spells and activated abilities, and (full P4)
     * triggered abilities whose objects are all still in the game; not triggers waiting to be put on it or copies of
     * spells and abilities (search does not start from a stack it cannot hold).
     */
    public static boolean stackCopyable(Game game) {
        return stackNotCopyable(game) == null;
    }

    /** Why {@link #withStack} cannot copy this game's stack (a short cause, for the counts), or null if it can. */
    public static String stackNotCopyable(Game game) {
        if (game.getStack().hasSimultaneousStackEntries()) {
            return "triggers waiting to be put on the stack"; // the copy would ask their order first
        }
        for (SpellAbilityStackInstance si : game.getStack()) {
            SpellAbility sa = si.getSpellAbility();
            if (sa.isCopied()) {
                return "a copy of a spell or ability";
            }
            if (sa.isTrigger() || sa.isWrapper()) {
                String why = copyStackTriggers() ? triggerNotCopyable(game, sa) : "a triggered ability";
                if (why != null) {
                    return why;
                }
            } else if (!(sa.isSpell() || sa.isActivatedAbility())) {
                return "neither a spell nor an ability (" + sa.getClass().getSimpleName() + ")";
            }
        }
        return null;
    }

    /** Why this triggered ability on the stack cannot be copied, or null. */
    private static String triggerNotCopyable(Game game, SpellAbility sa) {
        if (!(sa instanceof forge.game.trigger.WrappedAbility w) || w.getTrigger() == null) {
            return "a triggered ability not wrapped with its trigger";
        }
        if (sa.getHostCard() == null) {
            return "a triggered ability without a source";
        }
        if (!COPY_GONE_SOURCES && game.getCardState(sa.getHostCard(), null) == null) {
            return "a triggered ability whose source left the game";
        }
        for (Map.Entry<forge.game.ability.AbilityKey, Object> e : w.getTriggeringObjects().entrySet()) {
            String why = objectNotCopyable(game, e.getValue());
            if (why != null) {
                return "a triggered ability whose triggering object " + e.getKey() + " is " + why;
            }
        }
        for (SpellAbility s = w.getWrappedAbility(); s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                for (GameObject t : s.getTargets()) {
                    if (objectNotCopyable(game, t) != null) {
                        return "a triggered ability whose target left the game";
                    }
                }
            }
        }
        if (w.getPaidHash() != null) {
            for (CardCollection paid : w.getPaidHash().values()) {
                if (objectNotCopyable(game, paid) != null) {
                    return "a triggered ability whose paid card left the game";
                }
            }
        }
        return null;
    }

    /** Why a triggering object, target or paid card has no copy (it left the game, or a kind not mapped), or null. */
    private static String objectNotCopyable(Game game, Object o) {
        if (o == null || o instanceof Player || o instanceof SpellAbility || o instanceof Number || o instanceof String
                || o instanceof Boolean || o instanceof Enum<?>) {
            return null; // an ability that cannot be mapped is left out (stackTriggersObjectsLeftOut)
        }
        if (o instanceof Card c) {
            return !COPY_GONE_SOURCES && game.getCardState(c, null) == null ? "a card that left the game" : null;
        }
        if (o instanceof CardCollectionView || o instanceof List<?>) {
            for (Object x : (Iterable<?>) o) {
                String why = objectNotCopyable(game, x);
                if (why != null) {
                    return why;
                }
            }
            return null;
        }
        return "of a kind not copied (" + o.getClass().getSimpleName() + ")";
    }

    /** Triggering objects (abilities) of copied triggered abilities that had no copy and were left out; diagnostics. */
    private int stackTriggersObjectsLeftOut;

    public int stackTriggersObjectsLeftOut() {
        return stackTriggersObjectsLeftOut;
    }

    /** A card of the original game in the copy: its copy, or the copy of the card it is now (an LKI, a moved card). */
    private Card mapLoose(Card c) {
        Card m = cardMap.get(c);
        if (m == null) {
            Card current = origGame.getCardState(c, null);
            m = current == null ? null : cardMap.get(current);
        }
        if (m == null && COPY_GONE_SOURCES && origGame.getCardState(c, null) == null) {
            m = lkiCopy(c);
        }
        if (m == null) {
            throw new IllegalStateException("triggered ability on the stack: no copy of " + c + describeUnmapped(c));
        }
        return m;
    }

    /**
     * Full P4 (2026-12-02): a triggered ability on the stack whose source has left the game (a Monk token killed with its
     * prowess trigger waiting), or whose triggering object, target or paid card has, is copied with a last-known-
     * information copy of that card: made in the copy as the card was, in no zone, so the ability resolves as it would
     * in the real game (a pump of a source that is gone does nothing, a gone target makes it fizzle). Off ({@code
     * -Dmagicdosa.copy.goneSources=false}): such a stack cannot be copied and the root is delegated, as before.
     */
    public static final boolean COPY_GONE_SOURCES =
        Boolean.parseBoolean(System.getProperty("magicdosa.copy.goneSources", "true"));

    /** The game {@link #copyStack} is copying into (where {@link #lkiCopy} makes its cards). */
    private Game stackGame;

    /** Last-known-information copies of cards that have left the original game, one per card. */
    private final Map<Card, Card> lkiCopies = new HashMap<>();

    /** Triggered abilities copied with an LKI copy of a card that left the game (diagnostics). */
    private int goneSourceCopies;

    public int goneSourceCopies() {
        return goneSourceCopies;
    }

    private Card lkiCopy(Card c) {
        return lkiCopies.computeIfAbsent(c, k -> {
            Player owner = playerMap.get(k.getOwner());
            Card lki = createCardCopy(stackGame, owner, k, null);
            if (k.getController() != null) {
                lki.setController(playerMap.get(k.getController()), 0);
            }
            lki.setLKICMC(k.getCMC());
            for (Card[] pair : traitCards) {
                rebindCardTraits(pair[0], pair[1]);
            }
            traitCards.clear();
            goneSourceCopies++;
            return lki;
        });
    }

    /** A triggering object, target or paid card of the original game, mapped to the copy (see objectNotCopyable). */
    private Object mapObject(Object o) {
        if (o instanceof Player p) {
            return playerMap.get(p);
        }
        if (o instanceof Card c) {
            return mapLoose(c);
        }
        if (o instanceof SpellAbility sa) {
            SpellAbility m = stackMap.get(sa);
            if (m == null && sa.getHostCard() != null && origGame.getCardState(sa.getHostCard(), null) != null) {
                m = findSAInCard(sa, mapLoose(sa.getHostCard()));
            }
            if (m == null) {
                stackTriggersObjectsLeftOut++;
            }
            return m;
        }
        if (o instanceof CardCollectionView cards) {
            CardCollection out = new CardCollection();
            for (Card c : cards) {
                out.add(mapLoose(c));
            }
            return out;
        }
        if (o instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object x : list) {
                Object m = mapObject(x);
                if (m != null) {
                    out.add(m);
                }
            }
            return out;
        }
        return o;
    }

    /**
     * Full P4: a copy of a triggered ability on the original's stack, on the copied source: the wrapped ability copied
     * for the copy's player, its trigger copied (the intervening-if check on resolution), the optional-trigger decider,
     * triggering objects, targets (down the sub-ability chain) and paid lists mapped to the copy.
     */
    private SpellAbility copyTriggered(forge.game.trigger.WrappedAbility w, Card newHost) {
        SpellAbility inner = w.getWrappedAbility();
        Player activator = playerMap.get(inner.getActivatingPlayer());
        SpellAbility newInner = inner.copy(newHost, activator, false, true);
        Map<forge.game.ability.AbilityKey, Object> objects = forge.game.ability.AbilityKey.newMap();
        for (Map.Entry<forge.game.ability.AbilityKey, Object> e : inner.getTriggeringObjects().entrySet()) {
            Object m = mapObject(e.getValue());
            if (m != null) {
                objects.put(e.getKey(), m);
            }
        }
        newInner.setTriggeringObjects(objects);
        for (SpellAbility from = inner, to = newInner; from != null && to != null;
                from = from.getSubAbility(), to = to.getSubAbility()) {
            if (from.usesTargeting()) {
                to.resetTargets();
                for (GameObject t : from.getTargets()) {
                    GameObject m = t instanceof SpellAbility sa ? stackMap.get(sa) : (GameObject) mapObject(t);
                    if (m == null) {
                        throw new IllegalStateException("triggered ability on the stack: no copy of its target " + t);
                    }
                    to.getTargets().add(m);
                }
            }
        }
        if (inner.getPaidHash() != null) {
            TreeBasedTable<String, Boolean, CardCollection> paid = TreeBasedTable.create();
            for (Table.Cell<String, Boolean, CardCollection> cell : inner.getPaidHash().cellSet()) {
                paid.put(cell.getRowKey(), cell.getColumnKey(), (CardCollection) mapObject(cell.getValue()));
            }
            newInner.setPaidHash(paid);
        }
        forge.game.trigger.Trigger t = w.getTrigger();
        SpellAbility over = t.getOverridingAbility();
        SpellAbility newOver = over == null ? null
            : over.getActivatingPlayer() == null ? over.copy(newHost, true)
            : over.copy(newHost, playerMap.get(over.getActivatingPlayer()), true);
        forge.game.trigger.Trigger newTrigger = keepOverridingState(t, () -> t.copy(newHost, true, false, newOver));
        rebind(newInner, null, null);
        rebindTrait(newTrigger, null, null);
        Player decider = w.getDecider() == null ? null : playerMap.get(w.getDecider());
        forge.game.trigger.WrappedAbility out = new forge.game.trigger.WrappedAbility(newTrigger, newInner, decider);
        out.setActivatingPlayer(activator);
        out.setStackDescription(w.getStackDescription());
        return out;
    }

    private static SpellAbility findSAInCard(SpellAbility sa, Card c) {
        String saDesc = sa.getDescription();
        for (SpellAbility cardSa : c.getAllSpellAbilities()) {
            if (saDesc.equals(cardSa.getDescription())) {
                return cardSa;
            }
        }
        return null;
    }

    /**
     * For copying combat: a planeswalker or battle that left the game while attacked (a token that died, rule 506.4c)
     * stays among Combat's attackable defenders, where Forge's Combat copy maps it and fails ("Couldn't map Jace
     * Token", 2026-11-10; it already uses a stand-in for the attacked-by entries). Such a card gets the same stand-in
     * here: id -1, its name and controller, in no zone. Forge issue: upstream PR candidate.
     */
    private class CombatObjectMap implements IEntityMap {
        private final Game copiedGame;

        CombatObjectMap(Game copiedGame) {
            this.copiedGame = copiedGame;
        }

        @Override
        public Game getGame() {
            return copiedGame;
        }

        @Override
        public GameObject map(GameObject o) {
            if (o instanceof Card c && !cardMap.containsKey(c) && origGame.getCardState(c, null) == null) {
                return standIn(c, copiedGame);
            }
            return find(o);
        }
    }

    private class CopiedGameObjectMap implements IEntityMap {
        private final Game copiedGame;

        public CopiedGameObjectMap(Game copiedGame) {
            this.copiedGame = copiedGame;
        }

        @Override
        public Game getGame() {
            return copiedGame;
        }

        @Override
        public GameObject map(GameObject o) {
            return find(o);
        }
    }

    /**
     * Maps what a static effect refers to, as far as the copy has it: a card is looked up by identity, then by id (a
     * card that changed zones is a new object with the same id), and what is not there is left out instead of throwing.
     * Only for undoing effects; {@link #find} stays strict for everything that must exist in the copy.
     */
    private IEntityMap lenientMap(final Game newGame) {
        final Map<Integer, Card> byId = new HashMap<>();
        for (final Card c : newGame.getCardsInGame()) {
            byId.put(c.getId(), c);
        }
        return new IEntityMap() {
            @Override
            public Game getGame() {
                return newGame;
            }

            @Override
            public GameObject map(final GameObject o) {
                if (o instanceof Card) {
                    final Card found = cardMap.get(o);
                    return found != null ? found : byId.get(((Card) o).getId());
                }
                if (o instanceof Player) {
                    return playerMap.get(o);
                }
                return null;
            }

            @Override
            public CardCollection mapCollection(final CardCollectionView cards) {
                final CardCollection out = new CardCollection();
                for (final Card c : cards) {
                    final Card m = map(c);
                    if (m != null) {
                        out.add(m);
                    }
                }
                return out;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T extends GameObject> List<T> mapList(final List<T> objects) {
                final List<T> out = new ArrayList<>();
                for (final T o : objects) {
                    final GameObject m = map(o);
                    if (m != null) {
                        out.add((T) m);
                    }
                }
                return out;
            }
        };
    }

    public <T extends GameObject> T find(T o) {
        if (origGame != null && origGame.EXPERIMENTAL_RESTORE_SNAPSHOT) {
            return (T) snapshot.find(o);
        }

        T result = null;
        if (o instanceof Card) {
            result = (T) cardMap.get(o);
            if (result != null) {
                return result;
            } else {
                System.out.println("Couldn't map " + o + "/" + System.identityHashCode(o));
            }
        } else if (o instanceof Player) {
            result = (T) playerMap.get(o);
            if (result != null)
                return result;
        } else if (o instanceof SpellAbility) {
            // a spell on the stack (the target of a counterspell), only known when the stack was copied
            result = (T) stackMap.get(o);
            if (result != null)
                return result;
        }
        if (o != null)
            throw new RuntimeException("Couldn't map " + o + "/" + System.identityHashCode(o) + describeUnmapped(o));
        return result;
    }
    /** Where an object that has no copy is (diagnostics for "Couldn't map"). */
    private String describeUnmapped(GameObject o) {
        if (!(o instanceof Card c)) {
            return " (" + o.getClass().getSimpleName() + ")";
        }
        Card current = origGame.getCardState(c, null);
        return " zone=" + (c.getZone() == null ? "none" : c.getZone().getZoneType())
            + " lki=" + c.isLKI() + " current=" + (current == null ? "none" : current == c ? "same"
                : "other in " + (current.getZone() == null ? "none" : current.getZone().getZoneType()));
    }

    public GameObject reverseFind(GameObject o) {
        if (origGame != null && origGame.EXPERIMENTAL_RESTORE_SNAPSHOT) {
            return snapshot.reverseFind(o);
        }

        GameObject result = cardMap.inverse().get(o);
        if (result != null)
            return result;
        // TODO: Have only one GameObject map?
        return playerMap.inverse().get(o);
    }
}
