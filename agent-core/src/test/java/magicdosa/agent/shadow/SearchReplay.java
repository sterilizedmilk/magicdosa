package magicdosa.agent.shadow;

import magicdosa.agent.Timing;
import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Search cost bench on a fixed set of root states (measurement only): plays recorded game logs into a {@link LiveShadow}
 * with the search policy, as {@code LiveReplay} does for the shadow Forge AI policy, so every recorded agent-seat
 * request is searched again from the same shadow state. The shadow follows the recorded events whatever the search
 * answers, so the same code, logs and budget give the same searches: with {@code -Dmagicdosa.search.debug=true} every
 * search prints its visits and root value, the digest to compare before and after a change that must not change them.
 * <p>
 * {@code SearchReplay <perCandidate> <multiplier> <maxDecisionsPerLog> <log.pb.gz>...} (0 for no cap); run with
 * forge-gui as the working directory and {@code -Dmagicdosa.timing=true} for the cost split. With {@code -Dfollow=true}
 * the shadow plays the recorded answer after each search, so settings that answer differently still search every
 * root of the recorded game (compare the searches' answers in the debug lines; the shadow's answers then equal the log).
 */
public final class SearchReplay {
    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        int code = 0;
        try {
            forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
            forge.model.FModel.initialize(null, null);
            magicdosa.adapter.forge.CardKeys keys = magicdosa.adapter.forge.CardKeys.load();
            SearchConfig config = SearchConfig.fromSystemProperties(1)
                .perCandidate(Integer.parseInt(args[0]), Integer.parseInt(args[1]));
            int cap = Integer.parseInt(args[2]);
            long t0 = System.nanoTime();
            long gc0 = gcMillis();
            long cpu0 = ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
            long threads0 = java.lang.management.ManagementFactory.getThreadMXBean().getTotalStartedThreadCount();
            for (int i = 3; i < args.length; i++) {
                replay(Path.of(args[i]), keys, config, cap);
            }
            System.out.printf("total %.1f s, gc %d ms%n", (System.nanoTime() - t0) / 1e9, gcMillis() - gc0);
            // measurement only: CPU of the whole process (Forge AI's eval threads and pools included) and threads started
            var os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            var th = java.lang.management.ManagementFactory.getThreadMXBean();
            System.out.printf("process cpu %.1f s (since start, %.1f s in the replays), threads started %d (%d in the replays)%n",
                os.getProcessCpuTime() / 1e9, (os.getProcessCpuTime() - cpu0) / 1e9, th.getTotalStartedThreadCount(),
                th.getTotalStartedThreadCount() - threads0);
            System.out.println(LiveShadow.totals());
            System.out.println(Timing.line());
            System.out.println(magicdosa.adapter.forge.ForgeGameSession.legalActionsSkipCheckLine());
            System.out.println(magicdosa.agent.model.NetworkCache.totals());
            System.out.println(magicdosa.adapter.forge.ForgeGameSession.observationTiming());
            System.out.println(magicdosa.agent.search.SearchDepth.line());
            System.out.println(magicdosa.agent.search.ForgeSearchGame.boundaryDiff());
            if (magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION) {
                System.out.println("root observations checked=" + magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_CHECKED.sum()
                    + " different=" + magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.sum());
                magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_SAMPLES.forEach(x -> System.out.println("  " + x));
            }
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

    /** The seat whose searches ran Gumbel (a head-to-head log of Gumbel against UCB1); the first agent seat if none. */
    static int gumbelSeat(List<LogRecord> records) {
        for (LogRecord r : records) {
            if (r.getRecordCase() == LogRecord.RecordCase.DECISION && r.getDecision().hasResponse()) {
                for (var st : r.getDecision().getResponse().getStepsList()) {
                    if (st.getMethod().hasRan()
                            && st.getMethod().getRan().getAlgorithm() == magicdosa.protocol.v1.SearchAlgorithm.SEARCH_ALGORITHM_GUMBEL) {
                        return r.getDecision().getRequest().getSeat();
                    }
                }
            }
        }
        return records.get(0).getHeader().getAgentSeats(0);
    }

    static long gcMillis() {
        long ms = 0;
        for (var gc : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            ms += Math.max(0, gc.getCollectionTime());
        }
        return ms;
    }

    /** What the searches of the last {@link #replay} counted (tests). */
    static volatile java.util.Map<String, Integer> LAST_COUNTS = java.util.Map.of();

    static void replay(Path file, magicdosa.adapter.forge.CardKeys keys, SearchConfig config, int cap)
            throws Exception {
        List<LogRecord> records = GameRecord.read(file);
        LogHeader h = records.get(0).getHeader();
        // one seat's agent-core, as it was told at the game start (a head-to-head log has both seats as agents, each
        // played by its own agent-core: -Dmagicdosa.replaySeat picks one, default the first agent seat)
        String seatProp = System.getProperty("magicdosa.replaySeat", "");
        int seat = seatProp.equals("gumbel") ? gumbelSeat(records)
            : seatProp.isEmpty() ? h.getAgentSeats(0) : Integer.parseInt(seatProp);
        // -Dmagicdosa.replayKillRoots=true (with -Dfollow=true): search only the seat's attack declarations the kill
        // checker recorded KILL for; the other decisions follow the log without a search
        java.util.Set<Long> killRoots = new java.util.HashSet<>();
        for (LogRecord r : records) {
            if (r.getRecordCase() == LogRecord.RecordCase.DECISION && r.getDecision().hasResponse()
                    && r.getDecision().getRequest().getSeat() == seat
                    && r.getDecision().getRequest().getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
                    && r.getDecision().getResponse().getKillCheck() == magicdosa.protocol.v1.KillCheckOutcome.KILL_CHECK_OUTCOME_KILL) {
                killRoots.add(r.getDecision().getRequest().getDecisionId());
            }
        }
        // -Dmagicdosa.replayRoots=139,140 (with -Dfollow=true): search only these decisions (their seat's), follow the
        // log elsewhere; the seat is the one that asked the first of them
        String rootsProp = System.getProperty("magicdosa.replayRoots", "");
        if (!rootsProp.isEmpty()) {
            java.util.Set<Long> roots = new java.util.TreeSet<>();
            for (String x : rootsProp.split(",")) {
                roots.add(Long.parseLong(x.trim()));
            }
            for (LogRecord r : records) {
                if (r.getRecordCase() == LogRecord.RecordCase.DECISION
                        && r.getDecision().getRequest().getDecisionId() == roots.iterator().next()) {
                    seat = r.getDecision().getRequest().getSeat();
                    break;
                }
            }
            ShadowGame.SEARCH_ONLY = roots;
            System.out.println(file.getFileName() + ": seat " + seat + ", roots " + roots);
        } else if (Boolean.getBoolean("magicdosa.replayKillRoots")) {
            if (killRoots.isEmpty()) {
                System.out.println(file.getFileName() + ": seat " + seat + ", no KILL roots, skipped");
                return;
            }
            ShadowGame.SEARCH_ONLY = killRoots;
            System.out.println(file.getFileName() + ": seat " + seat + ", KILL roots " + new java.util.TreeSet<>(killRoots));
        } else {
            ShadowGame.SEARCH_ONLY = null;
        }
        List<Integer> seats = List.of(seat);
        Hello hello = Hello.newBuilder().setGameId(h.getGameId()).setMatchId(h.getMatchId())
            .setGameNumber(h.getGameNumber()).setMode(h.getMode()).addAllAgentSeats(seats)
            .setProtocolVersion(Fingerprint.recordProtocol(h)).build(); // an older record replays as its protocol did
        LiveShadow shadow = new LiveShadow(hello, hello.getAgentSeats(0), keys, new RandomPolicy(), config);
        // the order agent-core received the game in (as LiveReplay)
        List<Object[]> stream = new ArrayList<>();
        for (LogRecord r : records) {
            switch (r.getRecordCase()) {
                case EVENT -> {
                    if (seats.contains(r.getEvent().getViewerSeat())) {
                        stream.add(new Object[] {r.getEvent().getSeq(), 0, 0L, r});
                    }
                }
                case SNAPSHOT -> {
                    if (seats.contains(r.getSnapshot().getSeat())) {
                        stream.add(new Object[] {r.getSnapshot().getSeq(), 1, 0L, r});
                    }
                }
                case DECISION -> {
                    if (r.getDecision().hasRequest() && r.getDecision().hasResponse()
                            && seats.contains(r.getDecision().getRequest().getSeat())) {
                        stream.add(new Object[] {r.getDecision().getRequest().getAppliedSeq(), 2,
                            r.getDecision().getRequest().getDecisionId(), r});
                    }
                }
                default -> { }
            }
        }
        stream.sort(Comparator.<Object[]>comparingLong(o -> (Long) o[0]).thenComparingInt(o -> (Integer) o[1])
            .thenComparingLong(o -> (Long) o[2]));
        int decisions = 0;
        int different = 0;
        long t0 = System.nanoTime();
        for (Object[] o : stream) {
            LogRecord r = (LogRecord) o[3];
            switch (r.getRecordCase()) {
                case EVENT -> shadow.event(r.getEvent());
                case SNAPSHOT -> shadow.snapshot(r.getSnapshot());
                case DECISION -> {
                    if (cap > 0 && decisions >= cap) {
                        break;
                    }
                    decisions++;
                    if (Boolean.getBoolean("follow")) {
                        ShadowGame.FOLLOW = r.getDecision().getResponse();
                    }
                    int missedBefore = shadow.stats().search.getOrDefault("kill: missed", 0);
                    int availableBefore = shadow.stats().search.getOrDefault("kill: available", 0);
                    long decideStart = System.nanoTime();
                    DecisionResponse mine = shadow.decide(r.getDecision().getRequest());
                    long decideNanos = System.nanoTime() - decideStart;
                    long id = r.getDecision().getRequest().getDecisionId();
                    if (Boolean.getBoolean("magicdosa.replay.answers")) {
                        // per decision: the answer by root arm class (CanonicalKey.armName, so equivalent cards compare
                        // equal across arm keys) and the decision's time, to compare two settings root by root
                        var q = r.getDecision().getRequest();
                        List<String> classes = new ArrayList<>();
                        for (int c : mine.getChosenList()) {
                            classes.add(magicdosa.agent.search.CanonicalKey.armName(q, q.getCandidates(c)));
                        }
                        java.util.Collections.sort(classes);
                        System.out.printf("answer %s D%d %s cands=%d ms=%.1f chosen=%s%n", file.getFileName(), id,
                            q.getType().name().replace("DECISION_TYPE_", ""), q.getCandidatesCount(), decideNanos / 1e6,
                            Integer.toHexString(classes.hashCode()));
                    }
                    if (killRoots.contains(id)) {
                        // the recorded verdict's root: what the search's own answer was judged (missed / taken / not judged)
                        boolean judged = shadow.stats().search.getOrDefault("kill: available", 0) > availableBefore;
                        boolean missed = shadow.stats().search.getOrDefault("kill: missed", 0) > missedBefore;
                        System.out.println("  kill root " + file.getFileName() + " D" + id + " turn "
                            + r.getDecision().getRequest().getObservation().getGame().getTurn() + ": "
                            + (!judged ? "not judged (search skipped or no KILL now)" : missed ? "MISSED" : "taken"));
                    }
                    if (!mine.getChosenList().equals(r.getDecision().getResponse().getChosenList())) {
                        different++;
                        if (Boolean.getBoolean("magicdosa.search.debug")) {
                            // with follow, an answer other than the log's takes the shadow off the real game's path
                            System.out.println("  answer differs: D" + id + " " + r.getDecision().getRequest().getType()
                                + " turn " + r.getDecision().getRequest().getObservation().getGame().getTurn() + " log "
                                + r.getDecision().getResponse().getChosenList() + " mine " + mine.getChosenList()
                                + " steps " + mine.getStepsList().stream().map(s -> s.getDecider().name()).toList());
                        }
                    }
                }
                default -> { }
            }
            if (cap > 0 && decisions >= cap && r.getRecordCase() == LogRecord.RecordCase.DECISION) {
                break;
            }
        }
        var result = shadow.stopAndResult();
        System.out.printf("%s: decisions %d, answers different from the log %d, %.1f s%n", file.getFileName(), decisions,
            different, (System.nanoTime() - t0) / 1e9);
        if (result != null) {
            System.out.println("  shadow: decisions " + result.decisions + " matched " + result.decisionsMatched
                + " after recovery " + result.decisionsMatchedAfterRecovery + " searchSkipped " + result.searchSkipped
                + " recoveries " + result.recoveries1 + "/" + result.recoveries2 + "/" + result.recoveries3);
            if (Boolean.getBoolean("magicdosa.search.debug")) {
                result.replayMismatches.forEach(m -> System.out.println("  replay mismatch: " + m));
                result.samples.forEach(m -> System.out.println("  sample: " + m));
                result.eventSamples.forEach(m -> System.out.println("  event sample: " + m));
            }
        }
        // what the searches counted (depth stats with -Dmagicdosa.search.depthStats, root kinds, leaf ends), for
        // summing over logs
        shadow.stats().search.forEach((k, v) -> System.out.println("  count " + k + " = " + v));
        LAST_COUNTS = new java.util.TreeMap<>(shadow.stats().search);
    }
}
