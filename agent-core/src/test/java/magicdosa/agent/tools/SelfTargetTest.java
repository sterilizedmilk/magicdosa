package magicdosa.agent.tools;

import magicdosa.agent.tools.SelfTarget.Side;
import magicdosa.agent.tools.SelfTarget.Tally;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateStats;
import magicdosa.protocol.v1.CardFaceKey;
import magicdosa.protocol.v1.Characteristics;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Method;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.SearchRun;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.SpellKey;
import magicdosa.protocol.v1.StepCandidate;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SelfTargetTest {
    private static final Map<String, String> NAMES = Map.of("bolt", "Lightning Bolt", "growth", "Mutagenic Growth",
        "heat", "Unholy Heat");
    private static final BehaviorMetrics.Types TYPES = new BehaviorMetrics.Types() {
        @Override
        public boolean isCreature(GameObject o) {
            return o.getCharacteristics().getTypesList().contains("Creature");
        }

        @Override
        public String name(String oracleId) {
            return NAMES.get(oracleId);
        }
    };

    private long id = 1;

    private static GameObject creature(long id, int controller) {
        return GameObject.newBuilder().setId(id).setZone(Zone.ZONE_BATTLEFIELD).setControllerSeat(controller)
            .setOwnerSeat(controller).setCharacteristics(Characteristics.newBuilder().addTypes("Creature")).build();
    }

    private static Candidate player(int seat) {
        return Candidate.newBuilder().setTarget(ObjectRef.newBuilder().setPlayerSeat(seat)).build();
    }

    private static Candidate entity(long id) {
        return Candidate.newBuilder().setTarget(ObjectRef.newBuilder().setEntityId(id)).build();
    }

    /** A TARGET decision of seat 0 for {@code card}, the candidates' Q in order, {@code applied} chosen. */
    private LogRecord target(String card, List<Candidate> cands, int applied, float... q) {
        Observation obs = Observation.newBuilder().setGame(GameGlobal.newBuilder().setTurn(3))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(20))
            .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(17))
            .addObjects(creature(10, 0)).addObjects(creature(11, 1)).build();
        DecisionStep.Builder step = DecisionStep.newBuilder().setChosen(applied)
            .setMethod(Method.newBuilder().setRan(SearchRun.newBuilder().setBudget(cands.size())));
        for (int i = 0; i < cands.size(); i++) {
            step.addCandidates(StepCandidate.newBuilder().setIndex(i));
            if (i < q.length) {
                step.addCandidateStats(CandidateStats.newBuilder().setVisits(1).setMeanValue(q[i]));
            }
        }
        return LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder()
            .setRequest(DecisionRequest.newBuilder().setDecisionId(id++).setSeat(0)
                .setType(DecisionType.DECISION_TYPE_TARGET).setObservation(obs).addAllCandidates(cands)
                .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1))
                .setContext(DecisionContext.newBuilder().setSpell(SpellKey.newBuilder()
                    .setCard(CardFaceKey.newBuilder().setOracleId(card).setFace(1)))))
            .setResponse(DecisionResponse.newBuilder().addSteps(step))
            .addApplied(applied)).build();
    }

    @Test
    void countsOwnSideHarmOnOpportunities() {
        List<LogRecord> r = new ArrayList<>();
        r.add(LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setProtocolVersion(19).addAgentSeats(0)).build());
        List<Candidate> bolt = List.of(player(0), player(1), entity(10), entity(11));
        r.add(target("bolt", bolt, 0, 0.6f, 0.5f, 0.4f, 0.45f));    // own face: self-harm, opp face Q below own
        r.add(target("bolt", bolt, 1, 0.4f, 0.7f, 0.3f, 0.5f));     // opp face
        r.add(target("bolt", bolt, 2, 0.4f, 0.5f, 0.3f, 0.6f));     // own creature: self-harm
        r.add(target("heat", List.of(entity(10)), 0));               // only an own creature: forced
        r.add(target("growth", List.of(entity(10), entity(11)), 1)); // pump on the opponent's creature: mirror
        r.add(target("growth", List.of(entity(10), entity(11)), 0)); // pump own creature: fine
        r.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setTurns(5).setWinnerSeat(1)
            .setReason(GameEndReason.GAME_END_REASON_LIFE)).build());

        List<SelfTarget.SeatResult> seats = SelfTarget.game("g", r, TYPES);
        assertEquals(1, seats.size());
        Tally t = seats.get(0).tally();
        assertEquals(4, t.harmful);
        assertEquals(3, t.opportunities);
        assertEquals(2, t.selfHarm);
        assertEquals(0, t.selfLethal);                               // 3 damage at 20 life
        assertEquals(1, t.forced);
        assertEquals(1, t.forcedOwn);
        assertEquals(2, t.beneficial);
        assertEquals(1, t.beneficialOpp);
        assertEquals(Map.of("face", 1, "creature", 1), t.byOwnKind);
        assertEquals(List.of(2), t.perGame);
        assertEquals(3, t.damage.size());
        SelfTarget.Decision first = t.cases.get(0);
        assertEquals(Side.OWN, first.targets().get(0).side());
        assertEquals(Side.OPP, first.targets().get(3).side());
        assertEquals("creature", first.targets().get(3).kind());
        assertEquals(0.5, first.bestQ(Side.OPP, "face"), 1e-6);
        assertEquals(0.6, first.chosenQ(), 1e-6);
        assertEquals(20, first.ownLife());
        assertEquals(17, first.oppLife());
    }
}
