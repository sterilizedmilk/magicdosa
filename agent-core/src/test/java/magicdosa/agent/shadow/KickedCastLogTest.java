package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A kicked cast of the other seat (encoder-11 verification, 2026-12-04). An agent seat chooses its kicker while Forge
 * lists the abilities, so the cast's recorded chooseOptionalCosts says nothing either way, and the replay cast
 * Consult the Star Charts without its kicker (e11p1-1-g2 turn 14: "recorded [U, U, W, U], spent [U, U]", stack
 * optional_costs real 1, shadow 0). The replay now takes the optional costs from the cast's spell on the stack in the
 * record's next observation (protocol 36).
 */
class KickedCastLogTest {

    @Test
    void aKickedCastOfTheOtherSeatIsReplayedKicked() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("e11p1-1-g2.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, false).run();
        String why = "replay: " + r.replayMismatches + "; samples: " + r.samples;
        assertTrue(r.replayMismatches.stream().noneMatch(m -> m.contains("payment of Consult the Star Charts")), why);
        assertTrue(r.samples.stream().noneMatch(m -> m.contains("optional_costs")), why);
    }
}
