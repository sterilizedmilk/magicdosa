package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.model.Evaluator;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.SearchConfig;
import magicdosa.agent.session.Agent;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Prior;
import magicdosa.protocol.v1.SearchHorizon;
import magicdosa.protocol.v1.SearchSkipReason;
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
 * Search at the mulligan (2026-12-07 user decision, switch magicdosa.pregame.search): in a real match in one JVM the
 * agent seat's MULLIGAN requests are searched from the game start to the end of its second own turn. A stand-in value
 * network values a position by the permanents the seat controls, so a hand that cannot make land drops is worth little
 * at the horizon and nothing at the mulligan request itself: only the playout tells keep from mulligan. The seat plays
 * a land-light deck (4 lands in 40), so hands with 0 or 1 land come up.
 */
class PregameSearchTest {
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

    /** The seat's permanents on the battlefield, a tenth each (at most 1); uniform priors. */
    private static final class Permanents implements Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int n = 0;
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == r.getSeat()) {
                    n++;
                }
            }
            // the policy (the turn playout's player): a land drop first, else casting, else the first candidate
            float[] p = new float[candidates.size()];
            for (int i = 0; i < p.length; i++) {
                int c = candidates.get(i);
                var k = c < 0 ? null : r.getCandidates(c);
                p[i] = k == null ? 0.1f : k.hasPlayLand() ? 0.6f : k.hasCastSpell() ? 0.2f : 0.1f;
            }
            return new Evaluation(p, Math.min(1.0, n / 10.0));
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
    void theMulliganIsSearchedToTheSeatsSecondTurnAndLandlessHandsGo(@TempDir Path dir) throws Exception {
        Deck fewLands = new Deck(deck);
        int lands = 0;
        Set<String> landIds = new HashSet<>();
        for (var e : new ArrayList<>(fewLands.getMain().toFlatList())) {
            if (e.getRules().getType().isLand()) {
                landIds.add(keys.oracleIdByName(e.getName()));
                if (lands++ >= 4) {
                    fewLands.getMain().remove(e);
                }
            }
        }
        Path stats = dir.resolve("stats");
        System.setProperty("magicdosa.pregame.search", "true");
        System.setProperty("magicdosa.shadowStats", stats.toString());
        magicdosa.agent.model.LeafNetwork.use(new Permanents(), "permanents");
        try {
            Agent agent = new Agent(new RandomPolicy(), null, keys, SearchConfig.fromSystemProperties(1).perCandidate(12, 1));
            ForgeMatchRunner runner = new ForgeMatchRunner(new LocalDecisionClient(agent), keys, Mode.MODE_TRAINING,
                "test", true);
            runner.playMatch("ps", fewLands, deck, Set.of(0), 92_101, dir);
        } finally {
            System.clearProperty("magicdosa.pregame.search");
            System.clearProperty("magicdosa.shadowStats");
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
        int searched = 0;
        int landlessSevens = 0;
        int landlessSevensKept = 0;
        for (int g = 1; Files.exists(dir.resolve("ps-g" + g + ".pb.gz")); g++) {
            String game = "game " + g;
            for (LogRecord r : read(dir.resolve("ps-g" + g + ".pb.gz"))) {
                if (!r.hasDecision()) {
                    continue;
                }
                assertNotEquals(Decider.DECIDER_UNINTENDED_FALLBACK, r.getDecision().getDecider(), game);
                DecisionRequest q = r.getDecision().getRequest();
                if (q.getSeat() != 0) {
                    continue;
                }
                var resp = r.getDecision().getResponse();
                if (q.getType() == DecisionType.DECISION_TYPE_MULLIGAN) {
                    var m = resp.getSteps(0).getMethod();
                    assertTrue(m.hasRan(), game + ": the mulligan was not searched: " + m);
                    assertEquals(SearchHorizon.SEARCH_HORIZON_PREGAME, m.getRan().getHorizon(), game);
                    assertEquals(Prior.PRIOR_UNIFORM, m.getPrior(), game);
                    long visits = resp.getSteps(0).getCandidateStatsList().stream().mapToLong(c -> c.getVisits()).sum();
                    assertTrue(visits > 0, game + ": no visits: " + resp.getSteps(0));
                    searched++;
                    int hand = 0;
                    int handLands = 0;
                    for (GameObject o : q.getObservation().getObjectsList()) {
                        if (o.getZone() == Zone.ZONE_HAND && o.getOwnerSeat() == 0) {
                            hand++;
                            handLands += landIds.contains(o.getOracleId()) ? 1 : 0;
                        }
                    }
                    System.out.println(game + " D" + q.getDecisionId() + " hand " + hand + " lands " + handLands + " chose "
                        + com.google.protobuf.TextFormat.shortDebugString(q.getCandidates(resp.getChosen(0))) + " stats "
                        + resp.getSteps(0).getCandidateStatsList().stream()
                            .map(c -> c.getVisits() + "/" + c.getMeanValue()).toList());
                    if (hand == 7 && handLands == 0) {
                        landlessSevens++;
                        landlessSevensKept += q.getCandidates(resp.getChosen(0)).getKeep() ? 1 : 0;
                    }
                } else if (q.getType() == DecisionType.DECISION_TYPE_BOTTOM_CARDS
                        || q.getType() == DecisionType.DECISION_TYPE_PLAY_OR_DRAW) {
                    assertEquals(SearchSkipReason.SEARCH_SKIP_REASON_VALUE_NETWORK, resp.getSteps(0).getMethod().getSkipped(),
                        game + " " + q.getType());
                }
            }
            List<String> lines = Files.readAllLines(stats.resolve("ps-g" + g + ".txt"));
            String text = String.join("\n", lines);
            for (String l : lines) {
                for (String part : l.split(", ")) {
                    if (part.contains("pregame") || part.contains("horizon") || part.contains("leaf") || part.contains("turn playout")
                            || part.contains("before the root") || part.contains("no root") || part.contains("problem")) {
                        System.out.println(game + " stats: " + part);
                    }
                }
            }
            assertTrue(lines.contains("shadow.recoveries=0/0/0"), game + ": " + text);
            String decisions = lines.stream().filter(l -> l.startsWith("shadow.decisions=")).findFirst().orElseThrow();
            String matched = lines.stream().filter(l -> l.startsWith("shadow.matched=")).findFirst().orElseThrow();
            assertEquals(decisions.substring("shadow.decisions=".length()), matched.substring("shadow.matched=".length()),
                game + ": " + text);
        }
        assertTrue(searched > 0, "no MULLIGAN was searched");
        assertTrue(landlessSevens > 0, "no landless 7-card hand came up: the scenario did not happen");
        assertEquals(0, landlessSevensKept, "landless 7-card hands kept: " + landlessSevensKept + " of " + landlessSevens);
    }
}
