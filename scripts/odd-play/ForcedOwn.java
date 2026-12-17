package magicdosa.agent.tools;

import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.LogRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Odd-play audit 2026-12-17 (observation only): harmful TARGET decisions (SelfTarget's table) with no opponent-side
 * candidate, by card: the agent put a harmful spell or ability on the stack whose only legal targets were its own.
 * Lives in SelfTarget's package for its package-private classifier; compile with javac into a directory placed
 * before the agent-core test classes.
 *
 * <pre>ForcedOwn &lt;cardsfolder&gt; &lt;log dir&gt;...</pre>
 */
public final class ForcedOwn {
    public static void main(String[] args) throws Exception {
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(Path.of(args[0]));
        Map<String, int[]> byCard = new TreeMap<>();
        int shown = 0;
        for (int a = 1; a < args.length; a++) {
            List<Path> files;
            try (Stream<Path> s = Files.walk(Path.of(args[a]))) {
                files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path f : files) {
                String name = f.getFileName().toString().replace(".pb.gz", "");
                for (LogRecord r : LogText.read(f)) {
                    if (!r.hasDecision() || r.getDecision().getRequest().getType() != DecisionType.DECISION_TYPE_TARGET) {
                        continue;
                    }
                    var q = r.getDecision().getRequest();
                    if (q.hasActingSeat() && q.getActingSeat() != q.getSeat()) {
                        continue;
                    }
                    SelfTarget.Decision d = SelfTarget.decision(name, r.getDecision(), types);
                    if (d.effect() != SelfTarget.Effect.HARMFUL || d.opportunity()) {
                        continue;
                    }
                    int[] c = byCard.computeIfAbsent(d.card() + (d.canChooseNothing() ? " (could choose nothing)" : " (forced)"),
                        k -> new int[2]);
                    c[0]++;
                    if (d.chose(SelfTarget.Side.OWN)) {
                        c[1]++;
                        if (shown++ < Integer.MAX_VALUE) {
                            System.out.println("case " + name + " D" + d.decisionId() + " P" + d.seat() + " turn " + d.turn()
                                + " " + d.card() + " -> " + d.applied().stream().map(i -> i < d.targets().size()
                                    ? d.targets().get(i).label() : "?").toList() + " of " + d.targets().size()
                                + " candidates, life " + d.ownLife() + "/" + d.oppLife());
                        }
                    }
                }
            }
        }
        System.out.println("card | decisions with no opponent-side target | own target chosen");
        byCard.forEach((k, v) -> System.out.println(k + " | " + v[0] + " | " + v[1]));
    }
}
