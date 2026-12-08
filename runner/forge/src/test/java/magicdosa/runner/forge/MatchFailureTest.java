package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.runner.forge.harness.LogCheck;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * A match whose agent-core goes away (gate1-gumbel-4x-vs-1x g44-19: agent-core out of memory) still leaves each game's
 * log with its last record: game over for a game Forge ended (it used to be written only after a successful send),
 * GameAborted for a game that stopped mid-play; the runner reports both in {@link ForgeMatchRunner.MatchFailed}.
 */
class MatchFailureTest {
    private static Deck deck;
    private static CardKeys keys;

    @BeforeAll
    static void forge() throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        deck = DeckFiles.load(new File(System.getProperty("magicdosa.repo"), "decks/IzzetProwess.dck"));
        keys = CardKeys.load();
    }

    /**
     * The random agent in-process until it dies: at the game-over message ({@code onGameOver}) or at the
     * {@code failAtDecision}-th request; from then on every call fails, as a dead agent-core's stream does.
     */
    private static final class DyingClient implements DecisionClient {
        private final LocalDecisionClient alive = new LocalDecisionClient(new RandomPolicy());
        private final boolean onGameOver;
        private final int failAtDecision;
        private int decisions;
        private boolean dead;
        /** fail as a client that knows agent-core is gone (its process ended) */
        private boolean gone;

        DyingClient(boolean onGameOver, int failAtDecision) {
            this.onGameOver = onGameOver;
            this.failAtDecision = failAtDecision;
        }

        DyingClient gone() {
            gone = true;
            return this;
        }

        @Override
        public HelloReply hello(Hello hello) {
            return alive.hello(hello);
        }

        @Override
        public void send(AdapterMessage m) throws Exception {
            if (dead || onGameOver && m.hasGameOver()) {
                dead = true;
                throw new IllegalStateException("agent-core stream failed: UNKNOWN: Application error processing RPC");
            }
            alive.send(m);
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) throws Exception {
            if (dead || ++decisions == failAtDecision) {
                dead = true;
                if (gone) {
                    throw new magicdosa.adapter.forge.AgentUnavailableException("agent-core exited with code 3");
                }
                throw new IllegalStateException("agent-core stream failed: UNAVAILABLE");
            }
            return alive.decide(r);
        }
    }

    private static LogRecord last(Path log) throws Exception {
        LogRecord last = null;
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(log)))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                last = r;
            }
        }
        return last;
    }

    @Test
    void gameEndedWhileAgentCoreIsGoneKeepsItsGameOverRecord(@TempDir Path dir) throws Exception {
        ForgeMatchRunner runner = new ForgeMatchRunner(new DyingClient(true, -1), keys, Mode.MODE_TRAINING, "test", true);
        var e = assertThrows(ForgeMatchRunner.MatchFailed.class,
            () -> runner.playMatch("f", deck, deck, Set.of(0), 91_001, dir));
        assertEquals(1, e.ended().size());
        assertNull(e.aborted());
        assertTrue(e.ended().get(0).getTurns() > 0);
        LogRecord last = last(dir.resolve("f-g1.pb.gz"));
        assertTrue(last.hasGameOver(), "last record: " + last.getRecordCase());
        assertEquals(e.ended().get(0).getWinnerSeat(), last.getGameOver().getWinnerSeat());
        assertEquals(java.util.List.of(), LogCheck.check(dir));
    }

    @Test
    void gameStoppedMidPlayEndsWithAnAbortedRecord(@TempDir Path dir) throws Exception {
        ForgeMatchRunner runner = new ForgeMatchRunner(new DyingClient(false, 5), keys, Mode.MODE_TRAINING, "test", true);
        var e = assertThrows(ForgeMatchRunner.MatchFailed.class,
            () -> runner.playMatch("a", deck, deck, Set.of(0), 91_002, dir));
        assertEquals(0, e.ended().size(), () -> "the seeded game ended before the failing decision: " + e.ended());
        assertNotNull(e.aborted());
        assertTrue(e.aborted().getCause().contains("agent-core stream failed"), e.aborted().getCause());
        LogRecord last = last(dir.resolve("a-g1.pb.gz"));
        assertTrue(last.hasAborted(), "last record: " + last.getRecordCase());
        assertEquals(e.aborted(), last.getAborted());
        assertEquals(java.util.List.of(), LogCheck.check(dir));
    }

    /** 2026-12-09: a decision pending when agent-core's process ended aborts the game at once; Forge AI does not answer it. */
    @Test
    void agentCoreGoneMidDecisionAbortsTheGameWithoutAFallback(@TempDir Path dir) throws Exception {
        ForgeMatchRunner runner = new ForgeMatchRunner(new DyingClient(false, 5).gone(), keys, Mode.MODE_TRAINING, "test", true);
        var e = assertThrows(ForgeMatchRunner.MatchFailed.class,
            () -> runner.playMatch("u", deck, deck, Set.of(0), 91_002, dir));
        assertNotNull(e.aborted());
        assertTrue(e.aborted().getCause().contains("agent-core exited with code 3"), e.aborted().getCause());
        int fallbacks = 0;
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(dir.resolve("u-g1.pb.gz"))))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                if (r.hasDecision() && r.getDecision().getDecider() == magicdosa.protocol.v1.Decider.DECIDER_UNINTENDED_FALLBACK) {
                    fallbacks++;
                }
            }
        }
        assertEquals(0, fallbacks, "no decision answered by Forge AI");
        assertTrue(last(dir.resolve("u-g1.pb.gz")).hasAborted());
        assertEquals(java.util.List.of(), LogCheck.check(dir));
    }
}
