package magicdosa.agent.shadow;

import magicdosa.adapter.forge.StateCopy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A checkpoint restores an object that holds unmodifiable collections in final fields (ForgeGameSession's agent seats
 * since 9cd95f69): restoring it threw UnsupportedOperationException, so every live recovery 1 stopped the shadow with
 * an error (hgen0-47-g1, 2026-12-03); offline checks that never recover did not see it.
 */
class StateCopyTest {

    static final class Holder {
        final Set<Integer> seats = Collections.unmodifiableSet(new TreeSet<>(List.of(0, 1)));
        final Set<Integer> copied = Set.copyOf(List.of(2));
        final List<String> log = new ArrayList<>();
        int turn;
    }

    @Test
    void aCheckpointWithUnmodifiableFinalCollectionsRestores() {
        Holder h = new Holder();
        h.log.add("a");
        h.turn = 3;
        StateCopy s = StateCopy.of(h, Object.class);
        h.log.add("b");
        h.turn = 4;
        s.restore();
        assertEquals(List.of("a"), h.log);
        assertEquals(3, h.turn);
        assertEquals(Set.of(0, 1), h.seats);
    }

    static final class UnknownContainers {
        final java.util.EnumMap<java.time.DayOfWeek, Integer> byDay = new java.util.EnumMap<>(java.time.DayOfWeek.class);
    }

    static final class ConcurrentContainer {
        java.util.Map<Long, Long> seen = new java.util.concurrent.ConcurrentHashMap<>();
    }

    /**
     * A container StateCopy cannot copy fails at the checkpoint, also when empty (audit 12-07 R1): kept as it was, a
     * final one was cleared and refilled from itself on restore (empty), a non-final one restored nothing; the guard
     * test, which fills an empty container with a marker, passed either way.
     */
    @Test
    void aContainerItCannotCopyFailsAtTheCheckpoint() {
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> StateCopy.of(new UnknownContainers(), Object.class));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("EnumMap"), e.getMessage());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> StateCopy.of(new ConcurrentContainer(), Object.class));
    }
}
