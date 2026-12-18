package magicdosa.agent.shadow;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.phase.PhaseType;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.StateCopy;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.LogSink;
import magicdosa.adapter.forge.ReplayAiController;
import magicdosa.adapter.forge.ReplaySource;
import magicdosa.adapter.forge.SnapshotBuilder;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LibraryOrder;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.TurnStartSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The shadow game's side of the search: the anchor copy a search starts from, tree reuse between decisions, when a
 * request is searched and when the policy answers alone, the search itself (searchedOnce) and the combat kill check
 * on its answer. Its state is not saved for recovery 1: every use compares the recovery counters it was taken at.
 */
final class ShadowSearchBridge {
    private final ShadowGame shadowGame;

    ShadowSearchBridge(ShadowGame shadowGame) {
        this.shadowGame = shadowGame;
    }

    /**
     * Confirmed-kill checker (measurement only, never changes the answer): at the viewer's attack declaration, whether
     * attacking with everything was a confirmed kill and whether the answer kept it; at its block declaration, whether
     * the answer took lethal damage that some blocks would have prevented. Counted in the live stats ("kill: ...").
     */
    DecisionResponse judgeCombat(DecisionRequest real, DecisionResponse resp) {
        resp = magicdosa.agent.search.CombatFeatures.record(real, resp); // protocol 21, on every answer path
        if (shadowGame.live == null || (real.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
                && real.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_BLOCKERS)) {
            return resp;
        }
        // protocol 17: the verdict, from the deciding seat's view, recorded on the answer
        magicdosa.protocol.v1.KillCheckOutcome verdict = magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_UNSPECIFIED;
        boolean approximate = false;
        Map<String, Integer> out = new java.util.TreeMap<>();
        try {
            int actingSeat = real.hasActingSeat() ? real.getActingSeat() : real.getSeat();
            Player me = shadowGame.game.getRegisteredPlayers().get(actingSeat);
            if (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS) {
                Player opp = me.getWeakestOpponent();
                List<forge.game.card.Card> possible = new ArrayList<>();
                List<forge.game.card.Card> chosen = new ArrayList<>();
                for (int i = 0; i < real.getCandidatesCount(); i++) {
                    var c = real.getCandidates(i);
                    if (!c.hasAttack() || !c.getAttack().getDefender().hasPlayerSeat()) {
                        continue; // planeswalkers and battles: not a kill
                    }
                    forge.game.card.Card a = shadowGame.session.cardOf(c.getAttack().getAttackerId());
                    if (a == null) {
                        continue;
                    }
                    if (!possible.contains(a)) {
                        possible.add(a);
                    }
                    if (resp.getChosenList().contains(i) && !chosen.contains(a)) {
                        chosen.add(a);
                    }
                }
                magicdosa.agent.search.KillCheck.Outcome all = magicdosa.agent.search.KillCheck.evaluate(possible, opp);
                int life = opp.getLife();
                verifyKillCheck(out, "attack", possible, opp, all);
                verdict = all.lethal(life) ? magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_KILL
                    : magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_NONE;
                approximate = all.lethal(life) && all.approximate();
                if (all.lethal(life)) {
                    out.put("kill: available", 1);
                    if (!magicdosa.agent.search.KillCheck.evaluate(chosen, opp).lethal(life)) {
                        out.put("kill: missed", 1);
                    }
                    if (all.approximate()) {
                        out.put("kill: approximate", 1);
                    }
                }
            } else {
                forge.game.combat.Combat combat = shadowGame.game.getPhaseHandler().getCombat();
                if (combat == null) {
                    return resp;
                }
                List<forge.game.card.Card> attackers = new ArrayList<>();
                for (forge.game.card.Card a : combat.getAttackers()) {
                    if (combat.getDefenderByAttacker(a) == me) {
                        attackers.add(a);
                    }
                }
                Map<forge.game.card.Card, forge.game.card.Card> blockOf = new java.util.HashMap<>();
                for (int i : resp.getChosenList()) {
                    var c = real.getCandidates(i);
                    if (c.hasBlock()) {
                        forge.game.card.Card a = shadowGame.session.cardOf(c.getBlock().getAttackerId());
                        forge.game.card.Card b = shadowGame.session.cardOf(c.getBlock().getBlockerId());
                        if (a != null && b != null) {
                            blockOf.putIfAbsent(a, b);
                        }
                    }
                }
                magicdosa.agent.search.KillCheck.Outcome best = magicdosa.agent.search.KillCheck.evaluate(attackers, me);
                int life = me.getLife();
                verifyKillCheck(out, "block", attackers, me, best);
                verdict = best.lethal(life) ? magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_DEATH
                    : magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_NONE;
                approximate = best.lethal(life) && best.approximate();
                int took = magicdosa.agent.search.KillCheck.damageWith(attackers, blockOf);
                if (best.lethal(life)) {
                    out.put("kill: lethal attack unpreventable", 1);
                } else if (took >= life) {
                    out.put("kill: preventable lethal taken", 1);
                    if (best.approximate()) {
                        out.put("kill: approximate", 1);
                    }
                }
            }
        } catch (RuntimeException e) {
            out.put("kill: check failed: " + e.getClass().getSimpleName(), 1);
            verdict = magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_UNSPECIFIED;
            approximate = false;
        }
        if (!out.isEmpty()) {
            shadowGame.live.searched(null, out);
        }
        return resp.toBuilder().setKillCheck(verdict).setKillCheckApproximate(approximate).build();
    }

