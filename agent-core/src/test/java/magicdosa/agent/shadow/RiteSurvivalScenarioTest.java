package magicdosa.agent.shadow;

import magicdosa.agent.search.SearchConfig;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Step;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-05 question (after the self-targeted burn report): can the search survive Hidetsugu's Second Rite by changing
 * its own life total in response? The other seat casts the Rite (Forge's own card script: 10 damage if the target player
 * has exactly 10 life) at seat 0, which has 10 life; with the Rite on the stack seat 0 has priority and the search
 * decides. Observation only: each case prints what the engine offers at the root, what Gumbel 1x picks, the root's
 * visits and values per arm and whether simulations ended the game, and asserts only what the engine and the search
 * must do (the self-target is offered, the root is searched, a loss is scored as a terminal); what the search picks is
 * reported in docs/search.md ("Hidetsugu's Second Rite").
 *
 * <p>Settings: config B (the policy prior with the 0.2 uniform mix, the C6-e11 leaf model) where the model file is
 * there ({@code -Dmagicdosa.test.riteModel}, default E:/magicdosa-runs/f4-value/e11/C6-e11.onnx), and the setting
 * without a model (uniform prior, Forge's leaf) always.
 */
class RiteSurvivalScenarioTest {

    static final String RITE = "Hidetsugu's Second Rite";
    static final Path MODEL = Path.of(System.getProperty("magicdosa.test.riteModel",
        "E:/magicdosa-runs/f4-value/e11/C6-e11.onnx"));

    /** What one case found. */
    record Found(String setting, String rootCandidates, String rootArms, String pick, boolean selfTargetOffered,
                 boolean lifeChangeOffered, int gameOverSims, int simulations, boolean seat0Lost, int seat0LifeAfter,
                 boolean ritesRoot, String counts) {
        String line() {
            return setting + ": root " + rootCandidates + "\n  arms " + rootArms + "\n  pick " + pick
                + " | self-target offered " + selfTargetOffered + " | life change offered " + lifeChangeOffered
                + " | game-over sims " + gameOverSims + "/" + simulations + " | seat 0 lost " + seat0Lost
                + " (life after " + seat0LifeAfter + ")";
        }
    }

    /** Scryfall's oracle_id of the Rite (api.scryfall.com, 2026-12-05). */
    static final String RITE_ORACLE_ID = "749683c9-8cc0-4e8e-8d90-adda5e5f4e93";

    /**
     * The Rite is in none of our decks, so the adapter's card table (oracle-ids.tsv, built from the deck files) does not
     * have it. The test adds its row to this JVM's table, test-only (the table and the vocabulary stay as they are: the
     * leaf model sees the Rite as an unknown card, as it would in a real game against it).
     */
    static synchronized void addRiteToTheCardTable() throws ReflectiveOperationException {
        magicdosa.adapter.forge.CardKeys k = Scenario.keys();
        if (!k.oracleIdByName(RITE).isEmpty()) {
            return;
        }
        java.lang.reflect.Field f = magicdosa.adapter.forge.CardKeys.class.getDeclaredField("cards");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> cards = (Map<String, Object>) f.get(k);
        Class<?> row = java.util.Arrays.stream(magicdosa.adapter.forge.CardKeys.class.getDeclaredClasses())
            .filter(c -> c.getSimpleName().equals("Row")).findFirst().orElseThrow();
        var make = row.getDeclaredConstructor(String.class, List.class);
        make.setAccessible(true);
        cards.put(RITE, make.newInstance(RITE_ORACLE_ID, List.of(RITE)));
    }

    /** Seat 0 at {@code life} on the other seat's turn 5; {@code seat0} adds seat 0's cards. */
    private static Scenario rite(String name, int life, Consumer<Scenario.Seat> seat0) throws Exception {
        addRiteToTheCardTable();
        Scenario s = new Scenario(name, 5, 1);
        Scenario.Seat me = s.seat(0);
        me.deck("Mountain", 20).deck("Fiery Islet", 4).deck("Lightning Bolt", 12).deck("Lava Dart", 8)
            .deck("Mutagenic Growth", 8).deck("Monastery Swiftspear", 8)
            .library("Mountain", "Lightning Bolt", "Mountain", "Mountain");
        seat0.accept(me);
        me.life = life;
        s.seat(1).deck("Mountain", 40).deck(RITE, 20)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand(RITE)
            .battlefield("Mountain", "Mountain", "Mountain", "Mountain");
        // seat 1: casts the Rite at seat 0 in its first main phase, then passes; the rest (its mana) is Forge AI's
        boolean[] cast = {false};
        s.seat1Script = r -> {
            Observation o = r.getObservation();
            int pick = -1;
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                boolean main = o.getGame().getStep() == Step.STEP_MAIN1 && o.getStackCount() == 0;
                for (int i = 0; i < r.getCandidatesCount() && pick < 0 && main && !cast[0]; i++) {
                    Candidate c = r.getCandidates(i);
                    if (c.hasCastSpell() && RITE.equals(name(o, c.getCastSpell().getCardId()))) {
                        pick = i;
                        cast[0] = true;
                    }
                }
                for (int i = 0; i < r.getCandidatesCount() && pick < 0 && main && !cast[0]; i++) {
                    if (r.getCandidates(i).hasActivateAbility() && r.getCandidates(i).getActivateAbility().getManaAbility()) {
                        pick = i; // where the cast is offered once the mana is in the pool
                    }
                }
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            } else if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    var t = r.getCandidates(i).getTarget();
                    if (t.hasPlayerSeat() && t.getPlayerSeat() == 0) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        // seat 0: passes until the Rite is on the stack, then the search answers everything (its root and what follows)
        s.script = r -> {
            if (r.getType() != DecisionType.DECISION_TYPE_PRIORITY || riteOnStack(r.getObservation())) {
                return null;
            }
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getCandidates(i).hasPass()) {
                    return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId())
                        .addChosen(i).build();
                }
            }
            return null;
        };
        return s;
    }

    static boolean riteOnStack(Observation o) {
        return o.getStackList().stream().anyMatch(x -> x.getControllerSeat() == 1 || RITE.equals(name(o, x.getId())));
    }

    static String name(Observation o, long id) {
        return o.getObjectsList().stream().filter(g -> g.getId() == id).map(g -> g.getCharacteristics().getName())
            .findFirst().orElse("#" + id);
    }

    /** A candidate in words, as the root seat sees it. */
    static String describe(DecisionRequest r, Candidate c) {
        Observation o = r.getObservation();
        if (c.hasPass()) {
            return "pass";
        }
        if (c.hasCastSpell()) {
            return "cast " + name(o, c.getCastSpell().getCardId());
        }
        if (c.hasActivateAbility()) {
            return (c.getActivateAbility().getManaAbility() ? "mana " : "activate ")
                + name(o, c.getActivateAbility().getSourceId());
        }
        if (c.hasPlayLand()) {
            return "land " + name(o, c.getPlayLand().getCardId());
        }
        if (c.hasTarget()) {
            return c.getTarget().hasPlayerSeat() ? "target seat " + c.getTarget().getPlayerSeat()
                : "target " + name(o, c.getTarget().getEntityId());
        }
        if (c.hasOption()) {
            return "option " + c.getOption().getLabel();
        }
        if (c.hasPayLife()) {
            return "pay life";
        }
        if (c.hasManaSource()) {
            return "source " + c.getManaSource().getSourceIdsList().stream().map(i -> name(o, i)).toList()
                + (c.getManaSource().getLife() > 0 ? " (life " + c.getManaSource().getLife() + ")" : "");
        }
        return c.getActionCase().name().toLowerCase();
    }

    /** The decisions seat 0's search answered, each with its root arms: "type: arm N=.. Q=.. p=.. -> pick". */
    static List<String> searched(Scenario s) {
        Map<Long, DecisionResponse> byId = new TreeMap<>();
        synchronized (s.responses) {
            s.responses.forEach(x -> byId.put(x.getDecisionId(), x));
        }
        List<String> out = new ArrayList<>();
        synchronized (s.requests) {
            for (DecisionRequest r : s.requests) {
                DecisionResponse x = byId.get(r.getDecisionId());
                if (x == null || x.getStepsCount() == 0 || x.getSteps(0).getCandidateStatsCount() == 0) {
                    continue;
                }
                if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && !riteOnStack(r.getObservation())) {
                    continue; // a scripted pass before the Rite
                }
                out.add(r.getType().name().replace("DECISION_TYPE_", "") + " " + arms(r, x) + " -> "
                    + x.getChosenList().stream().map(i -> describe(r, r.getCandidates(i))).toList());
            }
        }
        return out;
    }

    static String arms(DecisionRequest r, DecisionResponse x) {
        var st = x.getSteps(0);
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < st.getCandidatesCount(); i++) {
            var sc = st.getCandidates(i);
            String what = sc.hasDone() ? "done" : describe(r, r.getCandidates(sc.getIndex()));
            var cs = st.getCandidateStats(i);
            b.append(i == 0 ? "" : "; ").append(what).append(" N=").append(cs.getVisits());
            if (cs.hasMeanValue()) {
                b.append(String.format(" Q=%.3f", cs.getMeanValue()));
            }
            if (cs.hasPrior()) {
                b.append(String.format(" p=%.2f", cs.getPrior()));
            }
        }
        return b.append(']').toString();
    }

    /** Plays the case with config B (model) or without a model and reports what it found. */
    static Found play(String name, int life, Consumer<Scenario.Seat> seat0, boolean model) throws Exception {
        return play(name, life, seat0, model, null);
    }

    /** {@code mix}: the root prior's uniform share with config B (null: the default, 0.2). */
    static Found play(String name, int life, Consumer<Scenario.Seat> seat0, boolean model, String mix) throws Exception {
        Scenario s = rite(name + (model ? "-B" : "-none"), life, seat0);
        if (mix != null) {
            System.setProperty("magicdosa.search.priorMix", mix);
        }
        if (model) {
            System.setProperty("magicdosa.search.prior", "policy");
            magicdosa.agent.model.LeafNetwork.use(new magicdosa.agent.model.OnnxEvaluator(MODEL,
                new magicdosa.agent.encoder.Encoder(magicdosa.agent.encoder.Vocab.load())), MODEL.getFileName().toString());
        }
        try {
            s.search = SearchConfig.fromSystemProperties(1).perCandidate(12, 1);
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            DecisionRequest root = null;
            DecisionResponse rootAnswer = null;
            synchronized (s.requests) {
                for (DecisionRequest q : s.requests) {
                    if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY && riteOnStack(q.getObservation())) {
                        root = q;
                        break;
                    }
                }
            }
            String rootCandidates = "none";
            String rootArms = "none";
            String pick = "none";
            boolean self = false;
            boolean change = false;
            if (root != null) {
                DecisionRequest q = root;
                rootCandidates = q.getCandidatesList().stream().map(c -> describe(q, c)).toList().toString();
                synchronized (s.responses) {
                    rootAnswer = s.responses.stream().filter(x -> x.getDecisionId() == q.getDecisionId()).findFirst()
                        .orElse(null);
                }
                if (rootAnswer != null && rootAnswer.getStepsCount() > 0) {
                    rootArms = arms(q, rootAnswer);
                    pick = rootAnswer.getChosenList().stream().map(i -> describe(q, q.getCandidates(i))).toList().toString();
                }
                change = q.getCandidatesList().stream().anyMatch(c -> !c.hasPass());
            }
            // the self-target: a TARGET request of seat 0's that offers seat 0 itself
            synchronized (s.requests) {
                self = s.requests.stream().anyMatch(q -> q.getType() == DecisionType.DECISION_TYPE_TARGET
                    && q.getCandidatesList().stream().anyMatch(c -> c.hasTarget() && c.getTarget().hasPlayerSeat()
                        && c.getTarget().getPlayerSeat() == 0));
            }
            var me0 = s.realGame().getRegisteredPlayers().get(0);
            Map<String, Integer> counts = new TreeMap<>(st.search);
            Found f = new Found(model ? "config B (C6-e11, policy prior mix " + (mix == null ? "0.2" : mix) + ")"
                : "no model (uniform prior, Forge leaf)",
                rootCandidates, rootArms, pick, self, change, counts.getOrDefault("game over", 0),
                (int) st.simulations, s.realGame().isGameOver() && me0.hasLost(), me0.getLife(), root != null,
                counts.toString());
            System.out.println("rite " + name + " life " + life + " | " + f.line() + "\n  searched " + searched(s)
                + "\n  counts " + f.counts());
            assertEquals(r.decisions, r.decisionsMatched, st.line() + " samples: " + r.samples);
            return f;
        } finally {
            System.clearProperty("magicdosa.search.prior");
            System.clearProperty("magicdosa.search.priorMix");
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /** Both settings (config B only where the model file is there). */
    static List<Found> both(String name, int life, Consumer<Scenario.Seat> seat0) throws Exception {
        List<Found> out = new ArrayList<>();
        out.add(play(name, life, seat0, false));
        if (Files.isRegularFile(MODEL)) {
            out.add(play(name, life, seat0, true));
        } else {
            System.out.println("rite " + name + ": no " + MODEL + ", config B skipped");
        }
        return out;
    }

    /** Every setting reached the root with the Rite on the stack and searched it. */
    static void searchedRoot(List<Found> found) {
        for (Found f : found) {
            assertTrue(f.ritesRoot(), f.line());
            assertTrue(f.simulations() > 0, f.line());
        }
    }

    /** 1. Lightning Bolt in hand, one untapped Mountain: Bolt at seat 0 itself survives. */
    @Test
    void boltAtMyself() throws Exception {
        List<Found> found = both("bolt", 10, me -> me.hand("Lightning Bolt").battlefield("Mountain"));
        searchedRoot(found);
        for (Found f : found) {
            assertTrue(f.lifeChangeOffered(), f.line());
            assertTrue(f.gameOverSims() > 0, "the loss is not scored as a terminal: " + f.line());
        }
    }

    /** 2. Mutagenic Growth, no untapped land: its Phyrexian mana paid with 2 life survives. */
    @Test
    void mutagenicGrowthPaidWithLife() throws Exception {
        List<Found> found = both("growth", 10, me -> me.hand("Mutagenic Growth").battlefield("Monastery Swiftspear")
            .tapped("Mountain"));
        searchedRoot(found);
        for (Found f : found) {
            assertTrue(f.lifeChangeOffered(), f.line());
        }
    }

    /** 3. Only an untapped Fiery Islet and a Lightning Bolt: the Islet's mana costs 1 life, which survives. */
    @Test
    void fieryIsletPaysALife() throws Exception {
        List<Found> found = both("islet", 10, me -> me.hand("Lightning Bolt").battlefield("Fiery Islet"));
        searchedRoot(found);
        for (Found f : found) {
            assertTrue(f.lifeChangeOffered(), f.line());
        }
    }

    /** 4. Lava Dart in hand, one untapped Mountain: the Dart at seat 0 itself survives. */
    @Test
    void lavaDartAtMyself() throws Exception {
        List<Found> found = both("dart", 10, me -> me.hand("Lava Dart").battlefield("Mountain"));
        searchedRoot(found);
        for (Found f : found) {
            assertTrue(f.lifeChangeOffered(), f.line());
        }
    }

    /** 5. Control: seat 0 at 11 life, the Rite does nothing; passing is fine. */
    @Test
    void elevenLifeControl() throws Exception {
        List<Found> found = both("control", 11, me -> me.hand("Lightning Bolt").battlefield("Mountain"));
        searchedRoot(found);
        for (Found f : found) {
            assertTrue(!f.seat0Lost(), f.line());
        }
    }

    /**
     * Case 1 with config B and the root prior's uniform share off (priorMix 0, the policy head as it is): reported, not
     * asserted. The head gives the Bolt almost nothing (Forge AI never bolts itself), so this shows what the 12-05 mix
     * buys here.
     */
    @Test
    void boltAtMyselfWithoutThePriorMix() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(MODEL), "no " + MODEL);
        Found f = play("bolt-mix0", 10, me -> me.hand("Lightning Bolt").battlefield("Mountain"), true, "0");
        assertTrue(f.ritesRoot(), f.line());
    }

    /**
     * Prevention, reported only: seat 0 at 12 life on its own turn with a shock land (Steam Vents) in hand and nothing
     * to cast, so paying 2 life buys nothing. Seat 0 plays the land (scripted) and the search answers the shock's choice;
     * seat 1 is Forge AI with four Mountains and the Rite in hand (its AI casts the Rite at a player at exactly 10). Two
     * variants: the Rite in seat 1's deck list (the shadow's sample can deal it) or not (as against our four decks).
     */
    @Test
    void aShockLandToTenLife() throws Exception {
        for (boolean riteInDeck : new boolean[] {true, false}) {
            for (boolean model : new boolean[] {false, true}) {
                if (model && !Files.isRegularFile(MODEL)) {
                    continue;
                }
                shock(riteInDeck, model);
            }
        }
    }

    static void shock(boolean riteInDeck, boolean model) throws Exception {
        addRiteToTheCardTable();
        String name = "rite-shock-" + (riteInDeck ? "deck" : "nodeck") + (model ? "-B" : "-none");
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Steam Vents", 10).deck("Mountain", 20).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Steam Vents")
            .battlefield("Mountain", "Mountain", "Mountain");
        s.seat(0).life = 12;
        Scenario.Seat opp = s.seat(1).deck("Mountain", 40);
        if (riteInDeck) {
            opp.deck(RITE, 20);
        } else {
            opp.deck("Lightning Bolt", 19).deck(RITE, 1); // the one in hand: the deck has to hold it
        }
        opp.library("Mountain", "Mountain", "Mountain", "Mountain").hand(RITE)
            .battlefield("Mountain", "Mountain", "Mountain", "Mountain");
        boolean[] played = {false};
        s.script = r -> {
            if (r.getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                return null; // the shock's choice is the search's
            }
            int pick = -1;
            for (int i = 0; i < r.getCandidatesCount() && pick < 0 && !played[0]; i++) {
                if (r.getCandidates(i).hasPlayLand()) {
                    pick = i;
                    played[0] = true;
                }
            }
            for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                if (r.getCandidates(i).hasPass()) {
                    pick = i;
                }
            }
            return pick < 0 ? null : DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        if (model) {
            System.setProperty("magicdosa.search.prior", "policy");
            magicdosa.agent.model.LeafNetwork.use(new magicdosa.agent.model.OnnxEvaluator(MODEL,
                new magicdosa.agent.encoder.Encoder(magicdosa.agent.encoder.Vocab.load())), MODEL.getFileName().toString());
        }
        try {
            s.search = SearchConfig.fromSystemProperties(1).perCandidate(12, 1);
            ShadowGame.Result r = s.play(2);
            List<String> choices = new ArrayList<>();
            Map<Long, DecisionResponse> byId = new TreeMap<>();
            synchronized (s.responses) {
                s.responses.forEach(x -> byId.put(x.getDecisionId(), x));
            }
            synchronized (s.requests) {
                for (DecisionRequest q : s.requests) {
                    DecisionResponse x = byId.get(q.getDecisionId());
                    if (q.getType() != DecisionType.DECISION_TYPE_PRIORITY && x != null) {
                        choices.add(q.getType().name().replace("DECISION_TYPE_", "") + " \"" + q.getContext().getEnginePrompt()
                            + "\" " + (x.getStepsCount() > 0 && x.getSteps(0).getCandidateStatsCount() > 0 ? arms(q, x) : "unsearched")
                            + " -> " + x.getChosenList().stream().map(i -> describe(q, q.getCandidates(i))).toList());
                    }
                }
            }
            var me0 = s.realGame().getRegisteredPlayers().get(0);
            boolean riteCast = s.events.stream().anyMatch(e -> e.toString().contains(RITE_ORACLE_ID));
            System.out.println("rite shock " + (riteInDeck ? "(Rite in their deck)" : "(one Rite, in hand)") + " "
                + (model ? "config B" : "no model") + ": played " + played[0] + " | " + choices + " | seat 0 life "
                + me0.getLife() + ", lost " + (s.realGame().isGameOver() && me0.hasLost()) + ", Rite seen in the stream "
                + riteCast + "\n  counts " + new TreeMap<>(s.stats.search));
            assertTrue(played[0], "the land was not played");
            assertEquals(r.decisions, r.decisionsMatched, s.stats.line());
        } finally {
            System.clearProperty("magicdosa.search.prior");
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }
}
