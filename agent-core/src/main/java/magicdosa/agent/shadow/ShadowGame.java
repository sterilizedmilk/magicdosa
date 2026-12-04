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
 * One shadow game following a recorded real game from one seat's stream (design: 그림자·탐색; phase 2 verification
 * ①: the hidden cards are the real ones, from the log's privileged records).
 *
 * The shadow is rebuilt from the first turn-start snapshot and then runs Forge's own loop
 * ({@link PhaseHandler#mainLoopStep()}) on a thread named "Game-shadow-…" (2026-11-10 decision). The seat's controller
 * is the same decision layer the real game uses ({@link AgentPlayerController}); its requests are the sync points: the
 * shadow's request is fingerprinted against the real one and answered with the real response. The other seat is
 * replayed from its recorded actions and choices ({@link ReplayAiController}). The shadow's own events and turn-start
 * snapshots are compared with the real ones too (events as a diagnostic; snapshots count as turn-start decision
 * points). Offline every answer is already in the record, so nothing parks; live, the sources would wait.
 */
public final class ShadowGame {
    /** Unwinds the shadow thread (an Error, so that Forge's catch (Exception) blocks do not swallow it). */
    static final class Unwind extends Error {
        /**
         * END: stop; RESTORE: recovery ① (turn-start memento, the turn again); REBUILD: rebuild from a real snapshot;
         * NEXT_TURN: recovery ③ when the shadow cannot go on in this turn: the rest of the turn is decided without
         * search, and tracking resumes from the real snapshot of the next turn.
         */
        enum Kind { END, RESTORE, REBUILD, NEXT_TURN }

        final String why;
        final Kind kind;
        /** NEXT_TURN: the real turn the shadow gave up in. */
        final int turn;

        Unwind(String why, Kind kind) {
            this(why, kind, -1);
        }

        Unwind(String why, Kind kind, int turn) {
            super(why, null, false, false);
            this.why = why;
            this.kind = kind;
            this.turn = turn;
        }
    }

    /** What the run measured. */
    public static final class Result implements java.io.Serializable {
        public final String game;
        /** Decisions as first asked (the gate) and after recovery; decided without search after recovery failed. */
        public int decisions, decisionsMatched, decisionsMatchedAfterRecovery, searchSkipped;
        /**
         * Derived-input parity (measurement only, {@code -Dmagicdosa.shadow.derivedParity=true}, 2026-12-03): at each
         * decision whose fingerprint matched and whose logged answer carries derived inputs (an imitation log, read on
         * the real game), each part read again on the shadow: field -> {same, different}; samples of differences.
         * Decisions whose answer carries none are counted apart.
         */
        public final java.util.Map<String, long[]> derivedParity = new java.util.TreeMap<>();
        public final List<String> derivedParitySamples = new ArrayList<>();
        public int derivedParityAbsent;
        /** Decisions where a mana pool took the real (public) order (verification of public state; counted). */
        public int poolOrders;
        /**
         * Event-log replay (Q19): the other seat's recorded actions and public choices since the last (re)build and how
         * many of them the replay used; whether the shadow ended as the log did (winner, reason, turns); and whether the
         * game was reproduced end to end (every decision at the first try, no recovery, every recorded action of the
         * other seat used, no replay problem, the same end).
         */
        public int opponentRecorded, opponentReplayed;
        public String endReal = "", endShadow = "";
        public boolean sameEnd, reproduced;
        /** Verification ②: belief samples drawn, samples that found no fitting 60, identity swaps and their failures. */
        public int samples2, sampleFailures, identitySwaps, identitySwapFailures, sixtyChanges;
        /** Recoveries: ① memento and the turn again, ② rebuild from the turn-start snapshot, ③ search skip. */
        public int recoveries1, recoveries2, recoveries3;
        public int mementos, libraryCorrections, hostRepairs;
        public long mementoNanos, restoreNanos;
        public final Map<Fingerprint.Level, Integer> mismatchesByLevel = new TreeMap<>();
        /**
         * Turn-boundary headers (shard schema 12, 2026-12-04 F4): per game turn, the viewer's value-only request at the
         * start of that turn ({@link magicdosa.agent.search.BoundaryHeader#turnStart}), the serialized DecisionRequest,
         * as last built (a recovery that replays the turn builds it again). Off: {@code -Dmagicdosa.shadow.boundaryRows=false}.
         */
        public final TreeMap<Integer, byte[]> boundaryHeaders = new TreeMap<>();
        public int criticalMismatches, minorOnlyMismatches;
        public int snapshots, snapshotsMatched;
        public int events, eventsMatched;
        public int rebuilds;
        public final List<String> gaps = new ArrayList<>();
        /**
         * Measurement (planning item 17): why a recovery did not hold, by kind of difference (paths without IDs and
         * values), and the search-skipped decisions by the cause of their skip.
         */
        public final Map<String, Integer> recovery1Failed = new TreeMap<>(), recovery2Failed = new TreeMap<>(),
            skippedBy = new TreeMap<>();
        public final List<String> replayMismatches = new ArrayList<>();
        /** The first differences seen (a few per game), with the decision they came from. */
        public final List<String> samples = new ArrayList<>();
        public final List<String> eventSamples = new ArrayList<>();
        public String end = "";
        public String error;
        /**
         * The error in full (live mode logs it once per stop): where the shadow was (thread, record decision, turn) and
         * the exception with its causes and stack traces, bounded in size.
         */
        public String errorDetail;
        public long millis;

        Result(String game) {
            this.game = game;
        }

        /** A copy that a shadow thread still running cannot change. */
        synchronized Result copy() {
            Result r = new Result(game);
            r.decisions = decisions;
            r.decisionsMatched = decisionsMatched;
            r.decisionsMatchedAfterRecovery = decisionsMatchedAfterRecovery;
            r.searchSkipped = searchSkipped;
            r.recoveries1 = recoveries1;
            r.recoveries2 = recoveries2;
            r.recoveries3 = recoveries3;
            r.mementos = mementos;
            r.mementoNanos = mementoNanos;
            r.restoreNanos = restoreNanos;
            r.mismatchesByLevel.putAll(mismatchesByLevel);
            r.recovery1Failed.putAll(recovery1Failed);
            r.recovery2Failed.putAll(recovery2Failed);
            r.skippedBy.putAll(skippedBy);
            r.criticalMismatches = criticalMismatches;
            r.minorOnlyMismatches = minorOnlyMismatches;
            r.snapshots = snapshots;
            r.snapshotsMatched = snapshotsMatched;
            r.events = events;
            r.eventsMatched = eventsMatched;
            r.rebuilds = rebuilds;
            r.hostRepairs = hostRepairs;
            r.poolOrders = poolOrders;
            r.opponentRecorded = opponentRecorded;
            r.opponentReplayed = opponentReplayed;
            r.endReal = endReal;
            r.endShadow = endShadow;
            r.sameEnd = sameEnd;
            r.reproduced = reproduced;
            r.samples2 = samples2;
            r.sampleFailures = sampleFailures;
            r.identitySwaps = identitySwaps;
            r.identitySwapFailures = identitySwapFailures;
            r.sixtyChanges = sixtyChanges;
            r.libraryCorrections = libraryCorrections;
            r.gaps.addAll(new ArrayList<>(gaps));
            r.replayMismatches.addAll(new ArrayList<>(replayMismatches));
            r.samples.addAll(new ArrayList<>(samples));
            r.eventSamples.addAll(new ArrayList<>(eventSamples));
            r.end = end;
            r.error = error;
            r.errorDetail = errorDetail;
            return r;
        }
    }

    /**
     * Live mode (the shadow Forge AI policy): the record grows while the real game runs. The shadow runs only while
     * the real game waits for the answer to its newest request, so it never runs past the real stream; the newest
     * request is answered by the shadow game's Forge AI (an intended delegation) while the shadow tracks, otherwise
     * without the shadow (counted with the reason).
     */
    public interface Live {
        /** The newest real request, not answered yet; null once the game is over. */
        DecisionRequest pending();

        /** Whether the real game is over (its end is in the record). */
        boolean over();

        /**
         * Answers the pending request (it joins the record with its answer) and waits until the next request or the
         * game over is in the record.
         */
        void answer(DecisionResponse response, String how);

        /** An answer without the shadow (the network alone; here the random policy), counted with its reason. */
        DecisionResponse withoutShadow(DecisionRequest request, String why);

        /**
         * Forge AI's answer matched no real candidate: no answer goes to the real game (an unintended fallback there,
         * counted by decision type); the record keeps an unknown answer. Waits like {@link #answer}.
         */
        void unmapped(DecisionRequest request, String engineDecision, String why);

        /** The search settings when the policy searches (phase 3), else null (the shadow's Forge AI answers). */
        default magicdosa.agent.search.SearchConfig search() {
            return null;
        }

        /** A search answered the pending request: counted by outcome. */
        default void searched(magicdosa.agent.search.SearchResult result, java.util.Map<String, Integer> counts) {
        }

        /** The viewer's turn-boundary header of turn {@code turn} (shard schema 12); a later one replaces it. */
        default void boundary(int turn, DecisionRequest header) {
        }
    }

    /**
     * Phase 3: IS-MCTS on copies of the shadow game at the real request (a priority decision of the viewer), answered
     * in the real request's candidate order with the visit ratios and the search run. One candidate is not searched; a
     * search whose simulations all failed answers by the network alone (the random policy), recorded as such.
     */
    /** {@link Result#derivedParity}: on with {@code -Dmagicdosa.shadow.derivedParity=true}. */
    static final boolean DERIVED_PARITY = Boolean.getBoolean("magicdosa.shadow.derivedParity");

    /** The derived-input parts agent-core records on an answer (DecisionResponse fields), compared one by one. */
    private static final List<String> DERIVED_FIELDS = List.of("combat_summary", "available_mana",
        "opponent_available_mana", "derived_inputs", "candidate_outlooks");

    /**
     * Measurement only: the derived inputs the logged answer carries (read on the real game by the runner) against the
     * same reads on this shadow at the same decision; each message part compared field by field one level down
     * ({@code derived_inputs.my_library}, ...), candidate outlooks as a whole list. Leaves the shadow as it was
     * ({@code CombatFeatures.attach} reads only).
     */
    private void derivedParity(DecisionRequest real, DecisionResponse recorded) {
        DecisionResponse empty = DecisionResponse.getDefaultInstance();
        if (magicdosa.agent.search.CombatFeatures.record(real, empty) != empty) {
            return; // the request itself carries them (agent-core's own log): nothing read on another game
        }
        boolean carries = recorded.hasCombatSummary() || recorded.hasAvailableMana() || recorded.hasOpponentAvailableMana()
            || recorded.hasDerivedInputs() || recorded.getCandidateOutlooksCount() > 0;
        if (!carries) {
            result.derivedParityAbsent++;
            return;
        }
        DecisionResponse mine = magicdosa.agent.search.CombatFeatures.record(
            magicdosa.agent.search.CombatFeatures.attach(real, game, session), empty);
        var desc = DecisionResponse.getDescriptor();
        for (String name : DERIVED_FIELDS) {
            var f = desc.findFieldByName(name);
            if (f.isRepeated()) {
                derivedCount(name, recorded.getField(f), mine.getField(f), real);
                continue;
            }
            com.google.protobuf.Message a = (com.google.protobuf.Message) recorded.getField(f);
            com.google.protobuf.Message b = (com.google.protobuf.Message) mine.getField(f);
            derivedCount(name + ".(set)", recorded.hasField(f), mine.hasField(f), real);
            for (var sf : f.getMessageType().getFields()) {
                derivedCount(name + "." + sf.getName(), a.getField(sf), b.getField(sf), real);
            }
        }
    }

    private void derivedCount(String key, Object real, Object shadow, DecisionRequest at) {
        boolean same = java.util.Objects.equals(real, shadow);
        result.derivedParity.computeIfAbsent(key, k -> new long[2])[same ? 0 : 1]++;
        if (!same && result.derivedParitySamples.size() < 40) {
            result.derivedParitySamples.add("decision " + at.getDecisionId() + " " + at.getType() + " turn "
                + at.getObservation().getGame().getTurn() + " " + key + ": real " + brief(real) + " | shadow " + brief(shadow));
        }
    }

    private static String brief(Object o) {
        String t = o instanceof com.google.protobuf.MessageOrBuilder m ? com.google.protobuf.TextFormat.shortDebugString(m)
            : String.valueOf(o);
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    /**
     * Confirmed-kill checker (measurement only, never changes the answer): at the viewer's attack declaration, whether
     * attacking with everything was a confirmed kill and whether the answer kept it; at its block declaration, whether
     * the answer took lethal damage that some blocks would have prevented. Counted in the live stats ("kill: ...").
     */
    private DecisionResponse judgeCombat(DecisionRequest real, DecisionResponse resp) {
        resp = magicdosa.agent.search.CombatFeatures.record(real, resp); // protocol 21, on every answer path
        if (live == null || (real.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
                && real.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_BLOCKERS)) {
            return resp;
        }
        // protocol 17: the verdict, from the deciding seat's view, recorded on the answer
        magicdosa.protocol.v1.KillCheckOutcome verdict = magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_UNSPECIFIED;
        boolean approximate = false;
        Map<String, Integer> out = new java.util.TreeMap<>();
        try {
            int actingSeat = real.hasActingSeat() ? real.getActingSeat() : real.getSeat();
            Player me = game.getRegisteredPlayers().get(actingSeat);
            if (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS) {
                Player opp = me.getWeakestOpponent();
                List<forge.game.card.Card> possible = new ArrayList<>();
                List<forge.game.card.Card> chosen = new ArrayList<>();
                for (int i = 0; i < real.getCandidatesCount(); i++) {
                    var c = real.getCandidates(i);
                    if (!c.hasAttack() || !c.getAttack().getDefender().hasPlayerSeat()) {
                        continue; // planeswalkers and battles: not a kill
                    }
                    forge.game.card.Card a = session.cardOf(c.getAttack().getAttackerId());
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
                forge.game.combat.Combat combat = game.getPhaseHandler().getCombat();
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
                        forge.game.card.Card a = session.cardOf(c.getBlock().getAttackerId());
                        forge.game.card.Card b = session.cardOf(c.getBlock().getBlockerId());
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
            live.searched(null, out);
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
            Player me = game.getRegisteredPlayers().get(actingSeat);
            Player opp = me.getWeakestOpponent();
            List<forge.game.card.Card> possible = new ArrayList<>();
            for (int i = 0; i < real.getCandidatesCount(); i++) {
                var c = real.getCandidates(i);
                if (!c.hasAttack() || !c.getAttack().getDefender().hasPlayerSeat()) {
                    continue;
                }
                forge.game.card.Card a = session.cardOf(c.getAttack().getAttackerId());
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
            copy = magicdosa.agent.search.KillCheckCopy.damageOnCopy(game, attackers, defender, o.bestBlocks());
        } catch (RuntimeException e) {
            copy = null;
        }
        String verdict = copy == null ? "copy failed" : copy == o.minDamage() ? "agree" : "differ";
        out.merge("kill verify: " + verdict + " (" + kind + ")", 1, Integer::sum);
        System.out.println("KILLVERIFY " + where + " " + kind + " " + verdict + " checker=" + o.minDamage() + " copy=" + copy
            + " life=" + defender.getLife() + " attackers=" + attackers.size() + " blocks=" + o.bestBlocks().size()
            + (o.approximate() ? " factors=" + o.factors() : "") + " turn=" + game.getPhaseHandler().getTurn());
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
    private boolean anchorValid() {
        return anchorGame != null && anchorRecoveries == result.recoveries1 + result.recoveries2
            && anchorGame.getPhaseHandler().getTurn() == game.getPhaseHandler().getTurn()
            && anchorGame.getPhaseHandler().getPhase() == game.getPhaseHandler().getPhase();
    }

    /**
     * Copy fidelity (2026-12-02): per seat, the cards on top of its library at the anchor as the record shows them to the
     * viewer since ({@link #departures}: taken or looked at from the top, in that order), as the shadow's Forge card
     * numbers now; -1 for a card whose ID is hidden (put on the bottom by a scry) or that has no card now.
     */
    /** {@link #anchorTops} leaves the looks still open at the root out (default; off for the regression test only). */
    public static volatile boolean OPEN_LOOKS_OUT = true;

    private java.util.Map<Integer, List<Integer>> anchorTops() {
        // the looks still open at the root (the run of looked-at library cards at the end of the record, and the root's
        // own request) are left out: whether they are a dig's top cards or a search's (whose shuffle comes after the
        // choice) is not known yet; those cards are seen now, where they are now (trig2-1-g1: a fetch land's search
        // listed its lands as top cards, and a land known at the bottom moved to the top in every copy)
        long untilSeq = OPEN_LOOKS_OUT ? anchorSeq : Long.MAX_VALUE;
        for (Event e : OPEN_LOOKS_OUT ? rec.events.tailMap(anchorSeq, false).values() : List.<Event>of()) {
            boolean look = e.getBodyCase() == Event.BodyCase.CARD_REVEALED
                && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY;
            if (!look) {
                untilSeq = e.getSeq();
            }
        }
        java.util.Map<Integer, List<Integer>> out = new java.util.HashMap<>();
        for (int s = 0; s < game.getRegisteredPlayers().size(); s++) {
            List<Integer> top = new ArrayList<>();
            Set<Long> listed = new java.util.HashSet<>();
            for (long id : departures(s, anchorSeq, untilSeq)) {
                if (id != UNKNOWN && !listed.add(id)) {
                    continue; // looked at again (a dig shows its cards at each of its choices): one place
                }
                Card c = id == UNKNOWN ? null : session.cardOfFormer(id);
                top.add(c == null ? -1 : c.getId());
            }
            out.put(s, top);
        }
        return out;
    }

    /** Tree reuse ({@link magicdosa.agent.search.TreeReuse}): the seat's previous search, and where it stood. */
    private magicdosa.agent.search.TreeReuse.Previous reusePrev;
    private int reusePrevTurn = -1;
    private int reusePrevRecoveries = -1;
    /** The search {@link #searchedOnce} just ran (its tree and game), for {@link #reusePrev}. */
    private magicdosa.agent.search.IsMcts justSearched;
    private magicdosa.agent.search.ForgeSearchGame justSearchedGame;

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
        r.withRootEstimate(net.evaluate(real, candidates, List.of()).value());
        magicdosa.agent.Timing.addHistogram("search.rootEstimate", t);
    }

    /** Tree reuse is on or measured, and the search is UCB1 (Gumbel's sequential halving starts fresh at every root). */
    private boolean reuseOn() {
        return magicdosa.agent.search.TreeReuse.MODE != magicdosa.agent.search.TreeReuse.Mode.OFF && live.search() != null
            && live.search().gumbel() == null;
    }

    private DecisionResponse searched(DecisionRequest real) {
        justSearched = null;
        DecisionResponse resp;
        try {
            if (real.getDecisionId() == SEARCH_ERROR_TEST_AT && SEARCH_ERROR_TEST_FIRED.compareAndSet(false, true)) {
                throw new StackOverflowError("test search error at decision " + SEARCH_ERROR_TEST_AT); // tests only
            }
            resp = searchedOnce(real);
        } catch (Unwind | ThreadDeath u) {
            throw u; // the shadow's own unwinds, the hang safeguard ending this thread
        } catch (Throwable e) {
            // an Error or exception of the search itself (OutOfMemoryError, StackOverflowError, the code around IsMcts:
            // audit-adapter S1 item 3): the search runs on copies, the shadow game is as it was. This decision is a
            // failed search (the network alone), logged in full and counted; before, the shadow ended in an error
            reusePrev = null;
            String detail = describe(e);
            System.err.println("agent-core: search error game=" + rec.header.getGameId() + " seat=" + viewer + " decision "
                + real.getDecisionId() + " " + real.getType() + " turn " + real.getObservation().getGame().getTurn()
                + " thread=" + Thread.currentThread().getName() + "\n" + detail);
            sample(result.samples, "decision " + real.getDecisionId() + ": search error " + e);
            live.searched(null, java.util.Map.of("search error: " + e.getClass().getSimpleName(), 1));
            DecisionResponse.Builder b = live.withoutShadow(real, "search failed").toBuilder();
            for (int i = 0; i < b.getStepsCount(); i++) {
                b.setSteps(i, b.getSteps(i).toBuilder().setMethod(b.getSteps(i).getMethod().toBuilder()
                    .setSkipped(magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED)));
            }
            return b.build();
        }
        if (reuseOn() && justSearched != null) {
            // the action the seat played (with -Dfollow the recorded one): the next search looks below it
            String played = resp.getChosenCount() == 1 ? justSearchedGame.rootName(resp.getChosen(0)) : null;
            reusePrev = played == null || justSearched.lastTree() == null ? null
                : new magicdosa.agent.search.TreeReuse.Previous(justSearched.lastTree(), justSearchedGame, real.getSeat(), played);
            reusePrevTurn = game.getPhaseHandler().getTurn();
            reusePrevRecoveries = result.recoveries1 + result.recoveries2;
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
        } else if (reusePrevTurn != game.getPhaseHandler().getTurn()) {
            why = "another turn";
        } else if (reusePrevRecoveries != result.recoveries1 + result.recoveries2) {
            why = "recovery since";
        } else {
            f = magicdosa.agent.search.TreeReuse.find(reusePrev, g.rootCanonKey());
            why = f == null ? "not in the previous tree" : "found";
            if (f == null) {
                magicdosa.agent.search.TreeReuse.explainMiss(reusePrev, g.rootRequest());
            }
        }
        live.searched(null, Map.of("tree reuse: " + why, 1));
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
    private boolean stackBlocks(DecisionRequest real) {
        boolean fromAnchor = Boolean.parseBoolean(System.getProperty("magicdosa.search.innerRootsFromAnchor", "true"))
            && magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType())
            && !magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real);
        return !fromAnchor && !GameCopier.stackCopyable(game);
    }

    /** P4′: why this search root cannot be searched (the policy head answers it then), or null (searched, or not a root). */
    private magicdosa.protocol.v1.SearchSkipReason unsearchable(DecisionRequest real) {
        if (!policyWhereUnsearchable() || live.search() == null || live.search().networkAlone()) {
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
        if (!withoutAnchor && !anchorValid()) {
            return magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_NO_ANCHOR;
        }
        return null;
    }

    /** P4′: the policy head's answer to an unsearchable root, its steps marked search skipped for {@code why}. */
    private DecisionResponse policyWhereUnsearchable(DecisionRequest real, magicdosa.protocol.v1.SearchSkipReason why) {
        if (magicdosa.agent.search.ForgeSearchGame.forced(real)) {
            live.searched(null, java.util.Map.of("single candidate", 1));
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
        DecisionResponse.Builder b = resp.toBuilder();
        for (int i = 0; i < b.getStepsCount(); i++) {
            b.setSteps(i, b.getSteps(i).toBuilder().setMethod(b.getSteps(i).getMethod().toBuilder().setSkipped(why)));
        }
        DecisionResponse follow = FOLLOW;
        if (follow != null && follow.getDecisionId() == real.getDecisionId()) {
            // measurement only (SearchReplay -Dfollow): the policy head answered, the shadow plays the recorded answer
            live.searched(null, java.util.Map.of("policy head: " + (b.getChosenList().equals(follow.getChosenList())
                ? "same as the log" : "differs from the log"), 1));
            return follow;
        }
        return b.build();
    }

    private DecisionResponse searchedOnce(DecisionRequest real) {
        if (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
            // the anchor for searches of the decisions inside the action this priority decision may start
            long ta = magicdosa.agent.Timing.start(); // measurement only
            anchorGame = magicdosa.agent.search.ForgeSearchGame.anchorCopy(game);
            anchorAt = rec.decisions.size(); // this decision joins the record there once answered
            anchorRecoveries = result.recoveries1 + result.recoveries2;
            anchorSeq = real.getAppliedSeq();
            magicdosa.agent.Timing.add("search.anchorCopy", ta);
        }
        magicdosa.protocol.v1.DecisionStep.Builder step = magicdosa.protocol.v1.DecisionStep.newBuilder()
            .setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL);
        for (int i = 0; i < real.getCandidatesCount(); i++) {
            step.addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setIndex(i));
        }
        DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(real.getGameId())
            .setDecisionId(real.getDecisionId());
        DecisionResponse followOnly = FOLLOW;
        java.util.Set<Long> only = SEARCH_ONLY;
        if (followOnly != null && only != null && followOnly.getDecisionId() == real.getDecisionId()
                && !only.contains(real.getDecisionId())) {
            return followOnly; // measurement only (SearchReplay): not a selected root, the recorded answer without search
        }
        if (magicdosa.agent.search.ForgeSearchGame.forced(real)) {
            // one candidate that must be chosen (2026-11-28 user directive: any decision type, no budget spent)
            step.setChosen(0).setMethod(SINGLE_CANDIDATE);
            live.searched(null, java.util.Map.of("single candidate", 1));
            return out.addChosen(0).addSteps(step).build();
        }
        if (live.search().networkAlone()) {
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
            live.searched(null, java.util.Map.of("network alone " + real.getType().name().replace("DECISION_TYPE_", ""), 1));
            return resp;
        }
        List<Deck> decks = new ArrayList<>();
        for (RegisteredPlayer rp : game.getMatch().getPlayers()) {
            decks.add(rp.getDeck());
        }
        magicdosa.agent.search.ForgeSearchGame.Anchor anchor = null;
        if (magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType())
                && !magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real)) {
            List<magicdosa.protocol.v1.DecisionRecord> replay = new ArrayList<>();
            for (int i = anchorAt; i < rec.decisions.size(); i++) {
                replay.add(rec.decisions.get(i).record());
            }
            // the other seat's actions since the anchor (its passes, casts, activations and land plays, in order): the copy
            // replays them too, or a spell it cast in response is missing at the root (audit G8 (a))
            List<Event> others = new ArrayList<>();
            for (Event e : rec.events.subMap(anchorSeq, false, real.getAppliedSeq(), true).values()) {
                int seat = switch (e.getBodyCase()) {
                    case PASS_PRIORITY -> e.getEngineHandled() ? -1 : (int) e.getPassPriority().getSeat();
                    case CAST_SPELL -> (int) e.getCastSpell().getSeat();
                    case ACTIVATE_ABILITY -> (int) e.getActivateAbility().getSeat();
                    case PLAY_LAND -> (int) e.getPlayLand().getSeat();
                    default -> -1;
                };
                if (seat >= 0 && seat != viewer) {
                    others.add(e);
                }
            }
            anchor = new magicdosa.agent.search.ForgeSearchGame.Anchor(anchorGame, replay, anchorTops(), others);
        }
        magicdosa.agent.search.ForgeSearchGame g = new magicdosa.agent.search.ForgeSearchGame(game, session, real, keys,
            decks, gamesWon, rec.header.getMatchId(), rec.header.getGameNumber(), anchor).withSettings(live.search())
            .withNetworkLeaf(magicdosa.agent.model.LeafNetwork.get());
        long t0 = magicdosa.agent.Timing.start(); // measurement only
        long debugStart = System.nanoTime(); // measurement only (the debug line)
        long debugCpu = java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime(); // measurement only
        long debugProcCpu = ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime(); // measurement only
        magicdosa.agent.search.IsMcts mcts = new magicdosa.agent.search.IsMcts(live.search());
        magicdosa.agent.search.TreeReuse.Inherited inherited = null;
        magicdosa.agent.search.TreeReuse.Found found = null;
        if (reuseOn()) {
            found = reuseFound(g);
            if (found != null && magicdosa.agent.search.TreeReuse.MODE == magicdosa.agent.search.TreeReuse.Mode.ON) {
                inherited = magicdosa.agent.search.TreeReuse.inherit(reusePrev, found, g);
            }
        }
        // budget randomization (self-play only, off by default): a confirmed kill on the table always gets the full budget
        boolean forceFull = magicdosa.agent.search.BudgetRandomization.SETTING != null && attackKillPossible(real);
        magicdosa.agent.search.SearchResult r = mcts.search(g, real.getSeed() ^ SEED_SALT, inherited, forceFull);
        if (r.randomization != null) {
            live.searched(null, Map.of(forceFull ? "budget: full (kill)" : r.reducedBudget() ? "budget: reduced"
                : "budget: full", 1));
        }
        justSearched = mcts;
        justSearchedGame = g;
        long debugMs = (System.nanoTime() - debugStart) / 1_000_000;
        long debugCpuMs = (java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - debugCpu) / 1_000_000;
        long debugProcCpuMs = (((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime() - debugProcCpu) / 1_000_000;
        magicdosa.agent.Timing.addHistogram("search.decision", t0);
        magicdosa.agent.search.SearchDepth.sampleHeap(); // measurement only
        live.searched(r, g.counts);
        if (r.searched()) {
            live.searched(null, Map.of("root tie: " + r.rootTie().name().toLowerCase(java.util.Locale.ROOT), 1));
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
            sample(result.samples, "decision " + real.getDecisionId() + ": " + r);
            DecisionResponse alone = live.withoutShadow(real, "search failed");
            DecisionResponse.Builder b = alone.toBuilder();
            for (int i = 0; i < b.getStepsCount(); i++) {
                b.setSteps(i, b.getSteps(i).toBuilder().setMethod(b.getSteps(i).getMethod().toBuilder()
                    .setSkipped(magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SEARCH_FAILED)));
            }
            return b.build();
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
                    .addAllCandidateStats(magicdosa.agent.search.SearchResult.candidateStats(s));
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
        DecisionResponse follow = FOLLOW;
        if (follow != null && follow.getDecisionId() == real.getDecisionId()) {
            FOLLOW_OWN = out.addAllChosen(chosen).build(); // the search's own answer, for the kill checker
            return follow; // measurement only (SearchReplay): the search ran, the shadow plays the recorded answer
        }
        return out.addAllChosen(chosen).build();
    }

    /**
     * Measurement only ({@code SearchReplay} with {@code -Dfollow=true}): the recorded answer to the request being
     * replayed. The shadow searches it as usual, then plays this answer, so every search setting is measured on the
     * same roots (the recorded game's).
     */
    static volatile DecisionResponse FOLLOW;

    /** Measurement only (with {@link #FOLLOW}): the search's own answer to the followed request, judged in its place. */
    static volatile DecisionResponse FOLLOW_OWN;

    /**
     * Measurement only (with {@link #FOLLOW}): the decision IDs to search; any other followed request gets the recorded
     * answer without a search. Null: search all.
     */
    static volatile java.util.Set<Long> SEARCH_ONLY;

    /** Measurement only: XORed into each search's seed, to measure how much an answer depends on the seed (0: none). */
    static final long SEED_SALT = Long.getLong("magicdosa.search.seedSalt", 0);

    /** Tests only: the live decision at which the shadow thread hangs once per JVM (0: never). */
    static long HANG_TEST_AT = Long.getLong("magicdosa.shadowHangTestAt", 0);

    /**
     * With {@code -Dmagicdosa.shadowHangTestOnce=<file>} the test hang fires in one agent-core only (the first that
     * creates the file), so the agent-core a harness starts after it plays the match again without hanging.
     */
    private static boolean hangTestFirstTime() {
        String once = System.getProperty("magicdosa.shadowHangTestOnce");
        if (once == null) {
            return true;
        }
        try {
            java.nio.file.Files.createFile(java.nio.file.Path.of(once));
            return true;
        } catch (java.io.IOException e) {
            return false; // already fired in an earlier agent-core
        }
    }
    static final java.util.concurrent.atomic.AtomicBoolean HANG_TEST_FIRED = new java.util.concurrent.atomic.AtomicBoolean();
    /** Tests only: the decision whose search throws a StackOverflowError once per JVM (0: never). */
    static long SEARCH_ERROR_TEST_AT = 0;
    static final java.util.concurrent.atomic.AtomicBoolean SEARCH_ERROR_TEST_FIRED = new java.util.concurrent.atomic.AtomicBoolean();
    /** Tests only: the live decision at which the shadow thread throws once per JVM (0: never). */
    static long ERROR_TEST_AT = 0;
    static final java.util.concurrent.atomic.AtomicBoolean ERROR_TEST_FIRED = new java.util.concurrent.atomic.AtomicBoolean();

    /** The record marks an answer the shadow does not know (an unintended fallback of the real game) with this ID. */
    static final long UNKNOWN_ANSWER = 0;

    private final Live live;
    private final GameRecord rec;
    private final CardKeys keys;
    private final boolean forcedRegeneration;
    private final boolean beliefSamples;
    /** IDs whose identity the real game has shown the viewer (identity swaps never take these cards). */
    private final Set<Long> shownIds = new java.util.HashSet<>();
    private final Result result;
    private final int viewer;
    private final int opponent;

    // cursors into the record
    private int decisionIdx;
    private final List<Event> opponentRecord = new ArrayList<>();
    private int opponentIdx;
    private final Map<Integer, Integer> shuffles = new java.util.HashMap<>();
    /** Key offset in {@link #shuffles}: SHUFFLE_USED_KEY + seat holds the index of the last real shuffle used (②). */
    private static final int SHUFFLE_USED_KEY = 1000;
    private final Map<Integer, List<Long>> realShuffles = new java.util.HashMap<>();
    private final Set<Integer> opponentUsed = new java.util.HashSet<>();

    private Game game;
    private ForgeGameSession session;
    /** Games each seat has won in the match, as the rebuilt session has them (for search copies). */
    private int[] gamesWon = new int[2];
    private final List<StateCopy> controllers = new ArrayList<>();

    /** Everything a recovery ① needs to go back to the start of the turn. */
    private record TurnPoint(int turn, GameMemento memento, Runnable gaps, Runnable session, List<StateCopy> controllers, int decisionIdx,
                             int opponentIdx, Set<Integer> opponentUsed, Map<Integer, Integer> shuffles, long lastShadowSeq,
                             int shadowEvents, Set<Long> shownIds) {}

    private GameMemento.Recorder recorder = new GameMemento.Recorder();
    private TurnPoint candidate;
    private TurnPoint turnStart;
    /** Recovery stage of the current turn: 0 tracking, 1 after ①, 2 after ②, 3 search skipped for the rest of it. */
    private int stage;
    /** Real decision ID -> matched, at the first attempt and as last seen (after recoveries). */
    private final Map<Long, Boolean> firstTry = new TreeMap<>(), lastTry = new TreeMap<>();
    private String stageCause = "";
    /** The turn the recovery stage belongs to: replaying that turn after a restore keeps the stage. */
    private int stageTurn = -1;
    private int lastComparedTurn = -1;

    public ShadowGame(GameRecord rec, CardKeys keys, boolean forcedRegeneration) {
        this(rec, keys, forcedRegeneration, false);
    }

    /**
     * {@code beliefSamples}: verification ② (design: 개요 2단계): the hidden cards are a belief sample instead of the
     * real ones (BeliefSampler at every (re)build); identities are swapped when the real game shows them; nothing hidden
     * is taken from the privileged records.
     */
    public ShadowGame(GameRecord rec, CardKeys keys, boolean forcedRegeneration, boolean beliefSamples) {
        this(rec, keys, forcedRegeneration, beliefSamples, null);
    }

    /** Live mode (verification ② on belief samples, the record filled as the real game runs). */
    public ShadowGame(GameRecord rec, CardKeys keys, Live live) {
        this(rec, keys, false, true, live);
    }

    private ShadowGame(GameRecord rec, CardKeys keys, boolean forcedRegeneration, boolean beliefSamples, Live live) {
        this.live = live;
        this.rec = rec;
        this.keys = keys;
        this.forcedRegeneration = forcedRegeneration;
        this.beliefSamples = beliefSamples;
        this.viewer = rec.viewer;
        this.opponent = 1 - rec.viewer;
        this.result = new Result(rec.header.getGameId() + "/seat" + rec.viewer);
    }

    private static int threads;
    /** Wall-clock limit for one shadow run: a harness safeguard against a hang, never part of a decision. */
    private static final long TIMEOUT_MS = Long.getLong("magicdosa.shadowTimeoutMs", 120_000);
    private volatile boolean stop;
    /** Recovery test (-Dmagicdosa.shadowFaultAt=N): corrupt the shadow at its N-th decision of each game. */
    private static final int FAULT_AT = Integer.getInteger("magicdosa.shadowFaultAt", 0);
    private long lastShadowSeq;
    private final List<Event> shadowEvents = new ArrayList<>();

    /** Runs the shadow to the end of the record on its own game thread. */
    public Result run() {
        tally();
        Result r = run0();
        dump();
        if (r == result) {
            tally();
        } else {
            r.decisions = firstTry.size();
            r.decisionsMatched = (int) firstTry.values().stream().filter(x -> x).count();
            r.decisionsMatchedAfterRecovery = (int) lastTry.values().stream().filter(x -> x).count();
        }
        return r;
    }

    /** Live mode: runs the shadow on the calling thread (a Game-shadow-* thread) until the real game ends. */
    public Result runLive() {
        long start = System.nanoTime(); // measurement only
        body();
        result.millis = (System.nanoTime() - start) / 1_000_000;
        tally();
        dump();
        return result;
    }

    /** Live mode: the shadow unwinds at its next question about the record (the stream was abandoned). */
    /** Live mode, a shadow started again after an error: tracking resumes after the real turn {@code turn}. */
    public void resumeAfter(int turn) {
        resumeAfterTurn = turn;
    }

    private int resumeAfterTurn = -1;

    public void stop() {
        stop = true;
    }

    /** An unwind that ends the shadow (live mode: stopped from outside). */
    static Error stopped(String why) {
        return new Unwind(why, Unwind.Kind.END);
    }

    private Result run0() {
        long start = System.nanoTime(); // measurement only
        Thread t = new Thread(this::body, "Game-shadow-" + (++threads));
        t.setDaemon(true);
        t.start();
        try {
            t.join(TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            // a shadow that does not reach the end of its record is a failure; where it hangs is the diagnosis
            StringBuilder where = new StringBuilder("timeout after " + TIMEOUT_MS + " ms at");
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(12, st.length); i++) {
                where.append("\n    at ").append(st[i]);
            }
            stop = true; // the shadow unwinds at its next question about the record
            try {
                t.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Result frozen = result.copy();
            frozen.error = where.toString();
            frozen.millis = (System.nanoTime() - start) / 1_000_000;
            return frozen;
        }
        result.millis = (System.nanoTime() - start) / 1_000_000;
        return result;
    }

    private void body() {
        try {
            ForgeRandom.install();
            ForgeRandom.seed(rec.header.getGameSeed());
            // the game-start snapshot: the last one of turn 0 (earlier ones were taken at the play/draw or
            // sideboarding requests, before the game itself started)
            int si = -1;
            for (int i = 0; i < rec.snapshots.size(); i++) {
                if (rec.snapshots.get(i).snapshot().getObservation().getGame().getTurn() == 0) {
                    si = i;
                }
            }
            if (si < 0 && !rec.snapshots.isEmpty() && live != null) {
                // a live record that starts in a turn under way (a scenario built from a snapshot): the first one, by
                // the rebuild path
                si = 0;
            }
            if (si < 0) {
                result.end = "no turn-start snapshot";
                return;
            }
            startSnapshot = rec.snapshots.get(si);
            rebuild(startSnapshot);
            // decisions before the game start (sideboarding, play or draw) are not replayed, also when the last
            // turn-0 snapshot of this seat came before them (the other seat chose play or draw)
            while (decisionIdx < rec.decisions.size()) {
                var t = rec.decisions.get(decisionIdx).record().getRequest().getType();
                if (t != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_SIDEBOARD
                        && t != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PLAY_OR_DRAW) {
                    break;
                }
                decisionIdx++;
            }
            startDecisionIdx = decisionIdx;
            long firstSeq = rec.snapshots.get(si).snapshot().getSeq();
            // an unwind is handled at the top of the loop, so that one thrown while recovering (a rebuild whose belief
            // sample does not fit: recovery 3 to the next turn start) is handled in turn
            // a shadow started again after an error (live): tracking resumes from the real snapshot after the turn of
            // the error, as recovery 3 does
            Unwind carried = resumeAfterTurn >= 0
                ? new Unwind("started again after a shadow error", Unwind.Kind.NEXT_TURN, resumeAfterTurn) : null;
            while (true) {
                try {
                    if (carried != null) {
                        Unwind u = carried;
                        carried = null;
                        if (recover(u, firstSeq)) {
                            return;
                        }
                        continue;
                    }
                    if (pregame) {
                        pregame = false;
                        pregame();
                    }
                    loop();
                    if (live != null && !live.over()) {
                        // live: the shadow game ended but the real one goes on (it diverged): recovery 3 from the
                        // next real turn start
                        result.recoveries3++;
                        carried = new Unwind("the shadow game ended before the real game", Unwind.Kind.NEXT_TURN,
                            game.getPhaseHandler().getTurn());
                        continue;
                    }
                    result.end = game.isGameOver() ? "game over" : "loop ended";
                    eventCounts(firstSeq);
                    replayVerdict();
                    return;
                } catch (Throwable t) {
                    Unwind u = unwind(t);
                    if (u == null) {
                        throw t;
                    }
                    carried = u;
                }
            }
        } catch (Throwable e) {
            Unwind u = unwind(e);
            if (u != null) {
                result.end = u.why;
                return;
            }
            result.error = e.toString();
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(8, st.length); i++) {
                result.error += "\n    at " + st[i];
            }
            result.errorDetail = where() + "\n" + describe(e);
        }
    }

    /** Where the shadow is: its thread, the record decision it is at, the shadow game's turn. */
    private String where() {
        StringBuilder b = new StringBuilder("thread=").append(Thread.currentThread().getName())
            .append(" seat=").append(viewer).append(" recordDecisionIdx=").append(decisionIdx).append('/').append(rec.decisions.size());
        try {
            if (decisionIdx < rec.decisions.size()) {
                DecisionRequest q = rec.decisions.get(decisionIdx).record().getRequest();
                b.append(" decisionId=").append(q.getDecisionId()).append(' ').append(q.getType().name().replace("DECISION_TYPE_", ""));
            }
            if (game != null) {
                b.append(" shadowTurn=").append(game.getPhaseHandler().getTurn()).append(' ').append(game.getPhaseHandler().getPhase());
            }
        } catch (RuntimeException ignored) {
            // the location is a best effort: the error itself is what matters
        }
        return b.toString();
    }

    /** Bound of {@link #describe}, in characters. */
    static final int DESCRIBE_MAX_CHARS = 12_000;

    /** The exception with its causes (at most 5) and their stack traces (at most 40 frames each), bounded in size. */
    static String describe(Throwable e) {
        StringBuilder b = new StringBuilder();
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        int depth = 0;
        for (Throwable t = e; t != null && depth < 5 && seen.add(t); t = t.getCause(), depth++) {
            b.append(depth == 0 ? "" : "Caused by: ").append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(40, st.length); i++) {
                b.append("    at ").append(st[i]).append('\n');
            }
            if (st.length > 40) {
                b.append("    ... ").append(st.length - 40).append(" more\n");
            }
        }
        return b.length() > DESCRIBE_MAX_CHARS ? b.substring(0, DESCRIBE_MAX_CHARS) + "\n    ... truncated" : b.toString();
    }

    /** Handles an unwind of the shadow; true when the shadow ends. May throw another unwind (handled in turn). */
    private boolean recover(Unwind u, long firstSeq) {
        if (u.kind == Unwind.Kind.END) {
            result.end = u.why;
            eventCounts(firstSeq);
            return true;
        }
        if (u.kind == Unwind.Kind.RESTORE && turnStart != null) {
            restore(turnStart);
            return false;
        }
        if (u.kind == Unwind.Kind.NEXT_TURN) {
            String why = u.why.replaceAll("\\{.*", "").replaceAll("\\d+", "N");
            skipCause = "to the next turn start: " + (why.length() > 90 ? why.substring(0, 90) : why);
            GameRecord.Snapshot next = snapshotAfter(u.turn);
            while (next == null && live != null && live.pending() != null) {
                // live: the real game has not reached a later turn start yet; its requests until then are
                // decided without the shadow (search skipped)
                DecisionRequest p = live.pending();
                live.answer(live.withoutShadow(p, "search skipped: " + u.why), "without shadow");
                next = snapshotAfter(u.turn);
            }
            if (next == null) {
                // no later turn start: the rest of the game is decided without search
                skipDecisions(rec.decisions.size());
                result.end = u.why + " (no later turn start)";
                eventCounts(firstSeq);
                return true;
            }
            int from = decisionIdx;
            rebuild(next);
            int to = decisionIdx;
            decisionIdx = from;
            skipDecisions(to);
            return false;
        }
        // recovery 2, a turn start that does not match, or forced per-turn regeneration (measurement):
        // rebuild from the real snapshot of the turn
        int turn = u.kind == Unwind.Kind.RESTORE ? game.getPhaseHandler().getTurn() : lastComparedTurn;
        GameRecord.Snapshot snap = snapshotOfTurn(turn);
        if (snap == null) {
            result.end = "no snapshot for turn " + turn;
            return true;
        }
        int keep = stage;
        rebuild(snap);
        stage = keep;
        return false;
    }

    /** The unwind behind {@code t}, also when Forge wrapped it on the way out (AbilityFactory wraps Errors). */
    private static Unwind unwind(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof Unwind u) {
                return u;
            }
        }
        return null;
    }

    /** Debugging (-Dmagicdosa.shadowDump=<dir>): both streams of each game as text, side by side by sequence number. */
    private void dump() {
        String dir = System.getProperty("magicdosa.shadowDump");
        if (dir == null) {
            return;
        }
        try {
            java.nio.file.Files.createDirectories(java.nio.file.Path.of(dir));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        try (var out = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(
                java.nio.file.Path.of(dir, rec.header.getGameId() + "-seat" + viewer + ".txt")))) {
            Map<Long, Event> shadow = new TreeMap<>();
            shadowEvents.forEach(e -> shadow.put(e.getSeq(), e));
            for (long seq : rec.events.keySet()) {
                Event r = rec.events.get(seq);
                Event sh = shadow.get(seq);
                String a = com.google.protobuf.TextFormat.shortDebugString(r.toBuilder().clearGameId().build());
                String b = sh == null ? "-" : com.google.protobuf.TextFormat.shortDebugString(sh.toBuilder().clearGameId().build());
                out.println((a.equals(b) ? "  " : "! ") + a);
                if (!a.equals(b)) {
                    out.println("  >> " + b);
                }
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void tally() {
        result.libraryCorrections = libraryCorrections;
        result.decisions = firstTry.size();
        result.decisionsMatched = (int) firstTry.values().stream().filter(x -> x).count();
        result.decisionsMatchedAfterRecovery = (int) lastTry.values().stream().filter(x -> x).count();
    }

    private int startDecisionIdx;

    /**
     * Verification ②: which library card a draw takes is public (its entity ID), its identity is not. The cards the
     * real stream takes from the seat's library after {@code fromSeq}, up to the next shuffle, go on top in that order
     * (design: 내 드로우는 실제로 뽑은 카드를 라이브러리 맨 위에 놓고 적용; the identities stay the sampled ones until shown).
     */
    private void departuresOnTop(int seat, long fromSeq) {
        List<Long> leaving = departures(seat, fromSeq);
        placeOnTop(seat, leaving);
        shownOnTop(seat, fromSeq, leaving);
        if (seat != viewer) {
            noQualifyingDigs(seat, fromSeq);
        }
    }

    /**
     * Verification ②: the cards just put on top that the real stream names to the viewer further on (its own look at
     * them: a surveil, a dig) take those identities now, before the shadow's own look takes the top cards. Protocol 26:
     * a shuffle gives a library's cards new IDs, so the shadow no longer knows from before the shuffle which of them is
     * a card it saw go in; without this the look would show a sampled card under the real ID, and the identity swap
     * the reveal brings comes too late for the cards the effect already holds.
     */
    private void shownOnTop(int seat, long fromSeq, List<Long> top) {
        if (!beliefSamples || seat != viewer || top.isEmpty()) {
            return;
        }
        Set<Long> wanted = new java.util.HashSet<>(top);
        for (Event e : rec.events.tailMap(fromSeq, false).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && e.getLibraryShuffled().getSeat() == seat) {
                break;
            }
            if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED && wanted.remove(e.getCardRevealed().getId())
                    && !e.getCardRevealed().getOracleId().isEmpty() && inLibraryOf(seat, e.getCardRevealed().getId())) {
                identity(e.getCardRevealed().getId(), e.getCardRevealed().getOracleId(), false);
            }
            if (wanted.isEmpty()) {
                break;
            }
        }
    }

    /**
     * Verification ②: a dig of the other seat that offered it no choice (Monumental Henge looking at five with no
     * historic card among them: no choice follows the looks in the record) had no qualifying card among the cards it
     * looked at. Sampled identities that would qualify are traded for hidden cards of the same owner that do not, so
     * that the shadow's dig offers no choice either. Done before the dig resolves (at a decision or turn start), never
     * inside it.
     */
    private void noQualifyingDigs(int seat, long fromSeq) {
        List<Event> after = new ArrayList<>(rec.events.tailMap(fromSeq, false).values());
        for (int i = 0; i < after.size(); i++) {
            Event e = after.get(i);
            if (e.getBodyCase() != Event.BodyCase.ACTIVATE_ABILITY || e.getActivateAbility().getSeat() != seat) {
                continue;
            }
            var act = e.getActivateAbility();
            Card host = session.cardOf(act.getSourceId());
            if (host == null) {
                continue;
            }
            forge.game.spellability.SpellAbility dig = null;
            for (forge.game.spellability.SpellAbility sa : host.getSpellAbilities()) {
                if (sa.getApi() == forge.game.ability.ApiType.Dig && sa.hasParam("ChangeValid")
                        && act.getAbility().equals(keys.abilityKey(sa))) {
                    dig = sa;
                }
            }
            if (dig == null) {
                continue;
            }
            // its looks (the run of looked-at reveals of that library after it), and whether a choice of it follows
            List<Long> looked = new ArrayList<>();
            boolean chose = false;
            boolean looking = false;
            boolean over = false; // the record goes on past the looks (live, it may not have yet)
            for (int k = i + 1; k < after.size(); k++) {
                Event f = after.get(k);
                if (f.getBodyCase() == Event.BodyCase.CARD_REVEALED
                        && f.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                        && inLibraryOf(seat, f.getCardRevealed().getId())) {
                    looking = true;
                    looked.add(f.getCardRevealed().getId());
                    continue;
                }
                if (f.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE
                        && f.getResolutionChoice().getResolvingId() == act.getAbilityId()) {
                    chose = true;
                    break;
                }
                if (looking) {
                    // the looks are over: a choice of this dig would come next
                    if (f.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                        over = true;
                        break;
                    }
                }
            }
            if (looked.isEmpty() || chose || !over) {
                continue;
            }
            Player owner = game.getRegisteredPlayers().get(seat);
            String[] valid = dig.getParam("ChangeValid").split(",");
            Set<Long> locked = new java.util.HashSet<>(shownIds);
            locked.addAll(looked);
            for (long id : looked) {
                Card c = session.cardOf(id);
                if (c == null || shownIds.contains(id) || !c.isValid(valid, owner, host, dig)) {
                    continue;
                }
                // a hidden card of the owner that does not qualify, by its oracle identity
                List<Card> hidden = new ArrayList<>();
                owner.getCardsIn(ZoneType.Library).forEach(hidden::add);
                owner.getCardsIn(ZoneType.Hand).forEach(hidden::add);
                Set<String> tried = new java.util.HashSet<>();
                for (Card other : hidden) {
                    String oracle = keys.oracleId(other);
                    if (locked.contains(session.idOf(other)) || other.isValid(valid, owner, host, dig) || !tried.add(oracle)) {
                        continue;
                    }
                    if (session.swapIdentity(id, oracle, locked) > 0) {
                        result.identitySwaps++;
                        break;
                    }
                }
            }
        }
    }

    /**
     * The library cards the real stream takes from the top of the seat's library after {@code fromSeq}, or looks at
     * there (a dig: look at the top N), in that order, up to the next shuffle; a run of looks followed by a shuffle is
     * a search (the whole library), not the top. Public: which object a draw takes is known, not what it is.
     */
    private List<Long> departures(int seat, long fromSeq) {
        return departures(seat, fromSeq, Long.MAX_VALUE);
    }

    /**
     * The viewer's card choices the shadow answered while a library search resolved (Forge ChangeZone from a library):
     * their cards are not the library's top. The record shows a search by the shuffle that follows it, but a root inside
     * the search's resolution (a fetched shock land's payUnlessCost, 2026-12-03) comes before that shuffle.
     */
    private final Set<Long> searchLooks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Off: a search is known only by the shuffle that follows it (before 12-03; tests). */
    public static volatile boolean SEARCH_LOOKS_OUT = true;
    /** The applied seq of each of {@link #searchLooks} (the viewer's stream). */
    private final java.util.concurrent.ConcurrentSkipListSet<Long> searchSeqs = new java.util.concurrent.ConcurrentSkipListSet<>();

    /**
     * Whether event {@code e} belongs to a library search the shadow saw resolve before its shuffle: a reveal run that
     * leads into a search's card choice, or a choice or move from the library at most 8 events after it and before that
     * library's shuffle.
     */
    private boolean nearSearch(int seat, Event e, boolean revealRunEnd) {
        if (!SEARCH_LOOKS_OUT || seat != viewer) {
            return false; // the searches noted are the viewer's, of its own library
        }
        if (revealRunEnd) {
            Long a = searchSeqs.ceiling(e.getSeq());
            return a != null && rec.events.subMap(e.getSeq(), false, a, true).values().stream()
                .allMatch(x -> x.getBodyCase() == Event.BodyCase.CARD_REVEALED);
        }
        Long a = searchSeqs.lower(e.getSeq());
        if (a == null) {
            return false;
        }
        java.util.Collection<Event> between = rec.events.subMap(a, false, e.getSeq(), false).values();
        // the search ends with the library's shuffle: a draw after it is a top card again
        return between.size() <= 8 && between.stream().noneMatch(x -> x.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED
            && x.getLibraryShuffled().getSeat() == seat);
    }

    /**
     * Whether a card choice's candidates are cards of the viewer's own library: a search of another library (Surgical
     * Extraction's of the opponent's) is shuffled away from the viewer's, so its window would stay open on the viewer's
     * own draws (12-03 review of 65aa2d3).
     */
    private boolean inOwnLibrary(DecisionRequest real) {
        Set<Long> own = new java.util.HashSet<>();
        for (var g : real.getObservation().getObjectsList()) {
            if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOwnerSeat() == viewer) {
                own.add(g.getId());
            }
        }
        boolean any = false;
        for (var c : real.getCandidatesList()) {
            long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
            if (id == 0) {
                continue; // "done"
            }
            if (!own.contains(id)) {
                return false;
            }
            any = true;
        }
        return any;
    }

    /** Whether the stack is resolving a search of a library (a ChangeZone from a library, not of named cards). */
    static boolean searchingLibrary(Game g) {
        for (forge.game.spellability.SpellAbility s = g.getStack().getResolvingAbility(); s != null; s = s.getSubAbility()) {
            forge.game.spellability.SpellAbility x = s instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : s;
            if ((x.getApi() == forge.game.ability.ApiType.ChangeZone || x.getApi() == forge.game.ability.ApiType.ChangeZoneAll)
                    && x.hasParam("Origin") && x.getParam("Origin").contains("Library") && !x.hasParam("Defined")) {
                return true;
            }
            if (x != s) {
                break; // a wrapped trigger: its own chain was looked at
            }
        }
        return false;
    }

    /** {@link #departures(int, long)} from the record up to event {@code untilSeq} (decisions applied by then). */
    private List<Long> departures(int seat, long fromSeq, long untilSeq) {
        List<Long> leaving = new ArrayList<>();
        int keptLeft = 0;
        int bottomed = 0;
        List<Event> after = new ArrayList<>(rec.events.subMap(fromSeq, false, untilSeq, true).values());
        // cards the viewer looks at in its own library without a reveal event (a dig: "look at the top N") are the
        // library cards among a real request's candidates, at the point of that request
        TreeMap<Long, List<Long>> looked = new TreeMap<>();
        if (seat == viewer) {
            for (GameRecord.Decision d : rec.decisions) {
                var r = d.record().getRequest();
                if (r.getAppliedSeq() < fromSeq || r.getAppliedSeq() > untilSeq
                        || r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                    continue;
                }
                Set<Long> inLibrary = new java.util.HashSet<>();
                for (var g : r.getObservation().getObjectsList()) {
                    if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOwnerSeat() == seat) {
                        inLibrary.add(g.getId());
                    }
                }
                List<Long> ids = new ArrayList<>();
                for (var c : r.getCandidatesList()) {
                    long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
                    if (inLibrary.contains(id)) {
                        ids.add(id);
                    }
                }
                // a search: a shuffle of that library follows at once, or (before the shuffle: a root inside the
                // search's resolution, a shock land's payUnlessCost) the shadow saw a library search resolve there
                boolean search = SEARCH_LOOKS_OUT && searchLooks.contains(r.getDecisionId());
                int n = 0;
                for (Event f : rec.events.tailMap(r.getAppliedSeq(), false).values()) {
                    if (++n > 12) {
                        break;
                    }
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!ids.isEmpty() && !search) {
                    looked.merge(r.getAppliedSeq(), ids, (x, y) -> { x.addAll(y); return x; });
                }
            }
        }
        for (int i = 0; i < after.size(); i++) {
            Event e = after.get(i);
            while (!looked.isEmpty() && looked.firstKey() < e.getSeq()) {
                for (long id : looked.pollFirstEntry().getValue()) {
                    if (!leaving.contains(id)) {
                        leaving.add(id);
                    }
                }
            }
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && e.getLibraryShuffled().getSeat() == seat) {
                break;
            }
            if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED
                    && e.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                    && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && inLibraryOf(seat, e.getCardRevealed().getId())) {
                // a seat looks at its top cards (Narset, Consult the Star Charts; the viewer sees which objects even
                // when it is the other seat): they are on top in that order, unless the run of looks is a search (a
                // shuffle of that library follows)
                int k = i;
                while (k < after.size() && after.get(k).getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                    k++;
                }
                boolean search = nearSearch(seat, after.get(k - 1), true); // before its shuffle (12-03)
                for (int f = k; f < Math.min(after.size(), k + 8) && !search; f++) {
                    if (after.get(f).getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && after.get(f).getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!search && !leaving.contains(e.getCardRevealed().getId())) {
                    leaving.add(e.getCardRevealed().getId());
                }
                continue;
            }
            if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                    && e.getZoneMove().getOwnerSeat() == seat) {
                // a card searched for (a shuffle of that library follows at once) does not come from the top
                boolean searched = nearSearch(seat, e, false); // before its shuffle (12-03)
                for (int k = i + 1; k < Math.min(after.size(), i + 6) && !searched; k++) {
                    Event f = after.get(k);
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        searched = true;
                        break;
                    }
                }
                if (!searched) {
                    leaving.add(e.getZoneMove().getPrevId());
                    if (keptLeft > 0 && --keptLeft == 0) {
                        for (int b = 0; b < bottomed; b++) {
                            leaving.add(UNKNOWN); // a card the arrangement put on the bottom: not one taken later
                        }
                        bottomed = 0;
                    }
                }
            } else if (e.getBodyCase() == Event.BodyCase.RESOLUTION_CHOICE && e.getResolutionChoice().getChosenCount() > 0) {
                // cards chosen from among the top cards (Expressive Iteration's card for the bottom): library cards of
                // this seat named by a public choice, unless the choice is a search (a shuffle follows)
                boolean search = nearSearch(seat, e, false); // before its shuffle (12-03)
                for (int k = i + 1; k < Math.min(after.size(), i + 8) && !search; k++) {
                    Event f = after.get(k);
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!search) {
                    Player owner = game.getRegisteredPlayers().get(seat);
                    for (var c : e.getResolutionChoice().getChosenList()) {
                        Card card = c.getEntityId() == 0 ? null : session.cardOf(c.getEntityId());
                        if (card != null && card.getOwner() == owner && card.isInZone(ZoneType.Library)
                                && !leaving.contains(c.getEntityId())) {
                            leaving.add(c.getEntityId());
                        }
                    }
                }
            } else if (e.getBodyCase() == Event.BodyCase.LIBRARY_ARRANGED && e.getLibraryArranged().getSeat() == seat
                    && e.getLibraryArranged().getToBottom() > 0 && e.getLibraryArranged().getCardsCount() == 0) {
                // (an arrangement that names its cards is the viewer's own: they were looked at, so already listed)
                // scry: the cards looked at were on top (their IDs are hidden): those kept come out first (they are the
                // next cards taken), those put on the bottom were above the cards after them
                keptLeft = e.getLibraryArranged().getToTop();
                bottomed = e.getLibraryArranged().getToBottom();
                if (keptLeft == 0) {
                    for (int b = 0; b < bottomed; b++) {
                        leaving.add(UNKNOWN);
                    }
                    bottomed = 0;
                }
            } else if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED
                    && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                int end = i;
                while (end + 1 < after.size() && after.get(end + 1).getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                    end++;
                }
                boolean search = false;
                for (int k = end + 1; k < Math.min(after.size(), end + 8); k++) {
                    Event f = after.get(k);
                    if (f.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED && f.getLibraryShuffled().getSeat() == seat) {
                        search = true;
                        break;
                    }
                }
                if (!search) {
                    for (int k = i; k <= end; k++) {
                        // this seat's library only: a look at the other seat's library is not this seat's top (audit
                        // M2, 2026-12-03: Mishra's Bauble's look at the opponent's top card sat on top of the root seat's
                        // anchor block too, so every card the root seat saw went one place lower and the copies dealt
                        // another card where its scry or Expressive Iteration looked: sgen1-6-g1 d52, sgen1-77-g3 d39/d40)
                        long id = after.get(k).getCardRevealed().getId();
                        Card c = session.cardOfFormer(id);
                        if (after.get(k).getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                                && c != null && game.getRegisteredPlayers().indexOf(c.getOwner()) == seat) {
                            leaving.add(id);
                        }
                    }
                }
                i = end;
            }
        }
        return leaving;
    }

    /** A slot in {@link #departures} for a card whose ID is hidden (put on the bottom by a scry). */
    private static final long UNKNOWN = -1;

    /**
     * Verification ②: library cards whose position the viewer knows (put on top or bottom where it saw them) take that
     * position as the real observation shows it, after the cards that leave later were put on top.
     */
    private boolean knownPositions(int seat, magicdosa.protocol.v1.Observation o) {
        Player owner = game.getRegisteredPlayers().get(seat);
        List<Card> lib = new ArrayList<>();
        owner.getCardsIn(ZoneType.Library).forEach(lib::add);
        int n = lib.size();
        Card[] slots = new Card[n];
        Set<Card> placed = new java.util.HashSet<>();
        for (var g : o.getObjectsList()) {
            if (g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY || g.getOwnerSeat() != seat || !g.hasLibraryPosition()) {
                continue;
            }
            Card c = session.cardOf(g.getId());
            if (c == null || !lib.contains(c) || placed.contains(c)) {
                continue;
            }
            var pos = g.getLibraryPosition();
            int at = pos.hasFromTop() ? pos.getFromTop() : pos.hasFromBottom() ? n - 1 - pos.getFromBottom() : -1;
            if (at >= 0 && at < n && slots[at] == null) {
                slots[at] = c;
                placed.add(c);
            }
        }
        // cards known only as part of a bottom group (a dig's rest put on the bottom in a random order) are in the bottom
        // slots, the newest group lowest; a card known from the bottom above them counts them (its place depends on it)
        TreeMap<Integer, List<Card>> groups = new TreeMap<>(java.util.Comparator.reverseOrder());
        for (var g : o.getObjectsList()) {
            if (g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY || g.getOwnerSeat() != seat
                    || !g.hasLibraryPosition() || !g.getLibraryPosition().hasBottomGroup()) {
                continue;
            }
            Card c = session.cardOf(g.getId());
            if (c != null && lib.contains(c) && !placed.contains(c)) {
                groups.computeIfAbsent(g.getLibraryPosition().getBottomGroup().getGroup(), k -> new ArrayList<>()).add(c);
            }
        }
        int free = n - 1;
        for (List<Card> members : groups.values()) {
            members.sort(java.util.Comparator.comparingInt(lib::indexOf)); // their order among themselves is not known
            for (int i = members.size() - 1; i >= 0; i--) {
                while (free >= 0 && slots[free] != null) {
                    free--;
                }
                if (free < 0) {
                    break;
                }
                slots[free] = members.get(i);
                placed.add(members.get(i));
            }
        }
        if (placed.isEmpty()) {
            return false;
        }
        List<Card> order = new ArrayList<>();
        java.util.Iterator<Card> rest = lib.stream().filter(c -> !placed.contains(c)).iterator();
        for (int i = 0; i < n; i++) {
            order.add(slots[i] != null ? slots[i] : rest.next());
        }
        if (!order.equals(lib)) {
            owner.getZone(ZoneType.Library).setCards(order);
            return true;
        }
        return false;
    }

    /** Whether {@code id} is a card in the seat's library in the shadow now. */
    private boolean inLibraryOf(int seat, long id) {
        Card c = session.cardOf(id);
        return c != null && c.isInZone(ZoneType.Library) && game.getRegisteredPlayers().indexOf(c.getOwner()) == seat;
    }

    private void placeOnTop(int seat, List<Long> leaving) {
        Player owner = game.getRegisteredPlayers().get(seat);
        List<Card> now = new ArrayList<>();
        owner.getCardsIn(ZoneType.Library).forEach(now::add);
        Set<Card> named = new java.util.HashSet<>();
        for (long id : leaving) {
            Card c = id == UNKNOWN ? null : session.cardOf(id);
            if (c != null) {
                named.add(c);
            }
        }
        List<Card> others = new ArrayList<>();
        for (Card c : now) {
            if (!named.contains(c)) {
                others.add(c);
            }
        }
        List<Card> top = new ArrayList<>();
        int nextOther = 0;
        for (long id : leaving) {
            Card c = id == UNKNOWN ? (nextOther < others.size() ? others.get(nextOther++) : null) : session.cardOf(id);
            if (c != null && now.contains(c) && !top.contains(c)) {
                top.add(c);
            }
        }
        if (top.isEmpty()) {
            return;
        }
        List<Card> order = new ArrayList<>(top);
        for (Card c : now) {
            if (!top.contains(c)) {
                order.add(c);
            }
        }
        owner.getZone(ZoneType.Library).setCards(order);
    }

    private static boolean publicZone(magicdosa.protocol.v1.Zone z) {
        return z == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD || z == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
            || z == magicdosa.protocol.v1.Zone.ZONE_EXILE || z == magicdosa.protocol.v1.Zone.ZONE_STACK
            || z == magicdosa.protocol.v1.Zone.ZONE_COMMAND;
    }

    private List<Long> libraryTop(int seat) {
        List<Long> out = new ArrayList<>();
        for (Card c : game.getRegisteredPlayers().get(seat).getCardsIn(ZoneType.Library)) {
            out.add(session.idOf(c));
            if (out.size() >= 8) {
                break;
            }
        }
        return out;
    }

    private static String candidateIds(DecisionRequest r) {
        List<String> out = new ArrayList<>();
        for (var c : r.getCandidatesList()) {
            out.add(c.hasTarget() ? "t" + c.getTarget().getEntityId() : String.valueOf(c.getCardId()));
        }
        return out.toString();
    }

    /**
     * A mana payment asked before its pool was put in the real order: its pool candidates were listed in the pool's
     * old order (a reask rebuilds the observation only). They take the pool's order now, as a request asked now lists
     * them; other candidates keep their places.
     */
    private static DecisionRequest poolCandidatesInPoolOrder(DecisionRequest r) {
        if (r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MANA_PAYMENT) {
            return r;
        }
        List<String> pool = new ArrayList<>();
        for (var ps : r.getObservation().getPlayersList()) {
            if (ps.getSeat() == r.getSeat()) {
                ps.getManaPoolList().forEach(m -> pool.add(m.getColor() + "/" + m.getSourceId()));
            }
        }
        List<Integer> slots = new ArrayList<>();
        List<magicdosa.protocol.v1.Candidate> fromPool = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (r.getCandidates(i).hasPoolMana()) {
                slots.add(i);
                fromPool.add(r.getCandidates(i));
            }
        }
        java.util.function.ToIntFunction<magicdosa.protocol.v1.Candidate> at = c -> {
            int k = pool.indexOf(c.getPoolMana().getColor() + "/" + c.getPoolMana().getSourceId());
            return k < 0 ? Integer.MAX_VALUE : k;
        };
        List<magicdosa.protocol.v1.Candidate> sorted = new ArrayList<>(fromPool);
        sorted.sort(java.util.Comparator.comparingInt(at));
        if (sorted.equals(fromPool)) {
            return r;
        }
        DecisionRequest.Builder b = r.toBuilder();
        for (int i = 0; i < slots.size(); i++) {
            b.setCandidates(slots.get(i), sorted.get(i));
        }
        return b.build();
    }

    private static DecisionRequest sortedCandidates(DecisionRequest r) {
        List<magicdosa.protocol.v1.Candidate> c = new ArrayList<>(r.getCandidatesList());
        c.sort(java.util.Comparator.comparing(com.google.protobuf.TextFormat::shortDebugString));
        return r.toBuilder().clearCandidates().addAllCandidates(c).build();
    }

    /**
     * Verification ②: the cards a recorded cost uses (a card exiled from hand for evoke, a discarded card) are the
     * cards their move shows right after.
     */
    private void costIdentities(long seq, List<Long> costIds) {
        for (long id : costIds) {
            for (Event m : rec.events.tailMap(seq, false).headMap(seq + 40).values()) {
                if (m.getBodyCase() == Event.BodyCase.ZONE_MOVE && m.getZoneMove().getPrevId() == id) {
                    identity(id, m.getZoneMove().getOracleId());
                    break;
                }
            }
        }
    }

    /** Verification ②: the object {@code id} is {@code oracle} (shown by the real game); swap if the sample says otherwise. */
    private boolean identity(long id, String oracle) {
        return identity(id, oracle, true);
    }

    private boolean identity(long id, String oracle, boolean sync) {
        return identity(id, oracle, sync, false);
    }

    private boolean identity(long id, String oracle, boolean sync, boolean sameZoneOnly) {
        if (oracle.isEmpty()) {
            return false;
        }
        // the opponent's 60 is itself a sample in games 2 and 3: a card it left out comes in from the sideboard
        Card owner = session.cardOf(id);
        boolean sampledSixty = startSnapshot.snapshot().getObservation().getMatch().getGameNumber() > 1
            && owner != null && game.getRegisteredPlayers().indexOf(owner.getOwner()) != viewer;
        // a card the resolving effect holds (a discard's chosen card) is no swap partner either: it would leave its
        // ID to the card it trades with, and the effect would then move the card it holds under the other's ID (seen
        // live: Geier Reach Sanitarium discarding the card a later cast needs)
        Set<Long> locked = shownIds;
        if (!heldByEffect.isEmpty() && game.getStack().isResolving()) {
            locked = new java.util.HashSet<>(shownIds);
            locked.addAll(heldByEffect);
        }
        int r = session.swapIdentity(id, oracle, locked, sync, sampledSixty, sameZoneOnly);
        if (r == 2) {
            result.sixtyChanges++;
        }
        shownIds.add(id);
        if (r > 0) {
            result.identitySwaps++;
        } else if (r < 0) {
            result.identitySwapFailures++;
            Card a = session.cardOf(id);
            StringBuilder where = new StringBuilder();
            if (a != null) {
                for (Card c : a.getOwner().getAllCards()) {
                    if (oracle.equals(keys.oracleId(c))) {
                        long cid = session.idOf(c);
                        where.append(" ").append(cid).append("@").append(c.getZone() == null ? "-" : c.getZone().getZoneType())
                            .append(shownIds.contains(cid) ? "(shown)" : "");
                    }
                }
            }
            sample(result.samples, "identity swap failed: " + id + " is " + oracle + " (the shadow's card there: "
                + (a == null ? "none" : a + " in " + a.getZone()) + "), cards of it:" + where);
        }
        return r > 0;
    }

    /**
     * Verification ②: the viewer looks through its library when it searches it, and the real request names the library
     * objects that qualify. Where the sample gave the qualifying identities to other library objects, those identities
     * move to the objects the real request names (which real object is which of them is not known: in candidate
     * order; the move that follows shows it). True when an identity was swapped.
     */
    private boolean searchIdentities(DecisionRequest real, DecisionRequest shadow) {
        List<Long> r = libraryCandidates(real), s = libraryCandidates(shadow);
        List<Long> missing = new ArrayList<>(r), extra = new ArrayList<>(s);
        missing.removeAll(s);
        extra.removeAll(r);
        if (missing.isEmpty() && !extra.isEmpty()) {
            return lookedAtIdentities(s, extra);
        }
        if (missing.isEmpty() || missing.size() != extra.size()) {
            return false;
        }
        boolean changed = false;
        for (int i = 0; i < missing.size(); i++) {
            Card c = session.cardOf(extra.get(i));
            String oracle = c == null ? null : keys.oracleId(c);
            if (oracle != null) {
                changed |= guessedIdentity(missing.get(i), oracle);
            }
        }
        return changed;
    }

    /**
     * Verification ②: the viewer looks at its top cards and the real request offers fewer of them than the shadow
     * (Narset, Consult the Star Charts: the ones that qualify). A shadow candidate the real game does not offer does
     * not qualify: it takes the identity of a looked-at card that does not qualify in the shadow either, swapped from
     * deeper in the library (the looked-at cards are kept out of the swap). True when an identity was swapped.
     */
    private boolean lookedAtIdentities(List<Long> shadowCandidates, List<Long> extra) {
        List<Card> lib = new ArrayList<>();
        game.getRegisteredPlayers().get(viewer).getCardsIn(ZoneType.Library).forEach(lib::add);
        int deepest = -1;
        for (int i = 0; i < lib.size(); i++) {
            if (shadowCandidates.contains(session.idOf(lib.get(i)))) {
                deepest = i;
            }
        }
        if (deepest < 0) {
            return false;
        }
        List<Long> window = new ArrayList<>();
        List<String> ineligible = new ArrayList<>();
        for (int i = 0; i <= deepest; i++) {
            long id = session.idOf(lib.get(i));
            window.add(id);
            String o = keys.oracleId(lib.get(i));
            if (!shadowCandidates.contains(id) && o != null && !ineligible.contains(o)) {
                ineligible.add(o);
            }
        }
        if (ineligible.isEmpty()) {
            return false;
        }
        List<Long> added = new ArrayList<>();
        for (long id : window) {
            if (shownIds.add(id)) {
                added.add(id);
            }
        }
        boolean changed = false;
        try {
            for (long e : extra) {
                shownIds.remove(e);
                for (String o : ineligible) {
                    if (guessedIdentity(e, o)) {
                        changed = true;
                        break;
                    }
                }
            }
        } finally {
            shownIds.removeAll(added);
        }
        return changed;
    }

    /**
     * Verification ②: a shadow candidate among the viewer's library cards that the real request does not offer still
     * qualifies after {@link #lookedAtIdentities} (no looked-at card was there to lend an identity): identities from
     * deeper in the library are tried one by one, the shadow's own request telling whether the card still qualifies.
     */
    private DecisionRequest notQualifying(DecisionRequest real, DecisionRequest request) {
        List<Long> r = libraryCandidates(real);
        List<Long> extra = new ArrayList<>(libraryCandidates(request));
        extra.removeAll(r);
        if (extra.isEmpty() || !r.containsAll(libraryCandidates(request).stream().filter(r::contains).toList())
                || !libraryCandidates(request).containsAll(r)) {
            return request;
        }
        List<Card> lib = new ArrayList<>();
        game.getRegisteredPlayers().get(viewer).getCardsIn(ZoneType.Library).forEach(lib::add);
        for (long e : extra) {
            Set<String> tried = new java.util.HashSet<>();
            Card ce = session.cardOf(e);
            if (ce != null) {
                tried.add(keys.oracleId(ce));
            }
            for (int li = 0; li < lib.size(); li++) {
                Card c = lib.get(li);
                long id = session.idOf(c);
                String o = keys.oracleId(c);
                if (li < 8 || id == e || r.contains(id) || o == null || !tried.add(o) || tried.size() > 12) {
                    continue;
                }
                // the cards looked at stay where they are: the top of the library (8 cards at least) is kept out of
                // the swap, so the identity comes from below it
                List<Long> keep = new ArrayList<>(r);
                for (int t = 0; t < Math.min(8, lib.size()); t++) {
                    keep.add(session.idOf(lib.get(t)));
                }
                List<Long> added = new ArrayList<>();
                for (long k : keep) {
                    if (k != e && shownIds.add(k)) {
                        added.add(k);
                    }
                }
                shownIds.remove(e);
                boolean swapped;
                try {
                    swapped = guessedIdentity(e, o);
                } finally {
                    shownIds.removeAll(added);
                }
                if (swapped) {
                    request = session.reask(request);
                    if (!libraryCandidates(request).contains(e)) {
                        break;
                    }
                }
            }
        }
        return request;
    }

    /** The candidates of a choice that are objects in the viewer's library (by the request's observation). */
    private List<Long> libraryCandidates(DecisionRequest q) {
        Set<Long> inLibrary = new java.util.HashSet<>();
        for (var g : q.getObservation().getObjectsList()) {
            if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOwnerSeat() == viewer) {
                inLibrary.add(g.getId());
            }
        }
        List<Long> out = new ArrayList<>();
        for (var c : q.getCandidatesList()) {
            long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
            if (inLibrary.contains(id)) {
                out.add(id);
            }
        }
        return out;
    }

    /**
     * A guessed identity (a search or a look that names which objects qualify, not which identity each has): taken
     * like a shown one, but not locked, so a later real reveal can still move it.
     */
    private boolean guessedIdentity(long id, String oracle) {
        boolean wasShown = shownIds.contains(id);
        boolean r = identity(id, oracle, false);
        if (!wasShown) {
            shownIds.remove(id);
        }
        return r;
    }

    /** Verification ②: every identity the viewer's observation shows is taken; true when a card was swapped. */
    private boolean reconcile(magicdosa.protocol.v1.Observation o) {
        for (var g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty() && !g.getToken()) {
                shownIds.add(g.getId());
            }
        }
        boolean changed = false;
        for (var g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty() && !g.getToken()) {
                changed |= identity(g.getId(), g.getOracleId());
            }
        }
        return changed;
    }

    /** Event-log replay (Q19): did the shadow reproduce the logged game, the other seat's decisions included? */
    private void replayVerdict() {
        int used = 0;
        for (int i = 0; i < opponentRecord.size(); i++) {
            if (i < opponentIdx || opponentUsed.contains(i)) {
                used++;
            }
        }
        result.opponentRecorded = opponentRecord.size();
        result.opponentReplayed = used;
        if (rec.gameOver != null && game.isGameOver()) {
            magicdosa.protocol.v1.GameOver mine = session.outcome().toBuilder().setGameId(rec.gameOver.getGameId()).build();
            result.endReal = com.google.protobuf.TextFormat.shortDebugString(rec.gameOver);
            result.endShadow = com.google.protobuf.TextFormat.shortDebugString(mine);
            result.sameEnd = mine.equals(rec.gameOver);
        }
        boolean allFirst = !firstTry.isEmpty() && firstTry.values().stream().allMatch(x -> x)
            && firstTry.size() == rec.decisions.size() - startDecisionIdx;
        result.reproduced = allFirst && result.recoveries1 + result.recoveries2 + result.recoveries3 == 0
            && used == opponentRecord.size() && result.replayMismatches.isEmpty() && result.sameEnd;
    }

    /** Recovery ③ past the shadow: the real decisions up to {@code to} (exclusive) are decided without search. */
    private void skipDecisions(int to) {
        while (decisionIdx < to) {
            long id = rec.decisions.get(decisionIdx++).record().getRequest().getDecisionId();
            firstTry.putIfAbsent(id, false);
            lastTry.put(id, false);
            skipped();
        }
    }

    /** The builder's gaps at the last rebuild, as kinds (measurement only). */
    private java.util.Set<String> lastRebuildGaps = java.util.Set.of();

    private String rebuildGaps() {
        return lastRebuildGaps.isEmpty() ? " (builder gaps: none)" : " (builder gaps: " + String.join("; ", lastRebuildGaps) + ")";
    }

    /** The cause the next search-skipped decisions are counted under (measurement only). */
    private String skipCause = "unknown";

    private void skipped() {
        result.searchSkipped++;
        result.skippedBy.merge(skipCause, 1, Integer::sum);
    }

    /** A difference as a kind: its level and path, without the decision, IDs, indices and values. */
    static String kind(String diff) {
        return diff.replaceAll("^decision \\d+ (\\S+) turn \\d+ (\\S+): ", "$1 $2 ")
            .replaceAll("^turn \\d+ start: ", "TURN-START ").replaceAll("#\\d+", "#").replaceAll("\\[\\d+\\]", "[]")
            .replaceAll(": real=.*", "").replaceAll(" \\(seq \\d+\\)", "");
    }

    /** The first real turn-start snapshot after {@code turn}, or null. */
    private GameRecord.Snapshot snapshotAfter(int turn) {
        for (GameRecord.Snapshot x : rec.snapshots) {
            if (x.snapshot().getObservation().getGame().getTurn() > turn) {
                return x;
            }
        }
        return null;
    }

    private GameRecord.Snapshot snapshotOfTurn(int turn) {
        if (turn == 0) {
            return startSnapshot;
        }
        for (GameRecord.Snapshot s : rec.snapshots) {
            if (s.snapshot().getObservation().getGame().getTurn() == turn) {
                return s;
            }
        }
        return null;
    }

    /** Set by a rebuild at the game start: the shadow plays the rest of the game's start (draws, mulligans). */
    private boolean pregame;
    /** The turn the shadow was last rebuilt for: its own start of that turn is compared, not rebuilt again. */
    private int rebuiltTurn = -1;
    private GameRecord.Snapshot startSnapshot;

    /**
     * The rest of Forge's game start after the game-start snapshot (GameAction.startGame from the
     * GameEventGameStarted on): actions before the opening hands, the opening hands, mulligans, opening-hand actions,
     * the first turn. Two steps are private in Forge and are called by reflection (read-only use, nothing replaced).
     */
    private void pregame() throws Exception {
        TurnStartSnapshot first = startSnapshot.snapshot();
        Player goesFirst = game.getPlayers().get(first.getObservation().getMatch().getStartingSeat());
        java.lang.reflect.Method pre = forge.game.GameAction.class.getDeclaredMethod("runPreOpeningHandActions", Player.class);
        pre.setAccessible(true);
        pre.invoke(game.getAction(), goesFirst);
        game.setAge(forge.game.GameStage.Mulligan);
        for (Player p : game.getPlayers()) {
            p.drawCards(p.getStartingHandSize());
        }
        new forge.game.mulligan.MulliganService(goesFirst).perform();
        if (game.isGameOver()) {
            return;
        }
        game.setAge(forge.game.GameStage.Play);
        java.lang.reflect.Method open = forge.game.GameAction.class.getDeclaredMethod("runOpeningHandActions", Player.class);
        open.setAccessible(true);
        goesFirst = (Player) open.invoke(game.getAction(), goesFirst);
        game.getAction().checkStateEffects(true);
        game.getTriggerHandler().runTrigger(forge.game.trigger.TriggerType.NewGame, forge.game.ability.AbilityKey.newMap(), true);
        game.setStartingPlayer(goesFirst);
        game.getPhaseHandler().setupFirstTurn(goesFirst, null);
    }

    private void loop() {
        PhaseHandler ph = game.getPhaseHandler();
        if (ph.getTurn() > 0 && !result.boundaryHeaders.containsKey(ph.getTurn()) && game.getStack().isEmpty()
                && (ph.getPhase() == PhaseType.UNTAP || ph.getPhase() == PhaseType.UPKEEP)) {
            boundary(); // a rebuild at the start of a turn: the loop did not cross into it
        }
        while (!game.isGameOver()) {
            // the turn-start checkpoint: a loop boundary in the cleanup step of the turn before (2026-11-10 decision)
            if (ph.getPhase() == PhaseType.CLEANUP && game.getStack().isEmpty()) {
                candidate = checkpoint();
            }
            int turn = ph.getTurn();
            ph.mainLoopStep();
            if (ph.getTurn() != turn) {
                boundary();
                if (candidate != null) {
                    turnStart = candidate;
                    candidate = null;
                }
            }
        }
    }

    /** Builds after every turn change; off for measurement ({@code -Dmagicdosa.shadow.boundaryRows=false}). */
    private static final boolean BOUNDARY_ROWS = Boolean.parseBoolean(
        System.getProperty("magicdosa.shadow.boundaryRows", "true"));

    /**
     * The viewer's turn-boundary header of the turn that just began (shard schema 12, 2026-12-04 F4): the loop step
     * after which the turn number changed is where the search values its horizon ({@code ForgeSearchGame}), and the
     * header is the same value-only request ({@link magicdosa.agent.search.BoundaryHeader#turnStart}). Read only:
     * the observation is rebuilt, nothing is decided or changed.
     */
    private void boundary() {
        if (!BOUNDARY_ROWS || game.isGameOver()) {
            return;
        }
        DecisionRequest h = magicdosa.agent.search.BoundaryHeader.turnStart(session, game, rec.header.getGameId(), viewer);
        result.boundaryHeaders.put(game.getPhaseHandler().getTurn(), h.toByteArray());
        if (live != null) {
            live.boundary(game.getPhaseHandler().getTurn(), h);
        }
    }

    private TurnPoint checkpoint() {
        long t0 = System.nanoTime(); // measurement only
        GameMemento m = recorder.capture(game);
        List<StateCopy> ctl = new ArrayList<>();
        for (Player p : game.getRegisteredPlayers()) {
            ctl.addAll(((magicdosa.adapter.forge.ObservedAiController) p.getController()).stateCopies());
        }
        TurnPoint tp = new TurnPoint(game.getPhaseHandler().getTurn(), m, MementoGaps.capture(game), session.checkpoint(), ctl,
            decisionIdx, opponentIdx,
            new java.util.HashSet<>(opponentUsed), new java.util.HashMap<>(shuffles), lastShadowSeq, shadowEvents.size(),
            new java.util.HashSet<>(shownIds));
        result.mementos++;
        result.mementoNanos += System.nanoTime() - t0;
        magicdosa.agent.Timing.add("shadow.mementoCapture", t0);
        return tp;
    }

    /**
     * After a GameMemento restore, a card's (lazily rebuilt) keyword abilities can point to a copy of the card made
     * during the turn that was undone (seen: Solitude's evoke spell hosted by its battlefield copy, so Forge refuses to
     * cast it from hand). Every ability, trigger and static ability of every card is given back its own card as host.
     * A GameMemento issue (upstream candidate, see the report); our code only works around it.
     */
    private int repairHosts() {
        int repaired = 0;
        List<Card> all = new ArrayList<>();
        game.getCardsInGame().forEach(all::add);
        for (Player p : game.getRegisteredPlayers()) {
            p.getCardsIn(ZoneType.Sideboard).forEach(all::add);
        }
        for (Card c : all) {
            for (var sa : c.getSpellAbilities()) {
                if (sa.getHostCard() != c && sa.getHostCard() != null && sa.getHostCard().getId() == c.getId()) {
                    sa.setHostCard(c);
                    repaired++;
                }
            }
            for (var t : c.getTriggers()) {
                if (t.getHostCard() != c && t.getHostCard() != null && t.getHostCard().getId() == c.getId()) {
                    t.setHostCard(c);
                    repaired++;
                }
            }
            for (var st : c.getStaticAbilities()) {
                if (st.getHostCard() != c && st.getHostCard() != null && st.getHostCard().getId() == c.getId()) {
                    st.setHostCard(c);
                    repaired++;
                }
            }
        }
        return repaired;
    }

    /** Recovery ①: back to the turn-start checkpoint, the record cursors with it. */
    private void restore(TurnPoint tp) {
        long t0 = System.nanoTime(); // measurement only
        tp.memento().restore();
        tp.gaps().run(); // what the memento leaves out (until maps, cards added this / last turn)
        result.hostRepairs += repairHosts();
        tp.session().run();
        tp.controllers().forEach(StateCopy::restore);
        decisionIdx = tp.decisionIdx();
        revealedThrough = -1;
        opponentIdx = tp.opponentIdx();
        opponentUsed.clear();
        opponentUsed.addAll(tp.opponentUsed());
        shuffles.clear();
        plannedShuffle.clear();
        shuffles.putAll(tp.shuffles());
        lastShadowSeq = tp.lastShadowSeq();
        // ②: the identities shown up to the turn start; ones shown later in the turn are shown again as it replays (a
        // lock kept from the undone part would keep the card that has that identity now from trading it)
        shownIds.clear();
        shownIds.addAll(tp.shownIds());
        while (shadowEvents.size() > tp.shadowEvents()) {
            shadowEvents.remove(shadowEvents.size() - 1);
        }
        result.restoreNanos += System.nanoTime() - t0;
        magicdosa.agent.Timing.add("shadow.recovery1.restore", t0);
        reapplyKind = "shadow.recovery1.reapply";
        reapplyStart = magicdosa.agent.Timing.start();
    }

    /** A new shadow game from a real turn-start snapshot and the hidden state recorded with it. */
    /**
     * A rebuilt game: the cards plotted before the snapshot are plotted again (the snapshot's game state has no such
     * flag; Forge lets a plotted card be cast from exile only on a later turn than the one it was exiled on). The
     * record shows the plot: the activation of a card's plot keyword, then its move into exile.
     */
    private void plotted(long snapshotSeq) {
        java.util.Set<Long> plotting = new java.util.HashSet<>();
        for (Event e : rec.events.headMap(snapshotSeq, true).values()) {
            if (e.getBodyCase() == Event.BodyCase.ACTIVATE_ABILITY && e.getActivateAbility().getAbility().hasKeyword()
                    && e.getActivateAbility().getAbility().getKeyword().getName().equals("plot")) {
                plotting.add(e.getActivateAbility().getSourceId());
            } else if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && plotting.remove(e.getZoneMove().getPrevId())
                    && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_EXILE) {
                Card c = session.cardOf(e.getZoneMove().getId());
                if (c != null && c.isInZone(forge.game.zone.ZoneType.Exile)) {
                    c.setPlotted(true);
                    c.setTurnInZone(e.getTurn());
                }
            }
        }
    }

    private void rebuild(GameRecord.Snapshot snap) {
        long t0 = magicdosa.agent.Timing.start();
        try {
            rebuildTimed(snap);
        } finally {
            magicdosa.agent.Timing.add("shadow.recovery2.rebuild", t0);
            reapplyKind = "shadow.recovery2.reapply";
            reapplyStart = magicdosa.agent.Timing.start();
        }
    }

    /** Measurement only: the recovery under way, timed until the shadow next compares with the real game. */
    private String reapplyKind;
    private long reapplyStart;

    private void compared() {
        if (reapplyKind != null) {
            magicdosa.agent.Timing.add(reapplyKind, reapplyStart);
            reapplyKind = null;
        }
    }

    private void rebuildTimed(GameRecord.Snapshot snap) {
        TurnStartSnapshot s = snap.snapshot();
        PrivilegedRecord hidden = rec.privilegedAt(s.getSeq());
        if (beliefSamples) {
            // cards from outside the game (a companion: in the command zone, or put into hand from there) are not
            // part of the 60
            Map<Integer, Set<String>> outside = new java.util.HashMap<>();
            Map<Long, String> known = new java.util.HashMap<>();
            for (var g : s.getObservation().getObjectsList()) {
                if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_COMMAND && !g.getOracleId().isEmpty()) {
                    outside.computeIfAbsent(g.getOwnerSeat(), k -> new java.util.HashSet<>()).add(g.getOracleId());
                }
            }
            // identities the viewer saw, followed through moves into hidden zones from public ones (the stream does
            // not repeat the identity there)
            Map<Long, String> oracleOf = new java.util.HashMap<>();
            for (var g : startSnapshot.snapshot().getObservation().getObjectsList()) {
                if (!g.getOracleId().isEmpty()) {
                    oracleOf.put(g.getId(), g.getOracleId());
                }
            }
            for (Event e : rec.events.headMap(s.getSeq(), true).values()) {
                if (e.getBodyCase() == Event.BodyCase.CARD_REVEALED && !e.getCardRevealed().getOracleId().isEmpty()) {
                    oracleOf.put(e.getCardRevealed().getId(), e.getCardRevealed().getOracleId());
                }
                if (e.getBodyCase() != Event.BodyCase.ZONE_MOVE) {
                    continue;
                }
                var m = e.getZoneMove();
                String o = !m.getOracleId().isEmpty() ? m.getOracleId() : publicZone(m.getFrom()) ? oracleOf.get(m.getPrevId()) : null;
                if (o == null) {
                    continue;
                }
                oracleOf.put(m.getId(), o);
                if (m.getOracleId().isEmpty()) {
                    known.put(m.getId(), o);
                }
                if (m.getFrom() == magicdosa.protocol.v1.Zone.ZONE_COMMAND) {
                    outside.computeIfAbsent(m.getOwnerSeat(), k -> new java.util.HashSet<>()).add(o);
                }
            }
            Privileged sampled = BeliefSampler.sample(s.getObservation(), outside, known,
                new java.util.Random(rec.header.getGameSeed() * 31 + s.getSeq()), 50);
            result.samples2++;
            if (sampled == null) {
                result.sampleFailures++;
                sample(result.samples, "no belief sample at turn " + s.getObservation().getGame().getTurn() + ": "
                    + BeliefSampler.lastFailure.get());
                result.recoveries3++;
                throw new Unwind("no belief sample fits the snapshot at turn " + s.getObservation().getGame().getTurn(),
                    Unwind.Kind.NEXT_TURN, s.getObservation().getGame().getTurn());
            }
            hidden = PrivilegedRecord.newBuilder().setSeq(s.getSeq()).setSeat(viewer).setPrivileged(sampled).build();
            shownIds.clear();
            pendingReveals.clear();
            heldByEffect.clear();
        }
        if (hidden == null) {
            throw new Unwind("no hidden state recorded at the snapshot (seq " + s.getSeq() + ")", Unwind.Kind.END);
        }
        long nextId = maxId(s, hidden) + 1;
        Map<Long, Long> prev = new java.util.HashMap<>();
        for (Event e : rec.events.headMap(s.getSeq(), true).values()) {
            if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getPrevId() != 0) {
                prev.put(e.getZoneMove().getId(), e.getZoneMove().getPrevId());
            }
        }
        SnapshotBuilder builder = new SnapshotBuilder(keys);
        SnapshotBuilder.Result built = builder.build(s, hidden.getPrivileged(), nextId, id -> {
            long first = id;
            while (prev.containsKey(first)) {
                first = prev.get(first);
            }
            return first;
        });
        result.rebuilds++;
        built.gaps().forEach(g -> result.gaps.add("turn " + s.getObservation().getGame().getTurn() + ": " + g));
        lastRebuildGaps = new java.util.TreeSet<>();
        built.gaps().forEach(g -> lastRebuildGaps.add(g.replaceAll("\\d+", "#")));
        game = built.game();
        // Forge AI decides under a wall-clock limit; under load that changes its choices. Like the runner's
        // reproducible runs, the shadow gives it a long limit (a safeguard, never a decision budget)
        game.AI_TIMEOUT = 600;
        List<Deck> decks = new ArrayList<>();
        for (RegisteredPlayer rp : built.match().getPlayers()) {
            decks.add(rp.getDeck());
        }
        int[] won = new int[s.getObservation().getMatch().getPlayersCount()];
        for (MatchPlayer mp : s.getObservation().getMatch().getPlayersList()) {
            won[mp.getSeat()] = mp.getGamesWon();
        }
        gamesWon = won.clone();
        session = new ForgeGameSession(game, rec.header.getMatchId(), rec.header.getGameNumber(), decks, won, Set.of(viewer),
            new Client(), keys, LogSink.DISCARD, rec.header.getMode(), rec.header.getGameSeed());
        // an older record's seat answered unless costs as its protocol did (payUnlessCost from protocol 34)
        session.recordProtocol(Fingerprint.recordProtocol(rec.header));
        session.recordedTriggerTargets(this::recordedTriggerTargets);
        session.recordedShuffle(this::recordedShuffle);
        for (Player p : game.getRegisteredPlayers()) {
            if (p.getLobbyPlayer() instanceof magicdosa.adapter.forge.AgentLobbyPlayer lobby) {
                lobby.session(session); // the viewer controlling the other seat decides its choices, as in the real game
            }
        }
        for (Player p : game.getRegisteredPlayers()) {
            int seat = game.getRegisteredPlayers().indexOf(p);
            if (seat == viewer) {
                p.dangerouslySetController(new AgentPlayerController(game, p, p.getLobbyPlayer(), session));
            } else {
                p.dangerouslySetController(new ReplayAiController(game, p, p.getLobbyPlayer(), session, new Replay()));
            }
        }
        session.resume(s, built.ids(), built.effectIds(), built.nextId(), seenIds(s));
        plotted(s.getSeq());
        pregame = s.getObservation().getGame().getTurn() == 0;
        rebuiltTurn = s.getObservation().getGame().getTurn();
        recorder = new GameMemento.Recorder();
        candidate = null;
        turnStart = null;
        stage = 0;
        if (!beliefSamples) {
            checkLibraries(hidden, "rebuild at turn " + s.getObservation().getGame().getTurn());
        } else {
            for (Player p : game.getRegisteredPlayers()) {
                departuresOnTop(game.getRegisteredPlayers().indexOf(p), s.getSeq());
            }
            revealsAheadAfterRebuild = s.getSeq();
            revealedThrough = s.getSeq();
        }
        // the record from here on
        long before = 0; // the last decision asked before the snapshot
        for (GameRecord.Decision d : rec.decisions) {
            if (d.at() < snap.at()) {
                before = Math.max(before, d.record().getRequest().getDecisionId());
            }
        }
        decisionIdx = 0;
        while (decisionIdx < rec.decisions.size()
                && rec.decisions.get(decisionIdx).record().getRequest().getDecisionId() <= before) {
            decisionIdx++;
        }
        shuffles.clear();
        plannedShuffle.clear();
        realShuffles.clear();
        for (Event e : rec.events.tailMap(s.getSeq(), false).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                realShuffles.computeIfAbsent(e.getLibraryShuffled().getSeat(), k -> new ArrayList<>()).add(e.getSeq());
            }
        }
        opponentRecord.clear();
        opponentUsed.clear();
        opponentIdx = 0;
        for (Event e : rec.events.tailMap(s.getSeq(), false).values()) {
            if (answerBearing(e, opponent)) {
                opponentRecord.add(e);
            }
        }
        ingestedSeq = rec.events.isEmpty() ? s.getSeq() : Math.max(s.getSeq(), rec.events.lastKey());
        lastComparedTurn = s.getObservation().getGame().getTurn() - 1;
        if (revealsAheadAfterRebuild >= 0) {
            revealsAhead(revealsAheadAfterRebuild);
            revealsAheadAfterRebuild = -1;
        }
    }

    /**
     * The objects whose identity the seat has seen, as its stream shows it up to the snapshot: every ID the stream
     * named with an oracle_id, and the objects the snapshot shows outside libraries (a library card the seat knows is
     * one it saw before it went there, under an earlier ID, unless the stream named it).
     */
    private Set<Long> seenIds(TurnStartSnapshot s) {
        Set<Long> out = new java.util.HashSet<>();
        for (Event e : rec.events.headMap(s.getSeq(), true).values()) {
            switch (e.getBodyCase()) {
                case ZONE_MOVE -> {
                    // a card put into a library is named to a seat that saw it before, under its old ID
                    if (!e.getZoneMove().getOracleId().isEmpty()
                            && e.getZoneMove().getTo() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                        out.add(e.getZoneMove().getId());
                    }
                }
                case CARD_REVEALED -> {
                    if (!e.getCardRevealed().getOracleId().isEmpty()) {
                        out.add(e.getCardRevealed().getId());
                    }
                }
                case OBJECT_CREATED -> {
                    if (!e.getObjectCreated().getOracleId().isEmpty()) {
                        out.add(e.getObjectCreated().getId());
                    }
                }
                default -> { }
            }
        }
        for (var g : s.getObservation().getObjectsList()) {
            if (!g.getOracleId().isEmpty() && g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                out.add(g.getId());
            }
        }
        return out;
    }

    /** The targets the real stream shows for the other seat's triggered ability {@code trigger}, or null. */
    private List<magicdosa.protocol.v1.ObjectRef> recordedTriggerTargets(int seat, long trigger) {
        if (seat == viewer) {
            return null;
        }
        for (Event e : rec.events.values()) {
            if (e.getBodyCase() == Event.BodyCase.TRIGGER_STACKED && e.getTriggerStacked().getAbilityId() == trigger
                    && e.getTriggerStacked().getSeat() == seat) {
                return e.getTriggerStacked().getTargetsList();
            }
        }
        return null;
    }

    private static boolean answerBearing(Event e, int seat) {
        return switch (e.getBodyCase()) {
            case PASS_PRIORITY -> e.getPassPriority().getSeat() == seat;
            case CAST_SPELL -> e.getCastSpell().getSeat() == seat;
            case ACTIVATE_ABILITY -> e.getActivateAbility().getSeat() == seat;
            case PLAY_LAND -> e.getPlayLand().getSeat() == seat;
            case ACTIVATE_MANA_ABILITY -> e.getActivateManaAbility().getSeat() == seat;
            case DECLARE_ATTACKERS -> e.getDeclareAttackers().getSeat() == seat;
            case DECLARE_BLOCKERS -> e.getDeclareBlockers().getSeat() == seat;
            case TRIGGER_ORDER -> e.getTriggerOrder().getSeat() == seat;
            case MULLIGAN -> e.getMulligan().getSeat() == seat;
            case BOTTOM_CARDS -> e.getBottomCards().getSeat() == seat;
            case RESOLUTION_CHOICE -> e.getResolutionChoice().getSeat() == seat;
            default -> false;
        };
    }

    /** The largest entity ID the stream has named up to the snapshot, the snapshot and its hidden state included. */
    private long maxId(TurnStartSnapshot s, PrivilegedRecord hidden) {
        long[] max = {0};
        for (Event e : rec.events.headMap(s.getSeq(), true).values()) {
            maxId(e, max);
        }
        maxId(s, max);
        maxId(hidden, max);
        return max[0];
    }

    private static void maxId(Message m, long[] max) {
        for (Map.Entry<FieldDescriptor, Object> e : m.getAllFields().entrySet()) {
            FieldDescriptor f = e.getKey();
            String n = f.getName();
            if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                if (f.isRepeated()) {
                    for (Object o : (List<?>) e.getValue()) {
                        maxId((Message) o, max);
                    }
                } else {
                    maxId((Message) e.getValue(), max);
                }
            } else if (f.getJavaType() == FieldDescriptor.JavaType.LONG
                    && (n.equals("id") || n.endsWith("_id") || n.endsWith("_ids")) && !n.equals("decision_id")) {
                if (f.isRepeated()) {
                    for (Object o : (List<?>) e.getValue()) {
                        max[0] = Math.max(max[0], (Long) o);
                    }
                } else {
                    max[0] = Math.max(max[0], (Long) e.getValue());
                }
            }
        }
    }

    // ---- the seat's stream: compare and answer ----

    /** Differences kept per game for the report (-Dmagicdosa.shadowSamples, default 6). */
    private static final int SAMPLES = Integer.getInteger("magicdosa.shadowSamples", 6);

    private void sample(List<String> where, String s) {
        if (where.size() < SAMPLES) {
            where.add(s);
        }
    }

    private final class Client implements magicdosa.adapter.forge.DelegatingClient {
        /** Live: the next answer is the shadow game's Forge AI's, for this real request. */
        private boolean delegateNext;
        private DecisionRequest pendingReal;

        @Override
        public boolean delegateLast() {
            boolean d = delegateNext;
            delegateNext = false;
            return d;
        }

        @Override
        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
            DecisionRequest real = pendingReal;
            pendingReal = null;
            // the shadow's answer, by candidate, in the real request (equal candidates by their rank among the equal ones)
            DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(real.getGameId())
                .setDecisionId(real.getDecisionId());
            for (int i : chosen) {
                var c = request.getCandidates(i);
                int rank = 0;
                for (int k = 0; k < i; k++) {
                    if (request.getCandidates(k).equals(c)) {
                        rank++;
                    }
                }
                int j = -1;
                for (int k = 0, seen = 0; k < real.getCandidatesCount(); k++) {
                    if (real.getCandidates(k).equals(c) && seen++ == rank) {
                        j = k;
                        break;
                    }
                }
                if (j < 0) {
                    unmappedLive(real, engineDecision, "the shadow's answer " + text(c) + " is not a real candidate");
                }
                out.addChosen(j);
            }
            out.addSteps(magicdosa.protocol.v1.DecisionStep.newBuilder()
                .setDecider(magicdosa.protocol.v1.Decider.DECIDER_INTENDED_DELEGATION).setSubstituted(substituted));
            DecisionResponse delegatedAnswer = judgeCombat(real, out.build());
            live.answer(delegatedAnswer, "shadow Forge AI: " + engineDecision);
            decisionIdx++;
            afterAnswer(real);
            revealsAhead(real.getAppliedSeq());
        }

        @Override
        public void unmapped(DecisionRequest request, String engineDecision) {
            DecisionRequest real = pendingReal;
            pendingReal = null;
            unmappedLive(real, engineDecision, "Forge AI's answer is not a shadow candidate");
        }

        /** No answer to the real request (an unintended fallback there): the shadow goes on from the next turn start. */
        private void unmappedLive(DecisionRequest real, String engineDecision, String why) {
            live.unmapped(real, engineDecision, why);
            decisionIdx++;
            lastTry.put(real.getDecisionId(), false);
            sample(result.samples, "decision " + real.getDecisionId() + " " + real.getType() + " (" + engineDecision
                + "): " + why);
            throw new Unwind("unmapped answer at decision " + real.getDecisionId() + ": " + why, Unwind.Kind.NEXT_TURN,
                real.getObservation().getGame().getTurn());
        }

        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.newBuilder().setAccepted(true).build();
        }

        @Override
        public void send(AdapterMessage m) {
            switch (m.getMessageCase()) {
                case EVENT -> event(m.getEvent());
                case SNAPSHOT -> snapshot(m.getSnapshot());
                default -> { }
            }
        }

        private void event(Event e) {
            result.events++;
            lastShadowSeq = e.getSeq();
            // a recorded action of the other seat that the shadow produced by itself (Forge declared no attackers
            // without asking, ...) is used up
            // only declarations Forge makes without asking the controller (no attackers, no blockers); every other
            // recorded action is consumed by the controller that plays it
            Event next = opponentIdx < opponentRecord.size() ? opponentRecord.get(opponentIdx) : null;
            if (next != null && (e.getBodyCase() == Event.BodyCase.DECLARE_ATTACKERS
                    || e.getBodyCase() == Event.BodyCase.DECLARE_BLOCKERS) && sameBody(next, e)) {
                opponentIdx++;
            }
            // while the viewer controls the other seat (Emrakul, the Promised End), that seat's actions and choices
            // come from the viewer's decisions in the shadow too: the recorded ones they match are used up, or the
            // replay would play them again once the seat is its own again
            Player other = game.getRegisteredPlayers().get(opponent);
            if (answerBearing(e, opponent) && other.isControlled()
                    && game.getRegisteredPlayers().indexOf(other.getControllingPlayer()) == viewer) {
                for (int i = opponentIdx; i < opponentRecord.size() && i < opponentIdx + 200; i++) {
                    if (!opponentUsed.contains(i) && sameBody(opponentRecord.get(i), e)) {
                        opponentUsed.add(i);
                        break;
                    }
                }
            }
            shadowEvents.add(e);
            Event real = rec.events.get(e.getSeq());
            if (beliefSamples && !pendingReveals.isEmpty() && e.getBodyCase() == Event.BodyCase.ZONE_MOVE) {
                applyPendingReveals(false);
            }
            if (beliefSamples && real != null) {
                // a card the real game shows as it moves or is revealed takes that identity at once (design: 턴 중에
                //카드가 공개되면 손패·라이브러리 사이에서 카드 정체를 교환), before the next request is built
                if (real.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getBodyCase() == Event.BodyCase.ZONE_MOVE
                        && real.getZoneMove().getId() == e.getZoneMove().getId()) {
                    identity(real.getZoneMove().getId(), real.getZoneMove().getOracleId(), false);
                } else if (real.getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                    // also when the shadow revealed another card at this point (a search shows the searcher the
                    // library: the real cards get their identities before the choice is asked); the whole run of
                    // real reveals from here, as the shadow may reveal fewer cards than the real game did
                    for (Event r : rec.events.tailMap(e.getSeq(), true).values()) {
                        if (r.getBodyCase() != Event.BodyCase.CARD_REVEALED) {
                            break;
                        }
                        identity(r.getCardRevealed().getId(), r.getCardRevealed().getOracleId(), false);
                        if (r.getCardRevealed().getRevealedToSeatsList().contains(viewer)) {
                            session.markSeen(r.getCardRevealed().getId());
                        }
                    }
                }
            }
            if (real != null && real.equals(e)) {
                result.eventsMatched++;
            } else {
                sample(result.eventSamples, "seq " + e.getSeq() + " real=" + text(real) + " shadow=" + text(e));
            }
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                // the real shuffle this one is (chosen when the session re-issued the library's IDs, protocol 26)
                int seat = e.getLibraryShuffled().getSeat();
                Long planned = plannedShuffle.remove(seat);
                int k = shuffles.merge(seat, 1, Integer::sum) - 1;
                long realSeq = planned != null ? planned : chooseRealShuffle(seat, e.getSeq(), k);
                List<Long> realSeqs = realShuffles.getOrDefault(seat, List.of());
                if (realSeq < 0) {
                    sample(result.samples, "shuffle " + (k + 1) + " of seat " + seat + " has no real counterpart");
                } else if (beliefSamples) {
                    shuffles.put(SHUFFLE_USED_KEY + seat, realSeqs.indexOf(realSeq));
                    departuresOnTop(seat, realSeq);
                } else {
                    reorderLibrary(seat, realSeq);
                }
            }
        }

        private void snapshot(TurnStartSnapshot s) {
            int turn = s.getObservation().getGame().getTurn();
            GameRecord.Snapshot real = snapshotOfTurn(turn);
            result.snapshots++;
            lastComparedTurn = turn;
            if (real == null) {
                sample(result.samples, "turn " + turn + ": the real game has no snapshot for it");
            } else {
                compared();
                long tf = magicdosa.agent.Timing.start();
                if (beliefSamples) {
                    // the turn's reveals, before comparing: live, the record had not reached some at our last decision,
                    // or they waited for an effect to move the card it held (a card the other seat discarded in its
                    // turn, with no decision of ours until this turn start); after a memento restore the state is the one
                    // from before them. Taking an identity again changes nothing. The shadow's snapshot shows them then.
                    int swaps = result.identitySwaps;
                    GameRecord.Snapshot before = snapshotOfTurn(turn - 1);
                    revealsBetween(before == null ? -1 : before.snapshot().getSeq(), real.snapshot().getSeq());
                    if (result.identitySwaps != swaps) {
                        s = s.toBuilder().setObservation(session.reask(magicdosa.protocol.v1.DecisionRequest.newBuilder()
                            .setSeat(viewer).build()).getObservation()).build();
                    }
                }
                int protocol = Fingerprint.recordProtocol(rec.header); // protocol 36: an older record lacks its fields
                var a = Fingerprint.forRecord(Fingerprint.normalise(real.snapshot()), protocol);
                var b = Fingerprint.forRecord(Fingerprint.normalise(s), protocol);
                if (beliefSamples) {
                    for (Player p : game.getRegisteredPlayers()) {
                        departuresOnTop(game.getRegisteredPlayers().indexOf(p), real.snapshot().getSeq());
                        knownPositions(game.getRegisteredPlayers().indexOf(p), real.snapshot().getObservation());
                    }
                }
                boolean same = Fingerprint.hash(a).equals(Fingerprint.hash(b));
                magicdosa.agent.Timing.add("shadow.fingerprint", tf);
                if (same) {
                    result.snapshotsMatched++;
                    // verification ①: hidden library order from the record at the turn start too (the other seat
                    // may draw before any decision of ours in its turn)
                    if (!beliefSamples) {
                        libraryCorrections += syncLibraries(rec.privilegedAt(real.snapshot().getSeq()), "turn " + turn + " start");
                    }
                    if (turn > stageTurn) {
                        stage = 0; // a new turn starts matching: tracking again (design: 다음 턴 시작에 ... 이어서 추적)
                    }
                } else {
                    List<Fingerprint.Diff> diffs = Fingerprint.diff(a, b);
                    for (Fingerprint.Diff d : diffs) {
                        sample(result.samples, "turn " + turn + " start: " + d);
                        if (Boolean.getBoolean("magicdosa.search.debug")) {
                            System.out.println("shadow debug: turn " + turn + " start differs: " + d); // diagnosis only
                        }
                    }
                    boolean critical = diffs.stream().anyMatch(Fingerprint.Diff::critical);
                    if (!critical && !forcedRegeneration) {
                        // minor differences only (as at a decision: recorded, no recovery)
                        if (!beliefSamples) {
                            libraryCorrections += syncLibraries(rec.privilegedAt(real.snapshot().getSeq()), "turn " + turn + " start");
                        }
                        if (turn > stageTurn) {
                            stage = 0;
                        }
                    } else if (!forcedRegeneration && turn != rebuiltTurn) {
                        stage = 2;
                        result.recoveries2++;
                        throw new Unwind("turn " + turn + " start does not match: rebuild", Unwind.Kind.REBUILD);
                    } else if (!forcedRegeneration) {
                        // rebuilt for this turn and still different: what the builder cannot express (a gap)
                        stage = 3;
                        result.recoveries3++;
                        String k = "rebuilt turn start differs: " + kind("turn " + turn + " start: " + diffs.stream()
                            .filter(Fingerprint.Diff::critical).findFirst().orElse(diffs.get(0)));
                        result.recovery2Failed.merge(k, 1, Integer::sum);
                        skipCause = "recovery 2 did not hold: " + k + rebuildGaps();
                        sample(result.samples, "search skipped for turn " + turn + ": the rebuilt turn start differs");
                    }
                }
            }
            if (forcedRegeneration && real != null && turn > rebuiltTurn) {
                throw new Unwind("regenerate at turn " + turn, Unwind.Kind.REBUILD);
            }
        }

        private int firstTurn() {
            return 1;
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            if (live != null && live.pending() != null && live.pending().getDecisionId() == ERROR_TEST_AT
                    && ERROR_TEST_FIRED.compareAndSet(false, true)) {
                throw new IllegalStateException("test error at decision " + ERROR_TEST_AT); // tests only
            }
            if (live != null && live.pending() != null && live.pending().getDecisionId() == HANG_TEST_AT
                    && HANG_TEST_FIRED.compareAndSet(false, true) && hangTestFirstTime()) {
                // test of the hang safeguard (-Dmagicdosa.shadowHangTestAt=<decision ID>): this thread spins at the
                // live decision until it is ended; with -Dmagicdosa.shadowHangTestStubborn=true it cannot be ended (it
                // keeps spinning through ThreadDeath), so agent-core is marked for a restart and the harness's restart
                // path runs end to end
                boolean stubborn = Boolean.getBoolean("magicdosa.shadowHangTestStubborn");
                while (true) {
                    try {
                        Thread.onSpinWait();
                    } catch (Throwable t) {
                        if (!stubborn) {
                            throw t;
                        }
                    }
                }
            }
            DecisionRequest real;
            DecisionResponse recorded;
            if (decisionIdx < rec.decisions.size()) {
                var d = rec.decisions.get(decisionIdx++).record();
                real = d.getRequest();
                recorded = d.getResponse();
            } else if (live != null && live.pending() != null) {
                // live: the newest real request, not answered yet
                real = live.pending();
                recorded = null;
            } else {
                throw new Unwind("the record has no more decisions", Unwind.Kind.END);
            }
            if (request.getRejectionsCount() > 0) {
                sample(result.samples, "shadow refused an answer before decision " + real.getDecisionId() + ": "
                    + request.getRejectionsList());
            }
            long id = real.getDecisionId();
            if (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && searchingLibrary(game)
                    && inOwnLibrary(real)) {
                searchLooks.add(id);
                searchSeqs.add(real.getAppliedSeq());
            }
            // verification ①: hidden cards take their real values at every decision (library order is hidden; a
            // card put into a library in an order the stream does not show is placed as it really is)
            if (!beliefSamples) {
                libraryCorrections += syncLibraries(id);
            } else {
                // the cards the real stream takes from each library from here on go on top (robust to a different
                // number of shuffles in the shadow, e.g. during mulligans)
                boolean moved = false;
                for (Player p : game.getRegisteredPlayers()) {
                    departuresOnTop(game.getRegisteredPlayers().indexOf(p), real.getAppliedSeq());
                    moved |= knownPositions(game.getRegisteredPlayers().indexOf(p), real.getObservation());
                }
                if (reconcile(real.getObservation()) || moved) {
                    request = session.reask(request);
                }
            }
            // mana pools take the real (public) order: the other seat's Forge AI, weighing its action, test-pays from
            // pools and the refund moves mana to the end (the replayed seat does not weigh)
            boolean reordered = false;
            for (var ps : real.getObservation().getPlayersList()) {
                reordered |= session.orderPool(ps.getSeat(), ps.getManaPoolList());
            }
            if (reordered) {
                result.poolOrders++;
                request = session.reask(request);
            }
            if (FAULT_AT > 0 && firstTry.size() + 1 == FAULT_AT && !firstTry.containsKey(id)) {
                // recovery test: corrupt the shadow silently; recovery ① must bring it back
                Player p = game.getRegisteredPlayers().get(opponent);
                p.setLife(p.getLife() - 1, null);
                request = session.reask(request);
            }
            if (beliefSamples && real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                    && searchIdentities(real, request)) {
                request = session.reask(request);
            }
            if (beliefSamples && real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                request = notQualifying(real, request);
            }
            compared();
            long tf = magicdosa.agent.Timing.start();
            int protocol = Fingerprint.recordProtocol(rec.header); // protocol 36: an older record lacks its fields
            DecisionRequest a = Fingerprint.forRecord(Fingerprint.normalise(real), protocol);
            DecisionRequest b = Fingerprint.forRecord(Fingerprint.normalise(reordered ? poolCandidatesInPoolOrder(request) : request), protocol);
            if (beliefSamples && real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                // verification ②: cards chosen from a hidden zone (a library search) come in that zone's order,
                // which is hidden: the candidates are compared as a set (answers are matched by candidate anyway)
                a = sortedCandidates(a);
                b = sortedCandidates(b);
                if (!a.getCandidatesList().equals(b.getCandidatesList()) && !firstTry.containsKey(real.getDecisionId())) {
                    sample(result.samples, "decision " + real.getDecisionId() + " choose cards (" + real.getContext().getEnginePrompt()
                        + "): real " + candidateIds(a) + " shadow " + candidateIds(b) + "; shadow library top " + libraryTop(viewer));
                }
            }
            boolean match = Fingerprint.hash(a).equals(Fingerprint.hash(b));
            magicdosa.agent.Timing.add("shadow.fingerprint", tf);
            boolean first = !firstTry.containsKey(id);
            if (first) {
                firstTry.put(id, match);
            }
            lastTry.put(id, match);
            if (DERIVED_PARITY && match && recorded != null && stage != 3) {
                derivedParity(real, recorded);
            }
            if (stage == 3) {
                skipped(); // decided by the network alone: search skipped, cause recorded at the turn
            } else if (match) {
                // tracking
            } else {
                List<Fingerprint.Diff> diffs = Fingerprint.diff(a, b);
                boolean critical = false;
                Set<Fingerprint.Level> levels = new java.util.TreeSet<>();
                for (Fingerprint.Diff x : diffs) {
                    levels.add(x.level());
                    critical |= x.critical();
                }
                levels.forEach(l -> result.mismatchesByLevel.merge(l, 1, Integer::sum));
                if (critical) {
                    result.criticalMismatches++;
                } else {
                    result.minorOnlyMismatches++;
                }
                String where = "decision " + real.getDecisionId() + " " + real.getType() + " turn "
                    + real.getObservation().getGame().getTurn() + " " + real.getObservation().getGame().getStep();
                if (first) {
                    for (int i = 0; i < Math.min(4, diffs.size()); i++) {
                        sample(result.samples, where + ": " + diffs.get(i));
                    }
                }
                if (critical && !forcedRegeneration) {
                    escalate(real, where + ": " + diffs.get(0));
                    skipped();
                }
            }
            DecisionResponse resp = recorded;
            if (resp == null && stage != 3) {
                // protocol 21: the combat summary from the shadow, which stands where the real game does
                long tc = magicdosa.agent.Timing.start(); // measurement only
                real = magicdosa.agent.search.CombatFeatures.attach(real, game, session);
                magicdosa.agent.Timing.add("shadow.combatSummary", tc);
            }
            magicdosa.protocol.v1.SearchSkipReason unsearchable = resp == null && stage != 3 ? unsearchable(real) : null;
            if (unsearchable != null) {
                live.searched(null, java.util.Map.of("policy head: " + (unsearchable
                    == magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_STACK_NOT_COPYABLE
                        ? "stack holds what a copy cannot" : "no anchor in this step") + ": "
                    + real.getType().name().replace("DECISION_TYPE_", ""), 1));
            }
            if (resp == null && stage != 3 && live.search() != null) {
                String why = stackBlocks(real) ? GameCopier.stackNotCopyable(game) : null;
                if (why != null) {
                    live.searched(null, java.util.Map.of("stack not copyable: " + why, 1)); // its cause (full P4)
                } else if (java.util.stream.StreamSupport.stream(game.getStack().spliterator(), false)
                        .anyMatch(si -> si.getSpellAbility().isTrigger())) {
                    live.searched(null, java.util.Map.of("stack not in the way with a triggered ability on it", 1)); // full P4
                }
            }
            if (resp == null) {
                if (unsearchable == null && stage != 3 && live.search() != null && stackBlocks(real)) {
                    // a triggered ability (or a copy) on the stack: a search copy could not hold it; the shadow's Forge
                    // AI answers (an intended delegation), counted
                    live.searched(null, java.util.Map.of("delegated: stack holds what a copy cannot", 1));
                }
                if (unsearchable == null && stage != 3 && live.search() != null && !stackBlocks(real)
                        && magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType()) && !anchorValid()
                        && !magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real)) {
                    // inside an action whose priority decision the viewer was not asked in this step: no anchor to search
                    // from; the shadow's Forge AI answers (an intended delegation), counted
                    live.searched(null, java.util.Map.of("delegated: no anchor in this step: " + real.getType().name()
                        .replace("DECISION_TYPE_", ""), 1));
                }
                DecisionResponse followDelegated = FOLLOW;
                if (stage != 3 && followDelegated != null && followDelegated.getDecisionId() == real.getDecisionId()
                        && (real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MULLIGAN
                            || real.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_BOTTOM_CARDS)) {
                    // measurement only (SearchReplay -Dfollow): the recorded mulligan and bottom cards, as the real
                    // game applied them (a log of the value-network pregame), in place of the shadow's Forge AI
                    resp = followDelegated;
                    live.answer(resp, "follow");
                } else if (stage != 3 && PregameValue.applies(real)) {
                    // 2026-11-29 directive item 4: the value network decides the mulligan and the bottom cards (never
                    // a search root: the answer goes to the real game and, below, to the shadow)
                    PregameValue pv = new PregameValue(magicdosa.agent.model.LeafNetwork.get());
                    resp = pv.decide(real);
                    live.searched(null, pv.counts);
                    live.answer(resp, "pregame value");
                } else if (stage != 3 && unsearchable != null) {
                    // P4′ (switch, default off): a search root the search cannot copy, the policy head's
                    resp = policyWhereUnsearchable(real, unsearchable);
                    resp = judgeCombat(real, resp);
                    live.answer(resp, "policy head (unsearchable)");
                } else if (stage != 3) {
                    if (live.search() == null || stackBlocks(real)
                            || !(magicdosa.agent.search.ForgeSearchGame.rootWithoutAnchor(real)
                                || magicdosa.agent.search.ForgeSearchGame.INNER_ROOTS.contains(real.getType()) && anchorValid())) {
                        // live, tracking: the shadow game's Forge AI answers (the decision layer maps its answer back);
                        // with search, the roots search does not take yet (inside an action) are delegated the same way
                        pendingReal = real;
                        delegateNext = true;
                        return DecisionResponse.getDefaultInstance();
                    }
                    FOLLOW_OWN = null;
                    resp = searched(real);
                    DecisionResponse own = FOLLOW_OWN; // measurement only (SearchReplay -Dfollow): judge the search's answer
                    if (own != null && own.getDecisionId() == real.getDecisionId()) {
                        judgeCombat(real, own);
                    } else {
                        resp = judgeCombat(real, resp);
                    }
                    live.answer(resp, "search");
                } else {
                    resp = live.withoutShadow(real, "search skipped: " + stageCause);
                    resp = judgeCombat(real, resp);
                    live.answer(resp, "without shadow");
                }
                decisionIdx++;
                afterAnswer(real);
            } else if (resp.getDecisionId() == UNKNOWN_ANSWER) {
                lastTry.put(id, false);
                throw new Unwind("decision " + id + ": the real game's answer is unknown (unintended fallback)",
                    Unwind.Kind.NEXT_TURN, real.getObservation().getGame().getTurn());
            }
            // the real answer, by candidate where the lists differ
            DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(request.getGameId())
                .setDecisionId(request.getDecisionId());
            for (int i : resp.getChosenList()) {
                var c = real.getCandidates(i);
                // equal candidates (two abilities under one key) are matched by their rank among the equal ones
                int rank = 0;
                for (int k = 0; k < i; k++) {
                    if (real.getCandidates(k).equals(c)) {
                        rank++;
                    }
                }
                int j = -1;
                for (int k = 0, seen = 0; k < request.getCandidatesCount(); k++) {
                    if (request.getCandidates(k).equals(c) && seen++ == rank) {
                        j = k;
                        break;
                    }
                }
                if (j < 0) {
                    String why = "decision " + real.getDecisionId() + ": the real answer " + text(c) + " is not a shadow candidate";
                    if (Boolean.getBoolean("magicdosa.search.debug")) {
                        StringBuilder own = new StringBuilder();
                        for (var k : request.getCandidatesList()) {
                            own.append(" | ").append(text(k));
                        }
                        System.out.println("shadow debug: " + why + "; the shadow's candidates" + own); // diagnosis only
                    }
                    if (stage != 3 && !forcedRegeneration) {
                        escalate(real, why);
                    }
                    // the shadow cannot go on in this turn: this and the rest of the turn's decisions without search
                    lastTry.put(id, false);
                    throw new Unwind(why, Unwind.Kind.NEXT_TURN, real.getObservation().getGame().getTurn());
                }
                out.addChosen(j);
            }
            if (request.getType() != real.getType() || !ForgeGameSession.answerFits(request, out.build())) {
                // the real answer does not answer this shadow request (in recovery 3 the requests are paired in order,
                // without the fingerprint; an empty real answer passes the candidate mapping as it is): the shadow cannot
                // go on in this turn. Before, the decision layer refused the answer and the shadow ended in an error for
                // the rest of the game (audit-adapter S1: "answer [] breaks the request's constraints" against a
                // PRIORITY; gen0-c4, likely hgen0-47-g1)
                String why = "decision " + real.getDecisionId() + ": the real answer " + resp.getChosenList() + " to a "
                    + real.getType() + " does not answer the shadow's " + request.getType() + " "
                    + text(request.getConstraints());
                if (stage != 3 && !forcedRegeneration) {
                    escalate(real, why);
                }
                lastTry.put(id, false);
                throw new Unwind(why, Unwind.Kind.NEXT_TURN, real.getObservation().getGame().getTurn());
            }
            if (beliefSamples) {
                revealsAhead(real.getAppliedSeq());
            }
            return out.build();
        }
    }

    /**
     * Verification ②: the identities the real game shows before our next decision are taken now, before the action
     * just answered starts to use the cards (Ancient Stirrings takes the top five before it shows them: a swap after
     * that would move the cards it holds to other IDs). The cards are where the real game says at this point.
     */
    /** Set by a rebuild in verification ②: the reveals up to the first decision are taken once the record cursor is set. */
    private long revealsAheadAfterRebuild = -1;

    private void revealsAhead(long fromSeq) {
        long to = Long.MAX_VALUE;
        if (decisionIdx < rec.decisions.size()) {
            to = rec.decisions.get(decisionIdx).record().getRequest().getAppliedSeq();
        }
        // live, the record had only reached the decision itself the last time: the reveals after it come in now
        revealsBetween(revealedThrough >= 0 ? Math.min(fromSeq, revealedThrough) : fromSeq, to);
    }

    /** The real events up to which the reveals were taken (live: the record may not have reached the next decision). */
    private long revealedThrough = -1;

    /** The reveals of the real events after {@code fromSeq} up to {@code to}, taken now. */
    private void revealsBetween(long fromSeq, long to) {
        if (!rec.events.isEmpty()) {
            revealedThrough = Math.max(revealedThrough, Math.min(to, rec.events.lastKey()));
        }
        for (Event r : rec.events.subMap(fromSeq, false, to, true).values()) {
            if (r.getBodyCase() == Event.BodyCase.CARD_REVEALED) {
                pendingReveals.add(r.getCardRevealed());
            } else if (r.getBodyCase() == Event.BodyCase.ZONE_MOVE && !r.getZoneMove().getOracleId().isEmpty()
                    && (r.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                        || r.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_HAND)) {
                // a card leaving a hidden zone face up (milled, surveilled, discarded, searched for): its identity is
                // taken before the effect that moves it starts holding the cards it looks at
                pendingReveals.add(magicdosa.protocol.v1.CardRevealed.newBuilder().setId(r.getZoneMove().getPrevId())
                    .setOracleId(r.getZoneMove().getOracleId()).build());
            }
        }
        applyPendingReveals(true);
    }

    /** Reveals of the real game taken ahead whose card the shadow has not made yet (a card a mulligan draws later). */
    private final List<magicdosa.protocol.v1.CardRevealed> pendingReveals = new ArrayList<>();
    /**
     * Hidden cards the resolving effect holds: the other seat chose them in a recorded choice (a discard) before the
     * live record showed what they are. Their reveal waits until the effect has moved them (a swap now would give the
     * chosen ID to another object while the effect moves the one it holds); the moved card then takes the identity.
     */
    private final Set<Long> heldByEffect = new java.util.HashSet<>();

    private void applyPendingReveals(boolean sync) {
        if (!sync && game.getStack().isResolving()) {
            // not on the shadow's own events inside an effect: a card the effect has just moved (Consult the Star
            // Charts' card put into hand) may be swapped with one the effect still holds (its other dug cards), which
            // the effect then moves on. The reveals wait for the next event after the resolution, or for a decision
            // the effect asks (a search's choice needs them then).
            return;
        }
        if (!game.getStack().isResolving()) {
            heldByEffect.clear();
        }
        for (var it = pendingReveals.iterator(); it.hasNext(); ) {
            var r = it.next();
            if (session.cardOf(r.getId()) == null) {
                continue;
            }
            if (game.getStack().isResolving()) {
                if (heldByEffect.contains(r.getId())) {
                    continue;
                }
                // inside an effect only within the card's own zone: the effect may hold the card (a discard's chosen
                // card, seen live: Geier Reach Sanitarium discarding a card swapped away into the library); a trade
                // with another zone waits until the effect is over (the moved card's own reveal then trades it)
                identity(r.getId(), r.getOracleId(), sync, true);
                Card now = session.cardOf(r.getId());
                if (now != null && !r.getOracleId().isEmpty() && !r.getOracleId().equals(keys.oracleId(now))) {
                    continue;
                }
                it.remove();
            } else {
                it.remove();
                identity(r.getId(), r.getOracleId(), sync);
            }
            Card c = session.cardOf(r.getId());
            // the other seat's card the real game showed the viewer (an opening-hand reveal the shadow did not make);
            // the viewer's own cards it sees anyway (marking them ahead would only drop the shadow's own reveal)
            if (r.getRevealedToSeatsList().contains(viewer) && c != null
                    && game.getRegisteredPlayers().indexOf(c.getOwner()) != viewer) {
                session.markSeen(r.getId());
            }
        }
    }

    /**
     * Recovery after a critical mismatch at {@code real}: ① the turn again from its memento, ② a rebuild from the
     * real turn-start snapshot, ③ (returns) the rest of the turn without search.
     */
    private void escalate(DecisionRequest real, String cause) {
        int turnNow = game.getPhaseHandler().getTurn();
        if (turnNow != stageTurn) {
            stage = 0;
            stageTurn = turnNow;
        }
        String where = "decision " + real.getDecisionId();
        if (stage == 0) {
            stage = 1;
            result.recoveries1++;
            stageCause = cause;
            throw new Unwind("recovery 1 at " + where, Unwind.Kind.RESTORE);
        } else if (stage == 1) {
            stage = 2;
            result.recoveries2++;
            result.recovery1Failed.merge(kind(cause), 1, Integer::sum);
            throw new Unwind("recovery 2 at " + where, Unwind.Kind.RESTORE);
        }
        stage = 3;
        result.recoveries3++;
        result.recovery2Failed.merge(kind(cause), 1, Integer::sum);
        skipCause = "recovery 2 did not hold: " + kind(cause) + rebuildGaps();
        sample(result.samples, "search skipped for the rest of turn " + real.getObservation().getGame().getTurn() + ": " + cause);
    }

    /**
     * Recovery after the engine refused the other seat's recorded answer (the shadow cannot go on as recorded): ① and ②
     * as for a critical mismatch at a decision; ③ gives up the rest of the turn (the shadow cannot play past it) and
     * tracking resumes from the real snapshot of the next turn.
     */
    private void escalateReplay(String cause) {
        int turnNow = game.getPhaseHandler().getTurn();
        if (turnNow != stageTurn) {
            stage = 0;
            stageTurn = turnNow;
        }
        String where = "turn " + turnNow + " " + game.getPhaseHandler().getPhase();
        sample(result.samples, where + ": " + cause);
        if (stage == 0) {
            stage = 1;
            result.recoveries1++;
            stageCause = cause;
            throw new Unwind("recovery 1 at " + where, Unwind.Kind.RESTORE);
        } else if (stage == 1) {
            stage = 2;
            result.recoveries2++;
            result.recovery1Failed.merge(kind(cause), 1, Integer::sum);
            throw new Unwind("recovery 2 at " + where, Unwind.Kind.RESTORE);
        }
        stage = 3;
        result.recoveries3++;
        result.recovery2Failed.merge(kind(cause), 1, Integer::sum);
        throw new Unwind(cause, Unwind.Kind.NEXT_TURN, turnNow);
    }

    /** Live mode: the last real event taken into the other seat's record and the shuffle list. */
    private long ingestedSeq;

    /** Live mode: the real events that came in since the last look join the other seat's record and the shuffles. */
    private void extendRecord() {
        if (rec.events.isEmpty()) {
            return;
        }
        for (Event e : rec.events.tailMap(ingestedSeq, false).values()) {
            if (e.getBodyCase() == Event.BodyCase.LIBRARY_SHUFFLED) {
                realShuffles.computeIfAbsent(e.getLibraryShuffled().getSeat(), k -> new ArrayList<>()).add(e.getSeq());
            }
            if (answerBearing(e, opponent)) {
                opponentRecord.add(e);
            }
        }
        ingestedSeq = Math.max(ingestedSeq, rec.events.lastKey());
    }

    /**
     * Live mode, after an answer went to the real game and the next request (or the end) came in: the new events join
     * the record, and what the real stream shows up to the next request is taken (draws on top, identities shown).
     */
    private void afterAnswer(DecisionRequest real) {
        extendRecord();
        for (Player p : game.getRegisteredPlayers()) {
            departuresOnTop(game.getRegisteredPlayers().indexOf(p), real.getAppliedSeq());
        }
    }

    /** The sequence number the shadow's stream has reached. */
    private long lastSeq() {
        return lastShadowSeq;
    }

    private static boolean sameBody(Event a, Event b) {
        return a.toBuilder().clearSeq().clearTurn().clearStep().build().equals(b.toBuilder().clearSeq().clearTurn().clearStep().build());
    }

    /** Diagnostic: the first turn whose events differ in number by kind between the real and the shadow stream. */
    private void eventCounts(long fromSeq) {
        Map<Integer, Map<String, Integer>> real = new TreeMap<>(), shadow = new TreeMap<>();
        for (Event e : rec.events.tailMap(fromSeq, false).values()) {
            real.computeIfAbsent(e.getTurn(), k -> new TreeMap<>()).merge(e.getBodyCase().name(), 1, Integer::sum);
        }
        for (Event e : shadowEvents) {
            shadow.computeIfAbsent(e.getTurn(), k -> new TreeMap<>()).merge(e.getBodyCase().name(), 1, Integer::sum);
        }
        for (int turn : real.keySet()) {
            Map<String, Integer> a = real.get(turn), b = shadow.getOrDefault(turn, Map.of());
            if (!a.equals(b)) {
                Map<String, Integer> d = new TreeMap<>();
                a.forEach((k, n) -> d.merge(k, n, Integer::sum));
                b.forEach((k, n) -> d.merge(k, -n, Integer::sum));
                d.values().removeIf(n -> n == 0);
                sample(result.eventSamples, "turn " + turn + " event counts real-shadow: " + d);
                return;
            }
        }
    }

    /** Self-check: the shadow's libraries are in the recorded order. */
    private void checkLibraries(PrivilegedRecord hidden, String where) {
        for (LibraryOrder lib : hidden.getPrivileged().getLibrariesList()) {
            Player owner = game.getRegisteredPlayers().get(lib.getSeat());
            List<Long> shadow = new ArrayList<>();
            for (Card c : owner.getCardsIn(ZoneType.Library)) {
                shadow.add(session.idOf(c));
            }
            if (!shadow.equals(lib.getIdsList())) {
                sample(result.samples, where + ": library of seat " + lib.getSeat() + " real=" + lib.getIdsList()
                    + " shadow=" + shadow);
            }
        }
    }

    private int libraryCorrections;

    /** The libraries in the order the hidden-state record of decision {@code decisionId} gives; 1 if one changed. */
    private int syncLibraries(long decisionId) {
        PrivilegedRecord p = null;
        for (PrivilegedRecord r : rec.privileged) {
            if (r.getDecisionId() == decisionId) {
                p = r;
            }
        }
        return syncLibraries(p, "decision " + decisionId);
    }

    private int syncLibraries(PrivilegedRecord p, String where) {
        if (p == null) {
            return 0;
        }
        int changed = 0;
        for (LibraryOrder lib : p.getPrivileged().getLibrariesList()) {
            Player owner = game.getRegisteredPlayers().get(lib.getSeat());
            List<Card> now = new ArrayList<>();
            owner.getCardsIn(ZoneType.Library).forEach(now::add);
            List<Card> order = new ArrayList<>();
            for (long cid : lib.getIdsList()) {
                Card c = session.cardOf(cid);
                if (c == null || !now.contains(c)) {
                    sample(result.samples, where + ": library card " + cid + " of seat " + lib.getSeat()
                        + " is not in the shadow's library");
                    return changed;
                }
                order.add(c);
            }
            if (order.size() != now.size()) {
                sample(result.samples, where + ": library of seat " + lib.getSeat() + " has " + now.size()
                    + " cards in the shadow, " + order.size() + " in the real game");
            } else if (!order.equals(now)) {
                owner.getZone(ZoneType.Library).setCards(order);
                changed = 1;
            }
        }
        return changed;
    }

    /** Per seat, the real shuffle chosen for the shadow's shuffle under way (its IDs came from it), until its event. */
    private final Map<Integer, Long> plannedShuffle = new java.util.HashMap<>();

    /**
     * The real shuffle the shadow's {@code k}-th shuffle of a seat's library is (-1: none). Verification 1: the k-th
     * real one (event numbers may have drifted). Verification 2: the real shuffle of this library nearest to this point
     * (the k-th one is off when the shadow shuffled a different number of times, e.g. in mulligans); each real shuffle
     * is used once: two shadow shuffles close together (two fetch lands) are both nearest to the first real one
     * otherwise, and the cards taken after the second never go on top. The index of the last one used is kept beside
     * the counts (saved with the turn-start state).
     */
    private long chooseRealShuffle(int seat, long atSeq, int k) {
        List<Long> realSeqs = realShuffles.getOrDefault(seat, List.of());
        if (beliefSamples) {
            if (realSeqs.isEmpty()) {
                return -1;
            }
            int from = shuffles.getOrDefault(SHUFFLE_USED_KEY + seat, -1) + 1;
            int near = from < realSeqs.size() ? from : 0;
            for (int i = near; i < realSeqs.size(); i++) {
                if (Math.abs(realSeqs.get(i) - atSeq) < Math.abs(realSeqs.get(near) - atSeq)) {
                    near = i;
                }
            }
            return realSeqs.get(near);
        }
        return k < realSeqs.size() ? realSeqs.get(k) : -1;
    }

    /**
     * Protocol 26: the shadow's session re-issues a shuffled library's IDs as the real game did. The real shuffle is
     * chosen here, before the shadow's event (its number is not known yet: the last one plus one stands in), and kept
     * for that event. With the hidden state at hand (verification 1), each new ID's identity goes with it.
     */
    private ForgeGameSession.ShufflePlan recordedShuffle(int seat) {
        if (live != null) {
            extendRecord();
        }
        int k = shuffles.getOrDefault(seat, 0);
        long realSeq = chooseRealShuffle(seat, lastShadowSeq + 1, k);
        if (realSeq < 0) {
            return null;
        }
        Event real = rec.events.get(realSeq);
        if (real == null || real.getBodyCase() != Event.BodyCase.LIBRARY_SHUFFLED) {
            return null;
        }
        plannedShuffle.put(seat, realSeq);
        Map<Long, Integer> rank = new java.util.HashMap<>();
        if (!beliefSamples) {
            PrivilegedRecord p = rec.privilegedAt(realSeq); // recorded right after the shuffle, with the new IDs
            if (p != null) {
                List<Long> created = p.getPrivileged().getCreationOrderList();
                for (int i = 0; i < created.size(); i++) {
                    rank.putIfAbsent(created.get(i), i);
                }
            }
        }
        return new ForgeGameSession.ShufflePlan(real.getLibraryShuffled(), rank);
    }

    /** Verification ①: after a shuffle, the shadow library takes the real order (from the privileged record). */
    private void reorderLibrary(int seat, long seq) {
        PrivilegedRecord p = rec.privilegedAt(seq);
        if (p == null) {
            sample(result.samples, "shuffle at seq " + seq + ": no hidden state recorded");
            return;
        }
        for (LibraryOrder lib : p.getPrivileged().getLibrariesList()) {
            if (lib.getSeat() != seat) {
                continue;
            }
            List<Card> order = new ArrayList<>();
            for (long id : lib.getIdsList()) {
                Card c = session.cardOf(id);
                if (c == null) {
                    sample(result.samples, "shuffle at seq " + seq + ": library card " + id + " unknown to the shadow");
                    return;
                }
                order.add(c);
            }
            Player owner = game.getRegisteredPlayers().get(seat);
            owner.getZone(ZoneType.Library).setCards(order);
        }
    }

    // ---- the other seat's record ----

    private final class Replay implements ReplaySource {
        @Override
        public Event peek(int seat) {
            if (stop) {
                throw new Unwind("stopped", Unwind.Kind.END);
            }
            while (opponentIdx < opponentRecord.size() && opponentUsed.contains(opponentIdx)) {
                opponentIdx++;
            }
            if (opponentIdx >= opponentRecord.size() && opponentRecord.size() > 0 && rec.events.lastKey() <= lastSeq()
                    && (live == null || live.over())) {
                throw new Unwind("the record of the other seat has no more", Unwind.Kind.END);
            }
            Event next = opponentIdx < opponentRecord.size() ? opponentRecord.get(opponentIdx) : null;
            if (beliefSamples && next != null) {
                // the card a recorded cast or land play uses is the card the record names
                switch (next.getBodyCase()) {
                    case CAST_SPELL -> {
                        identity(next.getCastSpell().getCardId(), next.getCastSpell().getSpell().getCard().getOracleId());
                        costIdentities(next.getSeq(), next.getCastSpell().getCostIdsList());
                    }
                    case ACTIVATE_ABILITY -> costIdentities(next.getSeq(), next.getActivateAbility().getCostIdsList());
                    case PLAY_LAND -> identity(next.getPlayLand().getCardId(), next.getPlayLand().getLand().getOracleId());
                    default -> { }
                }
            }
            return next;
        }

        @Override
        public void consume(int seat) {
            peek(seat);
            opponentIdx++;
        }

        @Override
        public Event takeChoice(int seat, String method) {
            return takeChoice(seat, method, r -> true);
        }

        @Override
        public boolean hasChoice(int seat, String method) {
            peek(seat);
            for (int i = opponentIdx; i < opponentRecord.size(); i++) {
                Event e = opponentRecord.get(i);
                if (e.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                    return false; // the seat's next action ends the window
                }
                if (!opponentUsed.contains(i) && e.getResolutionChoice().getEnginePrompt().equals(method)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public Event takeChoice(int seat, String method, java.util.function.Predicate<magicdosa.protocol.v1.ResolutionChoice> fits) {
            peek(seat);
            for (int i = opponentIdx; i < opponentRecord.size(); i++) {
                Event e = opponentRecord.get(i);
                if (e.getBodyCase() != Event.BodyCase.RESOLUTION_CHOICE) {
                    return null; // the seat's next action ends the window
                }
                if (!opponentUsed.contains(i) && e.getResolutionChoice().getEnginePrompt().equals(method)
                        && fits.test(e.getResolutionChoice())) {
                    opponentUsed.add(i);
                    if (beliefSamples && game.getStack().isResolving()) {
                        for (var c : e.getResolutionChoice().getChosenList()) {
                            heldByEffect.add(c.getEntityId());
                        }
                    }
                    if (beliefSamples) {
                        // a chosen hidden card (discard, search) is the card its later move shows
                        for (var c : e.getResolutionChoice().getChosenList()) {
                            Card chosen = session.cardOf(c.getEntityId());
                            if (game.getStack().isResolving() && chosen != null && chosen.isInZone(ZoneType.Library)) {
                                // a card a dig looked at: the effect holds the looked cards, and a swap would put
                                // another card under the chosen ID; its reveal waits until the effect moved it
                                continue;
                            }
                            for (Event m : rec.events.tailMap(e.getSeq(), false).values()) {
                                if (m.getBodyCase() == Event.BodyCase.ZONE_MOVE && m.getZoneMove().getPrevId() == c.getEntityId()) {
                                    identity(c.getEntityId(), m.getZoneMove().getOracleId());
                                    break;
                                }
                            }
                        }
                    }
                    return e;
                }
            }
            return null;
        }

        @Override
        public boolean noRecordMeansNone() {
            return beliefSamples;
        }

        @Override
        public List<Long> libraryAfter(int seat, long seq) {
            if (beliefSamples) {
                // verification ②: the order the real stream later takes cards from the top is public (which
                // objects, not what they are); the rest is left to Forge AI's arrangement
                return departures(seat, seq);
            }
            // the next hidden-state record after the event, with the cards that left that library in between put
            // back in front, in the order they left (drawn, milled, ...)
            PrivilegedRecord next = null;
            for (PrivilegedRecord r : rec.privileged) {
                if (r.getSeq() >= seq) {
                    next = r;
                    break;
                }
            }
            if (next == null) {
                return List.of();
            }
            List<Long> lib = null;
            for (LibraryOrder l : next.getPrivileged().getLibrariesList()) {
                if (l.getSeat() == seat) {
                    lib = l.getIdsList();
                }
            }
            if (lib == null) {
                return List.of();
            }
            List<Long> out = new ArrayList<>();
            for (Event e : rec.events.subMap(seq, false, next.getSeq(), true).values()) {
                if (e.getBodyCase() == Event.BodyCase.ZONE_MOVE && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                        && e.getZoneMove().getOwnerSeat() == seat) {
                    out.add(e.getZoneMove().getPrevId());
                }
            }
            out.addAll(lib);
            return out;
        }

        @Override
        public void mismatch(int seat, String what) {
            if (result.replayMismatches.size() < 20) {
                result.replayMismatches.add("turn " + game.getPhaseHandler().getTurn() + " "
                    + game.getPhaseHandler().getPhase() + ": " + what);
            }
        }

        @Override
        public void refused(int seat, String what) {
            mismatch(seat, what);
            escalateReplay("other seat's replay refused: " + what);
        }

        @Override
        public List<String> castOptionalCosts(int seat, Event cast) {
            long spell = cast.getCastSpell().getSpellId();
            List<DecisionRequest> after = new ArrayList<>();
            for (GameRecord.Decision d : rec.decisions) {
                if (d.record().getRequest().getAppliedSeq() >= cast.getSeq()) {
                    after.add(d.record().getRequest());
                }
            }
            if (live != null && live.pending() != null) {
                after.add(live.pending());
            }
            for (DecisionRequest q : after) {
                for (var item : q.getObservation().getStackList()) {
                    if (item.getId() == spell) {
                        return item.getOptionalCostsList();
                    }
                }
            }
            return null;
        }

        @Override
        public void cannotApply(int seat, String what) {
            mismatch(seat, what);
            escalateReplay("other seat's replay cannot apply: " + what);
        }
    }

    private static String text(Message m) {
        if (m == null) {
            return "none";
        }
        String s = com.google.protobuf.TextFormat.shortDebugString(m);
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
