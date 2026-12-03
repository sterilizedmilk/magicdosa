package magicdosa.runner.forge.harness;

import magicdosa.adapter.forge.DelegatingClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.protocol.Versions;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Win-rate baseline for the shadow Forge AI policy (phase 2): the agent seat is played by the real game's own Forge AI
 * through the same decision layer (every request delegated in process, Forge AI's answer mapped to a candidate), so the
 * two runs differ only in where Forge AI looks: the real game here, the live shadow there. Agent spec {@code forge-ai}.
 * <p>
 * Imitation data (2026-12-03, user decision "a"): agent-core attaches its derived observation inputs (combat summary,
 * available mana of both players, candidate outlooks, encoder 10's derived inputs) on its own decision path only, so
 * logs of this client had none and imitation shards encoded them as 0 while live play fills them. Each delegated
 * request now gets them from the real game at the request, through the same {@code CombatFeatures.attach} agent-core
 * runs on its synchronised game, and the logged answer records them ({@code CombatFeatures.record}), which the shard
 * converter restores ({@code asEncoded}). The reads use only what the request's seat may know (a synchronised game
 * holds the same: the library's multiset, the opponent's hand cards the observation names, public state) and leave the
 * game as it was. {@code -Dmagicdosa.forgeAiClient.derivedInputs=false} turns it off (the reproducibility check).
 */
final class ForgeAiClient implements DelegatingClient {
    /**
     * The decision types live agent-core attaches on (audit 2026-12-03, finding 4): not PLAY_OR_DRAW and SIDEBOARD,
     * asked before its shadow exists (LiveShadow pregame / withoutShadowLocked). Live rows whose shadow recovery
     * failed (search skipped, stage 3, about 0.3 %) have none either; an imitation game has no shadow to fail, so
     * those stay attached here.
     */
    static final java.util.function.Predicate<magicdosa.protocol.v1.DecisionType> LIVE_ATTACHES = t ->
        t != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PLAY_OR_DRAW
            && t != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_SIDEBOARD;

    private final boolean derivedInputs =
        !"false".equals(System.getProperty("magicdosa.forgeAiClient.derivedInputs"));

    @Override
    public HelloReply hello(Hello hello) {
        return HelloReply.newBuilder().setAccepted(true).setProtocolVersion(Versions.PROTOCOL)
            .setEncoderVersion(magicdosa.agent.AgentCore.ENCODER_VERSION).setModelVersion("real-forge-ai").build();
    }

    @Override
    public void send(AdapterMessage message) {
        // the real game is at hand
    }

    @Override
    public DecisionResponse decide(DecisionRequest request) {
        return DecisionResponse.getDefaultInstance();
    }

    @Override
    public boolean delegateLast() {
        return true;
    }

    @Override
    public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
        // recorded by the session as an intended delegation
    }

    @Override
    public void unmapped(DecisionRequest request, String engineDecision) {
        // recorded by the session as an unintended fallback
    }

    @Override
    public UnaryOperator<DecisionResponse> beforeDelegation(ForgeGameSession session, forge.game.Game game,
            DecisionRequest request) {
        if (!derivedInputs || !LIVE_ATTACHES.test(request.getType())) {
            return null;
        }
        // the reads may make Forge ask a controller (a payment check asks for convoke cards): not the game's decisions,
        // kept out of the log (check (i) 12-03: otherwise extra "unclassified" records, the game itself unchanged)
        DecisionRequest attached = session.reading(() -> magicdosa.agent.search.CombatFeatures.attach(request, game, session));
        return attached == request ? null : resp -> magicdosa.agent.search.CombatFeatures.record(attached, resp);
    }
}
