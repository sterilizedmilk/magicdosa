package magicdosa.agent.tools;

import forge.game.Game;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.agent.search.CanonicalKey;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Measurement only (lazy draws, docs/search-lazy-draw.md, 2026-12-18): in each search simulation, the root seat's tree
 * nodes after its own in-tree draws, their node key as the tree keys them and the same key with the drawn cards left out
 * (CanonicalKey.publicNode with the drawn objects hidden, the "undetermined card" a lazy draw would key by; hand size
 * stays). Per search it counts how often an after-draw node meets a key an earlier simulation already made (full key)
 * and how often it would (key without the drawn cards), and how many full keys one masked key splits into. Nothing here
 * answers a request or is read by a search. One simulation at a time.
 */
public final class DrawTrace implements ForgeSearchGame.CopyDecisionTrace {
    private final int seat;
    // per simulation
    private int drawnAtStart = -1;
    private int turnAtStart = -1;
    private int drawnSeen;          // draws since the root seen so far
    private int lastTurn = -1;
    private int lastTurnDrawn;
    private int earlierTurnsDrawn;
    private Set<Long> hand = new HashSet<>();
    private final Set<Long> drawn = new HashSet<>();
    private boolean pendingFirst;
    private int treeDraws;
    private int nodes;
    private int afterDraw;
    private int firstAfterDraw;
    private int namingDrawn;
    private int fullHits;
    private int maskedHits;
    private int fullHitsFirst;
    private int maskedHitsFirst;
    // per search
    private final Set<String> seenFull = new HashSet<>();
    private final Set<String> seenMasked = new HashSet<>();
    private final Map<String, Set<String>> split = new HashMap<>();
    private final long[] sum = new long[13];
    private long requests;
    private long withField;
    private int maxDrawn;

    public DrawTrace(int seat) {
        this.seat = seat;
    }

    private PlayerState me(DecisionRequest r) {
        for (PlayerState p : r.getObservation().getPlayersList()) {
            if (p.getSeat() == seat) {
                return p;
            }
        }
        return null;
    }

    private Set<Long> handOf(DecisionRequest r) {
        Set<Long> out = new HashSet<>();
        for (GameObject o : r.getObservation().getObjectsList()) {
            if (o.getZone() == Zone.ZONE_HAND && o.getOwnerSeat() == seat) {
                out.add(o.getId());
            }
        }
        return out;
    }

    /** Draws since the root, from cards_drawn_this_turn across the turns the walk saw. */
    private int drawsSinceRoot(DecisionRequest r) {
        PlayerState p = me(r);
        if (p == null || !p.hasCardsDrawnThisTurn()) {
            return drawnSeen;
        }
        int turn = (int) r.getObservation().getGame().getTurn();
        int now = p.getCardsDrawnThisTurn();
        if (drawnAtStart < 0) {
            drawnAtStart = now;
            turnAtStart = turn;
            lastTurn = turn;
            lastTurnDrawn = now;
            return 0;
        }
        if (turn != lastTurn) {
            earlierTurnsDrawn += lastTurnDrawn - (lastTurn == turnAtStart ? drawnAtStart : 0);
            lastTurn = turn;
        }
        lastTurnDrawn = now;
        return earlierTurnsDrawn + now - (turn == turnAtStart ? drawnAtStart : 0);
    }

