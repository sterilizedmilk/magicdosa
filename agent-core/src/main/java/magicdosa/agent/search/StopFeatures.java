package magicdosa.agent.search;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;

import java.util.ArrayList;
import java.util.List;

/**
 * What the stop net ({@link magicdosa.agent.model.StopNet}, docs/stop-net.md) reads at a request of a simulation that
 * left the tree: is the position worth valuing here, or should the policy head play on. Only facts the rules give (the
 * stack, the step, lands, mana, bodies) and the shape of the play network's last answer. How good the position looks is
 * left out on purpose, only distances of values go in: a net that stops where the value is high would bias every Q upward.
 */
public final class StopFeatures {
    private static final List<DecisionType> TYPES = List.of(DecisionType.DECISION_TYPE_PRIORITY,
        DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, DecisionType.DECISION_TYPE_DECLARE_BLOCKERS,
        DecisionType.DECISION_TYPE_TARGET, DecisionType.DECISION_TYPE_CHOOSE_CARDS, DecisionType.DECISION_TYPE_CHOOSE_OPTION,
        DecisionType.DECISION_TYPE_TRIGGER_ORDER);
    /** By name: a model is loaded and checked before Forge starts, and Forge's enums need a started Forge. */
    private static final List<String> STEPS = List.of("UPKEEP", "DRAW", "MAIN1", "COMBAT_BEGIN",
        "COMBAT_DECLARE_ATTACKERS", "COMBAT_DECLARE_BLOCKERS", "COMBAT_DAMAGE", "COMBAT_END", "MAIN2", "END_OF_TURN");

    /** The inputs in order; a model names the list it was trained on and is refused when it differs. */
    public static final List<String> NAMES = names();

    private StopFeatures() {
    }

    private static List<String> names() {
        List<String> n = new ArrayList<>();
        for (DecisionType t : TYPES) {
            n.add("type_" + t.name().replace("DECISION_TYPE_", "").toLowerCase(java.util.Locale.ROOT));
        }
        for (String p : STEPS) {
            n.add("step_" + p.toLowerCase(java.util.Locale.ROOT));
        }
        n.addAll(List.of("asked_me", "my_turn", "stack", "stack_mine", "stack_theirs", "stack_spells", "stack_abilities",
            "resolving", "requests", "tree_steps", "candidates", "net_known", "net_age", "top_prior", "pass_prior", "entropy",
            "value_margin", "value_moved", "value_from_root", "life_me", "life_opp", "hand_me", "hand_opp", "lands_me",
            "lands_opp", "open_lands_me", "open_lands_opp", "land_in_hand", "land_drop_unused", "affordable",
            "creatures_me", "creatures_opp", "ready_power_me", "ready_creatures_me", "ready_creatures_opp", "power_opp",
            "spells_this_turn"));
        return List.copyOf(n);
    }

    /** The play network's last answer in this simulation, as the features use it. */
    static final class Net {
        double value = Double.NaN;
        double moved;
        double top;
        double pass;
        double entropy;
        int at;

        /** A new answer: priors over the step's candidates, the index of "pass" or "done" (-1 none), the root seat's value. */
        void answer(float[] p, int passIndex, double rootSeatValue, int request) {
            moved = Double.isNaN(value) ? 0 : Math.abs(rootSeatValue - value);
            value = rootSeatValue;
            top = 0;
            entropy = 0;
            for (float x : p) {
                top = Math.max(top, x);
                entropy -= x > 0 ? x * Math.log(x) : 0;
            }
            pass = passIndex < 0 ? 0 : p[passIndex];
            at = request;
        }
    }

