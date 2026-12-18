package magicdosa.agent.tools;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DrawTraceTest {
    private static DecisionRequest r(int drawn, long... hand) {
        Observation.Builder o = Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(3))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setCardsDrawnThisTurn(drawn).setHandSize(hand.length));
        for (long h : hand) {
            o.addObjects(GameObject.newBuilder().setId(h).setZone(Zone.ZONE_HAND).setOwnerSeat(0).setOracleId("c" + (h % 3)));
        }
        return DecisionRequest.newBuilder().setSeat(0).setObservation(o).build();
    }

    @Test
    void countsNodesAfterAnInTreeDraw() {
        DrawTrace t = new DrawTrace(0);
        t.accept(r(1, 1, 2), null, "root", null, null);
        t.accept(r(1, 1, 2), null, "tree", null, null);
        t.accept(r(2, 1, 2, 7), null, "tree", null, null);
        t.accept(r(2, 1, 2, 7), null, "tree", null, null);
        String[] f = t.end(4).split("\t");
        assertEquals("1", f[0]); // tree draws
        assertEquals("3", f[1]); // nodes
        assertEquals("2", f[2]); // after a draw
        assertEquals("1", f[3]); // first after
        t.accept(r(1, 1, 2), null, "root", null, null);
        t.accept(r(2, 1, 2, 8), null, "tree", null, null);
        f = t.end(2).split("\t");
        assertEquals("1", f[6]); // masked key met again (card 8 instead of 7)
    }
}
