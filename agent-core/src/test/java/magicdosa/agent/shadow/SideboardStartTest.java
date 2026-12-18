package magicdosa.agent.shadow;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibrarySummary;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The game-start value of a sideboarded 60 (SideboardStart, docs/sideboard-learning.md). */
class SideboardStartTest {
    @BeforeEach
    void clean() {
        SideboardStart.clear();
    }

    private static final Map<String, Characteristics> CARDS = Map.of(
        "land", Characteristics.newBuilder().setName("land").addTypes("Land").build(),
        "spell", Characteristics.newBuilder().setName("spell").addTypes("Instant").build(),
        "side", Characteristics.newBuilder().setName("side").addTypes("Sorcery").build());

    /** MulliganTableTest's 24-land request, with a library summary to recompute. */
    private static DecisionRequest base() {
        DecisionRequest r = MulliganTableTest.request(3, 0, 11, "m", 0);
        Observation.Builder o = r.getObservation().toBuilder();
        o.getDerivedInputsBuilder().setMyLibrary(LibrarySummary.newBuilder().setCards(53).setLands(21).setNonlands(32));
        return r.toBuilder().setObservation(o).build();
    }

    private static Map<String, Integer> deck(int lands, int spells, int side) {
        Map<String, Integer> m = new TreeMap<>();
        m.put("land", lands);
        m.put("spell", spells);
        if (side > 0) {
            m.put("side", side);
        }
        return m;
    }

    /** Worth the share of lands in the seven, up to three. */
    private static final class Lands implements Evaluator {
        @Override
        public Evaluation evaluate(DecisionRequest r, List<Integer> candidates, List<Integer> chosen) {
            int lands = 0;
            for (GameObject g : r.getObservation().getObjectsList()) {
                if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() == r.getSeat() && "land".equals(g.getOracleId())) {
                    lands++;
                }
            }
            return new Evaluation(new float[candidates.size()], Math.min(lands, 3) / 3.0);
        }

        @Override
        public void close() {
        }
    }

    private static int own(Observation o) {
        int n = 0;
        for (GameObject g : o.getObjectsList()) {
            if (g.getOwnerSeat() == 0 && (g.getZone() == Zone.ZONE_HAND || g.getZone() == Zone.ZONE_LIBRARY)) {
                n++;
            }
        }
        return n;
    }

    @Test
    void theSeatHoldsAsManyCardsAsTheVariantWithItsDeckAndStartingSeat() {
        DecisionRequest b = base();
        for (int size : new int[] {59, 60, 61}) {
            Observation o = SideboardStart.prepare(b.getObservation(), b.getObservation().getMatch(), 0,
                deck(24, size - 24, 0), 1);
            assertEquals(size, own(o));
            assertEquals(1, o.getMatch().getStartingSeat());
            assertEquals(size, PregameValue.deck(o, 0).size());
            Set<Long> ids = new HashSet<>();
            o.getObjectsList().forEach(g -> assertTrue(ids.add(g.getId()), "unique IDs"));
        }
    }

    @Test
    void theLibrarySummaryCountsTheVariantsLands() {
        DecisionRequest b = base();
        Observation o = SideboardStart.prepare(b.getObservation(), b.getObservation().getMatch(), 0, deck(21, 39, 0), 0);
        Observation dealt = PregameValue.deal(o, 0, new java.util.SplittableRandom(3), 0, CARDS);
        int handLands = 0;
        for (GameObject g : dealt.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_HAND && "land".equals(g.getOracleId())) {
                handLands++;
            }
        }
        assertEquals(21 - handLands, dealt.getDerivedInputs().getMyLibrary().getLands());
        assertEquals(53, dealt.getDerivedInputs().getMyLibrary().getCards());
    }

    @Test
    void variantsArePairedOnTheSameHands() {
        DecisionRequest b = base();
        List<Map<String, Integer>> vs = List.of(deck(24, 36, 0), deck(24, 36, 0), deck(20, 36, 4));
        double[][] v = SideboardStart.values(new Lands(), b, b.getObservation().getMatch(), 0, vs, CARDS, 200, 5);
        assertEquals(400, v[0].length, "play then draw");
        assertArrayEquals(v[0], v[1], "the same 60 on the same hands");
        double[] d = SideboardStart.paired(v[2], v[0]);
        assertTrue(d[0] < 0 && d[0] / d[1] < -3, "four lands out cost lands in hand: " + d[0] + " se " + d[1]);
        assertArrayEquals(v[2], SideboardStart.values(new Lands(), b, b.getObservation().getMatch(), 0, vs, CARDS, 200, 5)[2],
            "deterministic");
    }

    @Test
    void marginalEffectsAddUpOverAPlan() {
        DecisionRequest b = base();
        SideboardStart.remember(b);
        DecisionRequest sb = b.toBuilder().setType(magicdosa.protocol.v1.DecisionType.DECISION_TYPE_SIDEBOARD)
            .setObservation(Observation.newBuilder().setMatch(b.getObservation().getMatch().toBuilder().setGameNumber(2)))
            .build();
        assertEquals(b, SideboardStart.base(sb));
        SideboardStart.Effects e = SideboardStart.effects(new Lands(), SideboardStart.base(sb), sb.getObservation().getMatch(),
            0, deck(24, 36, 0), List.of("side"), 300, 9);
        assertTrue(e.out().get("land")[0] < 0, "a land out costs");
        double plan = e.of(deck(24, 36, 0), deck(22, 36, 2));
        assertEquals(2 * e.in().get("side")[0] + 2 * e.out().get("land")[0], plan, 1e-12);
        assertEquals(0, e.of(deck(24, 36, 0), deck(24, 36, 0)), 1e-12);
    }

    @Test
    void noGameStartSeenGivesNoTerm() {
        DecisionRequest sb = base().toBuilder().setType(magicdosa.protocol.v1.DecisionType.DECISION_TYPE_SIDEBOARD).build();
        assertNull(SideboardStart.term(sb, deck(24, 36, 0), Map.of("side", 1)));
    }
}
