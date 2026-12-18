package magicdosa.agent.tools;

import forge.game.Game;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Measurement only (loop-find, 2026-12-18): follows each search simulation's requests in its copy and says whether the
 * Samwise / Cauldron Familiar loop went round in it, where the walk left the loop, and how many of a lap's decisions
 * were real choices. Nothing here answers a request or is read by a search (user 12-07: no loop detection in play).
 * One simulation at a time: the search runs on one thread.
 */
public final class LoopTrace implements ForgeSearchGame.CopyDecisionTrace {
    private static final Pattern ID = Pattern.compile("(id|_id): (\\d+)");
    private static BehaviorMetrics.Types types;

    private final int seat;
    private boolean on;
    private Set<Long> familiars = new HashSet<>();
    private Map<String, Integer> states = new HashMap<>();
    private int returnsTree;
    private int returnsAll;
    private int strictTree;
    private int strictAll;
    private int treeRequests;
    private int playoutRequests;
    private int oppLifeRoot;
    private int oppLifeMin;
    private String arm = "-";
    private LoopScript script;
    private final List<String> deviations = new ArrayList<>();
    /** Root-seat decisions before the first Familiar return: forced, symmetric, a real choice (by type). */
    private final Map<String, int[]> lap = new TreeMap<>();
    private String firstReturn = "-";
    private String lastWhere = "-";
    /** Property loopTrace.passPrior: the policy head's pass prior at each root-seat priority (stack empty or not). */
    private static final boolean PASS_PRIOR = Boolean.getBoolean("loopTrace.passPrior");
    private final List<String> passPriors = new ArrayList<>();
    private Game copyAt;
    private ForgeGameSession sessionAt;

    public LoopTrace(int seat) {
        this.seat = seat;
    }

    private static synchronized BehaviorMetrics.Types types() {
        if (types == null) {
            types = new BehaviorMetrics.CardScripts(Path.of("res/cardsfolder"));
        }
        return types;
    }

    private static Map<Long, GameObject> objects(DecisionRequest r) {
        Map<Long, GameObject> out = new HashMap<>();
        r.getObservation().getObjectsList().forEach(o -> out.put(o.getId(), o));
        return out;
    }

    private static String face(GameObject o) {
        return o.getOracleId() + "|" + o.getZone().getNumber() + "|" + o.getControllerSeat() + "|" + (o.getTapped() ? 1 : 0) + "|"
            + com.google.protobuf.TextFormat.shortDebugString(o.getCountersList().isEmpty() ? magicdosa.protocol.v1.Counter
                .getDefaultInstance() : o.getCounters(0)) + o.getCountersCount() + "|" + (o.hasPower() ? o.getPower() : -99) + "/"
            + (o.hasToughness() ? o.getToughness() : -99) + "|" + (o.getToken() ? 1 : 0);
    }

    /** The public state but for IDs and life totals: battlefield and graveyards, hand and library sizes. */
    private static String state(DecisionRequest r) {
        List<String> parts = new ArrayList<>();
        for (GameObject o : r.getObservation().getObjectsList()) {
            if (o.getZone() == Zone.ZONE_BATTLEFIELD || o.getZone() == Zone.ZONE_GRAVEYARD) {
                parts.add(face(o));
            }
        }
        java.util.Collections.sort(parts);
        r.getObservation().getPlayersList().forEach(p -> parts.add(p.getSeat() + ":" + p.getHandSize() + ":" + p.getLibrarySize()));
        return String.join(";", parts);
    }

