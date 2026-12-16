package magicdosa.agent.shadow;

import forge.game.Game;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.agent.model.LeafNetwork;
import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.IsMcts;
import magicdosa.agent.search.SearchConfig;
import magicdosa.agent.search.SearchGame;
import magicdosa.agent.search.SearchResult;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Measurement only (2026-12-17 user request): plays a copied position on to the end of the turn, every decision of the
 * root seat by a fresh search. The copy ("world") holds one deal of the cards the root seat cannot see, drawn as a
 * search draws one; each search inside it is rooted on what the root seat's session knows and deals those cards anew, so
 * it reads neither the world's nor the real game's hidden cards. The other seat is answered by the policy head. Nothing
 * here tells a search about a loop; {@code LoopScript.continues} only labels where the line stopped.
 */
final class PlayOn implements ForgeSearchGame.Line.Player {
    private final ForgeSearchGame.Line line = new ForgeSearchGame.Line(1);
    private final List<LogRecord> log = new ArrayList<>();
    private final int seat;
    private final CardKeys keys;
    private final SearchConfig config;
    private final int maxSearches;
    private final double maxSeconds;
    private final long began = cpu();
    private Game anchor;
    private final List<DecisionRecord> since = new ArrayList<>();
    private int anchorAt;
    private int searches;
    private int laps;
    private int policyAnswers;
    private int failed;
    private double depthSum;
    private int depthMax;
    private long sims;
    private double goDepth;
    private long goSims;
    private String last = "-";
    private int life;
    private final StringBuilder trace = new StringBuilder();

    private PlayOn(int seat, CardKeys keys, SearchConfig config, int maxSearches, double maxSeconds) {
        this.seat = seat;
        this.keys = keys;
        this.config = config;
        this.maxSearches = maxSearches;
        this.maxSeconds = maxSeconds;
        line.player = this;
        line.sink = log::add;
    }

