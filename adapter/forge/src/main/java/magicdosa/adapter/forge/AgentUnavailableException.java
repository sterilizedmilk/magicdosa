package magicdosa.adapter.forge;

/**
 * agent-core is gone: its process exited or its connection is dead (2026-12-09, Lyra smoke1: an agent-core out of memory
 * left the runner waiting on its call for hours). A {@link DecisionClient} throws it from every pending and later call;
 * the game is aborted with this reason, never answered by Forge AI.
 */
public class AgentUnavailableException extends IllegalStateException {
    public AgentUnavailableException(String message) {
        super(message);
    }

    public AgentUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
