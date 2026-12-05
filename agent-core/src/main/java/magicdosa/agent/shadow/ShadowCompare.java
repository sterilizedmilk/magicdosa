package magicdosa.agent.shadow;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.phase.PhaseType;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.StateCopy;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.LogSink;
import magicdosa.adapter.forge.ReplayAiController;
import magicdosa.adapter.forge.ReplaySource;
import magicdosa.adapter.forge.SnapshotBuilder;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LibraryOrder;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.TurnStartSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Comparisons between the record and the shadow game: candidate lists in a comparable order, the kind of a
 * difference, event counts per body, the replay verdict, and the derived-input parity check (measurement). No state
 * of its own.
 */
final class ShadowCompare {
    private final ShadowGame shadowGame;

    ShadowCompare(ShadowGame shadowGame) {
        this.shadowGame = shadowGame;
    }

    /**
     * Phase 3: IS-MCTS on copies of the shadow game at the real request (a priority decision of the viewer), answered
     * in the real request's candidate order with the visit ratios and the search run. One candidate is not searched; a
     * search whose simulations all failed answers by the network alone (the random policy), recorded as such.
     */
    /** {@link Result#derivedParity}: on with {@code -Dmagicdosa.shadow.derivedParity=true}. */
    static final boolean DERIVED_PARITY = Boolean.getBoolean("magicdosa.shadow.derivedParity");

    /** The derived-input parts agent-core records on an answer (DecisionResponse fields), compared one by one. */
    private static final List<String> DERIVED_FIELDS = List.of("combat_summary", "available_mana",
        "opponent_available_mana", "derived_inputs", "candidate_outlooks");

    /**
     * Measurement only: the derived inputs the logged answer carries (read on the real game by the runner) against the
     * same reads on this shadow at the same decision; each message part compared field by field one level down
     * ({@code derived_inputs.my_library}, ...), candidate outlooks as a whole list. Leaves the shadow as it was
     * ({@code CombatFeatures.attach} reads only).
     */
    void derivedParity(DecisionRequest real, DecisionResponse recorded) {
        DecisionResponse empty = DecisionResponse.getDefaultInstance();
        if (magicdosa.agent.search.CombatFeatures.record(real, empty) != empty) {
            return; // the request itself carries them (agent-core's own log): nothing read on another game
        }
        boolean carries = recorded.hasCombatSummary() || recorded.hasAvailableMana() || recorded.hasOpponentAvailableMana()
            || recorded.hasDerivedInputs() || recorded.getCandidateOutlooksCount() > 0;
        if (!carries) {
            shadowGame.result.derivedParityAbsent++;
            return;
        }
        DecisionResponse mine = magicdosa.agent.search.CombatFeatures.record(
            magicdosa.agent.search.CombatFeatures.attach(real, shadowGame.game, shadowGame.session), empty);
        var desc = DecisionResponse.getDescriptor();
        for (String name : DERIVED_FIELDS) {
            var f = desc.findFieldByName(name);
            if (f.isRepeated()) {
                derivedCount(name, recorded.getField(f), mine.getField(f), real);
                continue;
            }
            com.google.protobuf.Message a = (com.google.protobuf.Message) recorded.getField(f);
            com.google.protobuf.Message b = (com.google.protobuf.Message) mine.getField(f);
            derivedCount(name + ".(set)", recorded.hasField(f), mine.hasField(f), real);
            for (var sf : f.getMessageType().getFields()) {
                derivedCount(name + "." + sf.getName(), a.getField(sf), b.getField(sf), real);
            }
        }
    }

    private void derivedCount(String key, Object real, Object shadow, DecisionRequest at) {
        boolean same = java.util.Objects.equals(real, shadow);
        shadowGame.result.derivedParity.computeIfAbsent(key, k -> new long[2])[same ? 0 : 1]++;
        if (!same && shadowGame.result.derivedParitySamples.size() < 40) {
            shadowGame.result.derivedParitySamples.add("decision " + at.getDecisionId() + " " + at.getType() + " turn "
                + at.getObservation().getGame().getTurn() + " " + key + ": real " + brief(real) + " | shadow " + brief(shadow));
        }
    }

