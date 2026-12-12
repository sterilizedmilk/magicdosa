package magicdosa.adapter.forge;

import forge.game.player.Player;
import magicdosa.protocol.v1.PassPriority;

/**
 * Scenario tests (agent-core's shadow scenarios): a seat's controller that holds Forge AI back from acting reports its
 * pass as {@link ObservedAiController#chooseSpellAbilityToPlay} does, so the record has the pass the shadow replays.
 */
public final class ScenarioPass {
    private ScenarioPass() {
    }

    public static void pass(ForgeGameSession session, Player player) {
        session.action(player, false, b -> b.setPassPriority(PassPriority.newBuilder().setSeat(session.seat(player))));
    }
}