    private static long cpu() {
        return ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean())
            .getProcessCpuTime();
    }

    /** One world, as a tab-separated row: result, laps, searches, depth mean and max, simulations, CPU s, why it stopped. */
    static String run(SearchGame root, int seat, CardKeys keys, SearchConfig config, long deal, int maxSearches, double maxSeconds) {
        PlayOn p = new PlayOn(seat, keys, config, maxSearches, maxSeconds);
        String end;
        try {
            var sim = root.determinize(new SplittableRandom(deal));
            ForgeSearchGame.LINE.set(p.line);
            sim.play(d -> SearchGame.Chooser.ROLLOUT);
            end = p.line.result == 1 ? "won" : p.line.result == 0 ? "lost" : p.line.stop ? "cap" : "turn over";
        } catch (RuntimeException e) {
            e.printStackTrace(System.out);
            end = "FAILED " + String.valueOf(e).replace('\n', ' ').replace('\t', ' ');
        } finally {
            ForgeSearchGame.LINE.remove();
        }
        return String.format(java.util.Locale.ROOT, "%s\t%d\t%d\t%.2f\t%d\t%d\t%.1f\t%s\t%d\t%d\t%d\t%s\t%.2f\t%d", end, p.laps, p.searches,
            p.sims == 0 ? 0 : p.depthSum / p.sims, p.depthMax, p.sims, (cpu() - p.began) / 1e9, p.last, p.life, p.policyAnswers,
            p.failed, p.trace, p.goSims == 0 ? 0 : p.goDepth / p.goSims, p.goSims);
    }

    @Override
    public List<Integer> answer(DecisionRequest asked, Game game, ForgeGameSession session) {
        life = asked.getObservation().getPlayers(1 - seat).getLife();
        if (asked.getSeat() != seat) {
            return null;
        }
        boolean priority = asked.getType() == DecisionType.DECISION_TYPE_PRIORITY;
        if (priority) {
            anchor = GameCopier.stackCopyable(game) ? ForgeSearchGame.anchorCopy(game) : null;
            anchorAt = log.size();
            since.clear();
        }
        List<Integer> out = choose(magicdosa.agent.search.CombatFeatures.attach(asked, game, session), game, session);
        if (out == null) {
            out = new magicdosa.agent.policy.NetworkPolicy(LeafNetwork.get(), "playon").decide(asked).getChosenList();
        }
        // kept here: the session logs a decision once its action is done, the searches inside the action come before
        since.add(DecisionRecord.newBuilder().setRequest(asked).setResponse(magicdosa.protocol.v1.DecisionResponse.newBuilder()
            .setDecisionId(asked.getDecisionId()).addAllChosen(out)).build());
        if (priority && asked.getObservation().getStackCount() == 0) {
            int go = magicdosa.agent.tools.LoopScript.continues(asked);
            boolean pass = out.size() == 1 && asked.getCandidates(out.get(0)).hasPass();
            last = (go < 0 ? "no loop arm" : pass ? "passed with the loop open" : "acted") + " " + asked.getObservation().getGame().getStep()
                .name().replace("STEP_", "");
            trace.append(go < 0 ? pass ? 'p' : 'a' : pass ? 'P' : out.contains(go) ? 'L' : 'A');
        }
        if (priority && out.size() == 1 && asked.getCandidates(out.get(0)).hasActivateAbility()) {
            long src = asked.getCandidates(out.get(0)).getActivateAbility().getSourceId();
            laps += asked.getObservation().getObjectsList().stream().anyMatch(o -> o.getId() == src
                && o.getZone() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD) ? 1 : 0;
        }
        line.stop |= searches >= maxSearches || (cpu() - began) / 1e9 > maxSeconds;
        return out;
    }

    private List<Integer> choose(DecisionRequest r, Game game, ForgeGameSession session) {
        if (ForgeSearchGame.nothingFits(r)) {
            return List.of();
        }
        if (ForgeSearchGame.forced(r)) {
            return List.of(0);
        }
        boolean own = ForgeSearchGame.rootWithoutAnchor(r);
        if (!own && !(ForgeSearchGame.INNER_ROOTS.contains(r.getType()) && anchor != null) || own && !GameCopier.stackCopyable(game)) {
            policyAnswers++;
            return null;
        }
        ForgeSearchGame.LINE.remove(); // the searches below play their own copies on this thread
        try {
            List<forge.deck.Deck> decks = new ArrayList<>();
            game.getMatch().getPlayers().forEach(p -> decks.add(p.getDeck()));
            ForgeSearchGame g = new ForgeSearchGame(game, session, r, keys, decks, new int[2], "playon", 1, own ? null : anchor())
                .withSettings(config).withNetworkLeaf(LeafNetwork.get());
            Map<String, double[]> arms = new java.util.LinkedHashMap<>(); // per root arm: simulations, tree steps, games won inside
            IsMcts.SIM_TRACE = t -> {
                double[] x = arms.computeIfAbsent(t.actions().get(0), k -> new double[3]);
                x[0]++;
                x[1] += t.actions().size();
                x[2] += t.value() == 1 ? 1 : 0;
            };
            SearchResult s = new IsMcts(config).search(g, r.getSeed() ^ ShadowGame.SEED_SALT, null, false, null, 1.0);
            IsMcts.SIM_TRACE = null;
            searches++;
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getStackCount() == 0 && s.searched()) {
                int go = magicdosa.agent.tools.LoopScript.continues(r);
                SearchResult.Step st = s.steps.get(0);
                StringBuilder b = new StringBuilder("arms\t" + searches + "\t" + r.getObservation().getPlayers(1 - seat).getLife());
                for (int i = 0; i < st.actions().size(); i++) {
                    int c = g.rootCandidate(st.actions().get(i));
                    double[] x = arms.get(st.actions().get(i));
                    if (x != null) {
                        b.append(String.format(java.util.Locale.ROOT, "\t%s%s n=%d q=%.4f prior=%.2f depth=%.1f won=%d", i == st.chosen() ? "*" : "",
                            c == go ? "LOOP" : c >= 0 && r.getCandidates(c).hasPass() ? "pass" : "other", st.visits()[i], st.mean()[i],
                            st.logits() == null ? 0 : Math.exp(st.logits()[i]), x[1] / x[0], (int) x[2]));
                        if (c == go) {
                            goDepth += x[1];
                            goSims += (long) x[0];
                        }
                    }
                }
                System.out.println(b);
            }
            if (!s.searched()) {
                failed++;
                System.out.println("playon: search failed " + r.getType() + " " + s.failureKind() + "; " + s + " | " + com.google.protobuf.TextFormat.shortDebugString(r.getContext()) + " | " + r.getCandidatesList().stream().map(com.google.protobuf.TextFormat::shortDebugString).toList() + " replay " + anchor().replay().stream().map(d -> d.getRequest().getType() + ":" + d.getResponse().getChosenList()).toList());
                return null;
            }
            depthSum += s.depthMean * s.determinizations;
            sims += s.determinizations;
            depthMax = Math.max(depthMax, s.depthMax);
            return chosen(r, g, s);
        } finally {
            ForgeSearchGame.LINE.set(line);
        }
    }

    /** The answer's candidates, the rest of a selection the tree did not reach filled as ShadowSearchBridge does. */
    private static List<Integer> chosen(DecisionRequest r, ForgeSearchGame g, SearchResult s) {
        List<Integer> out = new ArrayList<>();
        for (SearchResult.Step st : s.steps) {
            int i = g.rootCandidate(st.actions().get(st.chosen()));
            if (i < 0) {
                return out;
            }
            out.add(i);
        }
        List<Integer> rest = new ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (!out.contains(i)) {
                rest.add(i);
            }
        }
        while (!ForgeSearchGame.mayStop(r, out) && out.size() < r.getConstraints().getMax()) {
            List<Integer> fit = ForgeSearchGame.fits(r, rest, out);
            if (fit.isEmpty()) {
                break;
            }
            out.add(fit.get(0));
            rest.remove(fit.get(0));
        }
        return out;
    }

    /** The root seat's last priority and what both seats did since, from the world's own log as that seat sees it. */
    private ForgeSearchGame.Anchor anchor() {
        List<Event> others = new ArrayList<>();
        List<Event> own = new ArrayList<>();
        for (LogRecord x : log.subList(anchorAt, log.size())) {
            if (!x.hasEvent() || x.getEvent().getViewerSeat() != seat) {
                continue;
            }
            Event e = x.getEvent();
            long by = switch (e.getBodyCase()) {
                case PASS_PRIORITY -> e.getPassPriority().getSeat();
                case CAST_SPELL -> e.getCastSpell().getSeat();
                case ACTIVATE_ABILITY -> e.getActivateAbility().getSeat();
                case ACTIVATE_MANA_ABILITY -> e.getActivateManaAbility().getSeat();
                case PLAY_LAND -> e.getPlayLand().getSeat();
                default -> -1;
            };
            if (by >= 0 && by != seat) {
                others.add(e);
            } else if (by == seat && (e.hasCastSpell() || e.hasActivateAbility())) {
                own.add(e);
            }
        }
        return new ForgeSearchGame.Anchor(anchor, List.copyOf(since), Map.of(), others, own, ForgeSearchGame.OtherRecord.NONE);
    }
}