    /**
     * Budget randomization's floor rule (2026-11-30 directive "처리量" item 3): at the viewer's attack declaration, whether
     * attacking with everything the candidates allow at the weakest opponent is a confirmed kill, the same verdict
     * {@link #judgeCombat} records as {@code kill_check} KILL. Any other decision type: false. A checker failure counts
     * as a kill (the full budget is the safe side).
     */
    private boolean attackKillPossible(DecisionRequest real) {
        if (real.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS) {
            return false;
        }
        try {
            int actingSeat = real.hasActingSeat() ? real.getActingSeat() : real.getSeat();
            Player me = shadowGame.game.getRegisteredPlayers().get(actingSeat);
            Player opp = me.getWeakestOpponent();
            List<forge.game.card.Card> possible = new ArrayList<>();
            for (int i = 0; i < real.getCandidatesCount(); i++) {
                var c = real.getCandidates(i);
                if (!c.hasAttack() || !c.getAttack().getDefender().hasPlayerSeat()) {
                    continue;
                }
                forge.game.card.Card a = shadowGame.session.cardOf(c.getAttack().getAttackerId());
                if (a != null && !possible.contains(a)) {
                    possible.add(a);
                }
            }
            return magicdosa.agent.search.KillCheck.evaluate(possible, opp).lethal(opp.getLife());
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Measurement only ({@code -Dmagicdosa.killVerify=true}): the checker's least damage, with the blocks it found, dealt
     * by Forge on a copy (KillCheckCopy); counted as agreeing or differing, exact and approximate cases apart, so the
     * checker's own error rate can be read from replays of existing logs.
     */
    private void verifyKillCheck(Map<String, Integer> out, String where, List<forge.game.card.Card> attackers,
                                 Player defender, magicdosa.agent.search.KillCheck.Outcome o) {
        if (!Boolean.getBoolean("magicdosa.killVerify") || attackers.isEmpty()) {
            return;
        }
        String kind = o.approximate() ? "approximate" : "exact";
        Integer copy;
        try {
            copy = magicdosa.agent.search.KillCheckCopy.damageOnCopy(shadowGame.game, attackers, defender, o.bestBlocks());
        } catch (RuntimeException e) {
            copy = null;
        }
        String verdict = copy == null ? "copy failed" : copy == o.minDamage() ? "agree" : "differ";
        out.merge("kill verify: " + verdict + " (" + kind + ")", 1, Integer::sum);
        System.out.println("KILLVERIFY " + where + " " + kind + " " + verdict + " checker=" + o.minDamage() + " copy=" + copy
            + " life=" + defender.getLife() + " attackers=" + attackers.size() + " blocks=" + o.bestBlocks().size()
            + (o.approximate() ? " factors=" + o.factors() : "") + " turn=" + shadowGame.game.getPhaseHandler().getTurn());
    }

    /** The viewer's last priority point (search): a copy of the shadow there and the record position of that decision. */
    private Game anchorGame;
    private int anchorAt = -1;
    private int anchorRecoveries = -1;
    /** The event the anchor's priority decision was asked after (the library tops since are taken from the record). */
    private long anchorSeq;

    /**
     * An anchor taken since the last recovery (a recovery may have corrected the state the anchor copied) in the step
     * the shadow is in now: the decisions inside an action come in the step of the priority decision that started it.
     * An older anchor (the viewer was not asked since: auto passes, mana-only stops) would replay into another step and
     * never reach the root (a cleanup discard searched from a priority turns earlier).
     */
    boolean anchorValid() {
        return anchorGame != null && anchorRecoveries == shadowGame.result.recoveries1 + shadowGame.result.recoveries2
            && anchorTurn == shadowGame.game.getPhaseHandler().getTurn()
            && anchorPhase == shadowGame.game.getPhaseHandler().getPhase();
    }

    /** The shadow's turn and step where the anchor was taken (a declaration anchor's game is rewound before them). */
    private int anchorTurn;
    private forge.game.phase.PhaseType anchorPhase;

    /**
     * Whether the anchor was taken elsewhere than at an asked priority decision: at a priority the viewer passed unasked
     * ({@link #unaskedPriority}) or at its own combat declaration. Such an anchor serves only the methods whose
     * {@link #unaskedAnchor} switch is on.
     */
    private boolean anchorUnasked;

    /** Why {@link #anchorValidFor} is false, for the search debug output. */
    String anchorState(DecisionRequest real) {
        if (anchorGame == null) {
            return "no anchor";
        }
        var ph = shadowGame.game.getPhaseHandler();
        return "anchor turn " + anchorTurn + " " + anchorPhase + " (now " + ph.getTurn() + " " + ph.getPhase() + "), recoveries "
            + anchorRecoveries + " (now " + (shadowGame.result.recoveries1 + shadowGame.result.recoveries2) + "), unasked "
            + anchorUnasked + ", method " + shadowGame.session.askingMethod();
    }

    private void anchored(Game copy, long seq, boolean unasked) {
        anchorGame = copy;
        anchorAt = shadowGame.rec.decisions.size(); // a decision asked now joins the record there once answered
        anchorRecoveries = shadowGame.result.recoveries1 + shadowGame.result.recoveries2;
        anchorSeq = seq;
        anchorTurn = shadowGame.game.getPhaseHandler().getTurn();
        anchorPhase = shadowGame.game.getPhaseHandler().getPhase();
        anchorUnasked = unasked;
    }

    /**
     * 12-14 delegation removal (user decision, from generation 2): per Forge decision method, a decision inside a
     * resolving effect whose step had no asked priority decision of the viewer is searched from the viewer's last
     * priority there it passed unasked (an opponent's Geier Reach Sanitarium under its Teferi: the viewer's discard),
     * instead of the shadow's Forge AI answering it. One switch per method,
     * {@code -Dmagicdosa.search.unaskedAnchor.<method>=true} (chooseCardsToDiscardFrom, ...), default off.
     */
    static boolean unaskedAnchor(String method) {
        return method != null && Boolean.getBoolean("magicdosa.search.unaskedAnchor." + method);
    }

    /** Whether any {@link #unaskedAnchor} switch is on. */
    static boolean unaskedAnchorAny() {
        return System.getProperties().stringPropertyNames().stream()
            .anyMatch(k -> k.startsWith("magicdosa.search.unaskedAnchor.") && Boolean.getBoolean(k));
    }

    /** {@link #anchorValid} for this root: an unasked anchor only for the methods its switch is on for. */
    boolean anchorValidFor(DecisionRequest real) {
        return anchorValid() && (!anchorUnasked || unaskedAnchor(shadowGame.session.askingMethod()));
    }

    /**
     * The viewer passed a priority it was not asked, something on the stack (a decision inside its resolution may
     * follow): the anchor is taken here unless an asked one of this step stands. Measurement-free when every
     * {@link #unaskedAnchor} switch is off.
     */
    void unaskedPriority() {
        if (!unaskedAnchorAny() || shadowGame.live.search() == null || shadowGame.live.search().networkAlone()
                || shadowGame.game.getStack().isEmpty() || anchorValid() && !anchorUnasked
                || shadowGame.realCursor() == Long.MIN_VALUE || !GameCopier.stackCopyable(shadowGame.game)) {
            return;
        }
        long ta = magicdosa.agent.Timing.start(); // measurement only
        try {
            anchored(magicdosa.agent.search.ForgeSearchGame.anchorCopy(shadowGame.game), shadowGame.realCursor(), true);
        } catch (RuntimeException e) {
            anchorGame = null;
            shadowGame.live.searched(null, java.util.Map.of("anchor: unasked priority, copy failed", 1));
            return;
        }
        magicdosa.agent.Timing.add("search.anchorCopyUnasked", ta);
        shadowGame.live.searched(null, java.util.Map.of("anchor: unasked priority", 1));
    }

    /**
     * The last event the anchor's library tops are taken from. The looks still open at the root (the run of looked-at
     * library cards at the end of the record, and the root's own request) are left out: whether they are a dig's top
     * cards or a search's (whose shuffle comes after the choice) is not known yet; those cards are seen now, where they
     * are now (trig2-1-g1: a fetch land's search listed its lands as top cards, and a land known at the bottom moved to
     * the top in every copy).
     */
    private long topsUntilSeq() {
        long untilSeq = ShadowGame.OPEN_LOOKS_OUT ? anchorSeq : Long.MAX_VALUE;
        for (Event e : ShadowGame.OPEN_LOOKS_OUT ? shadowGame.rec.events.tailMap(anchorSeq, false).values() : List.<Event>of()) {
            boolean look = e.getBodyCase() == Event.BodyCase.CARD_REVEALED
                && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY;
            if (!look) {
                untilSeq = e.getSeq();
            }
        }
        return untilSeq;
    }

    private java.util.Map<Integer, List<Integer>> anchorTops() {
        long untilSeq = topsUntilSeq();
        java.util.Map<Integer, List<Integer>> out = new java.util.HashMap<>();
        for (int s = 0; s < shadowGame.game.getRegisteredPlayers().size(); s++) {
            out.put(s, tops(s, anchorSeq, untilSeq));
        }
        return out;
    }

    /**
     * Per seat, for each shuffle of its library the root seat's record shows since the anchor (up to the open looks), the
     * cards taken or looked at from the top after it, as {@link #anchorTops} ({@link ShadowLibrary#departures} stops at
     * the next shuffle). Only what the record shows the root seat: the shadow's cards under the IDs it saw.
     */
    private java.util.Map<Integer, List<List<Integer>>> anchorAfterShuffles() {
        long untilSeq = topsUntilSeq();
        java.util.Map<Integer, List<List<Integer>>> out = new java.util.HashMap<>();
        for (Event e : shadowGame.rec.events.subMap(anchorSeq, false, untilSeq, true).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                int s = (int) e.getLibraryShuffled().getSeat();
                out.computeIfAbsent(s, k -> new ArrayList<>()).add(tops(s, e.getSeq(), untilSeq));
            }
        }
        return out;
    }

    /**
     * The cards the record shows the root seat itself saw since the anchor (up to the open looks): its stream names them,
     * or lists the seat among those they were shown to. A look only the other seat made (Mishra's Bauble on the root
     * seat's library) shows which object, not what it is (audit 12-14 S1). As the shadow's Forge card numbers now.
     */
    private Set<Integer> anchorOwnSeen() {
        long untilSeq = topsUntilSeq();
        Set<Integer> out = new java.util.HashSet<>();
        for (Event e : shadowGame.rec.events.subMap(anchorSeq, false, untilSeq, true).values()) {
            if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED && (!e.getCardRevealed().getOracleId().isEmpty()
                    || e.getCardRevealed().getRevealedToSeatsList().contains(shadowGame.viewer))) {
                Card c = shadowGame.session.cardOfFormer(e.getCardRevealed().getId());
                if (c != null) {
                    out.add(c.getId());
                }
            }
        }
        return out;
    }

