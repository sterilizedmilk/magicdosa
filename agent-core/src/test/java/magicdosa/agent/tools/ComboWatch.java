package magicdosa.agent.tools;

import magicdosa.adapter.forge.CardKeys;
import magicdosa.protocol.v1.ActivateAbility;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.StepCandidate;
import magicdosa.protocol.v1.Zone;
import magicdosa.protocol.v1.ZoneMove;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Yawgmoth combo observation (coordinator 2026-12-05, measurement only, never a reward): reads game logs and writes one
 * JSON line per agent-seat turn and per agent decision that offered a sacrifice outlet's activation.
 *
 * <pre>ComboWatch &lt;log dir&gt; &lt;out.jsonl&gt; [--loop-activations N]</pre>
 *
 * A turn is a <b>loop</b> when Yawgmoth or Goblin Bombardment is activated N or more times (default 10) by the agent seat
 * in it, or the same physical card (followed through its entity IDs by {@code prev_id}) leaves the agent's battlefield
 * for the graveyard and comes back 3 or more times in it. A loop turn in which the opponent lost is a <b>combo win</b>,
 * else an <b>unfinished combo</b>. A <b>pieces-ready</b> turn is an agent turn whose first agent decision sees Yawgmoth or
 * Goblin Bombardment on the agent's battlefield with a returning creature: Young Wolf without a +1/+1 counter (undying
 * ready), or Cauldron Familiar on the battlefield or in the graveyard with a Food on the battlefield.
 * <p>
 * The deck's drain loop is Samwise Gamgee + Cauldron Familiar + any free sacrifice outlet (Viscera Seer, Carrion Feeder, Goblin
 * Bombardment, Yawgmoth): each return makes a Food through Samwise and drains 1. A turn is <b>drain-ready</b> when some
 * agent decision in the agent's own turn sees all three and a Food (the first return's cost).
 * Decisions offering an outlet activation or the Familiar's return are written as {@code act} lines.
 */
public final class ComboWatch {
    static final Set<String> OUTLETS = Set.of("Yawgmoth, Thran Physician", "Goblin Bombardment");
    static final Set<String> INFO_OUTLETS = Set.of("Yawgmoth, Thran Physician", "Goblin Bombardment", "Viscera Seer",
        "Carrion Feeder");
    /** Sources whose activations are combo steps: the outlets, Viscera Seer and the Familiar's return. */
    static final Set<String> COMBO_SOURCES = Set.of("Yawgmoth, Thran Physician", "Goblin Bombardment", "Viscera Seer",
        "Carrion Feeder",
        "Cauldron Familiar");

