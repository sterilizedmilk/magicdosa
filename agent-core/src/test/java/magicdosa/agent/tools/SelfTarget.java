package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.StackItem;
import magicdosa.protocol.v1.Zone;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Self-targeted harm over game logs (2026-11-30 user question (a): did the agent aim harmful effects at its own side?).
 * <b>Observation only: never a training signal, reward, target or input.</b> Reads logs and card names only.
 *
 * <pre>SelfTarget --label NAME [--cards DIR] [--out report.md] [--top N] &lt;log dir or file&gt;...</pre>
 *
 * Counts the agent seats' TARGET decisions. Each decision's spell or ability (DecisionContext, else the source object)
 * is classified by {@link #EFFECTS}, a table written from the Forge card scripts of the four decks: HARMFUL (damage,
 * destroy, -X/-X, exile or bounce from the battlefield, counter a spell, make a player discard or unable to cast),
 * BENEFICIAL (pump, blink or equip own creature), or OTHER (information, graveyard hate, modal mixes). Each candidate
 * target is OWN (the deciding seat's face, or an object or stack item it controls; graveyard cards by owner) or OPP.
 * <ul>
 *   <li>Opportunity: a HARMFUL decision with at least one OPP candidate.</li>
 *   <li>Self-harm: a HARMFUL decision whose applied targets include an OWN one. Counted on opportunities (the rate);
 *       a HARMFUL decision with no OPP candidate and no way to choose nothing is "forced" and reported apart.</li>
 *   <li>Decisions taken for a controlled player ({@code acting_seat} differs, Emrakul) are left out and counted.</li>
 *   <li>Mirror: a BENEFICIAL decision whose applied targets include an OPP one (pumping the opponent's creature).</li>
 * </ul>
 * With search statistics (protocol 17+), each self-harm case lists the candidates' visits and Q, and damage spells
 * (Lightning Bolt, Lava Dart) get a Q comparison: opponent's face against own face and the best opponent creature.
 */
public final class SelfTarget {

    public enum Effect { HARMFUL, BENEFICIAL, OTHER }

    /** Card name -> effect on its target(s) (Forge card scripts, res/cardsfolder; the four decks and sideboards). */
    public static final Map<String, Effect> EFFECTS = new LinkedHashMap<>();
    /** Damage spells whose target may be either player's face (DealDamage, ValidTgts$ Any). */
    public static final List<String> FACE_DAMAGE = List.of("Lightning Bolt", "Lava Dart");
    static final Map<String, Integer> DAMAGE = Map.of("Lightning Bolt", 3, "Lava Dart", 1);

    static {
        for (String n : List.of(
            // damage (DealDamage)
            "Lightning Bolt", "Lava Dart", "Unholy Heat",
            // destroy / -X/-X / exile or bounce from the battlefield (Destroy, Pump IsCurse, ChangeZone Battlefield->)
            "Fatal Push", "Dismember", "Erode", "Solitude", "Prismatic Ending", "March of Otherworldly Light",
            "Teferi, Time Raveler", "Otawara, Soaring City", "Sink into Stupor", "Haywire Mite", "Boseiju, Who Endures",
            "Devourer of Destiny", "Sowing Mycospawn", "Nature's Claim", "Warping Wail", "Thief of Existence",
            "Brazen Borrower", "Obsidian Charmaw", "Meltdown",
            // counter a spell or ability (Counter)
            "Spell Snare", "Force of Negation", "No More Lies", "Mystical Dispute", "Consign to Memory", "Spell Pierce",
            // a player discards, cannot cast, or is controlled (Discard, Effect IsCurse, ControlPlayer)
            "Thoughtseize", "Orim's Chant", "Emrakul, the Promised End", "Thought-Knot Seer")) {
            EFFECTS.put(n, Effect.HARMFUL);
        }
        // pump, blink, equip (Cori-Steel Cutter and Blade of the Bloodchief: Equip targets a creature you control)
        for (String n : List.of("Mutagenic Growth", "Violent Urge", "Ephemerate", "Blade of the Bloodchief",
            "Cori-Steel Cutter", "Shifting Woodland")) {
            EFFECTS.put(n, Effect.BENEFICIAL);
        }
        // information (PeekAndReveal), graveyard exile (Relic: the target player exiles one of its graveyard cards),
        // modal mixes (Kozilek's Command: token, scry, exile creature, exile graveyard cards)
        for (String n : List.of("Mishra's Bauble", "Relic of Progenitus", "Surgical Extraction", "Kozilek's Command",
            "Tormod's Crypt")) {
            EFFECTS.put(n, Effect.OTHER);
        }
    }

    /** What a candidate target is, from the deciding seat's side. */
    public enum Side { OWN, OPP, UNKNOWN }

    /** One candidate target, described. */
    public record Target(int index, Side side, String kind, String name) {
        String label() {
            return (side == Side.OWN ? "own " : side == Side.OPP ? "opp " : "? ") + kind + (name == null ? "" : " " + name);
        }
    }

    /** One TARGET decision of an agent seat. */
    public record Decision(String game, int seat, long decisionId, int turn, String card, Effect effect,
                           List<Target> targets, List<Integer> applied, boolean canChooseNothing, boolean newTargets,
                           Map<Integer, double[]> stats, int ownLife, int oppLife) {
        boolean opportunity() {
            return targets.stream().anyMatch(t -> t.side() == Side.OPP);
        }

        boolean chose(Side side) {
            return applied.stream().anyMatch(i -> i < targets.size() && targets.get(i).side() == side);
        }

        /** The best Q among candidates of {@code side} and {@code kind} (null kind: any), or NaN. */
        double bestQ(Side side, String kind) {
            double best = Double.NaN;
            for (Target t : targets) {
                double[] s = stats.get(t.index());
                if (t.side() == side && (kind == null || t.kind().equals(kind)) && s != null && !Double.isNaN(s[1])) {
                    best = Double.isNaN(best) ? s[1] : Math.max(best, s[1]);
                }
            }
            return best;
        }

        double chosenQ() {
            double q = Double.NaN;
            for (int i : applied) {
                double[] s = stats.get(i);
                if (s != null && !Double.isNaN(s[1])) {
                    q = Double.isNaN(q) ? s[1] : Math.min(q, s[1]);
                }
            }
            return q;
        }
    }

    /** One group's counts. */
    public static final class Tally {
        public int games;
        public int harmful;
        public int opportunities;
        public int selfHarm;            // on opportunities
        public int selfLethal;          // own face hit by FACE_DAMAGE at least as large as own life
        public int forced;              // harmful, no OPP candidate, nothing-choice not offered
        public int forcedOwn;
        public int noOppOptional;       // harmful, no OPP candidate, may choose nothing
        public int noOppOptionalOwn;
        public int controlled;          // left out: decided for a controlled player
        public int beneficial;
        public int beneficialOpp;       // pump on an opponent's object
        public int beneficialWithOwn;   // beneficial decisions that had an OWN candidate
        public int other;
        public int unclassified;
        public final Map<String, int[]> byCard = new TreeMap<>();      // card -> {opportunities, self-harm}
        public final Map<String, Integer> byOwnKind = new TreeMap<>(); // own target kind -> self-harm count
        public final Map<String, Integer> unknownCards = new TreeMap<>();
        public final List<Decision> cases = new ArrayList<>();
        public final List<Decision> damage = new ArrayList<>();       // FACE_DAMAGE opportunities with Q
        public final List<Integer> perGame = new ArrayList<>();       // self-harm count per seat-game

        void add(Tally o) {
            games += o.games;
            harmful += o.harmful;
            opportunities += o.opportunities;
            selfHarm += o.selfHarm;
            selfLethal += o.selfLethal;
            forced += o.forced;
            forcedOwn += o.forcedOwn;
            noOppOptional += o.noOppOptional;
            noOppOptionalOwn += o.noOppOptionalOwn;
            controlled += o.controlled;
            beneficial += o.beneficial;
            beneficialOpp += o.beneficialOpp;
            beneficialWithOwn += o.beneficialWithOwn;
            other += o.other;
            unclassified += o.unclassified;
            o.byCard.forEach((k, v) -> {
                int[] a = byCard.computeIfAbsent(k, x -> new int[2]);
                a[0] += v[0];
                a[1] += v[1];
            });
            o.byOwnKind.forEach((k, v) -> byOwnKind.merge(k, v, Integer::sum));
            o.unknownCards.forEach((k, v) -> unknownCards.merge(k, v, Integer::sum));
            cases.addAll(o.cases);
            damage.addAll(o.damage);
            perGame.addAll(o.perGame);
        }
    }

    /** One agent seat's tally in one game, with its mode (as BehaviorMetrics reads it). */
    public record SeatResult(int seat, String mode, Tally tally) {}

    public static List<SeatResult> game(String game, List<LogRecord> records, BehaviorMetrics.Types types) {
        LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst()
            .orElse(LogHeader.getDefaultInstance());
        GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst()
            .orElse(null);
        if (over == null) {
            return List.of();
        }
        List<SeatResult> out = new ArrayList<>();
        for (int seat : h.getAgentSeatsList()) {
            Tally t = new Tally();
            t.games = 1;
            boolean searched = false, learned = false, uniform = false, greedyOnly = true;
            int selfHarm = 0;
            String leaf = "";
            List<Double> perCandidate = new ArrayList<>();
            for (LogRecord r : records) {
                if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat
                    || r.getDecision().getRequest().getDecisionId() == 0) {
                    continue;
                }
                DecisionRecord d = r.getDecision();
                DecisionRequest q = d.getRequest();
                for (DecisionStep st : d.getResponse().getStepsList()) {
                    searched |= st.getMethod().hasRan();
                    if (st.getMethod().hasRan()) {
                        var ran = st.getMethod().getRan();
                        if (leaf.isEmpty() && !ran.getLeafModel().isEmpty()) {
                            leaf = ran.getLeafModel().replace(".onnx", "");
                        }
                        if (ran.getAlgorithm() == magicdosa.protocol.v1.SearchAlgorithm.SEARCH_ALGORITHM_GUMBEL
                            && st.getCandidatesCount() > 0) {
                            perCandidate.add((double) ran.getBudget() / st.getCandidatesCount());
                        }
                    }
                    if (st.getMethod().hasRan() && !BehaviorMetrics.oneSimulationPerCandidate(st, q.getCandidatesCount())) {
                        greedyOnly = false;
                    }
                    learned |= st.getMethod().getPrior() == Prior.PRIOR_LEARNED_HEAD;
                    uniform |= st.getMethod().getPrior() == Prior.PRIOR_UNIFORM;
                }
                if (q.getType() != DecisionType.DECISION_TYPE_TARGET) {
                    continue;
                }
                if (q.hasActingSeat() && q.getActingSeat() != seat) {
                    t.controlled++;
                    continue;
                }
                Decision dec = decision(game, d, types);
                if (dec.effect() == null) {
                    t.unclassified++;
                    t.unknownCards.merge(dec.card(), 1, Integer::sum);
                    continue;
                }
                switch (dec.effect()) {
                    case HARMFUL -> {
                        t.harmful++;
                        boolean own = dec.chose(Side.OWN);
                        if (dec.opportunity()) {
                            t.opportunities++;
                            int[] c = t.byCard.computeIfAbsent(dec.card(), k -> new int[2]);
                            c[0]++;
                            if (own) {
                                t.selfHarm++;
                                selfHarm++;
                                c[1]++;
                                for (int i : dec.applied()) {
                                    if (i < dec.targets().size() && dec.targets().get(i).side() == Side.OWN) {
                                        t.byOwnKind.merge(dec.targets().get(i).kind(), 1, Integer::sum);
                                    }
                                }
                                t.cases.add(dec);
                                int dmg = DAMAGE.getOrDefault(dec.card(), 0);
                                boolean face = dec.applied().stream().anyMatch(i -> i < dec.targets().size()
                                    && dec.targets().get(i).side() == Side.OWN && dec.targets().get(i).kind().equals("face"));
                                if (face && dmg >= dec.ownLife()) {
                                    t.selfLethal++;
                                }
                            }
                            if (FACE_DAMAGE.contains(dec.card()) && !dec.stats().isEmpty()) {
                                t.damage.add(dec);
                            }
                        } else if (dec.canChooseNothing()) {
                            t.noOppOptional++;
                            t.noOppOptionalOwn += own ? 1 : 0;
                        } else {
                            t.forced++;
                            t.forcedOwn += own ? 1 : 0;
                        }
                    }
                    case BENEFICIAL -> {
                        t.beneficial++;
                        if (dec.targets().stream().anyMatch(x -> x.side() == Side.OWN)) {
                            t.beneficialWithOwn++;
                        }
                        if (dec.chose(Side.OPP)) {
                            t.beneficialOpp++;
                        }
                    }
                    case OTHER -> t.other++;
                }
            }
            t.perGame.add(selfHarm);
            String mode = searched && greedyOnly ? "value-greedy" : BehaviorMetrics.mode(searched, learned, uniform);
            if (searched && !perCandidate.isEmpty()) {
                // Gumbel budget = budget-per-candidate (12) x multiplier x candidates: the median names the multiplier
                double[] a = perCandidate.stream().mapToDouble(Double::doubleValue).sorted().toArray();
                mode += String.format(Locale.ROOT, " gumbel %.0f/cand", a[a.length / 2]);
            }
            if (searched && !leaf.isEmpty()) {
                mode += " leaf " + leaf;
            }
            out.add(new SeatResult(seat, mode, t));
        }
        return out;
    }

    static Decision decision(String game, DecisionRecord d, BehaviorMetrics.Types types) {
        DecisionRequest q = d.getRequest();
        Observation o = q.getObservation();
        int me = q.getSeat();
        Map<Long, GameObject> objects = new HashMap<>();
        for (GameObject g : o.getObjectsList()) {
            objects.put(g.getId(), g);
        }
        Map<Long, StackItem> stack = new HashMap<>();
        for (StackItem s : o.getStackList()) {
            stack.put(s.getId(), s);
        }
        String oracle = "";
        var ctx = q.getContext();
        if (ctx.hasSpell()) {
            oracle = ctx.getSpell().getCard().getOracleId();
        } else if (ctx.hasAbility() && ctx.getAbility().hasPrinted()) {
            oracle = ctx.getAbility().getPrinted().getOracleId();
        }
        if (oracle.isEmpty() && objects.containsKey(ctx.getSourceId())) {
            oracle = objects.get(ctx.getSourceId()).getOracleId();
        }
        String card = oracle.isEmpty() ? "?" : types.name(oracle);
        if (card == null) {
            card = "oracle " + oracle;
        }
        Effect effect = EFFECTS.get(card);
        List<Target> targets = new ArrayList<>();
        for (int i = 0; i < q.getCandidatesCount(); i++) {
            Candidate c = q.getCandidates(i);
            targets.add(c.hasTarget() ? target(i, c.getTarget(), me, objects, stack, types)
                : new Target(i, Side.UNKNOWN, "non-target", null));
        }
        boolean nothing = q.getConstraints().getMin() == 0;
        Map<Integer, double[]> stats = new HashMap<>();
        // the first step's statistics: a later step of a multi-target pick has the earlier picks removed
        if (d.getResponse().getStepsCount() > 0) {
            DecisionStep st = d.getResponse().getSteps(0);
            for (int j = 0; j < st.getCandidatesCount() && j < st.getCandidateStatsCount(); j++) {
                if (st.getCandidates(j).hasIndex()) {
                    CandidateStats cs = st.getCandidateStats(j);
                    stats.put(st.getCandidates(j).getIndex(),
                        new double[]{cs.getVisits(), cs.hasMeanValue() ? cs.getMeanValue() : Double.NaN});
                }
            }
            for (DecisionStep s : d.getResponse().getStepsList()) {
                nothing |= s.getCandidatesList().stream().anyMatch(x -> x.hasDone());
            }
        }
        int ownLife = 0, oppLife = 0;
        for (var p : o.getPlayersList()) {
            if (p.getSeat() == me) {
                ownLife = p.getLife();
            } else {
                oppLife = p.getLife();
            }
        }
        return new Decision(game, me, q.getDecisionId(), o.getGame().getTurn(), card, effect, targets,
            d.getAppliedList(), nothing, ctx.getNewTargets(), stats, ownLife, oppLife);
    }

    static Target target(int i, ObjectRef ref, int me, Map<Long, GameObject> objects, Map<Long, StackItem> stack,
                         BehaviorMetrics.Types types) {
        if (ref.hasPlayerSeat()) {
            return new Target(i, ref.getPlayerSeat() == me ? Side.OWN : Side.OPP, "face", null);
        }
        long id = ref.getEntityId();
        StackItem s = stack.get(id);
        GameObject g = objects.get(id);
        if (s != null && (g == null || g.getZone() == Zone.ZONE_STACK)) {
            String name = g != null && !g.getOracleId().isEmpty() ? types.name(g.getOracleId()) : null;
            return new Target(i, s.getControllerSeat() == me ? Side.OWN : Side.OPP, "stack", name);
        }
        if (g == null) {
            return new Target(i, Side.UNKNOWN, "unknown", null);
        }
        String name = g.getOracleId().isEmpty() ? null : types.name(g.getOracleId());
        if (g.getZone() == Zone.ZONE_BATTLEFIELD) {
            String kind = types.isCreature(g) ? "creature" : kindOf(g, types);
            return new Target(i, g.getControllerSeat() == me ? Side.OWN : Side.OPP, kind, name);
        }
        int seat = g.getZone() == Zone.ZONE_STACK ? g.getControllerSeat() : g.getOwnerSeat();
        return new Target(i, seat == me ? Side.OWN : Side.OPP, g.getZone().name().replace("ZONE_", "").toLowerCase(Locale.ROOT),
            name);
    }

    private static String kindOf(GameObject g, BehaviorMetrics.Types types) {
        ManaWaste.Face f = g.getOracleId().isEmpty() ? null : types.face(g.getOracleId(), g.getFace());
        if (f == null) {
            return "permanent";
        }
        for (String k : List.of("Planeswalker", "Artifact", "Enchantment", "Land")) {
            if (f.is(k)) {
                return k.toLowerCase(Locale.ROOT);
            }
        }
        return "permanent";
    }

    // --- report ---------------------------------------------------------------------------------------------------

    static String share(int k, int n) {
        return BehaviorMetrics.share(k, n);
    }

    public static List<String> report(String label, Map<String, Tally> byMode, int logs, int skipped, int top) {
        List<String> out = new ArrayList<>();
        out.add("## " + label);
        out.add("");
        out.add("Logs " + logs + " (" + skipped + " without a game-over record, left out). Observation only.");
        out.add("");
        out.add("| mode | seat-games | harmful target decisions | opportunities (opp target legal) | self-harm / opportunity"
            + " | self-harm per game | games with ≥1 | own face, lethal to self | forced own (no opp target) | optional, no opp target: own chosen"
            + " | controlled player (left out) | beneficial on opp | other | unclassified |");
        out.add("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |");
        byMode.forEach((mode, t) -> {
            long withAny = t.perGame.stream().filter(x -> x > 0).count();
            out.add("| " + mode + " | " + t.games + " | " + t.harmful + " | " + t.opportunities + " | "
                + share(t.selfHarm, t.opportunities) + " | "
                + String.format(Locale.ROOT, "%.3f", (double) t.selfHarm / Math.max(1, t.games)) + " | "
                + share((int) withAny, t.games) + " | " + t.selfLethal + " | " + t.forcedOwn + "/" + t.forced + " | "
                + t.noOppOptionalOwn + "/" + t.noOppOptional + " | " + t.controlled + " | "
                + share(t.beneficialOpp, t.beneficial) + " | " + t.other + " | " + t.unclassified + " |");
        });
        byMode.forEach((mode, t) -> {
            out.add("");
            out.add("### " + label + " / " + mode);
            out.add("");
            out.add("By card (self-harm / opportunities): " + String.join(", ", t.byCard.entrySet().stream()
                .map(e -> e.getKey() + " " + share(e.getValue()[1], e.getValue()[0])).toList()));
            out.add("");
            out.add("Own target kinds chosen: " + t.byOwnKind);
            if (!t.unknownCards.isEmpty()) {
                out.add("");
                out.add("Unclassified TARGET sources: " + t.unknownCards);
            }
            out.addAll(damageQ(t.damage));
            out.addAll(caseSearch(t.cases));
            out.add("");
            out.add("Top self-harm cases (largest Q(best opp target) − Q(chosen) first, then by turn):");
            out.add("");
            out.add("| game | D | turn | life own/opp | card | chosen | alternatives (visits, Q) |");
            out.add("| --- | ---: | ---: | --- | --- | --- | --- |");
            List<Decision> cases = new ArrayList<>(t.cases);
            cases.sort(Comparator.comparingDouble((Decision d) -> {
                double g = d.bestQ(Side.OPP, null) - d.chosenQ();
                return Double.isNaN(g) ? Double.NEGATIVE_INFINITY : g;
            }).reversed().thenComparing(Decision::game).thenComparingLong(Decision::decisionId));
            for (Decision d : cases.subList(0, Math.min(top, cases.size()))) {
                out.add("| " + d.game() + " | " + d.decisionId() + " | " + d.turn() + " | " + d.ownLife() + "/"
                    + d.oppLife() + " | " + d.card() + (d.newTargets() ? " (new targets)" : "") + " | "
                    + String.join("; ", d.applied().stream().filter(i -> i < d.targets().size())
                    .map(i -> d.targets().get(i).label() + stat(d, i)).toList()) + " | "
                    + String.join("; ", d.targets().stream().filter(x -> !d.applied().contains(x.index()))
                    .map(x -> x.label() + stat(d, x.index())).toList()) + " |");
            }
        });
        return out;
    }

    private static String stat(Decision d, int i) {
        double[] s = d.stats().get(i);
        return s == null ? "" : String.format(Locale.ROOT, " (%d, %s)", (long) s[0],
            Double.isNaN(s[1]) ? "-" : String.format(Locale.ROOT, "%.3f", s[1]));
    }

    /** Q of burning the opponent's face against own face and the best opponent creature (FACE_DAMAGE, protocol 17+). */
    static List<String> damageQ(List<Decision> ds) {
        List<String> out = new ArrayList<>();
        List<Double> faceVsOwn = new ArrayList<>(), faceVsCreature = new ArrayList<>();
        int faceArgmax = 0, n = 0, ownArgmax = 0, ties = 0;
        for (Decision d : ds) {
            double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
            for (double[] s : d.stats().values()) {
                if (!Double.isNaN(s[1])) {
                    lo = Math.min(lo, s[1]);
                    hi = Math.max(hi, s[1]);
                }
            }
            ties += hi - lo < 1e-4 ? 1 : 0;
            double oppFace = d.bestQ(Side.OPP, "face");
            double ownFace = d.bestQ(Side.OWN, "face");
            double oppCreature = d.bestQ(Side.OPP, "creature");
            if (!Double.isNaN(oppFace) && !Double.isNaN(ownFace)) {
                faceVsOwn.add(oppFace - ownFace);
            }
            if (!Double.isNaN(oppFace) && !Double.isNaN(oppCreature)) {
                faceVsCreature.add(oppFace - oppCreature);
            }
            double best = Double.NEGATIVE_INFINITY;
            Target arg = null;
            for (Target x : d.targets()) {
                double[] s = d.stats().get(x.index());
                if (s != null && !Double.isNaN(s[1]) && s[1] > best) {
                    best = s[1];
                    arg = x;
                }
            }
            if (arg != null) {
                n++;
                faceArgmax += arg.side() == Side.OPP && arg.kind().equals("face") ? 1 : 0;
                ownArgmax += arg.side() == Side.OWN ? 1 : 0;
            }
        }
        if (n == 0) {
            return out;
        }
        out.add("");
        out.add("Damage spells (" + FACE_DAMAGE + ") with search Q, " + n + " decisions: highest-Q target is the"
            + " opponent's face in " + share(faceArgmax, n) + ", an own target in " + share(ownArgmax, n)
            + "; every candidate's Q equal (within 0.0001) in " + share(ties, n) + ".");
        out.add("Q(opp face) − Q(own face): " + quantiles(faceVsOwn) + "; Q(opp face) − Q(best opp creature): "
            + quantiles(faceVsCreature) + ".");
        return out;
    }

    /** Self-harm cases with search statistics: was the chosen own target the highest-Q and the most-visited one? */
    static List<String> caseSearch(List<Decision> cases) {
        int n = 0, topQ = 0, topVisits = 0, oppBetter = 0;
        for (Decision d : cases) {
            if (d.stats().isEmpty() || d.applied().isEmpty()) {
                continue;
            }
            int c = d.applied().get(0);
            double[] cs = d.stats().get(c);
            if (cs == null || Double.isNaN(cs[1])) {
                continue;
            }
            n++;
            boolean q = true, v = true;
            for (var e : d.stats().entrySet()) {
                if (e.getKey() != c && !Double.isNaN(e.getValue()[1]) && e.getValue()[1] > cs[1] + 1e-9) {
                    q = false;
                }
                if (e.getKey() != c && e.getValue()[0] > cs[0]) {
                    v = false;
                }
            }
            topQ += q ? 1 : 0;
            topVisits += v ? 1 : 0;
            double opp = d.bestQ(Side.OPP, null);
            oppBetter += !Double.isNaN(opp) && opp > cs[1] + 1e-9 ? 1 : 0;
        }
        if (n == 0) {
            return List.of();
        }
        return List.of("", "Self-harm cases with search statistics: " + n + "; the chosen own target had the highest Q in "
            + share(topQ, n) + ", the most visits (ties count) in " + share(topVisits, n)
            + "; some opponent-side target had a higher Q in " + share(oppBetter, n) + ".");
    }

    static String quantiles(List<Double> xs) {
        if (xs.isEmpty()) {
            return "-";
        }
        double[] a = xs.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        long pos = Arrays.stream(a).filter(x -> x > 0).count();
        double mean = Arrays.stream(a).average().orElse(0);
        return String.format(Locale.ROOT, "n %d, mean %+.3f, p10 %+.3f / p50 %+.3f / p90 %+.3f, > 0 in %.1f%%",
            a.length, mean, a[(int) (0.1 * (a.length - 1))], a[(a.length - 1) / 2], a[(int) (0.9 * (a.length - 1))],
            100.0 * pos / a.length);
    }

    // --- main -----------------------------------------------------------------------------------------------------

    public static void main(String[] args) throws IOException {
        String label = "run";
        Path cards = Path.of("res/cardsfolder");
        Path out = null;
        int top = 10;
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--label" -> label = args[++i];
                case "--cards" -> cards = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--top" -> top = Integer.parseInt(args[++i]);
                default -> inputs.add(Path.of(args[i]));
            }
        }
        if (inputs.isEmpty() || !Files.isDirectory(cards)) {
            System.err.println("usage: SelfTarget --label NAME [--cards res/cardsfolder] [--out report.md] [--top N]"
                + " <log dir or file>...");
            System.exit(2);
        }
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(cards);
        Map<String, Tally> byMode = new TreeMap<>();
        int logs = 0, skipped = 0;
        for (Path in : inputs) {
            List<Path> files;
            try (Stream<Path> s = Files.isDirectory(in) ? Files.walk(in) : Stream.of(in)) {
                files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path f : files) {
                String name = f.getFileName().toString().replace(".pb.gz", "");
                List<SeatResult> seats = game(name, LogText.read(f), types);
                logs++;
                if (seats.isEmpty()) {
                    skipped++;
                }
                for (SeatResult s : seats) {
                    byMode.computeIfAbsent(s.mode(), k -> new Tally()).add(s.tally());
                }
            }
        }
        List<String> lines = report(label, byMode, logs, skipped, top);
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.write(out, lines, StandardCharsets.UTF_8);
        }
        lines.forEach(System.out::println);
    }
}
