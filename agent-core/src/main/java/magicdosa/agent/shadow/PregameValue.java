package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * Pregame decisions by the value network (2026-11-29 user directive item 4; design 학습·평가 "멀리건 계산"; switch
 * {@code -Dmagicdosa.pregame.valueNetwork=true}, default off: until the gen0 self-play the shadow's Forge AI keeps these
 * decisions). The leaf network's value head is the only network output read; no policy head, no search, no policy
 * target (the steps are recorded with a uniform prior and search skipped, cause VALUE_NETWORK).
 * <ul>
 *   <li><b>Every start position is valued the same way:</b> a MULLIGAN request (keep / mulligan candidates) on the
 *       request's own observation, edited: the seat's hand, cards put on the bottom (known library cards at the bottom,
 *       in the order chosen), hand and library sizes, mulligans taken, the starting seat. The deciding seat's P(win).</li>
 *   <li><b>Bottom cards:</b> every combination of the hand's cards of the size asked is valued; the best is chosen.</li>
 *   <li><b>Mulligan:</b> keep is valued as the hand now (Forge asks for the bottom cards right after each mulligan,
 *       so the hand is already reduced; an engine that asks after keeping gets the hand after its best bottom cards);
 *       mulligan is the next level's mean value of {@link MulliganTable} (2026-12-07: V(6), V(5), V(4) computed backwards
 *       once per seat and match, hands dealt from the seat's own 60; 2026-12-13: each level the mean keep value of the
 *       dealt hands after their best bottom cards, the same state as the keep value). Keep when keep &ge; mulligan; at
 *       four cards keep.</li>
 *   <li><b>Play or draw:</b> the mean value over {@link #SAMPLES} dealt hands (both seats get 7, the other seat's hidden),
 *       with the seat starting and with the other seat starting; the higher is chosen.</li>
 * </ul>
 * Samples come from the request's seed: the same request gives the same answer.
 */
public final class PregameValue {
    /** The switch (default off), read at each decision. */
    public static boolean on() {
        return Boolean.getBoolean("magicdosa.pregame.valueNetwork");
    }
    /** Hands dealt per estimate (mulligan, and each of play and draw). */
    static final int SAMPLES = Integer.getInteger("magicdosa.pregame.samples", 16);

    /**
     * Exploration mulligans (2026-12-08 user decision "모험적으로 멀리건 시키긴 해야겠다잉 10%"): the probability that a
     * MULLIGAN is answered with a mulligan whatever the values, {@code -Dmagicdosa.pregame.exploreMulligan}, default 0.
     * Self-play only: the league adds it to self-play runs and refuses it on gates, promotion, benchmark, acceptance and
     * the holdout. The bottom cards after it are chosen by the value head as always. Recorded as
     * MulliganValues.explored (shard mull_explored); that row's value target is left out of training.
     */
    static double exploreMulligan() {
        return Double.parseDouble(System.getProperty("magicdosa.pregame.exploreMulligan", "0"));
    }

    /** Whether this MULLIGAN explores: a draw from the decision seed, so the same seed explores the same way. */
    static boolean explore(DecisionRequest r) {
        double p = exploreMulligan();
        return p > 0 && new SplittableRandom(r.getSeed() ^ 0x6578706C6F72654DL).nextDouble() < p;
    }
    static final int HAND = 7;

    /**
     * Handicap measurement (2026-12-17, never training): mulligans this seat must take before it decides freely, from
     * Hello.forced_mulligans. A MULLIGAN with fewer taken is answered with a mulligan whatever the values, recorded like
     * an exploration mulligan (MulliganValues.explored: the row's value and policy targets are left out of training).
     */
    private int forced;

    void forcedMulligans(int n) {
        this.forced = n;
    }

    private final Evaluator net;
    /**
     * The seat's cards by oracle ID: their characteristics as an observation shows a known card (the shadow game's
     * cards, {@link #cardsOf}). A dealt hand's cards carry them and the library summary of a dealt or bottomed
     * position is computed with their types (2026-12-13, mulligan calibration review: before, a dealt card kept the
     * characteristics of the real hand card in its slot and every dealt position the real hand's library summary).
     * Empty: dealt cards go without characteristics and library summaries are left as they are.
     */
    private final Map<String, Characteristics> cards;
    /** What the decisions did, for the shadow's counts. */
    final Map<String, Integer> counts = new TreeMap<>();

    PregameValue(Evaluator net) {
        this(net, Map.of());
    }

    PregameValue(Evaluator net, Map<String, Characteristics> cards) {
        this.net = net;
        this.cards = cards;
    }

    /** The cards of {@code seat} in {@code game} (every zone) by oracle ID, with their characteristics. */
    static Map<String, Characteristics> cardsOf(forge.game.Game game, magicdosa.adapter.forge.ForgeGameSession session,
                                                int seat) {
        Map<String, Characteristics> out = new TreeMap<>();
        List<forge.game.player.Player> players = game.getRegisteredPlayers();
        if (session == null || seat < 0 || seat >= players.size()) {
            return out;
        }
        for (forge.game.card.Card c : players.get(seat).getAllCards()) {
            String oracle = session.oracleIdOf(c);
            if (oracle != null && !oracle.isEmpty() && !c.isToken()) {
                out.putIfAbsent(oracle, session.characteristicsOf(c));
            }
        }
        return out;
    }

    Map<String, Characteristics> cards() {
        return cards;
    }

    /** Whether the switch is on, a leaf network is loaded and this is a decision of the module. */
    static boolean applies(DecisionRequest r) {
        return on() && magicdosa.agent.model.LeafNetwork.get() != null
            && (r.getType() == DecisionType.DECISION_TYPE_MULLIGAN || r.getType() == DecisionType.DECISION_TYPE_BOTTOM_CARDS
                || r.getType() == DecisionType.DECISION_TYPE_PLAY_OR_DRAW);
    }

    static final magicdosa.protocol.v1.Method METHOD = magicdosa.protocol.v1.Method.newBuilder()
        .setPrior(magicdosa.protocol.v1.Prior.PRIOR_UNIFORM)
        .setSkipped(magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_VALUE_NETWORK).build();

    /**
     * The answer to a request the shadow filled with its derived fields (available mana, derived inputs; CombatFeatures
     * .attach), with those fields recorded on the answer as on every other answer path (CombatFeatures.record), so the
     * shard row (CombatFeatures.asEncoded of the logged engine request) is the input the values here were read from.
     * Before 2026-12-13 this path skipped the record: the pregame rows of the shards lacked the derived fields the live
     * keep value had (mulligan calibration review, recorded keep vs shard-row value correlation 0.58-0.84).
     */
    DecisionResponse answer(DecisionRequest r) {
        return magicdosa.agent.search.CombatFeatures.record(r, decide(r));
    }

    /** The answer, with one recorded step per choice. */
    DecisionResponse decide(DecisionRequest r) {
        SplittableRandom rng = new SplittableRandom(r.getSeed() ^ 0x6D756C6C6967616EL);
        int seat = r.getSeat();
        List<Integer> chosen;
        double value;
        switch (r.getType()) {
            case DECISION_TYPE_BOTTOM_CARDS -> {
                int k = r.getConstraints().getMin();
                List<Long> hand = new ArrayList<>();
                for (Candidate c : r.getCandidatesList()) {
                    hand.add(c.getCardId());
                }
                Best b = bestBottom(r, r.getObservation(), seat, hand, k);
                chosen = new ArrayList<>();
                for (long id : b.bottom) {
                    chosen.add(hand.indexOf(id));
                }
                value = b.value;
                count("pregame value: bottom " + k + " (" + b.tried + " combinations)");
            }
            case DECISION_TYPE_MULLIGAN -> {
                int m = mulligans(r.getObservation(), seat);
                List<Long> hand = handIds(r.getObservation(), seat);
                // Forge asks for the bottom cards right after each mulligan, before asking keep again: the hand may be
                // reduced already; any cards still to be bottomed when keeping are chosen the best way
                int owed = Math.max(0, hand.size() - (HAND - m));
                double keep = bestBottom(r, r.getObservation(), seat, hand, owed).value;
                // the mulligan's value: the per-match mean of the next level (MulliganTable, 2026-12-07), computed
                // once per seat, match and key; at four cards the seat keeps
                MulliganTable.Values t = MulliganTable.values(this, magicdosa.agent.model.LeafNetwork.fileName() + "@"
                    + magicdosa.agent.model.LeafNetwork.sha256(), r);
                // the library summary computed here for dealt and bottomed positions, checked on the real one
                Observation again = library(r.getObservation(), seat, cards);
                if (again != r.getObservation()) {
                    count("pregame value: library summary " + (again.equals(r.getObservation()) ? "agrees" : "differs"));
                }
                double mull = t.mulligan(m);
                boolean keepIt = Double.isNaN(mull) || keep >= mull;
                // exploration mulligan (2026-12-08 user decision, self-play only): with probability EXPLORE, drawn
                // from the decision seed, the seat takes the mulligan whatever the values (not at four cards)
                boolean explored = !Double.isNaN(mull) && explore(r);
                if (explored) {
                    keepIt = false;
                    count("pregame value: exploration mulligan");
                }
                if (m < forced) {
                    // handicap: the mulligan is owed (also at four cards, where the table keeps)
                    keepIt = false;
                    explored = true;
                    count("pregame value: forced mulligan");
                }
                chosen = List.of(index(r, keepIt));
                value = keepIt || Double.isNaN(mull) ? keep : mull;
                mulliganValues = magicdosa.protocol.v1.MulliganValues.newBuilder().setKeep((float) keep)
                    .setV6((float) t.v6()).setV5((float) t.v5()).setV4((float) t.v4()).setHands6(t.hands6())
                    .setHands5(t.hands5()).setHands4(t.hands4()).setCached(t.cached()).setEvaluations(t.evaluations())
                    .setExplored(explored).build();
                count("pregame value: mulligan table " + (t.cached() ? "reused" : "computed"));
                count("pregame value: mulligan " + m + " -> " + (keepIt ? "keep" : "mulligan"));
            }
            case DECISION_TYPE_PLAY_OR_DRAW -> {
                int other = otherSeat(r.getObservation(), seat);
                double play = 0;
                double draw = 0;
                for (int i = 0; i < SAMPLES; i++) {
                    Observation dealt = dealBoth(r.getObservation(), seat, rng);
                    play += value(r, starting(dealt, seat));
                    draw += value(r, starting(dealt, other));
                }
                boolean p = play >= draw;
                chosen = List.of(index(r, p));
                value = (p ? play : draw) / SAMPLES;
                count("pregame value: " + (p ? "play" : "draw"));
            }
            default -> throw new IllegalArgumentException("not a pregame decision: " + r.getType());
        }
        DecisionResponse out = response(r, chosen, value);
        if (mulliganValues != null) {
            DecisionResponse.Builder b = out.toBuilder();
            for (int i = 0; i < b.getStepsCount(); i++) {
                b.setSteps(i, b.getSteps(i).toBuilder().setDiagnostics(b.getSteps(i).getDiagnostics().toBuilder()
                    .setMulligan(mulliganValues)));
            }
            out = b.build();
        }
        return out;
    }

    /** The last MULLIGAN decision's values (recorded on its steps' diagnostics), else null. */
    private magicdosa.protocol.v1.MulliganValues mulliganValues;

    private void count(String k) {
        counts.merge(k, 1, Integer::sum);
    }

    /** The keep/play candidate (true) or the mulligan/draw one (false). */
    private static int index(DecisionRequest r, boolean yes) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            Candidate c = r.getCandidates(i);
            if (c.hasKeep() && c.getKeep() == yes || c.hasPlay() && c.getPlay() == yes) {
                return i;
            }
        }
        throw new IllegalStateException(r.getType() + ": no candidate " + yes);
    }

    /** One step per pick, as the search records a multi-step selection; the steps' remaining candidates. */
    private static DecisionResponse response(DecisionRequest r, List<Integer> chosen, double value) {
        DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId())
            .addAllChosen(chosen);
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            remaining.add(i);
        }
        for (int pick : chosen) {
            magicdosa.protocol.v1.DecisionStep.Builder s = magicdosa.protocol.v1.DecisionStep.newBuilder()
                .setDecider(magicdosa.protocol.v1.Decider.DECIDER_MODEL).setMethod(METHOD)
                .setDiagnostics(magicdosa.protocol.v1.Diagnostics.newBuilder().setValue((float) value));
            for (int i : remaining) {
                s.addCandidates(magicdosa.protocol.v1.StepCandidate.newBuilder().setIndex(i));
            }
            s.setChosen(remaining.indexOf(pick));
            remaining.remove(Integer.valueOf(pick));
            out.addSteps(s);
        }
        return out.build();
    }

    /** The deciding seat's P(win) of a start position: a MULLIGAN request (keep / mulligan) on {@code o}. */
    double value(DecisionRequest r, Observation o) {
        DecisionRequest header = header(r, o);
        long t = magicdosa.agent.Timing.start(); // measurement only
        double v = net.evaluate(header).value();
        magicdosa.agent.Timing.addHistogram("pregame.value", t);
        return v;
    }

    /**
     * The values of several start positions at once (MulliganTable): one batch for an evaluator that gives its inputs
     * (OnnxEvaluator), one call each otherwise.
     */
    List<Double> values(DecisionRequest r, List<Observation> positions) {
        List<DecisionRequest> headers = new ArrayList<>(positions.size());
        for (Observation o : positions) {
            headers.add(header(r, o));
        }
        return values(headers);
    }

    /** The values of several requests at once (all candidates of each, nothing chosen). */
    List<Double> values(List<DecisionRequest> headers) {
        List<magicdosa.agent.model.NetworkInput> inputs = new ArrayList<>(headers.size());
        for (DecisionRequest h : headers) {
            List<Integer> all = new ArrayList<>();
            for (int i = 0; i < h.getCandidatesCount(); i++) {
                all.add(i);
            }
            magicdosa.agent.model.NetworkInput x = net.input(h, all, List.of());
            if (x == null) {
                inputs = null;
                break;
            }
            inputs.add(x);
        }
        List<Double> out = new ArrayList<>(headers.size());
        if (inputs != null) {
            for (Evaluator.Evaluation e : net.evaluateBatch(inputs)) {
                out.add(e.value());
            }
        } else {
            for (DecisionRequest h : headers) {
                out.add(net.evaluate(h).value());
            }
        }
        return out;
    }

    /** A MULLIGAN request (keep / mulligan) on {@code o}: the start position the value head values. */
    static DecisionRequest header(DecisionRequest r, Observation o) {
        return DecisionRequest.newBuilder(r).setType(DecisionType.DECISION_TYPE_MULLIGAN)
            .clearCandidates().addCandidates(Candidate.newBuilder().setKeep(true))
            .addCandidates(Candidate.newBuilder().setKeep(false))
            .setConstraints(magicdosa.protocol.v1.SelectionConstraints.newBuilder().setMin(1).setMax(1))
            .setObservation(o).build();
    }

    /**
     * The decision state right after a mulligan, before its bottom cards (the 2026-12-07 user decision "그냥 2멀도 7장으로
     * 평가하면 안되나"): Forge's BOTTOM_CARDS request on {@code o} (seven cards in hand, {@code m} mulligans taken, the hand's
     * cards the candidates, m of them to pick). Its value includes the bottom, keep and further mulligan choices as the
     * network learned them from the request's outcome.
     */
    static DecisionRequest bottomState(DecisionRequest r, Observation o, int seat, int m) {
        DecisionRequest.Builder b = DecisionRequest.newBuilder(r).setType(DecisionType.DECISION_TYPE_BOTTOM_CARDS)
            .clearCandidates().setObservation(o)
            .setConstraints(magicdosa.protocol.v1.SelectionConstraints.newBuilder().setMin(m).setMax(m).setOrdered(true));
        for (long id : handIds(o, seat)) {
            b.addCandidates(Candidate.newBuilder().setCardId(id));
        }
        return b.build();
    }

    record Best(List<Long> bottom, double value, int tried) {
    }

    /** The best {@code k} of {@code hand} to put on the bottom (in hand order), by the value after it. */
    Best bestBottom(DecisionRequest r, Observation o, int seat, List<Long> hand, int k) {
        if (k <= 0) {
            return new Best(List.of(), value(r, o), 1);
        }
        int[] idx = new int[k];
        for (int i = 0; i < k; i++) {
            idx[i] = i;
        }
        List<Long> best = null;
        double bestValue = -1;
        int tried = 0;
        while (true) {
            List<Long> bottom = new ArrayList<>();
            for (int i : idx) {
                bottom.add(hand.get(i));
            }
            double v = value(r, bottomed(o, seat, bottom, cards));
            tried++;
            if (v > bestValue) {
                bestValue = v;
                best = bottom;
            }
            int i = k - 1;
            while (i >= 0 && idx[i] == hand.size() - k + i) {
                i--;
            }
            if (i < 0) {
                break;
            }
            idx[i]++;
            for (int j = i + 1; j < k; j++) {
                idx[j] = idx[j - 1] + 1;
            }
        }
        return new Best(best, bestValue, tried);
    }

    static int mulligans(Observation o, int seat) {
        for (PlayerState p : o.getPlayersList()) {
            if (p.getSeat() == seat) {
                return p.getMulligans();
            }
        }
        return 0;
    }

    static int otherSeat(Observation o, int seat) {
        for (PlayerState p : o.getPlayersList()) {
            if (p.getSeat() != seat) {
                return p.getSeat();
            }
        }
        throw new IllegalStateException("no other seat");
    }

    static List<Long> handIds(Observation o, int seat) {
        List<Long> out = new ArrayList<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() == seat) {
                out.add(g.getId());
            }
        }
        return out;
    }

    /**
     * {@code bottom} put on the seat's library bottom in that order (known to the seat), the sizes adjusted and the
     * library summary computed again ({@link #library}).
     */
    static Observation bottomed(Observation o, int seat, List<Long> bottom, Map<String, Characteristics> cards) {
        return library(bottomed(o, seat, bottom), seat, cards);
    }

    /** {@code bottom} put on the seat's library bottom in that order (known to the seat), the sizes adjusted. */
    static Observation bottomed(Observation o, int seat, List<Long> bottom) {
        Observation.Builder b = o.toBuilder();
        for (int i = 0; i < b.getObjectsCount(); i++) {
            GameObject g = b.getObjects(i);
            int at = bottom.indexOf(g.getId());
            if (at >= 0) {
                b.setObjects(i, g.toBuilder().setZone(Zone.ZONE_LIBRARY)
                    .setLibraryPosition(LibraryPosition.newBuilder().setFromBottom(bottom.size() - 1 - at)));
            }
        }
        return sizes(b, seat, -bottom.size(), bottom.size()).build();
    }

    private static Observation.Builder sizes(Observation.Builder b, int seat, int hand, int library) {
        for (int i = 0; i < b.getPlayersCount(); i++) {
            PlayerState p = b.getPlayers(i);
            if (p.getSeat() == seat) {
                b.setPlayers(i, p.toBuilder().setHandSize(p.getHandSize() + hand).setLibrarySize(p.getLibrarySize() + library));
            }
        }
        return b;
    }

    /** The seat's current 60 as oracle IDs, one per card. */
    static List<String> deck(Observation o, int seat) {
        List<String> out = new ArrayList<>();
        for (var mp : o.getMatch().getPlayersList()) {
            if (mp.getSeat() == seat) {
                for (CardCount c : mp.getCurrentDeckList()) {
                    for (int i = 0; i < c.getCount(); i++) {
                        out.add(c.getOracleId());
                    }
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("seat " + seat + ": no current deck in the observation");
        }
        return out;
    }

    /**
     * A new 7-card hand from the seat's 60, after {@code mulligans} mulligans: the seat's hand and library objects
     * become one hidden library, then 7 of those objects (the hand's own first) are the hand with dealt cards.
     */
    static Observation deal(Observation o, int seat, SplittableRandom rng, int mulligans) {
        return deal(o, seat, rng, mulligans, Map.of());
    }

    /** {@link #deal}, the dealt cards with their characteristics from {@code cards}, the library summary recomputed. */
    static Observation deal(Observation o, int seat, SplittableRandom rng, int mulligans, Map<String, Characteristics> cards) {
        List<String> dealt = deck(o, seat);
        shuffle(dealt, rng);
        Observation.Builder b = o.toBuilder();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < b.getObjectsCount(); i++) {
            GameObject g = b.getObjects(i);
            if (g.getOwnerSeat() == seat && (g.getZone() == Zone.ZONE_HAND || g.getZone() == Zone.ZONE_LIBRARY)) {
                b.setObjects(i, hidden(g, Zone.ZONE_LIBRARY));
                if (g.getZone() == Zone.ZONE_HAND) {
                    slots.add(0, i);
                } else {
                    slots.add(i);
                }
            }
        }
        int n = Math.min(HAND, slots.size());
        for (int k = 0; k < n; k++) {
            int i = slots.get(k);
            GameObject.Builder g = b.getObjects(i).toBuilder().setZone(Zone.ZONE_HAND).setOracleId(dealt.get(k)).setFace(1);
            Characteristics ch = cards.get(dealt.get(k));
            if (ch != null) {
                g.setCharacteristics(ch);
            }
            b.setObjects(i, g);
        }
        setPlayer(b, seat, n, slots.size() - n, mulligans);
        return library(b.build(), seat, cards);
    }

    /**
     * {@code o} with the seat's library summary (derived inputs, DerivedFeatures.library) computed from the position
     * itself: library size, lands (the 60's lands less those outside the library), and the chance the next draw is a
     * land (the cards whose place is known left out; a known top card decides it). Unchanged when {@code o} has no
     * library summary or a card's type is unknown (not in {@code cards}, or a hidden card outside the library).
     */
    static Observation library(Observation o, int seat, Map<String, Characteristics> cards) {
        if (cards.isEmpty() || !o.getDerivedInputs().hasMyLibrary()) {
            return o;
        }
        int lands = 0;
        for (String c : deck(o, seat)) {
            Characteristics ch = cards.get(c);
            if (ch == null) {
                return o;
            }
            lands += isLand(ch) ? 1 : 0;
        }
        int size = 0;
        int placed = 0;
        int placedLands = 0;
        Boolean top = null;
        for (GameObject g : o.getObjectsList()) {
            if (g.getOwnerSeat() != seat || g.getToken()) {
                continue;
            }
            boolean inLibrary = g.getZone() == Zone.ZONE_LIBRARY;
            Characteristics ch = g.getOracleId().isEmpty() ? null : cards.get(g.getOracleId());
            if (!inLibrary) {
                if (ch == null) {
                    return o;
                }
                lands -= isLand(ch) ? 1 : 0;
                continue;
            }
            size++;
            if (g.hasLibraryPosition()) {
                if (ch == null) {
                    return o;
                }
                placed++;
                placedLands += isLand(ch) ? 1 : 0;
                if (g.getLibraryPosition().hasFromTop() && g.getLibraryPosition().getFromTop() == 0) {
                    top = isLand(ch);
                }
            }
        }
        magicdosa.protocol.v1.LibrarySummary.Builder lib = magicdosa.protocol.v1.LibrarySummary.newBuilder().setCards(size)
            .setLands(lands).setNonlands(size - lands);
        if (size > 0) {
            if (top != null) {
                lib.setNextKnown(true).setLandNext(top ? 1f : 0f);
            } else {
                int pool = size - placed;
                lib.setLandNext(pool == 0 ? 0f : (float) (lands - placedLands) / pool);
            }
        }
        Observation.Builder b = o.toBuilder();
        b.getDerivedInputsBuilder().setMyLibrary(lib);
        return b.build();
    }

    private static boolean isLand(Characteristics ch) {
        return ch.getTypesList().contains("Land");
    }

    /** Both seats dealt 7 (the other seat's hidden) for a play-or-draw choice, before the game start. */
    static Observation dealBoth(Observation o, int seat, SplittableRandom rng) {
        Observation mine = deal(o, seat, rng, 0);
        int other = otherSeat(o, seat);
        Observation.Builder b = mine.toBuilder();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < b.getObjectsCount(); i++) {
            GameObject g = b.getObjects(i);
            if (g.getOwnerSeat() == other && (g.getZone() == Zone.ZONE_HAND || g.getZone() == Zone.ZONE_LIBRARY)) {
                slots.add(i);
            }
        }
        int n = Math.min(HAND, slots.size());
        for (int k = 0; k < slots.size(); k++) {
            int i = slots.get(k);
            b.setObjects(i, hidden(b.getObjects(i), k < n ? Zone.ZONE_HAND : Zone.ZONE_LIBRARY));
        }
        setPlayer(b, other, n, slots.size() - n, 0);
        return b.build();
    }

    static Observation starting(Observation o, int seat) {
        Observation.Builder b = o.toBuilder();
        b.getMatchBuilder().setStartingSeat(seat);
        return b.build();
    }

    private static GameObject hidden(GameObject g, Zone z) {
        return g.toBuilder().setZone(z).clearOracleId().setFace(0).clearLibraryPosition().clearPosition()
            .clearCharacteristics().build();
    }

    private static void setPlayer(Observation.Builder b, int seat, int hand, int library, int mulligans) {
        for (int i = 0; i < b.getPlayersCount(); i++) {
            PlayerState p = b.getPlayers(i);
            if (p.getSeat() == seat) {
                b.setPlayers(i, p.toBuilder().setHandSize(hand).setLibrarySize(library).setMulligans(mulligans));
            }
        }
    }

    private static void shuffle(List<String> cards, SplittableRandom rng) {
        for (int i = cards.size() - 1; i > 0; i--) {
            Collections.swap(cards, i, rng.nextInt(i + 1));
        }
    }
}
