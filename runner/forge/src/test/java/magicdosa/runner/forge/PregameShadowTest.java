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
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.SearchSkipReason;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * A game that starts with three mulligans of the agent seat, decided by the value network in the live shadow
 * (2026-11-29 directive item 4), is followed by the shadow without a mismatch. Before the fix a pregame answer went on
 * to the search code, which refused a MULLIGAN root; the adapter took that as a communication error and the shadow's
 * Forge AI bottomed other cards than the real game, so the shadow fell out of step and, at the third mulligan, could
 * not recover before turn 1 (smoke sm0-g1 D10: the rest of the game without search).
 */
class PregameShadowTest {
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

    /** A start is worth 0.2 per mulligan taken, up to three; a fourth is worth nothing: three mulligans, then keep. */
    private static final class ThreeMulligans implements Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int m = 0;
            for (PlayerState p : r.getObservation().getPlayersList()) {
                if (p.getSeat() == r.getSeat()) {
                    m = p.getMulligans();
                }
            }
            return new Evaluation(new float[candidates.size()], m <= 3 ? 0.2 * m : 0);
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

    @Test
    void threeMulligansByTheValueNetworkKeepTheShadowInStep(@TempDir Path dir) throws Exception {
        Path stats = dir.resolve("stats");
        System.setProperty("magicdosa.pregame.valueNetwork", "true");
        System.setProperty("magicdosa.shadowStats", stats.toString());
        magicdosa.agent.model.LeafNetwork.use(new ThreeMulligans(), "three-mulligans");
        try {
            Agent agent = new Agent(new RandomPolicy(), null, keys, null); // the shadow Forge AI policy
            ForgeMatchRunner runner = new ForgeMatchRunner(new LocalDecisionClient(agent), keys, Mode.MODE_TRAINING,
                "test", true);
            runner.playMatch("pm", deck, deck, Set.of(0), 91_101, dir);
        } finally {
            System.clearProperty("magicdosa.pregame.valueNetwork");
            System.clearProperty("magicdosa.shadowStats");
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
        // the real game: the agent seat mulliganed three times, then kept, every answer the value network's
        int mulligans = 0;
        int keeps = 0;
        int bottoms = 0;
        for (LogRecord r : read(dir.resolve("pm-g1.pb.gz"))) {
            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != 0) {
                continue;
            }
            DecisionRequest q = r.getDecision().getRequest();
            if (q.getType() == DecisionType.DECISION_TYPE_MULLIGAN) {
                var c = q.getCandidates(r.getDecision().getResponse().getChosen(0));
                if (c.getKeep()) {
                    keeps++;
                } else {
                    mulligans++;
                }
            } else if (q.getType() == DecisionType.DECISION_TYPE_BOTTOM_CARDS) {
                bottoms++;
                assertEquals(q.getConstraints().getMin(), r.getDecision().getResponse().getChosenCount());
            } else {
                continue;
            }
            assertEquals(SearchSkipReason.SEARCH_SKIP_REASON_VALUE_NETWORK,
                r.getDecision().getResponse().getSteps(0).getMethod().getSkipped(), q.getType().name());
        }
        assertEquals(3, mulligans);
        assertEquals(1, keeps);
        assertEquals(3, bottoms, "one bottom-card choice after each mulligan (1, 2, 3 cards)");
        // the shadow followed every decision of the game without a recovery
        List<String> lines = Files.readAllLines(stats.resolve("pm-g1.txt"));
        String text = String.join("\n", lines);
        assertTrue(lines.contains("shadow.recoveries=0/0/0"), text);
        assertTrue(lines.contains("withoutShadow={}"), text);
        String decisions = lines.stream().filter(l -> l.startsWith("shadow.decisions=")).findFirst().orElseThrow();
        String matched = lines.stream().filter(l -> l.startsWith("shadow.matched=")).findFirst().orElseThrow();
        assertEquals(decisions.substring("shadow.decisions=".length()), matched.substring("shadow.matched=".length()), text);
    }
}