    static float[] of(DecisionRequest r, Game g, int rootSeat, int requests, int treeSteps, Net net, double rootValue) {
        Player me = g.getRegisteredPlayers().get(rootSeat);
        Player opp = g.getRegisteredPlayers().get(1 - rootSeat);
        PhaseHandler ph = g.getPhaseHandler();
        float[] x = new float[NAMES.size()];
        int i = 0;
        for (DecisionType t : TYPES) {
            x[i++] = r.getType() == t ? 1 : 0;
        }
        String step = ph.getPhase() == null ? "" : ph.getPhase() == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE ? "COMBAT_DAMAGE"
            : ph.getPhase().name();
        for (String p : STEPS) {
            x[i++] = step.equals(p) ? 1 : 0;
        }
        int mine = 0;
        int spells = 0;
        int all = 0;
        for (SpellAbilityStackInstance s : g.getStack()) {
            all++;
            mine += s.getActivatingPlayer() == me ? 1 : 0;
            spells += s.isSpell() ? 1 : 0;
        }
        x[i++] = r.getSeat() == rootSeat ? 1 : 0;
        x[i++] = ph.getPlayerTurn() == me ? 1 : 0;
        x[i++] = all / 4f;
        x[i++] = mine / 4f;
        x[i++] = (all - mine) / 4f;
        x[i++] = spells / 4f;
        x[i++] = (all - spells) / 4f;
        x[i++] = g.getStack().isResolving() ? 1 : 0;
        x[i++] = Math.min(requests, 60) / 20f;
        x[i++] = Math.min(treeSteps, 60) / 20f;
        x[i++] = Math.min(r.getCandidatesCount(), 40) / 10f;
        boolean known = !Double.isNaN(net.value);
        x[i++] = known ? 1 : 0;
        x[i++] = known ? Math.min(requests - net.at, 20) / 10f : 0;
        x[i++] = (float) net.top;
        x[i++] = (float) net.pass;
        x[i++] = (float) net.entropy;
        x[i++] = known ? (float) Math.abs(2 * net.value - 1) : 0;
        x[i++] = (float) (10 * net.moved);
        x[i++] = known && !Double.isNaN(rootValue) ? (float) (10 * Math.abs(net.value - rootValue)) : 0;
        x[i++] = Math.max(-5, Math.min(40, me.getLife())) / 20f;
        x[i++] = Math.max(-5, Math.min(40, opp.getLife())) / 20f;
        x[i++] = me.getCardsIn(ZoneType.Hand).size() / 7f;
        x[i++] = opp.getCardsIn(ZoneType.Hand).size() / 7f;
        int openMe = open(me);
        x[i++] = me.getLandsInPlay().size() / 5f;
        x[i++] = opp.getLandsInPlay().size() / 5f;
        x[i++] = openMe / 5f;
        x[i++] = open(opp) / 5f;
        int lands = 0;
        int affordable = 0;
        for (Card c : me.getCardsIn(ZoneType.Hand)) {
            if (c.isLand()) {
                lands++;
            } else if (c.getCMC() <= openMe) {
                affordable++;
            }
        }
        x[i++] = lands / 3f;
        x[i++] = ph.getPlayerTurn() == me && lands > 0 && me.getLandsPlayedThisTurn() == 0 ? 1 : 0;
        x[i++] = affordable / 3f;
        int[] a = creatures(me);
        int[] b = creatures(opp);
        x[i++] = a[0] / 5f;
        x[i++] = b[0] / 5f;
        x[i++] = a[2] / 10f;
        x[i++] = a[1] / 5f;
        x[i++] = b[1] / 5f;
        x[i++] = b[3] / 10f;
        x[i++] = me.getSpellsCastThisTurn() / 3f;
        if (i != x.length) {
            throw new IllegalStateException(i + " features, " + x.length + " names");
        }
        return x;
    }

    private static int open(Player p) {
        int n = 0;
        for (Card c : p.getLandsInPlay()) {
            n += c.isUntapped() ? 1 : 0;
        }
        return n;
    }

    /** Creatures, untapped ones, the untapped ones' power, all power. */
    private static int[] creatures(Player p) {
        int[] n = new int[4];
        for (Card c : p.getCreaturesInPlay()) {
            int power = Math.max(0, c.getNetPower());
            n[0]++;
            n[3] += power;
            if (c.isUntapped()) {
                n[1]++;
                n[2] += power;
            }
        }
        return n;
    }
}
