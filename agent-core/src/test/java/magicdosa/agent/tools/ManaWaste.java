package magicdosa.agent.tools;

import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.ColorSetMana;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Mana-waste behaviour metrics (2026-11-30 user directive: agent-core chooses land taps itself, so watch per generation
 * whether it wastes mana). <b>Observation only: never a reward, training target or network input.</b> Judged on what the
 * seat's own stream and requests show (public state plus its own hand). Definitions: docs/behavior-metrics.md ⑥–⑧.
 * <ul>
 *   <li>⑥ Mana burned: mana that sat in the seat's pool and vanished when a step ended. The adapter logs the step-end
 *       clear as a {@code ManaSpent} right after the step's last priority pass, the next event being in a later step
 *       (it does not emit {@code ManaPoolEmptied} in practice); a {@code ManaPoolEmptied}, if present, burns what the
 *       tracked pool held. Persisting mana never counts.</li>
 *   <li>⑦ Colour screw (protocol 25+, {@code DecisionResponse.available_mana}): the seat's priority decisions in which a
 *       spell in hand that the timing allows was not castable, its mana value fit the available total but its colours
 *       did not fit the 31 colour-set amounts (Hall's condition).</li>
 *   <li>⑧ Mana left: the seat's own turns in which some request offered a castable spell (a cast candidate or a
 *       potential cast), with untapped lands at the turn's end (the seat's next turn-start snapshot, taken before the
 *       untap step of the opponent's turn). Split: (a) an instant-speed spell in hand and the seat cast a spell in the
 *       opponent's turn that followed; (b) one in hand but nothing cast then; (c) no instant-speed spell in hand.</li>
 * </ul>
 */
public final class ManaWaste {
    static final String COLORS = "WUBRGC";
    /** Land-count buckets (lower bounds): 0-1, 2-3, 4-5, 6+. */
    static final int[] LAND_BUCKETS = {0, 2, 4, 6};
    /** Game-turn buckets (lower bounds): 1-4, 5-8, 9-12, 13-16, 17+. */
    static final int[] TURN_BUCKETS = {1, 5, 9, 13, 17};

    static int bucket(int[] lower, int v) {
        int b = 0;
        while (b + 1 < lower.length && v >= lower[b + 1]) {
            b++;
        }
        return b;
    }

    static String bucketName(int[] lower, int b) {
        return b + 1 < lower.length ? lower[b] + "-" + (lower[b + 1] - 1) : lower[b] + "+";
    }

    /** One card face from the card scripts: type line, Forge mana cost ("1 R", "no cost"), flash. */
    public record Face(String types, String manaCost, boolean flash, String produced) {
        /** A face whose mana abilities are not known. */
        public Face(String types, String manaCost, boolean flash) {
            this(types, manaCost, flash, "");
        }

        /**
         * ⑭ The colours (of WUBRG) this face can make: its basic land types plus its scripts' {@code Produced$} values
         * ("Any" for all five).
         */
        String colours() {
            StringBuilder c = new StringBuilder();
            for (String t : List.of("Plains:W", "Island:U", "Swamp:B", "Mountain:R", "Forest:G")) {
                if (is(t.substring(0, t.indexOf(':')))) {
                    c.append(t.charAt(t.length() - 1));
                }
            }
            String p = produced == null ? "" : produced.contains("Any") ? "WUBRG" : produced;
            StringBuilder out = new StringBuilder();
            for (char x : "WUBRG".toCharArray()) {
                if (c.indexOf(String.valueOf(x)) >= 0 || p.indexOf(x) >= 0) {
                    out.append(x);
                }
            }
            return out.toString();
        }

        boolean is(String type) {
            return Set.of(types.split(" ")).contains(type);
        }

        boolean instantSpeed() {
            return !is("Land") && (is("Instant") || flash);
        }
    }

