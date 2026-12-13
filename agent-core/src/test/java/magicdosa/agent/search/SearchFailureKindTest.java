package magicdosa.agent.search;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link SearchResult#failureKind}: the short reason a failed search is counted under (2026-12-13). */
class SearchFailureKindTest {
    private static SearchResult.Builder builder() {
        return new SearchResult.Builder(SearchConfig.of(12), 1, 2);
    }

    private static String kind(SearchResult.Builder b) {
        return b.build(new long[2], Double.NaN, List.of()).failureKind();
    }

    @Test
    void anExceptionIsNamedByPhaseAndSimpleClass() {
        SearchResult.Builder b = builder();
        b.failure("simulation: java.lang.IllegalStateException: no legal way to complete the selection");
        b.failure("simulation: java.lang.IllegalStateException: no legal way to complete the selection");
        b.failure("determinize: java.lang.NullPointerException");
        assertEquals("simulation: IllegalStateException", kind(b));
    }

    @Test
    void aRootMismatchKeepsItsFirstWordsWithoutNumbers() {
        SearchResult.Builder b = builder();
        b.rootMismatch("root decision differs: seat 0 actions 3 (searched 13); first difference at 0");
        assertEquals("root mismatch: root decision differs seat", kind(b));
    }

    @Test
    void nothingNotedIsNoSampleOrNoSimulation() {
        SearchResult.Builder b = builder();
        assertEquals("no simulation", kind(b));
        b.noDeterminization++;
        assertEquals("no sample", kind(b));
    }

    @Test
    void aValueOutOfRange() {
        SearchResult.Builder b = builder();
        b.failure("value out of range: NaN");
        assertEquals("value out of range", kind(b));
    }
}
