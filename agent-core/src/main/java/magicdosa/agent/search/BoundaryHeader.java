package magicdosa.agent.search;

import forge.game.Game;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.PassCandidate;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.Step;

/**
 * The value-only request the search values a state with (2026-12-04 F1 and F4): a priority request for {@code seat}
 * from that seat's own observation (its information set) with a single pass candidate whose policy output is not read,
 * priority shown with {@code prioritySeat}, the step {@code step} (null: the current one), and the combat summary
 * agent-core derives. The search's horizon leaf ({@code ForgeSearchGame.boundaryValue}: the upkeep of the new turn,
 * priority with its active seat) and the shard's turn-boundary rows (shard schema 11, {@code ShadowGame}) are built
 * here, so the value net is trained on the very requests the search asks it about.
 */
public final class BoundaryHeader {
    private BoundaryHeader() {
    }

    public static DecisionRequest request(ForgeGameSession s, Game game, String gameId, int seat, int prioritySeat,
                                          Step step) {
        DecisionRequest header = DecisionRequest.newBuilder().setGameId(gameId).setSeat(seat)
            .setType(DecisionType.DECISION_TYPE_PRIORITY)
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1))
            .addCandidates(Candidate.newBuilder().setPass(PassCandidate.getDefaultInstance()))
            .build();
        DecisionRequest r = s.reask(header);
        magicdosa.protocol.v1.Observation.Builder o = r.getObservation().toBuilder();
        if (step != null) {
            o.getGameBuilder().setStep(step);
        }
        o.getGameBuilder().setPrioritySeat(prioritySeat);
        return CombatFeatures.attach(r.toBuilder().setObservation(o).build(), game, s);
    }

    /** The turn-boundary header of {@code game}'s current turn for {@code seat}: the upkeep, priority with the active seat. */
    public static DecisionRequest turnStart(ForgeGameSession s, Game game, String gameId, int seat) {
        int active = game.getRegisteredPlayers().indexOf(game.getPhaseHandler().getPlayerTurn());
        return request(s, game, gameId, seat, active, Step.STEP_UPKEEP);
    }
}
