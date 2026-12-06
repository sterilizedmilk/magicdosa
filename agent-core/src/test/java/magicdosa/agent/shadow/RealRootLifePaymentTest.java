package magicdosa.agent.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import org.junit.jupiter.api.Test;

/**
 * Audit G5 on real gen1 roots (audit-skew's recheck, 2026-12-03): the deciding seat at 2 life casts Mutagenic Growth
 * (sgen1-96-g1 D139, {G/P} paid with life) or at 1 life casts Unholy Heat paying with Fiery Islet's "{T}, Pay 1 life"
 * (sgen1-131-g2 D108). The record is replayed into the seat's shadow (follow) and only that root is searched, with a
 * flat leaf network (every request 0.5), 12 per candidate. In the copies the life is paid and the game ends, but with
 * the raw node key the walks left the tree at the spell's target request and the cast was valued there like passing
 * (0.5); with canonical node keys the walks go on through the payment and the cast is valued as the loss it is.
 */
class RealRootLifePaymentTest {

    /**
     * These checks value the tree with a flat network whose policy head means nothing: under the turn playout (the
     * default since protocol 39) that policy would play the pass arm on (and cast the spell at 2 life), so they run
     * with in-turn exits valued where they are, as in protocol 38.
     */
    private String turnPlayout;

    @org.junit.jupiter.api.BeforeEach
    void turnPlayoutOff() {
        turnPlayout = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT;
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = "off";
    }

    @org.junit.jupiter.api.AfterEach
    void turnPlayoutBack() {
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = turnPlayout;
    }

