package magicdosa.adapter.forge;

import forge.card.MagicColor;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;
import forge.game.mana.ManaPool;
import forge.game.mana.Mana;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.CombatState;
import magicdosa.protocol.v1.Counter;
import magicdosa.protocol.v1.DayNight;
import magicdosa.protocol.v1.Designation;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.HiddenIdentity;
import magicdosa.protocol.v1.LibraryOrder;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.DeckList;
import magicdosa.protocol.v1.StackItem;
import magicdosa.protocol.v1.StackItemKind;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.Zone;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Builds one seat's {@link Observation} and the {@link Privileged} block from a Forge game (design: 관측 스키마). */
final class ObservationBuilder {
    private final ForgeGameSession session;

    ObservationBuilder(ForgeGameSession session) {
        this.session = session;
    }

    Observation build(int viewerSeat) {
        Game game = session.game();
        Player viewer = session.player(viewerSeat);
        Observation.Builder b = Observation.newBuilder()
            .setViewerSeat(viewerSeat)
            .setMatch(matchContext(viewerSeat))
            .setGame(global(game));
        for (Player p : game.getRegisteredPlayers()) {
            b.addPlayers(playerState(p));
        }
        b.addAllObjects(objects(game, viewer));
        for (SpellAbilityStackInstance si : game.getStack()) {
            b.addStack(stackItem(si));
        }
        Combat combat = game.getPhaseHandler().getCombat();
        if (combat != null) {
            b.setCombat(combat(combat));
        }
        b.addAllEffects(session.facts().effects()); // Q5: Forge can list every effect
        b.addAllPotentialCasts(session.potentialCasts(viewerSeat));
        return b.setEffectsProvided(true).build();
    }

    /**
     * Every object the viewer can name, by player and zone. A library is listed in entity ID order, not in its real
     * order: the real order is hidden information (Privileged.libraries), and a seat knows a card's place only from its
     * stated position (GameObject.position / library_position). Other zones keep the engine's order.
     */
    List<magicdosa.protocol.v1.GameObject> objects(Game game, Player viewer) {
        List<magicdosa.protocol.v1.GameObject> out = new java.util.ArrayList<>();
        List<magicdosa.protocol.v1.GameObject> library = new java.util.ArrayList<>();
        Player libraryOwner = null;
        exiledUntil = exiledUntilLeaves(game);
        for (Card c : EntityIds.allCards(game)) {
            if (c.getZone() != null && c.getZone().is(ZoneType.Stack) && c.isCopiedSpell()) {
                continue; // spell copies are stack items only
            }
            boolean inLibrary = c.getZone() != null && c.getZone().is(ZoneType.Library);
            if (!library.isEmpty() && (!inLibrary || c.getZone().getPlayer() != libraryOwner)) {
                flushLibrary(library, out);
            }
            if (inLibrary) {
                libraryOwner = c.getZone().getPlayer();
                library.add(object(c, viewer));
            } else {
                out.add(object(c, viewer));
            }
        }
        flushLibrary(library, out);
        return out;
    }

    /** Protocol 36 (E6): for this observation, each exiled card's host it returns from ("until ~ leaves"). */
    private Map<Card, Card> exiledUntil = Map.of();

    /**
     * Protocol 36 (encoder 11 item E6): exiled cards that return when a battlefield object leaves (Seam Rip). Forge
     * keeps them on the host ({@code Card.getUntilLeavesBattlefield}); an entry counts while the same object is still
     * in exile (a card cast from exile, or moved, is a new object).
     */
    static Map<Card, Card> exiledUntilLeaves(Game game) {
        Map<Card, Card> out = new java.util.IdentityHashMap<>();
        for (Player p : game.getRegisteredPlayers()) {
            for (Card host : p.getCardsIn(ZoneType.Battlefield)) {
                for (Card c : host.getUntilLeavesBattlefield()) {
                    Card now = game.getCardState(c, null);
                    if (now != null && now.isInZone(ZoneType.Exile) && now.equalsWithGameTimestamp(c)) {
                        out.put(now, host);
                    }
                }
            }
        }
        return out;
    }

    private static final java.lang.reflect.Field EXTRA_PHASES;

