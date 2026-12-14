package magicdosa.adapter.forge;

import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCardCounters;
import forge.game.event.GameEventCardDamaged;
import forge.game.event.GameEventCardTapped;
import forge.game.event.GameEventDayTimeChanged;
import forge.game.event.GameEventGameStarted;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventPlayerCounters;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventPlayerLivesChanged;
import forge.game.event.GameEventPlayerPoisoned;
import forge.game.event.GameEventManaPool;
import forge.game.event.GameEventScry;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventSurveil;
import forge.game.event.EventValueChangeType;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventTurnBegan;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.MagicStack;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.AbilityTriggered;
import magicdosa.protocol.v1.ActivateAbility;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.CastSpell;
import magicdosa.protocol.v1.Counter;
import magicdosa.protocol.v1.CountersChanged;
import magicdosa.protocol.v1.DamageDealt;
import magicdosa.protocol.v1.DayNight;
import magicdosa.protocol.v1.DayNightChanged;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.DeclareAttackers;
import magicdosa.protocol.v1.DeclareBlockers;
import magicdosa.protocol.v1.LifeChanged;
import magicdosa.protocol.v1.ManaAbilityUse;
import magicdosa.protocol.v1.ManaPayment;
import magicdosa.protocol.v1.ManaUnit;
import magicdosa.protocol.v1.ObjectCreated;
import magicdosa.protocol.v1.ObjectCreatedKind;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.PlayLand;
import magicdosa.protocol.v1.ChoiceValue;
import magicdosa.protocol.v1.TapChanged;
import magicdosa.protocol.v1.ActivateManaAbility;
import magicdosa.protocol.v1.TriggeredAbilityRemoved;
import magicdosa.protocol.v1.TriggeredAbilityStacked;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns Forge's game events into protocol events, for {@link ForgeGameSession}: casts and activations with their
 * costs, payments, modes and optional costs, triggered abilities from the moment they trigger (waiting, being put on
 * the stack, announced), mana abilities and plays that do not use the stack. The session's {@code onEvent} receives
 * the events and forwards them here.
 */
final class EventTranslator {
    private final ForgeGameSession session;

    EventTranslator(ForgeGameSession session) {
        this.session = session;
    }

    /**
     * Forge fires no event when an ability triggers: triggered abilities wait in the stack's simultaneous-entry list
     * until a player would receive priority. The list is private; it is only read here, never changed.
     */
    private static final Field SIMULTANEOUS_ENTRIES;

