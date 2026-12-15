package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

/**
 * gen1 round 1 self-play (12-15): Surgical Extraction shows every copy of a card in the other seat's hand and library,
 * and the sampled 60 of a game 2 held more of them. se12-gen1a-40-g2 seat 1 turn 9: one Mutagenic Growth found, two in
 * the shadow. se12-gen1a-176-g2 seat 0 turn 14: none found, and the shadow asked for a choice the real game never asked.
 */
class NameSearchLogTest {

    @Test
    void copiesTheSearchDidNotFindLeaveTheSampledDeck() throws Exception {
        LiveOrderLog.followedWithoutSkips("se12-gen1a-40-g2-t10.pb.gz", 1);
    }

    @Test
    void aSearchThatFoundNothingIsKnownBeforeItResolves() throws Exception {
        CostTokenTargetLogTest.followed("se12-gen1a-176-g2-t15.pb.gz", 0);
        LiveOrderLog.followedWithoutSkips("se12-gen1a-176-g2-t15.pb.gz", 0);
    }
}