    private List<Integer> tops(int s, long fromSeq, long untilSeq) {
        List<Integer> top = new ArrayList<>();
        Set<Long> listed = new java.util.HashSet<>();
        for (long id : shadowGame.shadowLibrary.departures(s, fromSeq, untilSeq)) {
            if (id != ShadowLibrary.UNKNOWN && !listed.add(id)) {
                continue; // looked at again (a dig shows its cards at each of its choices): one place
            }
            Card c = id == ShadowLibrary.UNKNOWN ? null : shadowGame.session.cardOfFormer(id);
            top.add(c == null ? -1 : c.getId());
        }
        return top;
    }

    /** Tree reuse ({@link magicdosa.agent.search.TreeReuse}): the seat's previous search, and where it stood. */
    private magicdosa.agent.search.TreeReuse.Previous reusePrev;
    private int reusePrevTurn = -1;
    private int reusePrevRecoveries = -1;
    /** The search {@link #searchedOnce} just ran (its tree and game), for {@link #reusePrev}. */
    private magicdosa.agent.search.IsMcts justSearched;
    private magicdosa.agent.search.ForgeSearchGame justSearchedGame;

    /**
     * The network cache of this seat's last search and its turn: the next search in the same turn starts with its answers
     * ({@link magicdosa.agent.model.NetworkCache#KEEP_BYTES}; exact, the key is the whole input). Another turn starts
     * empty: the states it asks about are mostly new, and the cache would only grow.
     */
    private magicdosa.agent.model.NetworkCache lastNetCache;
    private int lastNetCacheTurn = -1;

    private magicdosa.agent.model.NetworkCache keptNetCache() {
        magicdosa.agent.model.NetworkCache c = lastNetCache;
        lastNetCache = null; // handed on once: the next search owns the entries
        return c != null && lastNetCacheTurn == shadowGame.game.getPhaseHandler().getTurn() ? c : null;
    }

    /** Subtree carry-over ({@link magicdosa.agent.search.SubtreeCarry}): the seat's previous Gumbel search and where. */
    private magicdosa.agent.search.SubtreeCarry.Previous carryPrev;
    private int carryPrevTurn = -1;
    private int carryPrevRecoveries = -1;
    private long carryPrevSeq = -1;
    /** The applied sequence number of the root {@link #searchedOnce} just searched, and whether that search failed. */
    private long justSearchedSeq = -1;
    private boolean justSearchedFailed;

    /**
     * A rebuild made a new shadow game: the anchor copy and the previous search (its tree and its copy) belong to the
     * old one. The turn and the recovery counters already make them unusable; letting them go here frees the old Forge
     * game now rather than at the next search (audit 12-07 M4).
     */
    void rebuilt() {
        anchorGame = null;
        reusePrev = null;
        carryPrev = null;
        justSearched = null;
        justSearchedGame = null;
    }

