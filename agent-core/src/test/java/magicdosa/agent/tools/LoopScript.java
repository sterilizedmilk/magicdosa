package magicdosa.agent.tools;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Measurement only (multi-step gains, 2026-12-16): plays the assembled Samwise loop in a search copy, so the network's
 * value can be read after each lap. It answers nothing in a game and no search reads it (user 12-07: no loop detection,
 * no shortcut in play).
 */
public final class LoopScript implements Function<DecisionRequest, List<Integer>> {
    private static final List<String> OUTLETS = List.of("Goblin Bombardment", "Viscera Seer", "Carrion Feeder",
        DeckMetrics.YAWGMOTH);
    private static BehaviorMetrics.Types types;

    private final int seat;
    private final int laps;
    /** Set when the script's laps are spent (the original wrote it to the playout line). */
    public boolean scriptOver;
    /** Familiar returns activated, own requests answered, and why the script ended. */
    public int returns;
    public int asked;
    public String ended = "-";
    /** After the laps the seat passes every priority (its value at the next turn start), not the policy head's play. */
    public boolean thenPass;

    public LoopScript(int seat, int laps) {
        this.seat = seat;
        this.laps = laps;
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

    /** The candidate of a priority that goes on with the loop: the Familiar's return, else an outlet with it in play; -1. */
    public static int continues(DecisionRequest r) {
        Map<Long, GameObject> objects = objects(r);
        boolean out = objects.values().stream().anyMatch(o -> o.getZone() == Zone.ZONE_BATTLEFIELD
            && o.getControllerSeat() == r.getSeat() && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types())));
        int best = -1;
        int rank = Integer.MAX_VALUE;
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            Candidate c = r.getCandidates(i);
            GameObject src = c.hasActivateAbility() ? objects.get(c.getActivateAbility().getSourceId()) : null;
            if (src == null) {
                continue;
            }
            String n = DeckMetrics.name(src, types());
            int at = OUTLETS.indexOf(n);
            int k = DeckMetrics.FAMILIAR.equals(n) && src.getZone() == Zone.ZONE_GRAVEYARD ? (out ? 9 : 0)
                : out && at >= 0 && src.getZone() == Zone.ZONE_BATTLEFIELD && (!n.equals(DeckMetrics.YAWGMOTH)
                    || c.getActivateAbility().getAbility().getPrinted().getIndex() == 1) ? 1 + at : Integer.MAX_VALUE;
            if (k < rank) {
                rank = k;
                best = i;
            }
        }
        return best;
    }

    @Override
    public List<Integer> apply(DecisionRequest r) {
        boolean priority = r.getType() == DecisionType.DECISION_TYPE_PRIORITY;
        if (r.getSeat() != seat) {
            return priority ? pass(r) : null;
        }
        asked++;
        if (priority) {
            if (r.getObservation().getStackCount() > 0) {
                return pass(r);
            }
            int go = continues(r);
            if (go < 0 || returns >= laps) {
                ended = go < 0 ? "no loop arm" : "laps";
                if (thenPass) {
                    return pass(r);
                }
                scriptOver = true;
                return null;
            }
            GameObject src = objects(r).get(r.getCandidates(go).getActivateAbility().getSourceId());
            returns += DeckMetrics.FAMILIAR.equals(DeckMetrics.name(src, types())) ? 1 : 0;
            return List.of(go);
        }
        Map<Long, GameObject> objects = objects(r);
        if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_CARDS && r.getConstraints().getMax() == 1) {
            for (String want : List.of(DeckMetrics.FAMILIAR, "Food")) { // the outlet's cost, the Familiar's cost
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    Candidate c = r.getCandidates(i);
                    GameObject o = objects.get(c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId());
                    if (o != null && o.getZone() == Zone.ZONE_BATTLEFIELD && want.equals(DeckMetrics.name(o, types()))) {
                        return List.of(i);
                    }
                }
            }
        }
        if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                Candidate c = r.getCandidates(i);
                if (c.hasTarget() && c.getTarget().hasPlayerSeat() && c.getTarget().getPlayerSeat() != seat) {
                    return List.of(i);
                }
            }
            return r.getConstraints().getMin() == 0 ? List.of() : null;
        }
        return null;
    }

    private static List<Integer> pass(DecisionRequest r) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (r.getCandidates(i).hasPass()) {
                return List.of(i);
            }
        }
        return null;
    }
}
