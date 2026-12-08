package magicdosa.runner.forge.harness;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import magicdosa.adapter.forge.AgentUnavailableException;
import magicdosa.protocol.v1.DecisionRequest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

/**
 * Lyra smoke1 (2026-12-09): agent-core ran out of memory on the thread handling a decision, stayed up with that stream
 * dead, and the runner waited on the decision for over six hours. A spawned agent-core now exits on running out of memory,
 * and the runner fails the pending decision when the process ends.
 */
class AgentDeathTest {

    @Test
    void anAgentCoreOutOfMemoryFailsThePendingDecisionWithinSeconds() throws Exception {
        AgentConnection agent = AgentConnection.spawn(Map.of("magicdosa.agentXmx", "64m", "magicdosa.agentJvmArgs", "-Dfake.oom=true"),
            FakeAgentCore.class.getName());
        try {
            DecisionRequest r = DecisionRequest.newBuilder().setGameId("oom-g1").setDecisionId(1).build();
            AgentUnavailableException e = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> assertThrows(AgentUnavailableException.class, () -> agent.client().decide(r)));
            assertTrue(e.getMessage().contains("agent-core"), e.getMessage());
            // the agent is gone for later games too: they fail at once, never wait
            DecisionRequest next = DecisionRequest.newBuilder().setGameId("oom-g2").setDecisionId(1).build();
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThrows(AgentUnavailableException.class, () -> agent.client().decide(next)));
        } finally {
            agent.close();
        }
    }
}