    /** Carry-over is on and the search is Gumbel. */
    private boolean carryOn() {
        return magicdosa.agent.search.SubtreeCarry.ON && shadowGame.live.search() != null
            && shadowGame.live.search().gumbel() != null;
    }

    /**
     * Whether this root carries the previous tree's subtree (counted as "carry: ..."): only within the turn of the
     * previous search, with no shadow recovery since and a single-pick root; then {@link
     * magicdosa.agent.search.SubtreeCarry#decide} on the events since the previous root.
     */
    private magicdosa.agent.search.SubtreeCarry.Decision carryDecision(magicdosa.agent.search.ForgeSearchGame g,
                                                                     DecisionRequest real) {
        magicdosa.agent.search.SubtreeCarry.Decision d;
        if (carryPrev == null || carryPrevTurn != shadowGame.game.getPhaseHandler().getTurn()) {
            d = new magicdosa.agent.search.SubtreeCarry.Decision(magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_NO_PREVIOUS, null);
        } else if (carryPrevRecoveries != shadowGame.result.recoveries1 + shadowGame.result.recoveries2) {
            d = new magicdosa.agent.search.SubtreeCarry.Decision(magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_RECOVERY, null);
        } else if (real.getConstraints().getMax() > 1) {
            d = new magicdosa.agent.search.SubtreeCarry.Decision(magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_MULTI_PICK, null);
        } else {
            long tc = magicdosa.agent.Timing.start(); // measurement only
            d = magicdosa.agent.search.SubtreeCarry.decide(carryPrev, g,
                shadowGame.rec.events.subMap(carryPrevSeq, false, real.getAppliedSeq(), true).values(), shadowGame.viewer);
            magicdosa.agent.Timing.add("search.carryDecision", tc);
            if (magicdosa.agent.search.SubtreeCarry.LOST
                && d.outcome() == magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_PUBLIC_INFO) {
                shadowGame.live.searched(null, magicdosa.agent.search.SubtreeCarry.lostOnPublicInfo(carryPrev, g,
                    shadowGame.rec.events.subMap(carryPrevSeq, false, real.getAppliedSeq(), true).values(),
                    shadowGame.viewer));
            }
        }
        shadowGame.live.searched(null, Map.of("carry: " + d.outcome().name().replace("CARRY_OUTCOME_", "")
            .toLowerCase(java.util.Locale.ROOT).replace('_', ' '), 1));
        return d;
    }

    /**
     * Protocol 17: the run's root estimate, the leaf network's value of the root request over the first step's
     * candidates when a leaf model is loaded (else the root mean stays). Recorded only; the search does not read it.
     */
    private static void rootEstimate(magicdosa.agent.search.SearchResult r, magicdosa.agent.search.ForgeSearchGame g,
                                     DecisionRequest real) {
        magicdosa.agent.model.Evaluator net = magicdosa.agent.model.LeafNetwork.get();
        if (net == null || r.steps.isEmpty()) {
            return;
        }
        List<Integer> candidates = new ArrayList<>();
        for (String a : r.steps.get(0).actions()) {
            candidates.add(g.rootCandidate(a));
        }
        long t = magicdosa.agent.Timing.start(); // measurement only
        // in the leaves' units (match value: the match-result head, docs/match-value.md)
        r.withRootEstimate(magicdosa.agent.search.MatchValue.of(net.evaluate(real, candidates, List.of())));
        magicdosa.agent.Timing.addHistogram("search.rootEstimate", t);
    }

    /** Tree reuse is on or measured, and the search is UCB1 (Gumbel's sequential halving starts fresh at every root). */
    private boolean reuseOn() {
        return magicdosa.agent.search.TreeReuse.MODE != magicdosa.agent.search.TreeReuse.Mode.OFF && shadowGame.live.search() != null
            && shadowGame.live.search().gumbel() == null;
    }

    DecisionResponse searched(DecisionRequest real) {
        justSearched = null;
        DecisionResponse resp;
        try {
            if (real.getDecisionId() == ShadowGame.SEARCH_ERROR_TEST_AT && ShadowGame.SEARCH_ERROR_TEST_FIRED.compareAndSet(false, true)) {
                throw new StackOverflowError("test search error at decision " + ShadowGame.SEARCH_ERROR_TEST_AT); // tests only
            }
            boolean slow = real.getDecisionId() == ShadowGame.SLOW_SEARCH_TEST_AT; // tests only
            if (slow) {
                magicdosa.agent.search.SearchProgress.slowForTests(ShadowGame.SLOW_SEARCH_TEST_MS);
            }
            try {
                resp = searchedOnce(real);
            } finally {
                if (slow) {
                    magicdosa.agent.search.SearchProgress.slowForTests(0);
                }
            }
        } catch (ShadowGame.Unwind | ThreadDeath u) {
            throw u; // the shadow's own unwinds, the hang safeguard ending this thread
        } catch (Throwable e) {
            // an Error or exception of the search itself (OutOfMemoryError, StackOverflowError, the code around IsMcts:
            // audit-adapter S1 item 3): the search runs on copies, the shadow game is as it was. This decision is a
            // failed search (the network alone), logged in full and counted; before, the shadow ended in an error
            reusePrev = null;
            carryPrev = null;
            String detail = ShadowGame.describe(e);
            System.err.println("agent-core: search error game=" + shadowGame.rec.header.getGameId() + " seat=" + shadowGame.viewer + " decision "
                + real.getDecisionId() + " " + real.getType() + " turn " + real.getObservation().getGame().getTurn()
                + " thread=" + Thread.currentThread().getName() + "\n" + detail);
            shadowGame.sample(shadowGame.result.samples, "decision " + real.getDecisionId() + ": search error " + e);
            shadowGame.live.searched(null, java.util.Map.of("search error: " + e.getClass().getSimpleName(), 1));
            return skipped(shadowGame.live.withoutShadow(real, "search failed: error " + e.getClass().getSimpleName()),
                magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED);
        }
        if (carryOn() && justSearched != null) {
            // the action the seat played (with -Dfollow the recorded one): the next search carries what lies below it.
            // A decision answered without a search (one candidate) leaves the previous search in place: the events
            // since and the public state decide at the next root
            String played = justSearchedFailed || resp.getChosenCount() != 1 ? null : justSearchedGame.rootName(resp.getChosen(0));
            magicdosa.agent.search.ForgeSearchGame pg = justSearchedGame;
            carryPrev = played == null || justSearched.lastTree() == null ? null
                : new magicdosa.agent.search.SubtreeCarry.Previous(justSearched.lastTree(), pg::nodeSignature, real.getSeat(), played,
                    magicdosa.agent.search.SubtreeCarry.DEBUG ? pg::nodeMessage : null);
            carryPrevTurn = shadowGame.game.getPhaseHandler().getTurn();
            carryPrevRecoveries = shadowGame.result.recoveries1 + shadowGame.result.recoveries2;
            carryPrevSeq = justSearchedSeq;
        }
        if (reuseOn() && justSearched != null) {
            // the action the seat played (with -Dfollow the recorded one): the next search looks below it
            String played = resp.getChosenCount() == 1 ? justSearchedGame.rootName(resp.getChosen(0)) : null;
            reusePrev = played == null || justSearched.lastTree() == null ? null
                : new magicdosa.agent.search.TreeReuse.Previous(justSearched.lastTree(), justSearchedGame, real.getSeat(), played);
            reusePrevTurn = shadowGame.game.getPhaseHandler().getTurn();
            reusePrevRecoveries = shadowGame.result.recoveries1 + shadowGame.result.recoveries2;
        }
        return resp;
    }

