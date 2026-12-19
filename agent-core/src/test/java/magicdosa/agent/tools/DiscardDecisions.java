package magicdosa.agent.tools;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Measurement only: an agent seat's searched card choices from the opponent's hand (Thoughtseize, Inquisition of
 * Kozilek and the like) in recorded logs, engine facts only. One line per decision: log, seat, decision id, decks,
 * turn, source spell, and per candidate its name, whether the opponent's public mana pays its cost now (derived
 * inputs), and whether it left the opponent's hand before the deciding seat's next turn; the recorded answer.
 * <p>
 * {@code DiscardDecisions <out.tsv> <dir>...}; run with forge-gui as the working directory (card names).
 */
public final class DiscardDecisions {
    public static void main(String[] args) throws java.io.IOException {
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(Path.of("res/cardsfolder"));
        try (var out = new java.io.PrintStream(args[0], java.nio.charset.StandardCharsets.UTF_8)) {
            for (int a = 1; a < args.length; a++) {
                try (var s = Files.walk(Path.of(args[a]))) {
                    for (Path f : s.filter(p -> p.toString().endsWith(".pb.gz") && !BehaviorMetrics.crashedCopy(p)).sorted().toList()) {
                        scan(f, types, out);
                    }
                }
            }
        }
    }

    private static void scan(Path f, BehaviorMetrics.Types types, java.io.PrintStream out) throws java.io.IOException {
        List<LogRecord> records = LogText.read(f);
        var h = records.get(0).getHeader();
        for (int i = 0; i < records.size(); i++) {
            LogRecord r = records.get(i);
            if (!r.hasDecision() || r.getDecision().getResponse().getStepsCount() == 0) {
                continue;
            }
            DecisionRequest q = r.getDecision().getRequest();
            int seat = q.getSeat();
            var st = r.getDecision().getResponse().getSteps(0);
            if (q.getType() != DecisionType.DECISION_TYPE_CHOOSE_CARDS || !h.getAgentSeatsList().contains(seat)
                    || !st.getMethod().hasRan() || q.getCandidatesCount() < 2) {
                continue;
            }
            Map<Long, GameObject> obj = new HashMap<>();
            q.getObservation().getObjectsList().forEach(o -> obj.put(o.getId(), o));
            boolean oppHand = true;
            for (var c : q.getCandidatesList()) {
                GameObject o = obj.get(c.getCardId());
                oppHand &= o != null && o.getZone() == Zone.ZONE_HAND && o.getOwnerSeat() != seat && !o.getOracleId().isEmpty();
            }
            if (!oppHand) {
                continue;
            }
            Map<Long, Boolean> castable = new HashMap<>();
            q.getObservation().getDerivedInputs().getOpponentCastableList().forEach(c -> castable.put(c.getId(), c.getCastable()));
            int turn = q.getObservation().getGame().getTurn();
            // the deciding seat's first request of a turn at least two later (its next turn when it decides on its own turn)
            DecisionRequest later = null;
            for (int j = i + 1; j < records.size() && later == null; j++) {
                LogRecord n = records.get(j);
                if (n.hasDecision() && n.getDecision().getRequest().getSeat() == seat
                        && n.getDecision().getRequest().getObservation().getGame().getTurn() >= turn + 2) {
                    later = n.getDecision().getRequest();
                }
            }
            java.util.Set<Long> handLater = new java.util.HashSet<>();
            if (later != null) {
                later.getObservation().getObjectsList().stream().filter(o -> o.getZone() == Zone.ZONE_HAND && o.getOwnerSeat() != seat)
                    .forEach(o -> handLater.add(o.getId()));
            }
            List<String> cands = new ArrayList<>();
            for (var c : q.getCandidatesList()) {
                GameObject o = obj.get(c.getCardId());
                String name = DeckMetrics.name(o, types).replaceAll("[\\t;|]", " ");
                String left = later == null ? "?" : handLater.contains(o.getId()) ? "kept" : "left";
                cands.add(name + "|" + (castable.containsKey(o.getId()) ? (castable.get(o.getId()) ? "pay" : "nopay") : "?") + "|" + left);
            }
            String source = q.getContext().hasSpell() ? LogText.cardName(q.getContext().getSpell().getCard().getOracleId(),
                q.getContext().getSpell().getCard().getFace()) : "";
            if (source.isEmpty()) {
                long sid = q.getContext().getSourceId();
                GameObject so = obj.get(sid);
                source = so != null ? DeckMetrics.name(so, types) : "";
                for (var s : q.getObservation().getStackList()) {
                    if (source.isEmpty() && s.getId() == sid && s.hasSpell()) {
                        source = LogText.cardName(s.getSpell().getCard().getOracleId(), s.getSpell().getCard().getFace());
                    }
                }
            }
            String chosen = r.getDecision().getResponse().getChosenList().stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
            out.println(String.join("\t", f.toString().replace('\\', '/'), String.valueOf(seat), String.valueOf(q.getDecisionId()),
                BehaviorMetrics.deck(h, seat), BehaviorMetrics.deck(h, 1 - seat), String.valueOf(turn),
                source.replaceAll("\\t", " "), String.valueOf(q.getConstraints().getMax()), chosen, String.join(";", cands)));
        }
    }
}
