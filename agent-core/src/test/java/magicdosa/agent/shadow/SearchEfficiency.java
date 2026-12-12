package magicdosa.agent.shadow;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.IsMcts;
import magicdosa.agent.search.SearchConfig;
import magicdosa.agent.search.SearchProbe;
import magicdosa.agent.search.SearchResult;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Measurement only (search-efficiency study 2026-12-12). Nothing here changes how agent-core plays.
 * <p>
 * {@code run <list.tsv> <out prefix> [<shard> <shards>]}: replays each listed log as {@link BudgetRegret} does (the
 * shadow follows the record from the agent's own view, its own search answering at 1x) and on each listed decision's
 * root game runs, with the same seeds as production:
 * <ol>
 *   <li>a 4x search with common deals off (the reference answer);</li>
 *   <li>for each of {@link #REPS} seeds (rep 0 = the production seed): a 1x search with {@link IsMcts#COMMON_DEALS} off
 *       and one with it on, each with a {@link SearchProbe} recording every simulation.</li>
 * </ol>
 * Writes {@code <prefix>-roots.tsv} (one row per decision and search: root facts, arms' N and Q, the choice) and
 * {@code <prefix>-sims.tsv} (one row per simulation of the probed searches: arm, round, value, tree steps, part times,
 * the other seat's dealt hand and actions). Settings from the system properties as for any search; run with forge-gui as
 * the working directory.
 */
public final class SearchEfficiency {
    static final int PER_CANDIDATE = Integer.getInteger("magicdosa.eff.perCandidate", 12);
    static final int REPS = Integer.getInteger("magicdosa.eff.reps", 4);
    static final boolean REFERENCE = !Boolean.getBoolean("magicdosa.eff.no4x");
    /** Also the 1x search with common deals on ({@code -Dmagicdosa.eff.commonToo=false}: off only). */
    static final boolean COMMON_TOO = Boolean.parseBoolean(System.getProperty("magicdosa.eff.commonToo", "true"));

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        int code = 0;
        try {
            forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
            forge.model.FModel.initialize(null, null);
            int shard = args.length > 3 ? Integer.parseInt(args[3]) : 0;
            int shards = args.length > 4 ? Integer.parseInt(args[4]) : 1;
            run(Path.of(args[1]), args[2], shard, shards);
            System.out.println("network cache: " + magicdosa.agent.model.NetworkCache.totals());
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

    static final String ROOT_HEADER = String.join("\t", "deck", "log", "decision", "status", "search", "rep", "type",
        "turn", "candidates", "root_turn", "root_phase", "opp_mana", "opp_hand", "pool", "pool_instant",
        "pool_instant_names", "budget", "sims", "ms", "choice", "root_value", "idx", "n", "q");
    static final String SIM_HEADER = String.join("\t", "deck", "log", "decision", "search", "rep", "sim", "arm", "round",
        "index", "value", "steps", "created", "leaf", "failure", "us_copy", "us_deal", "us_path", "us_after", "us_net_tree",
        "us_net_leaf", "us_net_other", "net_calls", "opp_casts", "opp_acts", "opp_blocks", "opp_hidden", "hidden_left",
        "opp_hand_instant", "opp_hand", "opp_actions", "hidden_left_where", "opp_priority", "opp_lands", "hand_moves",
        "root_casts", "us_replay");

    static void run(Path list, String prefix, int shard, int shards) throws Exception {
        magicdosa.adapter.forge.CardKeys keys = magicdosa.adapter.forge.CardKeys.load();
        SearchConfig c1 = SearchConfig.fromSystemProperties(1).perCandidate(PER_CANDIDATE, 1);
        SearchConfig c4 = SearchConfig.fromSystemProperties(1).perCandidate(PER_CANDIDATE, 4);
        Path roots = Path.of(prefix + "-roots.tsv");
        Path sims = Path.of(prefix + "-sims.tsv");
        boolean h1 = !Files.exists(roots) || Files.size(roots) == 0;
        boolean h2 = !Files.exists(sims) || Files.size(sims) == 0;
        List<String> lines = Files.readAllLines(list, StandardCharsets.UTF_8);
        try (PrintWriter wr = new PrintWriter(Files.newBufferedWriter(roots, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND));
             PrintWriter ws = new PrintWriter(Files.newBufferedWriter(sims, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                 StandardOpenOption.APPEND))) {
            if (h1) {
                wr.println(ROOT_HEADER);
            }
            if (h2) {
                ws.println(SIM_HEADER);
            }
            for (int li = 0; li < lines.size(); li++) {
                if (li % shards != shard || lines.get(li).isBlank()) {
                    continue;
                }
                String[] f = lines.get(li).split("\t");
                long t0 = System.nanoTime();
                try {
                    replay(f[0], Path.of(f[1]), f[2], keys, c1, c4, wr, ws);
                } catch (Throwable t) {
                    for (String id : f[2].split(",")) {
                        wr.println(f[0] + "\t" + Path.of(f[1]).getFileName() + "\t" + id + "\tlog failed: "
                            + t.getClass().getSimpleName() + " " + String.valueOf(t.getMessage()).replace('\t', ' ').replace('\n', ' '));
                    }
                    wr.flush();
                    t.printStackTrace();
                }
                System.out.printf("%s %s: %.1f s%n", f[0], Path.of(f[1]).getFileName(), (System.nanoTime() - t0) / 1e9);
            }
        }
    }

    static void replay(String deck, Path file, String ids, magicdosa.adapter.forge.CardKeys keys, SearchConfig c1,
                       SearchConfig c4, PrintWriter wr, PrintWriter ws) throws Exception {
        List<LogRecord> records = GameRecord.read(file);
        LogHeader h = records.get(0).getHeader();
        Set<Long> rootIds = new TreeSet<>();
        for (String x : ids.split(",")) {
            rootIds.add(Long.parseLong(x.trim()));
        }
        int seat = h.getAgentSeats(0);
        ShadowGame.SEARCH_ONLY = rootIds;
        Hello hello = Hello.newBuilder().setGameId(h.getGameId()).setMatchId(h.getMatchId())
            .setGameNumber(h.getGameNumber()).setMode(h.getMode()).addAgentSeats(seat)
            .setProtocolVersion(Fingerprint.recordProtocol(h)).build();
        LiveShadow shadow = new LiveShadow(hello, seat, keys, new RandomPolicy(), c1);
        List<Object[]> stream = new ArrayList<>();
        for (LogRecord r : records) {
            switch (r.getRecordCase()) {
                case EVENT -> {
                    if (r.getEvent().getViewerSeat() == seat) {
                        stream.add(new Object[] {r.getEvent().getSeq(), 0, 0L, r});
                    }
                }
                case SNAPSHOT -> {
                    if (r.getSnapshot().getSeat() == seat) {
                        stream.add(new Object[] {r.getSnapshot().getSeq(), 1, 0L, r});
                    }
                }
                case DECISION -> {
                    if (r.getDecision().hasRequest() && r.getDecision().hasResponse() && r.getDecision().getRequest().getSeat() == seat) {
                        stream.add(new Object[] {r.getDecision().getRequest().getAppliedSeq(), 2,
                            r.getDecision().getRequest().getDecisionId(), r});
                    }
                }
                default -> { }
            }
        }
        stream.sort(Comparator.<Object[]>comparingLong(o -> (Long) o[0]).thenComparingInt(o -> (Integer) o[1])
            .thenComparingLong(o -> (Long) o[2]));
        Set<Long> left = new TreeSet<>(rootIds);
        for (Object[] o : stream) {
            if (left.isEmpty()) {
                break;
            }
            LogRecord r = (LogRecord) o[3];
            switch (r.getRecordCase()) {
                case EVENT -> shadow.event(r.getEvent());
                case SNAPSHOT -> shadow.snapshot(r.getSnapshot());
                case DECISION -> {
                    DecisionRequest q = r.getDecision().getRequest();
                    ShadowGame.FOLLOW = r.getDecision().getResponse();
                    ShadowGame.FOLLOW_OWN = null;
                    boolean root = left.remove(q.getDecisionId());
                    shadow.decide(q);
                    if (root) {
                        measure(deck, file, q, shadow, c1, c4, wr, ws);
                        wr.flush();
                        ws.flush();
                    }
                }
                default -> { }
            }
        }
        for (long id : left) {
            wr.println(deck + "\t" + file.getFileName() + "\t" + id + "\tnot reached (the replay ended before it)");
        }
        shadow.stopAndResult();
    }

    static void measure(String deck, Path file, DecisionRequest q, LiveShadow shadow, SearchConfig c1, SearchConfig c4,
                        PrintWriter wr, PrintWriter ws) throws Exception {
        String head = deck + "\t" + file.getFileName() + "\t" + q.getDecisionId() + "\t";
        DecisionResponse own = ShadowGame.FOLLOW_OWN;
        if (own == null || own.getDecisionId() != q.getDecisionId() || own.getStepsCount() == 0
                || !own.getSteps(0).getMethod().hasRan() || own.getSteps(0).getCandidateStatsCount() == 0) {
            wr.println(head + "not searched");
            return;
        }
        Object sg = BudgetRegret.field(shadow, "shadow");
        Object bridge = BudgetRegret.field(sg, "searchBridge");
        var g = (ForgeSearchGame) BudgetRegret.field(bridge, "justSearchedGame");
        long seq = (Long) BudgetRegret.field(bridge, "justSearchedSeq");
        if (g == null || seq != q.getAppliedSeq()) {
            wr.println(head + "not searched: no root game for this decision");
            return;
        }
        if (SWAP) {
            wr.println(head + swapCost(g));
            return;
        }
        long seed = q.getSeed() ^ ShadowGame.SEED_SALT;
        if (REFERENCE) {
            IsMcts.COMMON_DEALS = false;
            SearchProbe p = new SearchProbe();
            SearchProbe.ACTIVE = p; // root facts only (the 4x simulations are not written)
            long t = System.nanoTime();
            SearchResult r4;
            try {
                r4 = new IsMcts(c4).search(g, seed);
            } finally {
                SearchProbe.ACTIVE = null;
            }
            wr.println(head + row(q, g, p, "4x", 0, r4, (System.nanoTime() - t) / 1_000_000));
        }
        for (int rep = 0; rep < REPS; rep++) {
            long s = rep == 0 ? seed : seed ^ (0x5EEDL * (rep + 1)) * 0x9E3779B97F4A7C15L;
            for (boolean common : COMMON_TOO ? new boolean[] {false, true} : new boolean[] {false}) {
                IsMcts.COMMON_DEALS = common;
                SearchProbe p = new SearchProbe();
                SearchProbe.ACTIVE = p;
                long t = System.nanoTime();
                SearchResult r1;
                try {
                    r1 = new IsMcts(c1).search(g, s);
                } finally {
                    SearchProbe.ACTIVE = null;
                    IsMcts.COMMON_DEALS = false;
                }
                String name = common ? "1x-common" : "1x";
                wr.println(head + row(q, g, p, name, rep, r1, (System.nanoTime() - t) / 1_000_000));
                for (int i = 0; i < p.sims.size(); i++) {
                    ws.println(head + name + "\t" + rep + "\t" + i + "\t" + sim(g, p.sims.get(i)));
                }
            }
        }
    }

    static String row(DecisionRequest q, ForgeSearchGame g, SearchProbe p, String search, int rep, SearchResult r, long ms) {
        if (!r.searched() || r.steps.isEmpty()) {
            return "not searched: " + search + " " + String.valueOf(r).replace('\t', ' ');
        }
        BudgetRegret.Arms a = BudgetRegret.Arms.of(r.steps.get(0), g);
        return String.join("\t", "ok", search, String.valueOf(rep), q.getType().name().replace("DECISION_TYPE_", ""),
            String.valueOf(q.getObservation().getGame().getTurn()), String.valueOf(q.getCandidatesCount()),
            p.rootTurnOwner, p.rootPhase, String.valueOf(p.oppUntappedMana), String.valueOf(p.oppHandSize),
            String.valueOf(p.poolSize), String.valueOf(p.poolInstant), String.join("|", p.poolInstantNames),
            String.valueOf(r.budget), String.valueOf(p.sims.size()), String.valueOf(ms), String.valueOf(a.chosenIndex()),
            BudgetRegret.f(r.rootValue), a.join(i -> String.valueOf(a.idx()[i])), a.join(i -> String.valueOf(a.n()[i])),
            a.join(i -> Double.isNaN(a.q()[i]) ? "nan" : String.format("%.5f", a.q()[i])));
    }

    /**
     * {@code -Dmagicdosa.eff.swap=true} (no searches): on a copy of the root game, the cost of (a) swapping one card of
     * the other seat's hand with one of its library as the deal does (zone lists set again, nothing else), and (b) for each
     * distinct card of its unseen hand + library, "castable now": the card swapped into the hand, its possible abilities
     * with Forge's playability filter, and Forge AI's full cost check, then swapped back. Columns: status, opp_mana,
     * distinct, swap_us (mean of 200), check_us_total, check_us_per_card, castable, castable_names.
     */
    static final boolean SWAP = Boolean.getBoolean("magicdosa.eff.swap");

    static String swapCost(ForgeSearchGame g) throws Exception {
        forge.game.Game src = (forge.game.Game) BudgetRegret.field(g, "shadow");
        forge.game.Game copy = new GameCopier(src).withStack(true).makeCopy();
        forge.game.player.Player opp = copy.getRegisteredPlayers().get(1 - g.rootSeat());
        forge.game.zone.ZoneType H = forge.game.zone.ZoneType.Hand;
        forge.game.zone.ZoneType L = forge.game.zone.ZoneType.Library;
        List<forge.game.card.Card> hand = new ArrayList<>(opp.getCardsIn(H));
        List<forge.game.card.Card> lib = new ArrayList<>(opp.getCardsIn(L));
        int mana = 0;
        for (forge.game.card.Card c : opp.getCardsIn(forge.game.zone.ZoneType.Battlefield)) {
            mana += c.isUntapped() && !c.getManaAbilities().isEmpty() ? 1 : 0;
        }
        if (hand.isEmpty() || lib.isEmpty()) {
            return "ok\t" + mana + "\t0\t\t\t\t0\tempty hand or library";
        }
        // (a) swap hand[0] <-> library[i], as deal does (set the zone lists), 200 times, warm 20
        long swapNs = 0;
        for (int it = 0; it < 220; it++) {
            int i = it % lib.size();
            forge.game.card.Card h = hand.get(0);
            hand.set(0, lib.get(i));
            lib.set(i, h);
            long t = System.nanoTime();
            opp.getZone(H).setCards(hand);
            opp.getZone(L).setCards(lib);
            if (it >= 20) {
                swapNs += System.nanoTime() - t;
            }
        }
        // (b) castable now, per distinct card of the unseen pool (hand + library)
        java.util.Map<String, forge.game.card.Card> distinct = new java.util.LinkedHashMap<>();
        for (forge.game.card.Card c : hand) {
            distinct.putIfAbsent(c.getName(), c);
        }
        for (forge.game.card.Card c : lib) {
            distinct.putIfAbsent(c.getName(), c);
        }
        List<String> castable = new ArrayList<>();
        long checkNs = 0;
        for (int pass = 0; pass < 2; pass++) { // pass 0 warms up
            castable.clear();
            long t0 = System.nanoTime();
            for (forge.game.card.Card c : distinct.values()) {
                int li = lib.indexOf(c);
                forge.game.card.Card h = hand.get(0);
                if (li >= 0) { // swap it into the hand
                    hand.set(0, c);
                    lib.set(li, h);
                    opp.getZone(H).setCards(hand);
                    opp.getZone(L).setCards(lib);
                }
                boolean ok = false;
                for (forge.game.spellability.SpellAbility sa : c.getAllPossibleAbilities(opp, true)) {
                    if (sa.isLandAbility()) {
                        continue;
                    }
                    sa.setActivatingPlayer(opp);
                    if (forge.ai.ComputerUtilCost.canPayCost(sa, opp, false)) {
                        ok = true;
                        break;
                    }
                }
                if (ok) {
                    castable.add(c.getName());
                }
                if (li >= 0) { // and back
                    hand.set(0, h);
                    lib.set(li, c);
                    opp.getZone(H).setCards(hand);
                    opp.getZone(L).setCards(lib);
                }
            }
            checkNs = System.nanoTime() - t0;
        }
        return String.join("\t", "ok", String.valueOf(mana), String.valueOf(distinct.size()),
            String.valueOf(swapNs / 200 / 1000.0), String.valueOf(checkNs / 1000), String.valueOf(checkNs / 1000 / distinct.size()),
            String.valueOf(castable.size()), String.join("|", castable));
    }

    static String us(long a, long b) {
        return a == 0 || b == 0 ? "" : String.valueOf((b - a) / 1000);
    }

    static String sim(ForgeSearchGame g, SearchProbe.Sim s) {
        long exit = s.tExit != 0 ? s.tExit : s.tEnd;
        int arm = s.arm == null ? -2 : g.rootCandidate(s.arm);
        return String.join("\t", String.valueOf(arm), String.valueOf(s.round), String.valueOf(s.indexInRound),
            Double.isNaN(s.value) ? "nan" : String.format("%.5f", s.value), String.valueOf(s.treeSteps),
            String.valueOf(s.created), s.leafKind, s.failure == null ? "" : s.failure.replace('\t', ' ').replace('\n', ' '),
            us(s.tBegin, s.tCopied), us(s.tCopied, s.tDealt), us(s.tRoot != 0 ? s.tRoot : s.tPlay, exit),
            s.tExit != 0 && s.tEnd != 0 ? String.valueOf((s.tEnd - s.tExit) / 1000) : "0",
            String.valueOf(s.netTree / 1000), String.valueOf(s.netLeaf / 1000), String.valueOf(s.netOther / 1000),
            String.valueOf(s.netCalls), String.valueOf(s.oppCasts), String.valueOf(s.oppActivations),
            String.valueOf(s.oppBlocks), String.valueOf(s.oppHiddenActions), String.valueOf(s.hiddenLeft.size()),
            String.valueOf(s.oppHandInstant), String.join("|", s.oppHand), String.join("|", s.oppActions),
            String.join("|", s.hiddenLeft), String.valueOf(s.oppPriority), String.valueOf(s.oppLands),
            String.join("|", s.handMoves), String.join("|", s.rootCasts), us(s.tPlay, s.tRoot));
    }
}
