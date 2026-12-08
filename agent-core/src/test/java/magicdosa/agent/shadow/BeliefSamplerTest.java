package magicdosa.agent.shadow;

import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The belief sample a shadow rebuild starts from. */
class BeliefSamplerTest {

    private static GameObject card(long id, Zone zone, String oracle) {
        return GameObject.newBuilder().setId(id).setOwnerSeat(0).setControllerSeat(0).setZone(zone).setOracleId(oracle).build();
    }

    /**
     * A companion the viewer sees in its own library (put into hand, then shuffled in by Day's Undoing, then looked at)
     * keeps its place in the library order. Before, a card from outside the 60 was left out of the order altogether,
     * so the rebuilt library was one card short at every turn start (rdgen1-24-g3, Azorius, turns 67-84 without search).
     */
    @Test
    void aVisibleCompanionInTheLibraryKeepsItsPlace() {
        Observation o = Observation.newBuilder()
            .setMatch(MatchContext.newBuilder().setGameNumber(1)
                .addPlayers(MatchPlayer.newBuilder().setSeat(0)
                    .addCurrentDeck(CardCount.newBuilder().setOracleId("a").setCount(3)))
                .addPlayers(MatchPlayer.newBuilder().setSeat(1)))
            .addObjects(card(1, Zone.ZONE_LIBRARY, ""))
            .addObjects(card(2, Zone.ZONE_LIBRARY, ""))
            .addObjects(card(3, Zone.ZONE_LIBRARY, "companion"))
            .addObjects(card(4, Zone.ZONE_HAND, "a"))
            .build();
        Privileged p = BeliefSampler.sample(o, Map.of(0, Set.of("companion")), Map.of(), new Random(1), 5);
        assertNotNull(p, BeliefSampler.lastFailure.get());
        assertEquals(Set.of(1L, 2L, 3L), Set.copyOf(p.getLibraries(0).getIdsList()), "every library card has a place");
        assertEquals(2, p.getIdentitiesCount(), "the two hidden cards are sampled from the 60: " + p.getIdentitiesList());
    }
}
