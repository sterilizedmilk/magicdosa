package magicdosa.agent.tools;

import magicdosa.agent.search.CanonicalKey;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Measurement only (branch cost, 2026-12-18): in recorded games where the Samwise / Cauldron Familiar loop went round,
 * how many requests one lap takes and how many of them are real choices. A lap is the requests between two Familiar
 * returns of the same seat in the same turn, both seats' requests included. Each request is forced (one way to answer,
 * {@link ForgeSearchGame#forced}), symmetric (every candidate has the same content name, {@link CanonicalKey#contentName},
 * the name the root arms merge by), partly symmetric (fewer content classes than candidates) or a choice. Nothing here
 * answers a request or is read by a search (user 12-07: no loop detection in play); the card names only find the laps.
 * <p>
 * Usage (from forge-gui): LapChoices [--cards res/cardsfolder] log dir or file...
 */
public final class LapChoices {
    private LapChoices() {
    }

    static String kind(DecisionRequest r) {
        if (r.getCandidatesCount() <= 1 || ForgeSearchGame.forced(r)) {
            return "forced";
        }
        Set<String> names = new HashSet<>();
        for (Candidate c : r.getCandidatesList()) {
            names.add(CanonicalKey.contentName(r, c));
        }
        return names.size() == 1 ? "symmetric" : names.size() < r.getCandidatesCount() ? "partly" : "choice";
    }

    static int classes(DecisionRequest r) {
        Set<String> names = new HashSet<>();
        for (Candidate c : r.getCandidatesList()) {
            names.add(CanonicalKey.contentName(r, c));
        }
        return names.size();
    }

    private static boolean familiarReturn(DecisionRequest q, DecisionResponse a, BehaviorMetrics.Types types) {
        if (a.getChosenCount() == 0) {
            return false;
        }
        int i = a.getChosen(0);
        if (i < 0 || i >= q.getCandidatesCount()) {
            return false;
        }
        Candidate c = q.getCandidates(i);
        if (!c.hasActivateAbility()) {
            return false;
        }
        long src = c.getActivateAbility().getSourceId();
        for (GameObject o : q.getObservation().getObjectsList()) {
            if (o.getId() == src) {
                return o.getZone() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types));
            }
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        Path cards = Path.of("res/cardsfolder");
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--cards")) {
                cards = Path.of(args[++i]);
            } else {
                inputs.add(Path.of(args[i]));
            }
        }
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(cards);
        List<int[]> laps = new ArrayList<>(); // forced, symmetric, partly, choice, requests, root-seat requests, root-seat choices
        Map<String, int[]> byType = new TreeMap<>();
        Map<String, Integer> examples = new HashMap<>();
        int files = 0;
        int gamesWithLaps = 0;
        double logBranch = 0;
        for (Path in : inputs) {
            List<Path> list;
            try (Stream<Path> s = Files.isDirectory(in) ? Files.walk(in) : Stream.of(in)) {
                list = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path f : list) {
                files++;
                List<LogRecord> records = LogText.read(f);
                LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElse(null);
                if (h == null) {
                    continue;
                }
                boolean any = false;
                for (int seat : h.getAgentSeatsList()) {
                    String deck = h.getPlayersList().stream().filter(p -> p.getSeat() == seat).map(p -> p.getDeckName())
                        .findFirst().orElse("");
                    if (!DeckMetrics.yawgmoth(deck)) {
                        continue;
                    }
                    List<DecisionRequest> since = null;
                    int turn = -1;
                    for (LogRecord r : records) {
                        if (!r.hasDecision() || !r.getDecision().hasResponse()) {
                            continue;
                        }
                        DecisionRequest q = r.getDecision().getRequest();
                        int t = q.getObservation().getGame().getTurn();
                        if (t != turn) {
                            since = null;
                            turn = t;
                        }
                        boolean ret = q.getSeat() == seat && familiarReturn(q, r.getDecision().getResponse(), types);
                        if (ret) {
                            if (since != null) {
                                int[] lap = new int[7];
                                for (DecisionRequest x : since) {
                                    String k = kind(x);
                                    int at = switch (k) {
                                        case "forced" -> 0;
                                        case "symmetric" -> 1;
                                        case "partly" -> 2;
                                        default -> 3;
                                    };
                                    lap[at]++;
                                    lap[4]++;
                                    if (x.getSeat() == seat) {
                                        lap[5]++;
                                        lap[6] += at >= 2 ? 1 : 0;
                                    }
                                    String key = (x.getSeat() == seat ? "own " : "opp ")
                                        + x.getType().name().replace("DECISION_TYPE_", "");
                                    byType.computeIfAbsent(key, z -> new int[5])[at]++;
                                    byType.get(key)[4] += classes(x);
                                    logBranch += Math.log(Math.max(1, classes(x))) / Math.log(2);
                                }
                                laps.add(lap);
                                any = true;
                                examples.merge(f.getFileName() + " t" + t, 1, Integer::sum);
                            }
                            since = new ArrayList<>();
                            continue;
                        }
                        if (since != null) {
                            since.add(q);
                        }
                    }
                }
                gamesWithLaps += any ? 1 : 0;
            }
        }
        System.out.printf("files %d, games with a full lap %d, laps %d%n", files, gamesWithLaps, laps.size());
        if (laps.isEmpty()) {
            return;
        }
        String[] names = {"forced", "symmetric", "partly symmetric", "choice", "requests", "own requests", "own choices"};
        for (int i = 0; i < names.length; i++) {
            final int k = i;
            int[] v = laps.stream().mapToInt(a -> a[k]).sorted().toArray();
            System.out.printf("per lap %-18s mean %.2f median %d min %d max %d%n", names[i],
                java.util.Arrays.stream(v).average().orElse(0), v[v.length / 2], v[0], v[v.length - 1]);
        }
        System.out.printf("per lap log2 of the content classes, summed (bits of real choice): mean %.2f%n", logBranch / laps.size());
        System.out.println("by seat and type: forced / symmetric / partly / choice / mean content classes (per lap)");
        byType.forEach((k, v) -> System.out.printf("  %-28s %6.2f %6.2f %6.2f %6.2f   %.2f%n", k, v[0] / (double) laps.size(),
            v[1] / (double) laps.size(), v[2] / (double) laps.size(), v[3] / (double) laps.size(),
            v[4] / (double) Math.max(1, v[0] + v[1] + v[2] + v[3])));
        System.out.println("turns with laps (laps): " + new TreeMap<>(examples));
    }
}
