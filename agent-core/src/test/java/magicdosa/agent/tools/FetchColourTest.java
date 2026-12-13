package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ⑭ fetch colour: the Izzet case the lazy-hand study found (a Mountain fetched with a blue spell and no blue source). */
class FetchColourTest {
    private static final Map<String, ManaWaste.Face> FACES = Map.of(
        "mountain", new ManaWaste.Face("Basic Land Mountain", null, false, "R "),
        "vents", new ManaWaste.Face("Land Island Mountain", null, false),
        "canal", new ManaWaste.Face("Land", null, false, "Combo U R "),
        "mesa", new ManaWaste.Face("Land", null, false),
        "consider", new ManaWaste.Face("Instant", "U", false),
        "bolt", new ManaWaste.Face("Instant", "R", false));
    private static final BehaviorMetrics.Types CARDS = new BehaviorMetrics.Types() {
        @Override
        public boolean isCreature(GameObject o) {
            return false;
        }

        @Override
        public ManaWaste.Face face(String oracleId, int face) {
            return FACES.get(oracleId);
        }
    };

    private static GameObject obj(long id, String oracle, Zone zone) {
        return GameObject.newBuilder().setId(id).setOracleId(oracle).setZone(zone).setOwnerSeat(0).setControllerSeat(0).build();
    }

    /** A fetch's search offering a Mountain (10) and Steam Vents (11), the seat holding {@code hand} with {@code lands}. */
    private static DecisionRequest fetch(List<String> hand, List<String> lands, String second) {
        Observation.Builder o = Observation.newBuilder()
            .addObjects(obj(10, "mountain", Zone.ZONE_LIBRARY))
            .addObjects(obj(11, second, Zone.ZONE_LIBRARY));
        long id = 20;
        for (String h : hand) {
            o.addObjects(obj(id++, h, Zone.ZONE_HAND));
        }
        for (String l : lands) {
            o.addObjects(obj(id++, l, Zone.ZONE_BATTLEFIELD));
        }
        return DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_CHOOSE_CARDS)
            .setContext(DecisionContext.newBuilder().setEnginePrompt("Select a card from your library"))
            .addCandidates(Candidate.newBuilder().setCardId(10)).addCandidates(Candidate.newBuilder().setCardId(11))
            .setObservation(o).build();
    }

    @Test
    void aMountainFetchedWithABlueSpellAndNoBlueSourceIsAMiss() {
        DecisionRequest q = fetch(List.of("consider", "bolt"), List.of("mountain"), "vents");
        FetchColour.Judged mountain = FetchColour.judge(q, List.of(0), 0, CARDS);
        assertTrue(mountain.miss(), mountain.toString());
        assertEquals("U", mountain.needed());
        FetchColour.Judged vents = FetchColour.judge(q, List.of(1), 0, CARDS);
        assertFalse(vents.miss(), vents.toString());
        assertEquals("UR", vents.chosenColours());
    }

    @Test
    void noMissWhenTheColourHasASourceOrIsNotNeeded() {
        // a Spirebluff Canal (tapped or not) already makes blue
        assertFalse(FetchColour.judge(fetch(List.of("consider"), List.of("canal"), "vents"), List.of(0), 0, CARDS).miss());
        // only red spells in hand
        assertFalse(FetchColour.judge(fetch(List.of("bolt"), List.of(), "vents"), List.of(0), 0, CARDS).miss());
    }

    @Test
    void noMissWhenNoOfferedLandMakesMoreOfTheNeededColours() {
        // blue and red needed, a Mountain and an Island offered: either makes one of the two
        Map<String, ManaWaste.Face> f = new java.util.HashMap<>(FACES);
        f.put("island", new ManaWaste.Face("Basic Land Island", null, false));
        BehaviorMetrics.Types cards = new BehaviorMetrics.Types() {
            @Override
            public boolean isCreature(GameObject o) {
                return false;
            }

            @Override
            public ManaWaste.Face face(String oracleId, int face) {
                return f.get(oracleId);
            }
        };
        FetchColour.Judged j = FetchColour.judge(fetch(List.of("consider", "bolt"), List.of(), "island"), List.of(0), 0, cards);
        assertEquals("UR", j.needed());
        assertFalse(j.miss(), j.toString());
        assertTrue(FetchColour.judge(fetch(List.of("consider", "bolt"), List.of(), "vents"), List.of(0), 0, CARDS).miss());
    }

    @Test
    void notCountedWhenTheOfferedLandsMakeTheSameColoursOrNothingIsChosen() {
        assertNull(FetchColour.judge(fetch(List.of("consider"), List.of(), "mountain"), List.of(0), 0, CARDS));
        assertNull(FetchColour.judge(fetch(List.of("consider"), List.of(), "vents"), List.of(), 0, CARDS));
    }

    @Test
    void coloursFromBasicTypesAndManaAbilities() {
        assertEquals("UR", FACES.get("vents").colours());
        assertEquals("UR", FACES.get("canal").colours());
        assertEquals("", FACES.get("mesa").colours());
        assertEquals("WUBRG", new ManaWaste.Face("Land", null, false, "Any ").colours());
    }
}