    @Override
    public synchronized void accept(DecisionRequest r, DecisionResponse resp, String where, Game copy, ForgeGameSession session) {
        if (r.getSeat() != seat) {
            return;
        }
        PlayerState ps = me(r);
        requests++;
        withField += ps != null && ps.hasCardsDrawnThisTurn() ? 1 : 0;
        maxDrawn = Math.max(maxDrawn, ps != null ? ps.getCardsDrawnThisTurn() : 0);
        int d = drawsSinceRoot(r);
        Set<Long> now = handOf(r);
        if (d > drawnSeen) {
            Set<Long> fresh = new HashSet<>(now);
            fresh.removeAll(hand);
            drawn.addAll(fresh); // the cards that entered the hand while the count rose (a bounce in between: counted too)
            if (where.startsWith("tree") || where.equals("root")) {
                treeDraws += d - drawnSeen;
            }
            drawnSeen = d;
            pendingFirst = true;
        }
        drawn.retainAll(now); // a drawn card played or discarded is no longer in the hand
        hand = now;
        if (!where.startsWith("tree")) {
            if (where.equals("playout")) {
                pendingFirst = false;
            }
            return;
        }
        nodes++;
        if (drawn.isEmpty()) {
            pendingFirst = false;
            return;
        }
        afterDraw++;
        boolean first = pendingFirst;
        pendingFirst = false;
        if (first) {
            firstAfterDraw++;
        }
        boolean names = false;
        for (Candidate c : r.getCandidatesList()) {
            String s = com.google.protobuf.TextFormat.shortDebugString(c);
            for (long id : drawn) {
                if (s.matches(".*\\b(card_id|source_id|id): " + id + "\\b.*")) {
                    names = true;
                }
            }
        }
        if (names) {
            namingDrawn++;
        }
        String full = CanonicalKey.publicNode(r, Set.of()).key();
        String masked = CanonicalKey.publicNode(r, drawn).key();
        boolean fh = !seenFull.add(full);
        boolean mh = !seenMasked.add(masked);
        split.computeIfAbsent(masked, k -> new HashSet<>()).add(full);
        fullHits += fh ? 1 : 0;
        maskedHits += mh ? 1 : 0;
        if (first) {
            fullHitsFirst += fh ? 1 : 0;
            maskedHitsFirst += mh ? 1 : 0;
        }
    }

    /**
     * Ends a simulation: {@code tree draws, root-seat tree nodes, after a draw, first after a draw, naming a drawn card,
     * full-key hits, masked-key hits, first: full hits, masked hits, tree depth, all draws (playout too)}.
     */
    public synchronized String end(int treeSteps) {
        String out = treeDraws + "\t" + nodes + "\t" + afterDraw + "\t" + firstAfterDraw + "\t" + namingDrawn + "\t" + fullHits
            + "\t" + maskedHits + "\t" + fullHitsFirst + "\t" + maskedHitsFirst + "\t" + treeSteps + "\t" + drawnSeen;
        long[] v = {1, treeDraws > 0 ? 1 : 0, nodes, afterDraw, firstAfterDraw, namingDrawn, fullHits, maskedHits, fullHitsFirst,
            maskedHitsFirst, treeSteps, treeDraws > 0 ? treeSteps : 0, drawnSeen};
        for (int i = 0; i < v.length; i++) {
            sum[i] += v[i];
        }
        drawnAtStart = -1;
        turnAtStart = -1;
        drawnSeen = 0;
        lastTurn = -1;
        lastTurnDrawn = 0;
        earlierTurnsDrawn = 0;
        hand = new HashSet<>();
        drawn.clear();
        pendingFirst = false;
        treeDraws = nodes = afterDraw = firstAfterDraw = namingDrawn = fullHits = maskedHits = fullHitsFirst = maskedHitsFirst = 0;
        return out;
    }

    /**
     * The search's sums: {@code simulations, with a tree draw, nodes, after a draw, first after, naming drawn, full hits,
     * masked hits, first full hits, first masked hits, depth sum, depth sum of simulations with a tree draw, masked keys,
     * full keys under them}.
     */
    public synchronized String summary() {
        StringBuilder b = new StringBuilder();
        for (long x : sum) {
            b.append(x).append('\t');
        }
        int fullUnder = split.values().stream().mapToInt(Set::size).sum();
        return b.append(split.size()).append('\t').append(fullUnder).append('\t').append(requests).append('\t').append(withField)
            .append('\t').append(maxDrawn).toString();
    }
}
