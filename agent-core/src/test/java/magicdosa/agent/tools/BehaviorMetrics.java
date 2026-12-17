package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.KillCheckOutcome;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.SearchAlgorithm;
import magicdosa.protocol.v1.Zone;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Behaviour metrics over game logs (2026-11-28 user directive: monitoring). <b>Observation only: never a training
 * signal or reward.</b> Every metric is judged on information the deciding seat had (its own request: public state
 * plus its own hand), never on privileged records. All definitions live here and in docs/behavior-metrics.md.
 *
 * <pre>BehaviorMetrics --label NAME [--cards DIR] [--out table.md] &lt;log dir or file&gt;...</pre>
 *
 * Per agent seat and game, grouped by matchup (own deck vs opponent deck) and seat mode:
 * <ol>
 *   <li>Confirmed kill not closed: turns in which the seat's attack declaration got the kill checker's KILL verdict
 *       ({@code DecisionResponse.kill_check}, protocol 17+) and the seat did not win that turn. Older logs: n/a.</li>
 *   <li>Free damage missed: the seat's attack declarations with at least one attack candidate while the opponent had no
 *       untapped creature on the battlefield (a potential blocker), where the seat declared no attacker. Declarations in
 *       a lost or crack-back position (the seat's search root value at most {@link #LOST}, or the opponent's creatures'
 *       power at least the seat's life) are counted apart (2026-12-13).</li>
 *   <li>Land not played: the seat's own turns in which a PRIORITY request offered a land play and the seat played no
 *       land that turn (the game's last turn left out: it did not end). A turn counts only if a land's front face was
 *       offered and not every such land was used from the hand by an ability of its own (channel, cycling) that turn:
 *       a modal double-faced spell's land back alone is not a land drop to miss (2026-12-13).</li>
 *   <li>Pass share: PRIORITY requests with a real alternative (a candidate other than pass and mana abilities) answered
 *       with pass.</li>
 *   <li>Game length in turns; and, in games where the seat's value reached 0.9 (search root value, or the value head
 *       for a network-alone seat when logged), the turns from the first such decision to the game's end.</li>
 * </ol>
 * Seat mode: "search" if any of the seat's steps ran search; else "network" if a step's prior was the learned policy
 * head (the network alone); else "random" if steps were decided without search on the uniform prior (the random
 * policy); else "delegated". The log header does not name the policy, so it is read from the steps.
 */
public final class BehaviorMetrics {
    public static final double CONFIDENT = 0.9;
    /** ②: a declaration at or below this search root value is in a lost position. */
    public static final double LOST = 0.05;

    /** Card facts from outside the log: whether a battlefield object is a creature; names and faces when known. */
    public interface Types {
        boolean isCreature(GameObject o);

        /** The card's name, or null when unknown. */
        default String name(String oracleId) {
            return null;
        }

        /** Face {@code face} (1 = front) of the card, or null when unknown. */
        default ManaWaste.Face face(String oracleId, int face) {
            return null;
        }
    }

    /** One group's counts (or one seat's in one game). */
    public static final class Tally {
        public int games;
        public int wins;
        public int timeLimit;           // games ended by the match clock (TIME), no winner (2026-12-17)
        public int timeLimitAhead;      // ... where the seat was ahead / behind by the seats' last values (MatchMetrics.lead)
        public int timeLimitBehind;
        public int killKnownGames;      // games whose log carries kill_check (protocol 17+)
        public int killTurns;
        public int killTurnsApproximate;
        public int killNotClosed;
        public int freeCombats;
        public int freeMissed;
        public int freeLostCombats;     // ② declarations in a lost or crack-back position, counted apart
        public int freeLostMissed;
        public int landTurns;
        public int landMissed;
        public int priorityChoices;
        public int passed;
        public int librarySearches;     // ⑨ a search of the own library for a card (a fetch land, a tutor) with cards offered
        public int librarySearchNothing; // ⑨ ... answered with nothing ("done", fail to find)
        public int winconKnownGames;    // ⑩ games whose seat's deck has a win-condition list
        public int winconPitches;       // ⑩ win-condition cards cast for an alternative cost (Solitude's evoke)
        public int winconLast;          // ⑩ ... while no other win condition remained available
        public int winconLastWon;       // ⑩ outcome of the game after each last-win-condition pitch
        public int winconLastDecked;
        public int winconLastLostOther;
        public int winconLastDraw;
        // ⑪–⑬ deck metrics (DeckMetrics, 2026-12-08)
        public int comboKnownGames, comboTurns, comboNotFinished, comboStarted, comboReturns, comboStopped, comboBombardment, comboLong, comboMaxReturns, comboTutorChances, comboTutorFetched, rakdosKnownGames, moonCasts, moonHarm, moonHarmWon, moonHarmLost, moonHarmDraw, lowLifePayments, lowLifePaid, lowLifeGames, lowLifeGamesLostByDamage;
        // ⑭ fetch colour (FetchColour, 2026-12-14)
        public int fetchChoices, fetchMisses, fetchGames, fetchMissGames, fetchScrewTurns, fetchScrewTurnsAfterMiss;
        public long turns;
        public int confidentGames;
        public long confidentTurnsToEnd;
        public int confidentWins;
        public final ManaWaste.Tally mana = new ManaWaste.Tally();

        void add(Tally o) {
            games += o.games;
            wins += o.wins;
            timeLimit += o.timeLimit;
            timeLimitAhead += o.timeLimitAhead;
            timeLimitBehind += o.timeLimitBehind;
            killKnownGames += o.killKnownGames;
            killTurns += o.killTurns;
            killTurnsApproximate += o.killTurnsApproximate;
            killNotClosed += o.killNotClosed;
            freeCombats += o.freeCombats;
            freeMissed += o.freeMissed;
            freeLostCombats += o.freeLostCombats;
            freeLostMissed += o.freeLostMissed;
            landTurns += o.landTurns;
            landMissed += o.landMissed;
            priorityChoices += o.priorityChoices;
            passed += o.passed;
            librarySearches += o.librarySearches;
            librarySearchNothing += o.librarySearchNothing;
            winconKnownGames += o.winconKnownGames;
            winconPitches += o.winconPitches;
            winconLast += o.winconLast;
            winconLastWon += o.winconLastWon;
            winconLastDecked += o.winconLastDecked;
            winconLastLostOther += o.winconLastLostOther;
            winconLastDraw += o.winconLastDraw;
            comboKnownGames += o.comboKnownGames;
            comboTurns += o.comboTurns;
            comboNotFinished += o.comboNotFinished;
            comboStarted += o.comboStarted;
            comboReturns += o.comboReturns;
            comboStopped += o.comboStopped;
            comboBombardment += o.comboBombardment;
            comboLong += o.comboLong;
            comboMaxReturns = Math.max(comboMaxReturns, o.comboMaxReturns);
            comboTutorChances += o.comboTutorChances;
            comboTutorFetched += o.comboTutorFetched;
            rakdosKnownGames += o.rakdosKnownGames;
            moonCasts += o.moonCasts;
            moonHarm += o.moonHarm;
            moonHarmWon += o.moonHarmWon;
            moonHarmLost += o.moonHarmLost;
            moonHarmDraw += o.moonHarmDraw;
            lowLifePayments += o.lowLifePayments;
            lowLifePaid += o.lowLifePaid;
            lowLifeGames += o.lowLifeGames;
            lowLifeGamesLostByDamage += o.lowLifeGamesLostByDamage;
            fetchChoices += o.fetchChoices;
            fetchMisses += o.fetchMisses;
            fetchGames += o.fetchGames;
            fetchMissGames += o.fetchMissGames;
            fetchScrewTurns += o.fetchScrewTurns;
            fetchScrewTurnsAfterMiss += o.fetchScrewTurnsAfterMiss;
            turns += o.turns;
            confidentGames += o.confidentGames;
            confidentTurnsToEnd += o.confidentTurnsToEnd;
            confidentWins += o.confidentWins;
            mana.add(o.mana);
        }
    }

    /** One agent seat's result in one game, with its mana burns (⑥) for case lists. */
    public record SeatResult(int seat, String matchup, String mode, Tally tally, List<ManaWaste.Burn> burns) {}

    /** The metrics of every agent seat in one game; empty when the game has no game-over record. */
    public static List<SeatResult> game(List<LogRecord> records, Types types) {
        LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst()
            .orElse(LogHeader.getDefaultInstance());
        GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst()
            .orElse(null);
        if (over == null) {
            return List.of();
        }
        Map<Integer, Set<Integer>> landPlays = new HashMap<>();   // seat -> turns with a land played
        for (LogRecord r : records) {
            if (r.hasEvent() && r.getEvent().hasPlayLand()) {
                landPlays.computeIfAbsent(r.getEvent().getPlayLand().getSeat(), k -> new HashSet<>())
                    .add(r.getEvent().getTurn());
            }
        }
        List<SeatResult> out = new ArrayList<>();
        for (int seat : h.getAgentSeatsList()) {
            Tally t = new Tally();
            t.games = 1;
            boolean won = over.hasWinnerSeat() && over.getWinnerSeat() == seat;
            t.wins = won ? 1 : 0;
            if (MatchMetrics.timeLimit(over.getReason())) {
                String lead = MatchMetrics.lead(MatchMetrics.lastValues(records), seat);
                t.timeLimit = 1;
                t.timeLimitAhead = lead.equals("ahead") ? 1 : 0;
                t.timeLimitBehind = lead.equals("behind") ? 1 : 0;
            }
            t.turns = over.getTurns();
            t.killKnownGames = h.getProtocolVersion() >= 17 ? 1 : 0;
            boolean searched = false;
            boolean learned = false;
            boolean uniform = false;
            boolean greedyOnly = true;
            Set<String> wincons = winConditions(deck(h, seat));
            t.winconKnownGames = wincons == null ? 0 : 1;
            Map<String, Integer> companions = wincons == null ? Map.of() : companions(records, seat);
            Set<Integer> killTurns = new HashSet<>();
            Set<Integer> killExact = new HashSet<>();
            Set<Integer> landOffered = new HashSet<>();
            Map<Integer, Set<Long>> frontLands = new HashMap<>();   // turn -> lands offered by their front face
            Map<Integer, Set<Long>> usedFromHand = new HashMap<>(); // turn -> of those, used by their own ability
            int confidentTurn = -1;
            for (LogRecord r : records) {
                if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat
                    || r.getDecision().getRequest().getDecisionId() == 0) {
                    continue;
                }
                DecisionRecord d = r.getDecision();
                DecisionRequest q = d.getRequest();
                int turn = q.getObservation().getGame().getTurn();
                for (DecisionStep st : d.getResponse().getStepsList()) {
                    searched |= st.getMethod().hasRan();
                    if (st.getMethod().hasRan() && !oneSimulationPerCandidate(st, q.getCandidatesCount())) {
                        greedyOnly = false;
                    }
                    learned |= st.getMethod().getPrior() == Prior.PRIOR_LEARNED_HEAD;
                    uniform |= st.getMethod().getPrior() == Prior.PRIOR_UNIFORM;
                    if (confidentTurn < 0 && (st.getMethod().hasRan() ? st.getMethod().getRan().getRootValue() >= CONFIDENT
                        : st.getDiagnostics().hasValue() && st.getDiagnostics().getValue() >= CONFIDENT)) {
                        confidentTurn = turn;
                    }
                }
                switch (q.getType()) {
                    case DECISION_TYPE_DECLARE_ATTACKERS -> {
                        if (d.getResponse().getKillCheck() == KillCheckOutcome.KILL_CHECK_OUTCOME_KILL) {
                            killTurns.add(turn);
                            if (!d.getResponse().getKillCheckApproximate()) {
                                killExact.add(turn);
                            }
                        }
                        boolean canAttack = q.getCandidatesList().stream().anyMatch(Candidate::hasAttack);
                        boolean blocker = q.getObservation().getObjectsList().stream().anyMatch(o ->
                            o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() != seat && !o.getTapped()
                                && types.isCreature(o));
                        if (canAttack && !blocker) {
                            boolean attacked = d.getAppliedList().stream()
                                .anyMatch(i -> i < q.getCandidatesCount() && q.getCandidates(i).hasAttack());
                            if (lostOrCrackBack(d, seat, types)) {
                                t.freeLostCombats++;
                                t.freeLostMissed += attacked ? 0 : 1;
                            } else {
                                t.freeCombats++;
                                t.freeMissed += attacked ? 0 : 1;
                            }
                        }
                    }
                    case DECISION_TYPE_PRIORITY -> {
                        if (wincons != null) {
                            for (int i : d.getAppliedList()) {
                                if (i >= q.getCandidatesCount() || !q.getCandidates(i).hasCastSpell()) {
                                    continue;
                                }
                                var cast = q.getCandidates(i).getCastSpell();
                                String name = types.name(cast.getSpell().getCard().getOracleId());
                                if (name == null || !wincons.contains(name) || !cast.getSpell().hasCastMethod()) {
                                    continue;
                                }
                                t.winconPitches++;
                                if (otherWinConditions(q.getObservation(), seat, cast.getCardId(), wincons, types, companions) == 0) {
                                    t.winconLast++;
                                    if (won) {
                                        t.winconLastWon++;
                                    } else if (!over.hasWinnerSeat() || over.getReason() == GameEndReason.GAME_END_REASON_DRAW) {
                                        t.winconLastDraw++;
                                    } else if (over.getReason() == GameEndReason.GAME_END_REASON_DECKED) {
                                        t.winconLastDecked++;
                                    } else {
                                        t.winconLastLostOther++;
                                    }
                                }
                            }
                        }
                        if (q.getObservation().getGame().getActiveSeat() == seat
                            && q.getCandidatesList().stream().anyMatch(Candidate::hasPlayLand)) {
                            landOffered.add(turn);
                            Set<Long> front = frontLands.computeIfAbsent(turn, k -> new HashSet<>());
                            for (Candidate c : q.getCandidatesList()) {
                                if (c.hasPlayLand() && c.getPlayLand().getLand().getFace() <= 1) {
                                    front.add(c.getPlayLand().getCardId());
                                }
                            }
                            for (int i : d.getAppliedList()) {
                                if (i < q.getCandidatesCount() && q.getCandidates(i).hasActivateAbility()
                                    && front.contains(q.getCandidates(i).getActivateAbility().getSourceId())) {
                                    usedFromHand.computeIfAbsent(turn, k -> new HashSet<>())
                                        .add(q.getCandidates(i).getActivateAbility().getSourceId());
                                }
                            }
                        }
                        boolean alternative = q.getCandidatesList().stream().anyMatch(c -> !c.hasPass()
                            && !(c.hasActivateAbility() && c.getActivateAbility().getManaAbility()));
                        if (alternative) {
                            t.priorityChoices++;
                            boolean pass = !d.getAppliedList().isEmpty() && d.getAppliedList().stream()
                                .allMatch(i -> i < q.getCandidatesCount() && q.getCandidates(i).hasPass());
                            if (pass) {
                                t.passed++;
                            }
                        }
                    }
                    case DECISION_TYPE_CHOOSE_CARDS -> {
                        // ⑨ (search-noise 2026-12-05): a fetch land's or tutor's search of the own library that offered
                        // cards and was answered with none (the engine's prompt names the library; metrics only)
                        if (q.getContext().getEnginePrompt().contains("from your library") && q.getCandidatesCount() > 0
                            && q.getConstraints().getMin() == 0) {
                            t.librarySearches++;
                            if (d.getAppliedList().isEmpty()) {
                                t.librarySearchNothing++;
                            }
                        }
                    }
                    default -> { }
                }
            }
            for (int turn : killTurns) {
                t.killTurns++;
                if (!(won && over.getTurns() == turn)) {
                    t.killNotClosed++;
                }
            }
            t.killTurnsApproximate = killTurns.size() - killExact.size();
            Set<Integer> played = landPlays.getOrDefault(seat, Set.of());
            for (int turn : landOffered) {
                Set<Long> front = frontLands.getOrDefault(turn, Set.of());
                if (front.isEmpty() || usedFromHand.getOrDefault(turn, Set.of()).containsAll(front)) {
                    continue; // no land drop to miss: a modal spell's land back only, or the land used for its ability
                }
                if (turn != over.getTurns()) {
                    t.landTurns++;
                    if (!played.contains(turn)) {
                        t.landMissed++;
                    }
                }
            }
            if (confidentTurn >= 0) {
                t.confidentGames = 1;
                t.confidentTurnsToEnd = over.getTurns() - confidentTurn;
                t.confidentWins = won ? 1 : 0;
            }
            String own = deck(h, seat);
            if (DeckMetrics.yawgmoth(own)) {
                DeckMetrics.yawgmoth(t, records, seat, over, types);
            }
            if (DeckMetrics.rakdos(own)) {
                DeckMetrics.bloodMoon(t, records, seat, over, types);
                DeckMetrics.lifePaid(t, records, seat, over, types);
            }
            FetchColour.seat(t, records, seat, types, h.getGameId());
            String opp = h.getPlayersList().stream().filter(p -> p.getSeat() != seat).map(p -> p.getDeckName())
                .findFirst().orElse("?");
            List<ManaWaste.Burn> burns = new ArrayList<>();
            t.mana.add(ManaWaste.seat(records, h, over, seat, types, burns));
            String mode = searched && greedyOnly ? "value-greedy" : mode(searched, learned, uniform);
            out.add(new SeatResult(seat, own + " vs " + opp, mode, t, burns));
        }
        return out;
    }

    /**
     * ⑩ Win conditions by deck (2026-12-08, user: "카히라가 소진된 상태에서 마지막 solitude를 피치스펠로 쓰면 실수"): the
     * cards a deck can win with (by name), keyed by the deck's name with everything but letters and digits dropped,
     * lower case (the log header names the deck by its .dck "Name", e.g. "Azorius Control (Kaheera)"). Azorius Control
     * wins only with Solitude and Kaheera, the Orphanguard, or by the opponent decking. Decks not listed show n/a.
     */
    static final Map<String, Set<String>> WIN_CONDITIONS = Map.of(
        "azoriuscontrolkaheera", Set.of("Solitude", "Kaheera, the Orphanguard"),
        "azoriouscontrol", Set.of("Solitude", "Kaheera, the Orphanguard"));

    public static Set<String> winConditions(String deck) {
        String key = deck.toLowerCase(Locale.ROOT).replaceAll("\\.dck$", "").replaceAll("[^a-z0-9]", "");
        return WIN_CONDITIONS.get(key);
    }

    /**
     * ⑩ The seat's companion cards (oracle id -> copies): the most copies it owned in the command zone at any of its
     * requests in the game. A companion joins the seat's cards when put into hand, so it can later be shuffled into
     * the library (Day's Undoing) though it is not in {@code current_deck}.
     */
    public static Map<String, Integer> companions(List<LogRecord> records, int seat) {
        Map<String, Integer> out = new HashMap<>();
        for (LogRecord r : records) {
            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat) {
                continue;
            }
            Map<String, Integer> here = new HashMap<>();
            for (GameObject o : r.getDecision().getRequest().getObservation().getObjectsList()) {
                if (o.getOwnerSeat() == seat && o.getZone() == Zone.ZONE_COMMAND && !o.getOracleId().isEmpty()) {
                    here.merge(o.getOracleId(), 1, Integer::sum);
                }
            }
            here.forEach((k, v) -> out.merge(k, v, Math::max));
        }
        return out;
    }

    /**
     * ⑩ The seat's win-condition cards still available besides the one it casts ({@code castId}), from its own request:
     * in hand, on the battlefield, in the command zone (a companion not yet put into hand), and in its library, counted
     * as its current deck ({@code MatchPlayer.current_deck}, the viewer's own 60) plus its companions ({@link
     * #companions}) minus the copies it owns in every zone but the library (hand, battlefield, graveyard, exile, stack,
     * command). A card it owns whose identity it cannot see is not
     * subtracted (none in practice: its own exiled and face-down cards are known to it).
     */
    public static int otherWinConditions(magicdosa.protocol.v1.Observation obs, int seat, long castId, Set<String> wincons,
                                  Types types, Map<String, Integer> companions) {
        Map<String, Integer> deckCount = new HashMap<>(companions);
        if (seat < obs.getMatch().getPlayersCount()) {
            for (var c : obs.getMatch().getPlayers(seat).getCurrentDeckList()) {
                deckCount.merge(c.getOracleId(), c.getCount(), Integer::sum);
            }
        }
        Map<String, Integer> outside = new HashMap<>();  // owned copies out of the library, by oracle id
        int available = 0;
        for (GameObject o : obs.getObjectsList()) {
            if (o.getOwnerSeat() != seat || o.getOracleId().isEmpty() || o.getId() == castId) {
                if (o.getId() == castId) {
                    outside.merge(o.getOracleId(), 1, Integer::sum);
                }
                continue;
            }
            String name = types.name(o.getOracleId());
            if (name == null || !wincons.contains(name) || o.getCopy()) {
                continue;
            }
            switch (o.getZone()) {
                case ZONE_HAND, ZONE_BATTLEFIELD, ZONE_COMMAND -> available++;
                default -> { }
            }
            if (o.getZone() != Zone.ZONE_OUTSIDE_GAME && o.getZone() != Zone.ZONE_LIBRARY) {
                outside.merge(o.getOracleId(), 1, Integer::sum);
            }
        }
        for (var e : deckCount.entrySet()) {
            String name = types.name(e.getKey());
            if (name != null && wincons.contains(name)) {
                available += Math.max(0, e.getValue() - outside.getOrDefault(e.getKey(), 0));
            }
        }
        return available;
    }

    /**
     * A search step of the one-step value-greedy policy (league mode value-greedy: UCB1, one simulation per candidate):
     * its budget equals the request's candidate count (or the step's, which can be smaller: later steps of a
     * multi-pick, merged identical candidates). A seat whose every searched step is one is reported as "value-greedy".
     */
    /**
     * ②: the declaring seat's search valued the root at most {@link #LOST}, or the opponent's creatures on the
     * battlefield (they untap for the crack-back) have at least the seat's life in power.
     */
    static boolean lostOrCrackBack(DecisionRecord d, int seat, Types types) {
        for (DecisionStep st : d.getResponse().getStepsList()) {
            if (st.getMethod().hasRan() && st.getMethod().getRan().getRootValue() <= LOST) {
                return true;
            }
        }
        var obs = d.getRequest().getObservation();
        if (seat >= obs.getPlayersCount()) {
            return false;
        }
        int life = obs.getPlayers(seat).getLife();
        int power = 0;
        for (var o : obs.getObjectsList()) {
            if (o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() != seat && o.hasPower() && types.isCreature(o)) {
                power += Math.max(0, o.getPower());
            }
        }
        return power >= life;
    }

    static boolean oneSimulationPerCandidate(DecisionStep st, int requestCandidates) {
        var ran = st.getMethod().getRan();
        return ran.getAlgorithm() != SearchAlgorithm.SEARCH_ALGORITHM_GUMBEL && ran.getBudget() > 0
            && (ran.getBudget() == requestCandidates || ran.getBudget() == st.getCandidatesCount());
    }

    static String mode(boolean searched, boolean learnedPrior, boolean uniformPrior) {
        return searched ? "search" : learnedPrior ? "network" : uniformPrior ? "random" : "delegated";
    }

    private static String deck(LogHeader h, int seat) {
        return h.getPlayersList().stream().filter(p -> p.getSeat() == seat).map(p -> p.getDeckName()).findFirst().orElse("?");
    }

    // --- table ----------------------------------------------------------------------------------------------------

    /** Markdown table: one row per (matchup, mode), then an "all" row per mode. */
    public static List<String> table(Map<String, Tally> groups) {
        List<String> out = new ArrayList<>();
        out.add("| matchup | mode | games | win % | ① kill not closed | ② free damage missed | ③ land not played"
            + " | ④ pass share | ⑤ mean turns | ⑤ turns from value ≥ 0.9 to end (games, won %)"
            + " | ⑥ mana burned / turn | ⑦ colour screw | ⑧ mana left (b)+(c) | ⑨ library search found nothing"
            + " | ⑩ last win condition pitched | ⑪ combo assembled, not finished | ⑫ Blood Moon self-harm"
            + " | ⑬ life paid when low | ⑭ fetch colour miss |");
        out.add("| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |");
        groups.forEach((key, t) -> out.add(row(key.split("\t")[0], key.split("\t")[1], t)));
        return out;
    }

    public static String row(String matchup, String mode, Tally t) {
        String kill = t.killKnownGames < t.games ? (t.killKnownGames == 0 ? "n/a (protocol < 17)" : "partial")
            : share(t.killNotClosed, t.killTurns) + (t.killTurnsApproximate > 0 ? " (approx " + t.killTurnsApproximate + ")" : "");
        String confident = t.confidentGames == 0 ? "-" : String.format(Locale.ROOT, "%.1f (%d, %.0f%%)",
            (double) t.confidentTurnsToEnd / t.confidentGames, t.confidentGames, 100.0 * t.confidentWins / t.confidentGames);
        return "| " + matchup + " | " + mode + " | " + t.games + " | "
            + String.format(Locale.ROOT, "%.1f", 100.0 * t.wins / Math.max(1, t.games))
            + (t.timeLimit == 0 ? "" : String.format(Locale.ROOT, " (time limit %d: ahead %d, behind %d)", t.timeLimit,
                t.timeLimitAhead, t.timeLimitBehind)) + " | " + kill + " | "
            + share(t.freeMissed, t.freeCombats) + (t.freeLostCombats == 0 ? "" : "; lost or crack-back "
                + share(t.freeLostMissed, t.freeLostCombats)) + " | " + share(t.landMissed, t.landTurns) + " | "
            + share(t.passed, t.priorityChoices) + " | "
            + String.format(Locale.ROOT, "%.1f", (double) t.turns / Math.max(1, t.games)) + " | " + confident + " | "
            + ManaWaste.burnedCell(t.mana, t.games, t.turns) + " | " + ManaWaste.screwCell(t.mana, t.games) + " | "
            + ManaWaste.leftCell(t.mana) + " | " + share(t.librarySearchNothing, t.librarySearches) + " | "
            + winconCell(t) + " | " + DeckMetrics.comboCell(t) + " | " + DeckMetrics.moonCell(t) + " | "
            + DeckMetrics.lifeCell(t) + " | " + FetchColour.cell(t) + " |";
    }

    /** ⑩: n/a without a win-condition list; else last pitches / pitches, then the games' outcomes after them. */
    static String winconCell(Tally t) {
        if (t.winconKnownGames == 0) {
            return "n/a (no win-condition list)";
        }
        String cell = share(t.winconLast, t.winconPitches);
        if (t.winconLast > 0) {
            cell += String.format(Locale.ROOT, "; after: won %d, lost decked %d, lost otherwise %d, draw %d",
                t.winconLastWon, t.winconLastDecked, t.winconLastLostOther, t.winconLastDraw);
        }
        return cell;
    }

    static String share(int k, int n) {
        return n == 0 ? "-" : String.format(Locale.ROOT, "%.1f%% (%d/%d)", 100.0 * k / n, k, n);
    }

    // --- card types from Forge's card scripts -----------------------------------------------------------------------

    /**
     * Creature by type line: tokens by their characteristics; cards by the Forge card script of their oracle id
     * (res/cardsfolder, read as text, no Forge start-up). Face-down objects and cards whose type is unknown count as
     * creatures (a possible blocker), so ② never counts a combat as free on missing data.
     */
    public static final class CardScripts implements Types {
        private final Path dir;
        private final Map<String, String> forgeName = new HashMap<>();          // oracle id -> Forge card name
        private final Map<Character, Map<String, List<ManaWaste.Face>>> byLetter = new HashMap<>(); // name -> faces

        public CardScripts(Path cardsfolder) {
            this.dir = cardsfolder;
            try (InputStream in = magicdosa.adapter.forge.CardKeys.class.getResourceAsStream("oracle-ids.tsv")) {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String l;
                while ((l = r.readLine()) != null) {
                    String[] f = l.split("\t");
                    if (!l.startsWith("#") && f.length >= 3 && f[0].equals("card")) {
                        forgeName.putIfAbsent(f[2], f[1]);
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean isCreature(GameObject o) {
            if (o.hasCharacteristics() && o.getCharacteristics().getTypesCount() > 0) {
                return o.getCharacteristics().getTypesList().contains("Creature");
            }
            if (o.getFaceDown() || o.getOracleId().isEmpty()) {
                return true;
            }
            ManaWaste.Face f = face(o.getOracleId(), o.getFace());
            return f == null || f.is("Creature");
        }

        @Override
        public String name(String oracleId) {
            return forgeName.get(oracleId);
        }

        /** Face {@code face} (1 = front; 0, unknown, falls back to the front) of the card's script. */
        @Override
        public ManaWaste.Face face(String oracleId, int face) {
            String name = forgeName.get(oracleId);
            List<ManaWaste.Face> faces = name == null ? null : scripts(name).get(name);
            if (faces == null || faces.isEmpty()) {
                return null;
            }
            return faces.get(face >= 1 && face <= faces.size() ? face - 1 : 0);
        }

        private Map<String, List<ManaWaste.Face>> scripts(String name) {
            char letter = Character.toLowerCase(name.charAt(0));
            return byLetter.computeIfAbsent(letter, c -> {
                Map<String, List<ManaWaste.Face>> m = new HashMap<>();
                Path sub = dir.resolve(String.valueOf(c));
                if (!Files.isDirectory(sub)) {
                    return m;
                }
                try (Stream<Path> files = Files.list(sub)) {
                    for (Path f : (Iterable<Path>) files::iterator) {
                        String n = null;
                        List<ManaWaste.Face> faces = new ArrayList<>();
                        String types = null;
                        String cost = null;
                        boolean flash = false;
                        StringBuilder produced = new StringBuilder();
                        for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                            if (l.startsWith("ALTERNATE")) {
                                faces.add(new ManaWaste.Face(types == null ? "" : types, cost, flash, produced.toString()));
                                types = null;
                                cost = null;
                                flash = false;
                                produced.setLength(0);
                            } else if (l.startsWith("A:AB$ Mana") && l.contains("Produced$")) {
                                // ⑭ a mana ability's colours ("Combo U R", "Any"); other "Produced$" lines are spells'
                                String v = l.substring(l.indexOf("Produced$") + 9);
                                produced.append(v.contains("|") ? v.substring(0, v.indexOf('|')) : v).append(' ');
                            } else if (n == null && l.startsWith("Name:")) {
                                n = l.substring(5).trim();
                            } else if (l.startsWith("Types:")) {
                                types = l.substring(6).trim();
                            } else if (l.startsWith("ManaCost:")) {
                                cost = l.substring(9).trim();
                            } else if (l.trim().equals("K:Flash")) {
                                flash = true;
                            }
                        }
                        faces.add(new ManaWaste.Face(types == null ? "" : types, cost, flash, produced.toString()));
                        if (n != null) {
                            m.putIfAbsent(n, faces);
                        }
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                return m;
            });
        }
    }

    // --- main -----------------------------------------------------------------------------------------------------

    /**
     * The HeadToHead side of a seat ({@code --sides}): logs are named {@code <prefix>-<match>-g<game>.pb.gz} and side A
     * sits in seat {@code match % 2} (HeadToHead.agentSeats); "?" for another name.
     */
    static String side(Path log, int seat) {
        return side(log, seat, false);
    }

    /**
     * As {@link #side(Path, int)}; with {@code fixedSeats} (HeadToHead's {@code -Dmagicdosa.h2hFixedSeats=true}, the
     * multi-deck self-play and handicap runs) side A sits in seat 0 in every match.
     */
    static String side(Path log, int seat, boolean fixedSeats) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("-(\\d+)-g\\d+\\.pb\\.gz$")
            .matcher(log.getFileName().toString());
        if (!m.find()) {
            return "?";
        }
        return (fixedSeats ? 0 : Integer.parseInt(m.group(1)) % 2) == seat ? "A" : "B";
    }

    /**
     * A log in the copy of a crashed or unfinished chunk ({@code c6.crashed.1}, {@code <run>.unfinished}): the chunk is
     * run again under its own name, so the games it finished come twice (audit-1214 L10: 223 games for 219).
     */
    static boolean crashedCopy(Path log) {
        for (Path part : log) {
            String s = part.toString();
            if (s.contains(".crashed.") || s.endsWith(".unfinished")) {
                return true;
            }
        }
        return false;
    }

    /** Logs in path order, those in crashed copies last: of two logs of one game the first is kept. */
    static List<Path> readingOrder(List<Path> logs) {
        return logs.stream().sorted(java.util.Comparator.comparing(BehaviorMetrics::crashedCopy)
            .thenComparing(java.util.Comparator.naturalOrder())).toList();
    }

    /** The game id of a log's header ("" without one). */
    static String gameId(List<LogRecord> records) {
        return records.stream().filter(LogRecord::hasHeader).map(r -> r.getHeader().getGameId()).findFirst().orElse("");
    }

    public static void main(String[] args) throws IOException {
        String label = "run";
        Path cards = Path.of("res/cardsfolder");
        Path out = null;
        Path casesOut = null;
        Path harmOut = null;
        int top = 10;
        boolean sides = false;
        boolean fixedSeats = false;
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--label" -> label = args[++i];
                case "--cards" -> cards = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--cases" -> casesOut = Path.of(args[++i]);
                case "--harm" -> harmOut = Path.of(args[++i]);
                case "--top" -> top = Integer.parseInt(args[++i]);
                case "--sides" -> sides = true;
                case "--fixed-seats" -> fixedSeats = true;
                default -> inputs.add(Path.of(args[i]));
            }
        }
        if (inputs.isEmpty() || !Files.isDirectory(cards)) {
            System.err.println("usage: BehaviorMetrics --label NAME [--cards res/cardsfolder] [--out table.md]"
                + " [--cases burns.md [--top N]] [--harm harm.md] [--sides [--fixed-seats]] <log dir or file>...");
            System.exit(2);
        }
        Types types = new CardScripts(cards);
        Map<String, Tally> groups = new TreeMap<>();
        Map<String, Tally> all = new TreeMap<>();
        Map<String, List<ManaWaste.Burn>> burns = new TreeMap<>();   // mode -> burns
        int logs = 0;
        int skipped = 0;
        int duplicates = 0;
        List<Path> files = new ArrayList<>();
        for (Path in : inputs) {
            try (Stream<Path> s = Files.isDirectory(in) ? Files.walk(in) : Stream.of(in)) {
                s.filter(p -> p.toString().endsWith(".pb.gz")).forEach(files::add);
            }
        }
        // one count per game id: a crashed chunk's finished games are in its copy and again in the rerun
        Set<String> games = new HashSet<>();
        for (Path f : readingOrder(files)) {
            List<LogRecord> records = LogText.read(f);
            String id = gameId(records);
            if (!id.isEmpty() && !games.add(id)) {
                duplicates++;
                continue;
            }
            List<SeatResult> seats = game(records, types);
            logs++;
            if (seats.isEmpty()) {
                skipped++;
            }
            for (SeatResult s : seats) {
                String mode = sides ? s.mode() + " side " + side(f, s.seat(), fixedSeats) : s.mode();
                groups.computeIfAbsent(s.matchup() + "\t" + mode, k -> new Tally()).add(s.tally());
                // per own deck, every opponent (2026-12-17): the deck is the seat's in this game's header
                groups.computeIfAbsent("deck: " + s.matchup().split(" vs ")[0] + "\t" + mode, k -> new Tally()).add(s.tally());
                all.computeIfAbsent("all\t" + mode, k -> new Tally()).add(s.tally());
                burns.computeIfAbsent(mode, k -> new ArrayList<>()).addAll(s.burns());
            }
        }
        groups.putAll(all);
        List<String> lines = new ArrayList<>();
        lines.add("## " + label);
        lines.add("");
        lines.add("Logs " + logs + " (" + skipped + " without a game-over record, left out"
            + (duplicates == 0 ? "" : "; " + duplicates + " more logs of a game already counted left out, the copy outside a crashed chunk kept")
            + "); inputs: " + inputs
            + ". Definitions: docs/behavior-metrics.md. Observation only, never a training signal.");
        lines.add("");
        lines.addAll(table(groups));
        if (out == null) {
            lines.forEach(System.out::println);
        } else {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.write(out, lines, StandardCharsets.UTF_8);
            lines.forEach(System.out::println);
        }
        if (harmOut != null) {
            List<String> c = new ArrayList<>();
            c.add("## " + label + ": mana burned (⑥) breakdown");
            c.add("");
            c.add("Definitions: docs/behavior-metrics.md (⑥ breakdown). Observation only.");
            for (var e : all.entrySet()) {
                String mode = e.getKey().split("\t")[1];
                c.add("");
                c.addAll(ManaWaste.harm(mode, e.getValue().mana, e.getValue().games, e.getValue().turns,
                    burns.getOrDefault(mode, List.of())));
            }
            Files.createDirectories(harmOut.toAbsolutePath().getParent());
            Files.write(harmOut, c, StandardCharsets.UTF_8);
        }
        if (casesOut != null) {
            List<String> c = new ArrayList<>();
            c.add("## " + label + ": largest mana burns (⑥)");
            c.add("");
            c.add("Most mana lost first, then most castable spells offered at the seat's last decision before the loss"
                + " (cast candidates plus potential casts). Hand as that decision showed it. Observation only.");
            for (var e : burns.entrySet()) {
                c.add("");
                c.add("### mode " + e.getKey() + " (" + e.getValue().size() + " burns)");
                c.add("");
                c.addAll(ManaWaste.cases(e.getValue(), top));
            }
            Files.createDirectories(casesOut.toAbsolutePath().getParent());
            Files.write(casesOut, c, StandardCharsets.UTF_8);
        }
    }
}
