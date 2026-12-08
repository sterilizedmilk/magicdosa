package magicdosa.agent.tools;

import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.model.Evaluator;
import magicdosa.agent.model.OnnxEvaluator;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Samwise loop diagnosis (2026-12-08, measurement only): reads the agent seat's recorded requests (as agent-core encoded
 * them: CombatFeatures.asEncoded adds the derived inputs the answer recorded) at which the loop
 * was assembled ({@link DeckMetrics#pieces}) and asks the leaf network about them, with no game replay.
 * <ul>
 * <li>Policy head (what the turn playout plays, its most probable candidate) at each loop step: an outlet activation
 * while a Familiar is on the battlefield ("sac"), the sacrifice choice when a Familiar is offered ("pick"), and the
 * Familiar's return ("return").</li>
 * <li>Value head after k loop iterations (H2): the same request with the opponent's life lowered by k (not below 1) and
 * the seat's raised by k, which is what k iterations change on the board (Viscera Seer's scry and Carrion Feeder's
 * counters left out), at the "sac" requests with an empty stack; the derived inputs that read life recomputed
 * ({@link #withLives}).</li>
 * </ul>
 * Usage (from forge-gui): LoopProbe model.onnx [--cards res/cardsfolder] [--cases] log dir or file...
 */
public final class LoopProbe {
    private LoopProbe() {
    }

    static final int[] KS = {1, 2, 5, 10, 99};

    enum Step { SAC, PICK, RETURN }

    static String abilityName(Candidate c, BehaviorMetrics.Types types) {
        if (!c.hasActivateAbility() || !c.getActivateAbility().getAbility().hasPrinted()) {
            return null;
        }
        return types.name(c.getActivateAbility().getAbility().getPrinted().getOracleId());
    }

    static boolean outlet(String n) {
        return n != null && (DeckMetrics.FREE_OUTLETS.contains(n) || DeckMetrics.YAWGMOTH.equals(n));
    }

    public static void main(String[] args) throws Exception {
        Path model = Path.of(args[0]);
        Path cards = Path.of("res/cardsfolder");
        boolean cases = false;
        List<Path> inputs = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--cards" -> cards = Path.of(args[++i]);
                case "--cases" -> cases = true;
                default -> inputs.add(Path.of(args[i]));
            }
        }
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(cards);
        int[] steps = new int[3];
        int[] argmaxLoop = new int[3];
        int[] chosenLoop = new int[3];
        double[] loopPrior = new double[3];
        int h2n = 0;
        double[] dv = new double[KS.length];
        int[] rises = new int[KS.length];
        double v0sum = 0;
        int lethalBetter = 0;
        try (OnnxEvaluator net = new OnnxEvaluator(model, new Encoder(Vocab.load()))) {
            for (Path in : inputs) {
                List<Path> files;
                try (Stream<Path> s = Files.isDirectory(in) ? Files.walk(in) : Stream.of(in)) {
                    files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
                }
                for (Path f : files) {
                    List<LogRecord> records = LogText.read(f);
                    LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst()
                        .orElse(null);
                    if (h == null) {
                        continue;
                    }
                    for (int seat : h.getAgentSeatsList()) {
                        control(net, records, seat, f, h);
                        String deck = h.getPlayersList().stream().filter(p -> p.getSeat() == seat)
                            .map(p -> p.getDeckName()).findFirst().orElse("");
                        if (!DeckMetrics.yawgmoth(deck)) {
                            continue;
                        }
                        for (LogRecord r : records) {
                            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat) {
                                continue;
                            }
                            DecisionRequest q = magicdosa.agent.search.CombatFeatures.asEncoded(r.getDecision().getRequest(), r.getDecision().getResponse());
                            Observation obs = q.getObservation();
                            h1(q, seat, types, f);
                            if (!DeckMetrics.pieces(obs, seat, types).assembled()) {
                                continue;
                            }
                            boolean familiarOut = obs.getObjectsList().stream().anyMatch(o -> o.getZone() == Zone.ZONE_BATTLEFIELD
                                && o.getControllerSeat() == seat && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types)));
                            List<Integer> loopIdx = new ArrayList<>();
                            Step step = null;
                            if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                                for (int i = 0; i < q.getCandidatesCount(); i++) {
                                    if (DeckMetrics.FAMILIAR.equals(abilityName(q.getCandidates(i), types))) {
                                        loopIdx.add(i);
                                    }
                                }
                                if (!loopIdx.isEmpty()) {
                                    step = Step.RETURN;
                                } else if (familiarOut) {
                                    for (int i = 0; i < q.getCandidatesCount(); i++) {
                                        if (outlet(abilityName(q.getCandidates(i), types))) {
                                            loopIdx.add(i);
                                        }
                                    }
                                    step = loopIdx.isEmpty() ? null : Step.SAC;
                                }
                            } else if (q.getType() == DecisionType.DECISION_TYPE_CHOOSE_CARDS
                                && q.getContext().getEnginePrompt().contains("CostSacrifice")) {
                                for (int i = 0; i < q.getCandidatesCount(); i++) {
                                    long id = q.getCandidates(i).getCardId();
                                    boolean fam = obs.getObjectsList().stream().anyMatch(o -> o.getId() == id
                                        && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types)));
                                    if (fam) {
                                        loopIdx.add(i);
                                    }
                                }
                                step = loopIdx.isEmpty() ? null : Step.PICK;
                            }
                            if (step == null) {
                                continue;
                            }
                            Evaluator.Evaluation e = net.evaluate(q);
                            int best = 0;
                            double loopP = 0;
                            for (int i = 0; i < e.priors().length; i++) {
                                if (e.priors()[i] > e.priors()[best]) {
                                    best = i;
                                }
                                if (loopIdx.contains(i)) {
                                    loopP += e.priors()[i];
                                }
                            }
                            int si = step.ordinal();
                            steps[si]++;
                            loopPrior[si] += loopP;
                            if (loopIdx.contains(best)) {
                                argmaxLoop[si]++;
                            }
                            boolean chosen = r.getDecision().getAppliedList().stream().anyMatch(loopIdx::contains);
                            if (chosen) {
                                chosenLoop[si]++;
                            }
                            String where = f.getFileName() + " turn " + obs.getGame().getTurn() + " D" + q.getDecisionId();
                            if (step == Step.SAC && obs.getStackCount() == 0) {
                                int opp = 1 - seat;
                                int oppLife = obs.getPlayers(opp).getLife();
                                int ownLife = obs.getPlayers(seat).getLife();
                                double v0 = e.value();
                                v0sum += v0;
                                h2n++;
                                StringBuilder line = new StringBuilder(String.format(Locale.ROOT,
                                    "H2 %s opp %d own %d V0 %.3f", where, oppLife, ownLife, v0));
                                for (int k = 0; k < KS.length; ++k) {
                                    int d = Math.min(KS[k], oppLife - 1);
                                    double v = net.evaluate(withLives(q, ownLife + d, oppLife - d)).value();
                                    dv[k] += v - v0;
                                    if (v > v0 + 0.02) {
                                        rises[k]++;
                                    }
                                    if (KS[k] == 99 && v > v0 + 0.1) {
                                        lethalBetter++;
                                    }
                                    line.append(String.format(Locale.ROOT, " k%d %.3f", KS[k] == 99 ? d : KS[k], v));
                                }
                                if (cases) {
                                    System.out.println(line);
                                }
                            }
                            if (cases) {
                                System.out.println(String.format(Locale.ROOT, "%s %s %s prior(loop) %.3f argmax %s chosen %s",
                                    step, where, obs.getStackCount() == 0 ? "empty stack" : "stack " + obs.getStackCount(),
                                    loopP, loopIdx.contains(best) ? "loop" : describe(q.getCandidates(best), types), chosen));
                            }
                        }
                    }
                }
            }
        }
        System.out.println("| step | requests | policy head picks the loop action | prior on loop action (mean) | recorded answer took it |");
        System.out.println("| --- | --- | --- | --- | --- |");
        for (Step s : Step.values()) {
            int i = s.ordinal();
            System.out.println(String.format(Locale.ROOT, "| %s | %d | %s | %.3f | %s |", s, steps[i],
                BehaviorMetrics.share(argmaxLoop[i], steps[i]), steps[i] == 0 ? 0 : loopPrior[i] / steps[i],
                BehaviorMetrics.share(chosenLoop[i], steps[i])));
        }
        System.out.println();
        System.out.println(String.format(Locale.ROOT, "H2: %d SAC requests with an empty stack, mean V0 %.3f", h2n,
            h2n == 0 ? 0 : v0sum / h2n));
        System.out.println("| iterations k | mean V(k) - V(0) | V rose by > 0.02 |");
        System.out.println("| --- | --- | --- |");
        for (int k = 0; k < KS.length; k++) {
            System.out.println(String.format(Locale.ROOT, "| %s | %+.4f | %s |", KS[k] == 99 ? "to opp life 1" : KS[k],
                h2n == 0 ? 0 : dv[k] / h2n, BehaviorMetrics.share(rises[k], h2n)));
        }
        System.out.println("opp at 1 life raised V by > 0.1 in " + BehaviorMetrics.share(lethalBetter, h2n));
        System.out.println();
        System.out.println(String.format(Locale.ROOT, "H1: Familiar in graveyard with a Food: %d requests, return offered %d;"
            + " Familiar and a free outlet on the battlefield: %d, outlet offered %d; creature sacrifice choice with Familiar"
            + " out: %d, Familiar offered %d", H1[0], H1[1], H1[2], H1[3], H1[4], H1[5]));
        H1_MISSING.forEach(m -> System.out.println("  " + m));
        printControl();
    }

    // H1: every PRIORITY request of a Yawgmoth agent seat where a loop action should be legal, and whether it was offered
    static final int[] H1 = new int[6];   // return due, return offered, outlet due, outlet offered, sac pick due, Familiar offered
    static final List<String> H1_MISSING = new ArrayList<>();

    static void h1(DecisionRequest q, int seat, BehaviorMetrics.Types types, Path f) {
        Observation obs = q.getObservation();
        if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
            boolean famGrave = false;
            boolean food = false;
            boolean famOut = false;
            List<String> outlets = new ArrayList<>();
            for (GameObject o : obs.getObjectsList()) {
                String n = DeckMetrics.name(o, types);
                boolean mine = o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat;
                famGrave |= o.getZone() == Zone.ZONE_GRAVEYARD && o.getOwnerSeat() == seat && DeckMetrics.FAMILIAR.equals(n);
                famOut |= mine && DeckMetrics.FAMILIAR.equals(n);
                food |= mine && ("Food".equals(n) || o.getCharacteristics().getTypesList().contains("Food"));
                if (mine && n != null && DeckMetrics.FREE_OUTLETS.contains(n)) {
                    outlets.add(n);
                }
            }
            boolean ret = false;
            boolean out = false;
            for (Candidate c : q.getCandidatesList()) {
                String n = abilityName(c, types);
                ret |= DeckMetrics.FAMILIAR.equals(n);
                out |= n != null && DeckMetrics.FREE_OUTLETS.contains(n);
            }
            String where = f.getFileName() + " turn " + obs.getGame().getTurn() + " D" + q.getDecisionId();
            if (famGrave && food) {
                H1[0]++;
                if (ret) {
                    H1[1]++;
                } else if (H1_MISSING.size() < 20) {
                    H1_MISSING.add("return not offered: " + where);
                }
            }
            if (!outlets.isEmpty() && famOut) {
                H1[2]++;
                if (out) {
                    H1[3]++;
                } else if (H1_MISSING.size() < 20) {
                    H1_MISSING.add("outlet not offered: " + where + " " + outlets);
                }
            }
        } else if (q.getType() == DecisionType.DECISION_TYPE_CHOOSE_CARDS
            && q.getContext().getEnginePrompt().contains("CostSacrifice")) {
            boolean creaturesOffered = q.getCandidatesList().stream().anyMatch(c -> obs.getObjectsList().stream()
                .anyMatch(o -> o.getId() == c.getCardId() && o.getCharacteristics().getTypesList().contains("Creature")));
            boolean famOut = obs.getObjectsList().stream().anyMatch(o -> o.getZone() == Zone.ZONE_BATTLEFIELD
                && o.getControllerSeat() == seat && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types)));
            if (creaturesOffered && famOut) {
                H1[4]++;
                boolean fam = q.getCandidatesList().stream().anyMatch(c -> obs.getObjectsList().stream()
                    .anyMatch(o -> o.getId() == c.getCardId() && DeckMetrics.FAMILIAR.equals(DeckMetrics.name(o, types))));
                if (fam) {
                    H1[5]++;
                } else if (H1_MISSING.size() < 20) {
                    H1_MISSING.add("Familiar not offered as a sacrifice: " + f.getFileName() + " D" + q.getDecisionId());
                }
            }
        }
    }

    // control (any deck): every 5th PRIORITY request of the agent seat with an empty stack and both players above 2
    // life, valued as recorded, with the opponent's life set to 1, and with the seat's own life set to 1
    static int controlN;
    static double controlOpp;
    static double controlOwn;
    static int controlOppUp;
    static int controlOwnDown;
    static final java.util.Map<String, double[]> CONTROL_BY_DECK = new java.util.TreeMap<>();

    static void control(Evaluator net, List<LogRecord> records, int seat, Path f, LogHeader h) {
        String deck = h.getPlayersList().stream().filter(p -> p.getSeat() == seat).map(p -> p.getDeckName()).findFirst()
            .orElse("?");
        int k = 0;
        var over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst().orElse(null);
        if (over == null) {
            return;
        }
        double y = over.hasWinnerSeat() && over.getWinnerSeat() == seat ? 1 : over.hasWinnerSeat() ? 0 : 0.5;
        for (LogRecord r : records) {
            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat
                || r.getDecision().getRequest().getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                continue;
            }
            DecisionRequest q = magicdosa.agent.search.CombatFeatures.asEncoded(r.getDecision().getRequest(), r.getDecision().getResponse());
            Observation obs = q.getObservation();
            if (obs.getStackCount() > 0 || obs.getPlayersCount() < 2 || obs.getPlayers(0).getLife() <= 2
                || obs.getPlayers(1).getLife() <= 2 || k++ % 5 != 0) {
                continue;
            }
            int opp = 1 - seat;
            double v0 = net.evaluate(q).value();
            double vOpp = net.evaluate(withLives(q, obs.getPlayers(seat).getLife(), 1)).value();
            double vOwn = net.evaluate(withLives(q, 1, obs.getPlayers(opp).getLife())).value();
            double[] d = CONTROL_BY_DECK.computeIfAbsent(deck, x -> new double[15]);
            double x = obs.getPlayers(seat).getLife() - obs.getPlayers(opp).getLife();
            d[5] += x;
            d[6] += v0;
            d[7] += x * x;
            d[8] += v0 * v0;
            d[9] += x * v0;
            d[10] += y;
            d[11] += y * y;
            d[12] += x * y;
            d[13] += v0 * y;
            d[0]++;
            d[1] += vOpp - v0;
            d[2] += vOwn - v0;
            d[3] += vOpp - v0 > 0.1 ? 1 : 0;
            d[4] += vOwn - v0 < -0.1 ? 1 : 0;
        }
    }

    static void printControl() {
        System.out.println();
        System.out.println("Control: empty-stack PRIORITY requests (every 5th, both lives > 2), life set to 1");
        System.out.println("| agent deck | requests | mean dV opp at 1 | dV > +0.1 | mean dV own at 1 | dV < -0.1 | corr(V, own - opp life) as recorded | corr(result, life diff) | corr(V, result) |");
        System.out.println("| --- | --- | --- | --- | --- | --- | --- | --- | --- |");
        CONTROL_BY_DECK.forEach((deck, d) -> {
            double n = d[0];
            double cov = d[9] / n - d[5] / n * d[6] / n;
            double corr = cov / Math.sqrt((d[7] / n - Math.pow(d[5] / n, 2)) * (d[8] / n - Math.pow(d[6] / n, 2)));
            double vx = d[7] / n - Math.pow(d[5] / n, 2);
            double vv = d[8] / n - Math.pow(d[6] / n, 2);
            double vy = d[11] / n - Math.pow(d[10] / n, 2);
            double cxy = (d[12] / n - d[5] / n * d[10] / n) / Math.sqrt(vx * vy);
            double cvy = (d[13] / n - d[6] / n * d[10] / n) / Math.sqrt(vv * vy);
            System.out.println(String.format(Locale.ROOT, "| %s | %d | %+.3f | %s | %+.3f | %s | %+.2f | %+.2f | %+.2f |",
                deck, (int) n, d[1] / n, BehaviorMetrics.share((int) d[3], (int) n), d[2] / n,
                BehaviorMetrics.share((int) d[4], (int) n), corr, cxy, cvy));
        });
    }

    /**
     * The request with the deciding seat's life and its opponent's set, the derived inputs that read life recomputed as
     * agent-core would (net-capacity-1208 correction: encoder 11 reads life mainly through the reach margins): the
     * defender life of DerivedInputs.my_reach (the opponent) and opponent_reach (the seat), their lethal flags, and the
     * combat summary's defender lives.
     */
    static DecisionRequest withLives(DecisionRequest q, int ownLife, int oppLife) {
        int seat = q.getSeat();
        int opp = 1 - seat;
        Observation.Builder b = q.getObservation().toBuilder();
        b.setPlayers(seat, b.getPlayers(seat).toBuilder().setLife(ownLife));
        b.setPlayers(opp, b.getPlayers(opp).toBuilder().setLife(oppLife));
        if (b.hasDerivedInputs()) {
            var d = b.getDerivedInputsBuilder();
            if (d.hasMyReach()) {
                var r = d.getMyReachBuilder();
                r.setDefenderLife(oppLife).setLethalConfirmed(r.getTotalMin() >= oppLife).setLethalPossible(r.getTotalMax() >= oppLife);
            }
            if (d.hasOpponentReach()) {
                var r = d.getOpponentReachBuilder();
                r.setDefenderLife(ownLife).setLethalConfirmed(r.getTotalMin() >= ownLife).setLethalPossible(r.getTotalMax() >= ownLife);
            }
        }
        if (b.hasCombatSummary()) {
            var c = b.getCombatSummaryBuilder();
            if (c.hasMyAttack()) {
                c.getMyAttackBuilder().setDefenderLife(oppLife);
            }
            if (c.hasOpponentAttack()) {
                c.getOpponentAttackBuilder().setDefenderLife(ownLife);
            }
        }
        return q.toBuilder().setObservation(b).build();
    }

    static String describe(Candidate c, BehaviorMetrics.Types types) {
        if (c.hasPass()) {
            return "pass";
        }
        String n = abilityName(c, types);
        if (n != null) {
            return "activate " + n;
        }
        return c.getActionCase().name().toLowerCase(Locale.ROOT);
    }
}
