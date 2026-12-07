package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.model.Evaluator;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.session.Agent;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * The per-match mulligan values in a real match (2026-12-07 user decision): every MULLIGAN of the agent seat records
 * its values (keep, V(6), V(5), V(4), hands per level); the match's later games reuse the seat's table; the shadow
 * follows every decision; and the same seed played twice in one JVM gives the same decisions, values and flags.
 * A stand-in value network values a start position by the lands in the seat's hand (best with three).
 */
class MulliganValueMatchTest {
    private static Deck deck;
    private static CardKeys keys;
    private static Set<String> lands;

    @BeforeAll
    static void forge() throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        deck = DeckFiles.load(new File(System.getProperty("magicdosa.repo"), "decks/IzzetProwess.dck"));
        keys = CardKeys.load();
        lands = new HashSet<>();
        for (var e : deck.getMain().toFlatList()) {
            if (e.getRules().getType().isLand()) {
                lands.add(keys.oracleIdByName(e.getName()));
            }
        }
    }

    private static final class Lands implements Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int n = 0;
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() == r.getSeat() && lands.contains(g.getOracleId())) {
                    n++;
                }
            }
            return new Evaluation(new float[candidates.size()], Math.max(0, 1 - Math.abs(n - 3) / 3.0));
        }

        @Override
        public void close() {
        }
    }

    private static List<LogRecord> read(Path log) throws Exception {
        List<LogRecord> out = new ArrayList<>();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(log)))) {
            LogRecord r;
            while ((r = LogRecord.parseDelimitedFrom(in)) != null) {
                out.add(r);
            }
        }
        return out;
    }

    /** The agent seat's decisions of a match folder, game by game, as text. */
    private static List<String> play(Path dir) throws Exception {
        Path stats = dir.resolve("stats");
        System.setProperty("magicdosa.shadowStats", stats.toString());
        try {
            Agent agent = new Agent(new RandomPolicy(), null, keys, null); // the shadow Forge AI policy
            ForgeMatchRunner runner = new ForgeMatchRunner(new LocalDecisionClient(agent), keys, Mode.MODE_TRAINING,
                "test", true);
            runner.playMatch("mv", deck, deck, Set.of(0), 93_101, dir);
        } finally {
            System.clearProperty("magicdosa.shadowStats");
        }
        List<String> out = new ArrayList<>();
        for (int g = 1; Files.exists(dir.resolve("mv-g" + g + ".pb.gz")); g++) {
            for (LogRecord r : read(dir.resolve("mv-g" + g + ".pb.gz"))) {
                if (r.hasDecision() && r.getDecision().getRequest().getSeat() == 0) {
                    out.add("g" + g + " " + com.google.protobuf.TextFormat.shortDebugString(r.getDecision().getResponse()));
                }
            }
            List<String> lines = Files.readAllLines(stats.resolve("mv-g" + g + ".txt"));
            assertTrue(lines.contains("shadow.recoveries=0/0/0"), "game " + g + ": " + lines);
            assertTrue(lines.contains("withoutShadow={}"), "game " + g + ": " + lines);
        }
        return out;
    }

    @Test
    void theSeatsMulligansUseTheMatchsTableAndASameSeedRerunIsIdentical(@TempDir Path dir) throws Exception {
        System.setProperty("magicdosa.pregame.valueNetwork", "true");
        magicdosa.agent.model.LeafNetwork.use(new Lands(), "lands");
        List<String> first;
        List<String> second;
        try {
            first = play(dir.resolve("a"));
            second = play(dir.resolve("b"));
        } finally {
            System.clearProperty("magicdosa.pregame.valueNetwork");
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
        assertEquals(first, second, "the same seed twice");
        int mulligans = 0;
        int computed = 0;
        for (int g = 1; Files.exists(dir.resolve("a").resolve("mv-g" + g + ".pb.gz")); g++) {
            for (LogRecord r : read(dir.resolve("a").resolve("mv-g" + g + ".pb.gz"))) {
                if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != 0
                        || r.getDecision().getRequest().getType() != DecisionType.DECISION_TYPE_MULLIGAN) {
                    continue;
                }
                var mv = r.getDecision().getResponse().getSteps(0).getDiagnostics().getMulligan();
                assertEquals(2000, mv.getHands6(), mv.toString());
                assertEquals(500, mv.getHands5());
                assertEquals(500, mv.getHands4());
                assertTrue(mv.getV6() >= mv.getV5() && mv.getV5() >= mv.getV4(), mv.toString());
                mulligans++;
                computed += mv.getCached() ? 0 : 1;
            }
        }
        assertTrue(mulligans >= 2, "the match's games each ask a MULLIGAN");
        assertTrue(computed <= 2, "at most one table per play/draw: " + computed + " of " + mulligans);
    }
}