    /** Counts of one seat in one game, or of a group. */
    public static final class Tally {
        public long burned;
        public final long[] burnedByColor = new long[COLORS.length()];
        public int screwKnownGames;      // games whose log carries available_mana (protocol 25+)
        public int screwDecisions;
        public int screwed;
        public int leftTurns;            // own turns with a castable spell offered (turn end known)
        public long leftLands;           // untapped lands at those turns' ends
        public int leftHeld;             // (a)
        public int leftUnused;           // (b)
        public int leftNoInstant;        // (c)
        // ⑥ breakdowns (2026-11-30 follow-up): mana produced (ManaAdded into the seat's pool), and per game turn by the
        // seat's lands on the battlefield at that turn's start (LAND_BUCKETS) and by turn number (TURN_BUCKETS)
        public long produced;
        public final long[] turnsByLands = new long[LAND_BUCKETS.length];
        public final long[] burnedByLands = new long[LAND_BUCKETS.length];
        public final long[] producedByLands = new long[LAND_BUCKETS.length];
        public final long[] burnedByTurn = new long[TURN_BUCKETS.length];
        public final long[] producedByTurn = new long[TURN_BUCKETS.length];
        // harmful burns (Burn.harmful / harmfulStrict): mana and events
        public long harmful;
        public long harmfulStrict;
        public int harmfulEvents;
        public int harmfulStrictEvents;
        public int burnEvents;
        public final long[] harmfulByLands = new long[LAND_BUCKETS.length];

        void add(Tally o) {
            burned += o.burned;
            for (int i = 0; i < burnedByColor.length; i++) {
                burnedByColor[i] += o.burnedByColor[i];
            }
            screwKnownGames += o.screwKnownGames;
            screwDecisions += o.screwDecisions;
            screwed += o.screwed;
            leftTurns += o.leftTurns;
            leftLands += o.leftLands;
            leftHeld += o.leftHeld;
            leftUnused += o.leftUnused;
            leftNoInstant += o.leftNoInstant;
            produced += o.produced;
            for (int i = 0; i < LAND_BUCKETS.length; i++) {
                turnsByLands[i] += o.turnsByLands[i];
                burnedByLands[i] += o.burnedByLands[i];
                producedByLands[i] += o.producedByLands[i];
            }
            harmful += o.harmful;
            harmfulStrict += o.harmfulStrict;
            harmfulEvents += o.harmfulEvents;
            harmfulStrictEvents += o.harmfulStrictEvents;
            burnEvents += o.burnEvents;
            for (int i = 0; i < LAND_BUCKETS.length; i++) {
                harmfulByLands[i] += o.harmfulByLands[i];
            }
            for (int i = 0; i < TURN_BUCKETS.length; i++) {
                burnedByTurn[i] += o.burnedByTurn[i];
                producedByTurn[i] += o.producedByTurn[i];
            }
        }
    }

    /**
     * One burn: mana that vanished at a step's end. {@code decisionId} is the seat's last decision before it (0 if
     * none), {@code castable} the cast candidates plus potential casts of that decision, {@code castOffered} whether
     * it had a cast candidate (a spell payable from the pool that still held the lost mana), {@code castLater} whether
     * the seat cast a spell after the loss in the same turn.
     */
    public record Burn(String gameId, int seat, long decisionId, int turn, Step step, int amount, String mana,
                       String sources, String hand, int castable, boolean castOffered, boolean castLater,
                       List<Tap> taps) {
        /** Harmful: a spell was castable (cast candidate or potential cast) and nothing was cast later that turn. */
        public boolean harmful() {
            return castable > 0 && !castLater;
        }

        /** Harmful, strict: a spell payable from the pool with the lost mana in it, and nothing cast later that turn. */
        public boolean harmfulStrict() {
            return castOffered && !castLater;
        }
    }

    /**
     * A decision that made mana later burned: it chose a mana ability whose source made some of the lost mana, in the
     * same turn and step. {@code qGap} = Q(chosen) - Q(pass) from the step's candidate_stats (protocol 17+), null when
     * either Q is missing; visits are the root visit counts.
     */
    public record Tap(long decisionId, Double qGap, long visitsChosen, long visitsPass, long visitsTotal) {}

