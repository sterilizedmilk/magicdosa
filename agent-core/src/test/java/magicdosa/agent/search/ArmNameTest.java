package magicdosa.agent.search;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.Counter;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Root arm names (2026-12-06 user decision, search-redundant-1206 item C): identical hand cards are one arm whatever
 * turn they were drawn; non-creature lands on the battlefield are one arm unless they differ in entering this turn,
 * attachments, tapped state or counters; animated lands and other permanents compare as before.
 */
class ArmNameTest {
    private static final int TURN = 7;

    private static GameObject.Builder card(long id, Zone zone, String oracle, String... types) {
        return GameObject.newBuilder().setId(id).setZone(zone).setOwnerSeat(1).setControllerSeat(1).setOracleId(oracle)
            .setFace(1).setCharacteristics(Characteristics.newBuilder().setName(oracle).addAllTypes(List.of(types)));
    }

    private static GameObject.Builder land(long id, int entered) {
        return card(id, Zone.ZONE_BATTLEFIELD, "mountain", "Basic", "Land", "Mountain").setEnteredTurn(entered)
            .setEnteredStep(Step.STEP_MAIN1).setControlledSinceTurn(entered);
    }

    private static DecisionRequest request(GameObject.Builder... objects) {
        Observation.Builder o = Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(TURN));
        DecisionRequest.Builder r = DecisionRequest.newBuilder().setSeat(1);
        for (GameObject.Builder g : objects) {
            o.addObjects(g);
            r.addCandidates(Candidate.newBuilder().setCardId(g.getId()));
        }
        return r.setObservation(o).build();
    }

    private static boolean sameArm(DecisionRequest r, int a, int b) {
        return CanonicalKey.armName(r, r.getCandidates(a)).equals(CanonicalKey.armName(r, r.getCandidates(b)));
    }

    @Test
    void handCardsDrawnOnDifferentTurnsAreOneArm() {
        DecisionRequest r = request(
            card(10, Zone.ZONE_HAND, "bolt", "Instant").setEnteredTurn(3).setEnteredStep(Step.STEP_DRAW),
            card(11, Zone.ZONE_HAND, "bolt", "Instant").setEnteredTurn(6).setEnteredStep(Step.STEP_MAIN1)
                .setControlledSinceTurn(6),
            card(12, Zone.ZONE_HAND, "bolt", "Instant").setEnteredTurn(7).setEnteredStep(Step.STEP_DRAW),
            card(13, Zone.ZONE_HAND, "shock", "Instant").setEnteredTurn(3).setEnteredStep(Step.STEP_DRAW));
        assertNotEquals(CanonicalKey.contentName(r, r.getCandidates(0)), CanonicalKey.contentName(r, r.getCandidates(1)),
            "the exact content key still tells them apart");
        assertEquals(true, sameArm(r, 0, 1));
        assertEquals(true, sameArm(r, 0, 2), "drawn this turn too");
        assertEquals(false, sameArm(r, 0, 3), "another card");
    }

    @Test
    void landsMergeUnlessOneEnteredThisTurn() {
        DecisionRequest r = request(land(20, 2), land(21, 5), land(22, TURN));
        assertEquals(true, sameArm(r, 0, 1), "both from earlier turns");
        assertEquals(false, sameArm(r, 0, 2), "one entered this turn");
    }

    @Test
    void anAuraOrEquipmentKeepsALandApart() {
        GameObject.Builder aura = card(30, Zone.ZONE_BATTLEFIELD, "utopia-sprawl", "Enchantment", "Aura").setAttachedToId(21);
        DecisionRequest r = request(land(20, 2), land(21, 3), aura);
        assertEquals(false, sameArm(r, 0, 1));
        // the same attachment on both lands: one arm again
        GameObject.Builder aura2 = card(31, Zone.ZONE_BATTLEFIELD, "utopia-sprawl", "Enchantment", "Aura").setAttachedToId(20);
        DecisionRequest both = request(land(20, 2), land(21, 3), aura, aura2);
        assertEquals(true, sameArm(both, 0, 1));
    }

    @Test
    void tappedStateAndCountersKeepLandsApart() {
        DecisionRequest tapped = request(land(20, 2), land(21, 3).setTapped(true));
        assertEquals(false, sameArm(tapped, 0, 1), "tapped vs untapped");
        DecisionRequest counters = request(land(20, 2),
            land(21, 3).addCounters(Counter.newBuilder().setKind("lore").setCount(1)));
        assertEquals(false, sameArm(counters, 0, 1), "counters");
    }

    @Test
    void animatedLandsAndOtherPermanentsStayAsBefore() {
        DecisionRequest animated = request(
            card(40, Zone.ZONE_BATTLEFIELD, "dryad-arbor", "Land", "Creature", "Forest", "Dryad").setEnteredTurn(2),
            card(41, Zone.ZONE_BATTLEFIELD, "dryad-arbor", "Land", "Creature", "Forest", "Dryad").setEnteredTurn(3));
        assertEquals(false, sameArm(animated, 0, 1), "a creature land: entry turns still differ");
        DecisionRequest creatures = request(
            card(50, Zone.ZONE_BATTLEFIELD, "swiftspear", "Creature").setEnteredTurn(2),
            card(51, Zone.ZONE_BATTLEFIELD, "swiftspear", "Creature").setEnteredTurn(3));
        assertEquals(false, sameArm(creatures, 0, 1), "non-land permanents compare by content as before");
        DecisionRequest graveyard = request(
            card(60, Zone.ZONE_GRAVEYARD, "bolt", "Instant").setEnteredTurn(2).setPosition(0),
            card(61, Zone.ZONE_GRAVEYARD, "bolt", "Instant").setEnteredTurn(3).setPosition(1));
        assertEquals(false, sameArm(graveyard, 0, 1), "graveyard cards stay as before");
    }
}