    static {
        try {
            SIMULTANEOUS_ENTRIES = MagicStack.class.getDeclaredField("simultaneousStackEntryList");
            SIMULTANEOUS_ENTRIES.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Triggered abilities that triggered and are not on the stack yet, by ID. */
    private final Map<Long, SpellAbility> waitingTriggers = new LinkedHashMap<>();
    private final Map<Long, Long> triggerSources = new HashMap<>();
    /** Forge SpellAbility ids a controller is putting on the stack right now (out of the waiting list, not stacked yet). */
    private final Map<Integer, SpellAbility> beingStacked = new LinkedHashMap<>();

    /**
     * Shadow games: the targets the real game's stream shows for a replayed seat's triggered ability (by trigger ID), or
     * null where the stream has none. Forge AI targets triggers on its own, partly at random (Soul-Guide Lantern between
     * two fetch lands in a graveyard: ComputerUtilCard.getBestLandAI picks one at random), so the replayed seat takes the
     * recorded targets when they name legal targets of the same number.
     */
    private java.util.function.BiFunction<Integer, Long, List<ObjectRef>> recordedTriggerTargets;

    public void recordedTriggerTargets(java.util.function.BiFunction<Integer, Long, List<ObjectRef>> source) {
        recordedTriggerTargets = source;
    }

    /** Shadow games: whether the real game's stream shows a replayed seat's triggered ability as put on the stack. */
    boolean stackedInRecord(int seat, SpellAbility trigger) {
        long id = session.ids.triggerId(trigger);
        return recordedTriggerTargets != null && id != 0 && recordedTriggerTargets.apply(seat, id) != null;
    }

    /** A replayed seat's trigger just put on the stack takes the recorded targets (before becomes-target triggers run). */
    private void recordedTriggerTargets(SpellAbility sa, int seat) {
        long trigger = session.ids.triggerId(sa);
        List<ObjectRef> recorded = recordedTriggerTargets == null || trigger == 0 ? null : recordedTriggerTargets.apply(seat, trigger);
        if (recorded == null || recorded.equals(targets(sa))) {
            return;
        }
        List<List<GameObject>> plan = new ArrayList<>();
        int k = 0;
        int targeting = 0;
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            targeting += s.usesTargeting() ? 1 : 0;
        }
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (!s.usesTargeting()) {
                continue;
            }
            List<GameObject> objects = new ArrayList<>();
            // as many as Forge AI chose; with one targeting part, as many as the record names: "up to one target
            // player" where Forge AI chose none (2026-12-08: the other seat's Endurance targeted seat 0 in the real
            // game, the shadow's had no target and moved no graveyard)
            int n = targeting == 1 ? Math.min(recorded.size(), Math.max(s.getTargets().size(), s.getMaxTargets()))
                : s.getTargets().size();
            for (int i = 0; i < n; i++) {
                if (k >= recorded.size()) {
                    return;
                }
                ObjectRef r = recorded.get(k++);
                GameObject o = r.hasPlayerSeat() ? session.player(r.getPlayerSeat()) : session.ids.cardOf(r.getEntityId());
                if (o == null || (o instanceof Card c && c.isInZone(ZoneType.Stack)) || !s.canTarget(o)) {
                    return; // a spell on the stack, or not a legal target here: Forge AI's targets stay
                }
                objects.add(o);
            }
            plan.add(objects);
        }
        if (k != recorded.size()) {
            return;
        }
        int i = 0;
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                s.resetTargets();
                for (GameObject o : plan.get(i++)) {
                    s.getTargets().add(o);
                }
            }
        }
        session.stats.note("replayed seat's trigger: targets taken from the record");
    }

    List<ObjectRef> targets(SpellAbility sa) {
        List<ObjectRef> out = new ArrayList<>();
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) {
                for (GameObject o : s.getTargets()) {
                    out.add(session.ref(o));
                }
            }
        }
        return out;
    }

    long triggerId(SpellAbility sa) {
        return session.ids.triggerId(sa);
    }

    /**
     * A controller played {@code sa} and no action event came of it: an ability that resolves without the stack (a
     * special action, CR 116.2: a companion put into hand). Reported as an activation with no ability ID.
     */
    void playedWithoutStack(Player p, SpellAbility sa) {
        if (session.stream.actionEventSeen || sa.isSpell() || sa.isLandAbility()) {
            return;
        }
        session.zoneSync.syncZones();
        Card host = sa.getHostCard();
        long sourceId = session.zoneSync.idsAtActionStart.getOrDefault(host.getId(), session.ids.idOf(host));
        if (sa.isManaAbility()) {
            // Forge AI played a mana ability as its action (an Eldrazi Spawn sacrificed for its mana in response to a
            // spell that targets it): reported as an agent seat's is, its source as it was when activated
            ActivateManaAbility.Builder a = ActivateManaAbility.newBuilder().setSeat(session.seat(p)).setSourceId(sourceId);
            AbilityKey key = session.keys.abilityKey(sa);
            if (key != null) {
                a.setAbility(key);
            }
            if (sa.getManaPart() != null) {
                for (Mana m : sa.getManaPart().getLastManaProduced()) {
                    a.addProduced(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
                }
            }
            session.stream.emitAction(b -> b.setActivateManaAbility(a));
            return;
        }
        ActivateAbility.Builder a = ActivateAbility.newBuilder().setSeat(session.seat(p)).setSourceId(sourceId)
            .addAllTargets(targets(sa)).addAllPayment(payment(sa));
        AbilityKey key = session.keys.abilityKey(sa);
        if (key != null) {
            a.setAbility(key);
        }
        session.stream.emitAction(b -> b.setActivateAbility(a));
    }

    /** A mana ability activated as a priority action or while paying during resolution (Q6), after it resolved. */
    void manaAbilityActivated(Player p, SpellAbility sa) {
        ActivateManaAbility.Builder a = ActivateManaAbility.newBuilder().setSeat(session.seat(p))
            .setSourceId(session.ids.idOf(sa.getHostCard()));
        AbilityKey key = session.keys.abilityKey(sa);
        if (key != null) {
            a.setAbility(key);
        }
        if (sa.getManaPart() != null) {
            for (Mana m : sa.getManaPart().getLastManaProduced()) {
                a.addProduced(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
            }
        }
        session.reportAction(b -> b.setActivateManaAbility(a));
    }

    /** Chosen modes of a modal spell or ability: 0-based indices in oracle order (Q1). */
    /**
     * The modes each stack item was put on the stack with. Forge AI may reset a charm's chosen list after the cast
     * (CharmAi weighing the same spell again; GameActionUtil's rollback) while the chosen modes stay in its sub-ability
     * chain: the stack item keeps the modes its cast reported.
     */
    private final Map<SpellAbilityStackInstance, List<Integer>> stackModes = new java.util.WeakHashMap<>();

    /** The modes of a stack item: as Forge holds them, else as its cast reported them. */
    List<Integer> stackModes(SpellAbilityStackInstance si, SpellAbility sa) {
        List<Integer> m = modes(sa);
        return m.isEmpty() ? stackModes.getOrDefault(si, m) : m;
    }

    List<Integer> modes(SpellAbility sa) {
        SpellAbility root = sa.getRootAbility();
        List<Integer> out = new ArrayList<>();
        if (root.getApi() == forge.game.ability.ApiType.Charm && root.getSubAbility() != null) {
            // the chosen modes are chained as the charm's sub-abilities on both play paths; the chosen list is kept
            // only by Forge AI, and a cast on the human play path (a replayed cast, an agent's cast) leaves the list
            // Forge AI stored while weighing the card earlier (CharmAi), not the modes cast
            List<forge.game.spellability.AbilitySub> chain = new ArrayList<>();
            for (forge.game.spellability.AbilitySub s = root.getSubAbility(); s != null; s = s.getSubAbility()) {
                chain.add(s);
            }
            return modeIndices(sa, chain);
        }
        if (root.getChosenList() == null) {
            return out;
        }
        return modeIndices(sa, root.getChosenList());
    }

    /** Modes of {@code sa} as 0-based indices in oracle order (Q1), in the given order. */
    List<Integer> modeIndices(SpellAbility sa, List<forge.game.spellability.AbilitySub> modes) {
        List<Integer> out = new ArrayList<>();
        if (modes == null) {
            return out;
        }
        List<forge.game.spellability.AbilitySub> all = sa.getRootAbility().getAdditionalAbilityList("Choices");
        for (var chosen : modes) {
            int i = all.indexOf(chosen);
            if (i < 0) {
                for (int j = 0; j < all.size(); j++) {
                    if (all.get(j).getDescription().equals(chosen.getDescription())) {
                        i = j;
                        break;
                    }
                }
            }
            if (i >= 0) {
                out.add(i);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<SpellAbility> simultaneousEntries() {
        try {
            return new ArrayList<>((List<SpellAbility>) SIMULTANEOUS_ENTRIES.get(session.game.getStack()));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private Player controllerOf(SpellAbility sa) {
        return sa.getActivatingPlayer() != null ? sa.getActivatingPlayer() : sa.getHostCard().getController();
    }

    private boolean onStack(SpellAbility sa) {
        for (SpellAbilityStackInstance si : session.game.getStack()) {
            if (si.getSpellAbility().getId() == sa.getId()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Issues IDs to abilities that triggered since the last look (design: 엔티티 ID "유발된 순간"; Q4 order: APNAP, then
     * source ID, then ability key) and reports triggered abilities that left without being put on the stack.
     */
    void pollTriggers() {
        List<SpellAbility> waiting = simultaneousEntries();
        waiting.addAll(beingStacked.values()); // Forge takes a player's entries out of the list before handing them over
        List<SpellAbility> fresh = new ArrayList<>();
        Set<Integer> waitingIds = new HashSet<>();
        for (SpellAbility sa : waiting) {
            waitingIds.add(sa.getId());
            if (sa.isTrigger() && !session.ids.hasTriggerId(sa)) {
                fresh.add(sa);
            }
        }
        if (!fresh.isEmpty()) {
            Player turn = session.game.getPhaseHandler().getPlayerTurn();
            List<Player> apnap = turn == null ? session.game.getRegisteredPlayers() : session.game.getPlayersInTurnOrder(turn);
            Map<Integer, Long> sources = new HashMap<>();
            Map<Integer, String> keyNames = new HashMap<>();
            for (SpellAbility sa : fresh) {
                sources.put(sa.getId(), triggerSource(sa));
                AbilityKey k = session.keys.abilityKey(sa);
                keyNames.put(sa.getId(), k == null ? "" : k.toString());
            }
            fresh.sort(java.util.Comparator.comparingInt((SpellAbility sa) -> apnap.indexOf(controllerOf(sa)))
                .thenComparingLong(sa -> sources.get(sa.getId()))
                .thenComparing(sa -> keyNames.get(sa.getId())));
            for (SpellAbility sa : fresh) {
                announceTrigger(sa, sources.get(sa.getId()));
            }
        }
        for (Map.Entry<Long, SpellAbility> e : new ArrayList<>(waitingTriggers.entrySet())) {
            SpellAbility sa = e.getValue();
            if (!waitingIds.contains(sa.getId()) && !onStack(sa)) {
                waitingTriggers.remove(e.getKey());
                session.stream.emitAll(false, b -> b.setTriggerRemoved(TriggeredAbilityRemoved.newBuilder().setAbilityId(e.getKey())));
            }
        }
    }

    /** The source as it was when the ability triggered: before a move that made it trigger (dies, leaves). */
    private long triggerSource(SpellAbility sa) {
        Card host = sa.getHostCard();
        long id = session.ids.idOf(host);
        return session.zoneSync.movedInLastSync.contains(host.getId()) && session.ids.prevIdOf(id) != 0 ? session.ids.prevIdOf(id) : id;
    }

    private void announceTrigger(SpellAbility sa, long sourceId) {
        announceTrigger(sa, sourceId, false);
    }

    private void announceTrigger(SpellAbility sa, long sourceId, boolean now) {
        long id = session.ids.trigger(sa);
        waitingTriggers.put(id, sa);
        triggerSources.put(id, sourceId);
        long effectId = sa.isTrigger() ? session.facts.effectIdOf(sa.getTrigger()) : 0;
        AbilityTriggered.Builder t = AbilityTriggered.newBuilder().setAbilityId(id).setSourceId(sourceId).setEffectId(effectId)
            .setControllerSeat(session.seat(controllerOf(sa)));
        AbilityKey key = session.keys.abilityKey(sa);
        if (key != null) {
            t.setAbility(key);
        }
        if (now) {
            session.stream.emitNow(b -> b.setAbilityTriggered(t));
        } else {
            session.stream.emitAll(false, b -> b.setAbilityTriggered(t));
        }
    }

    /** A controller takes these entries out of the waiting list to put them on the stack (or drop them). */
    void beginStacking(List<SpellAbility> entries) {
        entries.forEach(sa -> beingStacked.put(sa.getId(), sa));
        session.beginAction(); // announces entries that triggered without a look in between
    }

    void endStacking(List<SpellAbility> entries) {
        entries.forEach(sa -> beingStacked.remove(sa.getId()));
        session.endAction(); // entries not put on the stack are reported removed
    }

    void translate(GameEvent event) {
        session.knowledge.lookedTopEvent(event); // protocol 36 (E8): game state, kept also before the stream starts
        if (event instanceof GameEventGameStarted e) {
            session.firstPlayer = session.game.getPlayer(e.firstTurn()); // the play/draw choice is made: the match context shows it
            session.zoneSync.snapshot();
            return;
        }
        if (event instanceof GameEventTurnBegan t) {
            if (session.endOnTime(t.turnNumber())) {
                return; // the match clock ran out (protocol 46): no snapshot of a turn that is not played
            }
            session.zoneSync.snapshot();
            return;
        }
        if (session.zoneSync.snapshotTurn < 0) {
            return; // nothing is streamed before the first snapshot
        }
        if (event instanceof forge.game.event.GameEventCardChangeZone e && e.from() != null && e.from().equals(e.to())
                && e.to().zoneType() == ZoneType.Library) {
            Card c = session.game.findByView(e.card());
            if (c != null && c.getZone() != null && c.getZone().is(ZoneType.Library)) {
                List<Card> lib = new ArrayList<>();
                c.getZone().getCards().forEach(lib::add);
                int idx = lib.indexOf(c);
                session.zoneSync.withinLibrary.add(Map.entry(c, idx == lib.size() - 1 ? -1 : idx == 0 ? 1 : 0));
            }
            return; // collected until the effect has resolved: the cards it moves together are one group
        }
        if (event instanceof forge.game.event.GameEventSpellResolved) {
            session.zoneSync.movedWithinLibraries(); // the moves of one effect are one group
        }
        boolean action = event instanceof GameEventSpellAbilityCast || event instanceof GameEventLandPlayed
            || event instanceof GameEventAttackersDeclared || event instanceof GameEventBlockersDeclared;
        if (action) {
            session.stream.actionDepth++; // IDs are issued now; the changes that came with the action follow its event
        }
        session.zoneSync.syncZones();
        if (event instanceof GameEventSpellAbilityCast e) {
            castOrActivate(e);
        } else if (event instanceof GameEventLandPlayed e) {
            Card land = session.game.findByView(e.land());
            long id = session.ids.idOf(land);
            Player p = land.getController();
            session.stream.emitAction(b -> b.setPlayLand(PlayLand.newBuilder().setSeat(session.seat(p)).setCardId(session.ids.prevIdOf(id))
                .setLand(session.keys.faceKey(land, land.getCurrentState()))));
        } else if (event instanceof GameEventAttackersDeclared e) {
            Combat combat = session.game.getPhaseHandler().getCombat();
            if (combat != null) {
                DeclareAttackers.Builder d = DeclareAttackers.newBuilder().setSeat(session.seat(session.game.getPhaseHandler().getPlayerTurn()));
                for (Card a : combat.getAttackers()) {
                    d.addAttacks(Attack.newBuilder().setAttackerId(session.ids.idOf(a)).setDefender(session.ref(combat.getDefenderByAttacker(a))));
                }
                session.stream.emitAction(b -> b.setDeclareAttackers(d));
            }
        } else if (event instanceof GameEventBlockersDeclared e) {
            Combat combat = session.game.getPhaseHandler().getCombat();
            Player defender = session.game.getPlayer(e.defendingPlayer());
            if (combat != null) {
                DeclareBlockers.Builder d = DeclareBlockers.newBuilder().setSeat(session.seat(defender));
                for (Card a : combat.getAttackers()) {
                    for (Card bl : combat.getBlockers(a)) {
                        if (bl.getController() == defender) {
                            d.addBlocks(Block.newBuilder().setBlockerId(session.ids.idOf(bl)).setAttackerId(session.ids.idOf(a)));
                        }
                    }
                }
                session.stream.emitAction(b -> b.setDeclareBlockers(d));
            }
        } else if (event instanceof GameEventCardDamaged e) {
            Card target = session.game.findByView(e.card());
            Card source = e.source() == null ? null : session.game.findByView(e.source());
            session.stream.emitAll(false, b -> b.setDamage(DamageDealt.newBuilder().setSourceId(session.ids.idOf(source))
                .setTarget(session.ref(target)).setAmount(e.amount())
                .setCombat(e.type() == GameEventCardDamaged.DamageType.Normal && session.game.getPhaseHandler().inCombat())));
        } else if (event instanceof GameEventPlayerDamaged e) {
            Player target = session.game.getPlayer(e.target());
            Card source = e.source() == null ? null : session.game.findByView(e.source());
            session.stream.emitAll(false, b -> b.setDamage(DamageDealt.newBuilder().setSourceId(session.ids.idOf(source))
                .setTarget(session.ref(target)).setAmount(e.amount()).setCombat(e.combat())));
        } else if (event instanceof GameEventPlayerLivesChanged e) {
            Player p = session.game.getPlayer(e.player());
            session.stream.emitAll(false, b -> b.setLife(LifeChanged.newBuilder().setSeat(session.seat(p))
                .setDelta(e.newLives() - e.oldLives()).setLife(e.newLives())));
        } else if (event instanceof GameEventCardCounters e) {
            Card c = session.game.findByView(e.card());
            session.stream.emitAll(false, b -> b.setCounters(CountersChanged.newBuilder().setTarget(session.ref(c)).addAllCounters(counters(c))));
        } else if (event instanceof GameEventPlayerCounters e) {
            playerCounters(session.game.getPlayer(e.receiver()));
        } else if (event instanceof GameEventPlayerPoisoned e) {
            playerCounters(session.game.getPlayer(e.receiver()));
        } else if (event instanceof GameEventCardTapped e) {
            Card c = session.game.findByView(e.card());
            session.zoneSync.reportedTapped.put(session.ids.idOf(c), e.tapped());
            session.stream.emitAll(false, b -> b.setTap(TapChanged.newBuilder().setId(session.ids.idOf(c)).setTapped(e.tapped())));
        } else if (event instanceof forge.game.event.GameEventZone e && e.zoneType() == ZoneType.Battlefield
                && e.mode() == EventValueChangeType.ComplexUpdate) {
            session.zoneSync.tapsWithoutEvent();
        } else if (event instanceof GameEventManaPool e) {
            if (e.mode() == EventValueChangeType.Cleared) {
                session.zoneSync.poolsCleared = true;
                session.zoneSync.syncFacts();
            }
        } else if (event instanceof GameEventScry e) {
            session.zoneSync.libraryArranged(session.game.getPlayer(e.player()), e.toTop(), e.toBottom(), 0);
        } else if (event instanceof GameEventSurveil e) {
            session.zoneSync.libraryArranged(session.game.getPlayer(e.player()), e.toLibrary(), 0, e.toGraveyard());
        } else if (event instanceof GameEventShuffle e) {
            Player p = session.game.getPlayer(e.player());
            session.zoneSync.syncZones(); // the cards' IDs before the shuffle
            session.facts.shuffled(p);
            session.libraryIdentity.reidentifyLibrary(p);
            session.exchange.recordPrivileged(0);
        } else if (event instanceof GameEventDayTimeChanged e) {
            session.stream.emitAll(false, b -> b.setDayNight(DayNightChanged.newBuilder()
                .setDayNight(e.daytime() ? DayNight.DAY_NIGHT_DAY : DayNight.DAY_NIGHT_NIGHT)));
        }
        if (action) {
            session.endAction();
        }
    }

    private List<Counter> counters(GameEntity e) {
        List<Counter> out = new ArrayList<>();
        for (CounterType t : e.getCounters().elementSet()) {
            out.add(Counter.newBuilder().setKind(ObservationBuilder.counterName(t)).setCount(e.getCounters().count(t)).build());
        }
        return out;
    }

    private void playerCounters(Player p) {
        session.stream.emitAll(false, b -> b.setCounters(CountersChanged.newBuilder().setTarget(session.ref(p)).addAllCounters(counters(p))));
    }

    /**
     * The optional costs (kicker, buyback, entwine, conspire) a Forge AI seat cast its spell with, as a public choice
     * after the cast. Forge AI does not choose them when it casts: it weighs each combination as an ability of its own
     * and plays one, so no chooseOptionalCosts is asked. Values name the costs (Forge's OptionalCost); none chosen is
     * an empty choice. A cast on the human play path (an agent's, a replayed one) records the choice it is asked, and
     * nothing more is recorded for it.
     */
    private void optionalCosts(Player p, SpellAbility sa) {
        boolean asked = optionalCostsAsked;
        optionalCostsAsked = false;
        if (asked) {
            return;
        }
        Card host = sa.getHostCard();
        boolean chosen = sa.getOptionalCosts().iterator().hasNext();
        boolean offered = chosen || host.hasKeyword(forge.game.keyword.Keyword.KICKER)
            || host.hasKeyword(forge.game.keyword.Keyword.BUYBACK) || host.hasKeyword(forge.game.keyword.Keyword.ENTWINE)
            || host.hasKeyword(forge.game.keyword.Keyword.CONSPIRE);
        if (!offered) {
            return;
        }
        List<ChoiceValue> values = new ArrayList<>();
        for (forge.game.spellability.OptionalCost c : sa.getOptionalCosts()) {
            values.add(ChoiceValue.newBuilder().setText(c.name()).build());
        }
        session.choice(p, DecisionType.DECISION_TYPE_CHOOSE_OPTION, "chooseOptionalCosts", null, null, values);
        optionalCostsAsked = false; // recorded here for this cast
    }

    /** A chooseOptionalCosts choice was recorded since the last cast (the cast it belongs to records nothing more). */
    boolean optionalCostsAsked;

    private void castOrActivate(GameEventSpellAbilityCast e) {
        SpellAbilityStackInstance si = null;
        for (SpellAbilityStackInstance s : session.game.getStack()) {
            if (s.getId() == e.si().getId()) {
                si = s;
            }
        }
        if (si == null) {
            return; // already resolved / countered before the event was handled
        }
        SpellAbility sa = si.getSpellAbility();
        Card host = sa.getHostCard();
        int seat = session.seat(si.getActivatingPlayer());
        long hostId = session.ids.idOf(host);
        // the source as it was when activated: before a cost (sacrifice) moved it
        long sourceId = sa.isSpell() ? hostId
            : session.zoneSync.idsAtActionStart.containsKey(host.getId()) ? session.zoneSync.idsAtActionStart.get(host.getId())
            : session.zoneSync.movedInLastSync.contains(host.getId()) ? session.ids.prevIdOf(hostId) : hostId;
        session.ids.setSource(si, sa.isTrigger() ? triggerSources.getOrDefault(session.ids.triggerId(sa), sourceId) : sourceId);
        if (sa.isTrigger() && !sa.isCopied()) {
            recordedTriggerTargets(sa, seat);
        }
        List<ObjectRef> targets = targets(sa);
        if (sa.isCopied()) {
            // copies are created, not cast: a spell copy was reported as ObjectCreated when it appeared on the stack
            if (!sa.isSpell()) {
                long copyId = session.ids.abilityId(si);
                session.stream.emitAll(false, b -> b.setObjectCreated(ObjectCreated.newBuilder().setId(copyId)
                    .setKind(ObjectCreatedKind.OBJECT_CREATED_KIND_ABILITY_COPY).setZone(magicdosa.protocol.v1.Zone.ZONE_STACK)
                    .setOwnerSeat(seat).setControllerSeat(seat).setSourceId(sourceId)));
            }
            return;
        }
        List<Integer> chosenModes = modes(sa);
        if (!chosenModes.isEmpty()) {
            stackModes.put(si, chosenModes);
        }
        if (sa.isSpell()) {
            CastSpell.Builder c = CastSpell.newBuilder().setSeat(seat).setCardId(session.ids.prevIdOf(hostId)).setSpellId(hostId)
                .setSpell(session.keys.spellKey(sa)).addAllTargets(targets).addAllPayment(payment(sa)).addAllModes(modes(sa))
                .addAllCostIds(costIds(sa));
            if (sa.getXManaCostPaid() != null) {
                c.setX(sa.getXManaCostPaid());
            }
            session.stream.emitAction(b -> b.setCastSpell(c));
            optionalCosts(si.getActivatingPlayer(), sa);
            return;
        }
        if (sa.isTrigger()) {
            if (!session.ids.hasTriggerId(sa)) {
                // not seen while waiting (put on the stack without passing the simultaneous-entry list)
                session.stats.note("trigger ID issued at stacking: " + host.getName());
                announceTrigger(sa, sourceId, true);
            }
            long abilityId = session.ids.abilityId(si);
            waitingTriggers.remove(abilityId);
            TriggeredAbilityStacked.Builder t = TriggeredAbilityStacked.newBuilder().setSeat(seat).setAbilityId(abilityId)
                .addAllTargets(targets).addAllPayment(payment(sa)).addAllModes(modes(sa));
            if (sa.getXManaCostPaid() != null) {
                t.setX(sa.getXManaCostPaid());
            }
            session.stream.emitAction(b -> b.setTriggerStacked(t));
            return;
        }
        long abilityId = session.ids.abilityId(si);
        AbilityKey key = session.keys.abilityKey(sa);
        ActivateAbility.Builder a = ActivateAbility.newBuilder().setSeat(seat).setSourceId(sourceId).setAbilityId(abilityId)
            .addAllTargets(targets).addAllPayment(payment(sa)).addAllModes(modes(sa)).addAllCostIds(costIds(sa));
        if (key != null) {
            a.setAbility(key);
        }
        if (sa.getXManaCostPaid() != null) {
            a.setX(sa.getXManaCostPaid());
        }
        session.stream.emitAction(b -> b.setActivateAbility(a));
    }

    /**
     * The objects a spell's or ability's costs used (sacrificed, discarded, exiled, tapped, returned), by the ID they
     * had when the action began, in Forge's order of cost kinds.
     */
    private List<Long> costIds(SpellAbility sa) {
        List<Long> out = new ArrayList<>();
        for (var cell : sa.getPaidHash().cellSet()) {
            if (cell.getValue() == null || cell.getColumnKey() == null || !cell.getColumnKey()) {
                continue; // only cards paid for the cost itself (intrinsic), not remembered by an effect
            }
            for (Card c : cell.getValue()) {
                long id = session.zoneSync.idsAtActionStart.getOrDefault(c.getId(), session.ids.idOf(c));
                if (id != 0 && !out.contains(id)) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    private List<ManaPayment> payment(SpellAbility sa) {
        List<ManaPayment> out = new ArrayList<>();
        java.util.Set<Integer> madeTold = new java.util.HashSet<>(); // Forge card IDs (the spent mana's source may be a copy)
        for (Mana m : sa.getPayingMana()) {
            // the source's ID when the action began: a source sacrificed for its mana (an Eldrazi Spawn) has left
            Card src = m.getSourceCard();
            long srcId = src == null ? 0 : session.zoneSync.idsAtActionStart.getOrDefault(src.getId(), session.ids.idOf(src));
            ManaAbilityUse.Builder u = ManaAbilityUse.newBuilder().setSourceId(srcId)
                .addProduced(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(m.getColor())).setAmount(1));
            if (m.getManaAbility() != null && m.getManaAbility().getSourceSA() != null) {
                AbilityKey k = session.keys.abilityKey(m.getManaAbility().getSourceSA());
                if (k != null) {
                    u.setAbility(k);
                }
            }
            // a source that made more than the payment spent of it (a filter's second unit, floating): all it made,
            // on its first piece; the units it made that are still in the pool are the rest
            if (src != null && madeTold.add(src.getId())) {
                List<ManaUnit> made = new ArrayList<>();
                for (Mana spent : sa.getPayingMana()) {
                    if (spent.getSourceCard() != null && spent.getSourceCard().getId() == src.getId()) {
                        made.add(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(spent.getColor())).setAmount(1).build());
                    }
                }
                int spentCount = made.size();
                for (Mana floating : sa.getActivatingPlayer().getManaPool()) {
                    if (floating.getSourceCard() != null && floating.getSourceCard().getId() == src.getId()) {
                        made.add(ManaUnit.newBuilder().setColor(ObservationBuilder.colorLetter(floating.getColor())).setAmount(1).build());
                    }
                }
                if (made.size() > spentCount) {
                    u.addAllMade(made);
                }
            }
            out.add(ManaPayment.newBuilder().setAbility(u).build());
        }
        return out;
    }
}
