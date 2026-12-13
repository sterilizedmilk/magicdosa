package magicdosa.agent.model;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class NetworkCacheTest {

    /** An input whose only content is {@code tokens} (token kinds) and the step's candidate count. */
    private static NetworkInput input(int[] tokens, int candidates) {
        int[] none = new int[0];
        return new NetworkInput(new float[] {1f}, tokens, none, none, new float[0], none, none, new float[0], none, none,
            none, none, none, none, new float[0], DecisionType.DECISION_TYPE_PRIORITY_VALUE, candidates, none, none, none, none, none,
            none, new float[0]);
    }

    /** A fake network: the input is the request's decision id (as a token) and the candidate count. */
    private static final class Fake implements Evaluator {
        int runs;
        boolean drift; // a different answer on every run: non-determinism

        @Override
        public NetworkInput input(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            return input(new int[] {(int) r.getDecisionId(), chosen.size()}, candidates.size());
        }

        private static NetworkInput input(int[] t, int n) {
            return NetworkCacheTest.input(t, n);
        }

        @Override
        public Evaluation evaluate(NetworkInput x) {
            runs++;
            float p = x.tokenKind[0] / 100f + (drift ? runs : 0);
            float[] priors = new float[x.candidates];
            java.util.Arrays.fill(priors, p);
            return new Evaluation(priors, p);
        }

        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            return evaluate(input(r, candidates, chosen));
        }

        @Override
        public void close() {
        }
    }

    private static DecisionRequest request(long id) {
        return DecisionRequest.newBuilder().setDecisionId(id).setType(DecisionType.DECISION_TYPE_PRIORITY).build();
    }

    @Test
    void equalOnlyWhenEveryArrayIsEqual() {
        assertEquals(input(new int[] {1, 2}, 3), input(new int[] {1, 2}, 3));
        assertEquals(input(new int[] {1, 2}, 3).hashCode(), input(new int[] {1, 2}, 3).hashCode());
        assertNotEquals(input(new int[] {1, 2}, 3), input(new int[] {1, 2}, 4));
        assertNotEquals(input(new int[] {1, 2}, 3), input(new int[] {2, 1}, 3));
    }

    @Test
    void aRepeatedInputIsAnsweredFromTheCache() {
        Fake net = new Fake();
        NetworkCache cache = new NetworkCache(net, NetworkCache.Mode.ON);
        Evaluator playout = cache.view("playout");
        Evaluator exit = cache.view("exit");
        Evaluator.Evaluation a = playout.evaluate(request(7), List.of(0, 1), List.of());
        Evaluator.Evaluation b = exit.evaluate(request(7), List.of(0, 1), List.of());
        Evaluator.Evaluation c = playout.evaluate(request(7), List.of(0, 1, 2), List.of());
        assertEquals(2, net.runs); // the second call is the first one's input again
        assertArrayEquals(a.priors(), b.priors());
        assertEquals(a.value(), b.value());
        assertEquals(3, c.priors().length);
        assertEquals(2, cache.entries());
        assertArrayEquals(new long[] {1, 1}, cache.counts().get("exit PRIORITY"));
        assertArrayEquals(new long[] {2, 0}, cache.counts().get("playout PRIORITY"));
    }

    @Test
    void aCallerCannotChangeWhatTheCacheHolds() {
        NetworkCache cache = new NetworkCache(new Fake(), NetworkCache.Mode.ON);
        Evaluator e = cache.view("x");
        float before = e.evaluate(request(5), List.of(0, 1), List.of()).priors()[0];
        e.evaluate(request(5), List.of(0, 1), List.of()).priors()[0] = 99f;
        assertEquals(before, e.evaluate(request(5), List.of(0, 1), List.of()).priors()[0]);
    }

    @Test
    void verifyRunsTheNetworkAndCountsDifferentAnswers() {
        Fake net = new Fake();
        net.drift = true;
        NetworkCache cache = new NetworkCache(net, NetworkCache.Mode.VERIFY);
        long before = NetworkCache.mismatches();
        Evaluator e = cache.view("x");
        e.evaluate(request(1), List.of(0, 1), List.of());
        Evaluator.Evaluation second = e.evaluate(request(1), List.of(0, 1), List.of());
        assertEquals(2, net.runs);
        assertEquals(2f + 0.01f, (float) second.value(), 1e-6f); // the fresh answer, not the stored one
        assertEquals(before + 1, NetworkCache.mismatches());
    }

    @Test
    void aLaterSearchStartsWithTheEarlierSearchsAnswers() {
        Fake net = new Fake();
        NetworkCache first = new NetworkCache(net, NetworkCache.Mode.ON);
        Evaluator.Evaluation a = first.view("x").evaluate(request(3), List.of(0, 1), List.of());
        NetworkCache second = new NetworkCache(net, NetworkCache.Mode.ON, first);
        assertEquals(true, second.carriedOver());
        Evaluator.Evaluation b = second.view("x").evaluate(request(3), List.of(0, 1), List.of());
        second.view("x").evaluate(request(4), List.of(0, 1), List.of());
        assertEquals(2, net.runs); // request 3 answered from the first search's entry
        assertEquals(a.value(), b.value());
        assertArrayEquals(a.priors(), b.priors());
        assertEquals(1, second.carriedHits());
        assertEquals(2, second.entries());
    }

    @Test
    void anotherNetworkOrModeStartsEmpty() {
        Fake net = new Fake();
        NetworkCache first = new NetworkCache(net, NetworkCache.Mode.ON);
        first.view("x").evaluate(request(3), List.of(0, 1), List.of());
        assertEquals(false, new NetworkCache(new Fake(), NetworkCache.Mode.ON, first).carriedOver());
        assertEquals(false, new NetworkCache(net, NetworkCache.Mode.VERIFY, first).carriedOver());
        assertEquals(false, new NetworkCache(net, NetworkCache.Mode.ON, null).carriedOver());
        assertEquals(0, new NetworkCache(net, NetworkCache.Mode.ON, new NetworkCache(net, NetworkCache.Mode.ON)).entries());
    }

    @Test
    void offIsTheNetworkItself() {
        Fake net = new Fake();
        assertSame(net, new NetworkCache(net, NetworkCache.Mode.OFF).view("x"));
    }

    @Test
    void anEvaluatorWithoutInputsIsPassedThrough() {
        int[] runs = {0};
        Evaluator plain = new Evaluator() {
            @Override
            public Evaluation evaluate(DecisionRequest r, List<Integer> c, List<Integer> chosen) {
                runs[0]++;
                return new Evaluation(new float[c.size()], 0.5);
            }

            @Override
            public void close() {
            }
        };
        Evaluator e = new NetworkCache(plain, NetworkCache.Mode.ON).view("x");
        e.evaluate(request(1), List.of(0), List.of());
        e.evaluate(request(1), List.of(0), List.of());
        assertEquals(2, runs[0]);
    }
}