    static {
        try {
            EXTRA_PHASES = forge.game.phase.PhaseHandler.class.getDeclaredField("extraPhases");
            EXTRA_PHASES.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Protocol 36 (encoder 11 item E5): additional combat phases added to this turn that have not begun. Forge keeps
     * the added phases as stacks keyed by the phase they follow; each additional combat starts with a beginning of
     * combat step, popped when it begins.
     */
    @SuppressWarnings("unchecked")
    static int extraCombatsPending(Game game) {
        Map<PhaseType, java.util.Stack<forge.game.phase.ExtraPhase>> extra;
        try {
            extra = (Map<PhaseType, java.util.Stack<forge.game.phase.ExtraPhase>>) EXTRA_PHASES.get(game.getPhaseHandler());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        int n = 0;
        for (java.util.Stack<forge.game.phase.ExtraPhase> s : extra.values()) {
            for (forge.game.phase.ExtraPhase x : s) {
                if (x.getPhase() == PhaseType.COMBAT_BEGIN) {
                    n++;
                }
            }
        }
        return n;
    }

    private static void flushLibrary(List<magicdosa.protocol.v1.GameObject> library, List<magicdosa.protocol.v1.GameObject> out) {
        library.sort(java.util.Comparator.comparingLong(magicdosa.protocol.v1.GameObject::getId));
        out.addAll(library);
        library.clear();
    }

    /**
     * Shadow game: the real game's match context as its seat {@code fixedViewer} sees it, used as is for that seat (it
     * does not change during a game); the other seat's is {@link #forOtherSeat derived} from it.
     */
    private MatchContext fixedContext;
    private int fixedViewer = -1;
    private final java.util.Map<Integer, MatchContext> derivedByViewer = new java.util.HashMap<>();

    void fixMatchContext(MatchContext context, int viewer) {
        this.fixedContext = context;
        this.fixedViewer = viewer;
        derivedByViewer.clear();
    }

    /**
     * The match context seat {@code seat} sees, from the one {@code viewer} sees (audit 12-14 S2): the public part as is
     * (match, game number, score, starting seat, clock, every seat's registered 60 and 15); {@code current_deck} only on
     * the seat's own entry, its 60 in this game (a shadow's: the belief sample); {@code seen_in_earlier_games} left out
     * (what the viewer saw of the other seat, not what that seat saw). Before, a search copy built the other seat's from
     * the shadow's decks (each seat's current 60 as its main), so in games 2 and 3 it knew the root seat's sideboarding.
     */
    MatchContext forOtherSeat(MatchContext viewers, int seat) {
        MatchContext.Builder b = viewers.toBuilder();
        for (MatchPlayer.Builder p : b.getPlayersBuilderList()) {
            p.clearCurrentDeck().clearSeenInEarlierGames();
            if (p.getSeat() == seat) {
                p.addAllCurrentDeck(counts(session.player(seat).getRegisteredPlayer().getDeck().getMain().toFlatList()));
            }
        }
        return b.build();
    }

    /**
     * Search copy ({@link ForgeGameSession#inheritKnowledge}): the match context one viewer's observations carry, as the
     * session the game was copied from gave it (a shadow's is the real game's; its registered decks are samples).
     */
    void fixMatchContext(int viewerSeat, MatchContext context) {
        contextByViewer.put(viewerSeat, context);
    }

    private final java.util.Map<Integer, MatchContext> contextByViewer = new java.util.HashMap<>();

    /**
     * Search copy (protocol 49): the root request's match clock, frozen for the copy's whole simulation (a copy charges
     * no clock); replaces the clock of the context the copy inherited (a shadow's is its turn start's).
     */
    private magicdosa.protocol.v1.MatchClockState fixedClock;

    void fixMatchClock(magicdosa.protocol.v1.MatchClockState clock) {
        this.fixedClock = clock;
    }

    MatchContext matchContext(int viewerSeat) {
        MatchContext c = matchContextUnclocked(viewerSeat);
        if (fixedClock != null) {
            return c.toBuilder().setClock(fixedClock).build();
        }
        return c;
    }

    private MatchContext matchContextUnclocked(int viewerSeat) {
        MatchContext byViewer = contextByViewer.get(viewerSeat);
        if (byViewer != null) {
            return byViewer;
        }
        if (fixedContext != null) {
            return fixedViewer < 0 || viewerSeat == fixedViewer ? fixedContext
                : derivedByViewer.computeIfAbsent(viewerSeat, s -> forOtherSeat(fixedContext, s));
        }
        MatchContext.Builder b = MatchContext.newBuilder()
            .setMatchId(session.matchId())
            .setGameNumber(session.gameNumber());
        for (int seat = 0; seat < session.seatCount(); seat++) {
            Deck registered = session.registeredDeck(seat);
            MatchPlayer.Builder mp = MatchPlayer.newBuilder()
                .setSeat(seat)
                .setDeckName(registered.getName())
                .addAllMain(counts(registered.getMain().toFlatList()))
                .addAllSideboard(registered.has(DeckSection.Sideboard)
                    ? counts(registered.get(DeckSection.Sideboard).toFlatList()) : List.of())
                .setGamesWon(session.gamesWon(seat));
            if (seat == viewerSeat) {
                mp.addAllCurrentDeck(counts(session.player(seat).getRegisteredPlayer().getDeck().getMain().toFlatList()));
            } else {
                // by oracle_id: the map's own order is a hash order that changes when a session checkpoint is restored
                new TreeMap<>(session.seenInEarlierGames(viewerSeat)).forEach((oracle, n) ->
                    mp.addSeenInEarlierGames(CardCount.newBuilder().setOracleId(oracle).setCount(n)));
            }
            b.addPlayers(mp);
        }
        Player starting = session.game().getStartingPlayer() != null ? session.game().getStartingPlayer() : session.firstPlayer();
        if (starting != null) {
            b.setStartingSeat(session.seat(starting));
        }
        if (session.clock != null) {
            // protocol 49: the match clock as counted so far (encoder 12 item 1)
            b.setClock(session.clock.state(session.gameNumber(), session.game().getPhaseHandler().getTurn()));
        }
        return b.build();
    }

    private List<CardCount> counts(List<PaperCard> cards) {
        Map<String, Integer> byOracle = new TreeMap<>();
        for (PaperCard pc : cards) {
            byOracle.merge(session.keys().oracleIdByName(pc.getName()), 1, Integer::sum);
        }
        return byOracle.entrySet().stream()
            .map(e -> CardCount.newBuilder().setOracleId(e.getKey()).setCount(e.getValue()).build()).toList();
    }

    private GameGlobal global(Game game) {
        GameGlobal.Builder b = GameGlobal.newBuilder()
            .setTurn(game.getPhaseHandler().getTurn())
            .setStep(step(game))
            .setDayNight(game.isDay() ? DayNight.DAY_NIGHT_DAY : game.isNight() ? DayNight.DAY_NIGHT_NIGHT : DayNight.DAY_NIGHT_NONE);
        Player active = game.getPhaseHandler().getPlayerTurn();
        if (active != null) {
            b.setActiveSeat(session.seat(active));
        }
        Player prio = game.getPhaseHandler().getPriorityPlayer();
        if (prio != null) {
            b.setPrioritySeat(session.seat(prio));
            b.setPassOutcome(passOutcome(game, prio));
        }
        return b.setExtraCombatsPending(extraCombatsPending(game)).build();
    }

    private static final java.lang.reflect.Field FIRST_PRIORITY;

    static {
        try {
            FIRST_PRIORITY = forge.game.phase.PhaseHandler.class.getDeclaredField("pFirstPriority");
            FIRST_PRIORITY.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * What {@code prio} passing priority now leads to, as Forge's PhaseHandler decides it: when the next player is the
     * one who first had priority since the last action, everyone else has passed (the stack resolves, or the step ends
     * on an empty stack); otherwise the next player gets priority.
     */
    static magicdosa.protocol.v1.PassOutcome passOutcome(Game game, Player prio) {
        Player next = game.getNextPlayerAfter(prio);
        Object first;
        try {
            first = FIRST_PRIORITY.get(game.getPhaseHandler());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        if (next == null || first != next) {
            return magicdosa.protocol.v1.PassOutcome.PASS_OUTCOME_OPPONENT_PRIORITY;
        }
        return game.getStack().isEmpty() ? magicdosa.protocol.v1.PassOutcome.PASS_OUTCOME_STEP_ADVANCES
            : magicdosa.protocol.v1.PassOutcome.PASS_OUTCOME_RESOLVES_TOP;
    }

    static Step step(Game game) {
        PhaseType phase = game.getPhaseHandler().getPhase();
        if (phase == null) {
            return Step.STEP_PREGAME;
        }
        return switch (phase) {
            case UNTAP -> Step.STEP_UNTAP;
            case UPKEEP -> Step.STEP_UPKEEP;
            case DRAW -> Step.STEP_DRAW;
            case MAIN1 -> Step.STEP_MAIN1;
            case COMBAT_BEGIN -> Step.STEP_BEGIN_COMBAT;
            case COMBAT_DECLARE_ATTACKERS -> Step.STEP_DECLARE_ATTACKERS;
            case COMBAT_DECLARE_BLOCKERS -> Step.STEP_DECLARE_BLOCKERS;
            case COMBAT_FIRST_STRIKE_DAMAGE -> Step.STEP_FIRST_STRIKE_DAMAGE;
            case COMBAT_DAMAGE -> Step.STEP_COMBAT_DAMAGE;
            case COMBAT_END -> Step.STEP_END_COMBAT;
            case MAIN2 -> Step.STEP_MAIN2;
            case END_OF_TURN -> Step.STEP_END;
            case CLEANUP -> Step.STEP_CLEANUP;
        };
    }

    private PlayerState playerState(Player p) {
        PlayerState.Builder b = PlayerState.newBuilder()
            .setSeat(session.seat(p))
            .setLife(p.getLife())
            .setLandsPlayedThisTurn(p.getLandsPlayedThisTurn())
            .setHandSize(p.getCardsIn(ZoneType.Hand).size())
            .setLibrarySize(p.getCardsIn(ZoneType.Library).size())
            .setMulligans(session.mulligans(session.seat(p)))
            .setSpellsCastThisTurn(p.getSpellsCastThisTurn())
            // protocol 25: the land-play limit and the this-turn conditions the decks' cards check (Forge's own counts)
            .setMaxLandPlaysThisTurn(p.getMaxLandPlays())
            .setLandPlaysUnlimited(p.getMaxLandPlaysInfinite())
            .setCardsDrawnThisTurn(p.getNumDrawnThisTurn())
            .setPermanentLeftBattlefieldThisTurn(p.hasRevolt())
            // protocol 36 (E8): the top cards its owner has looked at since the last shuffle, a public count
            .setLibraryTopKnownToOwner(session.libraryTopKnownToOwner(p));
        if (p.isControlled()) {
            b.setControlledBySeat(session.seat(p.getControllingPlayer()));
        }
        for (CounterType type : p.getCounters().elementSet()) {
            b.addCounters(Counter.newBuilder().setKind(counterName(type)).setCount(p.getCounters().count(type)));
        }
        b.addAllManaPool(poolList(p));
        b.addAllDesignations(designations(p));
        return b.build();
    }

    List<PoolMana> poolList(Player p) {
        List<PoolMana> out = new java.util.ArrayList<>();
        for (Mana m : p.getManaPool()) {
            out.add(poolMana(m));
        }
        return out;
    }

    /** Player state that outlives a turn, in one general form (Q13). Counters such as energy are PlayerState.counters. */
    List<Designation> designations(Player p) {
        List<Designation> out = new java.util.ArrayList<>();
        Game game = session.game();
        if (game.getMonarch() == p) {
            out.add(Designation.newBuilder().setName("monarch").build());
        }
        if (game.getHasInitiative() == p) {
            out.add(Designation.newBuilder().setName("initiative").build());
        }
        if (p.hasBlessing()) {
            out.add(Designation.newBuilder().setName("citys_blessing").build());
        }
        if (p.getNumRingTemptedYou() > 0) {
            out.add(Designation.newBuilder().setName("ring_tempted").setValue(p.getNumRingTemptedYou()).build());
        }
        if (!p.getCompletedDungeons().isEmpty()) {
            out.add(Designation.newBuilder().setName("dungeons_completed").setValue(p.getCompletedDungeons().size()).build());
        }
        return out;
    }

    PoolMana poolMana(Mana m) {
        return PoolMana.newBuilder()
            .setColor(colorLetter(m.getColor()))
            .setAmount(1)
            .setSourceId(session.ids().idOf(m.getSourceCard()))
            .setPersists(m.isPersistentMana())
            .setRestriction(restriction(m))
            .build();
    }

    /** A spending restriction in the card's own words ("Spend this mana only to ..."), empty when none. */
    private static String restriction(Mana m) {
        if (m.getManaAbility() == null || m.getManaAbility().getManaRestrictions() == null
                || m.getManaAbility().getManaRestrictions().isEmpty()) {
            return "";
        }
        SpellAbility source = m.getManaAbility().getSourceSA();
        String text = source == null ? "" : source.getDescription();
        int at = text.indexOf("Spend this mana only");
        if (at >= 0) {
            int end = text.indexOf('.', at);
            return text.substring(at, end < 0 ? text.length() : end + 1);
        }
        return m.getManaAbility().getManaRestrictions();
    }

    static String colorLetter(byte color) {
        return switch (color) {
            case MagicColor.WHITE -> "W";
            case MagicColor.BLUE -> "U";
            case MagicColor.BLACK -> "B";
            case MagicColor.RED -> "R";
            case MagicColor.GREEN -> "G";
            default -> "C";
        };
    }

    static String counterName(CounterType type) {
        return type.getName().toLowerCase(java.util.Locale.ROOT);
    }

    static Zone zone(ZoneType z) {
        if (z == null) {
            return Zone.ZONE_NONE;
        }
        return switch (z) {
            case Library -> Zone.ZONE_LIBRARY;
            case Hand -> Zone.ZONE_HAND;
            case Battlefield -> Zone.ZONE_BATTLEFIELD;
            case Graveyard -> Zone.ZONE_GRAVEYARD;
            case Stack -> Zone.ZONE_STACK;
            case Exile -> Zone.ZONE_EXILE;
            case Command -> Zone.ZONE_COMMAND;
            case Sideboard -> Zone.ZONE_OUTSIDE_GAME;
            default -> Zone.ZONE_NONE;
        };
    }

    /** Whether {@code viewer} sees every card above {@code c} in its library. */
    private boolean seenAbove(Card c, Player viewer) {
        for (Card above : c.getZone().getCards()) {
            if (above == c) {
                return true;
            }
            if (!session.visible(above, viewer)) {
                return false;
            }
        }
        return false;
    }

    private magicdosa.protocol.v1.GameObject object(Card c, Player viewer) {
        ZoneType z = c.getZone() == null ? null : c.getZone().getZoneType();
        boolean visible = session.visible(c, viewer);
        magicdosa.protocol.v1.GameObject.Builder b = magicdosa.protocol.v1.GameObject.newBuilder()
            .setId(session.ids().idOf(c))
            .setZone(zone(z))
            .setOwnerSeat(session.seat(c.getOwner()))
            .setControllerSeat(session.seat(c.getController()))
            .setToken(c.isToken())
            .setFaceDown(c.isFaceDown());
        int viewerSeat = session.seat(viewer);
        boolean known = z == ZoneType.Library && session.facts().knows(viewerSeat, c) // E3: scried, put back
            // a library card the viewer is shown for the choice it is asked now (search, look at, scry, surveil)
            || z == ZoneType.Library && session.shownForChoice(viewerSeat, c)
            // a card in a hand the viewer has seen as this object (revealed from that hand, or seen before it went
            // there): confirmed information
            || z == ZoneType.Hand && session.seen(viewerSeat, session.ids().idOf(c));
        if (visible) {
            // protocol 25: when it entered this zone and since when its controller controls it, as the session saw it
            long id = session.ids().idOf(c);
            Integer in = session.enteredTurn(id);
            if (in != null) {
                b.setEnteredTurn(in);
                Step at = session.enteredStep(id);
                if (at != null) {
                    b.setEnteredStep(at);
                }
            }
            if (z == ZoneType.Battlefield) {
                Integer since = session.controlledSince(id);
                if (since != null) {
                    b.setControlledSinceTurn(since);
                }
                b.addAllChosen(chosen(c));
            }
            if (z == ZoneType.Exile) {
                b.setPlotted(c.isPlotted()); // protocol 36 (E1): plot is a public action, the card face up
                Card host = exiledUntil.get(c);
                if (host != null) {
                    b.setExiledUntilLeavesId(session.ids().idOf(host)); // protocol 36 (E6)
                }
            }
        }
        if (visible || known) {
            b.setOracleId(session.keys().oracleId(c)).setFace(session.keys().face(c)).setCopy(c.isCloned());
            // protocol 25: current characteristics of every object whose identity the viewer knows (encoder 7 reads
            // the current keywords, types and colours); before, tokens only (Q3)
            b.setCharacteristics(characteristics(c));
            if (c.isToken()) {
                var fallback = tokenFallback(c);
                if (fallback != null) {
                    b.setTokenFallback(fallback);
                }
            }
        }
        // a library card the viewer sees is where it is only while every card above it is seen too (the top cards
        // looked at): Forge keeps a card it was shown visible until it changes zone, also after the effect put it
        // back in a place the viewer does not know (a dig's rest on the bottom in a random order)
        boolean onSeenTop = z == ZoneType.Library && visible && seenAbove(c, viewer);
        if (z == ZoneType.Graveyard || onSeenTop) {
            b.setPosition(c.getZone().getCards().indexOf(c));
        }
        if (z == ZoneType.Library) {
            var pos = session.facts().position(viewerSeat, c);
            if (pos != null) {
                b.setLibraryPosition(pos);
            } else if (onSeenTop) {
                b.setLibraryPosition(magicdosa.protocol.v1.LibraryPosition.newBuilder().setFromTop(c.getZone().getCards().indexOf(c)));
            }
        }
        if (z == ZoneType.Battlefield) {
            b.setTapped(c.isTapped()).setSummoningSick(c.isSick()).setDamage(c.getDamage())
                .setAttachedToId(session.ids().idOf(c.getAttachedTo()));
            for (CounterType type : c.getCounters().elementSet()) {
                b.addCounters(Counter.newBuilder().setKind(counterName(type)).setCount(c.getCounters().count(type)));
            }
            if (c.isPlaneswalker()) {
                b.setLoyaltyActivatedThisTurn(c.getPlaneswalkerAbilityActivated() > 0); // protocol 36 (E7)
            }
            if (visible) {
                grants(b, c); // protocol 49 (encoder 12 item 2a)
            }
            if (c.isCreature()) {
                b.setAttackedThisTurn(c.getDamageHistory().getCreatureAttacksThisTurn() > 0); // protocol 36 (E5)
                b.setPower(c.getNetPower()).setToughness(c.getNetToughness());
                // protocol 25 (audit logs 3): whether it could attack its controller's opponent now (sickness, tapped,
                // "can't attack" effects), Forge's own legality
                // No phase yet (game-start snapshot with a creature already on the battlefield, e.g. a card-workout
                // start): Forge's check needs a phase, and nothing can attack before turn 1.
                Player opp = c.getController() == null ? null : c.getController().getWeakestOpponent();
                if (opp != null && c.getGame().getPhaseHandler().getPhase() != null) {
                    b.setCanAttack(forge.game.combat.CombatUtil.canAttack(c, opp));
                }
            }
        }
        return b.build();
    }

    /**
     * Protocol 49 (encoder 12 item 2a): whether an effect removed some of the permanent's own abilities (Blood Moon's
     * rule 305.7 land type change, "loses all abilities") and which battlefield permanents' static abilities grant it a
     * non-keyword ability now (layer 6 trait changes; keywords are in the characteristics already).
     */
    private void grants(magicdosa.protocol.v1.GameObject.Builder b, Card c) {
        boolean removed = c.hasRemoveIntrinsic();
        java.util.Set<Long> granters = new java.util.TreeSet<>();
        for (var cell : c.getChangedCardTraits().cellSet()) {
            if (!(cell.getValue() instanceof forge.game.card.CardTraitChanges t)) {
                continue;
            }
            removed |= t.remove() != null;
            if (t.getAbilities().isEmpty() && t.getTriggers().isEmpty() && t.getReplacements().isEmpty()
                    && t.getStaticAbilities().isEmpty()) {
                continue;
            }
            Card host = staticHost(c.getGame(), cell.getColumnKey());
            if (host != null && host != c) {
                long id = session.ids().idOf(host);
                if (id != 0) {
                    granters.add(id);
                }
            }
        }
        b.setAbilitiesRemoved(removed).addAllGrantedByIds(granters);
    }

    /** The battlefield permanent whose static ability has this ID, or null (an effect's, or gone). */
    private static Card staticHost(forge.game.Game game, long staticId) {
        for (Card p : game.getCardsIn(ZoneType.Battlefield)) {
            for (forge.game.staticability.StaticAbility st : p.getStaticAbilities()) {
                if (st.getId() == staticId) {
                    return p;
                }
            }
        }
        return null;
    }

    /** protocol 25: the values a permanent chose, as its public view shows them (a secret choice is not there yet). */
    private List<magicdosa.protocol.v1.ChosenValue> chosen(Card c) {
        List<magicdosa.protocol.v1.ChosenValue> out = new java.util.ArrayList<>();
        var v = c.getView();
        for (String t : new String[] {v.getChosenType(), v.getChosenType2()}) {
            if (t != null && !t.isEmpty()) {
                out.add(magicdosa.protocol.v1.ChosenValue.newBuilder().setType(t).build());
            }
        }
        if (v.getNamedCard() != null) {
            for (String n : v.getNamedCard()) {
                String oracle = n == null || n.isEmpty() ? "" : session.keys().oracleIdByName(n);
                if (oracle != null && !oracle.isEmpty()) {
                    out.add(magicdosa.protocol.v1.ChosenValue.newBuilder().setOracleId(oracle).build());
                }
            }
        }
        if (v.getChosenColors() != null) {
            for (String col : v.getChosenColors()) {
                byte m = MagicColor.fromName(col);
                if (m != 0) {
                    out.add(magicdosa.protocol.v1.ChosenValue.newBuilder().setColor(colorLetter(m)).build());
                }
            }
        }
        return out;
    }

    Characteristics characteristicsOf(Card c) {
        return characteristics(c);
    }

    /**
     * Q3: a token Scryfall's table does not name is identified by the ability that made it and the token's place in
     * that ability's token list (from 1). Null for a named token.
     */
    magicdosa.protocol.v1.TokenFallbackKey tokenFallback(Card c) {
        if (!c.isToken() || !session.keys().oracleId(c).isEmpty()) {
            return null;
        }
        SpellAbility made = c.getTokenSpawningAbility();
        magicdosa.protocol.v1.TokenFallbackKey.Builder f = magicdosa.protocol.v1.TokenFallbackKey.newBuilder().setOrdinal(1);
        if (made != null) {
            var key = session.keys().abilityKey(made.getRootAbility());
            if (key != null) {
                f.setCreatedBy(key);
            }
            String scripts = made.getParamOrDefault("TokenScript", "");
            String mine = session.keys().tokenScriptOf(c);
            List<String> list = java.util.Arrays.asList(scripts.split(","));
            int i = mine == null ? -1 : list.indexOf(mine);
            f.setOrdinal(i < 0 ? 1 : i + 1);
        }
        return f.build();
    }

    private Characteristics characteristics(Card c) {
        Characteristics.Builder b = Characteristics.newBuilder().setName(c.getName());
        for (String t : c.getType().toString().replace("—", " ").split("\\s+")) {
            if (!t.isBlank() && !t.equals("-")) {
                b.addTypes(t);
            }
        }
        for (MagicColor.Color color : c.getColor()) {
            b.addColors(colorLetter(color.getColorMask()));
        }
        if (c.isCreature()) {
            b.setPower(c.getBasePower()).setToughness(c.getBaseToughness());
        }
        // current keywords, in a fixed order (Forge's list follows timestamps, which differ between copies of a game)
        List<magicdosa.protocol.v1.KeywordAbility> kws = new java.util.ArrayList<>();
        for (forge.game.keyword.KeywordInterface kw : c.getKeywords()) {
            kws.add(CardKeys.keywordKey(kw).getKeyword());
        }
        kws.sort(java.util.Comparator.comparing(magicdosa.protocol.v1.KeywordAbility::getName)
            .thenComparing(k -> String.join("|", k.getParamsList())));
        b.addAllKeywords(kws);
        return b.build();
    }

    StackItem stackItem(SpellAbilityStackInstance si) {
        SpellAbility sa = si.getSpellAbility();
        StackItem.Builder b = StackItem.newBuilder().setControllerSeat(session.seat(si.getActivatingPlayer()));
        if (sa.isSpell()) {
            long id = session.ids().idOf(sa.getHostCard());
            b.setId(id).setKind(StackItemKind.STACK_ITEM_KIND_SPELL).setSpell(session.keys().spellKey(sa)).setSourceId(id);
        } else {
            b.setId(session.ids().abilityId(si))
                .setKind(sa.isTrigger() ? StackItemKind.STACK_ITEM_KIND_TRIGGERED : StackItemKind.STACK_ITEM_KIND_ACTIVATED)
                .setSourceId(session.ids().sourceOf(si, session.ids().idOf(sa.getHostCard())));
            var key = session.keys().abilityKey(sa);
            if (key != null) {
                b.setAbility(key);
            }
        }
        b.addAllTargets(session.targets(sa)).addAllModes(session.stackModes(si, sa));
        // protocol 25 (audit S2): what a copy copies, and the effect a delayed trigger was registered as
        if (sa.isSpell() && sa.getHostCard().getCopiedPermanent() != null && sa.isCopied()) {
            b.setCopyOfId(session.ids().idOf(sa.getHostCard().getCopiedPermanent()));
        } else if (sa.isCopied() && sa.getOriginalAbility() != null) {
            for (SpellAbilityStackInstance o : session.game().getStack()) {
                if (o.getSpellAbility() == sa.getOriginalAbility()) {
                    b.setCopyOfId(session.ids().abilityId(o));
                }
            }
        }
        if (sa.isTrigger() && sa.getTrigger() != null) {
            long effect = session.facts().effectIdOf(sa.getTrigger());
            if (effect != 0) {
                b.setEffectId(effect);
            }
        }
        if (sa.getXManaCostPaid() != null) {
            b.setX(sa.getXManaCostPaid());
        }
        if (sa.isSpell()) {
            // protocol 36 (E3, E4): the optional costs it was cast with, and whether it can be countered (Forge's own
            // check: a "can't be countered" replacement, such as Delighted Halfling's mana)
            b.addAllOptionalCosts(optionalCosts(sa));
            b.setCantBeCountered(!sa.isCounterableBy(null));
        }
        return b.build();
    }

    /** Protocol 36 (E3): a spell's paid optional costs in engine-neutral names, multikicker once per payment. */
    static List<String> optionalCosts(SpellAbility sa) {
        List<String> out = new java.util.ArrayList<>();
        SpellAbility root = sa.getRootAbility();
        for (forge.game.spellability.OptionalCost cost : root.getOptionalCosts()) {
            String name = switch (cost) {
                case Kicker1 -> "kicker";
                case Kicker2 -> "kicker_2";
                case Bargain -> "bargain";
                case Buyback -> "buyback";
                case Entwine -> "entwine";
                case PromiseGift -> "gift";
                case Retrace -> "retrace";
                case Jumpstart -> "jump_start";
                case Offering -> "offering";
                case Teamwork -> "teamwork";
                case Flash -> "flash";
                case Generic -> "generic";
                default -> null; // mana reductions and the alternative-cost marker are not optional costs paid
            };
            if (name != null) {
                out.add(name);
            }
        }
        for (int i = root.getOptionalKeywordAmount(forge.game.keyword.Keyword.MULTIKICKER); i > 0; i--) {
            out.add("multikicker");
        }
        return out;
    }

    private CombatState combat(Combat combat) {
        CombatState.Builder b = CombatState.newBuilder();
        for (Card attacker : combat.getAttackers()) {
            b.addAttacks(Attack.newBuilder().setAttackerId(session.ids().idOf(attacker))
                .setDefender(session.ref(combat.getDefenderByAttacker(attacker))));
            for (Card blocker : combat.getBlockers(attacker)) {
                b.addBlocks(Block.newBuilder().setBlockerId(session.ids().idOf(blocker)).setAttackerId(session.ids().idOf(attacker)));
            }
        }
        return b.build();
    }

    /** Everything hidden from {@code seat}, for critic / belief labels (training only). */
    Privileged privileged(int seat) {
        Player viewer = session.player(seat);
        Privileged.Builder b = Privileged.newBuilder();
        Game game = session.game();
        for (Card c : EntityIds.allCards(game)) {
            if (!session.visible(c, viewer)) {
                b.addIdentities(HiddenIdentity.newBuilder().setId(session.ids().idOf(c))
                    .setOracleId(session.keys().oracleId(c)).setFace(session.keys().face(c)));
            }
        }
        // protocol 26: the engine's creation order (Forge card IDs), which entity IDs no longer follow (training only)
        List<Card> created = new java.util.ArrayList<>(EntityIds.allCards(game));
        created.sort(java.util.Comparator.comparingInt(Card::getId));
        for (Card c : created) {
            b.addCreationOrder(session.ids().idOf(c));
        }
        for (Player p : game.getRegisteredPlayers()) {
            LibraryOrder.Builder lib = LibraryOrder.newBuilder().setSeat(session.seat(p));
            for (Card c : p.getCardsIn(ZoneType.Library)) {
                lib.addIds(session.ids().idOf(c));
            }
            b.addLibraries(lib);
            b.addCurrentDecks(DeckList.newBuilder().setSeat(session.seat(p))
                .addAllCards(counts(p.getRegisteredPlayer().getDeck().getMain().toFlatList())));
        }
        return b.build();
    }

    static ObjectRef playerRef(int seat) {
        return ObjectRef.newBuilder().setPlayerSeat(seat).build();
    }

}
