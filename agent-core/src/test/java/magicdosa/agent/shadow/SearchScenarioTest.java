package magicdosa.agent.shadow;

import magicdosa.agent.search.SearchConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3 wiring: seat 0's priority decisions are searched on copies of the live shadow (a small budget; this checks
 * that simulations reach the root decision and are backed up, not how well the search plays).
 */
class SearchScenarioTest {

    private static Scenario burn(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .library("Mountain", "Lightning Bolt", "Mountain", "Monastery Swiftspear", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Monastery Swiftspear", "Mountain")
            .battlefield("Mountain", "Mountain");
        s.seat(1).deck("Forest", 40).deck("Ancient Stirrings", 20)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Ancient Stirrings", "Forest")
            .battlefield("Forest", "Forest");
        return s;
    }

    @Test
    void prioritySearchBacksUpSimulations() throws Exception {
        Scenario s = burn("search-0");
        s.search = SearchConfig.of(6);
        // every search spends its whole budget: without carry-over (a carried root spends only the rest)
        boolean carry = magicdosa.agent.search.SubtreeCarry.ON;
        magicdosa.agent.search.SubtreeCarry.ON = false;
        ShadowGame.Result r;
        try {
            r = s.play(2);
        } finally {
            magicdosa.agent.search.SubtreeCarry.ON = carry;
        }
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " samples: " + r.samples;
        System.out.println("search scenario: " + why);
        assertTrue(st.searches > 0, why);
        assertEquals(st.searches * 6, st.simulations, why);
        assertTrue(st.backedUp * 2 > st.simulations, why); // most simulations reach the root and are backed up
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /**
     * 2026-12-01 directive (delegation removal P2): the discard to hand size in the cleanup step is searched at the root
     * (the copy goes back to the end of the end step), no longer handed to the shadow's Forge AI for want of an anchor.
     * Seat 0 holds 10 cards, draws one and can play one land and one creature: it discards at least two.
     */
    @Test
    void theCleanupDiscardIsSearchedAtTheRoot() throws Exception {
        Scenario s = new Scenario("search-cleanup-discard", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Monastery Swiftspear", 30)
            .library("Mountain", "Monastery Swiftspear", "Mountain", "Mountain")
            .hand("Mountain", "Mountain", "Mountain", "Mountain", "Monastery Swiftspear", "Monastery Swiftspear",
                "Monastery Swiftspear", "Monastery Swiftspear", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        s.search = SearchConfig.of(6);
        ShadowGame.Result r = s.play(1);
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " delegated " + st.delegatedByMethod + " samples: " + r.samples;
        System.out.println("cleanup discard scenario: " + why);
        assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
        assertTrue(st.search.keySet().stream().noneMatch(k -> k.startsWith("delegated: no anchor")), why);
        assertTrue(st.delegatedByMethod.keySet().stream().noneMatch(k -> k.contains("chooseCardsToDiscardToMaximumHandSize")), why);
        assertTrue(st.backedUp * 2 > st.simulations, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /**
     * 2026-12-01 directive (delegation removal P3): inside a simulation the order of simultaneous triggers is the
     * search's, not the copy's Forge AI's. A spell cast with two Monastery Swiftspears out triggers prowess twice.
     */
    @Test
    void triggerOrderInsideASimulationIsTheSearchs() throws Exception {
        Scenario s = new Scenario("search-trigger-order", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 26).deck("Monastery Swiftspear", 4)
            .library("Mountain", "Lightning Bolt", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt", "Mountain")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest");
        s.search = SearchConfig.of(12);
        // with a leaf network (every real run) a walk ends at its tree exit: no rollout hands the order to Forge AI
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = st.line();
            System.out.println("trigger order scenario: " + why);
            assertTrue(st.search.getOrDefault("asked TRIGGER_ORDER", 0) > 0, why);
            assertEquals(0, st.search.getOrDefault("delegated TRIGGER_ORDER", 0), why);
            assertEquals(0, st.search.getOrDefault("rollout TRIGGER_ORDER", 0), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * P4′ (protocol 31, switch default off): a priority decision with a triggered ability on the stack (prowess, which a
     * search copy cannot hold) is the policy head's, not the shadow's Forge AI's; off, it is delegated as before.
     */
    @Test
    void aRootTheSearchCannotCopyIsThePolicyHeads() throws Exception {
        java.util.Map<String, Integer> on = unsearchable(true);
        java.util.Map<String, Integer> off = unsearchable(false);
        String why = "on " + on + " | off " + off;
        System.out.println("unsearchable root scenario: " + why);
        assertTrue(on.getOrDefault("policy head: stack holds what a copy cannot: PRIORITY", 0) > 0, why);
        assertEquals(0, on.getOrDefault("delegated: stack holds what a copy cannot", 0), why);
        assertEquals(0, on.getOrDefault("delegated PRIORITY", 0), why);
        assertTrue(off.getOrDefault("delegated: stack holds what a copy cannot", 0) > 0, why);
        assertTrue(off.getOrDefault("delegated PRIORITY", 0) > 0, why);
        assertTrue(off.keySet().stream().noneMatch(k -> k.startsWith("policy head:")), why);
    }

    /** The search counts (and "delegated TYPE" for the shadow's Forge AI answers) of a prowess turn, P4′ on or off. */
    private static java.util.Map<String, Integer> unsearchable(boolean on) throws Exception {
        Scenario s = new Scenario("search-unsearchable-" + on, 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 26).deck("Monastery Swiftspear", 4)
            .library("Mountain", "Lightning Bolt", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt", "Mountain")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest");
        s.search = SearchConfig.of(6);
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        if (on) {
            System.setProperty("magicdosa.search.policyWhereUnsearchable", "true");
        }
        // since full P4 a copy holds the prowess trigger: P4′ is tested on a stack the copier is told not to hold
        System.setProperty("magicdosa.copy.stackTriggers", "false");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            assertEquals(r.decisions, r.decisionsMatched, st.line() + " samples: " + r.samples);
            java.util.Map<String, Integer> out = new java.util.TreeMap<>(st.search);
            st.delegated.forEach((k, v) -> out.put("delegated " + k, v));
            return out;
        } finally {
            System.clearProperty("magicdosa.search.policyWhereUnsearchable");
            System.clearProperty("magicdosa.copy.stackTriggers");
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * 2026-12-02 (copy fidelity): Thoughtseize shows the other seat's hand, which the shadow had sampled before the cast;
     * the choice from that hand is searched from the anchor taken at the cast, and every copy's root shows the hand the
     * real game shows (the anchor's sample held some of those cards in the library).
     */
    @Test
    void aHandADiscardSpellShowsIsTheRealOneInEveryCopy() throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            Scenario s = new Scenario("search-discard-reveal", 5, 0);
            s.seat(0).deck("Swamp", 40).deck("Thoughtseize", 20)
                .library("Swamp", "Swamp", "Swamp", "Swamp")
                .hand("Thoughtseize", "Swamp")
                .battlefield("Swamp", "Swamp");
            s.seat(1).deck("Mountain", 30).deck("Monastery Swiftspear", 15).deck("Lightning Bolt", 15)
                .library("Mountain", "Mountain", "Mountain", "Mountain")
                .hand("Lightning Bolt", "Lightning Bolt", "Mountain")
                .battlefield("Mountain", "Mountain");
            s.search = SearchConfig.of(4);
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> diffs = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff") || k.startsWith("deal:") || k.startsWith("root ")) {
                    diffs.put(k, v);
                }
            });
            String why = st.line() + " counts " + diffs + " samples: " + r.samples;
            System.out.println("discard reveal scenario: " + why);
            assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
            assertTrue(diffs.keySet().stream().noneMatch(k -> k.contains("only in")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * cover3 c3-4-2-g2 (12-14): in game 2 Thoughtseize shows a card the other seat sided in. The shadow's sampled 60 did
     * not have it: the reveal brought it in from the sideboard after the anchor (the cast), so the anchor holds it there.
     * Every copy deals it into the hand the root shows (before, every copy kept it in the sideboard and dealt another card
     * to its hand slot: the root decision differed in every simulation and the search failed).
     */
    @Test
    void aSidedInCardADiscardSpellShowsIsInTheHandOfEveryCopy() throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            // the name seeds the shadow's sample: this one leaves the sided-in card out of the sampled 60
            Scenario s = new Scenario("search-discard-reveal-sided-in-1", 5, 0);
            s.gameNumber = 2;
            s.gamesWon = new int[] {1, 0};
            s.seat(0).deck("Swamp", 40).deck("Thoughtseize", 20)
                .library("Swamp", "Swamp", "Swamp", "Swamp")
                .hand("Thoughtseize")
                .battlefield("Swamp");
            // seat 1 sided its one Swiftspear in for a Mountain after game 1; it is in its hand. The shadow's sampled 60
            // (drawn from the 75) leaves it out here, so the reveal brings it in from the sideboard
            s.seat(1).deck("Mountain", 43).deck("Lightning Bolt", 16).deck("Monastery Swiftspear", 1)
                .registeredMain("Mountain", 44).registeredMain("Lightning Bolt", 16)
                .sideboard("Monastery Swiftspear", 1).sideboard("Mountain", 14)
                .library("Mountain", "Mountain", "Mountain", "Mountain")
                .hand("Monastery Swiftspear", "Lightning Bolt", "Mountain")
                .battlefield("Mountain", "Mountain");
            s.search = SearchConfig.of(4);
            s.script = r -> { // seat 0 casts Thoughtseize at seat 1
                int pick = -1;
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    var c = r.getCandidates(i);
                    if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET ? c.hasTarget()
                            && c.getTarget().hasPlayerSeat() && c.getTarget().getPlayerSeat() == 1
                            : r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && c.hasCastSpell()
                            && r.getObservation().getStackCount() == 0) {
                        pick = i;
                    }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> diffs = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff") || k.startsWith("deal:") || k.startsWith("root ")
                        || k.startsWith("problem")) {
                    diffs.put(k, v);
                }
            });
            String why = "60 changes " + r.sixtyChanges + " " + st.line() + " counts " + diffs + " samples: " + r.samples;
            System.out.println("sided-in discard reveal scenario: " + why);
            assertTrue(r.sixtyChanges > 0, why);
            assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
            assertTrue(st.search.getOrDefault("deal: a card shown since the anchor taken from the copy's sideboard", 0) > 0, why);
            assertTrue(diffs.keySet().stream().noneMatch(k -> k.contains("root decision differs") || k.contains("only in")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * 2026-12-02 (copy fidelity): a token made from a token script (Cori-Steel Cutter's Monk) is the same token in a
     * search copy: its oracle_id, face and fallback key as the real game shows them.
     */
    @Test
    void aTokenKeepsItsIdentityInACopy() throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            Scenario s = new Scenario("search-token-identity", 5, 0);
            s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 26).deck("Cori-Steel Cutter", 4)
                .library("Mountain", "Lightning Bolt", "Mountain", "Mountain")
                .hand("Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Mountain")
                .battlefield("Mountain", "Mountain", "Mountain", "Cori-Steel Cutter");
            s.seat(1).deck("Forest", 60)
                .library("Forest", "Forest", "Forest", "Forest")
                .hand("Forest")
                .battlefield("Forest", "Forest");
            s.search = SearchConfig.of(4);
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(2);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> diffs = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff")) {
                    diffs.put(k, v);
                }
            });
            String why = st.line() + " diffs " + diffs + " samples: " + r.samples;
            System.out.println("token identity scenario: " + why);
            assertTrue(st.search.getOrDefault("root observation: same as the real one", 0) > 0, why);
            assertTrue(diffs.keySet().stream().noneMatch(k -> k.contains("oracle_id") || k.contains("token_fallback")
                || k.contains("face")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Full P4 (2026-12-02): a triggered ability on the stack (prowess) is copied, so the priority decision above it is
     * searched (not delegated), and every copy's root observes what the real one does (the stack included).
     */
    @Test
    void aTriggeredAbilityOnTheStackIsCopied() throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_CHECKED.reset();
            magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.reset();
            magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_SAMPLES.clear();
            Scenario s = new Scenario("search-stack-trigger", 5, 0);
            s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 26).deck("Monastery Swiftspear", 4)
                .library("Mountain", "Lightning Bolt", "Mountain", "Mountain")
                .hand("Lightning Bolt", "Lightning Bolt", "Mountain")
                .battlefield("Mountain", "Mountain", "Monastery Swiftspear");
            s.seat(1).deck("Forest", 60)
                .library("Forest", "Forest", "Forest", "Forest")
                .hand("Forest")
                .battlefield("Forest", "Forest");
            s.search = SearchConfig.of(6);
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            long checked = magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_CHECKED.sum();
            long different = magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.sum();
            String why = st.line() + " checked=" + checked + " different=" + different + " "
                + magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_SAMPLES.stream().limit(2).toList()
                + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("stack trigger copy scenario: " + why);
            assertTrue(st.search.keySet().stream().noneMatch(k -> k.startsWith("stack not copyable")), why);
            assertTrue(st.search.getOrDefault("stack not in the way with a triggered ability on it", 0) > 0, why);
            assertEquals(0, st.search.getOrDefault("delegated: stack holds what a copy cannot", 0), why);
            assertEquals(0, st.delegated.getOrDefault("PRIORITY", 0), why);
            assertTrue(checked > 0, why);
            assertEquals(0, different, why);
            assertTrue(st.backedUp * 2 > st.simulations, why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * e12 dry run 12-14 (v8dry-game1-0-g3 decision 111): a replicated Consign to Memory's copy chooses new targets among
     * the triggered abilities on the stack. Every copy named them by its own entity IDs (e121.. against the real e498..),
     * so the root never matched and the decision went to the network alone. Seat 0 bolts with Monastery Swiftspear out,
     * then counters the prowess trigger with Consign to Memory replicated once; the copy's new targets are searched.
     */
    @Test
    void newTargetsAmongAbilitiesOnTheStackAreSearched() throws Exception {
        Scenario s = new Scenario("search-stack-ability-targets", 5, 0);
        s.seat(0).deck("Island", 15).deck("Mountain", 15).deck("Lightning Bolt", 26).deck("Monastery Swiftspear", 2)
            .deck("Consign to Memory", 2)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Lightning Bolt", "Consign to Memory")
            .battlefield("Island", "Island", "Mountain", "Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest");
        s.search = SearchConfig.of(6);
        boolean[] bolted = {false};
        boolean[] consigned = {false};
        s.script = q -> {
            var type = q.getType();
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !consigned[0]) {
                String want = bolted[0] ? "Consign to Memory" : "Lightning Bolt";
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    var c = q.getCandidates(i);
                    if (c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals(want)) {
                        if (bolted[0]) {
                            consigned[0] = true;
                        }
                        bolted[0] = true;
                        return pick(q, i);
                    }
                }
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
                    && q.getContext().getEnginePrompt().contains("Replicate")) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).getOption().getX() == 1) {
                        return pick(q, i); // replicate once
                    }
                }
            }
            return null;
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("stack ability targets scenario: " + why);
            assertTrue(consigned[0], "Consign to Memory was not cast: " + why);
            assertTrue(st.search.getOrDefault("root TARGET", 0) > 0, why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("root mismatch")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Cover3 12-14 (c3-5-2-g2 decisions 175-176): Consign to Memory replicated twice was on the stack at the anchor (the
     * root seat's priority after the cast), so the copy rebuilt it there, without the times its replicate cost was paid:
     * the replicate trigger made no copies and the copies' new targets, the root, were never asked. Seat 0 holds a second
     * Lightning Bolt so that it is asked (and passes) with Consign on the stack.
     */
    @Test
    void newTargetsOfAReplicatedSpellOnTheStackAtTheAnchorAreSearched() throws Exception {
        Scenario s = new Scenario("search-replicate-on-stack", 5, 0);
        s.seat(0).deck("Island", 15).deck("Mountain", 15).deck("Lightning Bolt", 26).deck("Monastery Swiftspear", 2)
            .deck("Consign to Memory", 2)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt", "Consign to Memory")
            .battlefield("Island", "Island", "Island", "Mountain", "Mountain", "Mountain", "Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest");
        s.search = SearchConfig.of(6);
        boolean[] bolted = {false};
        boolean[] consigned = {false};
        boolean[] passedOverConsign = {false};
        s.script = q -> {
            var type = q.getType();
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && consigned[0]) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).hasPass()) {
                        passedOverConsign[0] |= q.getObservation().getStackCount() > 0;
                        return pick(q, i);
                    }
                }
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                String want = bolted[0] ? "Consign to Memory" : "Lightning Bolt";
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    var c = q.getCandidates(i);
                    if (c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals(want)) {
                        if (bolted[0]) {
                            consigned[0] = true;
                        }
                        bolted[0] = true;
                        return pick(q, i);
                    }
                }
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
                    && q.getContext().getEnginePrompt().equals("chooseNumberForKeywordCost")) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).getOption().getX() == 2) {
                        return pick(q, i); // replicate twice
                    }
                }
            }
            return null;
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("replicate on the stack scenario: " + why);
            assertTrue(consigned[0], "Consign to Memory was not cast: " + why);
            assertTrue(passedOverConsign[0], "seat 0 was not asked with Consign on the stack: " + why);
            assertTrue(st.search.getOrDefault("root TARGET", 0) > 0, why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("search failed")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Cover3 12-14 (c3-7-2-g2 decision 255): after the root seat's anchor the other seat fetched a Forest from its hidden
     * library, then cast Erode on the root seat's permanent; the root is its controller's "Search your library?". The deal
     * put the fetched Forest anywhere among the other seat's hidden cards (often its hand), so the copy's replayed fetch
     * did not find the recorded card and the walk went another way. Seat 1 casts Mishra's Bauble, seat 0 answers with Lightning
     * Bolt (the anchor), seat 1 cracks Verdant Catacombs for its only Forest and Erodes seat 0's Monastery Swiftspear.
     */
    @Test
    void aCardTheOtherSeatFetchedSinceTheAnchorIsInItsLibraryInEveryCopy() throws Exception {
        Scenario s = new Scenario("search-fetched-since-anchor", 6, 1);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Plains", 47).deck("Forest", 1).deck("Verdant Catacombs", 4).deck("Erode", 4).deck("Mishra's Bauble", 4)
            .library("Plains", "Forest", "Plains", "Plains", "Plains")
            .hand("Mishra's Bauble", "Erode", "Plains", "Plains", "Plains", "Plains")
            .battlefield("Plains", "Verdant Catacombs");
        s.search = SearchConfig.of(4);
        boolean[] bolted = {false};
        s.script = q -> {
            var type = q.getType();
            int pick = -1;
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (!bolted[0] && q.getObservation().getStackCount() > 0 && q.getCandidates(i).hasCastSpell()) {
                        bolted[0] = true;
                        pick = i; // Lightning Bolt in response to the Bauble: the anchor
                    }
                }
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (q.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    var t = q.getCandidates(i).getTarget();
                    if (t.hasPlayerSeat() && t.getPlayerSeat() == 1) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : pick(q, pick);
        };
        int[] step = {0}; // 0 Bauble, 1 fetch, 2 Erode, 3 done
        s.seat1Script = q -> {
            var type = q.getType();
            int pick = -1;
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                boolean empty = q.getObservation().getStackCount() == 0;
                for (int i = 0; i < q.getCandidatesCount() && pick < 0 && empty; i++) {
                    var c = q.getCandidates(i);
                    if (step[0] == 0 && c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Mishra's Bauble")
                            || step[0] == 1 && c.hasActivateAbility() && !c.getActivateAbility().getManaAbility()
                            || step[0] == 2 && c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Erode")) {
                        step[0]++;
                        pick = i;
                    }
                }
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (q.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (cardName(q, q.getCandidates(i).getCardId()).equals("Forest")) {
                        pick = i; // the fetch
                    }
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    var t = q.getCandidates(i).getTarget();
                    if (t.hasEntityId() && cardName(q, t.getEntityId()).equals("Monastery Swiftspear")) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : pick(q, pick);
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = "step " + step[0] + " " + st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("fetched since the anchor scenario: " + why);
            assertTrue(bolted[0] && step[0] == 3, "the scenario did not play out: " + why);
            assertTrue(st.search.getOrDefault("root CHOOSE_OPTION", 0) > 0, why);
            assertTrue(st.search.getOrDefault("deal: a card taken from the other seat's library since the anchor kept in its library", 0) > 0, why);
            assertTrue(st.search.keySet().stream().noneMatch(k -> k.startsWith("before the root, not answered from the record")), why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("search failed")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Cover3 12-14 (c3-7-2-g2 decision 255), the rest of that turn: after the anchor the other seat activated a Food
     * that Gilded Goose made after it (the copy numbers its own tokens: 159 against the shadow's 160), floated W with City
     * of Brass at a priority (a mana ability outside a payment, which the anchor's actions left out) and paid Erode with
     * it. Each unreplayed step put the copy's passes out of step, main 1 ended before the recorded Erode, and the root,
     * Erode's "Search your library?", was never asked. Seat 1 casts Gilded Goose, seat 0 answers with Lightning Bolt
     * (the anchor), seat 1 eats the Food, floats W and Erodes seat 0's Monastery Swiftspear.
     */
    @Test
    void theOtherSeatsNewTokenAndFloatedManaAreReplayedBeforeTheRoot() throws Exception {
        Scenario s = new Scenario("search-token-floated-mana", 6, 1);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Mountain", "Monastery Swiftspear");
        s.seat(1).deck("Plains", 40).deck("Forest", 8).deck("City of Brass", 4).deck("Gilded Goose", 4).deck("Erode", 4)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Gilded Goose", "Erode")
            .battlefield("Forest", "Plains", "Plains", "City of Brass");
        s.search = SearchConfig.of(4);
        boolean[] bolted = {false};
        s.script = q -> {
            int pick = -1;
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (!bolted[0] && q.getObservation().getStackCount() > 0 && q.getCandidates(i).hasCastSpell()) {
                        bolted[0] = true;
                        pick = i; // Lightning Bolt in response to Gilded Goose: the anchor
                    }
                }
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (q.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            } else if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    var t = q.getCandidates(i).getTarget();
                    if (t.hasPlayerSeat() && t.getPlayerSeat() == 1) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : pick(q, pick);
        };
        int[] step = {0}; // 0 Goose, 1 Food, 2 City of Brass for W, 3 Erode, 4 done
        s.seat1Script = q -> {
            var type = q.getType();
            int pick = -1;
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                boolean empty = q.getObservation().getStackCount() == 0;
                for (int i = 0; i < q.getCandidatesCount() && pick < 0 && empty; i++) {
                    var c = q.getCandidates(i);
                    boolean mana = c.hasActivateAbility() && c.getActivateAbility().getManaAbility();
                    if (step[0] == 0 && c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Gilded Goose")
                            || step[0] == 1 && c.hasActivateAbility() && !mana
                            || step[0] == 2 && mana && cardName(q, c.getActivateAbility().getSourceId()).equals("City of Brass")
                            || step[0] == 3 && c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Erode")) {
                        step[0]++;
                        pick = i;
                    }
                }
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (q.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION && step[0] == 3) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    var o = q.getCandidates(i).getOption();
                    if (o.getManaCount() > 0 ? o.getMana(0).getColor().equals("W") : o.getLabel().equals("W")) {
                        pick = i; // City of Brass makes W
                    }
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    var t = q.getCandidates(i).getTarget();
                    if (t.hasEntityId() && cardName(q, t.getEntityId()).equals("Monastery Swiftspear")) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : pick(q, pick);
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = "step " + step[0] + " " + st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("token and floated mana scenario: " + why);
            assertTrue(bolted[0] && step[0] == 4, "the scenario did not play out: " + why);
            assertTrue(st.search.getOrDefault("root CHOOSE_OPTION", 0) > 0, why);
            assertTrue(st.search.getOrDefault("replay: the other seat's recorded mana colour", 0) > 0, why);
            assertTrue(st.search.keySet().stream().noneMatch(k -> k.startsWith("replay: the other seat had no action")
                || k.startsWith("replay: the other seat's recorded action is not among") || k.startsWith("before the root, answered")
                || k.startsWith("problem:")), why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("search failed")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Cover3 12-14 (c3-7-1-g2 decision 233): the other seat's Wrath of the Skies paid 1 energy, then seat 0 ordered its
     * dying creatures into the graveyard. Before the root, a copy did not take the recorded number ("a choice of
     * values"): the policy head chose another amount, nothing died, and the copy asked seat 0's priority instead of the
     * order, so the root never matched. Seat 1 casts Wrath X=1 and pays 1; seat 0's graveyard order is searched.
     */
    @Test
    void theOtherSeatsRecordedNumberIsReplayedBeforeTheRoot() throws Exception {
        Scenario s = new Scenario("search-recorded-number", 6, 1);
        s.seat(0).deck("Mountain", 20).deck("Lightning Bolt", 10).deck("Monastery Swiftspear", 15).deck("Dragon's Rage Channeler", 15)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt") // so that seat 0 is asked (and passes) with Wrath on the stack: the anchor
            .battlefield("Mountain", "Monastery Swiftspear", "Dragon's Rage Channeler");
        s.seat(1).deck("Plains", 40).deck("Wrath of the Skies", 20)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Wrath of the Skies")
            .battlefield("Plains", "Plains", "Plains");
        s.search = SearchConfig.of(4);
        s.script = q -> {
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).hasPass()) {
                        return pick(q, i);
                    }
                }
            }
            return null;
        };
        boolean[] cast = {false};
        s.seat1Script = q -> {
            var type = q.getType();
            int pick = -1;
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (!cast[0] && q.getCandidates(i).hasCastSpell()) {
                        cast[0] = true;
                        pick = i; // Wrath of the Skies
                    }
                }
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    if (q.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION) {
                for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                    var o = q.getCandidates(i).getOption();
                    if (o.hasX() ? o.getX() == 1 : o.getIndex() == 1) {
                        pick = i; // X=1, then 1 energy paid ("pay" is option 1)
                    }
                }
            }
            return pick < 0 ? null : pick(q, pick);
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("recorded number scenario: " + why);
            assertTrue(cast[0], "Wrath of the Skies was not cast: " + why);
            assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
            assertTrue(st.search.getOrDefault("replay: the other seat's recorded number (chooseNumber)", 0) > 0, why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("search failed")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * cover3 #6 (c3-7-1-g2 decision 471, 2026-12-14): Consign to Memory's replicate copy counters the very trigger the
     * original targets, so the original stays on the stack with a target that has left it. The copy of that stack lost
     * the original ("determinize: stack not copied: 0 of 1") and the search failed; now the target is an illegal one in
     * the copy too and the original fizzles there as in the real game.
     */
    @Test
    void aSpellWhoseAbilityTargetLeftTheStackIsSearched() throws Exception {
        Scenario s = new Scenario("search-gone-ability-target", 5, 0);
        s.seat(0).deck("Forest", 30).deck("Gilded Goose", 29).deck("Mishra's Bauble", 1)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Gilded Goose")
            .battlefield("Forest", "Forest", "Mishra's Bauble"); // the Bauble: seat 0 is asked with Consign on the stack
        s.seat(1).deck("Island", 30).deck("Consign to Memory", 30)
            .library("Island", "Island", "Island", "Island")
            .hand("Consign to Memory")
            .battlefield("Island", "Island", "Island");
        s.search = SearchConfig.of(6);
        boolean[] goose = {false};
        boolean[] consigned = {false};
        boolean[] sameTarget = {false};
        boolean[] asked = {false};
        s.script = q -> {
            if (q.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                return null;
            }
            if (sameTarget[0] && q.getObservation().getStackCount() == 1) {
                asked[0] = true; // the original Consign alone, its target countered by its copy (decision 471's root)
            }
            for (int i = 0; i < q.getCandidatesCount(); i++) {
                var c = q.getCandidates(i);
                if (!goose[0] && c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Gilded Goose")) {
                    goose[0] = true;
                    return pick(q, i);
                }
            }
            for (int i = 0; i < q.getCandidatesCount(); i++) {
                if (q.getCandidates(i).hasPass()) {
                    return pick(q, i);
                }
            }
            return null;
        };
        s.seat1Script = q -> {
            var type = q.getType();
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !consigned[0]
                    && q.getObservation().getStackCount() > 0) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    var c = q.getCandidates(i);
                    if (c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Consign to Memory")) {
                        consigned[0] = true;
                        return pick(q, i); // at Gilded Goose's Food trigger
                    }
                }
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
                    && q.getContext().getEnginePrompt().contains("Replicate")) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).getOption().getX() == 1) {
                        return pick(q, i); // replicate once
                    }
                }
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET && q.getContext().getNewTargets()) {
                // the replicate copy's new target: the one it has, the trigger the original Consign targets
                java.util.Set<Long> targeted = new java.util.HashSet<>();
                q.getContext().getTargetsList().forEach(t -> targeted.add(t.getEntityId()));
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    var c = q.getCandidates(i);
                    if (c.hasTarget() && targeted.contains(c.getTarget().getEntityId())) {
                        sameTarget[0] = true;
                        return pick(q, i);
                    }
                }
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET && q.getCandidatesCount() > 0) {
                return pick(q, 0); // Consign's own target: the trigger
            }
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).hasPass()) {
                        return pick(q, i);
                    }
                }
            }
            return null;
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("gone ability target scenario: " + why);
            assertTrue(sameTarget[0], "the replicate copy did not target the original's trigger: " + why);
            assertTrue(asked[0], "seat 0 was not asked with the original Consign alone on the stack: " + why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("search failed")), why);
            assertTrue(st.search.keySet().stream().noneMatch(k -> k.contains("stack not copied")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * cover3 #2 (c3-6-1-g1 decision 50, 2026-12-14): a root target made since the anchor. Seat 0 evokes Solitude in seat
     * 1's upkeep; seat 1 answers with two Lightning Bolts, the second making a Cori-Steel Cutter Monk, and seat 0 is not
     * asked again (nothing to do) until Solitude's trigger targets, the Monk among the creatures. In the shadow, Forge AI
     * ordering seat 1's prowess and Cutter triggers weighs the token trigger and makes a token card for it (TokenAi.
     * spawnToken); the copies, replaying from seat 0's last priority with the record's order, make no such card. The
     * Monk then had another Forge card number in every copy (c155 in the shadow, c154 in the copies) and the root names
     * differed. Cards made since the anchor are now named by their place among those cards.
     */
    @Test
    void aTokenMadeSinceTheAnchorIsSearched() throws Exception {
        Scenario s = new Scenario("search-token-since-anchor", 6, 1);
        s.seat(0).deck("Plains", 30).deck("Solitude", 30)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Solitude", "Solitude")
            .battlefield();
        s.seat(1).deck("Mountain", 30).deck("Lightning Bolt", 26).deck("Cori-Steel Cutter", 2).deck("Monastery Swiftspear", 2)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt")
            .battlefield("Mountain", "Mountain", "Mountain", "Cori-Steel Cutter", "Monastery Swiftspear");
        s.search = SearchConfig.of(6);
        int[] bolts = {0};
        s.seat1Script = q -> {
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && bolts[0] < 2
                    && q.getObservation().getStackCount() > 0) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    var c = q.getCandidates(i);
                    if (c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Lightning Bolt")) {
                        bolts[0]++;
                        return pick(q, i); // the second spell: Cori-Steel Cutter makes a Monk
                    }
                }
            }
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).getTarget().hasPlayerSeat() && q.getCandidates(i).getTarget().getPlayerSeat() == 0) {
                        return pick(q, i);
                    }
                }
            }
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION && q.getCandidatesCount() == 2) {
                return pick(q, 1); // yes: the Cutter is attached to the Monk (as in c3-6-1-g1)
            }
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).hasPass()) {
                        return pick(q, i);
                    }
                }
            }
            return null; // Forge AI's own (the trigger order, the Monk to attach to)
        };
        boolean[] evoked = {false};
        boolean[] monkTarget = {false};
        s.script = q -> {
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    var c = q.getCandidates(i);
                    if (!evoked[0] && c.hasCastSpell() && cardName(q, c.getCastSpell().getCardId()).equals("Solitude")) {
                        evoked[0] = true;
                        return pick(q, i); // evoked, the other Solitude exiled
                    }
                }
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    if (q.getCandidates(i).hasPass()) {
                        return pick(q, i);
                    }
                }
            }
            if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                java.util.Set<Long> tokens = new java.util.HashSet<>();
                q.getObservation().getObjectsList().stream().filter(g -> g.getToken()).forEach(g -> tokens.add(g.getId()));
                monkTarget[0] |= q.getCandidatesList().stream().anyMatch(c -> tokens.contains(c.getTarget().getEntityId()));
            }
            return null;
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = st.line() + " counts " + new java.util.TreeMap<>(st.search) + " samples: " + r.samples;
            System.out.println("token since anchor scenario: " + why);
            assertTrue(evoked[0] && bolts[0] == 2, "Solitude evoked " + evoked[0] + ", Bolts " + bolts[0] + ": " + why);
            assertTrue(monkTarget[0], "no target request naming the Monk: " + why);
            assertTrue(st.search.getOrDefault("root TARGET", 0) > 0, why);
            assertTrue(st.withoutShadow.keySet().stream().noneMatch(k -> k.contains("search failed")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    private static magicdosa.protocol.v1.DecisionResponse pick(magicdosa.protocol.v1.DecisionRequest q, int i) {
        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(q.getGameId()).setDecisionId(q.getDecisionId())
            .addChosen(i).build();
    }

    private static String cardName(magicdosa.protocol.v1.DecisionRequest q, long id) {
        for (var g : q.getObservation().getObjectsList()) {
            if (g.getId() == id) {
                return g.getOracleId().isEmpty() ? "?" : Scenario.keys().forgeName(g.getOracleId());
            }
        }
        return "?";
    }

    /**
     * 2026-11-29 audit B1: a search copy observes what the real game does at the root. Both seats took mulligans and
     * seat 0 has seen one card in the other seat's hand; without the shadow session's knowledge a copy showed no
     * mulligans and that card hidden.
     */
    @Test
    void copiesObserveTheRootAsTheRealGameDoes() throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            for (boolean inherit : new boolean[] {false, true}) {
                magicdosa.agent.search.ForgeSearchGame.INHERIT_KNOWLEDGE = inherit;
                magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_CHECKED.reset();
                magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.reset();
                magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_SAMPLES.clear();
                Scenario s = new Scenario("search-knowledge-" + inherit, 5, 0);
                s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
                    .library("Mountain", "Lightning Bolt", "Mountain", "Monastery Swiftspear", "Mountain", "Mountain")
                    .hand("Lightning Bolt", "Monastery Swiftspear", "Mountain")
                    .battlefield("Mountain", "Mountain");
                s.seat(0).mulligans = 1;
                s.seat(1).deck("Forest", 40).deck("Ancient Stirrings", 20)
                    .library("Forest", "Forest", "Forest", "Forest")
                    .hand("Forest").seenInHand("Ancient Stirrings")
                    .battlefield("Forest", "Forest");
                s.seat(1).mulligans = 2;
                s.search = SearchConfig.of(4);
                ShadowGame.Result r = s.play(1);
                long checked = magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_CHECKED.sum();
                long different = magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.sum();
                String why = "checked=" + checked + " different=" + different + " "
                    + magicdosa.agent.search.ForgeSearchGame.ROOT_OBSERVATION_SAMPLES.stream().limit(2).toList();
                System.out.println("search knowledge scenario (inherit " + inherit + "): " + why);
                assertTrue(checked > 0, why);
                assertEquals(r.decisions, r.decisionsMatched, why);
                if (inherit) {
                    assertEquals(0, different, why);
                } else {
                    assertEquals(checked, different, why); // the scenario does test the knowledge
                }
            }
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.search.ForgeSearchGame.INHERIT_KNOWLEDGE = true;
        }
    }

    /** Combat declarations are searched at the root: the copy goes back a step and Forge's loop asks again. */
    @Test
    void combatDeclarationsAreSearched() throws Exception {
        Scenario s = new Scenario("search-combat-0", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Monastery Swiftspear", 30)
            .library("Mountain", "Mountain", "Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 30).deck("Monastery Swiftspear", 30)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest", "Monastery Swiftspear", "Monastery Swiftspear");
        s.search = SearchConfig.of(6);
        ShadowGame.Result r = s.play(2);
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " samples: " + r.samples;
        System.out.println("search combat scenario: " + why);
        assertTrue(st.search.getOrDefault("root DECLARE_ATTACKERS", 0) > 0, why);
        assertTrue(st.backedUp * 2 > st.simulations, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /**
     * A target chosen while casting is searched at the root from the anchor (the copy made at the priority decision
     * that cast the spell), replaying the cast's earlier answers. Lightning Bolt wins at once: the other seat has
     * 3 life; waiting loses: seat 0 has 2 life, the other seat's two attackers come next turn, and its Teferi, Time
     * Raveler lets seat 0 cast only at sorcery speed.
     */
    @Test
    void targetsInsideACastAreSearchedFromTheAnchor() throws Exception {
        Scenario s = new Scenario("search-target-0", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 30)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Mountain");
        s.seat(0).life = 2;
        s.seat(1).deck("Plains", 28).deck("Monastery Swiftspear", 28).deck("Teferi, Time Raveler", 4)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Plains")
            .battlefield("Plains", "Monastery Swiftspear", "Monastery Swiftspear")
            .battlefieldWith("Teferi, Time Raveler", "loyalty", 4);
        s.seat(1).life = 3;
        s.search = SearchConfig.of(40);
        ShadowGame.Result r = s.play(1);
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " samples: " + r.samples;
        System.out.println("search target scenario: " + why);
        assertTrue(st.search.getOrDefault("root TARGET", 0) > 0, why);
        assertTrue(st.backedUp * 2 > st.simulations, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /** The confirmed-kill checker sees an available kill: three attackers, one blocker, the other seat at 2 life. */
    @Test
    void theKillCheckerSeesAnAvailableKill() throws Exception {
        Scenario s = new Scenario("search-kill-0", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Monastery Swiftspear", 30)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Monastery Swiftspear", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 30).deck("Monastery Swiftspear", 30)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Monastery Swiftspear");
        s.seat(1).life = 2;
        s.search = SearchConfig.of(6);
        ShadowGame.Result r = s.play(1);
        LiveShadow.Stats st = s.stats;
        String why = st.line();
        System.out.println("search kill scenario: " + why);
        assertTrue(st.search.getOrDefault("kill: available", 0) > 0, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /** A leaf network that knows nothing: every request is worth 0.5 to the seat asked. */
    private static final class FlatNetwork implements magicdosa.agent.model.Evaluator {
        @Override
        public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, java.util.List<Integer> candidates,
                                   java.util.List<Integer> chosen) {
            float[] p = new float[candidates.size()];
            java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
            return new Evaluation(p, 0.5);
        }

        @Override
        public void close() {
        }
    }

    private static java.util.Map<String, Integer> killWithLeaf(String name, String combatLeaf) throws Exception {
        return killWithLeaf(name, combatLeaf, magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NEXT_TURN);
    }

    /** The combat leaf's checks: the turn playout off (protocol 38), so in-turn tree exits reach the combat leaf. */
    private static java.util.Map<String, Integer> killWithLeaf(String name, String combatLeaf,
                                                               magicdosa.protocol.v1.SearchHorizon horizon) throws Exception {
        return killWithLeaf(name, combatLeaf, horizon, "off");
    }

    /** {@code combatLeaf} null: the property unset (the horizon's default); {@code turnPlayout}: policy or off. */
    private static java.util.Map<String, Integer> killWithLeaf(String name, String combatLeaf,
                                                               magicdosa.protocol.v1.SearchHorizon horizon,
                                                               String turnPlayout) throws Exception {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Monastery Swiftspear", 30)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Monastery Swiftspear", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 30).deck("Monastery Swiftspear", 30)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Monastery Swiftspear");
        s.seat(1).life = 2;
        s.search = SearchConfig.of(12).withHorizon(horizon);
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        if (combatLeaf != null) {
            System.setProperty("magicdosa.search.combatLeaf", combatLeaf);
        }
        String wasTurnPlayout = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT;
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = turnPlayout;
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            System.out.println("combat leaf " + combatLeaf + " scenario: " + st.line());
            assertTrue(st.search.getOrDefault("root DECLARE_ATTACKERS", 0) > 0, st.line());
            assertEquals(r.decisions, r.decisionsMatched, st.line());
            return st.search;
        } finally {
            System.clearProperty("magicdosa.search.combatLeaf");
            magicdosa.agent.model.LeafNetwork.use(null, "");
            magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = wasTurnPlayout;
        }
    }

    /**
     * Turn playout (2026-12-05 user decision on audit-search F4, option 가, the default): a walk that leaves the tree in
     * the root seat's turn is played on by the leaf network's policy head, never Forge AI, to the turn boundary. The
     * other seat is at 2 life against three attackers, so lethal lines end the game in the playout (valued 1); the
     * combat leaf is never reached, no tree exit is valued where it is, and a cap on the playout's length values the
     * request it stops at. Without a horizon the playout still ends at the turn boundary.
     */
    @Test
    void anInTurnTreeExitIsPlayedOnByThePolicyHeadToTheTurnBoundary() throws Exception {
        java.util.Map<String, Integer> on = killWithLeaf("search-turn-playout-0", null,
            magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NEXT_TURN, "policy");
        assertTrue(on.keySet().stream().anyMatch(k -> k.startsWith("turn playout: tree exit")), on.toString());
        assertTrue(on.getOrDefault("turn playout: game over", 0) > 0, on.toString());
        assertTrue(on.getOrDefault("turn playout: valued at the turn boundary", 0) > 0, on.toString());
        assertTrue(on.keySet().stream().anyMatch(k -> k.startsWith("playout policy")), on.toString());
        assertTrue(on.keySet().stream().noneMatch(k -> k.startsWith("combat leaf")), on.toString());
        assertTrue(on.keySet().stream().noneMatch(k -> k.startsWith("rollout PRIORITY")
            || k.startsWith("rollout DECLARE")), on.toString());
        assertTrue(on.keySet().stream().noneMatch(k -> k.startsWith("depth network")), on.toString());
        int was = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS;
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = 1;
        try {
            java.util.Map<String, Integer> cut = killWithLeaf("search-turn-playout-1", null,
                magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NEXT_TURN, "policy");
            assertTrue(cut.getOrDefault("turn playout: cut, valued at a request", 0) > 0, cut.toString());
        } finally {
            magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = was;
        }
        java.util.Map<String, Integer> none = killWithLeaf("search-turn-playout-2", null,
            magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NONE, "policy");
        assertTrue(none.getOrDefault("turn playout: boundary value without a horizon", 0) > 0, none.toString());
    }

    /**
     * Prototype (2026-12-15, {@code magicdosa.search.turnPlayoutCutQuiet}, default off): with a cap of one request, the
     * network values positions where a spell has not resolved (Solitude cast for its evoke cost: the spell, then its
     * sacrifice and exile triggers on the stack); with the quiet cut it never does, the policy head plays on until the
     * stack is empty.
     */
    @Test
    void theQuietCutNeverValuesAnUnresolvedStack() throws Exception {
        java.util.Map<String, Integer> any = evokeWithCap("search-cut-any", false);
        assertTrue(any.getOrDefault("turn playout: cut stack not empty", 0) > 0, any.toString());
        java.util.Map<String, Integer> quiet = evokeWithCap("search-cut-quiet", true);
        assertTrue(quiet.getOrDefault("turn playout: cut quiet", 0) > 0, quiet.toString());
        assertEquals(0, quiet.getOrDefault("turn playout: cut stack not empty", 0), quiet.toString());
        assertEquals(0, quiet.getOrDefault("turn playout: cut inside an action", 0), quiet.toString());
        assertEquals(0, quiet.getOrDefault("turn playout: quiet wait over", 0), quiet.toString());
        // the bound of the wait (a stack that never empties): with one request allowed the cut comes there all the same
        int was = magicdosa.agent.search.ForgeSearchGame.QUIET_WAIT_MAX;
        magicdosa.agent.search.ForgeSearchGame.QUIET_WAIT_MAX = 1;
        try {
            java.util.Map<String, Integer> over = evokeWithCap("search-cut-quiet-bound", true);
            assertTrue(over.getOrDefault("turn playout: quiet wait over", 0) > 0, over.toString());
        } finally {
            magicdosa.agent.search.ForgeSearchGame.QUIET_WAIT_MAX = was;
        }
    }

    /**
     * The stop net (docs/stop-net.md): with no cap a net that always says "go on" plays every turn playout to the turn
     * boundary, one that always says "stop" values the request where the walk left the tree, one that reads only the
     * stack never stops on it, and the request guard ends a playout whatever the net says.
     */
    @Test
    void theStopNetDecidesWhereASimulationIsValued() throws Exception {
        int stackAt = magicdosa.agent.search.StopFeatures.NAMES.indexOf("stack");
        int requestsAt = magicdosa.agent.search.StopFeatures.NAMES.indexOf("requests"); // the walk leaves the tree with an empty stack here
        java.util.Map<String, Integer> on = evokeWithStop("search-stop-never", x -> 1);
        assertEquals(0, on.getOrDefault("stop net: stop, quiet", 0) + on.getOrDefault("stop net: stop, stack not empty", 0), on.toString());
        assertTrue(on.getOrDefault("turn playout: valued at the turn boundary", 0) > 0, on.toString());
        java.util.Map<String, Integer> off = evokeWithStop("search-stop-always", x -> 0);
        assertTrue(off.getOrDefault("stop net: stop, quiet", 0) > 0, off.toString());
        assertEquals(0, off.keySet().stream().filter(k -> k.startsWith("stop net: go on")).count(), off.toString());
        assertEquals(0, off.getOrDefault("turn playout: valued at the turn boundary", 0), off.toString());
        java.util.Map<String, Integer> stack = evokeWithStop("search-stop-stack", x -> x[stackAt] > 0 || x[requestsAt] == 0 ? 1 : 0);
        assertEquals(0, stack.getOrDefault("stop net: stop, stack not empty", 0), stack.toString());
        assertTrue(stack.getOrDefault("stop net: go on, stack not empty", 0) > 0, stack.toString());
        assertTrue(stack.getOrDefault("stop net: stop, quiet", 0) > 0, stack.toString());
        int was = magicdosa.agent.search.ForgeSearchGame.STOP_MAX;
        magicdosa.agent.search.ForgeSearchGame.STOP_MAX = 1;
        try {
            java.util.Map<String, Integer> cap = evokeWithStop("search-stop-cap", x -> 1);
            assertTrue(cap.getOrDefault("stop net: cap", 0) > 0, cap.toString());
        } finally {
            magicdosa.agent.search.ForgeSearchGame.STOP_MAX = was;
        }
    }

    private static java.util.Map<String, Integer> evokeWithStop(String name, java.util.function.ToDoubleFunction<float[]> change)
            throws Exception {
        magicdosa.agent.model.StopNet.use(new magicdosa.agent.model.Stopper() {
            @Override
            public double change(float[] features) {
                return change.applyAsDouble(features);
            }

            @Override
            public double threshold() {
                return 0.5;
            }
        }, "test", "test");
        try {
            return evokeWithCap(name, false, 0);
        } finally {
            magicdosa.agent.model.StopNet.use(null, "", "");
        }
    }

    private static java.util.Map<String, Integer> evokeWithCap(String name, boolean quiet) throws Exception {
        return evokeWithCap(name, quiet, 1);
    }

    private static java.util.Map<String, Integer> evokeWithCap(String name, boolean quiet, int cap) throws Exception {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Plains", 30).deck("Solitude", 30)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Solitude", "Solitude", "Solitude")
            .battlefield("Plains");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        s.search = SearchConfig.of(24);
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        int was = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS;
        boolean wasQuiet = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET;
        String wasPlayout = magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT;
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = "policy";
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = cap;
        magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET = quiet;
        try {
            ShadowGame.Result r = s.play(1);
            System.out.println("turn playout cut scenario quiet=" + quiet + ": " + s.stats.line());
            assertEquals(r.decisions, r.decisionsMatched, s.stats.line());
            return s.stats.search;
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
            magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT = wasPlayout;
            magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_MAX_REQUESTS = was;
            magicdosa.agent.search.ForgeSearchGame.TURN_PLAYOUT_CUT_QUIET = wasQuiet;
        }
    }

    /**
     * Combat leaf (2026-11-29 directive, confirmed kills left unclosed): with a network leaf, a walk that leaves the tree
     * inside combat plays on with Forge AI through combat damage. The other seat is at 2 life against three attackers
     * and one blocker, so the lethal lines end the game there and are valued 1, not the flat network's 0.5; off, the
     * network values every tree exit and no simulation reaches the game's end in this turn.
     */
    @Test
    void aTreeExitInsideCombatPlaysOnThroughCombatDamage() throws Exception {
        java.util.Map<String, Integer> on = killWithLeaf("search-combat-leaf-0", "forge-ai");
        assertTrue(on.keySet().stream().anyMatch(k -> k.startsWith("combat leaf: tree exit in combat")), on.toString());
        assertTrue(on.getOrDefault("combat leaf: game over", 0) > 0, on.toString());
        java.util.Map<String, Integer> off = killWithLeaf("search-combat-leaf-1", "off");
        assertTrue(off.keySet().stream().noneMatch(k -> k.startsWith("combat leaf")), off.toString());
        java.util.Map<String, Integer> random = killWithLeaf("search-combat-leaf-2", "random");
        assertTrue(random.getOrDefault("combat leaf: game over", 0) > 0, random.toString());
        // the measurement switch of 2026-12-01 (delegation removal S2): the policy head plays combat out, no Forge AI
        java.util.Map<String, Integer> policy = killWithLeaf("search-combat-leaf-4", "policy");
        assertTrue(policy.getOrDefault("combat leaf: game over", 0) > 0, policy.toString());
        assertTrue(policy.keySet().stream().anyMatch(k -> k.startsWith("playout policy")), policy.toString());
        assertTrue(policy.keySet().stream().noneMatch(k -> k.startsWith("rollout PRIORITY")), policy.toString());
        // the default since the user's 2026-11-29 decision: forge-ai, under the default horizon too
        java.util.Map<String, Integer> unset = killWithLeaf("search-combat-leaf-3", null,
            magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NEXT_TURN);
        assertTrue(unset.getOrDefault("combat leaf: game over", 0) > 0, unset.toString());
    }

    /**
     * The horizon lifted (2026-11-29 directive item 3, SEARCH_HORIZON_NONE): no simulation is cut at a turn boundary, and
     * the combat leaf is on (Forge AI) without being set, so lethal lines still reach the game's end.
     */
    @Test
    void withoutAHorizonNoSimulationIsCutAtTheTurnAndCombatPlaysOn() throws Exception {
        java.util.Map<String, Integer> none = killWithLeaf("search-horizon-none-0", null,
            magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NONE);
        assertTrue(none.keySet().stream().noneMatch(k -> k.startsWith("horizon")), none.toString());
        assertTrue(none.getOrDefault("combat leaf: game over", 0) > 0, none.toString());
        assertTrue(magicdosa.agent.search.SearchDepth.line().startsWith("depth sims="), magicdosa.agent.search.SearchDepth.line());
    }

    /**
     * A scry inside Preordain is searched from the anchor: the shadow put the shown cards on top when the real game showed
     * them, after the anchor was copied, so each copy deals them where the shadow has them at the root (before: every
     * simulation of such a root missed it, the copies showing other cards).
     */
    @Test
    void aScryIsSearchedWithTheCardsItShows() throws Exception {
        Scenario s = new Scenario("search-scry-0", 5, 0);
        s.seat(0).deck("Island", 30).deck("Preordain", 30)
            .library("Island", "Preordain", "Island", "Preordain", "Island", "Island")
            .hand("Preordain", "Preordain", "Preordain")
            .battlefield("Island", "Island");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        s.search = SearchConfig.of(24);
        ShadowGame.Result r = s.play(4);
        LiveShadow.Stats st = s.stats;
        String why = st.line();
        System.out.println("search scry scenario: " + why);
        assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
        assertEquals(st.simulations, st.backedUp, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /**
     * Narset, Parter of Veils' -2 looks at the top four and lets the seat take a noncreature, nonland card: the root
     * lists only the cards it may take, but the seat saw all four. The others were dealt anew in every copy, so the copies
     * offered other cards and no simulation met the root (gen1 Azorius search cell, 2026-12-12: 2 "search failed").
     */
    @Test
    void aDigIsSearchedWithEveryCardItShows() throws Exception {
        int roots = 0;
        StringBuilder why = new StringBuilder();
        for (String name : new String[] {"search-dig-0", "search-dig-1", "search-dig-2"}) {
            Scenario s = new Scenario(name, 5, 0);
            s.seat(0).deck("Island", 22).deck("Plains", 22).deck("Lightning Bolt", 12).deck("Narset, Parter of Veils", 4)
                .library("Island", "Lightning Bolt", "Plains", "Lightning Bolt", "Plains", "Island", "Island", "Plains")
                .hand()
                .battlefieldWith("Narset, Parter of Veils", "loyalty", 9)
                .battlefield("Island", "Plains");
            s.seat(1).deck("Forest", 60)
                .library("Forest", "Forest", "Forest", "Forest")
                .hand("Forest")
                .battlefield("Forest");
            s.search = SearchConfig.of(24);
            ShadowGame.Result r = s.play(4);
            LiveShadow.Stats st = s.stats;
            String line = st.line();
            System.out.println("search dig scenario " + name + ": " + line);
            roots += st.search.getOrDefault("root CHOOSE_CARDS", 0);
            why.append(name).append(": ").append(line).append("; ");
            assertEquals(st.simulations, st.backedUp, line);
            assertEquals(r.decisions, r.decisionsMatched, line);
        }
        assertTrue(roots > 0, "Narset's dig was never searched: " + why);
    }

    /**
     * 2026-11-30 (thread-mode run tr-5-g3, "replay differs at step 3", search failed): a fetch land cracked with Preordain
     * on the stack, then Preordain's scry. The scry root is searched from the anchor taken at the fetch's activation,
     * so each copy replays the fetch: its land choice by the card (the chosen land has a new ID since, and by index the
     * copy took another land), and after the fetch's shuffle the cards the scry shows go back where the shadow has them.
     * Before, no simulation of the scry root (or of the order of the bottom cards after it) met the root.
     */
    @Test
    void aScryAfterAFetchShuffleIsSearchedWithTheCardsItShows() throws Exception {
        Scenario s = new Scenario("search-fetch-scry-0", 5, 0);
        s.seat(0).deck("Island", 20).deck("Mountain", 10).deck("Scalding Tarn", 4).deck("Preordain", 26)
            .library("Mountain", "Preordain", "Island", "Island", "Preordain", "Mountain", "Island", "Preordain")
            .hand("Preordain")
            .battlefield("Island", "Island", "Scalding Tarn");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        boolean[] cast = {false};
        boolean[] cracked = {false};
        s.script = r -> {
            if (r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY || cracked[0]) {
                return null;
            }
            int pick = -1;
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                var c = r.getCandidates(i);
                if (!cast[0] && c.hasCastSpell()) {
                    pick = i; // Preordain (a sorcery: main phase, empty stack)
                    cast[0] = true;
                    break;
                }
                if (cast[0] && r.getObservation().getStackCount() > 0 && c.hasActivateAbility()
                        && !c.getActivateAbility().getManaAbility()) {
                    pick = i; // the fetch land, Preordain on the stack
                    cracked[0] = true;
                    break;
                }
            }
            boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
            for (int i = 0; i < r.getCandidatesCount() && pick < 0 && !cast[0] && main; i++) {
                var c = r.getCandidates(i);
                if (c.hasActivateAbility() && c.getActivateAbility().getManaAbility()) {
                    pick = i; // the decision layer offers a cast once the mana for it is in the pool
                }
            }
            if (pick < 0) {
                // until then the fetch stays: pass, or play the land in hand where nothing else is scripted
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasPlayLand()) {
                        pick = i;
                    }
                }
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasPass()) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        s.search = SearchConfig.of(12);
        ShadowGame.Result r = s.play(1);
        LiveShadow.Stats st = s.stats;
        String why = st.line() + " samples: " + r.samples;
        System.out.println("search fetch scry scenario: " + why);
        assertTrue(cracked[0], "the fetch was not cracked with Preordain on the stack: " + why);
        assertTrue(st.search.getOrDefault("replay: library shuffled before the root", 0) > 0, why);
        assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) >= 2, why); // the fetch's land and the scry
        assertEquals(st.simulations, st.backedUp, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
    }

    /**
     * With a leaf network, a walk that reaches the horizon inside the tree is valued by the network, never by Forge's
     * score (2026-11-28 user decision, protocol 16): since protocol 17 at the turn boundary itself, and the run records it.
     */
    @Test
    void theHorizonIsValuedByTheLeafNetwork() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        magicdosa.agent.model.Evaluator fake = new magicdosa.agent.model.Evaluator() {
            @Override
            public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, java.util.List<Integer> candidates,
                                       java.util.List<Integer> chosen) {
                calls.incrementAndGet();
                float[] p = new float[candidates.size()];
                java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
                return new Evaluation(p, 0.5);
            }

            @Override
            public void close() {
            }
        };
        magicdosa.agent.model.LeafNetwork.use(fake, "fake.onnx");
        try {
            Scenario s = burn("search-net-horizon");
            s.search = SearchConfig.of(24);
            ShadowGame.Result r = s.play(2);
            LiveShadow.Stats st = s.stats;
            String why = st.line() + " samples: " + r.samples;
            // protocol 17 default: the turn boundary itself is valued (no request with candidates is played on to)
            assertTrue(st.search.getOrDefault("horizon: boundary value", 0) > 0, why);
            assertEquals(0, st.search.getOrDefault("horizon: network", 0), why);
            assertEquals(0, st.search.getOrDefault("horizon", 0), why);
            assertTrue(calls.get() > 0, why);
            assertEquals(magicdosa.protocol.v1.LeafEvaluation.LEAF_EVALUATION_NETWORK_BOUNDARY,
                magicdosa.agent.search.SearchResult.recordedLeafEvaluation(s.search), why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    @Test
    void sameSeedSameSearches() throws Exception {
        String[] lines = new String[2];
        for (int i = 0; i < 2; i++) {
            Scenario s = burn("search-1");
            s.search = SearchConfig.of(4);
            s.play(1);
            lines[i] = s.stats.line();
        }
        assertEquals(lines[0], lines[1]);
    }

    /** {@link #burn} with sideboards (Izzet's and a green one); {@code companion}: seat 1 has Kaheera there. */
    private static Scenario burnWithSideboards(String name, boolean companion) {
        Scenario s = burn(name);
        s.seat(0).sideboard("Murktide Regent", 1).sideboard("Consign to Memory", 4).sideboard("Spell Pierce", 2)
            .sideboard("Tormod's Crypt", 2).sideboard("Brazen Borrower", 1).sideboard("Unholy Heat", 2);
        s.seat(1).sideboard("Force of Vigor", 2).sideboard("Endurance", 1).sideboard("High Noon", 2);
        if (companion) {
            s.seat(1).sideboard("Kaheera, the Orphanguard", 1);
        }
        return s;
    }

    /**
     * Copy-cost item 1: a search copy leaves the sideboards out when nothing can reach them, and searches exactly as
     * a copy with them (same answers, visits and values); with a companion in a sideboard every copy keeps them.
     */
    @Test
    void searchCopiesWithoutSideboardsSearchAsCopiesWithThem() throws Exception {
        boolean skip = GameCopier.SKIP_SIDEBOARD;
        try {
            String[] digest = new String[2];
            long[] skipped = new long[2];
            for (int i = 0; i < 2; i++) {
                GameCopier.SKIP_SIDEBOARD = i == 1;
                long before = GameCopier.SIDEBOARD_SKIPPED.sum();
                Scenario s = burnWithSideboards("search-sideboard", false);
                s.search = SearchConfig.of(6);
                ShadowGame.Result r = s.play(2);
                assertEquals(r.decisions, r.decisionsMatched, s.stats.line());
                digest[i] = s.searchDigest();
                skipped[i] = GameCopier.SIDEBOARD_SKIPPED.sum() - before;
            }
            System.out.println("sideboard skip: skipped copies " + skipped[1] + ", searches "
                + digest[0].lines().count());
            assertTrue(digest[0].lines().count() > 0);
            assertEquals(0, skipped[0]);
            assertTrue(skipped[1] > 0, "no copy left the sideboards out");
            assertEquals(digest[0], digest[1]);

            GameCopier.SKIP_SIDEBOARD = true;
            long before = GameCopier.SIDEBOARD_SKIPPED.sum();
            Scenario s = burnWithSideboards("search-sideboard-companion", true);
            s.search = SearchConfig.of(4);
            s.play(1);
            assertEquals(before, GameCopier.SIDEBOARD_SKIPPED.sum(), "a companion's sideboard was left out");
        } finally {
            GameCopier.SKIP_SIDEBOARD = skip;
        }
    }

    /**
     * 2026-12-02 (copy fidelity): an ability whose source left (a fetch land sacrificed to its own ability) and an
     * effect whose source moved (Expressive Iteration's play permission, the sorcery now in the graveyard) name the
     * source as the real game does in every copy's root.
     */
    @Test
    void aMovedSourceIsNamedAsTheRealGameNamesIt() throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            Scenario s = new Scenario("search-moved-source", 5, 0);
            s.seat(0).deck("Steam Vents", 30).deck("Expressive Iteration", 15).deck("Bloodstained Mire", 15)
                .library("Steam Vents", "Steam Vents", "Steam Vents", "Steam Vents", "Steam Vents")
                .hand("Expressive Iteration")
                .battlefield("Steam Vents", "Steam Vents", "Bloodstained Mire");
            s.seat(1).deck("Mountain", 60)
                .library("Mountain", "Mountain", "Mountain", "Mountain")
                .hand("Mountain")
                .battlefield("Mountain", "Mountain");
            s.search = SearchConfig.of(4);
            boolean[] cast = {false};
            boolean[] fetched = {false};
            s.script = r -> {
                if (r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY
                        || r.getObservation().getGame().getStep() != magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    return null;
                }
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    var c = r.getCandidates(i);
                    boolean pick = !cast[0] && c.hasCastSpell()
                        || cast[0] && !fetched[0] && r.getObservation().getStackCount() == 0 && c.hasActivateAbility()
                            && !c.getActivateAbility().getManaAbility();
                    if (pick) {
                        if (cast[0]) {
                            fetched[0] = true;
                        }
                        cast[0] = true;
                        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                            .setDecisionId(r.getDecisionId()).addChosen(i).build();
                    }
                }
                return null;
            };
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> diffs = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation")) {
                    diffs.put(k, v);
                }
            });
            String why = st.line() + " counts " + diffs + " samples: " + r.samples;
            System.out.println("moved source scenario: cast " + cast[0] + " fetched " + fetched[0] + " " + why);
            assertTrue(cast[0] && fetched[0], why);
            assertTrue(diffs.keySet().stream().noneMatch(k -> k.startsWith("root observation content diff") && k.contains("source_id")), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Full P4 (2026-12-02): a prowess trigger whose Monk token was killed in response (the token ceased to exist) is
     * copied with the token's last known information, so the priority decision above it is searched, not delegated.
     * Seat 0 casts two spells (Cori-Steel Cutter's flurry makes the Monk), a third (the Monk's prowess triggers), and in
     * response a fourth at the Monk.
     */
    @Test
    void aTriggerWhoseSourceLeftTheGameIsCopied() throws Exception {
        Scenario s = new Scenario("search-gone-source", 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 26).deck("Cori-Steel Cutter", 4)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt")
            .battlefield("Mountain", "Mountain", "Mountain", "Mountain", "Mountain", "Cori-Steel Cutter");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest");
        s.seat(1).life = 40;
        s.search = SearchConfig.of(4);
        int[] bolts = {0};
        boolean[] atMonk = {false};
        s.script = r -> {
            var o = r.getObservation();
            if (o.getGame().getStep() != magicdosa.protocol.v1.Step.STEP_MAIN1) {
                return null;
            }
            long monk = o.getObjectsList().stream()
                .filter(g -> g.getZone() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
                    && g.getCharacteristics().getName().startsWith("Monk"))
                .mapToLong(magicdosa.protocol.v1.GameObject::getId).findFirst().orElse(0);
            boolean prowessWaiting = o.getStackList().stream()
                .anyMatch(x -> x.getAbility().hasKeyword() && x.getAbility().getKeyword().getName().equals("prowess"));
            int pick = -1;
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                // two spells with an empty stack (the second makes the Monk), a third once the Monk is there, then one
                // at the Monk while its prowess trigger waits
                boolean cast = bolts[0] < 2 && o.getStackCount() == 0
                    || bolts[0] == 2 && monk != 0 && o.getStackCount() == 0
                    || bolts[0] == 3 && monk != 0 && prowessWaiting;
                for (int i = 0; i < r.getCandidatesCount() && cast && pick < 0; i++) {
                    if (r.getCandidates(i).hasCastSpell()) {
                        pick = i;
                        bolts[0]++;
                        atMonk[0] = bolts[0] == 4;
                    }
                }
                for (int i = 0; i < r.getCandidatesCount() && pick < 0 && bolts[0] < 4; i++) {
                    if (r.getCandidates(i).hasPass()) {
                        pick = i; // let the stack resolve until the next step of the script
                    }
                }
            } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    var t = r.getCandidates(i).getTarget();
                    if (atMonk[0] ? t.getEntityId() == monk && monk != 0 : t.hasPlayerSeat() && t.getPlayerSeat() == 1) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> out = new java.util.TreeMap<>(st.search);
            st.delegated.forEach((k, v) -> out.put("delegated " + k, v));
            String why = "bolts " + bolts[0] + " " + st.line() + " counts " + out + " samples: " + r.samples;
            System.out.println("gone source scenario: " + why);
            assertEquals(4, bolts[0], why);
            assertTrue(out.keySet().stream().noneMatch(k -> k.contains("left the game")), why);
            assertEquals(0, out.getOrDefault("delegated: stack holds what a copy cannot", 0), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Copy fidelity (2026-12-02): Expressive Iteration's choices are searched from the anchor at the cast, after a
     * Dragon's Rage Channeler surveil milled the top card and the hand pick took one of the three cards looked at. Each
     * copy deals those cards where they were at the anchor (ForgeSearchGame, Anchor.tops from the record), so its root
     * shows what the real one does. The library IDs are salted, as in a real game: with the earlier guess (the cards
     * that left on top in the shadow's sampled order, {@code ForgeSearchGame.ANCHOR_ORDER} off) the copies' roots show
     * other cards (trig2-1-g2: 4 roots).
     */
    @Test
    void anAnchoredCopyDealsTheLibraryAsItWasAtTheAnchor() throws Exception {
        boolean before = magicdosa.agent.search.ForgeSearchGame.ANCHOR_ORDER;
        try {
            java.util.Map<String, java.util.Map<String, Integer>> guessed = new java.util.TreeMap<>();
            // two hand picks, each with a salt where the earlier guess put the cards that left in another order
            for (String[] c : java.util.List.of(new String[] {"Preordain", "-d"}, new String[] {"Lightning Bolt", "-b"})) {
                magicdosa.agent.search.ForgeSearchGame.ANCHOR_ORDER = true;
                java.util.Map<String, Integer> diffs = anchoredLibrary(c[0], true, c[1]);
                assertTrue(diffs.isEmpty(), c[0] + c[1] + ": " + diffs);
                magicdosa.agent.search.ForgeSearchGame.ANCHOR_ORDER = false;
                guessed.put(c[0] + c[1], anchoredLibrary(c[0], false, c[1]));
            }
            // the earlier guess shows other cards in both (the cards that left go on top in the sampled order)
            assertTrue(guessed.values().stream().allMatch(d -> d.keySet().stream().anyMatch(k -> k.contains("zone"))),
                "the guess matched: " + guessed);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.ANCHOR_ORDER = before;
        }
    }

    /**
     * Copy fidelity (2026-12-02): Expressive Iteration's play permission ends when the exiled card is cast (its
     * ForgetOnMoved / ForgetOnCast triggers). A copy anchored before that cast holds the effect card; with its triggers
     * copied the effect ends in the copy too, so the Channeler's surveil root after the cast shows no effect, as the real
     * one does (salt -b: the exiled card is the Lightning Bolt cast next). Without them ({@code
     * GameCopier.COPY_EFFECT_TRIGGERS} off) every copy kept the effect.
     */
    @Test
    void anEffectEndsInACopyWhenItsCardIsCast() throws Exception {
        boolean before = GameCopier.COPY_EFFECT_TRIGGERS;
        try {
            GameCopier.COPY_EFFECT_TRIGGERS = true;
            java.util.Map<String, Integer> diffs = anchoredLibrary("Preordain", true, "-b");
            assertTrue(diffs.isEmpty(), "with the effect's triggers: " + diffs);
            GameCopier.COPY_EFFECT_TRIGGERS = false;
            java.util.Map<String, Integer> without = anchoredLibrary("Preordain", false, "-b");
            assertTrue(without.keySet().stream().anyMatch(k -> k.contains("only in copy: Effect")),
                "without the effect's triggers: " + without);
        } finally {
            GameCopier.COPY_EFFECT_TRIGGERS = before;
        }
    }

    /** The root-observation counts of an Expressive Iteration whose hand pick is {@code handPick}. */
    private static java.util.Map<String, Integer> anchoredLibrary(String handPick, boolean strict, String salt)
            throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            Scenario s = new Scenario("search-anchor-order-" + handPick.replace(' ', '-') + salt, 5, 0);
            s.saltedLibraryIds = true;
            s.seat(0).deck("Steam Vents", 24).deck("Expressive Iteration", 12).deck("Lightning Bolt", 8)
                .deck("Monastery Swiftspear", 8).deck("Preordain", 4).deck("Dragon's Rage Channeler", 4)
                .library("Steam Vents", "Steam Vents", "Lightning Bolt", "Monastery Swiftspear", "Preordain", "Steam Vents")
                .hand("Expressive Iteration")
                .battlefield("Steam Vents", "Steam Vents", "Dragon's Rage Channeler");
            s.seat(1).deck("Mountain", 60)
                .library("Mountain", "Mountain", "Mountain", "Mountain")
                .hand("Mountain")
                .battlefield("Mountain", "Mountain");
            s.search = SearchConfig.of(4);
            boolean[] cast = {false};
            boolean[] picked = {false};
            s.script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        long id = r.getCandidates(i).getCastSpell().getCardId();
                        if (r.getCandidates(i).hasCastSpell() && r.getObservation().getObjectsList().stream()
                                .anyMatch(o -> o.getId() == id && o.getCharacteristics().getName().equals("Expressive Iteration"))) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                        && r.getContext().getEnginePrompt().toLowerCase().contains("surveil")) {
                    pick = 0; // the Channeler's surveil: the top card to the graveyard (a second card off the top)
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                        && (r.getContext().getEnginePrompt().toLowerCase().contains("hand")
                            || r.getContext().getEnginePrompt().equals("chooseEntitiesForEffect"))
                        && !picked[0]) {
                    picked[0] = true;
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        long id = r.getCandidates(i).getCardId();
                        if (r.getObservation().getObjectsList().stream()
                                .anyMatch(o -> o.getId() == id && o.getCharacteristics().getName().equals(handPick))) {
                            pick = i;
                        }
                    }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> diffs = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff") || k.startsWith("problem")) {
                    diffs.put(k, v);
                }
            });
            String why = handPick + ": " + st.line() + " diffs " + diffs + " samples: " + r.samples;
            System.out.println("anchor order scenario: " + why);
            assertTrue(cast[0], why);
            assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
            if (strict) {
                assertTrue(st.search.getOrDefault("root observation: same as the real one", 0) > 0, why);
                assertEquals(r.decisions, r.decisionsMatched, why);
            }
            return diffs;
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Copy fidelity (2026-12-02): a fetch land's search is searched from the anchor at the activation, with a land known
     * at the bottom of the library (Expressive Iteration put it there). The search's looks are still open at the root
     * (its shuffle comes after the choice): they are not top cards, so the known land stays at the bottom in every copy
     * (trig2-1-g1: with them counted as top cards, the copies moved it to the top). {@code ShadowGame.OPEN_LOOKS_OUT}
     * off: the looks counted, the copies' roots show the land elsewhere.
     */
    @Test
    void aSearchesLooksAreNotTopCardsOfTheAnchor() throws Exception {
        boolean before = ShadowGame.OPEN_LOOKS_OUT;
        boolean searchBefore = ShadowGame.SEARCH_LOOKS_OUT;
        try {
            ShadowGame.OPEN_LOOKS_OUT = true;
            ShadowGame.SEARCH_LOOKS_OUT = true;
            java.util.Map<String, Integer> diffs = searchAfterBottom(true);
            assertTrue(diffs.keySet().stream().noneMatch(k -> k.contains("library_position")), "open looks out: " + diffs);
            // 12-03: the fetched Steam Vents asks payUnlessCost inside the search's resolution, before its shuffle; the
            // search's looks are known from the shadow there (SEARCH_LOOKS_OUT), not only while still open
            ShadowGame.OPEN_LOOKS_OUT = false;
            ShadowGame.SEARCH_LOOKS_OUT = false;
            java.util.Map<String, Integer> counted = searchAfterBottom(false);
            assertTrue(counted.keySet().stream().anyMatch(k -> k.contains("library_position")), "open looks counted: " + counted);
        } finally {
            ShadowGame.OPEN_LOOKS_OUT = before;
            ShadowGame.SEARCH_LOOKS_OUT = searchBefore;
        }
    }

    /** The root-observation content diffs of a fetch land's search after Expressive Iteration bottomed a Steam Vents. */
    private static java.util.Map<String, Integer> searchAfterBottom(boolean strict) throws Exception {
        boolean check = magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        try {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
            Scenario s = new Scenario("search-open-looks", 5, 0);
            s.saltedLibraryIds = true;
            s.seat(0).deck("Steam Vents", 30).deck("Expressive Iteration", 10).deck("Bloodstained Mire", 8)
                .deck("Lightning Bolt", 6).deck("Monastery Swiftspear", 6)
                .library("Steam Vents", "Lightning Bolt", "Steam Vents", "Monastery Swiftspear", "Lightning Bolt")
                .hand("Expressive Iteration")
                .battlefield("Steam Vents", "Steam Vents", "Bloodstained Mire");
            s.seat(1).deck("Mountain", 60)
                .library("Mountain", "Mountain", "Mountain", "Mountain")
                .hand("Mountain")
                .battlefield("Mountain", "Mountain");
            s.search = SearchConfig.of(4);
            int[] step = {0}; // 0: cast EI, 1: hand pick, 2: bottom pick, 3: activate the Mire, 4: done
            s.script = r -> {
                var o = r.getObservation();
                java.util.function.Function<String, Integer> named = name -> {
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        var c = r.getCandidates(i);
                        long id = c.hasCastSpell() ? c.getCastSpell().getCardId() : c.hasActivateAbility()
                            ? c.getActivateAbility().getSourceId() : c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
                        if (c.hasActivateAbility() && c.getActivateAbility().getManaAbility()) {
                            continue;
                        }
                        if (o.getObjectsList().stream().anyMatch(g -> g.getId() == id && g.getCharacteristics().getName().equals(name))) {
                            return i;
                        }
                    }
                    return -1;
                };
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] < 4) {
                    boolean free = o.getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1 && o.getStackCount() == 0;
                    if (free && step[0] == 0) {
                        pick = named.apply("Expressive Iteration");
                    } else if (free && step[0] == 3) {
                        pick = named.apply("Bloodstained Mire");
                    }
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasPass()) {
                            return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                                .setDecisionId(r.getDecisionId()).addChosen(i).build(); // nothing else before the search
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                        && (step[0] == 1 || step[0] == 2)) {
                    pick = named.apply(step[0] == 1 ? "Lightning Bolt" : "Steam Vents");
                }
                if (pick >= 0) {
                    step[0]++;
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> diffs = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff") || k.startsWith("problem")) {
                    diffs.put(k, v);
                }
            });
            String why = "step " + step[0] + " " + st.line() + " diffs " + diffs + " samples: " + r.samples;
            System.out.println("open looks scenario: " + why);
            assertTrue(step[0] >= 4, why);
            if (strict) {
                assertEquals(r.decisions, r.decisionsMatched, why);
            }
            return diffs;
        } finally {
            magicdosa.agent.search.ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Replay fidelity (12-13, lh-15-g1 decision 150): a fetch land's search shuffles the library inside the anchored turn,
     * then Dragon's Rage Channeler's surveil puts the top card into the graveyard and Expressive Iteration takes Lava Dart
     * into the hand; the roots after (the Iteration's bottom pick) replay the shuffle. The copy puts the cards taken after
     * it on top in the record's order ({@code ForgeSearchGame.SHUFFLE_ORDER}), so the replayed surveil sees the recorded
     * card. Off: they go on top in the shuffled order, the surveil sometimes bins Lava Dart, and its flashback asks a
     * priority the game never had ("replay differs ... asked PRIORITY").
     */
    @Test
    void cardsTakenAfterAShuffleInTheAnchoredTurnKeepTheRecordsOrder() throws Exception {
        boolean before = magicdosa.agent.search.ForgeSearchGame.SHUFFLE_ORDER;
        try {
            magicdosa.agent.search.ForgeSearchGame.SHUFFLE_ORDER = true;
            java.util.Map<String, Integer> fixed = shuffleInTheAnchoredTurn(true);
            assertTrue(fixed.keySet().stream().noneMatch(k -> k.contains("replay differs")), "in the record's order: " + fixed);
            magicdosa.agent.search.ForgeSearchGame.SHUFFLE_ORDER = false;
            java.util.Map<String, Integer> shuffled = shuffleInTheAnchoredTurn(false);
            assertTrue(shuffled.keySet().stream().anyMatch(k -> k.contains("replay differs")), "in the shuffled order: " + shuffled);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.SHUFFLE_ORDER = before;
        }
    }

    /** The problems and root-observation diffs of the searches after a fetch, a surveil and Expressive Iteration's hand pick. */
    private static java.util.Map<String, Integer> shuffleInTheAnchoredTurn(boolean strict) throws Exception {
        Scenario s = new Scenario("search-shuffle-order", 5, 0);
        s.saltedLibraryIds = true;
        s.seat(0).deck("Steam Vents", 30).deck("Expressive Iteration", 10).deck("Bloodstained Mire", 8)
            .deck("Lava Dart", 8).deck("Dragon's Rage Channeler", 4).deck("Mountain", 4)
            .library("Steam Vents", "Lava Dart", "Steam Vents", "Steam Vents", "Steam Vents")
            .hand("Expressive Iteration")
            .battlefield("Steam Vents", "Mountain", "Bloodstained Mire", "Dragon's Rage Channeler");
        s.seat(1).deck("Mountain", 60)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Mountain");
        s.search = SearchConfig.of(4);
        int[] step = {0}; // 0: cast EI, 1: activate the Mire (EI on the stack), 2: fetch, 3: surveil, 4: hand pick, 5: done
        s.script = r -> {
            var o = r.getObservation();
            java.util.function.Function<String, Integer> named = name -> {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    var c = r.getCandidates(i);
                    long id = c.hasCastSpell() ? c.getCastSpell().getCardId() : c.hasActivateAbility()
                        ? c.getActivateAbility().getSourceId() : c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
                    if (c.hasActivateAbility() && c.getActivateAbility().getManaAbility()) {
                        continue;
                    }
                    if (o.getObjectsList().stream().anyMatch(g -> g.getId() == id && g.getCharacteristics().getName().equals(name))) {
                        return i;
                    }
                }
                return -1;
            };
            int pick = -1;
            var type = r.getType();
            String prompt = r.getContext().getEnginePrompt().toLowerCase();
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] == 0
                    && o.getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1 && o.getStackCount() == 0) {
                pick = named.apply("Expressive Iteration");
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] == 1 && o.getStackCount() > 0) {
                pick = named.apply("Bloodstained Mire");
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 2) {
                pick = named.apply("Steam Vents");
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 3
                    && prompt.contains("graveyard")) {
                pick = 0; // the Channeler's surveil: the top card to the graveyard
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 4
                    && (prompt.contains("hand") || prompt.equals("choosentitiesforeffect") || prompt.contains("chooseentities"))) {
                pick = named.apply("Lava Dart");
                if (pick < 0) {
                    pick = 0;
                }
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] < 5) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasPass()) {
                        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                            .setDecisionId(r.getDecisionId()).addChosen(i).build(); // nothing else in between
                    }
                }
            }
            if (pick >= 0) {
                step[0]++;
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> out = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff") || k.startsWith("problem") || k.contains("shuffled before")) {
                    out.put(k, v);
                }
            });
            String why = "step " + step[0] + " " + st.line() + " counts " + out + " samples: " + r.samples;
            System.out.println("shuffle order scenario: " + why);
            assertTrue(step[0] >= 5, why);
            assertTrue(st.search.getOrDefault("replay: library shuffled before the root", 0) > 0, why);
            if (strict) {
                assertEquals(r.decisions, r.decisionsMatched, why);
            }
            return out;
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Replay fidelity (12-13, sfAzoriousControl-8-g1 decision 153): with Arid Mesa's ability on the stack, Monumental Henge
     * looks at the top five (no historic card among them: no choice), then the Mesa's search shuffles the library and the
     * fetched Meticulous Archive's surveil is the root. At the root the five are somewhere in the shuffled library, unseen
     * there, yet the root seat saw them on top at the anchor: they go back there ({@code ForgeSearchGame.OWN_LOOKS_ON_TOP}).
     * Off: the copy deals its top five at random, a Narset among them makes the Henge ask a choice the game never had
     * ("replay differs ... recorded CHOOSE_CARDS/n, asked CHOOSE_CARDS/1").
     */
    @Test
    void ownDigLooksBeforeAShuffleGoBackOnTop() throws Exception {
        boolean before = magicdosa.agent.search.ForgeSearchGame.OWN_LOOKS_ON_TOP;
        try {
            magicdosa.agent.search.ForgeSearchGame.OWN_LOOKS_ON_TOP = true;
            java.util.Map<String, Integer> fixed = digThenFetch(true);
            assertTrue(fixed.keySet().stream().noneMatch(k -> k.contains("replay differs")), "placed: " + fixed);
            magicdosa.agent.search.ForgeSearchGame.OWN_LOOKS_ON_TOP = false;
            java.util.Map<String, Integer> dealt = digThenFetch(false);
            assertTrue(dealt.keySet().stream().anyMatch(k -> k.contains("replay differs")), "dealt at random: " + dealt);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.OWN_LOOKS_ON_TOP = before;
        }
    }

    /**
     * Audit 12-14 S1: a look only the other seat made at the root seat's library (Mishra's Bauble in response to the
     * root seat's Thoughtseize) tells the root seat which object is on top, not what it is. The Thoughtseize choice is
     * searched from the anchor at the cast; its copies must not put that top card back where it really is (that would
     * fix the real card on top in every copy). With ownLooksOnTop 9ef4c805 it did.
     */
    @Test
    void theOtherSeatsLookAtOurTopCardIsNotPutBackOnTop() throws Exception {
        Scenario s = new Scenario("search-other-seat-look", 5, 0);
        s.seat(0).deck("Swamp", 40).deck("Thoughtseize", 20)
            .library("Thoughtseize", "Swamp", "Swamp", "Swamp", "Swamp")
            .hand("Thoughtseize")
            .battlefield("Swamp"); // nothing to do after the cast: seat 0's later priorities pass unasked
        s.seat(1).deck("Mountain", 46).deck("Mishra's Bauble", 4).deck("Expressive Iteration", 6).deck("Lightning Bolt", 4)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Expressive Iteration", "Lightning Bolt") // two to choose from, no land to cast them
            .battlefield("Mishra's Bauble");
        s.search = SearchConfig.of(2);
        s.script = r -> {
            int pick = -1;
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasTarget() && r.getCandidates(i).getTarget().hasPlayerSeat()
                            && r.getCandidates(i).getTarget().getPlayerSeat() == 1) {
                        pick = i;
                    }
                }
            } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasCastSpell() && r.getObservation().getStackCount() == 0) {
                        pick = i; // Thoughtseize
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        boolean[] looked = {false};
        s.seat1Script = r -> {
            int pick = -1;
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !looked[0]
                    && r.getObservation().getStackCount() > 0) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasActivateAbility() && !r.getCandidates(i).getActivateAbility().getManaAbility()) {
                        pick = i; // the Bauble, in response to Thoughtseize
                        looked[0] = true;
                    }
                }
            } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasTarget() && r.getCandidates(i).getTarget().hasPlayerSeat()
                            && r.getCandidates(i).getTarget().getPlayerSeat() == 0) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            String why = "looked " + looked[0] + " " + st.line() + " counts " + st.search + " samples: " + r.samples;
            System.out.println("other seat's look scenario: " + why);
            assertTrue(looked[0], why);
            // seat 0's stream shows that seat 1 looked at seat 0's top card, unnamed
            assertTrue(s.events.stream().anyMatch(e -> e.hasCardRevealed()
                && e.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                && e.getCardRevealed().getOracleId().isEmpty()), why);
            assertTrue(st.search.getOrDefault("root CHOOSE_CARDS", 0) > 0, why);
            assertEquals(0, st.search.getOrDefault("anchor: own look put back on top", 0), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Audit 12-14 S2: in a search copy the other seat's requests carry the same public match context as the root seat's
     * (game number, score, every seat's registered 60 and 15), from that seat's side: its own 60 in this game as its
     * current deck, the root seat's current deck not shown. Before, the copy built it from the shadow's decks, where each
     * seat's main is its current 60: in game 2 the other seat saw the root seat's sideboarding.
     */
    @Test
    void theOtherSeatInACopySeesTheRealPublicMatchContext() throws Exception {
        Scenario s = new Scenario("search-copy-match-context", 5, 0);
        s.gameNumber = 2;
        s.gamesWon = new int[] {0, 1};
        // both seats sideboarded after game 1: four Bolts in for four lands
        s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 15).deck("Monastery Swiftspear", 15)
            .registeredMain("Mountain", 34).registeredMain("Lightning Bolt", 11).registeredMain("Monastery Swiftspear", 15)
            .sideboard("Lightning Bolt", 4)
            .library("Mountain", "Lightning Bolt", "Mountain", "Monastery Swiftspear", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Monastery Swiftspear", "Mountain")
            .battlefield("Mountain", "Mountain");
        s.seat(1).deck("Mountain", 40).deck("Lightning Bolt", 20)
            .registeredMain("Mountain", 44).registeredMain("Lightning Bolt", 16)
            .sideboard("Lightning Bolt", 4)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt", "Mountain")
            .battlefield("Mountain", "Mountain");
        s.search = SearchConfig.of(4);
        java.util.List<magicdosa.protocol.v1.DecisionRequest> asked = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        magicdosa.agent.search.ForgeSearchGame.COPY_REQUEST_TRACE = asked::add;
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            magicdosa.adapter.forge.CardKeys k = Scenario.keys();
            java.util.function.BiFunction<String, Integer, magicdosa.protocol.v1.CardCount> card = (n, c) ->
                magicdosa.protocol.v1.CardCount.newBuilder().setOracleId(k.oracleIdByName(n)).setCount(c).build();
            java.util.Set<magicdosa.protocol.v1.CardCount> main0 = java.util.Set.of(card.apply("Mountain", 34),
                card.apply("Lightning Bolt", 11), card.apply("Monastery Swiftspear", 15));
            java.util.Set<magicdosa.protocol.v1.CardCount> main1 = java.util.Set.of(card.apply("Mountain", 44),
                card.apply("Lightning Bolt", 16));
            int[] bySeat = new int[2];
            java.util.List<String> wrong = new java.util.ArrayList<>();
            synchronized (asked) {
                for (magicdosa.protocol.v1.DecisionRequest q : asked) {
                    int seat = (int) q.getSeat();
                    bySeat[seat]++;
                    magicdosa.protocol.v1.MatchContext m = q.getObservation().getMatch();
                    String why = "seat " + seat + ": " + com.google.protobuf.TextFormat.shortDebugString(m);
                    boolean ok = m.getGameNumber() == 2 && m.getPlayersCount() == 2
                        && m.getPlayers(0).getGamesWon() == 0 && m.getPlayers(1).getGamesWon() == 1
                        && new java.util.HashSet<>(m.getPlayers(0).getMainList()).equals(main0)
                        && new java.util.HashSet<>(m.getPlayers(1).getMainList()).equals(main1)
                        // the other seat: its own 60 in this game, not the root seat's (the scenario's snapshot sets no
                        // current deck for the root seat itself)
                        && (seat == 0 || m.getPlayers(0).getCurrentDeckCount() == 0
                            && m.getPlayers(1).getCurrentDeckList().stream().mapToInt(magicdosa.protocol.v1.CardCount::getCount).sum() == 60);
                    if (!ok && wrong.size() < 3) {
                        wrong.add(why);
                    }
                }
            }
            String why = "asked by seat " + java.util.Arrays.toString(bySeat) + " " + s.stats.line() + " wrong: " + wrong;
            System.out.println("copy match context scenario: " + why);
            assertTrue(bySeat[0] > 0 && bySeat[1] > 0, why);
            assertTrue(wrong.isEmpty(), why);
            assertEquals(r.decisions, r.decisionsMatched, why);
        } finally {
            magicdosa.agent.search.ForgeSearchGame.COPY_REQUEST_TRACE = null;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /** The problems of the searches after Monumental Henge's look and Arid Mesa's search, both in one priority round. */
    private static java.util.Map<String, Integer> digThenFetch(boolean strict) throws Exception {
        Scenario s = new Scenario("search-dig-then-fetch", 5, 0);
        s.saltedLibraryIds = true;
        s.seat(0).deck("Island", 20).deck("Plains", 10).deck("Meticulous Archive", 4).deck("Narset, Parter of Veils", 8)
            .deck("Monumental Henge", 4).deck("Arid Mesa", 4)
            .library("Island", "Island", "Island", "Island", "Island", "Meticulous Archive",
                "Narset, Parter of Veils", "Narset, Parter of Veils", "Narset, Parter of Veils", "Narset, Parter of Veils")
            .hand("Island")
            .battlefield("Plains", "Plains", "Plains", "Plains", "Monumental Henge", "Arid Mesa");
        s.seat(1).deck("Mountain", 60)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain", "Mountain");
        s.search = SearchConfig.of(4);
        int[] step = {0}; // 0: crack the Mesa, 1: the Henge's look (the Mesa on the stack), 2: fetch, 3: surveil, 4: done
        s.script = r -> {
            var o = r.getObservation();
            java.util.function.Function<String, Integer> named = name -> {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    var c = r.getCandidates(i);
                    long id = c.hasCastSpell() ? c.getCastSpell().getCardId() : c.hasActivateAbility()
                        ? c.getActivateAbility().getSourceId() : c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
                    if (c.hasActivateAbility() && c.getActivateAbility().getManaAbility()) {
                        continue;
                    }
                    if (o.getObjectsList().stream().anyMatch(g -> g.getId() == id && g.getCharacteristics().getName().equals(name))) {
                        return i;
                    }
                }
                return -1;
            };
            int pick = -1;
            var type = r.getType();
            String prompt = r.getContext().getEnginePrompt().toLowerCase();
            if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] == 0 && r.getSeat() == 0
                    && o.getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1 && o.getStackCount() == 0) {
                pick = named.apply("Arid Mesa");
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] == 1 && r.getSeat() == 0
                    && o.getStackCount() > 0) {
                pick = named.apply("Monumental Henge");
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 2) {
                pick = named.apply("Meticulous Archive");
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 3
                    && prompt.contains("graveyard")) {
                pick = 0; // the Archive's surveil: the top card to the graveyard
            } else if (type == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] < 4) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getCandidates(i).hasPass()) {
                        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                            .setDecisionId(r.getDecisionId()).addChosen(i).build(); // nothing else in between
                    }
                }
            }
            if (pick >= 0) {
                step[0]++;
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        magicdosa.agent.model.LeafNetwork.use(new FlatNetwork(), "flat");
        try {
            ShadowGame.Result r = s.play(1);
            LiveShadow.Stats st = s.stats;
            java.util.Map<String, Integer> out = new java.util.TreeMap<>();
            st.search.forEach((k, v) -> {
                if (k.startsWith("root observation content diff") || k.startsWith("problem") || k.contains("shuffled before")) {
                    out.put(k, v);
                }
            });
            String why = "step " + step[0] + " " + st.line() + " counts " + out + " samples: " + r.samples;
            System.out.println("dig then fetch scenario: " + why);
            assertTrue(step[0] >= 4, why);
            assertTrue(st.search.getOrDefault("replay: library shuffled before the root", 0) > 0, why);
            if (strict) {
                assertEquals(r.decisions, r.decisionsMatched, why);
            }
            return out;
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Search noise (2026-12-05, metrics/search-noise-1205.md): a fetch whose arms the value network values within a hair
     * of each other. The prior puts 90% on the lands; the network's value grows by 0.002 for each card left in the root
     * seat's library, so finding nothing ("done") is valued 0.002 above either land at the turn boundary, every
     * simulation alike (a flat, deterministic tie, as the traced Izzet fetches were). The plain min-max stretch makes
     * that 0.002 the whole sigma range and "done" wins over the prior; the root's normalizer floor
     * ({@link SearchConfig.Gumbel#Q_FLOOR}, the default) keeps it 0.002 / floor of the range, so the prior's land wins.
     */
    @Test
    void aFetchFindsALandOnAFlatValueTie() throws Exception {
        assertTrue(fetchPick("search-fetch-tie-0", 0).isEmpty(), "the plain stretch: done wins the 0.002 edge");
        assertEquals(1, fetchPick("search-fetch-tie-1", SearchConfig.Gumbel.Q_FLOOR).size(),
            "the floored stretch: the prior's land");
    }

    /** The search's answer at the fetch's land choice, with the root's normalizer floor {@code qFloor}. */
    private static java.util.List<Integer> fetchPick(String name, double qFloor) throws Exception {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Island", 25).deck("Mountain", 25).deck("Scalding Tarn", 10)
            .library("Mountain", "Island", "Mountain", "Island", "Mountain", "Island")
            .battlefield("Island", "Mountain", "Scalding Tarn");
        s.seat(1).deck("Forest", 60)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest");
        boolean[] cracked = {false};
        s.script = r -> {
            if (r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                return null; // the fetch's land choice is the search's
            }
            int pick = -1;
            for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                var c = r.getCandidates(i);
                if (!cracked[0] && c.hasActivateAbility() && !c.getActivateAbility().getManaAbility()) {
                    pick = i;
                    cracked[0] = true;
                }
            }
            for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                if (r.getCandidates(i).hasPass()) {
                    pick = i;
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        s.search = SearchConfig.of(12).perCandidate(12, 1).withGumbel(new SearchConfig.Gumbel(false,
            SearchConfig.Gumbel.MAX_K, SearchConfig.Gumbel.C_VISIT, SearchConfig.Gumbel.C_SCALE, true, true, qFloor, 0,
            SearchConfig.Gumbel.PRIOR_MIX));
        magicdosa.agent.model.LeafNetwork.use(new magicdosa.agent.model.Evaluator() {
            @Override
            public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, java.util.List<Integer> candidates,
                                       java.util.List<Integer> chosen) {
                float[] p = new float[candidates.size()];
                int lands = 0;
                for (int c : candidates) {
                    lands += c >= 0 ? 1 : 0;
                }
                boolean choice = request.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                    && lands < candidates.size() && lands > 0;
                for (int i = 0; i < p.length; i++) {
                    p[i] = !choice ? 1f / p.length : candidates.get(i) < 0 ? 0.1f : 0.9f / lands;
                }
                int library = request.getObservation().getPlayers(request.getSeat()).getLibrarySize();
                return new Evaluation(p, request.getSeat() == 0 ? 0.5 + 0.002 * library : 0.5);
            }

            @Override
            public void close() {
            }
        }, "fetch-tie");
        try {
            s.play(1);
            assertTrue(cracked[0], "the fetch was not cracked: " + s.stats.line());
            for (int i = 0; i < s.requests.size(); i++) {
                if (s.requests.get(i).getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                    var resp = s.responses.get(i);
                    System.out.println(name + ": answer " + resp.getChosenList() + " " + resp.getStepsList().stream()
                        .map(st -> com.google.protobuf.TextFormat.shortDebugString(st)).toList());
                    assertTrue(resp.getSteps(0).getMethod().hasRan(), "the land choice was not searched");
                    return resp.getChosenList();
                }
            }
            throw new AssertionError("no land choice: " + s.stats.line());
        } finally {
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Subtree carry-over end to end (2026-12-06, item E): seat 0 bolts the opponent three times in one main phase; the
     * other seat holds nothing it can answer with, so after each cast it only passes and the next decision (the target,
     * the next cast) is in the previous search's tree. Some roots carry, every answer is legal (no refusal, every
     * shadow decision matched, no search failure), and carry off searches every root afresh.
     */
    @Test
    void consecutiveOwnDecisionsCarryTheSubtree() throws Exception {
        boolean was = magicdosa.agent.search.SubtreeCarry.ON;
        magicdosa.agent.search.SubtreeCarry.DEBUG = Boolean.parseBoolean(System.getenv().getOrDefault("CARRY_DEBUG", "false"));
        magicdosa.agent.model.LeafNetwork.use(new magicdosa.agent.model.Evaluator() {
            @Override
            public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, java.util.List<Integer> candidates,
                                       java.util.List<Integer> chosen) {
                float[] p = new float[candidates.size()];
                java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
                int life = request.getObservation().getPlayersList().stream().filter(x -> x.getSeat() == 1)
                    .mapToInt(magicdosa.protocol.v1.PlayerState::getLife).findFirst().orElse(20);
                double v = Math.max(0.05, Math.min(0.95, 0.9 - 0.03 * life));
                return new Evaluation(p, request.getSeat() == 0 ? v : 1 - v);
            }

            @Override
            public void close() {
            }
        }, "carry-burn");
        try {
            int[] carried = new int[2];
            int[] searched = new int[2];
            for (int i = 0; i < 2; i++) {
                magicdosa.agent.search.SubtreeCarry.ON = i == 0;
                Scenario s = new Scenario("search-carry-" + i, 5, 0);
                s.seat(0).deck("Mountain", 30).deck("Lightning Bolt", 30)
                    .library("Mountain", "Mountain", "Mountain", "Mountain")
                    .hand("Lightning Bolt", "Lightning Bolt", "Lightning Bolt")
                    .battlefield("Mountain", "Mountain", "Mountain");
                s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest", "Forest").hand("Forest")
                    .battlefield("Forest");
                s.search = SearchConfig.of(12).perCandidate(12, 1);
                ShadowGame.Result r = s.play(1);
                String why = s.stats.line() + " samples: " + r.samples;
                System.out.println("carry scenario " + i + ": " + why);
                assertEquals(r.decisions, r.decisionsMatched, why);
                assertTrue(s.sessionStats.rejected().isEmpty(), "refusals: " + s.sessionStats.rejected());
                assertEquals(0, s.stats.withoutShadow.values().stream().mapToInt(Integer::intValue).sum(),
                    "without shadow: " + s.stats.withoutShadow);
                assertEquals(0, s.stats.shadowErrors, why);
                for (magicdosa.protocol.v1.DecisionResponse resp : s.responses) {
                    for (magicdosa.protocol.v1.DecisionStep st : resp.getStepsList()) {
                        if (!st.getMethod().hasRan()) {
                            continue;
                        }
                        magicdosa.protocol.v1.SearchRun run = st.getMethod().getRan();
                        searched[i]++;
                        assertTrue(run.getFailed() == 0 || run.getDeterminizations() > 0, "a failed search: " + run);
                        if (run.getCarry() == magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_CARRIED) {
                            carried[i]++;
                            assertTrue(run.getTreeReuse() && run.getInheritedVisits() > 0, run.toString());
                            assertEquals(Math.max(0, run.getBudget() - run.getInheritedVisits()), run.getSimulations(),
                                run.toString());
                        }
                        break; // the first step carries the run
                    }
                }
            }
            assertTrue(searched[0] > 0 && searched[1] > 0);
            assertTrue(carried[0] > 0, "no root carried: " + java.util.Arrays.toString(carried));
            assertEquals(0, carried[1], "carry off carried");
        } finally {
            magicdosa.agent.search.SubtreeCarry.ON = was;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /**
     * Subtree carry-over in a combo turn (2026-12-06, item E): Samwise Gamgee, Cauldron Familiar and Goblin Bombardment
     * with a Food to start (the deck's loop: sacrifice the Familiar to the Bombardment, a Food brings it back, Samwise
     * makes the next Food). The other seat holds nothing, so every own decision after the first comes with only its
     * passes in between. Printed per searched root: type, carry outcome, carried and fresh simulations, the answer;
     * asserted: roots carry, carried runs never exceed the budget, every answer legal, fewer simulations than carry off.
     */
    @Test
    void aComboTurnCarriesItsSearches() throws Exception {
        boolean was = magicdosa.agent.search.SubtreeCarry.ON;
        magicdosa.agent.search.SubtreeCarry.DEBUG = Boolean.parseBoolean(System.getenv().getOrDefault("CARRY_DEBUG", "false"));
        // measurement (CARRY_MODEL=<onnx>): the real leaf network and the evaluation search (policy prior, 0.2 mix)
        String model = System.getenv("CARRY_MODEL");
        SearchConfig config = SearchConfig.of(12).perCandidate(12, 1);
        if (model != null) {
            magicdosa.agent.model.LeafNetwork.use(new magicdosa.agent.model.OnnxEvaluator(java.nio.file.Path.of(model),
                new magicdosa.agent.encoder.Encoder(magicdosa.agent.encoder.Vocab.load())), "carry-combo-model");
            config = config.withGumbel(new SearchConfig.Gumbel(false, SearchConfig.Gumbel.MAX_K, SearchConfig.Gumbel.C_VISIT,
                SearchConfig.Gumbel.C_SCALE, true, true, SearchConfig.Gumbel.Q_FLOOR, 0, SearchConfig.Gumbel.PRIOR_MIX));
        } else {
            magicdosa.agent.model.LeafNetwork.use(lifeValue(), "carry-combo");
        }
        try {
            long[] sims = new long[2];
            int[] carried = new int[2];
            int[] noSearch = new int[2];
            int[] lifeLeft = new int[2];
            for (int i = 0; i < 2; i++) {
                magicdosa.agent.search.SubtreeCarry.ON = i == 0;
                if (System.getenv("CARRY_WARM") != null && i == 0) {
                    warmUp(config); // measurement: the first game of a JVM pays its warm-up, not the "on" run
                }
                Scenario s = new Scenario("search-carry-combo-" + i, 5, 0);
                s.seat(0).deck("Forest", 20).deck("Samwise Gamgee", 4).deck("Cauldron Familiar", 4)
                    .deck("Goblin Bombardment", 4).deck("Gilded Goose", 4).deck("Swamp", 24)
                    .library("Swamp", "Swamp", "Swamp", "Swamp")
                    .battlefield("Samwise Gamgee", "Goblin Bombardment", "Cauldron Familiar", "Gilded Goose",
                        "Forest", "Forest", "Swamp");
                s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest", "Forest").battlefield("Forest");
                s.seat(1).life = 6;
                s.search = config;
                long t0 = System.nanoTime();
                ShadowGame.Result r = s.play(1);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                String why = s.stats.line() + " samples: " + r.samples;
                System.out.println("carry combo " + (i == 0 ? "on" : "off") + ": " + ms + " ms, searches " + s.stats.searches
                    + ", ms per search " + (s.stats.searches == 0 ? "-" : String.valueOf(ms / s.stats.searches)) + "; " + why);
                assertEquals(r.decisions, r.decisionsMatched, why);
                assertTrue(s.sessionStats.rejected().isEmpty(), "refusals: " + s.sessionStats.rejected());
                assertEquals(0, s.stats.withoutShadow.values().stream().mapToInt(Integer::intValue).sum(),
                    "without shadow: " + s.stats.withoutShadow);
                for (int k = 0; k < s.responses.size(); k++) {
                    magicdosa.protocol.v1.DecisionResponse resp = s.responses.get(k);
                    if (resp.getStepsCount() == 0 || !resp.getSteps(0).getMethod().hasRan()) {
                        continue;
                    }
                    magicdosa.protocol.v1.SearchRun run = resp.getSteps(0).getMethod().getRan();
                    sims[i] += run.getSimulations();
                    boolean c = run.getCarry() == magicdosa.protocol.v1.CarryOutcome.CARRY_OUTCOME_CARRIED;
                    if (c) {
                        carried[i]++;
                        noSearch[i] += run.getSimulations() == 0 ? 1 : 0;
                        assertTrue(run.getSimulations() <= run.getBudget(), run.toString());
                    }
                    magicdosa.protocol.v1.DecisionRequest req = s.requests.get(k);
                    System.out.println("  combo " + (i == 0 ? "on " : "off") + " decision " + req.getDecisionId() + " "
                        + req.getType().name().replace("DECISION_TYPE_", "") + " " + req.getObservation().getGame().getStep()
                        + " carry=" + run.getCarry().name().replace("CARRY_OUTCOME_", "") + " carried="
                        + run.getInheritedVisits() + " fresh=" + run.getSimulations() + " budget=" + run.getBudget()
                        + " answer=" + resp.getChosenList() + " " + (resp.getChosenCount() == 1
                        ? com.google.protobuf.TextFormat.shortDebugString(req.getCandidates(resp.getChosen(0))) : ""));
                }
                lifeLeft[i] = s.realGame().getRegisteredPlayers().get(1).getLife();
            }
            System.out.println("carry combo: simulations on " + sims[0] + " off " + sims[1] + ", carried roots " + carried[0]
                + " (no fresh simulation " + noSearch[0] + "), opponent life left on " + lifeLeft[0] + " off " + lifeLeft[1]);
            assertTrue(carried[0] > 0, "no root carried");
            assertEquals(0, carried[1]);
            assertTrue(sims[0] < sims[1], "carry-over saved no simulation: " + sims[0] + " vs " + sims[1]);
        } finally {
            magicdosa.agent.search.SubtreeCarry.ON = was;
            magicdosa.agent.model.LeafNetwork.use(null, "");
        }
    }

    /** Measurement only: one throwaway game of the combo scenario, carry-over off, to warm the JVM and the network. */
    private static void warmUp(SearchConfig config) throws Exception {
        boolean on = magicdosa.agent.search.SubtreeCarry.ON;
        magicdosa.agent.search.SubtreeCarry.ON = false;
        try {
            Scenario w = new Scenario("search-carry-combo-warm", 5, 0);
            w.seat(0).deck("Forest", 20).deck("Samwise Gamgee", 4).deck("Cauldron Familiar", 4)
                .deck("Goblin Bombardment", 4).deck("Gilded Goose", 4).deck("Swamp", 24)
                .library("Swamp", "Swamp", "Swamp", "Swamp")
                .battlefield("Samwise Gamgee", "Goblin Bombardment", "Cauldron Familiar", "Gilded Goose",
                    "Forest", "Forest", "Swamp");
            w.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest", "Forest").battlefield("Forest");
            w.seat(1).life = 6;
            w.search = config;
            w.play(1);
        } finally {
            magicdosa.agent.search.SubtreeCarry.ON = on;
        }
    }

    /** A test network: uniform policy, the root seat's value rising as the other seat's life falls. */
    private static magicdosa.agent.model.Evaluator lifeValue() {
        return new magicdosa.agent.model.Evaluator() {
            @Override
            public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, java.util.List<Integer> candidates,
                                       java.util.List<Integer> chosen) {
                float[] p = new float[candidates.size()];
                java.util.Arrays.fill(p, 1f / Math.max(1, p.length));
                int life = request.getObservation().getPlayersList().stream().filter(x -> x.getSeat() == 1)
                    .mapToInt(magicdosa.protocol.v1.PlayerState::getLife).findFirst().orElse(20);
                double v = Math.max(0.05, Math.min(0.95, 0.9 - 0.03 * life));
                return new Evaluation(p, request.getSeat() == 0 ? v : 1 - v);
            }

            @Override
            public void close() {
            }
        };
    }
}
