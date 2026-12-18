package magicdosa.agent.tools;

import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.model.OnnxEvaluator;
import magicdosa.agent.shadow.GameRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Zone;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Offline check (docs/scry-top.md, step 0, measurement only): does the value network read the card a seat knows on top
 * of its library? For each single-card scry or surveil of a self-play log where the seat kept the card on top, the
 * seat's next request that still shows that card on top is evaluated as recorded, then with the top card's identity
 * swapped for other cards of the same deck seen in scries (the opposite land-ness), three ways: identity and the
 * derived {@code land_next} together, identity alone, {@code land_next} alone.
 * <p>
 * {@code ScryTopProbe <model.onnx> <rows.tsv> <out.tsv> [alternatives per row, default 3]}; rows.tsv: log, scry decision
 * id, seat, deck, card, is_land, kept, short, lands in play, lands in hand, own turns, kind.
 */
public final class ScryTopProbe {
    record Row(String log, long decision, int seat, String deck, String card, boolean land, boolean kept, String rest) {}

    record Template(GameObject object, boolean land) {}

    public static void main(String[] args) throws Exception {
        int alternatives = args.length > 3 ? Integer.parseInt(args[3]) : 3;
        Map<String, List<Row>> byLog = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8)) {
            String[] f = line.split("\t");
            Row r = new Row(f[0], Long.parseLong(f[1]), Integer.parseInt(f[2]), f[3], f[4], f[5].equals("1"), f[6].equals("1"),
                String.join("\t", java.util.Arrays.copyOfRange(f, 7, f.length)));
            byLog.computeIfAbsent(r.log(), k -> new ArrayList<>()).add(r);
        }
        // pass 1: the seen cards of the scries, by deck and name (their library objects are the swap templates)
        Map<String, TreeMap<String, Template>> templates = new TreeMap<>();
        Map<String, List<LogRecord>> cache = new LinkedHashMap<>();
        for (var e : byLog.entrySet()) {
            List<LogRecord> recs = GameRecord.read(Path.of(e.getKey()));
            Map<Long, DecisionRequest> asked = new java.util.HashMap<>();
            for (LogRecord r : recs) {
                if (r.hasDecision() && r.getDecision().hasRequest()) {
                    asked.put(r.getDecision().getRequest().getDecisionId(), r.getDecision().getRequest());
                }
            }
            for (Row row : e.getValue()) {
                DecisionRequest q = asked.get(row.decision());
                GameObject seen = q == null ? null : seenCard(q);
                if (seen != null) {
                    templates.computeIfAbsent(row.deck(), k -> new TreeMap<>()).putIfAbsent(row.card(), new Template(seen, row.land()));
                }
            }
        }
        System.out.println("templates: " + templates.entrySet().stream().map(t -> t.getKey() + " " + t.getValue().size()).toList());
        int done = 0, noNext = 0;
        try (OnnxEvaluator net = new OnnxEvaluator(Path.of(args[0]), new Encoder(Vocab.load()));
             PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8))) {
            out.println("log\tdecision\tseat\tdeck\tcard\tis_land\tshort\tlands_bf\tlands_hand\town_turns\tkind\tnext_decision\tnext_type"
                + "\tv0\tv_swap\tv_identity\tv_feature\tn_alt");
            for (var e : byLog.entrySet()) {
                List<LogRecord> recs = GameRecord.read(Path.of(e.getKey()));
                for (Row row : e.getValue()) {
                    if (!row.kept()) {
                        continue;
                    }
                    Template self = templates.getOrDefault(row.deck(), new TreeMap<>()).get(row.card());
                    DecisionRequest next = self == null ? null : nextWithTop(recs, row, self.object().getOracleId());
                    if (next == null) {
                        noNext++;
                        continue;
                    }
                    List<Template> alts = new ArrayList<>();
                    for (var t : templates.get(row.deck()).entrySet()) {
                        if (t.getValue().land() != row.land() && alts.size() < alternatives) {
                            alts.add(t.getValue());
                        }
                    }
                    if (alts.isEmpty()) {
                        continue;
                    }
                    double v0 = net.evaluate(next).value();
                    double swap = 0, identity = 0;
                    for (Template t : alts) {
                        swap += net.evaluate(swapTop(next, row.seat(), t, true)).value();
                        identity += net.evaluate(swapTop(next, row.seat(), t, false)).value();
                    }
                    double feature = net.evaluate(flipFeature(next, !row.land())).value();
                    out.printf("%s\t%d\t%d\t%s\t%s\t%d\t%s\t%d\t%s\t%.6f\t%.6f\t%.6f\t%.6f\t%d%n", e.getKey(), row.decision(), row.seat(),
                        row.deck(), row.card(), row.land() ? 1 : 0, row.rest(), next.getDecisionId(), next.getType().name(), v0,
                        swap / alts.size(), identity / alts.size(), feature, alts.size());
                    done++;
                }
            }
        }
        System.out.println("rows evaluated " + done + ", kept rows without a later request showing the card on top " + noNext);
    }

    /** The single card a scry request shows: its first candidate's card. */
    static GameObject seenCard(DecisionRequest q) {
        for (var c : q.getCandidatesList()) {
            if (c.hasCardId()) {
                for (GameObject g : q.getObservation().getObjectsList()) {
                    if (g.getId() == c.getCardId()) {
                        return g;
                    }
                }
            }
        }
        return null;
    }

    /** The seat's own library object known on top, or null. */
    static GameObject top(DecisionRequest q, int seat) {
        for (GameObject g : q.getObservation().getObjectsList()) {
            if (g.getZone() == Zone.ZONE_LIBRARY && g.getOwnerSeat() == seat && g.hasLibraryPosition()
                    && g.getLibraryPosition().hasFromTop() && g.getLibraryPosition().getFromTop() == 0) {
                return g;
            }
        }
        return null;
    }

    /** The seat's first request after the scry that shows the scried card on top (within the next 40 of its requests). */
    static DecisionRequest nextWithTop(List<LogRecord> recs, Row row, String oracle) {
        boolean after = false;
        int looked = 0;
        for (LogRecord r : recs) {
            if (!r.hasDecision() || !r.getDecision().hasRequest()) {
                continue;
            }
            DecisionRequest q = magicdosa.agent.search.CombatFeatures.asEncoded(r.getDecision().getRequest(),
                r.getDecision().getResponse()); // as agent-core encoded it (derived inputs from the answer)
            if (q.getDecisionId() == row.decision()) {
                after = true;
                continue;
            }
            if (!after || q.getSeat() != row.seat() || q.getCandidatesCount() == 0) {
                continue;
            }
            if (++looked > 40) {
                return null;
            }
            GameObject t = top(q, row.seat());
            if (t != null && t.getOracleId().equals(oracle)) {
                return q;
            }
            if (t == null) {
                return null; // drawn or moved: the top is no longer known
            }
        }
        return null;
    }

    /** The request with the seat's known top card shown as {@code t}'s card; {@code withFeature}: land_next follows. */
    static DecisionRequest swapTop(DecisionRequest q, int seat, Template t, boolean withFeature) {
        DecisionRequest.Builder b = q.toBuilder();
        var o = b.getObservationBuilder();
        for (int i = 0; i < o.getObjectsCount(); i++) {
            GameObject g = o.getObjects(i);
            if (g.getZone() == Zone.ZONE_LIBRARY && g.getOwnerSeat() == seat && g.hasLibraryPosition()
                    && g.getLibraryPosition().hasFromTop() && g.getLibraryPosition().getFromTop() == 0) {
                GameObject src = t.object();
                GameObject.Builder s = g.toBuilder().setOracleId(src.getOracleId()).setFace(src.getFace());
                if (src.hasCharacteristics()) {
                    s.setCharacteristics(src.getCharacteristics());
                } else {
                    s.clearCharacteristics();
                }
                if (src.hasTokenFallback()) {
                    s.setTokenFallback(src.getTokenFallback());
                } else {
                    s.clearTokenFallback();
                }
                o.setObjects(i, s);
            }
        }
        DecisionRequest swapped = b.build();
        return withFeature ? flipFeature(swapped, t.land()) : swapped;
    }

    /** The request with the derived next-draw land chance set to {@code land} (when the request has it). */
    static DecisionRequest flipFeature(DecisionRequest q, boolean land) {
        if (!q.getObservation().getDerivedInputs().hasMyLibrary()) {
            return q;
        }
        DecisionRequest.Builder b = q.toBuilder();
        b.getObservationBuilder().getDerivedInputsBuilder().getMyLibraryBuilder().setLandNext(land ? 1f : 0f);
        return b.build();
    }
}
