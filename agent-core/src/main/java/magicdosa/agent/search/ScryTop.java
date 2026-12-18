package magicdosa.agent.search;

import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.NetworkInput;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Prototype (docs/scry-top.md, 2026-12-18 user request "점술할지 판단할때 덱탑 확률 계산하게하자 / 어떤카드면 그대로 두고
 * 어떤카드는 내릴지 물어보면 최종확률이 나올거아냐"; off by default, recording and measurement only): the distribution of a
 * seat's next draw after it scries or surveils {@code n} cards, with the keep-or-put-away answer for each card it could
 * see taken from our own network.
 * <p>
 * From the request alone (engine-neutral): the seat's unknown library by card is its current deck minus its cards seen
 * outside the library and the library cards whose place it knows ({@code p_c}, card count over unknown cards; a known
 * top card decides). For each card {@code c} the value network values the request twice, with {@code c} known on top
 * (kept) and with {@code c} put away (bottom for a scry, graveyard for a surveil); the keep chance is
 * {@code k_c = (1 - mix) sigmoid((V_keep - V_away) / temperature) + mix / 2}. For one card the next draw is
 * {@code q_c = p_c k_c + sum_d p_d (1 - k_d) (n_c - [c = d]) / (N - 1)}; for {@code n} cards each seen card is kept or put
 * away on its own, the first kept one drawn ({@code q_c = p_c k_c (1 + a + ... + a^(n-1)) + a^n p_c},
 * {@code a = sum_d p_d (1 - k_d)}, cards drawn with replacement: an approximation, documented). Land-ness comes from
 * the card's characteristics (its printed types), never from a card list.
 * <p>
 * Nothing here is read by a decision unless a later encoder version takes {@link Result#landAfter} as an input (that
 * needs the user's approval); evaluation count, not time, bounds the cost.
 */
public final class ScryTop {
    private ScryTop() {
    }

    /** Prototype switch ({@code -Dmagicdosa.scryTop}); off by default. */
    public static final boolean ON = Boolean.getBoolean("magicdosa.scryTop");
    public static final double TEMPERATURE = Double.parseDouble(System.getProperty("magicdosa.scryTop.temperature", "0.02"));
    public static final double MIX = Double.parseDouble(System.getProperty("magicdosa.scryTop.mix", "0.1"));

    /** One card of the unknown library: its count, whether it is a land, the keep chance and the next-draw chance. */
    public record CardOdds(String oracleId, int count, boolean land, double p, double vKeep, double vAway, double keep, double q) {}

    /** The next draw before and after the scry, by card, and the network evaluations it took. */
    public record Result(List<CardOdds> cards, double landBefore, double landAfter, int unknown, int evaluations,
                         boolean topKnown) {}

    /**
     * The next-draw distribution after {@code seat} scries ({@code toGraveyard} false) or surveils {@code n} cards, at
     * the state of {@code r} (a request of {@code seat}). {@code template}: an observation object with the card's identity
     * and characteristics for an oracle id (null when unknown: that card is left out of the keep question and kept at
     * the base odds); {@code net}: the value network. Null when the seat's library cannot be read from the request.
     */
    public static Result compute(DecisionRequest r, int seat, int n, boolean toGraveyard, Function<String, GameObject> template,
                                 Evaluator net, double temperature, double mix) {
        Map<String, Integer> unknown = unknownLibrary(r, seat);
        if (unknown == null) {
            return null;
        }
        int total = 0;
        for (int c : unknown.values()) {
            total += c;
        }
        GameObject known = knownTop(r, seat);
        if (known != null || total == 0) {
            // the top is known: the scry sees it (nothing to ask for one card; left as it is)
            boolean land = known != null && isLand(known);
            return new Result(List.of(), land ? 1 : 0, land ? 1 : 0, total, 0, known != null);
        }
        List<String> names = new ArrayList<>(unknown.keySet());
        List<DecisionRequest> asks = new ArrayList<>();
        List<Boolean> lands = new ArrayList<>();
        for (String c : names) {
            GameObject t = template.apply(c);
            lands.add(t != null && isLand(t));
            if (t == null) {
                continue;
            }
            int landsRest = 0;
            for (int i = 0; i < names.size(); i++) {
                GameObject u = template.apply(names.get(i));
                if (u != null && isLand(u)) {
                    landsRest += unknown.get(names.get(i)) - (names.get(i).equals(c) ? 1 : 0);
                }
            }
            asks.add(withCard(r, seat, t, true, toGraveyard, 1f * (isLand(t) ? 1 : 0), true));
            asks.add(withCard(r, seat, t, false, toGraveyard, total <= 1 ? 0f : (float) landsRest / (total - 1), false));
        }
        List<Double> values = values(net, asks);
        List<double[]> kv = new ArrayList<>();
        int k = 0;
        for (String c : names) {
            if (template.apply(c) == null) {
                kv.add(new double[] {Double.NaN, Double.NaN, 1});
                continue;
            }
            double keep = values.get(k++), away = values.get(k++);
            double s = 1 / (1 + Math.exp(-(keep - away) / temperature));
            kv.add(new double[] {keep, away, (1 - mix) * s + mix / 2});
        }
        double a = 0;
        for (int i = 0; i < names.size(); i++) {
            a += unknown.get(names.get(i)) / (double) total * (1 - kv.get(i)[2]);
        }
        List<CardOdds> out = new ArrayList<>();
        double landBefore = 0, landAfter = 0;
        for (int i = 0; i < names.size(); i++) {
            String c = names.get(i);
            int count = unknown.get(c);
            double p = count / (double) total;
            double keep = kv.get(i)[2];
            double q;
            if (n <= 1) {
                double away = 0;
                for (int j = 0; j < names.size(); j++) {
                    int cj = unknown.get(names.get(j));
                    double rest = total <= 1 ? 0 : (count - (j == i ? 1 : 0)) / (double) (total - 1);
                    away += cj / (double) total * (1 - kv.get(j)[2]) * rest;
                }
                q = p * keep + away;
            } else {
                double geo = 0, an = 1;
                for (int m = 0; m < n; m++) {
                    geo += an;
                    an *= a;
                }
                q = p * keep * geo + an * p;
            }
            out.add(new CardOdds(c, count, lands.get(i), p, kv.get(i)[0], kv.get(i)[1], keep, q));
            if (lands.get(i)) {
                landBefore += p;
                landAfter += q;
            }
        }
        double sum = out.stream().mapToDouble(CardOdds::q).sum(); // n > 1 approximation: renormalized
        if (sum > 0 && Math.abs(sum - 1) > 1e-9) {
            landAfter /= sum;
            List<CardOdds> norm = new ArrayList<>();
            for (CardOdds o : out) {
                norm.add(new CardOdds(o.oracleId(), o.count(), o.land(), o.p(), o.vKeep(), o.vAway(), o.keep(), o.q() / sum));
            }
            out = norm;
        }
        return new Result(out, landBefore, landAfter, total, asks.size(), false);
    }

    /** The value network's values of the requests (one padded batch when the network takes inputs). */
    static List<Double> values(Evaluator net, List<DecisionRequest> asks) {
        List<Double> out = new ArrayList<>();
        List<NetworkInput> xs = new ArrayList<>();
        for (DecisionRequest q : asks) {
            NetworkInput x = net.input(q, List.of(0), List.of());
            if (x == null) {
                xs = null;
                break;
            }
            xs.add(x);
        }
        if (xs != null && !xs.isEmpty()) {
            for (Evaluator.Evaluation e : net.evaluateBatch(xs)) {
                out.add(e.value());
            }
            return out;
        }
        for (DecisionRequest q : asks) {
            out.add(net.evaluate(q, List.of(0), List.of()).value());
        }
        return out;
    }

    /** Whether an observation object is a land by its printed types. */
    public static boolean isLand(GameObject g) {
        return g.getCharacteristics().getTypesList().contains("Land");
    }

    /** The seat's library object known on top, or null. */
    static GameObject knownTop(DecisionRequest r, int seat) {
        for (GameObject g : r.getObservation().getObjectsList()) {
            if (g.getZone() == Zone.ZONE_LIBRARY && g.getOwnerSeat() == seat && g.hasLibraryPosition()
                    && g.getLibraryPosition().hasFromTop() && g.getLibraryPosition().getFromTop() == 0 && !g.getOracleId().isEmpty()) {
                return g;
            }
        }
        return null;
    }

    /**
     * The seat's unknown library by oracle id: its current deck (the match context) minus its own cards whose identity the
     * request shows outside the library and its library cards whose place it knows. Null without a deck list.
     */
    public static Map<String, Integer> unknownLibrary(DecisionRequest r, int seat) {
        var ctx = r.getObservation().getMatch();
        MatchPlayer me = null;
        for (MatchPlayer p : ctx.getPlayersList()) {
            if (p.getSeat() == seat) {
                me = p;
            }
        }
        if (me == null) {
            return null;
        }
        Map<String, Integer> left = new LinkedHashMap<>();
        for (CardCount c : me.getCurrentDeckCount() > 0 ? me.getCurrentDeckList() : me.getMainList()) {
            left.merge(c.getOracleId(), c.getCount(), Integer::sum);
        }
        for (GameObject g : r.getObservation().getObjectsList()) {
            if (g.getOwnerSeat() != seat || g.getOracleId().isEmpty() || g.getToken()) {
                continue;
            }
            boolean placed = g.getZone() == Zone.ZONE_LIBRARY && g.hasLibraryPosition();
            if (g.getZone() != Zone.ZONE_LIBRARY || placed) {
                left.computeIfPresent(g.getOracleId(), (k, v) -> v > 1 ? v - 1 : null);
            }
        }
        return left;
    }

    /**
     * The request with card {@code t} known in the seat's library: on top ({@code keep}), else put away (on the bottom,
     * or into the graveyard for a surveil). It takes an unnamed library object of the seat when the request lists one,
     * else a new object; the derived next-draw land chance follows.
     */
    static DecisionRequest withCard(DecisionRequest r, int seat, GameObject t, boolean keep, boolean toGraveyard, float landNext,
                                    boolean nextKnown) {
        DecisionRequest.Builder b = r.toBuilder();
        var o = b.getObservationBuilder();
        int slot = -1;
        long maxId = 0;
        int graveyard = 0;
        for (int i = 0; i < o.getObjectsCount(); i++) {
            GameObject g = o.getObjects(i);
            maxId = Math.max(maxId, g.getId());
            if (slot < 0 && g.getZone() == Zone.ZONE_LIBRARY && g.getOwnerSeat() == seat && g.getOracleId().isEmpty()
                    && !g.hasLibraryPosition()) {
                slot = i;
            }
            if (g.getZone() == Zone.ZONE_GRAVEYARD && g.getOwnerSeat() == seat) {
                graveyard++;
            }
        }
        GameObject.Builder c = GameObject.newBuilder().setId(slot >= 0 ? o.getObjects(slot).getId() : maxId + 1)
            .setOwnerSeat(seat).setControllerSeat(seat).setOracleId(t.getOracleId()).setFace(t.getFace())
            .setCharacteristics(t.getCharacteristics());
        if (keep) {
            c.setZone(Zone.ZONE_LIBRARY).setLibraryPosition(LibraryPosition.newBuilder().setFromTop(0));
        } else if (toGraveyard) {
            c.setZone(Zone.ZONE_GRAVEYARD).setPosition(graveyard);
        } else {
            c.setZone(Zone.ZONE_LIBRARY).setLibraryPosition(LibraryPosition.newBuilder().setFromBottom(0));
        }
        if (slot >= 0) {
            o.setObjects(slot, c);
        } else {
            o.addObjects(c);
        }
        if (o.getDerivedInputs().hasMyLibrary()) {
            var lib = o.getDerivedInputsBuilder().getMyLibraryBuilder();
            lib.setLandNext(landNext).setNextKnown(nextKnown);
            if (!keep && toGraveyard) {
                lib.setCards(Math.max(0, lib.getCards() - 1));
                if (isLand(t)) {
                    lib.setLands(Math.max(0, lib.getLands() - 1));
                } else {
                    lib.setNonlands(Math.max(0, lib.getNonlands() - 1));
                }
            }
        }
        return b.build();
    }
}
