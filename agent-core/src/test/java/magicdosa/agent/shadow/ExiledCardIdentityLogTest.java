package magicdosa.agent.shadow;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Expressive Iteration's "you may play the exiled card this turn" effect remembers the card it exiled. In sgen1-101-g3
 * turn 8 the real game showed that card (Mishra's Bauble #507), the shadow's sampled card there traded places with a
 * Bauble from the library, and the effect still remembered the sampled card: the recorded cast from exile was not
 * among the seat's abilities, the shadow went on to combat without it, and the replay's attack was refused there (the
 * live hang of 2026-12-03). An identity swap now moves what remembered one card to the other.
 */
class ExiledCardIdentityLogTest {

    @Test
    void theCastFromExileAfterAnIdentitySwapIsReplayed() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("sgen1-101-g3-cut.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, true).run();
        String why = "replay: " + r.replayMismatches + "; samples: " + r.samples;
        assertTrue(r.replayMismatches.stream().noneMatch(m -> m.startsWith("turn 8 ")), why);
        assertTrue(r.samples.stream().noneMatch(m -> m.startsWith("turn 8 ")), why);
    }
}