    /** The tap view of one decision, or null when it did not choose a mana ability of one of {@code sources}. */
    static Tap tap(DecisionRecord d, Set<Long> sources) {
        DecisionRequest q = d.getRequest();
        if (q.getType() != DecisionType.DECISION_TYPE_PRIORITY || d.getResponse().getStepsCount() == 0) {
            return null;
        }
        var st = d.getResponse().getSteps(0);
        int chosen = (int) st.getChosen();
        if (chosen >= st.getCandidatesCount() || !st.getCandidates(chosen).hasIndex()) {
            return null;
        }
        int ri = st.getCandidates(chosen).getIndex();
        if (ri >= q.getCandidatesCount() || !q.getCandidates(ri).hasActivateAbility()
            || !q.getCandidates(ri).getActivateAbility().getManaAbility()
            || !sources.contains(q.getCandidates(ri).getActivateAbility().getSourceId())) {
            return null;
        }
        int pass = -1;
        for (int i = 0; i < st.getCandidatesCount(); i++) {
            var c = st.getCandidates(i);
            if (c.hasIndex() && c.getIndex() < q.getCandidatesCount() && q.getCandidates(c.getIndex()).hasPass()) {
                pass = i;
            }
        }
        Double gap = null;
        long vc = 0;
        long vp = 0;
        long total = 0;
        if (st.getCandidateStatsCount() == st.getCandidatesCount() && pass >= 0) {
            var a = st.getCandidateStats(chosen);
            var b = st.getCandidateStats(pass);
            vc = a.getVisits();
            vp = b.getVisits();
            total = st.getCandidateStatsList().stream().mapToLong(x -> x.getVisits()).sum();
            if (a.hasMeanValue() && b.hasMeanValue()) {
                gap = (double) a.getMeanValue() - b.getMeanValue();
            }
        }
        return new Tap(q.getDecisionId(), gap, vc, vp, total);
    }

