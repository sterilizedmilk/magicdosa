package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.Observation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * The mulligan's value as a mean over dealt hands (2026-12-07 user decisions, docs/mulligan-value.md; "멀리건 탐색 없애고
 * 정책망 2000회로 하자", "매판 하는거다?", plan option "매치 안에서 재사용"). The value of taking a mulligan depends only
 * on the seat's own 60, the opponent's deck as the seat knows it, play or draw and the mulligans taken, never on the
 * hand thrown away.
 * <p>
 * Each level values the same decision state the keep value is read from (2026-12-13, mulligan calibration review: the
 * 12-07 table valued the BOTTOM_CARDS state before the bottom cards, which the value head rates about 0.07 below the
 * MULLIGAN state that follows on the same hands, so even landless sevens beat V(6)): seven cards dealt from the seat's
 * own current 60 after m mulligans, the best m of them put on the bottom (every combination, as the BOTTOM_CARDS
 * decision chooses them), and the MULLIGAN request on the hand that is left ({@link PregameValue#header}), its dealt
 * cards with their own characteristics and the library summary of the position ({@link PregameValue#library}). The
 * levels go backwards, the seat taking a further mulligan where that is worth more:
 * <ul>
 *   <li>V(4) = mean keep value of the four-card hands after three mulligans (four cards is where the seat must keep);</li>
 *   <li>V(5) = mean of max(keep value, V(4)) over five-card hands after two mulligans;</li>
 *   <li>V(6) = mean of max(keep value, V(5)) over six-card hands after one mulligan.</li>
 * </ul>
 * {@link #HANDS} hands for V(6), {@link #HANDS5} for V(5) and {@link #HANDS4} for V(4) (7, 21 and 35 bottom combinations
 * per hand). A MULLIGAN after m mulligans compares the hand's keep value (its best bottom cards, PregameValue) with
 * V(6 - m) (V(6) at seven cards, V(5) at six, V(4) at five; at four the seat keeps). Computed once per seat, match and
 * key ({@link #key}: own 60, play or draw, the model) and reused by the match's later games; a new key (sideboarding,
 * the other starting seat) computes again. The hands come from the first deciding request's seed: the same seed gives
 * the same values. The network calls go one hand's combinations per batch on {@link #THREADS} threads (fixed slices,
 * the means summed in hand order, so the thread timing never changes a value).
 */
public final class MulliganTable {
    /** Hands of V(6) (7 evaluations each), V(5) (21) and V(4) (35). */
    static final int HANDS = Integer.getInteger("magicdosa.pregame.hands", 2000);
    static final int HANDS5 = Integer.getInteger("magicdosa.pregame.hands5", HANDS / 4);
    static final int HANDS4 = Integer.getInteger("magicdosa.pregame.hands4", HANDS / 8);
    static final int THREADS = Integer.getInteger("magicdosa.pregame.threads", 4);
    /** Matches kept per JVM (each seat of a match one or two entries: play and draw). */
    static final int CACHE_SIZE = 256;

    /**
     * The three levels and how they were got. {@code cached}: another request computed them, the first of this key
     * ({@code firstGame}, {@code firstDecision}; told by the request, not by the cache's state, so a same-seed rerun in a
     * JVM that still holds the table records the same flags).
     */
    public record Values(double v6, double v5, double v4, int hands6, int hands5, int hands4, boolean cached,
                         long evaluations, String firstGame, long firstDecision) {
        /** The mulligan's value after {@code m} mulligans taken (the next level), or NaN where the seat must keep. */
        public double mulligan(int m) {
            return switch (m) {
                case 0 -> v6;
                case 1 -> v5;
                case 2 -> v4;
                default -> Double.NaN;
            };
        }

        Values asSeenBy(DecisionRequest r) {
            boolean first = r.getGameId().equals(firstGame) && r.getDecisionId() == firstDecision;
            return new Values(v6, v5, v4, hands6, hands5, hands4, !first, evaluations, firstGame, firstDecision);
        }
    }

    private static final Map<String, Values> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Values> e) {
            return size() > CACHE_SIZE;
        }
    };

    private static ExecutorService pool;

    private static synchronized ExecutorService pool() {
        if (pool == null) {
            pool = java.util.concurrent.Executors.newFixedThreadPool(Math.max(1, THREADS), r -> {
                Thread t = new Thread(r, "mulligan-values");
                t.setDaemon(true);
                return t;
            });
        }
        return pool;
    }

    /** Tests: forget every computed table. */
    static synchronized void clear() {
        CACHE.clear();
    }

    /**
     * The key of a seat's table (2026-12-07 brief: own 60, play or draw, model): the match, the seat, its own current
     * 60, play or draw, the model. The opponent's deck is not in it: what the seat learns of it in a match's earlier
     * games would recompute the table every game. A sideboarded 60 or the other starting seat is another key.
     */
    static String key(DecisionRequest r, String model) {
        Observation o = r.getObservation();
        int seat = r.getSeat();
        return o.getMatch().getMatchId() + '|' + seat + '|' + String.join(",", sorted(PregameValue.deck(o, seat))) + '|'
            + (o.getMatch().getStartingSeat() == seat ? "play" : "draw") + '|' + model;
    }

    private static List<String> sorted(List<String> l) {
        List<String> out = new ArrayList<>(l);
        java.util.Collections.sort(out);
        return out;
    }

    /** The seat's table for {@code r} (a MULLIGAN request): from the cache, or computed now from {@code r}'s seed. */
    public static Values values(Evaluator net, String model, DecisionRequest r) {
        return values(new PregameValue(net), model, r);
    }

    /** {@link #values(Evaluator, String, DecisionRequest)} with {@code pv}'s network and cards. */
    static Values values(PregameValue pv, String model, DecisionRequest r) {
        String key = key(r, model);
        synchronized (MulliganTable.class) {
            Values v = CACHE.get(key);
            if (v != null) {
                return v.asSeenBy(r);
            }
        }
        long t = magicdosa.agent.Timing.start(); // measurement only
        Values v = compute(pv, r);
        magicdosa.agent.Timing.addHistogram("pregame.table", t);
        synchronized (MulliganTable.class) {
            CACHE.putIfAbsent(key, v);
        }
        return v;
    }

    /** A dealt hand: its own seed (drawn in order from the table's seed) and the mulligans it is dealt after. */
    private record Hand(long seed, int mulligans) {
        /** The positions after each choice of bottom cards: seven dealt, {@code mulligans} of them on the bottom. */
        List<Observation> positions(PregameValue pv, DecisionRequest r, int seat) {
            Observation dealt = PregameValue.deal(r.getObservation(), seat, new SplittableRandom(seed), mulligans, pv.cards());
            List<Long> hand = PregameValue.handIds(dealt, seat);
            List<Observation> out = new ArrayList<>();
            int k = mulligans;
            int[] idx = new int[k];
            for (int i = 0; i < k; i++) {
                idx[i] = i;
            }
            while (true) {
                List<Long> bottom = new ArrayList<>(k);
                for (int i : idx) {
                    bottom.add(hand.get(i));
                }
                out.add(PregameValue.bottomed(dealt, seat, bottom, pv.cards()));
                int i = k - 1;
                while (i >= 0 && idx[i] == hand.size() - k + i) {
                    i--;
                }
                if (i < 0) {
                    return out;
                }
                idx[i]++;
                for (int j = i + 1; j < k; j++) {
                    idx[j] = idx[j - 1] + 1;
                }
            }
        }
    }

    static Values compute(Evaluator net, DecisionRequest r) {
        return compute(new PregameValue(net), r);
    }

    static Values compute(PregameValue pv, DecisionRequest r) {
        SplittableRandom rng = new SplittableRandom(r.getSeed() ^ 0x6D756C7461626C65L);
        int seat = r.getSeat();
        // the hands' seeds first, in a fixed order from the request's seed: the values never depend on the threads
        List<Hand> h6 = hands(rng, 1, HANDS);
        List<Hand> h5 = hands(rng, 2, HANDS5);
        List<Hand> h4 = hands(rng, 3, HANDS4);
        long[] evaluations = new long[1];
        double v4 = meanMax(keeps(pv, r, seat, h4, evaluations), Double.NEGATIVE_INFINITY);
        double v5 = meanMax(keeps(pv, r, seat, h5, evaluations), v4);
        double v6 = meanMax(keeps(pv, r, seat, h6, evaluations), v5);
        return new Values(v6, v5, v4, h6.size(), h5.size(), h4.size(), false, evaluations[0], r.getGameId(), r.getDecisionId());
    }

    private static List<Hand> hands(SplittableRandom rng, int mulligans, int n) {
        List<Hand> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new Hand(rng.nextLong(), mulligans));
        }
        return out;
    }

    /** The mean of max(v, floor): a hand is kept when keeping is worth more than the further mulligan. */
    private static double meanMax(double[] v, double floor) {
        double sum = 0;
        for (double x : v) {
            sum += Math.max(x, floor);
        }
        return v.length == 0 ? 0 : sum / v.length;
    }

    /** Each hand's keep value (its best bottom cards), one hand's combinations per batch, on fixed slices of hands. */
    private static double[] keeps(PregameValue pv, DecisionRequest r, int seat, List<Hand> hands, long[] evaluations) {
        double[] out = new double[hands.size()];
        long[] evals = new long[hands.size()];
        int slices = Math.max(1, THREADS);
        int per = (hands.size() + slices - 1) / slices;
        List<Future<?>> parts = new ArrayList<>();
        for (int s = 0; s < slices; s++) {
            int from = s * per;
            int to = Math.min(hands.size(), from + per);
            if (from >= to) {
                break;
            }
            Callable<Void> work = () -> {
                for (int h = from; h < to; h++) {
                    List<Double> v = pv.values(r, hands.get(h).positions(pv, r, seat));
                    double best = Double.NEGATIVE_INFINITY;
                    for (double x : v) {
                        best = Math.max(best, x);
                    }
                    out[h] = best;
                    evals[h] = v.size();
                }
                return null;
            };
            if (slices == 1) {
                try {
                    work.call();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            } else {
                parts.add(pool().submit(work));
            }
        }
        for (Future<?> f : parts) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IllegalStateException("mulligan values: " + e.getCause(), e.getCause());
            }
        }
        for (long e : evals) {
            evaluations[0] += e;
        }
        return out;
    }
}
