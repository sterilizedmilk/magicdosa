package magicdosa.runner.forge.harness;

import forge.GuiDesktop;
import forge.deck.Deck;
import forge.gui.GuiBase;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.runner.forge.ForgeMatchRunner;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.Mode;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Regression check for the adapter (CLAUDE.md 재현: "같은 JVM에서 같은 시드를 두 번 돌려 different=0"): N random-policy
 * matches, single thread, run twice with the same seeds; each game's protocol log (events, snapshots, decisions,
 * privileged records) must be byte-identical. A difference whose first change has a known cause (KnownCause: upstream
 * candidate 23, the order of forced attackers) is counted on its own and does not fail the check (user decision
 * 2026-11-30); {@code different} counts only differences of unknown cause. Main program in the test sources:
 *
 * <pre>mvn -pl runner/forge exec:exec "-Dexec.mainClass=magicdosa.runner.forge.harness.AdapterDeterminism"
 *     "-Dexec.args=&lt;abs decks dir&gt; IzzetProwess.dck retired/EsperBlink.dck 20 [spawn|local|host:port]"</pre>
 *
 * By default each run starts its own agent-core JVM, so the check covers the decision path across two JVMs.
 */
public final class AdapterDeterminism {
    private AdapterDeterminism() {}

    public static void main(String[] args) throws Exception {
        String deckDir = args[0];
        int matches = Integer.parseInt(args[3]);
        String agentSpec = args.length > 4 ? args[4] : "spawn";
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        Deck deck0 = DeckFiles.load(new File(deckDir, args[1]));
        Deck deck1 = DeckFiles.load(new File(deckDir, args[2]));
        CardKeys keys = CardKeys.load();

        Path logsA = Files.createTempDirectory("adapter-determinism-a");
        Path logsB = Files.createTempDirectory("adapter-determinism-b");
        List<List<String>> first = run(agentSpec, keys, deck0, deck1, matches, logsA);
        List<List<String>> second = run(agentSpec, keys, deck0, deck1, matches, logsB);
        int identical = 0;
        int different = 0;
        int knownCause = 0;
        for (int m = 0; m < matches; m++) {
            if (first.get(m).equals(second.get(m))) {
                identical++;
                continue;
            }
            String cause = KnownCause.ofMatch(logsA, logsB, "m" + m);
            String what = "match " + m + " differs: " + first.get(m).size() + " vs " + second.get(m).size() + " games";
            if (cause != null) {
                knownCause++;
                System.out.println(what + ", known cause (" + cause + ")");
            } else {
                different++;
                System.out.println(what + ", unknown cause (logs: " + logsA + ", " + logsB + ")");
            }
        }
        System.out.printf("RESULT matches=%d identical=%d different=%d knownCause=%d%n", matches, identical, different,
            knownCause);
        if (different == 0) {
            deleteTree(logsA);
            deleteTree(logsB);
        }
        System.exit(different == 0 ? 0 : 1);
    }

    static void deleteTree(Path dir) throws java.io.IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static List<List<String>> run(String agentSpec, CardKeys keys, Deck deck0, Deck deck1, int matches, Path logs)
            throws Exception {
        try (AgentConnection agent = AgentConnection.open(agentSpec)) {
            ForgeMatchRunner runner = new ForgeMatchRunner(agent.client(), keys, Mode.MODE_TRAINING, ForgeMatchRunner.ENGINE, true);
            List<List<String>> out = new ArrayList<>();
            for (int m = 0; m < matches; m++) {
                out.add(runner.playMatch("m" + m, deck0, deck1, Set.of(0), 7000 + m, logs).logDigests());
            }
            return out;
        }
    }
}
