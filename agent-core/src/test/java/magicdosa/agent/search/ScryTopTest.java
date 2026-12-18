package magicdosa.agent.search;

import magicdosa.agent.model.Evaluator;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DerivedInputs;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.LibrarySummary;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScryTopTest {
    static final GameObject LAND = GameObject.newBuilder().setOracleId("land").setFace(1)
        .setCharacteristics(Characteristics.newBuilder().setName("Land A").addTypes("Land")).build();
    static final GameObject SPELL = GameObject.newBuilder().setOracleId("spell").setFace(1)
        .setCharacteristics(Characteristics.newBuilder().setName("Spell B").addTypes("Instant")).build();

    /** Seat 0: 20 lands and 40 spells in its deck; one land in hand, one spell on the battlefield, a spell known on the bottom. */
    static DecisionRequest request() {
        return DecisionRequest.newBuilder().setSeat(0).setObservation(Observation.newBuilder()
            .setMatch(MatchContext.newBuilder().addPlayers(MatchPlayer.newBuilder().setSeat(0)
                .addCurrentDeck(CardCount.newBuilder().setOracleId("land").setCount(20))
                .addCurrentDeck(CardCount.newBuilder().setOracleId("spell").setCount(40))))
            .addObjects(LAND.toBuilder().setId(1).setZone(Zone.ZONE_HAND))
            .addObjects(SPELL.toBuilder().setId(2).setZone(Zone.ZONE_BATTLEFIELD))
            .addObjects(SPELL.toBuilder().setId(3).setZone(Zone.ZONE_LIBRARY)
                .setLibraryPosition(LibraryPosition.newBuilder().setFromBottom(0)))
            .addObjects(GameObject.newBuilder().setId(4).setZone(Zone.ZONE_LIBRARY))
            .setDerivedInputs(DerivedInputs.newBuilder().setMyLibrary(LibrarySummary.newBuilder().setCards(57).setLands(19)
                .setNonlands(38).setLandNext(19 / 56f)))).build();
    }

    /** A value network that likes a known land on top (by the derived input) by {@code edge}. */
    static Evaluator likesLandOnTop(double edge) {
        return new Evaluator() {
            @Override
            public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
                var lib = request.getObservation().getDerivedInputs().getMyLibrary();
                return new Evaluation(new float[] {1f}, 0.5 + (lib.getNextKnown() ? edge * (lib.getLandNext() - 0.5) : 0));
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    void unknownLibraryIsTheDeckMinusSeenAndPlacedCards() {
        assertEquals(Map.of("land", 19, "spell", 38), ScryTop.unknownLibrary(request(), 0));
        assertNull(ScryTop.unknownLibrary(request(), 1));
    }

    @Test
    void keepingLandsRaisesTheNextDrawsLandChance() {
        Map<String, GameObject> t = Map.of("land", LAND, "spell", SPELL);
        ScryTop.Result likes = ScryTop.compute(request(), 0, 1, false, t::get, likesLandOnTop(0.1), 0.02, 0.1);
        assertEquals(19 / 57.0, likes.landBefore(), 1e-9);
        assertTrue(likes.landAfter() > likes.landBefore() + 0.15, likes.toString());
        assertEquals(1.0, likes.cards().stream().mapToDouble(ScryTop.CardOdds::q).sum(), 1e-9);
        assertEquals(4, likes.evaluations());
        ScryTop.Result dislikes = ScryTop.compute(request(), 0, 1, false, t::get, likesLandOnTop(-0.1), 0.02, 0.1);
        assertTrue(dislikes.landAfter() < dislikes.landBefore() - 0.1, dislikes.toString());
        // indifferent: keep chance one half, the next draw's odds unchanged
        ScryTop.Result flat = ScryTop.compute(request(), 0, 1, true, t::get, likesLandOnTop(0), 0.02, 0.1);
        assertEquals(flat.landBefore(), flat.landAfter(), 1e-9);
        // two cards looked at: further from the base odds than one
        ScryTop.Result two = ScryTop.compute(request(), 0, 2, false, t::get, likesLandOnTop(0.1), 0.02, 0.1);
        assertTrue(two.landAfter() > likes.landAfter(), two + " vs " + likes);
    }

    @Test
    void aKnownTopDecides() {
        DecisionRequest r = request().toBuilder().setObservation(request().getObservation().toBuilder()
            .addObjects(LAND.toBuilder().setId(5).setZone(Zone.ZONE_LIBRARY).setLibraryPosition(LibraryPosition.newBuilder().setFromTop(0))))
            .build();
        ScryTop.Result res = ScryTop.compute(r, 0, 1, false, Map.of("land", LAND, "spell", SPELL)::get, likesLandOnTop(0.1), 0.02, 0.1);
        assertTrue(res.topKnown());
        assertEquals(1.0, res.landAfter());
        assertEquals(List.of(), res.cards());
    }
}