    /**
     * The previous tree's node for this search's root, or null (counted): only within the turn of the previous search
     * and with no shadow recovery since (a recovery may have corrected the state the tree was grown from).
     */
    private magicdosa.agent.search.TreeReuse.Found reuseFound(magicdosa.agent.search.ForgeSearchGame g) {
        String why;
        magicdosa.agent.search.TreeReuse.Found f = null;
        if (reusePrev == null) {
            why = "no previous tree";
        } else if (reusePrevTurn != shadowGame.game.getPhaseHandler().getTurn()) {
            why = "another turn";
        } else if (reusePrevRecoveries != shadowGame.result.recoveries1 + shadowGame.result.recoveries2) {
            why = "recovery since";
        } else {
            f = magicdosa.agent.search.TreeReuse.find(reusePrev, g.rootCanonKey());
            why = f == null ? "not in the previous tree" : "found";
            if (f == null) {
                magicdosa.agent.search.TreeReuse.explainMiss(reusePrev, g.rootRequest());
            }
        }
        shadowGame.live.searched(null, Map.of("tree reuse: " + why, 1));
        return f;
    }

    /** A step with nothing to choose: search skipped, cause single candidate (no visit ratios, no statistics). */
    static final magicdosa.protocol.v1.Method SINGLE_CANDIDATE = magicdosa.protocol.v1.Method.newBuilder()
        .setPrior(magicdosa.protocol.v1.Prior.PRIOR_UNIFORM)
        .setSkipped(magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SINGLE_CANDIDATE).build();

    /**
     * P4′ (2026-12-02, protocol 31; user direction: the shadow's Forge AI tier is transitional, every decision ends up
     * the network's): a search root the search cannot copy (a triggered ability or a copy on the stack, or a decision
     * inside an action with no anchor) is answered by the policy head instead of the shadow's Forge AI. A switch,
     * default off ({@code -Dmagicdosa.search.policyWhereUnsearchable=true}). Needs a model.
     */
    static boolean policyWhereUnsearchable() {
        return Boolean.getBoolean("magicdosa.search.policyWhereUnsearchable");
    }

