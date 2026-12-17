package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * gen1 round 1 self-play (12-15), se12-gen1a-101-g2 seat 0 turn 12: Birthing Ritual looks at the top seven and, with no
 * sacrifice, puts them on the bottom in a random order. After seat 0's answer, with the effect still resolving, the live
 * shadow put the next recorded draw on top of the seven, so that card went to the bottom and the last of the seven
 * stayed on top, its place known: the next turn start differed, its rebuild too, and 15 decisions had no search.
 */
class AnsweredLookLogTest {

    @Test
    void theCardsLookedAtStayOnTopUntilTheEffectMovesThem() throws Exception {
        ShadowGame.Result r = LiveOrderLog.followedWithoutSkips("se12-gen1a-101-g2-t14.pb.gz", 0);
        assertEquals(0, r.recoveries1 + r.recoveries2 + r.recoveries3, "recoveries; samples: " + r.samples);
    }
}