    /** A leaf network that knows nothing: every request is worth 0.5 to the seat asked. */
    private static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            return new Evaluation(p, 0.5);
        }

        @Override
        public void close() {
        }
    }

    /** The search response of decision {@code root} of the log, the rest of the log followed as recorded. */
    private static DecisionResponse searchRoot(String log, long root, boolean canonical) throws Exception {
        return searchRoot(log, root, canonical, new FlatNetwork(), "flat");
    }

    /**
     * The search response (12 per candidate, Gumbel, noise off) of decision {@code root} of the test resource {@code log},
     * with leaf network {@code net}: the deciding seat's shadow follows the record up to the root, then searches it.
     */
    static DecisionResponse searchRoot(String log, long root, boolean canonical, magicdosa.agent.model.Evaluator net,
                                       String netName) throws Exception {
        Path file = Path.of(RealRootLifePaymentTest.class.getResource(log).toURI());
        List<LogRecord> records = GameRecord.read(file);
        LogHeader h = records.get(0).getHeader();
        int seat = -1;
        for (LogRecord r : records) {
            if (r.getRecordCase() == LogRecord.RecordCase.DECISION && r.getDecision().getRequest().getDecisionId() == root) {
                seat = r.getDecision().getRequest().getSeat();
            }
        }
        Hello hello = Hello.newBuilder().setGameId(h.getGameId()).setMatchId(h.getMatchId()).setGameNumber(h.getGameNumber())
            .setMode(h.getMode()).addAgentSeats(seat).setProtocolVersion(Fingerprint.recordProtocol(h)).build();
        boolean was = ForgeSearchGame.NODE_KEY_CANONICAL;
        ForgeSearchGame.NODE_KEY_CANONICAL = canonical;
        ShadowGame.SEARCH_ONLY = java.util.Set.of(root);
        magicdosa.agent.model.LeafNetwork.use(net, netName);
        try {
            LiveShadow shadow = new LiveShadow(hello, seat, Scenario.keys(), new RandomPolicy(), SearchConfig.of(12));
            // the order agent-core received the game in (as SearchReplay)
            List<Object[]> stream = new ArrayList<>();
            for (LogRecord r : records) {
                switch (r.getRecordCase()) {
                    case EVENT -> {
                        if (r.getEvent().getViewerSeat() == seat) {
                            stream.add(new Object[] {r.getEvent().getSeq(), 0, 0L, r});
                        }
                    }
                    case SNAPSHOT -> {
                        if (r.getSnapshot().getSeat() == seat) {
                            stream.add(new Object[] {r.getSnapshot().getSeq(), 1, 0L, r});
                        }
                    }
                    case DECISION -> {
                        if (r.getDecision().hasResponse() && r.getDecision().getRequest().getSeat() == seat) {
                            stream.add(new Object[] {r.getDecision().getRequest().getAppliedSeq(), 2,
                                r.getDecision().getRequest().getDecisionId(), r});
                        }
                    }
                    default -> { }
                }
            }
            stream.sort(Comparator.<Object[]>comparingLong(o -> (Long) o[0]).thenComparingInt(o -> (Integer) o[1])
                .thenComparingLong(o -> (Long) o[2]));
            DecisionResponse found = null;
            for (Object[] o : stream) {
                LogRecord r = (LogRecord) o[3];
                switch (r.getRecordCase()) {
                    case EVENT -> shadow.event(r.getEvent());
                    case SNAPSHOT -> shadow.snapshot(r.getSnapshot());
                    case DECISION -> {
                        // follow the record up to the root; at the root the search's own response (with FOLLOW
                        // set, decide returns the recorded response, the gen1 search's statistics included)
                        boolean isRoot = r.getDecision().getRequest().getDecisionId() == root;
                        ShadowGame.FOLLOW = isRoot ? null : r.getDecision().getResponse();
                        DecisionResponse mine = shadow.decide(r.getDecision().getRequest());
                        if (r.getDecision().getRequest().getDecisionId() == root) {
                            found = mine;
                        }
                    }
                    default -> { }
                }
                if (found != null) {
                    break;
                }
            }
            shadow.stopAndResult();
            assertEquals(0, shadow.stats().shadowErrors, "shadow errors; first: " + shadow.shadowErrorLine());
            return found;
        } finally {
            ShadowGame.FOLLOW = null;
            ShadowGame.SEARCH_ONLY = null;
            magicdosa.agent.model.LeafNetwork.use(null, "");
            ForgeSearchGame.NODE_KEY_CANONICAL = was;
        }
    }

    /** Q of the root's pass and of its first cast (root step candidates are the request's indices). */
    private static double[] passAndCast(DecisionResponse r) {
        assertNotNull(r, "the root was not searched");
        var st = r.getSteps(0);
        double pass = Double.NaN;
        double cast = Double.NaN;
        for (int j = 0; j < st.getCandidatesCount(); j++) {
            int i = st.getCandidates(j).getIndex();
            if (i == 0) {
                pass = st.getCandidateStats(j).getMeanValue();
            } else if (i == 1) {
                cast = st.getCandidateStats(j).getMeanValue();
            }
        }
        return new double[] {pass, cast};
    }

    private static void check(String log, long root) throws Exception {
        double[] canonical = passAndCast(searchRoot(log, root, true));
        double[] raw = passAndCast(searchRoot(log, root, false));
        String why = log + " D" + root + ": canonical pass/cast " + canonical[0] + "/" + canonical[1] + ", raw " + raw[0]
            + "/" + raw[1];
        System.out.println(why);
        // raw: the cast valued where the walk left the tree, before the payment, like passing (the flat 0.5)
        assertEquals(0.5, raw[1], 0.05, why);
        // canonical: the walks go on through the life payment to the game's end
        // (a walk's first visit below a new node still ends at the flat 0.5: 96-g1 0.083, 131-g2 0.25 of 15 visits)
        assertTrue(canonical[1] <= 0.3, why);
        assertTrue(canonical[0] >= canonical[1] + 0.15, why);
    }

    @Test
    void mutagenicGrowthAtTwoLifeOnARealRoot() throws Exception {
        check("sgen1-96-g1.pb.gz", 139);
    }

    @Test
    void fieryIsletsLifeAtOneLifeOnARealRoot() throws Exception {
        check("sgen1-131-g2.pb.gz", 108);
    }
}