    /**
     * Full P4 (2026-12-02): whether the stack keeps this request from being searched. A search copies the current
     * shadow for the roots it copies now (priority, combat declarations, the cleanup discard) and any other request
     * (counted as before); an inner root (a target, an option, cards chosen inside an action) is copied from its
     * anchor, which was copied whole at the priority decision, so its stack now does not matter (off: {@code
     * -Dmagicdosa.search.innerRootsFromAnchor=false}, every request needs a copyable stack, as before).
     */
    boolean stackBlocks(DecisionRequest real) {
        boolean fromAnchor = Boolean.parseBoolean(System.getProperty("magicdosa.search.innerRootsFromAnchor", "true"))
            && magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType())
            && !magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real);
        return !fromAnchor && !GameCopier.stackCopyable(shadowGame.game);
    }

    /** P4′: why this search root cannot be searched (the policy head answers it then), or null (searched, or not a root). */
    magicdosa.protocol.v1.SearchSkipReason unsearchable(DecisionRequest real) {
        if (!policyWhereUnsearchable() || shadowGame.live.search() == null || shadowGame.live.search().networkAlone()) {
            return null;
        }
        boolean withoutAnchor = magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real);
        boolean inner = magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType());
        if (!withoutAnchor && !inner) {
            return null; // not a search root (trigger order, damage assignment, mana payment, ...): unchanged
        }
        if (stackBlocks(real)) {
            return magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_STACK_NOT_COPYABLE;
        }
        if (!withoutAnchor && !anchorValidFor(real)) {
            return magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_NO_ANCHOR;
        }
        return null;
    }

    /**
     * {@code resp} with every step's method marked skipped for {@code why}. A response without steps (the empty
     * selection, nothing chosen) gets one step, "done" chosen, so the reason reaches the log and the shard (12-07, G7:
     * a failed search answered that way left no SEARCH_FAILED row).
     */
    static DecisionResponse skipped(DecisionResponse resp, magicdosa.protocol.v1.SearchSkipReason why) {
        DecisionResponse.Builder b = resp.toBuilder();
        if (b.getStepsCount() == 0 && b.getChosenCount() == 0) {
            b.addSteps(magicdosa.protocol.v1.DecisionStep.newBuilder().setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL)
                .addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setDone(true)).setChosen(0));
        }
        for (int i = 0; i < b.getStepsCount(); i++) {
            b.setSteps(i, b.getSteps(i).toBuilder().setMethod(b.getSteps(i).getMethod().toBuilder().setSkipped(why)));
        }
        return b.build();
    }

    /** The empty selection where nothing fits ({@link magicdosa.agent.search.ForgeSearchGame#nothingFits}): no search. */
    private DecisionResponse nothingFits(DecisionRequest real) {
        shadowGame.live.searched(null, java.util.Map.of("single candidate: nothing fits", 1));
        return DecisionResponse.newBuilder().setGameId(real.getGameId()).setDecisionId(real.getDecisionId())
            .addSteps(magicdosa.protocol.v1.DecisionStep.newBuilder().setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL)
                .addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setDone(true))
                .setChosen(0).setMethod(SINGLE_CANDIDATE)).build();
    }

    /** P4′: the policy head's answer to an unsearchable root, its steps marked search skipped for {@code why}. */
    DecisionResponse policyWhereUnsearchable(DecisionRequest real, magicdosa.protocol.v1.SearchSkipReason why) {
        if (magicdosa.agent.search.ForgeSearchGame.nothingFits(real)) {
            return nothingFits(real);
        }
        if (magicdosa.agent.search.ForgeSearchGame.forced(real)) {
            shadowGame.live.searched(null, java.util.Map.of("single candidate", 1));
            return DecisionResponse.newBuilder().setGameId(real.getGameId()).setDecisionId(real.getDecisionId()).addChosen(0)
                .addSteps(magicdosa.protocol.v1.DecisionStep.newBuilder().setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL)
                    .addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setIndex(0))
                    .setChosen(0).setMethod(SINGLE_CANDIDATE)).build();
        }
        magicdosa.agent.model.Evaluator net = magicdosa.agent.model.LeafNetwork.get();
        if (net == null) {
            throw new IllegalStateException("policy where unsearchable without a model (-Dmagicdosa.search.leafModel)");
        }
        long t0 = magicdosa.agent.Timing.start(); // measurement only
        DecisionResponse resp = new magicdosa.agent.policy.NetworkPolicy(net, magicdosa.agent.model.LeafNetwork.fileName(),
                magicdosa.agent.policy.NetworkPolicy.TEMPERATURE)
            .decide(real);
        magicdosa.agent.Timing.addHistogram("network.decision", t0);
        DecisionResponse.Builder b = skipped(resp, why).toBuilder();
        DecisionResponse follow = ShadowGame.FOLLOW;
        if (follow != null && follow.getDecisionId() == real.getDecisionId()) {
            // measurement only (SearchReplay -Dfollow): the policy head answered, the shadow plays the recorded answer
            shadowGame.live.searched(null, java.util.Map.of("policy head: " + (b.getChosenList().equals(follow.getChosenList())
                ? "same as the log" : "differs from the log"), 1));
            return follow;
        }
        return b.build();
    }

    private DecisionResponse searchedOnce(DecisionRequest real) {
        if (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
            // the anchor for searches of the decisions inside the action this priority decision may start
            long ta = magicdosa.agent.Timing.start(); // measurement only
            anchored(magicdosa.agent.search.ForgeSearchGame.anchorCopy(shadowGame.game), real.getAppliedSeq(), false);
            magicdosa.agent.Timing.add("search.anchorCopy", ta);
        } else if ((real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
                || real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_BLOCKERS) && unaskedAnchorAny()) {
            // 12-14 delegation removal: the anchor for the decisions inside the declaration (an attack trigger's
            // target, chosen as it goes on the stack before any priority of the step), switch per method
            long ta = magicdosa.agent.Timing.start(); // measurement only
            try {
                anchored(magicdosa.agent.search.ForgeSearchGame.declarationAnchorCopy(shadowGame.game), real.getAppliedSeq(), true);
                shadowGame.live.searched(null, java.util.Map.of("anchor: combat declaration", 1));
            } catch (RuntimeException e) {
                anchorGame = null;
                shadowGame.live.searched(null, java.util.Map.of("anchor: combat declaration, copy failed", 1));
            }
            magicdosa.agent.Timing.add("search.anchorCopyDeclaration", ta);
        }
        magicdosa.protocol.v1.DecisionStep.Builder step = magicdosa.protocol.v1.DecisionStep.newBuilder()
            .setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL);
        for (int i = 0; i < real.getCandidatesCount(); i++) {
            step.addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setIndex(i));
        }
        DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(real.getGameId())
            .setDecisionId(real.getDecisionId());
        DecisionResponse followOnly = ShadowGame.FOLLOW;
        java.util.Set<Long> only = ShadowGame.SEARCH_ONLY;
        if (followOnly != null && only != null && followOnly.getDecisionId() == real.getDecisionId()
                && !only.contains(real.getDecisionId())) {
            return followOnly; // measurement only (SearchReplay): not a selected root, the recorded answer without search
        }
        if (magicdosa.agent.search.ForgeSearchGame.nothingFits(real)) {
            return nothingFits(real);
        }
        if (magicdosa.agent.search.ForgeSearchGame.forced(real)) {
            // one candidate that must be chosen (2026-11-28 user directive: any decision type, no budget spent)
            step.setChosen(0).setMethod(SINGLE_CANDIDATE);
            shadowGame.live.searched(null, java.util.Map.of("single candidate", 1));
            return out.addChosen(0).addSteps(step).build();
        }
        if (shadowGame.live.search().networkAlone()) {
            // gate 1 (2026-11-27): the policy head answers where the search would run, nothing else changes
            magicdosa.agent.model.Evaluator net = magicdosa.agent.model.LeafNetwork.get();
            if (net == null) {
                throw new IllegalStateException("network alone without a model (-Dmagicdosa.search.leafModel)");
            }
            long t0 = magicdosa.agent.Timing.start(); // measurement only
            DecisionResponse resp = new magicdosa.agent.policy.NetworkPolicy(net, magicdosa.agent.model.LeafNetwork.fileName(),
                    magicdosa.agent.policy.NetworkPolicy.TEMPERATURE)
                .decide(real);
            magicdosa.agent.Timing.addHistogram("network.decision", t0);
            shadowGame.live.searched(null, java.util.Map.of("network alone " + real.getType().name().replace("DECISION_TYPE_", ""), 1));
            return resp;
        }
        List<Deck> decks = new ArrayList<>();
        for (RegisteredPlayer rp : shadowGame.game.getMatch().getPlayers()) {
            decks.add(rp.getDeck());
        }
        magicdosa.agent.search.ForgeSearchGame.Anchor anchor = null;
        if (magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType())
                && !magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real)) {
            List<magicdosa.protocol.v1.DecisionRecord> replay = new ArrayList<>();
            for (int i = anchorAt; i < shadowGame.rec.decisions.size(); i++) {
                replay.add(shadowGame.rec.decisions.get(i).record());
            }
            // the other seat's actions since the anchor (its passes, casts, activations and land plays, in order): the copy
            // replays them too, or a spell it cast in response is missing at the root (audit G8 (a))
            List<Event> others = new ArrayList<>();
            List<Event> own = new ArrayList<>(); // the root seat's casts and activations (their payments' sources)
            List<Event> choices = new ArrayList<>();
            java.util.Set<Long> triggerIds = new java.util.HashSet<>();
            java.util.Set<Long> moved = new java.util.HashSet<>();
            List<Long> fromHand = new ArrayList<>();
            List<Long> fromLibrary = new ArrayList<>();
            Map<Long, String> tokens = new java.util.HashMap<>(); // the tokens made since the anchor, by name
            for (Event e : shadowGame.rec.events.subMap(anchorSeq, false, real.getAppliedSeq(), true).values()) {
                if (e.hasObjectCreated() && (e.getObjectCreated().getKind() == magicdosa.protocol.v1.ObjectCreatedKind.OBJECT_CREATED_KIND_TOKEN
                        || e.getObjectCreated().getKind() == magicdosa.protocol.v1.ObjectCreatedKind.OBJECT_CREATED_KIND_COPY_TOKEN)) {
                    tokens.put(e.getObjectCreated().getId(), e.getObjectCreated().getCharacteristics().getName());
                }
                int seat = switch (e.getBodyCase()) {
                    // every priority it had, also those it was not asked at (nothing to do): the copy's hand is
                    // another, so which of them are asked differs
                    case PASS_PRIORITY -> (int) e.getPassPriority().getSeat();
                    case CAST_SPELL -> (int) e.getCastSpell().getSeat();
                    case ACTIVATE_ABILITY -> (int) e.getActivateAbility().getSeat();
                    // a mana ability outside a payment (mana floated in advance, City of Brass then its damage trigger)
                    case ACTIVATE_MANA_ABILITY -> (int) e.getActivateManaAbility().getSeat();
                    case PLAY_LAND -> (int) e.getPlayLand().getSeat();
                    default -> -1;
                };
                if (seat >= 0 && seat != shadowGame.viewer) {
                    others.add(e);
                } else if (seat == shadowGame.viewer && (e.hasCastSpell() || e.hasActivateAbility())) {
                    own.add(e);
                }
                // the other seat's public choices (known gap C1): the copy answers its requests before the root from them
                int chooser = switch (e.getBodyCase()) {
                    case RESOLUTION_CHOICE -> (int) e.getResolutionChoice().getSeat();
                    case TRIGGER_ORDER -> (int) e.getTriggerOrder().getSeat();
                    case TRIGGER_STACKED -> (int) e.getTriggerStacked().getSeat();
                    default -> shadowGame.viewer;
                };
                if (chooser != shadowGame.viewer) {
                    choices.add(e);
                    if (e.hasTriggerOrder()) {
                        triggerIds.addAll(e.getTriggerOrder().getAbilityIdsList());
                    } else if (e.hasTriggerStacked()) {
                        triggerIds.add(e.getTriggerStacked().getAbilityId());
                    }
                }
                if (e.hasZoneMove() && e.getZoneMove().getOwnerSeat() != shadowGame.viewer && moved.add(e.getZoneMove().getPrevId())) {
                    moved.add(e.getZoneMove().getId()); // its later moves are not its first
                    if (e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_HAND) {
                        fromHand.add(e.getZoneMove().getPrevId());
                    } else if (e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                            && e.getZoneMove().getTo() != magicdosa.protocol.v1.Zone.ZONE_HAND
                            && e.getZoneMove().getTo() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                            && !e.getZoneMove().getOracleId().isEmpty()) {
                        fromLibrary.add(e.getZoneMove().getPrevId()); // fetched, milled or exiled: seen now
                    }
                }
            }
            Map<Long, magicdosa.protocol.v1.AbilityTriggered> triggered = new java.util.HashMap<>();
            for (Event e : shadowGame.rec.events.headMap(real.getAppliedSeq(), true).descendingMap().values()) {
                if (triggered.size() == triggerIds.size()) {
                    break;
                }
                if (e.hasAbilityTriggered() && triggerIds.contains(e.getAbilityTriggered().getAbilityId())) {
                    triggered.put(e.getAbilityTriggered().getAbilityId(), e.getAbilityTriggered());
                }
            }
            anchor = new magicdosa.agent.search.ForgeSearchGame.Anchor(anchorGame, replay, anchorTops(), others, own,
                new magicdosa.agent.search.ForgeSearchGame.OtherRecord(choices, triggered, fromHand, fromLibrary, tokens), anchorAfterShuffles(),
                anchorOwnSeen());
        }
        magicdosa.agent.search.ForgeSearchGame g = new magicdosa.agent.search.ForgeSearchGame(shadowGame.game, shadowGame.session, real, shadowGame.keys,
            decks, shadowGame.gamesWon, shadowGame.rec.header.getMatchId(), shadowGame.rec.header.getGameNumber(), anchor).withSettings(shadowGame.live.search())
            .withNetworkLeaf(magicdosa.agent.model.LeafNetwork.get(), keptNetCache());
        long t0 = magicdosa.agent.Timing.start(); // measurement only
        long debugStart = System.nanoTime(); // measurement only (the debug line)
        long debugCpu = java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime(); // measurement only
        long debugProcCpu = ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime(); // measurement only
        magicdosa.agent.search.IsMcts mcts = new magicdosa.agent.search.IsMcts(shadowGame.live.search());
        magicdosa.agent.search.TreeReuse.Inherited inherited = null;
        magicdosa.agent.search.TreeReuse.Found found = null;
        if (reuseOn()) {
            found = reuseFound(g);
            if (found != null && magicdosa.agent.search.TreeReuse.MODE == magicdosa.agent.search.TreeReuse.Mode.ON) {
                inherited = magicdosa.agent.search.TreeReuse.inherit(reusePrev, found, g);
            }
        }
        magicdosa.agent.search.SubtreeCarry.Decision carry = carryOn() ? carryDecision(g, real) : null;
        if (carry != null && carry.carries()) {
            g.inheritNodeSignatures(carryPrev.signatures()); // the carried nodes were made by earlier searches
        }
        double multiplier = carry == null || carry.carries() ? 1.0 : magicdosa.agent.search.SubtreeCarry.FIRST_MULTIPLIER;
        // budget randomization (self-play only, off by default): a confirmed kill on the table always gets the full budget
        boolean forceFull = magicdosa.agent.search.BudgetRandomization.SETTING != null && attackKillPossible(real);
        magicdosa.agent.search.SearchResult r = mcts.search(g, real.getSeed() ^ ShadowGame.SEED_SALT, inherited, forceFull,
            carry == null ? null : carry.carried(), multiplier);
        if (carry != null) {
            r.withCarry(carry.outcome(), multiplier);
            if (carry.carries()) {
                shadowGame.live.searched(null, Map.of(r.iterations == 0 ? "carry: no fresh simulation" : "carry: topped up", 1));
            }
        }
        justSearchedSeq = real.getAppliedSeq();
        justSearchedFailed = !r.searched();
        if (r.randomization != null) {
            shadowGame.live.searched(null, Map.of(forceFull ? "budget: full (kill)" : r.reducedBudget() ? "budget: reduced"
                : "budget: full", 1));
        }
        justSearched = mcts;
        justSearchedGame = g;
        lastNetCache = g.netCache();
        lastNetCacheTurn = shadowGame.game.getPhaseHandler().getTurn();
        long debugMs = (System.nanoTime() - debugStart) / 1_000_000;
        long debugCpuMs = (java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - debugCpu) / 1_000_000;
        long debugProcCpuMs = (((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime() - debugProcCpu) / 1_000_000;
        magicdosa.agent.Timing.addHistogram("search.decision", t0);
        magicdosa.agent.search.SearchDepth.sampleHeap(); // measurement only
        shadowGame.live.searched(r, g.counts);
        if (r.searched()) {
            shadowGame.live.searched(null, Map.of("root tie: " + r.rootTie().name().toLowerCase(java.util.Locale.ROOT), 1));
        }
        if (Boolean.getBoolean("magicdosa.search.debug")) {
            StringBuilder d = new StringBuilder("search debug: decision " + real.getDecisionId() + " " + real.getType() + " turn "
                + real.getObservation().getGame().getTurn() + " " + real.getObservation().getGame().getStep() + " " + r);
            List<String> answer = new ArrayList<>();
            for (magicdosa.agent.search.SearchResult.Step st : r.steps) {
                answer.add(String.valueOf(g.rootCandidate(st.actions().get(st.chosen()))));
            }
            if (found != null) {
                d.append(" reuse=found(visits ").append(found.visits()).append(", depth ").append(found.depth())
                    .append(", matches ").append(found.matches())
                    .append(inherited == null ? "" : ", edges " + inherited.edgesTaken()).append(")");
            }
            d.append(" answer=").append(answer).append(" ms=").append(debugMs).append(" cpu=").append(debugCpuMs).append(" pcpu=").append(debugProcCpuMs);
            for (int i = 0; i < real.getCandidatesCount(); i++) {
                d.append(" | [").append(i).append("] ").append(com.google.protobuf.TextFormat.shortDebugString(real.getCandidates(i)));
            }
            System.out.println(d);
        }
        if (!r.searched()) {
            // the reason goes with the count (withoutShadowBy) and in full to the log: before, every such decision was
            // "search failed" with nothing to tell the causes apart (gen1 search cells, 2026-12-12: 12 of them)
            String kind = r.failureKind();
            System.err.println("agent-core: search failed game=" + shadowGame.rec.header.getGameId() + " seat=" + shadowGame.viewer
                + " decision " + real.getDecisionId() + " " + real.getType() + " turn " + real.getObservation().getGame().getTurn()
                + " " + real.getObservation().getGame().getStep() + ": " + kind + "; " + r);
            shadowGame.sample(shadowGame.result.samples, "decision " + real.getDecisionId() + ": " + r);
            return skipped(shadowGame.live.withoutShadow(real, "search failed: " + kind),
                magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED);
        }
        rootEstimate(r, g, real);
        // one protocol step per pick of the root decision (a multi-select's steps; one for a single pick), each with
        // the visit ratios of its node
        List<Integer> chosen = new ArrayList<>();
        boolean done = false;
        for (magicdosa.agent.search.SearchResult.Step s : r.steps) {
            magicdosa.protocol.v1.DecisionStep.Builder b = magicdosa.protocol.v1.DecisionStep.newBuilder()
                .setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL).setMethod(r.method());
            for (String a : s.actions()) {
                int idx = g.rootCandidate(a);
                b.addCandidates(idx < 0 ? magicdosa.protocol.v1.StepCandidate.newBuilder().setDone(true)
                    : magicdosa.protocol.v1.StepCandidate.newBuilder().setIndex(idx));
            }
            if (s.actions().size() == 1) {
                // a step of the decision with one action and no "done": forced, nothing was chosen here
                b.setChosen(0).setMethod(SINGLE_CANDIDATE);
            } else {
                b.setChosen(s.chosen()).addAllVisitRatio(s.visitRatios())
                    .addAllCandidateStats(r.stepCandidateStats(s));
            }
            out.addSteps(b);
            int idx = g.rootCandidate(s.actions().get(s.chosen()));
            if (idx < 0) {
                done = true;
                break;
            }
            chosen.add(idx);
        }
        if (!done && chosen.size() < real.getConstraints().getMax()) {
            // the tree went no deeper: the rest of the selection is finished here (first fitting candidates until it
            // may stop), recorded as steps without visit ratios
            List<Integer> remaining = new ArrayList<>();
            for (int i = 0; i < real.getCandidatesCount(); i++) {
                if (!chosen.contains(i)) {
                    remaining.add(i);
                }
            }
            while (!magicdosa.agent.search.ForgeSearchGame.mayStop(real, chosen) && chosen.size() < real.getConstraints().getMax()) {
                List<Integer> fit = magicdosa.agent.search.ForgeSearchGame.fits(real, remaining, chosen);
                if (fit.isEmpty()) {
                    break;
                }
                magicdosa.protocol.v1.DecisionStep.Builder b = magicdosa.protocol.v1.DecisionStep.newBuilder()
                    .setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL)
                    .setMethod(fit.size() == 1 ? SINGLE_CANDIDATE : r.method()); // one fitting candidate, may not stop
                for (int i : fit) {
                    b.addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setIndex(i));
                }
                out.addSteps(b.setChosen(0));
                chosen.add(fit.get(0));
                remaining.remove(fit.get(0));
            }
        }
        DecisionResponse follow = ShadowGame.FOLLOW;
        if (follow != null && follow.getDecisionId() == real.getDecisionId()) {
            ShadowGame.FOLLOW_OWN = out.addAllChosen(chosen).build(); // the search's own answer, for the kill checker
            return follow; // measurement only (SearchReplay): the search ran, the shadow plays the recorded answer
        }
        return out.addAllChosen(chosen).build();
    }
}
