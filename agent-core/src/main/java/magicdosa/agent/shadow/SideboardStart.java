package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sideboarding by the game-start value (design 학습·평가 "Bo3 매치 처리와 사이드보딩", the mulligan computation joined to
 * sideboarding; 12-18 user: "그러고보니까 사이드는 멀리건표로 하기로 하지 않았던가"; docs/sideboard-learning.md). Off by
 * default: the design uses it for decisions only once the game-start calibration is right; until then it is built and
 * measured.
 *
 * <p>The value of a 60 at the game start is measured as {@link MulliganTable} measures a mulligan level: seven cards
 * dealt from that 60 ({@link PregameValue#deal}, the dealt cards with their own characteristics and the position its
 * own library summary), valued by the value network at the MULLIGAN request (keep / mulligan: the value includes the
 * mulligan choice as the network learned it), the mean over the hands, on the play and on the draw (not known while
 * sideboarding: both are measured and averaged).
 *
 * <p>Cost: a plan of k swaps would need its own hands, so the module first measures each card's marginal effect: the
 * registered main, the main with one more copy of each sideboard card (61 cards) and with one copy less of each main card
 * (59), all on the same dealt hands (paired: the same hand seeds deal from every variant), so a card's effect is the mean
 * of its paired differences. A plan's effect is then the sum of its cards' effects, added to the matchup model's value
 * ({@code -Dmagicdosa.sideboard.pregameWeight}, default 1). Hands per variant and side: {@code
 * -Dmagicdosa.sideboard.pregameHands} (default 200).
 *
 * <p>The position dealt from: the seat's last game-start MULLIGAN request (no mulligan taken yet) of the match, kept
 * when seen ({@link #remember}), with the sideboarding request's match context (game number, games won) and the
 * variant as the seat's current deck. Card characteristics are those the seat has seen of its own cards in the match;
 * for a card it has not seen yet, the library summary takes the land flag from Forge's card rules
 * ({@code card-costs.tsv}) and the dealt card goes without characteristics.
 */
public final class SideboardStart {
    private SideboardStart() {
    }

    /** {@code -Dmagicdosa.sideboard.pregame} (default false): add the game-start effects to the model mode's values. */
    public static boolean on() {
        return Boolean.getBoolean("magicdosa.sideboard.pregame");
    }

    public static final int HANDS = Integer.getInteger("magicdosa.sideboard.pregameHands", 200);
    public static final double WEIGHT = Double.parseDouble(System.getProperty("magicdosa.sideboard.pregameWeight", "1"));
    static final int BATCH = Integer.getInteger("magicdosa.pregame.batch", 32);
    static final int THREADS = Integer.getInteger("magicdosa.pregame.threads", 4);

    /** Per match and seat: the last game-start request and the seat's own cards' characteristics seen so far. */
    private static final Map<String, DecisionRequest> BASES = lru();
    private static final Map<String, Map<String, Characteristics>> SEEN = lru();

    private static <V> Map<String, V> lru() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> e) {
                return size() > 256;
            }
        };
    }

    private static String key(DecisionRequest r) {
        return r.getObservation().getMatch().getMatchId() + '|' + r.getSeat();
    }

    /** Keeps what a request of the seat shows: its own cards' characteristics, and a game-start MULLIGAN as the base. */
    public static synchronized void remember(DecisionRequest r) {
        Observation o = r.getObservation();
        Map<String, Characteristics> seen = SEEN.computeIfAbsent(key(r), k -> new TreeMap<>());
        for (GameObject g : o.getObjectsList()) {
            if (g.getOwnerSeat() == r.getSeat() && !g.getOracleId().isEmpty() && g.hasCharacteristics() && !g.getToken()) {
                seen.putIfAbsent(g.getOracleId(), g.getCharacteristics());
            }
        }
        if (r.getType() == DecisionType.DECISION_TYPE_MULLIGAN && PregameValue.mulligans(o, r.getSeat()) == 0
                && PregameValue.handIds(o, r.getSeat()).size() == PregameValue.HAND) {
            BASES.put(key(r), r);
        }
    }

    /** The base for a sideboarding request (its match and seat), or null when no game start was seen. */
    public static synchronized DecisionRequest base(DecisionRequest sideboarding) {
        return BASES.get(key(sideboarding));
    }

    static synchronized Map<String, Characteristics> seen(DecisionRequest r) {
        return new TreeMap<>(SEEN.getOrDefault(key(r), Map.of()));
    }

    /** Tests. */
    static synchronized void clear() {
        BASES.clear();
        SEEN.clear();
        EFFECTS.clear();
    }

    /** Effects per (match, seat, game number), so the bundle's requests compute them once. */
    private static final Map<String, Effects> EFFECTS = lru();

    /**
     * RandomSideboard's game-start term: the plan's summed card effects times {@link #WEIGHT}, from the value network
     * ({@code -Dmagicdosa.search.leafModel}); null (the model's values alone) when no game start of this match was seen
     * (counted). The hands' seeds come from the request seed.
     */
    public static java.util.function.BiFunction<Map<String, Integer>, Map<String, Integer>, Double> term(
            DecisionRequest r, Map<String, Integer> main, Map<String, Integer> sideboard) {
        DecisionRequest base = base(r);
        if (base == null) {
            return null;
        }
        String k = key(r) + '|' + r.getObservation().getMatch().getGameNumber();
        Effects e;
        synchronized (SideboardStart.class) {
            e = EFFECTS.get(k);
        }
        if (e == null) {
            Evaluator net = magicdosa.agent.model.LeafNetwork.get();
            if (net == null) {
                throw new IllegalStateException("-Dmagicdosa.sideboard.pregame needs -Dmagicdosa.search.leafModel");
            }
            e = effects(net, base, r.getObservation().getMatch(), r.getSeat(), main, sideboard.keySet(), HANDS, r.getSeed());
            synchronized (SideboardStart.class) {
                EFFECTS.put(k, e);
            }
        }
        Effects fe = e;
        return (m, play) -> WEIGHT * fe.of(m, play);
    }

    /** Paired marginal effects on the game-start value: {mean difference, standard error} per card. */
    public record Effects(double base, Map<String, double[]> in, Map<String, double[]> out, int hands, long evaluations) {
        /** A plan's effect: the sum of its cards' effects (copies put in, copies taken out). */
        public double of(Map<String, Integer> main, Map<String, Integer> play) {
            double sum = 0;
            java.util.Set<String> names = new java.util.TreeSet<>(main.keySet());
            names.addAll(play.keySet());
            for (String c : names) {
                int d = play.getOrDefault(c, 0) - main.getOrDefault(c, 0);
                double[] e = d > 0 ? in.get(c) : d < 0 ? out.get(c) : null;
                if (e != null) {
                    sum += Math.abs(d) * e[0];
                }
            }
            return sum;
        }
    }

    /**
     * Each sideboard card's effect put in (one copy more) and each main card's taken out (one copy less), against the
     * registered main, on both play and draw (averaged), {@code hands} hands each, the hands' seeds from {@code seed}.
     */
    public static Effects effects(Evaluator net, DecisionRequest base, MatchContext match, int seat,
                                  Map<String, Integer> main, Collection<String> sideboard, int hands, long seed) {
        Map<String, Characteristics> cards = seen(base);
        List<Map<String, Integer>> variants = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        variants.add(main);
        labels.add("");
        for (String c : new java.util.TreeSet<>(sideboard)) {
            Map<String, Integer> v = new TreeMap<>(main);
            v.merge(c, 1, Integer::sum);
            variants.add(v);
            labels.add("in|" + c);
        }
        for (String c : new java.util.TreeSet<>(main.keySet())) {
            Map<String, Integer> v = new TreeMap<>(main);
            if (v.merge(c, -1, Integer::sum) == 0) {
                v.remove(c);
            }
            variants.add(v);
            labels.add("out|" + c);
        }
        double[][] vals = values(net, base, match, seat, variants, cards, hands, seed);
        Map<String, double[]> in = new TreeMap<>(), out = new TreeMap<>();
        for (int i = 1; i < variants.size(); i++) {
            double[] d = paired(vals[i], vals[0]);
            String[] l = labels.get(i).split("\\|", 2);
            (l[0].equals("in") ? in : out).put(l[1], d);
        }
        double b = 0;
        for (double x : vals[0]) {
            b += x;
        }
        return new Effects(b / vals[0].length, in, out, hands, (long) variants.size() * vals[0].length);
    }

    /** {mean of a - b, its standard error} over paired samples. */
    static double[] paired(double[] a, double[] b) {
        int n = a.length;
        double m = 0;
        for (int i = 0; i < n; i++) {
            m += a[i] - b[i];
        }
        m /= n;
        double v = 0;
        for (int i = 0; i < n; i++) {
            double d = a[i] - b[i] - m;
            v += d * d;
        }
        return new double[] {m, n > 1 ? Math.sqrt(v / (n - 1) / n) : Double.NaN};
    }

    /**
     * Per variant (a 60, 59 or 61 by oracle ID): the values of {@code hands} hands on the play then {@code hands} on the
     * draw, hand i dealt from the same seed in every variant and on both sides.
     */
    public static double[][] values(Evaluator net, DecisionRequest base, MatchContext match, int seat,
                                    List<Map<String, Integer>> variants, Map<String, Characteristics> cards, int hands,
                                    long seed) {
        SplittableRandom rng = new SplittableRandom(seed ^ 0x5342737461727453L);
        long[] seeds = new long[hands];
        for (int i = 0; i < hands; i++) {
            seeds[i] = rng.nextLong();
        }
        int other = PregameValue.otherSeat(base.getObservation(), seat);
        double[][] out = new double[variants.size()][];
        PregameValue pv = new PregameValue(net, cards);
        List<Future<?>> parts = new ArrayList<>();
        ExecutorService pool = THREADS > 1 ? Executors.newFixedThreadPool(THREADS, r -> {
            Thread t = new Thread(r, "sideboard-start");
            t.setDaemon(true);
            return t;
        }) : null;
        try {
            for (int v = 0; v < variants.size(); v++) {
                int vi = v;
                Runnable work = () -> {
                    double[] row = new double[2 * hands];
                    for (int side = 0; side < 2; side++) {
                        Observation o = prepare(base.getObservation(), match, seat, variants.get(vi),
                            side == 0 ? seat : other);
                        for (int i = 0; i < hands; i += BATCH) {
                            int end = Math.min(hands, i + BATCH);
                            List<DecisionRequest> batch = new ArrayList<>(end - i);
                            for (int h = i; h < end; h++) {
                                Observation dealt = PregameValue.deal(o, seat, new SplittableRandom(seeds[h]), 0, cards);
                                dealt = landsSummary(dealt, seat, cards);
                                batch.add(PregameValue.header(base, dealt));
                            }
                            List<Double> vals = pv.values(batch);
                            for (int h = i; h < end; h++) {
                                row[side * hands + h] = vals.get(h - i);
                            }
                        }
                    }
                    out[vi] = row;
                };
                if (pool == null) {
                    work.run();
                } else {
                    parts.add(pool.submit(work));
                }
            }
            for (Future<?> f : parts) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("sideboard start values: " + e.getCause(), e.getCause());
        } finally {
            if (pool != null) {
                pool.shutdownNow();
            }
        }
        return out;
    }

    /**
     * {@code o} with {@code match} as its match context, {@code deck} as the seat's current deck, the given starting
     * seat, and as many of the seat's hand and library objects as {@code deck} has cards (library objects dropped from
     * the end, or hidden ones added with new IDs).
     */
    static Observation prepare(Observation o, MatchContext match, int seat, Map<String, Integer> deck, int starting) {
        MatchContext.Builder m = match.toBuilder().setStartingSeat(starting);
        for (int i = 0; i < m.getPlayersCount(); i++) {
            MatchPlayer.Builder p = m.getPlayersBuilder(i);
            if (p.getSeat() == seat) {
                p.clearCurrentDeck();
                new TreeMap<>(deck).forEach((c, n) -> p.addCurrentDeck(CardCount.newBuilder().setOracleId(c).setCount(n)));
            }
        }
        Observation.Builder b = o.toBuilder().setMatch(m);
        int size = deck.values().stream().mapToInt(Integer::intValue).sum();
        List<Integer> library = new ArrayList<>();
        int have = 0;
        long maxId = 0;
        for (int i = 0; i < b.getObjectsCount(); i++) {
            GameObject g = b.getObjects(i);
            maxId = Math.max(maxId, g.getId());
            if (g.getOwnerSeat() == seat && (g.getZone() == Zone.ZONE_HAND || g.getZone() == Zone.ZONE_LIBRARY)) {
                have++;
                if (g.getZone() == Zone.ZONE_LIBRARY) {
                    library.add(i);
                }
            }
        }
        if (size < have) {
            List<Integer> drop = library.subList(library.size() - (have - size), library.size());
            for (int k = drop.size() - 1; k >= 0; k--) {
                b.removeObjects(drop.get(k));
            }
        } else if (size > have) {
            GameObject proto = b.getObjects(library.get(library.size() - 1)).toBuilder().clearOracleId().setFace(0)
                .clearLibraryPosition().clearCharacteristics().build();
            for (int k = 0; k < size - have; k++) {
                b.addObjects(proto.toBuilder().setId(++maxId));
            }
        }
        return b.build();
    }

    /**
     * The library summary when some card's characteristics were not seen: {@link PregameValue#library} with a
     * stand-in for those cards carrying only Forge's land flag (card-costs.tsv). The dealt cards keep what they have.
     */
    static Observation landsSummary(Observation o, int seat, Map<String, Characteristics> cards) {
        Map<String, Characteristics> all = null;
        for (String c : PregameValue.deck(o, seat)) {
            if (!cards.containsKey(c)) {
                if (all == null) {
                    all = new TreeMap<>(cards);
                }
                Boolean land = magicdosa.agent.encoder.HandPrior.isLand(c);
                if (land == null) {
                    return o; // not a card of the deck lists: the summary stays as it is
                }
                all.put(c, Characteristics.newBuilder().addAllTypes(land ? List.of("Land") : List.of()).build());
            }
        }
        if (all == null) {
            return o;
        }
        // dealt hand cards keep their own characteristics; only the summary is recomputed
        return PregameValue.library(o, seat, all);
    }
}
