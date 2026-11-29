package magicdosa.adapter.forge;

import forge.ai.AiProfileUtil;
import forge.ai.AiProps;
import forge.ai.LobbyPlayerAi;
import forge.localinstance.properties.ForgeConstants;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The Forge AI profile of every AI player in our games (real games, shadow games, search copies, rollouts, harnesses
 * and benches): {@link GameCreation}, which creates every game, puts each player on it. The one place where our runs
 * set Forge AI properties, without touching Forge's files.
 * <p>
 * User decision 2026-11-29 (pre-gen0 audit, finding 1): Forge's smart mulligan ({@code OpeningHand}) is off, so Forge
 * AI keeps or mulligans by its classic rule ({@code ComputerUtil.wantMulligan}). The smart rule mulliganed about 99% of
 * Izzet Prowess 7-card hands (tucked cards counted twice, fetchlands not lands, the deck judged as control); see
 * docs/upstream-candidates.md. {@code -Dmagicdosa.forgeAi.smartMulligan=true} turns it back on (comparisons only).
 * <p>
 * Mechanism: our lobby players use the profile {@value #NAME}, whose file sets only {@code FLAT_MC_MULLIGAN}; every other
 * property keeps its {@link AiProps} default, as before (our players had no profile, i.e. the defaults). The profile
 * is written to a temporary directory next to copies of Forge's own profiles and loaded with Forge's public
 * {@link AiProfileUtil#loadAllProfiles}, once per JVM, before the first game is created.
 */
public final class ForgeAiProfile {
    public static final String NAME = "magicdosa";
    private static final Object LOCK = new Object();
    private static volatile String loaded;

    private ForgeAiProfile() {}

    /** Whether Forge's smart mulligan is on in this JVM's runs (off unless {@code -Dmagicdosa.forgeAi.smartMulligan}). */
    public static boolean smartMulligan() {
        return Boolean.getBoolean("magicdosa.forgeAi.smartMulligan");
    }

    /** A lobby player on our profile, to check that Forge's profile table still holds it (a map lookup). */
    private static final LobbyPlayerAi PROBE = new LobbyPlayerAi("profile-probe", null);

    static {
        PROBE.setAiProfile(NAME);
    }

    /** Whether our profile is in Forge's table now ({@code FModel.initialize} reloads Forge's own profiles). */
    private static boolean inTable() {
        return String.valueOf(smartMulligan()).equals(AiProfileUtil.getAIProp(PROBE, AiProps.FLAT_MC_MULLIGAN))
            && loaded != null;
    }

    /**
     * Loads the profile into Forge's table, once per JVM and again if Forge reloaded its own profiles since (call before
     * the first game exists: loading replaces the table).
     */
    public static void ensureLoaded() {
        if (inTable()) {
            return;
        }
        synchronized (LOCK) {
            if (inTable()) {
                return;
            }
            try {
                Path dir = Files.createTempDirectory("magicdosa-ai-profiles");
                dir.toFile().deleteOnExit();
                Path forge = Path.of(ForgeConstants.AI_PROFILE_DIR);
                if (Files.isDirectory(forge)) {
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(forge, "*.ai")) {
                        for (Path f : files) {
                            Files.copy(f, dir.resolve(f.getFileName())).toFile().deleteOnExit();
                        }
                    }
                }
                Path mine = dir.resolve(NAME + ".ai");
                Files.writeString(mine, "# magicdosa runs (adapter/forge ForgeAiProfile); every other property: its default\n"
                    + AiProps.FLAT_MC_MULLIGAN.name() + "=" + smartMulligan() + "\n", StandardCharsets.UTF_8);
                mine.toFile().deleteOnExit();
                AiProfileUtil.loadAllProfiles(dir.toString());
            } catch (IOException e) {
                throw new UncheckedIOException("could not write the Forge AI profile", e);
            }
            loaded = describe(smartMulligan());
        }
    }

    /** Puts every AI player of a game about to be created on our profile ({@link GameCreation} calls it). */
    public static void applyTo(Iterable<forge.game.player.RegisteredPlayer> players) {
        ensureLoaded();
        for (forge.game.player.RegisteredPlayer rp : players) {
            if (rp.getPlayer() instanceof LobbyPlayerAi ai && !NAME.equals(ai.getAiProfile())) {
                ai.setAiProfile(NAME);
            }
        }
    }

    /** Puts {@code player} on our profile (and loads it first). */
    public static <P extends LobbyPlayerAi> P apply(P player) {
        ensureLoaded();
        player.setAiProfile(NAME);
        return player;
    }

    /** What the runs record (log header engine version, run summaries): e.g. "ai:mulligan=classic". */
    public static String describe() {
        ensureLoaded();
        return loaded;
    }

    static String describe(boolean smart) {
        return "ai:mulligan=" + (smart ? "smart" : "classic");
    }
}