    private ComboWatch() {
    }

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args[0]);
        int loopN = 10;
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--loop-activations")) {
                loopN = Integer.parseInt(args[++i]);
            }
        }
        Map<String, String> names = loadNames();
        List<Path> logs;
        try (Stream<Path> s = Files.walk(dir)) {
            logs = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
        }
        try (PrintStream out = new PrintStream(Files.newOutputStream(Path.of(args[1])), false, StandardCharsets.UTF_8)) {
            for (Path log : logs) {
                new Game(log, names, loopN, out).read();
            }
        }
    }

    static Map<String, String> loadNames() throws IOException {
        Map<String, String> m = new HashMap<>();
        try (InputStream in = CardKeys.class.getResourceAsStream("oracle-ids.tsv")) {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String l;
            while ((l = r.readLine()) != null) {
                if (!l.isBlank() && !l.startsWith("#")) {
                    String[] f = l.split("\t");
                    m.putIfAbsent(f[2], f[3].split("\\|")[0]);
                }
            }
        }
        return m;
    }

    /** One game's pass. */
    static final class Game {
        final Path log;
        final Map<String, String> names;
        final int loopN;
        final PrintStream out;
        int agent = -1;
        String gameId = "";
        final Map<Long, String> oracleOf = new HashMap<>();
        final Map<Long, Long> rootOf = new HashMap<>();
        final Map<Integer, Turn> turns = new TreeMap<>();
        int winner = -1;
        int endTurn = -1;
        String endReason = "";

        Game(Path log, Map<String, String> names, int loopN, PrintStream out) {
            this.log = log;
            this.names = names;
            this.loopN = loopN;
            this.out = out;
        }

        static final class Turn {
            int turn;
            int active = -1;
            Boolean piecesReady;
            String pieces = "";
            int drainReadyAt = -1;
            int oppLifeAtReady;
            int oppLifeLast;
            int drainDecisionsAfter;
            final Map<String, Integer> acts = new TreeMap<>();
            final Map<Long, Integer> sacrificed = new HashMap<>();
            final Map<Long, Integer> returned = new HashMap<>();
            final List<Float> rootValues = new ArrayList<>();
            int decisions;
            int outletOffered;
            int outletChosen;
        }

        Turn turn(int t) {
            return turns.computeIfAbsent(t, k -> {
                Turn x = new Turn();
                x.turn = k;
                return x;
            });
        }

        String name(long id) {
            String o = oracleOf.get(id);
            return o == null ? "?" : names.getOrDefault(o, o);
        }

        long root(long id) {
            return rootOf.getOrDefault(id, id);
        }

        void read() throws IOException {
            try (InputStream in = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(log)))) {
                LogRecord r;
                while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                    switch (r.getRecordCase()) {
                        case HEADER -> {
                            gameId = r.getHeader().getGameId();
                            if (r.getHeader().getAgentSeatsCount() > 0) {
                                agent = r.getHeader().getAgentSeats(0);
                            }
                        }
                        case EVENT -> event(r.getEvent());
                        case DECISION -> decision(r.getDecision());
                        case GAME_OVER -> {
                            winner = r.getGameOver().hasWinnerSeat() ? r.getGameOver().getWinnerSeat() : -1;
                            endTurn = r.getGameOver().getTurns();
                            endReason = r.getGameOver().getReason().name();
                        }
                        default -> {
                        }
                    }
                }
            } catch (EOFException e) {
                endReason = "truncated";
            }
            emit();
        }

        void observe(Observation o) {
            for (GameObject g : o.getObjectsList()) {
                if (!g.getOracleId().isEmpty()) {
                    oracleOf.put(g.getId(), g.getOracleId());
                } else if (!g.getCharacteristics().getName().isEmpty()) {
                    oracleOf.putIfAbsent(g.getId(), "name:" + g.getCharacteristics().getName());
                    names.putIfAbsent("name:" + g.getCharacteristics().getName(), g.getCharacteristics().getName());
                }
            }
        }

        void event(Event e) {
            if (e.getViewerSeat() != agent) {
                return;
            }
            Turn t = turn((int) e.getTurn());
            switch (e.getBodyCase()) {
                case ZONE_MOVE -> {
                    ZoneMove z = e.getZoneMove();
                    if (!z.getOracleId().isEmpty()) {
                        oracleOf.put(z.getId(), z.getOracleId());
                    } else if (oracleOf.containsKey(z.getPrevId())) {
                        oracleOf.put(z.getId(), oracleOf.get(z.getPrevId()));
                    }
                    if (z.getPrevId() != 0) {
                        rootOf.put(z.getId(), root(z.getPrevId()));
                    }
                    long rt = root(z.getId());
                    if (z.getControllerSeat() == agent || z.getOwnerSeat() == agent) {
                        if (z.getFrom() == Zone.ZONE_BATTLEFIELD && z.getTo() == Zone.ZONE_GRAVEYARD) {
                            t.sacrificed.merge(rt, 1, Integer::sum);
                        } else if (z.getFrom() == Zone.ZONE_GRAVEYARD && z.getTo() == Zone.ZONE_BATTLEFIELD
                            && t.sacrificed.containsKey(rt)) {
                            t.returned.merge(rt, 1, Integer::sum);
                        }
                    }
                }
                case OBJECT_CREATED -> {
                    var c = e.getObjectCreated();
                    if (!c.getOracleId().isEmpty()) {
                        oracleOf.put(c.getId(), c.getOracleId());
                    } else if (!c.getCharacteristics().getName().isEmpty()) {
                        oracleOf.put(c.getId(), "name:" + c.getCharacteristics().getName());
                        names.putIfAbsent("name:" + c.getCharacteristics().getName(), c.getCharacteristics().getName());
                    }
                }
                case ACTIVATE_ABILITY -> {
                    ActivateAbility a = e.getActivateAbility();
                    if (a.getSeat() == agent) {
                        String n = name(a.getSourceId());
                        if (INFO_OUTLETS.contains(n)) {
                            t.acts.merge(n, 1, Integer::sum);
                        }
                    }
                }
                default -> {
                }
            }
        }

        void decision(DecisionRecord d) {
            if (d.getRequest().getSeat() != agent) {
                return;
            }
            Observation o = d.getRequest().getObservation();
            observe(o);
            Turn t = turn((int) o.getGame().getTurn());
            t.active = (int) o.getGame().getActiveSeat();
            t.decisions++;
            if (t.piecesReady == null && t.active == agent) {
                pieces(t, o);
            }
            if (t.active == agent) {
                if (t.drainReadyAt < 0 && drainReady(o)) {
                    t.drainReadyAt = t.decisions;
                    t.oppLifeAtReady = oppLife(o);
                }
                t.oppLifeLast = oppLife(o);
                if (t.drainReadyAt >= 0) {
                    t.drainDecisionsAfter++;
                }
            }
            List<DecisionStep> steps = d.getResponse().getStepsList();
            if (steps.isEmpty()) {
                return;
            }
            DecisionStep s0 = steps.get(0);
            if (s0.getMethod().hasRan()) {
                t.rootValues.add(s0.getMethod().getRan().getRootValue());
            }
            // outlet activation candidates of the first step
            List<Integer> outletArms = new ArrayList<>();
            int passArm = -1;
            for (int i = 0; i < s0.getCandidatesCount(); i++) {
                StepCandidate sc = s0.getCandidates(i);
                if (!sc.hasIndex()) {
                    continue;
                }
                Candidate c = d.getRequest().getCandidates(sc.getIndex());
                if (c.hasActivateAbility() && COMBO_SOURCES.contains(name(c.getActivateAbility().getSourceId()))) {
                    outletArms.add(i);
                } else if (c.hasPass()) {
                    passArm = i;
                }
            }
            if (outletArms.isEmpty()) {
                return;
            }
            t.outletOffered++;
            boolean chosenOutlet = outletArms.contains(s0.getChosen());
            if (chosenOutlet) {
                t.outletChosen++;
            }
            StringBuilder b = new StringBuilder();
            b.append("{\"kind\":\"act\",\"log\":").append(q(log.getFileName().toString()))
                .append(",\"game\":").append(q(gameId)).append(",\"turn\":").append(t.turn)
                .append(",\"my_turn\":").append(t.active == agent)
                .append(",\"decision\":").append(d.getRequest().getDecisionId())
                .append(",\"type\":").append(q(d.getRequest().getType().name()))
                .append(",\"step\":").append(q(o.getGame().getStep().name()))
                .append(",\"n_arms\":").append(s0.getCandidatesCount())
                .append(",\"drain_ready\":").append(t.drainReadyAt >= 0)
                .append(",\"chosen\":").append(q(describe(d, s0, s0.getChosen())))
                .append(",\"chosen_outlet\":").append(chosenOutlet)
                .append(",\"decider\":").append(q(s0.getDecider().name()))
                .append(",\"searched\":").append(s0.getMethod().hasRan());
            if (s0.getMethod().hasRan()) {
                var ran = s0.getMethod().getRan();
                b.append(",\"root_value\":").append(ran.getRootValue()).append(",\"nodes\":").append(ran.getNodes())
                    .append(",\"sims\":").append(ran.getSimulations()).append(",\"failed\":").append(ran.getFailed())
                    .append(",\"reduced\":").append(ran.getReducedBudget())
                    .append(",\"depth_mean\":").append(ran.getDepthMean()).append(",\"depth_max\":").append(ran.getDepthMax());
            } else if (s0.getMethod().hasSkipped()) {
                b.append(",\"skipped\":").append(q(s0.getMethod().getSkipped().name()));
            }
            b.append(",\"arms\":[");
            for (int i = 0; i < s0.getCandidatesCount(); i++) {
                if (i > 0) {
                    b.append(',');
                }
                b.append("{\"d\":").append(q(describe(d, s0, i))).append(",\"outlet\":").append(outletArms.contains(i))
                    .append(",\"pass\":").append(i == passArm);
                if (i < s0.getCandidateStatsCount()) {
                    CandidateStats cs = s0.getCandidateStats(i);
                    b.append(",\"n\":").append(cs.getVisits());
                    if (cs.hasMeanValue()) {
                        b.append(",\"q\":").append(cs.getMeanValue());
                    }
                    if (cs.hasPrior()) {
                        b.append(",\"prior\":").append(cs.getPrior());
                    }
                }
                b.append('}');
            }
            b.append("]}");
            out.println(b);
        }

        String describe(DecisionRecord d, DecisionStep s, int i) {
            if (i < 0 || i >= s.getCandidatesCount()) {
                return "?";
            }
            StepCandidate sc = s.getCandidates(i);
            if (sc.hasDone()) {
                return "done";
            }
            Candidate c = d.getRequest().getCandidates(sc.getIndex());
            return switch (c.getActionCase()) {
                case PASS -> "pass";
                case PLAY_LAND -> "land " + name(c.getPlayLand().getCardId());
                case CAST_SPELL -> "cast " + name(c.getCastSpell().getCardId());
                case ACTIVATE_ABILITY -> "activate " + name(c.getActivateAbility().getSourceId()) + "#"
                    + c.getActivateAbility().getAbility().getPrinted().getIndex();
                case TARGET -> "target " + (c.getTarget().hasEntityId() ? name(c.getTarget().getEntityId()) : "player " + c.getTarget().getPlayerSeat());
                case CARD_ID -> "card " + name(c.getCardId());
                default -> c.getActionCase().name().toLowerCase();
            };
        }

        void pieces(Turn t, Observation o) {
            boolean outlet = false;
            boolean wolfReady = false;
            boolean familiar = false;
            boolean food = false;
            List<String> seen = new ArrayList<>();
            for (GameObject g : o.getObjectsList()) {
                if (g.getControllerSeat() != agent && g.getOwnerSeat() != agent) {
                    continue;
                }
                String n = g.getCharacteristics().getName().isEmpty() ? name(g.getId()) : g.getCharacteristics().getName();
                boolean bf = g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == agent;
                boolean gy = g.getZone() == Zone.ZONE_GRAVEYARD && g.getOwnerSeat() == agent;
                if (bf && OUTLETS.contains(n)) {
                    outlet = true;
                    seen.add(n);
                }
                if (bf && n.equals("Young Wolf") && g.getCountersList().stream().noneMatch(c -> c.getKind().contains("+1/+1"))) {
                    wolfReady = true;
                    seen.add("Young Wolf(undying)");
                }
                if ((bf || gy) && n.equals("Cauldron Familiar")) {
                    familiar = true;
                    seen.add("Cauldron Familiar(" + (bf ? "bf" : "gy") + ")");
                }
                if (bf && (n.equals("Food") || g.getCharacteristics().getTypesList().contains("Food"))) {
                    food = true;
                }
                if (bf && (n.equals("Samwise Gamgee") || n.equals("Viscera Seer"))) {
                    seen.add(n);
                }
            }
            if (food) {
                seen.add("Food");
            }
            t.piecesReady = outlet && (wolfReady || (familiar && food));
            t.pieces = String.join("+", seen);
        }

        int oppLife(Observation o) {
            for (var p : o.getPlayersList()) {
                if (p.getSeat() != agent) {
                    return p.getLife();
                }
            }
            return 0;
        }

        boolean drainReady(Observation o) {
            boolean outlet = false;
            boolean samwise = false;
            boolean familiarBf = false;
            boolean familiarGy = false;
            boolean food = false;
            for (GameObject g : o.getObjectsList()) {
                String n = g.getCharacteristics().getName().isEmpty() ? name(g.getId()) : g.getCharacteristics().getName();
                boolean bf = g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == agent;
                boolean gy = g.getZone() == Zone.ZONE_GRAVEYARD && g.getOwnerSeat() == agent;
                outlet |= bf && INFO_OUTLETS.contains(n);
                samwise |= bf && n.equals("Samwise Gamgee");
                familiarBf |= bf && n.equals("Cauldron Familiar");
                familiarGy |= gy && n.equals("Cauldron Familiar");
                food |= bf && (n.equals("Food") || g.getCharacteristics().getTypesList().contains("Food"));
            }
            // every return costs a Food, and Samwise makes the next one when the Familiar enters
            return outlet && samwise && food && (familiarBf || familiarGy);
        }

        void emit() {
            for (Turn t : turns.values()) {
                int maxActs = 0;
                for (String o : OUTLETS) {
                    maxActs = Math.max(maxActs, t.acts.getOrDefault(o, 0));
                }
                int maxReturns = t.returned.values().stream().mapToInt(Integer::intValue).max().orElse(0);
                boolean loop = maxActs >= loopN || maxReturns >= 3;
                StringBuilder b = new StringBuilder();
                b.append("{\"kind\":\"turn\",\"log\":").append(q(log.getFileName().toString()))
                    .append(",\"game\":").append(q(gameId)).append(",\"turn\":").append(t.turn)
                    .append(",\"my_turn\":").append(t.active == agent)
                    .append(",\"pieces_ready\":").append(Boolean.TRUE.equals(t.piecesReady))
                    .append(",\"pieces\":").append(q(t.pieces))
                    .append(",\"drain_ready\":").append(t.drainReadyAt >= 0)
                    .append(",\"drain_ready_at\":").append(t.drainReadyAt)
                    .append(",\"drain_decisions_after\":").append(t.drainDecisionsAfter)
                    .append(",\"opp_life_at_ready\":").append(t.oppLifeAtReady)
                    .append(",\"opp_life_last_decision\":").append(t.oppLifeLast)
                    .append(",\"acts\":{");
                int k = 0;
                for (var e : t.acts.entrySet()) {
                    b.append(k++ > 0 ? "," : "").append(q(e.getKey())).append(':').append(e.getValue());
                }
                b.append("},\"max_returns\":").append(maxReturns).append(",\"loop\":").append(loop)
                    .append(",\"combo_win\":").append(loop && winner == agent && endTurn == t.turn)
                    .append(",\"decisions\":").append(t.decisions)
                    .append(",\"outlet_offered\":").append(t.outletOffered)
                    .append(",\"outlet_chosen\":").append(t.outletChosen)
                    .append(",\"root_values\":").append(t.rootValues)
                    .append(",\"winner\":").append(winner).append(",\"agent\":").append(agent)
                    .append(",\"end_turn\":").append(endTurn).append(",\"end\":").append(q(endReason)).append('}');
                out.println(b);
            }
        }

        static String q(String s) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
    }
}
