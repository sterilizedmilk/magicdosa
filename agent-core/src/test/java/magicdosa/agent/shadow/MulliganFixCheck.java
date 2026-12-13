package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.LeafNetwork;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * Measurement only (2026-12-13, mulligan fixes F and A): the value-network MULLIGAN decisions of logged games, valued
 * again with the model of {@code -Dmagicdosa.search.leafModel}.
 * <ul>
 *   <li><b>parity</b> (fix F): the recorded keep value against the model's value of the shard row as it was logged
 *       (CombatFeatures.asEncoded of the logged request and answer) and of the row with the derived fields the shadow
 *       attaches at the start (taken from a template answer logged by the fixed build; the library summary computed for
 *       the position, PregameValue.library).</li>
 *   <li><b>tables</b> (fix A): per deck and play or draw, the 12-07 table (mean value of the BOTTOM_CARDS state over
 *       2,000 hands per level, dealt cards keeping their slot's characteristics and the real library summary, as the
 *       code before 06983ff dealt them) and the new one (MulliganTable.compute), plus V(7) = mean of max(keep, V(6))
 *       over 2,000 dealt sevens; then every decision's keep value against both, as decided by each.</li>
 * </ul>
 * One table per deck and play or draw stands for the per-match tables (they differ only by their hands' seed).
 * <pre>MulliganFixCheck &lt;out-prefix&gt; &lt;template.pb.gz&gt; &lt;tables yes|no&gt; &lt;logs.txt&gt;</pre>
 * logs.txt: one log path per line. Needs no Forge.
 */
public final class MulliganFixCheck {
    private MulliganFixCheck() {
    }

    static final int OLD_HANDS = 2000;

    record Decision(String file, DecisionRequest request, DecisionResponse response, int winner) {
    }

    public static void main(String[] args) throws Exception {
        Evaluator net = LeafNetwork.get();
        if (net == null) {
            throw new IllegalArgumentException("set -Dmagicdosa.search.leafModel");
        }
        String out = args[0];
        DecisionResponse template = template(Path.of(args[1]));
        boolean tables = args[2].equals("yes");
        List<String> logs = Files.readAllLines(Path.of(args[3])).stream().filter(s -> !s.isBlank()).toList();
        Map<String, Characteristics> cards = new TreeMap<>();
        List<Decision> decisions = new ArrayList<>();
        for (String log : logs) {
            List<LogRecord> recs = GameRecord.read(Path.of(log));
            int winner = -1;
            for (LogRecord r : recs) {
                if (r.hasGameOver()) {
                    winner = r.getGameOver().hasWinnerSeat() ? r.getGameOver().getWinnerSeat() : -1;
                }
            }
            for (LogRecord r : recs) {
                if (!r.hasDecision()) {
                    continue;
                }
                DecisionRecord d = r.getDecision();
                for (GameObject g : d.getRequest().getObservation().getObjectsList()) {
                    if (g.getZone() == Zone.ZONE_HAND && !g.getOracleId().isEmpty() && g.hasCharacteristics() && !g.getToken()) {
                        cards.putIfAbsent(g.getOracleId(), g.getCharacteristics());
                    }
                }
                if (d.getRequest().getType() == DecisionType.DECISION_TYPE_MULLIGAN && d.hasResponse()
                        && d.getResponse().getChosenCount() > 0) {
                    decisions.add(new Decision(Path.of(log).getFileName().toString(), d.getRequest(), d.getResponse(), winner));
                }
            }
        }
        System.out.println(decisions.size() + " MULLIGAN decisions, " + cards.size() + " cards known");
        PregameValue pv = new PregameValue(net, cards);
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(Path.of(out + "-parity.tsv")))) {
            w.println("file\tseat\tdecision\tdeck\ton_play\tmulls\thand\tlands\twon\trec_keep\tv_row\tv_fixed\tlibrary_known");
            for (Decision d : decisions) {
                if (d.response().getStepsCount() == 0 || !d.response().getSteps(0).getDiagnostics().hasMulligan()) {
                    continue; // not the table module's: no recorded keep value
                }
                DecisionRequest row = magicdosa.agent.search.CombatFeatures.asEncoded(d.request(), d.response());
                DecisionRequest fixed = fixed(d.request(), template, cards);
                int seat = d.request().getSeat();
                w.printf("%s\t%d\t%d\t%s\t%d\t%d\t%d\t%d\t%d\t%.5f\t%.5f\t%.5f\t%d%n", d.file(), seat,
                    d.request().getDecisionId(), deck(d.request()), onPlay(d.request()) ? 1 : 0,
                    PregameValue.mulligans(d.request().getObservation(), seat), hand(d.request()), lands(d.request(), cards),
                    d.winner() == seat ? 1 : 0, d.response().getSteps(0).getDiagnostics().getMulligan().getKeep(),
                    net.evaluate(PregameValue.header(row, row.getObservation())).value(),
                    net.evaluate(PregameValue.header(fixed, fixed.getObservation())).value(),
                    fixed.getObservation().getDerivedInputs().getMyLibrary().getCards() > 0 ? 1 : 0);
            }
        }
        if (!tables) {
            return;
        }
        // one table per deck and play or draw, from the first decision of each
        Map<String, double[]> byKey = new LinkedHashMap<>();
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(Path.of(out + "-tables.tsv")))) {
            w.println("deck\ton_play\told_v6\told_v5\told_v4\told_ms\tnew_v7\tnew_v6\tnew_v5\tnew_v4\tnew_evaluations\tnew_ms");
            for (Decision d : decisions) {
                String key = deck(d.request()) + "|" + onPlay(d.request());
                if (byKey.containsKey(key)) {
                    continue;
                }
                DecisionRequest q = fixed(d.request(), template, cards);
                long t0 = System.nanoTime();
                double[] old = oldTable(pv, q);
                long oldMs = (System.nanoTime() - t0) / 1_000_000;
                t0 = System.nanoTime();
                MulliganTable.Values v = MulliganTable.compute(pv, q);
                double v7 = v7(pv, q, v.v6());
                long newMs = (System.nanoTime() - t0) / 1_000_000;
                byKey.put(key, new double[] {old[0], old[1], old[2], v.v6(), v.v5(), v.v4(), v7});
                w.printf("%s\t%d\t%.5f\t%.5f\t%.5f\t%d\t%.5f\t%.5f\t%.5f\t%.5f\t%d\t%d%n", deck(d.request()),
                    onPlay(d.request()) ? 1 : 0, old[0], old[1], old[2], oldMs, v7, v.v6(), v.v5(), v.v4(), v.evaluations(), newMs);
                w.flush();
                System.out.println("table " + key + " done");
            }
        }
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(Path.of(out + "-decisions.tsv")))) {
            w.println("file\tseat\tdecision\tdeck\ton_play\tmulls\thand\tlands\twon\tkeep\told_mull\tnew_mull\told\tnew\tlive");
            for (Decision d : decisions) {
                int seat = d.request().getSeat();
                int m = PregameValue.mulligans(d.request().getObservation(), seat);
                if (m > 2) {
                    continue; // at four cards the seat keeps
                }
                DecisionRequest q = fixed(d.request(), template, cards);
                double keep = pv.bestBottom(q, q.getObservation(), seat, PregameValue.handIds(q.getObservation(), seat),
                    Math.max(0, hand(q) - (PregameValue.HAND - m))).value();
                double[] t = byKey.get(deck(d.request()) + "|" + onPlay(d.request()));
                double oldMull = t[m];
                double newMull = t[3 + m];
                boolean live = d.request().getCandidates(d.response().getChosen(0)).getKeep();
                w.printf("%s\t%d\t%d\t%s\t%d\t%d\t%d\t%d\t%d\t%.5f\t%.5f\t%.5f\t%s\t%s\t%s%n", d.file(), seat,
                    d.request().getDecisionId(), deck(d.request()), onPlay(d.request()) ? 1 : 0, m, hand(d.request()),
                    lands(d.request(), cards), d.winner() == seat ? 1 : 0, keep, oldMull, newMull,
                    keep >= oldMull ? "keep" : "mulligan", keep >= newMull ? "keep" : "mulligan", live ? "keep" : "mulligan");
            }
        }
    }

    /** The first value-network MULLIGAN answer of a log of the fixed build: the derived fields the shadow attached. */
    static DecisionResponse template(Path log) throws Exception {
        // a log still being written (the live run): read records up to the first value-network MULLIGAN
        List<LogRecord> recs = new ArrayList<>();
        try (var in = new java.util.zip.GZIPInputStream(new java.io.BufferedInputStream(Files.newInputStream(log)))) {
            LogRecord x;
            while ((x = LogRecord.parseDelimitedFrom(in)) != null) {
                recs.add(x);
                if (x.hasDecision() && x.getDecision().getRequest().getType() == DecisionType.DECISION_TYPE_MULLIGAN) {
                    break;
                }
            }
        } catch (java.io.EOFException e) {
            // truncated: what was read is enough if it holds the MULLIGAN
        }
        for (LogRecord r : recs) {
            if (r.hasDecision() && r.getDecision().getRequest().getType() == DecisionType.DECISION_TYPE_MULLIGAN
                    && r.getDecision().hasResponse() && r.getDecision().getResponse().getStepsCount() > 0
                    && r.getDecision().getResponse().getSteps(0).getDiagnostics().hasMulligan()) {
                DecisionResponse t = r.getDecision().getResponse();
                if (!t.hasDerivedInputs()) {
                    throw new IllegalStateException(log + ": the answer records no derived fields (not the fixed build?)");
                }
                return t;
            }
        }
        throw new IllegalStateException(log + ": no value-network MULLIGAN");
    }

    /** The logged request with the template's derived fields, the library summary computed for its position. */
    static DecisionRequest fixed(DecisionRequest r, DecisionResponse template, Map<String, Characteristics> cards) {
        DecisionRequest q = magicdosa.agent.search.CombatFeatures.asEncoded(r, template);
        Observation o = PregameValue.library(q.getObservation(), q.getSeat(), cards);
        return q.toBuilder().setObservation(o).build();
    }

    /** The 12-07 table: mean value of the BOTTOM_CARDS state after m mulligans over 2,000 hands, dealt as before. */
    static double[] oldTable(PregameValue pv, DecisionRequest r) {
        SplittableRandom rng = new SplittableRandom(r.getSeed() ^ 0x6D756C7461626C65L);
        int seat = r.getSeat();
        double[] out = new double[3];
        long[][] seeds = new long[3][OLD_HANDS];
        for (int level = 0; level < 3; level++) {
            for (int i = 0; i < OLD_HANDS; i++) {
                seeds[level][i] = rng.nextLong();
            }
        }
        for (int level = 0; level < 3; level++) {
            int m = level + 1;
            double sum = 0;
            for (int i = 0; i < OLD_HANDS; i += 32) {
                List<DecisionRequest> batch = new ArrayList<>();
                for (int h = i; h < Math.min(OLD_HANDS, i + 32); h++) {
                    Observation dealt = oldDeal(r.getObservation(), seat, new SplittableRandom(seeds[level][h]), m);
                    batch.add(PregameValue.bottomState(r, dealt, seat, m));
                }
                for (double v : pv.values(batch)) {
                    sum += v;
                }
            }
            out[level] = sum / OLD_HANDS;
        }
        return out;
    }

    /** V(7): mean of max(keep, V(6)) over 2,000 sevens dealt from the seat's 60 (their own characteristics). */
    static double v7(PregameValue pv, DecisionRequest r, double v6) {
        SplittableRandom rng = new SplittableRandom(r.getSeed() ^ 0x7637L);
        List<Observation> positions = new ArrayList<>();
        double sum = 0;
        for (int i = 0; i < OLD_HANDS; i++) {
            positions.add(PregameValue.deal(r.getObservation(), r.getSeat(), new SplittableRandom(rng.nextLong()), 0, pv.cards()));
            if (positions.size() == 32 || i == OLD_HANDS - 1) {
                for (double v : pv.values(r, positions)) {
                    sum += Math.max(v, v6);
                }
                positions.clear();
            }
        }
        return sum / OLD_HANDS;
    }

    /** PregameValue.deal as it was before 06983ff: hidden cards kept their characteristics, the library summary stayed. */
    static Observation oldDeal(Observation o, int seat, SplittableRandom rng, int mulligans) {
        List<String> deck = PregameValue.deck(o, seat);
        for (int i = deck.size() - 1; i > 0; i--) {
            Collections.swap(deck, i, rng.nextInt(i + 1));
        }
        Observation.Builder b = o.toBuilder();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < b.getObjectsCount(); i++) {
            GameObject g = b.getObjects(i);
            if (g.getOwnerSeat() == seat && (g.getZone() == Zone.ZONE_HAND || g.getZone() == Zone.ZONE_LIBRARY)) {
                b.setObjects(i, g.toBuilder().setZone(Zone.ZONE_LIBRARY).clearOracleId().setFace(0).clearLibraryPosition()
                    .clearPosition().build());
                if (g.getZone() == Zone.ZONE_HAND) {
                    slots.add(0, i);
                } else {
                    slots.add(i);
                }
            }
        }
        int n = Math.min(PregameValue.HAND, slots.size());
        for (int k = 0; k < n; k++) {
            int i = slots.get(k);
            b.setObjects(i, b.getObjects(i).toBuilder().setZone(Zone.ZONE_HAND).setOracleId(deck.get(k)).setFace(1));
        }
        for (int i = 0; i < b.getPlayersCount(); i++) {
            PlayerState p = b.getPlayers(i);
            if (p.getSeat() == seat) {
                b.setPlayers(i, p.toBuilder().setHandSize(n).setLibrarySize(slots.size() - n).setMulligans(mulligans));
            }
        }
        return b.build();
    }

    static String deck(DecisionRequest r) {
        for (var mp : r.getObservation().getMatch().getPlayersList()) {
            if (mp.getSeat() == r.getSeat()) {
                return mp.getDeckName();
            }
        }
        return "?";
    }

    static boolean onPlay(DecisionRequest r) {
        return r.getObservation().getMatch().getStartingSeat() == r.getSeat();
    }

    static int hand(DecisionRequest r) {
        return PregameValue.handIds(r.getObservation(), r.getSeat()).size();
    }

    static int lands(DecisionRequest r, Map<String, Characteristics> cards) {
        int n = 0;
        for (GameObject g : r.getObservation().getObjectsList()) {
            if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() == r.getSeat()) {
                Characteristics ch = g.hasCharacteristics() ? g.getCharacteristics() : cards.get(g.getOracleId());
                n += ch != null && ch.getTypesList().contains("Land") ? 1 : 0;
            }
        }
        return n;
    }
}
