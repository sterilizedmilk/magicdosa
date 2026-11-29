package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.shadow.GameRecord;
import magicdosa.agent.shadow.ShadowGame;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * New Forge (2.0.17) shadow class, seeds 85000+: the other seat scries and keeps cards on top in an order of its own
 * (Preordain), then draws, in the turn in which it wins, after our last decision. Verification 1 takes the order a
 * scry left from the next hidden-state record (with the cards that left the library since put back in front), and
 * after our last decision there was none: the shadow drew another card, the other seat's recorded casts were "not
 * found among the seat's abilities", and the shadow played on past the real game's end ("the record has no more
 * decisions", a turn start with no real counterpart). The adapter now writes the hidden state at the game end.
 */
class OtherSeatScryShadowTest {
    private static Deck izzet;
    private static Deck lands;
    private static CardKeys keys;

    @BeforeAll
    static void forge() throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        izzet = DeckFiles.load(new File(System.getProperty("magicdosa.repo"), "decks/IzzetProwess.dck"));
        lands = new Deck(izzet);
        for (var c : new ArrayList<>(lands.getMain().toFlatList())) {
            if (!c.getRules().getType().isLand()) {
                lands.getMain().remove(c); // the agent seat has nothing to cast: few decisions of ours in the other turn
            }
        }
        keys = CardKeys.load();
    }

    @Test
    void aScryInTheTurnTheOtherSeatWinsIsFollowedToTheEnd(@TempDir Path dir) throws Exception {
        int afterLastDecision = 0;
        StringBuilder seen = new StringBuilder();
        Path base = System.getProperty("keepDir") != null ? Path.of(System.getProperty("keepDir")) : dir;
        for (int m = 0; m < 12 && afterLastDecision == 0; m++) {
            Path matchDir = base.resolve("m" + m);
            ForgeMatchRunner runner = new ForgeMatchRunner(new LocalDecisionClient(new RandomPolicy()), keys,
                Mode.MODE_TRAINING, "test", true);
            runner.playMatch("sc", lands, izzet, Set.of(0), 91_301 + m, matchDir);
            for (int g = 1; Files.exists(matchDir.resolve("sc-g" + g + ".pb.gz")); g++) {
                Path log = matchDir.resolve("sc-g" + g + ".pb.gz");
                List<LogRecord> records = GameRecord.read(log);
                int lastDecision = -1;
                int lastScry = -1;
                long lastEventSeq = -1;
                long lastPrivilegedSeq = -1;
                for (int i = 0; i < records.size(); i++) {
                    LogRecord r = records.get(i);
                    if (r.hasEvent() && r.getEvent().getViewerSeat() == 0) {
                        lastEventSeq = r.getEvent().getSeq();
                    }
                    if (r.hasPrivileged() && r.getPrivileged().getSeat() == 0) {
                        lastPrivilegedSeq = r.getPrivileged().getSeq();
                    }
                    if (r.hasDecision() && r.getDecision().getRequest().getSeat() == 0) {
                        lastDecision = i;
                    }
                    if (r.hasEvent() && r.getEvent().getViewerSeat() == 0
                            && r.getEvent().getBodyCase() == Event.BodyCase.LIBRARY_ARRANGED
                            && r.getEvent().getLibraryArranged().getSeat() == 1 && r.getEvent().getLibraryArranged().getToTop() >= 1) {
                        lastScry = i;
                    }
                }
                if (lastScry > lastDecision) {
                    afterLastDecision++;
                }
                // the hidden state after the last event: the end of the game is covered (the fix itself)
                assertTrue(lastPrivilegedSeq >= lastEventSeq, "game " + g + " of match " + m
                    + ": no hidden-state record after the last event (" + lastPrivilegedSeq + " < " + lastEventSeq + ")");
                ShadowGame.Result s = new ShadowGame(GameRecord.of(log, records, 0), keys, false, false).run();
                String game = "match " + m + " game " + g + ": end " + s.end + " " + s.samples + " " + s.replayMismatches;
                seen.append(' ').append(game);
                assertEquals(s.decisions, s.decisionsMatched, game);
                assertEquals(s.snapshots, s.snapshotsMatched, game);
                assertTrue(s.sameEnd, game);
                assertTrue(s.replayMismatches.stream().noneMatch(x -> x.contains("not found among")), game);
            }
        }
        assertTrue(afterLastDecision > 0, "no game had a scry of the other seat after our last decision:" + seen);
    }
}