    private static String brief(Object o) {
        String t = o instanceof com.google.protobuf.MessageOrBuilder m ? com.google.protobuf.TextFormat.shortDebugString(m)
            : String.valueOf(o);
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    static String candidateIds(DecisionRequest r) {
        List<String> out = new ArrayList<>();
        for (var c : r.getCandidatesList()) {
            out.add(c.hasTarget() ? "t" + c.getTarget().getEntityId() : String.valueOf(c.getCardId()));
        }
        return out.toString();
    }

    /**
     * A mana payment asked before its pool was put in the real order: its pool candidates were listed in the pool's
     * old order (a reask rebuilds the observation only). They take the pool's order now, as a request asked now lists
     * them; other candidates keep their places.
     */
    static DecisionRequest poolCandidatesInPoolOrder(DecisionRequest r) {
        if (r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MANA_PAYMENT) {
            return r;
        }
        List<String> pool = new ArrayList<>();
        for (var ps : r.getObservation().getPlayersList()) {
            if (ps.getSeat() == r.getSeat()) {
                ps.getManaPoolList().forEach(m -> pool.add(m.getColor() + "/" + m.getSourceId()));
            }
        }
        List<Integer> slots = new ArrayList<>();
        List<magicdosa.protocol.v1.Candidate> fromPool = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (r.getCandidates(i).hasPoolMana()) {
                slots.add(i);
                fromPool.add(r.getCandidates(i));
            }
        }
        java.util.function.ToIntFunction<magicdosa.protocol.v1.Candidate> at = c -> {
            int k = pool.indexOf(c.getPoolMana().getColor() + "/" + c.getPoolMana().getSourceId());
            return k < 0 ? Integer.MAX_VALUE : k;
        };
        List<magicdosa.protocol.v1.Candidate> sorted = new ArrayList<>(fromPool);
        sorted.sort(java.util.Comparator.comparingInt(at));
        if (sorted.equals(fromPool)) {
            return r;
        }
        DecisionRequest.Builder b = r.toBuilder();
        for (int i = 0; i < slots.size(); i++) {
            b.setCandidates(slots.get(i), sorted.get(i));
        }
        return b.build();
    }

    static DecisionRequest sortedCandidates(DecisionRequest r) {
        List<magicdosa.protocol.v1.Candidate> c = new ArrayList<>(r.getCandidatesList());
        c.sort(java.util.Comparator.comparing(com.google.protobuf.TextFormat::shortDebugString));
        return r.toBuilder().clearCandidates().addAllCandidates(c).build();
    }

    /** Event-log replay (Q19): did the shadow reproduce the logged game, the other seat's decisions included? */
    void replayVerdict() {
        int used = 0;
        for (int i = 0; i < shadowGame.opponentRecord.size(); i++) {
            if (i < shadowGame.opponentIdx || shadowGame.opponentUsed.contains(i)) {
                used++;
            }
        }
        shadowGame.result.opponentRecorded = shadowGame.opponentRecord.size();
        shadowGame.result.opponentReplayed = used;
        if (shadowGame.rec.gameOver != null && shadowGame.game.isGameOver()) {
            magicdosa.protocol.v1.GameOver mine = shadowGame.session.outcome().toBuilder().setGameId(shadowGame.rec.gameOver.getGameId()).build();
            shadowGame.result.endReal = com.google.protobuf.TextFormat.shortDebugString(shadowGame.rec.gameOver);
            shadowGame.result.endShadow = com.google.protobuf.TextFormat.shortDebugString(mine);
            shadowGame.result.sameEnd = mine.equals(shadowGame.rec.gameOver);
        }
        boolean allFirst = !shadowGame.firstTry.isEmpty() && shadowGame.firstTry.values().stream().allMatch(x -> x)
            && shadowGame.firstTry.size() == shadowGame.rec.decisions.size() - shadowGame.startDecisionIdx;
        shadowGame.result.reproduced = allFirst && shadowGame.result.recoveries1 + shadowGame.result.recoveries2 + shadowGame.result.recoveries3 == 0
            && used == shadowGame.opponentRecord.size() && shadowGame.result.replayMismatches.isEmpty() && shadowGame.result.sameEnd;
    }

    /** A difference as a kind: its level and path, without the decision, IDs, indices and values. */
    static String kind(String diff) {
        return diff.replaceAll("^decision \\d+ (\\S+) turn \\d+ (\\S+): ", "$1 $2 ")
            .replaceAll("^turn \\d+ start: ", "TURN-START ").replaceAll("#\\d+", "#").replaceAll("\\[\\d+\\]", "[]")
            .replaceAll(": real=.*", "").replaceAll(" \\(seq \\d+\\)", "");
    }

    static boolean sameBody(Event a, Event b) {
        return a.toBuilder().clearSeq().clearTurn().clearStep().build().equals(b.toBuilder().clearSeq().clearTurn().clearStep().build());
    }

    /** Diagnostic: the first turn whose events differ in number by kind between the real and the shadow stream. */
    void eventCounts(long fromSeq) {
        Map<Integer, Map<String, Integer>> real = new TreeMap<>(), shadow = new TreeMap<>();
        for (Event e : shadowGame.rec.events.tailMap(fromSeq, false).values()) {
            real.computeIfAbsent(e.getTurn(), k -> new TreeMap<>()).merge(e.getBodyCase().name(), 1, Integer::sum);
        }
        for (Event e : shadowGame.shadowEvents) {
            shadow.computeIfAbsent(e.getTurn(), k -> new TreeMap<>()).merge(e.getBodyCase().name(), 1, Integer::sum);
        }
        for (int turn : real.keySet()) {
            Map<String, Integer> a = real.get(turn), b = shadow.getOrDefault(turn, Map.of());
            if (!a.equals(b)) {
                Map<String, Integer> d = new TreeMap<>();
                a.forEach((k, n) -> d.merge(k, n, Integer::sum));
                b.forEach((k, n) -> d.merge(k, -n, Integer::sum));
                d.values().removeIf(n -> n == 0);
                shadowGame.sample(shadowGame.result.eventSamples, "turn " + turn + " event counts real-shadow: " + d);
                return;
            }
        }
    }
}