    /** The seat's lands on the battlefield in an observation. */
    static int lands(Observation o, int seat, BehaviorMetrics.Types cards) {
        int n = 0;
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == seat && isLand(g, cards)) {
                n++;
            }
        }
        return n;
    }

    private ManaWaste() {}

    /** ⑥–⑧ for one agent seat of one game; burns are appended to {@code burns}. */
    public static Tally seat(List<LogRecord> records, LogHeader h, GameOver over, int seat,
                             BehaviorMetrics.Types cards, List<Burn> burns) {
        Tally t = new Tally();
        Map<Long, String> oracle = new HashMap<>();
        Map<Integer, Observation> snapshots = new HashMap<>();   // turn -> seat's turn-start observation
        Set<Integer> offered = new HashSet<>();                  // own turns with a castable spell offered
        Set<Integer> castTurns = new HashSet<>();                // turns in which the seat cast a spell
        List<Event> events = new ArrayList<>();
        List<DecisionRecord> before = new ArrayList<>();         // the seat's last decision before each event
        List<DecisionRecord> decisions = new ArrayList<>();      // the seat's decisions in record order
        List<Integer> seen = new ArrayList<>();                  // decisions recorded before each event
        DecisionRecord last = null;
        boolean screwKnown = h.getProtocolVersion() >= 25;
        t.screwKnownGames = screwKnown ? 1 : 0;
        for (LogRecord r : records) {
            if (r.hasSnapshot() && r.getSnapshot().getSeat() == seat) {
                Observation o = r.getSnapshot().getObservation();
                snapshots.putIfAbsent(o.getGame().getTurn(), o);
                remember(o, oracle);
            } else if (r.hasDecision() && r.getDecision().getRequest().getSeat() == seat
                && r.getDecision().getRequest().getDecisionId() != 0) {
                DecisionRecord d = r.getDecision();
                DecisionRequest q = d.getRequest();
                Observation o = q.getObservation();
                remember(o, oracle);
                last = d;
                decisions.add(d);
                boolean cast = q.getCandidatesList().stream().anyMatch(Candidate::hasCastSpell);
                if (o.getGame().getActiveSeat() == seat && (cast || o.getPotentialCastsCount() > 0)) {
                    offered.add(o.getGame().getTurn());
                }
                if (screwKnown && q.getType() == DecisionType.DECISION_TYPE_PRIORITY && d.getResponse().hasAvailableMana()) {
                    t.screwDecisions++;
                    if (colourScrewed(q, d.getResponse().getAvailableMana(), seat, cards)) {
                        t.screwed++;
                    }
                }
            } else if (r.hasEvent() && r.getEvent().getViewerSeat() == seat) {
                Event e = r.getEvent();
                events.add(e);
                before.add(last);
                seen.add(decisions.size());
                if (e.hasZoneMove() && !e.getZoneMove().getOracleId().isEmpty()) {
                    oracle.put(e.getZoneMove().getId(), e.getZoneMove().getOracleId());
                }
                if (e.hasCastSpell() && e.getCastSpell().getSeat() == seat) {
                    castTurns.add(e.getTurn());
                }
            }
        }
        int first = burns.size();
        burns(events, before, decisions, seen, seat, h.getGameId(), oracle, cards, t, burns);
        Map<Integer, Integer> landBucket = new HashMap<>();     // turn -> land bucket at its start
        for (int turn = 1; turn <= over.getTurns(); turn++) {
            Observation o = snapshots.get(turn);
            if (o != null) {
                int b = bucket(LAND_BUCKETS, lands(o, seat, cards));
                landBucket.put(turn, b);
                t.turnsByLands[b]++;
            }
        }
        for (Event e : events) {
            if (e.hasManaAdded() && e.getManaAdded().getSeat() == seat) {
                int n = e.getManaAdded().getManaList().stream().mapToInt(PoolMana::getAmount).sum();
                t.produced += n;
                t.producedByTurn[bucket(TURN_BUCKETS, e.getTurn())] += n;
                Integer b = landBucket.get(e.getTurn());
                if (b != null) {
                    t.producedByLands[b] += n;
                }
            }
        }
        for (Burn b : burns.subList(first, burns.size())) {
            t.burnedByTurn[bucket(TURN_BUCKETS, b.turn())] += b.amount();
            Integer lb = landBucket.get(b.turn());
            if (lb != null) {
                t.burnedByLands[lb] += b.amount();
            }
            t.burnEvents++;
            if (b.harmful()) {
                t.harmful += b.amount();
                t.harmfulEvents++;
                if (lb != null) {
                    t.harmfulByLands[lb] += b.amount();
                }
            }
            if (b.harmfulStrict()) {
                t.harmfulStrict += b.amount();
                t.harmfulStrictEvents++;
            }
        }
        for (int turn : offered) {
            Observation end = snapshots.get(turn + 1);
            if (turn == over.getTurns() || end == null) {
                continue;
            }
            int lands = 0;
            boolean instant = false;
            for (GameObject o : end.getObjectsList()) {
                if (o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat && !o.getTapped()
                    && isLand(o, cards)) {
                    lands++;
                }
                if (o.getZone() == Zone.ZONE_HAND && o.getControllerSeat() == seat) {
                    Face f = face(o, cards);
                    instant |= f != null && f.instantSpeed();
                }
            }
            t.leftTurns++;
            t.leftLands += lands;
            if (lands > 0) {
                if (!instant) {
                    t.leftNoInstant++;
                } else if (castTurns.contains(turn + 1)) {
                    t.leftHeld++;
                } else {
                    t.leftUnused++;
                }
            }
        }
        return t;
    }

    private static void remember(Observation o, Map<Long, String> oracle) {
        for (GameObject g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty()) {
                oracle.put(g.getId(), g.getOracleId());
            }
        }
    }

    private static boolean mana(Event e) {
        return e.hasManaSpent() || e.hasManaAdded() || e.hasManaPoolEmptied();
    }

    /** ⑥: burns among the seat's own stream (see the class comment). */
    static void burns(List<Event> es, List<DecisionRecord> before, List<DecisionRecord> decisions, List<Integer> seen,
                      int seat, String gameId, Map<Long, String> oracle, BehaviorMetrics.Types cards, Tally t,
                      List<Burn> out) {
        List<PoolMana> pool = new ArrayList<>();
        for (int i = 0; i < es.size(); i++) {
            Event e = es.get(i);
            List<PoolMana> gone = null;
            if (e.hasManaAdded() && e.getManaAdded().getSeat() == seat) {
                pool.addAll(e.getManaAdded().getManaList());
            } else if (e.hasManaSpent() && e.getManaSpent().getSeat() == seat) {
                for (PoolMana m : e.getManaSpent().getManaList()) {
                    take(pool, m);
                }
                int j = i - 1;
                while (j >= 0 && mana(es.get(j))) {
                    j--;
                }
                int k = i + 1;
                while (k < es.size() && mana(es.get(k))) {
                    k++;
                }
                boolean afterPass = j >= 0 && es.get(j).hasPassPriority();
                boolean stepEnds = k >= es.size() || es.get(k).getTurn() != e.getTurn() || es.get(k).getStep() != e.getStep();
                if (afterPass && stepEnds) {
                    gone = e.getManaSpent().getManaList();
                }
            } else if (e.hasManaPoolEmptied() && e.getManaPoolEmptied().getSeat() == seat) {
                gone = pool.stream().filter(m -> !m.getPersists()).toList();
                pool.removeIf(m -> !m.getPersists());
            }
            if (gone == null) {
                continue;
            }
            int amount = 0;
            Map<String, Integer> byColor = new TreeMap<>((a, b) -> COLORS.indexOf(a) - COLORS.indexOf(b));
            Set<String> sources = new LinkedHashSet<>();
            Set<Long> sourceIds = new HashSet<>();
            for (PoolMana m : gone) {
                if (m.getPersists() || m.getAmount() == 0) {
                    continue;
                }
                sourceIds.add(m.getSourceId());
                amount += m.getAmount();
                byColor.merge(m.getColor(), m.getAmount(), Integer::sum);
                int c = COLORS.indexOf(m.getColor());
                if (c >= 0) {
                    t.burnedByColor[c] += m.getAmount();
                }
                String o = oracle.get(m.getSourceId());
                String name = o == null ? null : cards.name(o);
                sources.add(m.getSourceId() == 0 ? "-" : (name == null ? "#" : name + "#") + m.getSourceId());
            }
            if (amount == 0) {
                continue;
            }
            t.burned += amount;
            DecisionRecord d = before.get(i);
            List<Tap> taps = new ArrayList<>();
            for (int k = seen.get(i) - 1; k >= 0; k--) {
                var g = decisions.get(k).getRequest().getObservation().getGame();
                if (g.getTurn() != e.getTurn() || g.getStep() != e.getStep()) {
                    break;
                }
                Tap tp = tap(decisions.get(k), sourceIds);
                if (tp != null) {
                    taps.add(0, tp);
                }
            }
            String hand = "";
            int castable = 0;
            boolean offered = false;
            boolean later = false;
            for (int k = i + 1; k < es.size() && es.get(k).getTurn() == e.getTurn() && !later; k++) {
                later = es.get(k).hasCastSpell() && es.get(k).getCastSpell().getSeat() == seat;
            }
            if (d != null) {
                DecisionRequest q = d.getRequest();
                hand = q.getObservation().getObjectsList().stream()
                    .filter(o -> o.getZone() == Zone.ZONE_HAND && o.getControllerSeat() == seat)
                    .map(o -> name(o, cards)).collect(Collectors.joining(", "));
                long cast = q.getCandidatesList().stream().filter(Candidate::hasCastSpell).count();
                offered = cast > 0;
                castable = (int) cast + q.getObservation().getPotentialCastsCount();
            }
            out.add(new Burn(gameId, seat, d == null ? 0 : d.getRequest().getDecisionId(), e.getTurn(), e.getStep(),
                amount, byColor.entrySet().stream().map(x -> x.getValue() + x.getKey()).collect(Collectors.joining(" ")),
                String.join(", ", sources), hand, castable, offered, later, taps));
        }
    }

    private static void take(List<PoolMana> pool, PoolMana m) {
        int left = m.getAmount();
        for (int i = 0; i < pool.size() && left > 0; i++) {
            PoolMana p = pool.get(i);
            if (p.getColor().equals(m.getColor()) && (m.getSourceId() == 0 || p.getSourceId() == m.getSourceId())) {
                int n = Math.min(left, p.getAmount());
                left -= n;
                if (n == p.getAmount()) {
                    pool.remove(i--);
                } else {
                    pool.set(i, p.toBuilder().setAmount(p.getAmount() - n).build());
                }
            }
        }
    }

    // --- ⑦ colour screw -------------------------------------------------------------------------------------------

    /** A mana cost: generic plus coloured pips; null for costs ⑦ does not judge (hybrid, Phyrexian, snow, {C}). */
    record Cost(int generic, Map<Character, Integer> colored) {
        int manaValue() {
            return generic + colored.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    static Cost cost(String forge) {
        if (forge == null || forge.isBlank() || forge.startsWith("no cost")) {
            return null;
        }
        int generic = 0;
        Map<Character, Integer> colored = new TreeMap<>();
        for (String s : forge.trim().split("\\s+")) {
            if (s.matches("\\d+")) {
                generic += Integer.parseInt(s);
            } else if (s.equals("X") || s.equals("Y")) {
                // X = 0
            } else if (s.length() == 1 && "WUBRG".contains(s)) {
                colored.merge(s.charAt(0), 1, Integer::sum);
            } else {
                return null;
            }
        }
        return colored.isEmpty() ? null : new Cost(generic, colored);
    }

    /** Hall's condition over the 31 colour sets: can the available mana make this colour demand? */
    static boolean makeable(Map<Character, Integer> demand, AvailableMana a) {
        Map<String, Integer> amount = new HashMap<>();
        for (ColorSetMana c : a.getColorSetsList()) {
            amount.put(c.getColors(), c.getAmount());
        }
        String wubrg = "WUBRG";
        for (int mask = 1; mask < 32; mask++) {
            StringBuilder key = new StringBuilder();
            int need = 0;
            for (int b = 0; b < 5; b++) {
                if ((mask & (1 << b)) != 0) {
                    key.append(wubrg.charAt(b));
                    need += demand.getOrDefault(wubrg.charAt(b), 0);
                }
            }
            if (need > amount.getOrDefault(key.toString(), 0)) {
                return false;
            }
        }
        return true;
    }

    static boolean colourScrewed(DecisionRequest q, AvailableMana a, int seat, BehaviorMetrics.Types cards) {
        Observation o = q.getObservation();
        Set<Long> castable = new HashSet<>();
        for (Candidate c : q.getCandidatesList()) {
            if (c.hasCastSpell()) {
                castable.add(c.getCastSpell().getCardId());
            }
        }
        Step step = o.getGame().getStep();
        boolean sorcerySpeed = o.getGame().getActiveSeat() == seat && o.getStackCount() == 0
            && (step == Step.STEP_MAIN1 || step == Step.STEP_MAIN2);
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() != Zone.ZONE_HAND || g.getControllerSeat() != seat || castable.contains(g.getId())) {
                continue;
            }
            Face f = face(g, cards);
            if (f == null || f.is("Land") || !(sorcerySpeed || f.instantSpeed())) {
                continue;
            }
            Cost c = cost(f.manaCost());
            if (c != null && c.manaValue() <= a.getTotal() && !makeable(c.colored(), a)) {
                return true;
            }
        }
        return false;
    }

    // --- card lookups ---------------------------------------------------------------------------------------------

    static Face face(GameObject o, BehaviorMetrics.Types cards) {
        if (o.getOracleId().isEmpty() || o.getFaceDown()) {
            return null;
        }
        Face f = cards.face(o.getOracleId(), o.getFace());
        if (f == null && o.hasCharacteristics() && o.getCharacteristics().getTypesCount() > 0) {
            return new Face(String.join(" ", o.getCharacteristics().getTypesList()), null, false);
        }
        return f;
    }

    static boolean isLand(GameObject o, BehaviorMetrics.Types cards) {
        if (o.hasCharacteristics() && o.getCharacteristics().getTypesCount() > 0) {
            return o.getCharacteristics().getTypesList().contains("Land");
        }
        Face f = face(o, cards);
        return f != null && f.is("Land");
    }

    static String name(GameObject o, BehaviorMetrics.Types cards) {
        if (o.hasCharacteristics() && !o.getCharacteristics().getName().isEmpty()) {
            return o.getCharacteristics().getName();
        }
        String n = o.getOracleId().isEmpty() ? null : cards.name(o.getOracleId());
        return n == null ? "card#" + o.getId() : n;
    }

    // --- table cells ----------------------------------------------------------------------------------------------

    /** ⑥ cell: burned per turn (leading number), then per game and per game by colour. */
    static String burnedCell(Tally t, int games, long turns) {
        if (games == 0) {
            return "-";
        }
        StringBuilder colors = new StringBuilder();
        for (int i = 0; i < COLORS.length(); i++) {
            if (t.burnedByColor[i] > 0) {
                colors.append(colors.length() == 0 ? "; " : " ").append(COLORS.charAt(i))
                    .append(String.format(Locale.ROOT, " %.2f", (double) t.burnedByColor[i] / games));
            }
        }
        return String.format(Locale.ROOT, "%.3f (%.2f/game%s)", (double) t.burned / Math.max(1, turns),
            (double) t.burned / games, colors);
    }

    static String screwCell(Tally t, int games) {
        if (t.screwKnownGames < games) {
            return t.screwKnownGames == 0 ? "n/a (protocol < 25)" : "partial";
        }
        return BehaviorMetrics.share(t.screwed, t.screwDecisions);
    }

    /** ⑧ cell: (b)+(c) share of the counted turns (leading number), then each part and the mean lands left. */
    static String leftCell(Tally t) {
        if (t.leftTurns == 0) {
            return "-";
        }
        double n = t.leftTurns;
        return String.format(Locale.ROOT, "%.1f%% (b %.1f%%, c %.1f%%, a %.1f%% of %d turns; %.2f lands)",
            100.0 * (t.leftUnused + t.leftNoInstant) / n, 100.0 * t.leftUnused / n, 100.0 * t.leftNoInstant / n,
            100.0 * t.leftHeld / n, t.leftTurns, t.leftLands / n);
    }

    static String pct(long k, long n) {
        return n == 0 ? "-" : String.format(Locale.ROOT, "%.1f%% (%d/%d)", 100.0 * k / n, k, n);
    }

    /**
     * The ⑥ follow-up breakdown of one seat mode (2026-11-30): burn rate (burned / produced), and ⑥ per turn and burn
     * rate by the seat's lands at the turn's start and by turn number. Observation only.
     */
    static List<String> harm(String mode, Tally t, int games, long turns, List<Burn> burns) {
        List<String> out = new ArrayList<>();
        out.add("### mode " + mode + " (" + games + " seats, " + turns + " game turns)");
        out.add("");
        out.add("Burn rate (burned / produced): " + pct(t.burned, t.produced) + "; ⑥ per turn "
            + String.format(Locale.ROOT, "%.3f", (double) t.burned / Math.max(1, turns)) + "; produced per turn "
            + String.format(Locale.ROOT, "%.2f", (double) t.produced / Math.max(1, turns)) + ".");
        out.add("");
        out.add("Harmful (a spell castable at the last decision before the loss, nothing cast later that turn): "
            + pct(t.harmful, t.burned) + " of burned mana, " + pct(t.harmfulEvents, t.burnEvents) + " of losses, "
            + String.format(Locale.ROOT, "%.3f", (double) t.harmful / Math.max(1, turns)) + " per turn. Strict (a cast "
            + "candidate, payable from the pool with the lost mana): " + pct(t.harmfulStrict, t.burned) + " of burned mana, "
            + String.format(Locale.ROOT, "%.3f", (double) t.harmfulStrict / Math.max(1, turns)) + " per turn.");
        out.add("");
        out.add("| lands at turn start | turns | produced / turn | ⑥ burned / turn | burn rate | harmful / turn |");
        out.add("| --- | ---: | ---: | ---: | ---: | ---: |");
        for (int i = 0; i < LAND_BUCKETS.length; i++) {
            long n = t.turnsByLands[i];
            out.add("| " + bucketName(LAND_BUCKETS, i) + " | " + n + " | "
                + String.format(Locale.ROOT, "%.2f | %.3f | ", (double) t.producedByLands[i] / Math.max(1, n),
                (double) t.burnedByLands[i] / Math.max(1, n)) + pct(t.burnedByLands[i], t.producedByLands[i])
                + String.format(Locale.ROOT, " | %.3f |", (double) t.harmfulByLands[i] / Math.max(1, n)));
        }
        out.addAll(qGaps(burns));
        out.add("");
        out.add("| game turn | share of burned mana | burn rate |");
        out.add("| --- | ---: | ---: |");
        for (int i = 0; i < TURN_BUCKETS.length; i++) {
            out.add("| " + bucketName(TURN_BUCKETS, i) + " | " + pct(t.burnedByTurn[i], t.burned) + " | "
                + pct(t.burnedByTurn[i], t.producedByTurn[i]) + " |");
        }
        return out;
    }

    /**
     * Q(chosen mana ability) - Q(pass) at the decisions that made the lost mana, for harmful and harmless burns:
     * quantiles, the share within 0.01 / 0.02 / 0.05 (near ties), the share below 0 (pass valued higher), and the
     * chosen candidate's share of the two candidates' visits.
     */
    static List<String> qGaps(List<Burn> burns) {
        List<String> out = new ArrayList<>();
        out.add("");
        out.add("| tap decisions of | taps | with Q | Q gap p10 / p25 / median / p75 / p90 | abs gap ≤ 0.01 | ≤ 0.02 | ≤ 0.05 "
            + "| gap < 0 | chosen visits / (chosen + pass) |");
        out.add("| --- | ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: |");
        for (boolean harm : new boolean[] {true, false}) {
            List<Double> gaps = new ArrayList<>();
            int taps = 0;
            long vc = 0;
            long vp = 0;
            for (Burn b : burns) {
                if (b.harmful() != harm) {
                    continue;
                }
                for (Tap tp : b.taps()) {
                    taps++;
                    vc += tp.visitsChosen();
                    vp += tp.visitsPass();
                    if (tp.qGap() != null) {
                        gaps.add(tp.qGap());
                    }
                }
            }
            gaps.sort(Double::compare);
            int n = gaps.size();
            String q = n == 0 ? "-" : String.format(Locale.ROOT, "%+.3f / %+.3f / %+.3f / %+.3f / %+.3f",
                quantile(gaps, .1), quantile(gaps, .25), quantile(gaps, .5), quantile(gaps, .75), quantile(gaps, .9));
            out.add("| " + (harm ? "harmful" : "harmless") + " burns | " + taps + " | " + n + " | " + q + " | "
                + pct(gaps.stream().filter(g -> Math.abs(g) <= .01).count(), n) + " | "
                + pct(gaps.stream().filter(g -> Math.abs(g) <= .02).count(), n) + " | "
                + pct(gaps.stream().filter(g -> Math.abs(g) <= .05).count(), n) + " | "
                + pct(gaps.stream().filter(g -> g < 0).count(), n) + " | " + pct(vc, vc + vp) + " |");
        }
        return out;
    }

    static double quantile(List<Double> sorted, double p) {
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(p * (sorted.size() - 1) + 0.5)));
    }

    /** Markdown list of the largest burns: most mana first, then most castable spells offered. */
    static List<String> cases(List<Burn> all, int top) {
        List<Burn> sorted = new ArrayList<>(all);
        sorted.sort((a, b) -> a.amount() != b.amount() ? b.amount() - a.amount()
            : a.castable() != b.castable() ? b.castable() - a.castable()
            : a.gameId().compareTo(b.gameId()) != 0 ? a.gameId().compareTo(b.gameId())
            : Long.compare(a.decisionId(), b.decisionId()));
        List<String> out = new ArrayList<>();
        out.add("| # | game | seat | decision | turn | step | mana lost | sources | castable offered | hand |");
        out.add("| ---: | --- | ---: | --- | ---: | --- | --- | --- | ---: | --- |");
        int n = 0;
        for (Burn b : sorted.subList(0, Math.min(top, sorted.size()))) {
            out.add("| " + ++n + " | " + b.gameId() + " | P" + b.seat() + " | D" + b.decisionId() + " | " + b.turn()
                + " | " + b.step().name().replace("STEP_", "").toLowerCase(Locale.ROOT) + " | " + b.mana() + " | "
                + b.sources() + " | " + b.castable() + " | " + b.hand() + " |");
        }
        return out;
    }
}
