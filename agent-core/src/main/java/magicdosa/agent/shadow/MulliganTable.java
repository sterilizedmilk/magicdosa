package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * The mulligan's value as a mean over dealt hands (2026-12-07 user decisions, docs/mulligan-value.md; "멀리건 탐색 없애고
 * 정책망 2000회로 하자", "매판 하는거다?", plan option "매치 안에서 재사용", then "그냥 2멀도 7장으로 평가하면 안되나").
 * The value of taking a mulligan depends only on the seat's own 60, the opponent's deck as the seat knows it, play or
 * draw and the mulligans taken, never on the hand thrown away. For each level the value network values the decision
 * state right after the mulligan: seven cards dealt from the seat's own current 60 (no hidden information), m mulligans
 * taken, before the bottom cards ({@link PregameValue#bottomState}: Forge's BOTTOM_CARDS request there). One evaluation
 * per hand; no bottom combinations and no max over further mulligans, since the state's value includes the later
 * choices as the network learned them. Each level is the mean over {@link #HANDS} hands:
 * <ul>
 *   <li>V(6): one mulligan taken (to six); V(5): two; V(4): three (four cards is where the seat must keep).</li>
 * </ul>
 * A MULLIGAN after m mulligans compares the hand's keep value (its best bottom cards, PregameValue) with V(6 - m) (V(6)
 * at seven cards, V(5) at six, V(4) at five; at four the seat keeps). Computed once per seat, match and key ({@link
 * #key}: own 60, the opponent's known deck, play or draw, the model) and reused by the match's later games; a new key
 * (sideboarding, the other starting seat) computes again. The hands come from the first deciding request's seed: the
 * same seed gives the same values. The network calls go in batches of {@link #BATCH} on {@link #THREADS} threads (fixed
 * slices, the means summed in hand order, so the thread timing never changes a value).
 */
public final class MulliganTable {
    /** Hands per level. */
    static final int HANDS = Integer.getInteger("magicdosa.pregame.hands", 2000);
    static final int BATCH = Integer.getInteger("magicdosa.pregame.batch", 32);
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
     * The key of a seat's table: the match, the seat, its own current 60, the opponent's deck as the seat knows it (its
     * registered list, the current 60 where known, the cards seen in earlier games), play or draw, the model.
     */
    static String key(DecisionRequest r, String model) {
        Observation o = r.getObservation();
        int seat = r.getSeat();
        StringBuilder k = new StringBuilder(o.getMatch().getMatchId()).append('|').append(seat).append('|');
        k.append(String.join(",", sorted(PregameValue.deck(o, seat)))).append('|');
        for (MatchPlayer mp : o.getMatch().getPlayersList()) {
            if (mp.getSeat() != seat) {
                k.append(mp.getDeckName()).append('@').append(mp.getDeckVersion()).append(':')
                    .append(counts(mp.getCurrentDeckList())).append(':').append(counts(mp.getSeenInEarlierGamesList()));
            }
        }
        k.append('|').append(o.getMatch().getStartingSeat() == seat ? "play" : "draw").append('|').append(model);
        return k.toString();
    }

    private static List<String> sorted(List<String> l) {
        List<String> out = new ArrayList<>(l);
        java.util.Collections.sort(out);
        return out;
    }

    private static String counts(List<CardCount> l) {
        Map<String, Integer> m = new TreeMap<>();
        for (CardCount c : l) {
            m.merge(c.getOracleId(), c.getCount(), Integer::sum);
        }
        return m.toString();
    }

    /** The seat's table for {@code r} (a MULLIGAN request): from the cache, or computed now from {@code r}'s seed. */
    public static Values values(Evaluator net, String model, DecisionRequest r) {
        String key = key(r, model);
        synchronized (MulliganTable.class) {
            Values v = CACHE.get(key);
            if (v != null) {
                return v.asSeenBy(r);
            }
        }
        long t = magicdosa.agent.Timing.start(); // measurement only
        Values v = compute(net, r);
        magicdosa.agent.Timing.addHistogram("pregame.table", t);
        synchronized (MulliganTable.class) {
            CACHE.putIfAbsent(key, v);
        }
        return v;
    }

    /** A dealt hand: its own seed (drawn in order from the table's seed) and the mulligans it is dealt after. */
    private record Hand(long seed, int mulligans) {
        /** The decision state after the mulligan: seven cards, before the bottom cards (built when valued, never kept). */
        DecisionRequest state(DecisionRequest r, int seat) {
            Observation dealt = PregameValue.deal(r.getObservation(), seat, new SplittableRandom(seed), mulligans);
            return PregameValue.bottomState(r, dealt, seat, mulligans);
        }
    }

    static Values compute(Evaluator net, DecisionRequest r) {
        SplittableRandom rng = new SplittableRandom(r.getSeed() ^ 0x6D756C7461626C65L);
        PregameValue pv = new PregameValue(net);
        int seat = r.getSeat();
        // the hands' seeds first, in a fixed order from the request's seed: the values never depend on the threads
        List<Hand> h6 = hands(rng, 1, HANDS);
        List<Hand> h5 = hands(rng, 2, HANDS);
        List<Hand> h4 = hands(rng, 3, HANDS);
        double v6 = mean(values(pv, r, seat, h6));
        double v5 = mean(values(pv, r, seat, h5));
        double v4 = mean(values(pv, r, seat, h4));
        return new Values(v6, v5, v4, h6.size(), h5.size(), h4.size(), false, (long) h6.size() + h5.size() + h4.size(),
            r.getGameId(), r.getDecisionId());
    }

    private static List<Hand> hands(SplittableRandom rng, int mulligans, int n) {
        List<Hand> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new Hand(rng.nextLong(), mulligans));
        }
        return out;
    }

    private static double mean(double[] v) {
        double sum = 0;
        for (double x : v) {
            sum += x;
        }
        return v.length == 0 ? 0 : sum / v.length;
    }

    /** Each hand's state valued, in batches of {@link #BATCH} on {@link #THREADS} threads over fixed slices of hands. */
    private static double[] values(PregameValue pv, DecisionRequest r, int seat, List<Hand> hands) {
        double[] out = new double[hands.size()];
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
                for (int i = from; i < to; i += BATCH) {
                    int end = Math.min(to, i + BATCH);
                    List<DecisionRequest> batch = new ArrayList<>(end - i);
                    for (int h = i; h < end; h++) {
                        batch.add(hands.get(h).state(r, seat));
                    }
                    List<Double> v = pv.values(batch);
                    for (int h = i; h < end; h++) {
                        out[h] = v.get(h - i);
                    }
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
        return out;
    }
}
