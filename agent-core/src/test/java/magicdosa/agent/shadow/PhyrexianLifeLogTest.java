package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;

import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

/**
 * 2026-12-03 audit G5: in gen1 self-play game sgen1-39-g3 seat 1 (Izzet, no green source) casts Mutagenic Growth at
 * 2 life, pays {G/P} with its last 2 life and loses. The record holds no mana for the cast. Seat 0's shadow replayed it
 * with Forge AI, which gives up on a Phyrexian shard at life <= 2 ("recorded cast of Mutagenic Growth was not played");
 * the replay now pays the recorded life itself, and the stream is reproduced to the game's end.
 */
class PhyrexianLifeLogTest {

    @Test
    void aCastPaidWithTheLastLifeIsReplayed() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        Path log = Path.of(getClass().getResource("sgen1-39-g3.pb.gz").toURI());
        List<LogRecord> records = GameRecord.read(log);
        ShadowGame.Result r = new ShadowGame(GameRecord.of(log, records, 0), keys, false, false).run();
        String why = "samples: " + r.samples;
        assertEquals(List.of(), r.replayMismatches, "the other seat's replay: " + why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(0, r.searchSkipped, why);
    }
}