    private Set<Long> familiarsOnBattlefield(DecisionRequest r) {
        Set<Long> out = new HashSet<>();
        for (GameObject o : r.getObservation().getObjectsList()) {
            if (o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat
                    && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types()))) {
                out.add(o.getId());
            }
        }
        return out;
    }

    private static int oppLife(DecisionRequest r, int seat) {
        return r.getObservation().getPlayers(1 - seat).getLife();
    }

    /** Forced (one way), symmetric (every candidate the same once IDs are read as the objects' faces), or a real choice. */
    private static String kind(DecisionRequest r) {
        if (r.getCandidatesCount() <= 1 || ForgeSearchGame.forced(r)) {
            return "forced";
        }
        Map<Long, GameObject> objects = objects(r);
        Set<String> seen = new HashSet<>();
        for (Candidate c : r.getCandidatesList()) {
            Matcher m = ID.matcher(com.google.protobuf.TextFormat.shortDebugString(c));
            StringBuilder b = new StringBuilder();
            while (m.find()) {
                GameObject o = objects.get(Long.parseLong(m.group(2)));
                m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + ": " + (o == null ? m.group(2) : face(o))));
            }
            m.appendTail(b);
            seen.add(b.toString());
        }
        return seen.size() == 1 ? "symmetric" : "choice";
    }

    private static String type(DecisionRequest r) {
        String t = r.getType().name().replace("DECISION_TYPE_", "");
        String p = r.getContext().getChoiceKind().isEmpty() ? r.getContext().getEnginePrompt() : r.getContext().getChoiceKind();
        p = p.replaceAll("[\\t\\n;|,]", " ");
        return t + (p.isEmpty() ? "" : "(" + (p.length() > 40 ? p.substring(0, 40) : p) + ")");
    }

    private static String label(DecisionRequest r, List<Integer> chosen) {
        if (chosen.isEmpty()) {
            return "none";
        }
        Candidate c = r.getCandidates(chosen.get(0));
        long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
        GameObject o = id == 0 ? null : objects(r).get(id);
        if (o != null && !c.hasActivateAbility() && !c.hasCastSpell() && !c.hasPlayLand()) {
            return DeckMetrics.name(o, types()).replaceAll("[\\t;,/]", " ");
        }
        return c.hasPass() ? "pass" : c.hasActivateAbility() ? "activate" : c.hasCastSpell() ? "cast" : c.hasPlayLand() ? "land"
            : c.hasTarget() ? (c.getTarget().hasPlayerSeat() ? "player" + c.getTarget().getPlayerSeat() : "object") : "other";
    }

    @Override
    public synchronized void accept(DecisionRequest r, DecisionResponse resp, String where, Game copy, ForgeGameSession session) {
        if (where.equals("root")) {
            copyAt = copy;
            sessionAt = session;
            reset(r, resp);
            return;
        }
        if (!on) {
            return;
        }
        boolean playout = where.startsWith("playout");
        lastWhere = where;
        if (!where.endsWith("-end")) {
            if (playout) {
                playoutRequests++;
            } else {
                treeRequests++;
            }
        }
        oppLifeMin = Math.min(oppLifeMin, oppLife(r, seat));
        Set<Long> now = familiarsOnBattlefield(r);
        for (Long id : now) {
            if (familiars.add(id)) {
                returnsAll++;
                returnsTree += playout ? 0 : 1;
                if (firstReturn.equals("-")) {
                    firstReturn = playout ? "playout" : "tree";
                }
            }
        }
        if (r.getObservation().getStackCount() == 0 && r.getSeat() == seat) {
            String st = state(r);
            Integer life = states.get(st);
            if (life != null && oppLife(r, seat) < life && returnsAll > 0) {
                strictAll++;
                strictTree += playout ? 0 : 1;
            }
            states.put(st, oppLife(r, seat));
        }
        if (r.getSeat() != seat || resp == null || r.getCandidatesCount() == 0) {
            return;
        }
        passPrior(r, where, copy, session);
        if (firstReturn.equals("-")) {
            lap.computeIfAbsent(r.getType().name().replace("DECISION_TYPE_", ""), k -> new int[4])[
                resp.getChosenCount() == 0 ? 3 : switch (kind(r)) {
                    case "forced" -> 0;
                    case "symmetric" -> 1;
                    default -> 2;
                }]++;
        }
        boolean quietPriority = r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getStackCount() == 0;
        if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && !quietPriority) {
            return; // with something on the stack the loop may go on either way
        }
        List<Integer> want = script.apply(r);
        if (want == null || resp.getChosenCount() == 0 || new HashSet<>(want).equals(new HashSet<>(resp.getChosenList()))) {
            return;
        }
        double pc = Double.NaN;
        double pw = Double.NaN;
        try {
            float[] priors = magicdosa.agent.model.LeafNetwork.get()
                .evaluate(magicdosa.agent.search.CombatFeatures.attach(r, copy, session)).priors();
            pc = priors[resp.getChosen(0)];
            pw = want.isEmpty() ? Double.NaN : priors[want.get(0)];
        } catch (RuntimeException e) {
            // no prior: left NaN
        }
        deviations.add(String.format(java.util.Locale.ROOT, "%s/%s/%s/%s/%.3f/%.3f/%d", where, type(r), label(r, resp.getChosenList()),
            label(r, want), pc, pw, returnsAll));
    }

    /** E/S: stack empty or not; L/-: a candidate goes on with the loop; r/t/p: root, tree, playout. */
    private void passPrior(DecisionRequest r, String where, Game copy, ForgeGameSession session) {
        if (!PASS_PRIOR || r.getType() != DecisionType.DECISION_TYPE_PRIORITY) {
            return;
        }
        int pass = -1;
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            pass = r.getCandidates(i).hasPass() ? i : pass;
        }
        if (pass < 0 || r.getCandidatesCount() < 2) {
            return;
        }
        try {
            float[] priors = magicdosa.agent.model.LeafNetwork.get()
                .evaluate(magicdosa.agent.search.CombatFeatures.attach(r, copy, session)).priors();
            passPriors.add(String.format(java.util.Locale.ROOT, "%s%s%s:%.3f", r.getObservation().getStackCount() == 0 ? "E" : "S",
                LoopScript.continues(r) >= 0 ? "L" : "-", where.substring(0, 1), priors[pass]));
        } catch (RuntimeException e) {
            // no prior
        }
    }

    private void reset(DecisionRequest r, DecisionResponse resp) {
        on = true;
        familiars = familiarsOnBattlefield(r);
        states = new HashMap<>();
        states.put(state(r), oppLife(r, seat));
        returnsTree = returnsAll = strictTree = strictAll = treeRequests = playoutRequests = 0;
        oppLifeRoot = oppLifeMin = oppLife(r, seat);
        deviations.clear();
        lap.clear();
        firstReturn = "-";
        lastWhere = "-";
        passPriors.clear();
        script = new LoopScript(seat, 1 << 20, new ForgeSearchGame.Line(1));
        int go = LoopScript.continues(r);
        List<Integer> c = resp == null ? List.of() : resp.getChosenList();
        arm = c.isEmpty() ? "none" : c.get(0) == go ? "loop" : r.getCandidates(c.get(0)).hasPass() ? "pass" : "other";
        if (!c.isEmpty() && go >= 0 && c.get(0) != go && r.getCandidates(c.get(0)).hasActivateAbility()) {
            arm = "other-activate";
        }
        script.apply(r); // the root itself, so the script's own counts start there
        if (copyAt != null) {
            passPrior(r, "root", copyAt, sessionAt);
        }
    }

    /** The finished simulation, as one tab-separated row; the next one starts at its root. */
    public synchronized String end(double value, int treeSteps) {
        if (!on) {
            return null;
        }
        on = false;
        StringBuilder l = new StringBuilder();
        lap.forEach((k, x) -> l.append(k).append(':').append(x[0]).append('/').append(x[1]).append('/').append(x[2]).append('/')
            .append(x[3]).append(';'));
        return String.format(java.util.Locale.ROOT, "%s\t%.5f\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%s\t%s\t%s\t%s\t%s", arm, value,
            treeSteps, treeRequests, playoutRequests, returnsTree, returnsAll, strictTree, strictAll, oppLifeRoot, oppLifeMin,
            firstReturn, lastWhere, deviations.isEmpty() ? "-" : String.join(";", deviations), l.length() == 0 ? "-" : l,
            passPriors.isEmpty() ? "-" : String.join(",", passPriors));
    }
}
