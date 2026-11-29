package magicdosa.agent;

import magicdosa.adapter.forge.CardKeys;

/** Forge and the card keys, once per test JVM (Forge reads res/ from forge-gui, the tests' working directory). */
public final class ForgeTestSetup {
    private static CardKeys keys;

    private ForgeTestSetup() {
    }

    public static synchronized CardKeys keys() {
        if (keys == null) {
            System.setProperty("java.awt.headless", "true");
            System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
            forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
            forge.model.FModel.initialize(null, null);
            keys = CardKeys.load();
        }
        return keys;
    }
}
