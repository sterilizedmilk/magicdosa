package magicdosa.agent.shadow;

import magicdosa.protocol.v1.BottomGroup;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Bottom groups are compared by which cards share one and its size, not by its number: the number counts groups that
 * left the library long ago, which a rebuilt shadow cannot know (rdgen1-24-g3 turn 21: real 2, shadow 1; turn 46: real
 * 12, shadow 9; each one a failed recovery and a turn without search).
 */
class FingerprintBottomGroupTest {

    private static GameObject inGroup(long id, int seat, int group, int size) {
        return GameObject.newBuilder().setId(id).setOwnerSeat(seat).setZone(Zone.ZONE_LIBRARY)
            .setLibraryPosition(LibraryPosition.newBuilder().setBottomGroup(BottomGroup.newBuilder().setGroup(group).setSize(size)))
            .build();
    }

    private static String hash(GameObject... objects) {
        return Fingerprint.hash(Fingerprint.normalise(Observation.newBuilder().addAllObjects(java.util.List.of(objects)).build()));
    }

    @Test
    void groupNumbersAreLabels() {
        // the real game made groups 1..11 before (all left the library); the rebuilt shadow numbers from 8
        String real = hash(inGroup(1, 1, 12, 2), inGroup(2, 1, 12, 2), inGroup(3, 1, 9, 1), inGroup(4, 0, 3, 1));
        String shadow = hash(inGroup(1, 1, 9, 2), inGroup(2, 1, 9, 2), inGroup(3, 1, 8, 1), inGroup(4, 0, 1, 1));
        assertEquals(real, shadow);
    }

    @Test
    void whichCardsShareAGroupStillCounts() {
        String real = hash(inGroup(1, 1, 2, 2), inGroup(2, 1, 2, 2), inGroup(3, 1, 1, 1));
        String shadow = hash(inGroup(1, 1, 2, 2), inGroup(2, 1, 1, 2), inGroup(3, 1, 2, 1));
        assertNotEquals(real, shadow);
        // and the order of the groups (which was put on the bottom last)
        assertNotEquals(hash(inGroup(1, 1, 1, 1), inGroup(2, 1, 2, 1)), hash(inGroup(1, 1, 2, 1), inGroup(2, 1, 1, 1)));
    }
}
