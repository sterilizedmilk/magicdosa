package magicdosa.runner.forge.harness;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.Mode;
import magicdosa.runner.forge.ForgeMatchRunner;
import magicdosa.runner.forge.ReplayDecisionClient;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Replays one logged HeadToHead match (both seats agents) against a fresh Forge game on the same seed: every request
 * of the log must be asked again in order with the same content (a handicap mulligan game included: the forced
 * mulligans are in the log as answers). Main program in the test sources:
 *
 * <pre>ReplayOne &lt;abs decks dir&gt; &lt;deck0&gt; &lt;deck1&gt; &lt;seed base&gt; &lt;match&gt; &lt;match id&gt; &lt;log dir&gt;</pre>
 *
 * Prints {@code REPLAY <id> SAME|DIFF replayed/recorded}.
 */
public final class ReplayOne {
    private ReplayOne() {}

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        CardKeys keys = CardKeys.load();
        Deck deck0 = DeckFiles.load(new File(args[0], args[1]));
        Deck deck1 = DeckFiles.load(new File(args[0], args[2]));
        long base = Long.parseLong(args[3]);
        int m = Integer.parseInt(args[4]);
        String id = args[5];
        List<Path> logs;
        try (Stream<Path> files = Files.list(Path.of(args[6]))) {
            logs = files.filter(p -> p.getFileName().toString().startsWith(id + "-g")).sorted().toList();
        }
        ReplayDecisionClient replay = new ReplayDecisionClient(logs);
        new ForgeMatchRunner(replay, keys, Mode.MODE_TRAINING, ForgeMatchRunner.ENGINE, true)
            .playMatch(id, deck0, deck1, Set.of(0, 1), RandomGames.seedOf(base, m, RandomGames.PAIRED_SEEDS),
                Seeds.sessionKey(base, m), null);
        boolean same = replay.mismatches().isEmpty() && replay.replayed() == replay.recorded();
        System.out.println("REPLAY " + id + " " + (same ? "SAME" : "DIFF") + " " + replay.replayed() + "/" + replay.recorded()
            + (same ? "" : " " + replay.mismatches().subList(0, Math.min(1, replay.mismatches().size()))));
        System.exit(0);
    }
}
