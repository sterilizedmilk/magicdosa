package magicdosa.adapter.forge;

import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;

import java.util.List;

/**
 * An in-process {@link DecisionClient} that may hand a decision to Forge AI of the same game (design: the shadow
 * game's Forge AI, an intended delegation; the last link of policy -> search -> shadow Forge AI). After
 * {@link #decide} the session asks {@link #delegateLast()}; when true, the decision layer answers with Forge AI, maps
 * the answer back to candidate indices of the request and reports them with {@link #delegated}. An answer that maps to
 * no candidate is reported with {@link #unmapped} (an unintended fallback, counted by decision type, never silent).
 */
public interface DelegatingClient extends DecisionClient {
    /** Whether the answer to the request just decided is "Forge AI decides". */
    boolean delegateLast();

    /**
     * Forge AI's answer to a delegated request, as indices into its candidates. {@code substituted}: Forge AI's own
     * answer was not among the candidates and the decision layer answered in its place (DecisionStep.substituted).
     */
    void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted);

    /** Forge AI's answer to a delegated request matched no candidate. */
    void unmapped(DecisionRequest request, String engineDecision);

    /**
     * Called with a delegated request before Forge AI answers it (the game still at the request); the returned function
     * turns the answer into the one the session records and logs. Default: none, the answer is logged as made. The
     * runner's real-game Forge AI client (imitation data, 2026-12-03) adds agent-core's derived observation inputs
     * read from {@code game} here, so its logs carry them on the answer as agent-core's do. Must leave the game as it
     * was: Forge AI answers right after.
     */
    default java.util.function.UnaryOperator<DecisionResponse> beforeDelegation(ForgeGameSession session,
            forge.game.Game game, DecisionRequest request) {
        return null;
    }
}
