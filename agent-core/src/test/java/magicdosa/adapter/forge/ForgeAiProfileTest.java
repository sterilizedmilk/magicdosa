package magicdosa.adapter.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import forge.ai.AiProfileUtil;
import forge.ai.AiProps;
import org.junit.jupiter.api.Test;

/** Our lobby players read Forge AI properties from our profile: smart mulligan off, every other property its default. */
class ForgeAiProfileTest {
    @Test
    void lobbyPlayersUseTheProfileWithSmartMulliganOff() {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
        forge.model.FModel.initialize(null, null); // loads Forge's own profiles: ours must come back on the next use
        AgentLobbyPlayer p = new AgentLobbyPlayer("seat0");
        forge.game.player.RegisteredPlayer rp = new forge.game.player.RegisteredPlayer(new forge.deck.Deck());
        rp.setPlayer(p);
        ForgeAiProfile.applyTo(java.util.List.of(rp)); // what GameCreation does for every game
        assertEquals(ForgeAiProfile.NAME, p.getAiProfile());
        assertEquals("false", AiProfileUtil.getAIProp(p, AiProps.FLAT_MC_MULLIGAN));
        assertEquals(AiProps.MULLIGAN_THRESHOLD.getDefault(), AiProfileUtil.getAIProp(p, AiProps.MULLIGAN_THRESHOLD));
        assertEquals(AiProps.FLAT_MC_ENABLED.getDefault(), AiProfileUtil.getAIProp(p, AiProps.FLAT_MC_ENABLED));
        assertEquals("ai:mulligan=classic", ForgeAiProfile.describe());
        AiProfileUtil.loadAllProfiles(forge.localinstance.properties.ForgeConstants.AI_PROFILE_DIR); // as FModel does
        ForgeAiProfile.ensureLoaded();
        assertEquals("false", AiProfileUtil.getAIProp(p, AiProps.FLAT_MC_MULLIGAN));
    }
}
