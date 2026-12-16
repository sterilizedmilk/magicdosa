package magicdosa.agent.shadow;

import magicdosa.agent.encoder.HandPrior;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.model.HandHead;
import magicdosa.agent.model.HandModel;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.HandBelief;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hand belief (docs/hand-belief.md) in real searches: deals follow the head's probabilities, the head is asked once
 * per search, and nothing depends on the cards the other seat really holds.
 */
class HandBeliefScenarioTest {
    private final double was = HandBelief.UNIFORM;

    @AfterEach
    void restore() {
        HandBelief.UNIFORM = was;
        HandHead.use(null, "", "");
        ForgeSearchGame.dealTrace(null);
    }

    /** Says {@code p} for the name with {@code copies} unseen copies, arithmetic for the rest; keeps what it was asked. */
    private static final class Fake implements HandModel {
        final Vocab vocab;
        final int copies;
        final double p;
        final List<DecisionRequest> asked = Collections.synchronizedList(new ArrayList<>());
        volatile String name = "";

        Fake(int copies, double p) throws java.io.IOException {
            vocab = Vocab.load();
            this.copies = copies;
            this.p = p;
        }

        @Override
        public Answer hand(DecisionRequest r, List<Integer> candidates) {
            asked.add(r);
            HandPrior.Prior prior = HandPrior.of(r.getObservation(), r.getSeat(), vocab);
            double[] out = new double[prior.names().size()];
            for (int i = 0; i < out.length; i++) {
                HandPrior.Name n = prior.names().get(i);
                out[i] = n.copies() == copies ? p : n.feat()[HandPrior.COLUMNS.indexOf("e12_prior_any")];
                name = n.copies() == copies ? n.oracleId() : name;
            }
            return new Answer(prior, out);
        }

        @Override
        public void close() {
        }
    }

    private record Run(List<List<String>> deals, Map<String, Integer> counts) {
    }

    /** Seat 0's searches of a main phase; seat 1 really holds {@code hand}. */
    private static Run run(String... hand) throws Exception {
        List<List<String>> deals = Collections.synchronizedList(new ArrayList<>());
        ForgeSearchGame.dealTrace(deals::add);
        Scenario s = new Scenario("hand-belief", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 20).deck("Monastery Swiftspear", 10)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Monastery Swiftspear")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Island", 12).deck("Mountain", 10).deck("Lightning Bolt", 8).deck("Preordain", 4)
            .deck("Monastery Swiftspear", 4).deck("Dragon's Rage Channeler", 4).deck("Slickshot Show-Off", 4)
            .deck("Lava Dart", 4).deck("Mishra's Bauble", 3).deck("Spell Pierce", 3).deck("Spell Snare", 2)
            .deck("Unholy Heat", 2)
            .library("Island", "Island", "Island", "Island")
            .hand(hand)
            .battlefield("Mountain", "Island");
        s.search = SearchConfig.of(24);
        s.play(1);
        for (String k : s.stats.search.keySet()) {
            assertFalse(k.startsWith("problem") || k.startsWith("simulation:") || k.startsWith("determinize:")
                || k.startsWith("hand belief: the dealt hand"), k + " " + s.stats.search);
        }
        return new Run(List.copyOf(deals), s.stats.search);
    }

    private static double share(Run r, String name) {
        return r.deals.subList(0, 24).stream().filter(d -> d.contains(name)).count() / 24.0; // the first search
    }

    @Test
    void theDealtHandsFollowTheHead() throws Exception {
        Fake sure = new Fake(8, 0.97);
        HandBelief.UNIFORM = 0;
        HandHead.use(sure, "fake", "0");
        Run high = run("Island", "Lightning Bolt", "Island");
        assertTrue(high.deals.size() >= 24, "deals " + high.deals.size());
        for (List<String> d : high.deals.subList(0, 24)) { // the first search: seat 1 has played nothing yet
            assertEquals(3, d.size());
        }
        Fake none = new Fake(8, 0.03);
        HandHead.use(none, "fake", "0");
        Run low = run("Island", "Lightning Bolt", "Island");
        HandHead.use(null, "", "");
        Run off = run("Island", "Lightning Bolt", "Island");
        assertTrue(share(high, sure.name) > 0.8, "high " + share(high, sure.name));
        assertTrue(share(low, sure.name) < 0.2, "low " + share(low, sure.name));
        assertTrue(share(off, sure.name) > 0.2 && share(off, sure.name) < 0.6, "off " + share(off, sure.name));
        // once per search
        assertEquals(sure.asked.size(), sure.asked.stream().map(DecisionRequest::getDecisionId).distinct().count());
    }

    @Test
    void nothingDependsOnTheCardsReallyHeld() throws Exception {
        HandBelief.UNIFORM = 0;
        Fake a = new Fake(8, 0.7);
        HandHead.use(a, "fake", "0");
        Run bolts = run("Lightning Bolt", "Lightning Bolt", "Lightning Bolt");
        Fake b = new Fake(8, 0.7);
        HandHead.use(b, "fake", "0");
        Run islands = run("Island", "Island", "Island");
        DecisionRequest first = a.asked.get(0);
        for (GameObject o : first.getObservation().getObjectsList()) {
            if (o.getOwnerSeat() == 1 && (o.getZone() == Zone.ZONE_HAND || o.getZone() == Zone.ZONE_LIBRARY)) {
                assertEquals("", o.getOracleId());
            }
        }
        // the same question and, from the same seed, the same hands dealt whatever the truth is
        assertEquals(first.getObservation(), b.asked.get(0).getObservation());
        assertEquals(bolts.deals.subList(0, 24), islands.deals.subList(0, 24));
    }
}
