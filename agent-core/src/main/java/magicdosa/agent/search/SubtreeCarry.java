package magicdosa.agent.search;

import magicdosa.protocol.v1.CarryOutcome;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Subtree carry-over between consecutive Gumbel searches of one seat (2026-12-06, user decision on item E: "공개정보가
 * 변동되었거나 상대가 탐색과 다른 행동을 하면 기존탐색 시뮬레이션을 없애버리고, 그 외에는 들고가는거지"; {@code
 * -Dmagicdosa.search.carry}, on by default; protocol 41; docs/search.md "Subtree carry-over").
 *
 * <p>The next search of the seat starts from the previous tree's subtree at the node the real game reached: below the
 * root action the seat played, every node of the seat whose tree key (the canonical public state, G5) equals the new
 * root's, merged into one root (the other seat's nodes are keyed by its own hidden cards, so one public state of ours
 * sits below as many of them as the samples dealt). The carried visits count toward the budget: the search runs
 * max(0, budget - carried) fresh simulations, none when the subtree already covers the budget. It starts afresh when:
 * <ul>
 *   <li>there is no previous search of the seat in this turn, a shadow recovery came since, the seat's answer took more
 *       than one candidate, or the new root is a multi-pick (its later steps are keyed by the previous request);</li>
 *   <li>public information changed since (a draw, a reveal, a shuffle, a library arranged, a card leaving a library or
 *       the other seat's hand): the carried simulations dealt hidden cards the seat now knows otherwise;</li>
 *   <li>the other seat acted (anything but passing priority) and the tree holds no node with the new root's public
 *       state below what it did;</li>
 *   <li>the tree holds no node with that public state (the search never got this far), or the nodes it holds offer other
 *       candidates (a fingerprint check, L3; counted apart).</li>
 * </ul>
 * A search that starts afresh may get {@link #FIRST_MULTIPLIER} times the budget (default 1).
 */
public final class SubtreeCarry {
    /** Whether carry-over is on ({@code -Dmagicdosa.search.carry}, default true; false: every Gumbel search is fresh). */
    public static volatile boolean ON = Boolean.parseBoolean(System.getProperty("magicdosa.search.carry", "true"));

    /** Budget multiplier of a search that starts afresh while carry-over is on ({@code carryFirstMultiplier}, 1). */
    public static volatile double FIRST_MULTIPLIER = Double.parseDouble(
        System.getProperty("magicdosa.search.carryFirstMultiplier", "1.0"));

    private SubtreeCarry() {
    }

    /** A seat's previous search: its tree, the node signatures of its game, the seat and the root action it played. */
    public record Previous(IsMcts.Tree tree, Function<String, String> signatures, int seat, String played,
                           Function<String, com.google.protobuf.Message> messages) {
        public Previous(IsMcts.Tree tree, Function<String, String> signatures, int seat, String played) {
            this(tree, signatures, seat, played, null);
        }
    }

    /** The new root as the previous tree names things: its node key, its signature, its actions' canonical names. */
    public interface Root {
        /** The root request's node key, as a tree node of the root seat would have it. */
        String rootNodeKey();

        /** The root's decision type and sorted canonical candidate names. */
        String rootNodeSignature();

        /** A root action's canonical name as a tree node names it ("done" as it is); null if unknown. */
        String rootNodeName(String rootAction);
    }

    /** The previous tree's nodes for the new root and whether some node had the key but other candidates. */
    public record Found(List<IsMcts.Node> nodes, long visits, boolean signatureMismatch, String mismatchSignature) {
        public Found(List<IsMcts.Node> nodes, long visits, boolean signatureMismatch) {
            this(nodes, visits, signatureMismatch, null);
        }
    }

    /** Diagnosis ({@code -Dmagicdosa.search.carryDebug}): print the two signatures of a fingerprint mismatch. */
    public static volatile boolean DEBUG = Boolean.getBoolean("magicdosa.search.carryDebug");

    /**
     * Every node of {@code prev.seat()} below the played root action whose key is {@code key} and whose signature is
     * {@code signature}. A multi-pick root answered with one candidate goes on through its "done" step.
     */
    public static Found find(Previous prev, String key, String signature) {
        IsMcts.Edge played = prev.tree().root.edges.get(prev.played());
        if (played == null || key == null) {
            return new Found(List.of(), 0, false);
        }
        Deque<Map.Entry<String, IsMcts.Node>> queue = new ArrayDeque<>();
        boolean continued = false;
        for (Map.Entry<String, IsMcts.Node> e : played.next.entrySet()) {
            IsMcts.Node n = e.getValue();
            if (n.continuation && n.seat == prev.seat()) {
                continued = true;
                IsMcts.Edge done = n.edges.get(ForgeSearchGame.DONE);
                if (done != null) {
                    queue.addAll(done.next.entrySet());
                }
            }
        }
        if (!continued) {
            queue.addAll(played.next.entrySet());
        }
        List<IsMcts.Node> out = new ArrayList<>();
        long visits = 0;
        boolean mismatch = false;
        String mismatchSig = null;
        Set<IsMcts.Node> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        while (!queue.isEmpty()) {
            Map.Entry<String, IsMcts.Node> q = queue.poll();
            IsMcts.Node n = q.getValue();
            if (!seen.add(n)) {
                continue;
            }
            if (!n.continuation && n.seat == prev.seat() && n.visits > 0) {
                String info = q.getKey().substring(q.getKey().indexOf('|') + 1);
                if (info.equals(key)) {
                    String sig = prev.signatures().apply(info);
                    if (sig != null && sig.equals(signature)) {
                        out.add(n);
                        visits += n.visits;
                        continue; // its own subtree comes with it
                    }
                    mismatch = true;
                    mismatchSig = sig;
                }
            }
            for (IsMcts.Edge e : n.edges.values()) {
                queue.addAll(e.next.entrySet());
            }
        }
        return new Found(out, visits, mismatch && out.isEmpty(), mismatchSig);
    }

    /** Diagnosis: the seat's node below the played action whose key message differs least from the root's. */
    private static void explainMiss(Previous prev, com.google.protobuf.Message root) {
        IsMcts.Edge played = prev.tree().root.edges.get(prev.played());
        if (played == null) {
            System.out.println("carry debug: not in tree: played arm missing " + prev.played());
            return;
        }
        Deque<Map.Entry<String, IsMcts.Node>> queue = new ArrayDeque<>(played.next.entrySet());
        Set<IsMcts.Node> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        List<magicdosa.agent.shadow.Fingerprint.Diff> best = null;
        int nodes = 0;
        while (!queue.isEmpty()) {
            Map.Entry<String, IsMcts.Node> q = queue.poll();
            if (!seen.add(q.getValue())) {
                continue;
            }
            IsMcts.Node n = q.getValue();
            if (!n.continuation && n.seat == prev.seat()) {
                com.google.protobuf.Message m = prev.messages().apply(q.getKey().substring(q.getKey().indexOf('|') + 1));
                if (m != null) {
                    nodes++;
                    List<magicdosa.agent.shadow.Fingerprint.Diff> d = magicdosa.agent.shadow.Fingerprint.diff(root, m);
                    if (best == null || d.size() < best.size()) {
                        best = d;
                    }
                }
            }
            for (IsMcts.Edge e : n.edges.values()) {
                queue.addAll(e.next.entrySet());
            }
        }
        System.out.println("carry debug: not in tree: seat nodes below the arm " + nodes + ", nearest "
            + (best == null ? "none" : best.size() + " diffs " + best.stream().limit(10).toList()));
    }

    /** One node with the summed statistics and the merged subtrees of {@code nodes} (none of them is changed). */
    static IsMcts.Node merge(Collection<IsMcts.Node> nodes) {
        IsMcts.Node head = null;
        for (IsMcts.Node n : nodes) {
            if (head == null || n.visits > head.visits) {
                head = n;
            }
        }
        IsMcts.Node out = new IsMcts.Node(head.seat, head.continuation);
        out.netValue = head.netValue;
        out.logits = head.logits == null ? null : new HashMap<>(head.logits);
        for (IsMcts.Node n : nodes) {
            out.visits += n.visits;
            if (n != head && n.logits != null) {
                if (out.logits == null) {
                    out.logits = new HashMap<>(n.logits);
                } else {
                    n.logits.forEach(out.logits::putIfAbsent);
                }
            }
            for (IsMcts.Edge e : n.edges.values()) {
                IsMcts.Edge to = out.edges.computeIfAbsent(e.action, a -> new IsMcts.Edge(a, e.rank));
                add(to, e);
            }
        }
        return out;
    }

    /** Adds {@code from}'s statistics and children to {@code to} (children of the same key merged). */
    static void add(IsMcts.Edge to, IsMcts.Edge from) {
        to.visits += from.visits;
        to.available += from.available;
        to.reward += from.reward;
        for (Map.Entry<String, IsMcts.Node> k : from.next.entrySet()) {
            IsMcts.Node there = to.next.get(k.getKey());
            to.next.put(k.getKey(), there == null ? merge(List.of(k.getValue())) : merge(List.of(there, k.getValue())));
        }
    }

    /** The carried subtree, applied to the new search's fresh root. */
    public static final class Carried {
        private final IsMcts.Node merged;
        private final Root next;
        private long nodes;

        Carried(IsMcts.Node merged, Root next) {
            this.merged = merged;
            this.next = next;
        }

        /** The merged node's visits (what the root may take over). */
        public long visits() {
            return merged.visits;
        }

        /** Tree nodes taken over below the root. */
        public long nodes() {
            return nodes;
        }

        /**
         * {@code fresh}'s edges with the merged node's statistics and subtrees by canonical name; identical candidates
         * ({@code arms}: member -> representative) pool into the representative's edge. The root's visits are the edges'
         * taken over (an action the new root does not offer is left behind).
         */
        IsMcts.Node root(IsMcts.Node fresh, Map<String, String> arms) {
            IsMcts.Node root = new IsMcts.Node(fresh.seat);
            for (IsMcts.Edge f : fresh.edges.values()) {
                root.edges.put(f.action, new IsMcts.Edge(f.action, f.rank));
            }
            Set<String> taken = new java.util.HashSet<>();
            for (IsMcts.Edge f : fresh.edges.values()) {
                String c = next.rootNodeName(f.action);
                IsMcts.Edge old = c == null ? null : merged.edges.get(c);
                if (old == null || !taken.add(c)) {
                    continue;
                }
                IsMcts.Edge to = root.edges.get(arms.getOrDefault(f.action, f.action));
                to.visits += old.visits;
                to.available += old.available;
                to.reward += old.reward;
                for (Map.Entry<String, IsMcts.Node> k : old.next.entrySet()) {
                    if (k.getValue().continuation) {
                        continue; // a multi-pick's later steps, keyed by the previous request
                    }
                    IsMcts.Node there = to.next.get(k.getKey());
                    to.next.put(k.getKey(), there == null ? k.getValue() : merge(List.of(there, k.getValue())));
                    nodes += count(k.getValue());
                }
                root.visits += old.visits;
            }
            return root;
        }

        private static long count(IsMcts.Node n) {
            long c = 1;
            for (IsMcts.Edge e : n.edges.values()) {
                for (IsMcts.Node m : e.next.values()) {
                    c += count(m);
                }
            }
            return c;
        }
    }

    /** The decision: carry (with what) or start afresh (why). */
    public record Decision(CarryOutcome outcome, Carried carried) {
        public boolean carries() {
            return carried != null;
        }
    }

    /**
     * Whether to carry: {@code events} are those since the previous search's root (exclusive) up to the new root
     * (inclusive), as the seat {@code viewer} sees them.
     */
    public static Decision decide(Previous prev, Root next, Collection<Event> events, int viewer) {
        if (prev == null || prev.played() == null) {
            return new Decision(CarryOutcome.CARRY_OUTCOME_NO_PREVIOUS, null);
        }
        if (publicInfoChanged(events, viewer)) {
            return new Decision(CarryOutcome.CARRY_OUTCOME_PUBLIC_INFO, null);
        }
        Found f = find(prev, next.rootNodeKey(), next.rootNodeSignature());
        if (f.nodes().isEmpty()) {
            if (DEBUG && f.signatureMismatch()) {
                System.out.println("carry debug: fingerprint mismatch\n  root: " + next.rootNodeSignature()
                    + "\n  node: " + f.mismatchSignature());
            }
            if (DEBUG && !f.signatureMismatch() && prev.messages() != null && next instanceof ForgeSearchGame g) {
                explainMiss(prev, g.rootNodeMessage());
            }
            return new Decision(f.signatureMismatch() ? CarryOutcome.CARRY_OUTCOME_FINGERPRINT
                : opponentActed(events, viewer) ? CarryOutcome.CARRY_OUTCOME_OPPONENT_ACTION
                : CarryOutcome.CARRY_OUTCOME_NOT_IN_TREE, null);
        }
        return new Decision(CarryOutcome.CARRY_OUTCOME_CARRIED, new Carried(merge(f.nodes()), next));
    }

    /**
     * Something hidden became known to {@code viewer} or was dealt anew: a card revealed (but a card played from a hand,
     * whose move tells), a card leaving a library (a draw, a mill, a search) or the other seat's hand, a library
     * shuffled or arranged.
     */
    public static boolean publicInfoChanged(Collection<Event> events, int viewer) {
        for (Event e : events) {
            switch (e.getBodyCase()) {
                case CARD_REVEALED -> {
                    if (e.getCardRevealed().getReason() != magicdosa.protocol.v1.RevealReason.REVEAL_REASON_PLAYED_FROM_HIDDEN) {
                        return true;
                    }
                }
                case ZONE_MOVE -> {
                    Zone from = e.getZoneMove().getFrom();
                    if (from == Zone.ZONE_LIBRARY || (from == Zone.ZONE_HAND && e.getZoneMove().getOwnerSeat() != viewer)) {
                        return true;
                    }
                }
                case LIBRARY_SHUFFLED, LIBRARY_ARRANGED -> {
                    return true;
                }
                default -> {
                }
            }
        }
        return false;
    }

    /**
     * Measurement only ({@code -Dmagicdosa.search.carryLost}, default off; docs/search-proven.md): for a root that starts
     * afresh because public information changed, the counts of what the previous tree held for it. Nothing here changes
     * the search: the tree is only read. Keys: "carry lost: public info, own draw only" or "... other" (searches), and
     * "carry lost: visits, own draw only" / "... other" (root visits a carry would have inherited; after an own draw
     * only nodes of simulations whose deal drew the same card match the new key).
     */
    public static volatile boolean LOST = Boolean.getBoolean("magicdosa.search.carryLost");

    public static Map<String, Integer> lostOnPublicInfo(Previous prev, Root next, Collection<Event> events, int viewer) {
        String kind = ownDrawOnly(events, viewer) ? "own draw only" : "other";
        Found f = find(prev, next.rootNodeKey(), next.rootNodeSignature());
        return Map.of("carry lost: public info, " + kind, 1, "carry lost: visits, " + kind, (int) f.visits(),
            "carry lost: matched, " + kind, f.nodes().isEmpty() ? 0 : 1);
    }

    /** Whether every public-information change in {@code events} is {@code viewer} drawing from its own library. */
    static boolean ownDrawOnly(Collection<Event> events, int viewer) {
        for (Event e : events) {
            if (!publicInfoChanged(List.of(e), viewer)) {
                continue;
            }
            if (e.getBodyCase() != Event.BodyCase.ZONE_MOVE || e.getZoneMove().getFrom() != Zone.ZONE_LIBRARY
                || e.getZoneMove().getTo() != Zone.ZONE_HAND || e.getZoneMove().getOwnerSeat() != viewer) {
                return false;
            }
        }
        return true;
    }

    /** The other seat did something other than passing priority (its own choices, casts, activations, combat). */
    public static boolean opponentActed(Collection<Event> events, int viewer) {
        for (Event e : events) {
            int seat = switch (e.getBodyCase()) {
                case PLAY_LAND -> (int) e.getPlayLand().getSeat();
                case CAST_SPELL -> (int) e.getCastSpell().getSeat();
                case ACTIVATE_ABILITY -> (int) e.getActivateAbility().getSeat();
                case ACTIVATE_MANA_ABILITY -> (int) e.getActivateManaAbility().getSeat();
                case DECLARE_ATTACKERS -> (int) e.getDeclareAttackers().getSeat();
                case DECLARE_BLOCKERS -> (int) e.getDeclareBlockers().getSeat();
                case RESOLUTION_CHOICE -> (int) e.getResolutionChoice().getSeat();
                case TRIGGER_ORDER -> (int) e.getTriggerOrder().getSeat();
                default -> -1;
            };
            if (seat >= 0 && seat != viewer && !e.getEngineHandled()) {
                return true;
            }
        }
        return false;
    }
}
