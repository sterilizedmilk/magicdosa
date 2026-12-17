package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

/**
 * gen1 round 1 self-play (12-15), se12-gen1a-38-g2 seat 0 turn 9: Ob Nixilis, the Adversary's +1 ("each opponent loses
 * 2 life unless they discard a legendary artifact or creature card"). The other seat discarded Pia, Aether Ascetic; the
 * record moves the card first and then says the cost was paid. The replay let Forge AI pick the card from the sampled
 * hand, and it discarded another object (L2 at decision 107, two decisions without search).
 */
class UnlessDiscardLogTest {

    @Test
    void theOtherSeatDiscardsTheRecordedCard() throws Exception {
        CostTokenTargetLogTest.followed("se12-gen1a-38-g2-t10.pb.gz", 0);
    }
}
