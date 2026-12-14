package magicdosa.agent.encoder;

import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.ActivateAbility;
import magicdosa.protocol.v1.ActivateManaAbility;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.CardFaceKey;
import magicdosa.protocol.v1.CastSpell;
import magicdosa.protocol.v1.DeclareAttackers;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.PlayLand;
import magicdosa.protocol.v1.PrintedAbility;
import magicdosa.protocol.v1.SpellKey;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Shard schema 19: the opponent next-action label from a seat's own event stream (user 12-14). */
class ShardOppLabelsTest {
    private static final String BOLT = "4457ed35-7c10-48c8-9776-456485fdf070";
    private static final String MOUNTAIN = "a3fb7228-e76b-4e96-a40e-20b5fed75685";

    private static Event.Builder at(long seq, int turn) {
        return Event.newBuilder().setGameId("g").setViewerSeat(0).setSeq(seq).setTurn(turn);
    }

    @Test
    void onlyTheOpponentsActionsCount() throws Exception {
        ShardWriter w = new ShardWriter(new Encoder(Vocab.load()), Path.of("unused"), ShardWriter.NO_MODEL, "test");
        Vocab v = w.vocabulary();
        CastSpell bolt = CastSpell.newBuilder().setSeat(1)
            .setSpell(SpellKey.newBuilder().setCard(CardFaceKey.newBuilder().setOracleId(BOLT))).build();
        ShardWriter.OppAction cast = w.oppAction(at(5, 2).setCastSpell(bolt).build());
        assertEquals(ShardWriter.OPP_CAST, cast.kind());
        assertEquals(v.card(BOLT), cast.card());
        assertNull(w.oppAction(at(6, 2).setCastSpell(bolt.toBuilder().setSeat(0)).build()), "the viewer's own cast");
        assertNull(w.oppAction(at(7, 2).setPassPriority(PassPriority.newBuilder().setSeat(1)).build()));
        assertNull(w.oppAction(at(8, 2).setActivateManaAbility(ActivateManaAbility.newBuilder().setSeat(1)).build()));
        assertNull(w.oppAction(at(9, 2).setDeclareAttackers(DeclareAttackers.newBuilder().setSeat(1)).build()),
            "no attackers is no action");
        assertEquals(ShardWriter.OPP_ATTACK, w.oppAction(at(10, 2).setDeclareAttackers(DeclareAttackers.newBuilder()
            .setSeat(1).addAttacks(Attack.getDefaultInstance())).build()).kind());
        assertEquals(v.card(MOUNTAIN), w.oppAction(at(11, 3).setPlayLand(PlayLand.newBuilder().setSeat(1)
            .setLand(CardFaceKey.newBuilder().setOracleId(MOUNTAIN))).build()).card());
        AbilityKey key = AbilityKey.newBuilder().setPrinted(PrintedAbility.newBuilder().setOracleId(BOLT).setIndex(1)).build();
        ShardWriter.OppAction act = w.oppAction(at(12, 3).setActivateAbility(ActivateAbility.newBuilder().setSeat(1)
            .setAbility(key)).build());
        assertEquals(ShardWriter.OPP_ACTIVATE, act.kind());
        assertEquals(v.ability(key), act.key());
    }

    @Test
    void theFirstActionAfterTheRequestWithinTheNextTurn() {
        List<ShardWriter.OppAction> a = new ArrayList<>(List.of(new ShardWriter.OppAction(5, 2, ShardWriter.OPP_CAST, 7, 0),
            new ShardWriter.OppAction(20, 3, ShardWriter.OPP_LAND, 9, 0)));
        Map<String, Object> r = new HashMap<>();
        ShardWriter.oppNextLabels(r, a, 4, 2);
        assertEquals(List.of(ShardWriter.OPP_CAST, 7, 0), labels(r));
        ShardWriter.oppNextLabels(r, a, 5, 2); // the cast already applied: the land of turn 3
        assertEquals(List.of(ShardWriter.OPP_LAND, 9, 0), labels(r));
        ShardWriter.oppNextLabels(r, a, 5, 1); // turn 3 is past the end of turn 2
        assertEquals(List.of(ShardWriter.OPP_NONE, 0, 0), labels(r));
        ShardWriter.oppNextLabels(r, a, 20, 3); // nothing after
        assertEquals(List.of(ShardWriter.OPP_NONE, 0, 0), labels(r));
        ShardWriter.oppNextLabels(r, null, 0, 0); // no stream
        assertEquals(List.of(ShardWriter.OPP_UNKNOWN, 0, 0), labels(r));
    }

    private static List<Object> labels(Map<String, Object> r) {
        return List.of(r.get("lbl_opp_next_kind"), r.get("lbl_opp_next_card"), r.get("lbl_opp_next_key"));
    }
}
