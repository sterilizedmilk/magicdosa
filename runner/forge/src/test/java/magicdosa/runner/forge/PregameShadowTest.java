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

    /**
     * 12-09 planning decision: once another mulligan would leave no cards in hand, keep is the only option and the hand
     * is kept without asking (a single-option decision, counted). Before it a seat that kept answering "mulligan" never
     * left the loop: Forge's mulligan of an empty hand moves no card and does not count (Lyra sparring smoke1: 52,441
     * mulligans at 0 cards). Here the agent seat answers every mulligan question with a mulligan: it mulligans down to
     * one card, keeps it without being asked, and the games are played to their end.
     */
    @Test
    void aMulliganThatWouldLeaveNoCardsIsNoOption(@TempDir Path dir) throws Exception {
        LocalDecisionClient agent = new LocalDecisionClient(new Agent(new RandomPolicy(), null, keys, null));
        magicdosa.adapter.forge.DecisionClient alwaysMulligan = new magicdosa.adapter.forge.DecisionClient() {
            @Override
            public magicdosa.protocol.v1.HelloReply hello(magicdosa.protocol.v1.Hello hello) throws Exception {
                return agent.hello(hello);
            }

            @Override
            public void send(magicdosa.protocol.v1.AdapterMessage message) throws Exception {
                agent.send(message);
            }

            @Override
            public magicdosa.protocol.v1.DecisionResponse decide(DecisionRequest request) throws Exception {
                magicdosa.protocol.v1.DecisionResponse r = agent.decide(request);
                if (request.getType() != DecisionType.DECISION_TYPE_MULLIGAN) {
                    return r;
                }
                for (int i = 0; i < request.getCandidatesCount(); i++) {
                    if (!request.getCandidates(i).getKeep()) {
                        return r.toBuilder().clearChosen().addChosen(i).build();
                    }
                }
                throw new AssertionError("a mulligan question without the mulligan: " + request.getCandidatesList());
            }
        };
        ForgeMatchRunner runner = new ForgeMatchRunner(alwaysMulligan, keys, Mode.MODE_TRAINING, "test", true);
        ForgeMatchRunner.Result result = runner.playMatch("em", deck, deck, Set.of(0), 91_301, dir);
        assertTrue(result.games() > 0 && result.overs().size() == result.games(), "the match did not finish");
        // the real game 1: six mulligans asked (hands of 7 to 2 cards); the hand of one card kept without a question
        int mulligans = 0;
        int smallestAsked = Integer.MAX_VALUE;
        boolean kept = false;
        for (LogRecord r : read(dir.resolve("em-g1.pb.gz"))) {
            if (r.hasDecision() && r.getDecision().getRequest().getSeat() == 0
                    && r.getDecision().getRequest().getType() == DecisionType.DECISION_TYPE_MULLIGAN) {
                mulligans++;
                for (PlayerState p : r.getDecision().getRequest().getObservation().getPlayersList()) {
                    if (p.getSeat() == 0) {
                        smallestAsked = Math.min(smallestAsked, p.getHandSize());
                    }
                }
            }
            if (r.hasEvent() && r.getEvent().getViewerSeat() == 0 && r.getEvent().hasMulligan()
                    && r.getEvent().getMulligan().getSeat() == 0 && r.getEvent().getMulligan().getKeep()) {
                kept = true;
            }
        }
        assertEquals(6, mulligans, "mulligans asked in game 1");
        assertEquals(2, smallestAsked, "the smallest hand asked about");
        assertTrue(kept, "the keep is in the record");
        assertTrue(result.stats().mulliganFloorKeeps() >= result.games(), "kept without being asked: "
            + result.stats().mulliganFloorKeeps() + " in " + result.games() + " games");
    }

    /**
     * The other seat's Forge AI (smart mulligan off, the default since 11-30) mulligans a deck with 8 lands in 44 cards (a hand of 0 or 1 land) and
     * bottoms cards by its plain rule, which asks its own controller "would you scry this card to the bottom?" about
     * each card of the hand. Those questions are Forge AI weighing its own answer, not choices in the game. Before the
     * fix they were reported as public ResolutionChoices (willPutCardOnTop) before the BottomCards event, so the
     * shadow's replay found no recorded bottom cards, its Forge AI bottomed other cards, and at the agent seat's next
     * mulligan the shadow's hand sizes were off (real 5, shadow 7): recovery 2 failed and the search was skipped
     * (AllPairings 16x3 on main 721ac6e: all 4 search skips).
     */
    @Test
    void theOtherSeatsMulligansAndBottomCardsKeepTheShadowInStep(@TempDir Path dir) throws Exception {
        Deck fewLands = new Deck(deck);
        int lands = 0;
        for (var e : new ArrayList<>(fewLands.getMain().toFlatList())) {
            if (e.getRules().getType().isLand() && lands++ >= 8) {
                fewLands.getMain().remove(e);
            }
        }
        // matches until the other seat has bottomed cards (each match is checked in full)
        int bottoms = 0;
        StringBuilder seen = new StringBuilder();
        for (int m = 0; m < 6 && bottoms == 0; m++) {
            Path matchDir = dir.resolve("m" + m);
            Path stats = matchDir.resolve("stats");
            System.setProperty("magicdosa.shadowStats", stats.toString());
            try {
                Agent agent = new Agent(new RandomPolicy(), null, keys, null); // the shadow Forge AI policy
                ForgeMatchRunner runner = new ForgeMatchRunner(new LocalDecisionClient(agent), keys, Mode.MODE_TRAINING,
                    "test", true);
                runner.playMatch("tm", deck, fewLands, Set.of(0), 91_201 + m, matchDir);
            } finally {
                System.clearProperty("magicdosa.shadowStats");
            }
            for (int g = 1; Files.exists(matchDir.resolve("tm-g" + g + ".pb.gz")); g++) {
                String game = "match " + m + " game " + g;
                for (LogRecord r : read(matchDir.resolve("tm-g" + g + ".pb.gz"))) {
                    if (!r.hasEvent()) {
                        continue;
                    }
                    var e = r.getEvent();
                    if (e.hasMulligan() && e.getMulligan().getSeat() == 1) {
                        seen.append(' ').append(game).append(e.getMulligan().getKeep() ? ": keep" : ": mulligan");
                    }
                    if (e.hasBottomCards() && e.getBottomCards().getSeat() == 1) {
                        bottoms++; // which cards stays hidden from seat 0
                    }
                    assertTrue(!e.hasResolutionChoice()
                            || !e.getResolutionChoice().getEnginePrompt().equals("willPutCardOnTop"),
                        game + ": Forge AI's own weighing reported as a choice: " + e);
                }
                List<String> lines = Files.readAllLines(stats.resolve("tm-g" + g + ".txt"));
                String text = String.join("\n", lines);
                assertTrue(lines.contains("shadow.recoveries=0/0/0"), game + ": " + text);
                assertTrue(lines.contains("withoutShadow={}"), game + ": " + text);
                String decisions = lines.stream().filter(l -> l.startsWith("shadow.decisions=")).findFirst().orElseThrow();
                String matched = lines.stream().filter(l -> l.startsWith("shadow.matched=")).findFirst().orElseThrow();
                assertEquals(decisions.substring("shadow.decisions=".length()), matched.substring("shadow.matched=".length()),
                    game + ": " + text);
            }
        }
        assertTrue(bottoms > 0, "the other seat bottomed no cards: the scenario did not happen;" + seen);
    }
}
