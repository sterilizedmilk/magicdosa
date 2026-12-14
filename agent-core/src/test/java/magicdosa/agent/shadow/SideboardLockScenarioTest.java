package magicdosa.agent.shadow;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sideboard cards with static locks and colour hosers (random sideboarding 12-14, coordinator checks): the engine's
 * candidates follow the lock for the agent seat, the shadow (which compares the legal actions, L3, at every decision)
 * follows the real game, and replacement effects move cards the same way in both.
 */
class SideboardLockScenarioTest {

    private static void clean(ShadowGame.Result r) {
        String why = "samples: " + r.samples;
        assertEquals(0, r.identitySwapFailures, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(0, r.searchSkipped, why);
        assertEquals(List.of(), r.replayMismatches, "the other seat's replay: " + why);
    }

    private static String oracle(String name) {
        return Scenario.keys().oracleIdByName(name);
    }

    private static String oracleOf(DecisionRequest r, long id) {
        return r.getObservation().getObjectsList().stream().filter(o -> o.getId() == id).map(GameObject::getOracleId)
            .findFirst().orElse("");
    }

    /** Names (from {@code names}) of the cards seat 0 may cast in {@code r}. */
    private static Set<String> castable(DecisionRequest r, String... names) {
        Set<String> out = new TreeSet<>();
        for (Candidate c : r.getCandidatesList()) {
            if (c.hasCastSpell()) {
                String o = oracleOf(r, c.getCastSpell().getCardId());
                for (String n : names) {
                    if (oracle(n).equals(o)) {
                        out.add(n);
                    }
                }
            }
        }
        return out;
    }

    private static String shortId(String oracle) {
        return oracle.length() > 4 ? oracle.substring(0, 4) : oracle;
    }

    private static int castIndex(DecisionRequest r, String name) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            Candidate c = r.getCandidates(i);
            if (c.hasCastSpell() && oracleOf(r, c.getCastSpell().getCardId()).equals(oracle(name))) {
                return i;
            }
        }
        return -1;
    }

    private static int passIndex(DecisionRequest r) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (r.getCandidates(i).hasPass()) {
                return i;
            }
        }
        return -1;
    }

    private static DecisionResponse pick(DecisionRequest r, int... indices) {
        DecisionResponse.Builder b = DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId());
        for (int i : indices) {
            b.addChosen(i);
        }
        return b.build();
    }

    private static boolean moved(Scenario s, String name, Zone to) {
        String o = oracle(name);
        return s.events.stream().anyMatch(e -> e.getViewerSeat() == 0 && e.hasZoneMove()
            && e.getZoneMove().getOracleId().equals(o) && e.getZoneMove().getTo() == to);
    }

    /**
     * Gaddock Teeg (Yawgmoth sideboard) on the other side: noncreature spells of mana value 4 or more (Supreme Verdict)
     * and with {X} (Wrath of the Skies) are not offered; Lightning Bolt, a creature and Ob Nixilis, the Adversary (a
     * planeswalker of mana value 3) are.
     * Bolting Teeg lifts the lock in the same main phase: Verdict and Wrath are offered again. The shadow matches every
     * decision (L3: the same legal actions) before and after.
     */
    @Test
    void gaddockTeegLocksBigAndXSpellsUntilItLeaves() throws Exception {
        String[] spells = {"Supreme Verdict", "Wrath of the Skies", "Ob Nixilis, the Adversary", "Lightning Bolt",
            "Monastery Swiftspear"};
        Scenario s = new Scenario("teeg-0", 5, 0);
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (followed)
        s.seat(0).deck("Plains", 12).deck("Island", 10).deck("Mountain", 10).deck("Hallowed Fountain", 4).deck("Blood Crypt", 4)
            .deck("Supreme Verdict", 4).deck("Wrath of the Skies", 4).deck("Ob Nixilis, the Adversary", 4)
            .deck("Lightning Bolt", 4).deck("Monastery Swiftspear", 4)
            .library("Plains", "Island", "Plains", "Island")
            .hand(spells)
            .battlefield("Plains", "Plains", "Island", "Mountain", "Blood Crypt", "Hallowed Fountain");
        s.seat(1).deck("Forest", 30).deck("Plains", 26).deck("Gaddock Teeg", 4)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Gaddock Teeg", "Forest", "Plains");
        List<Set<String>> before = new ArrayList<>();
        List<Set<String>> after = new ArrayList<>();
        boolean[] bolted = {false};
        String teeg = oracle("Gaddock Teeg");
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getSeat() == 0
                    && r.getObservation().getGame().getTurn() == 5 && r.getObservation().getGame().getStep() == Step.STEP_MAIN1) {
                boolean teegThere = r.getObservation().getObjectsList().stream()
                    .anyMatch(o -> o.getOracleId().equals(teeg) && o.getZone() == Zone.ZONE_BATTLEFIELD);
                (teegThere ? before : after).add(castable(r, spells));
                if (teegThere && !bolted[0] && castIndex(r, "Lightning Bolt") >= 0) {
                    bolted[0] = true;
                    return pick(r, castIndex(r, "Lightning Bolt"));
                }
                return pick(r, passIndex(r));
            }
            if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    Candidate c = r.getCandidates(i);
                    if (c.hasTarget() && oracleOf(r, c.getTarget().getEntityId()).equals(teeg)) {
                        return pick(r, i);
                    }
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && passIndex(r) >= 0) {
                return pick(r, passIndex(r));
            }
            return null;
        };
        ShadowGame.Result r = s.play(1);
        assertTrue(bolted[0], "Lightning Bolt was not cast at Teeg");
        assertFalse(before.isEmpty(), "no priority with Teeg in play");
        for (Set<String> c : before) {
            // Ob Nixilis, the Adversary is mana value 3 ({1}{B}{R}): Teeg does not stop it
            assertFalse(c.contains("Supreme Verdict") || c.contains("Wrath of the Skies"), "castable with Teeg in play: " + before);
        }
        assertTrue(before.get(0).containsAll(Set.of("Lightning Bolt", "Monastery Swiftspear", "Ob Nixilis, the Adversary")),
            "castable with Teeg in play: " + before);
        assertTrue(moved(s, "Gaddock Teeg", Zone.ZONE_GRAVEYARD), "Teeg did not die");
        assertFalse(after.isEmpty(), "no main-phase priority after Teeg left");
        assertTrue(after.get(0).containsAll(Set.of("Supreme Verdict", "Wrath of the Skies")),
            "the lock did not lift with Teeg gone: " + after);
        clean(r);
    }

    /**
     * Voice of Victory (Yawgmoth sideboard), seat 0's own: its opponent cannot cast during seat 0's turn, so the other
     * seat (an agent seat, scripted) gets no cast candidate then, not even Force of Negation's free alternative cost; on
     * its own turn Lightning Bolt is castable again. Seat 0 attacks with Voice: mobilize 2 makes two attacking Warrior
     * tokens, sacrificed at the end step. The shadow follows both seats.
     */
    @Test
    void voiceOfVictoryLocksTheOpponentOnItsTurnAndMobilizes() throws Exception {
        Scenario s = new Scenario("voice-0", 5, 0);
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (followed)
        s.seat(0).deck("Plains", 56).deck("Voice of Victory", 4)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Plains")
            .battlefield("Voice of Victory", "Plains", "Plains");
        s.seat(1).deck("Island", 20).deck("Mountain", 20).deck("Lightning Bolt", 4).deck("Force of Negation", 4)
            .deck("Preordain", 4).deck("Mishra's Bauble", 8)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Lightning Bolt", "Force of Negation", "Preordain", "Mountain")
            .battlefield("Island", "Mountain", "Mishra's Bauble", "Mishra's Bauble");
        boolean[] attacked = {false};
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_DECLARE_ATTACKERS && !attacked[0]) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getCandidates(i).hasAttack()) {
                        attacked[0] = true;
                        return pick(r, i);
                    }
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && passIndex(r) >= 0) {
                return pick(r, passIndex(r));
            }
            return null;
        };
        List<Set<String>> lockedTurn = new ArrayList<>();
        List<Set<String>> ownTurn = new ArrayList<>();
        s.seat1Script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                Set<String> c = castable(r, "Lightning Bolt", "Force of Negation", "Preordain");
                boolean anyCast = r.getCandidatesList().stream().anyMatch(Candidate::hasCastSpell);
                if (r.getObservation().getGame().getActiveSeat() == 0) {
                    lockedTurn.add(anyCast ? Set.of("(some cast)") : c);
                } else {
                    ownTurn.add(c);
                }
                return passIndex(r) >= 0 ? pick(r, passIndex(r)) : null;
            }
            return null;
        };
        ShadowGame.Result r = s.play(2);
        assertTrue(attacked[0], "Voice of Victory did not attack");
        assertFalse(lockedTurn.isEmpty(), "the other seat was never asked in seat 0's turn (its Baubles give it actions)");
        for (Set<String> c : lockedTurn) {
            assertEquals(Set.of(), c, "casts offered in Voice's controller's turn: " + lockedTurn);
        }
        assertTrue(ownTurn.stream().anyMatch(c -> c.contains("Lightning Bolt")), "the lock did not lift: " + ownTurn);
        // mobilize: two tokens enter (attacking) and cease to exist when sacrificed at the end step
        long out = s.events.stream().filter(e -> e.getViewerSeat() == 0 && e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 0
            && e.getZoneMove().getFrom() == Zone.ZONE_BATTLEFIELD && e.getZoneMove().getTo() == Zone.ZONE_NONE).count();
        assertEquals(2, out, "the two tokens sacrificed at the end step: " + zoneMoves(s));
        Set<Long> created = new TreeSet<>();
        s.events.stream().filter(e -> e.getViewerSeat() == 0 && e.hasObjectCreated() && e.getObjectCreated().getOwnerSeat() == 0
            && e.getObjectCreated().getZone() == Zone.ZONE_BATTLEFIELD).forEach(e -> created.add(e.getObjectCreated().getId()));
        Set<Long> gone = new TreeSet<>();
        s.events.stream().filter(e -> e.getViewerSeat() == 0 && e.hasZoneMove() && e.getZoneMove().getTo() == Zone.ZONE_NONE)
            .forEach(e -> gone.add(e.getZoneMove().getPrevId()));
        assertEquals(2, created.size(), "mobilize 2 creates two tokens");
        assertEquals(created, gone, "the tokens that leave are the ones mobilize made (prev_id)");
        clean(r);
    }

    private static List<String> zoneMoves(Scenario s) {
        List<String> out = new ArrayList<>();
        for (Event e : s.events) {
            if (e.getViewerSeat() == 0 && e.hasZoneMove()) {
                out.add(e.getZoneMove().getOracleId() + " " + e.getZoneMove().getFrom() + "->" + e.getZoneMove().getTo());
            }
        }
        return out;
    }

    /**
     * Sanctifier en-Vec (Yawgmoth sideboard) against seat 0's black and red cards: protection from black and red keeps
     * it out of Fatal Push's and Lightning Bolt's targets; a red or black spell that resolves is exiled instead of going
     * to the graveyard (its zone move says exile, from the stack, with the spell's own ID as prev_id). The shadow
     * matches throughout.
     */
    @Test
    void sanctifierEnVecIsNoTargetAndExilesBlackAndRedSpells() throws Exception {
        Scenario s = new Scenario("sanctifier-0", 5, 0);
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (followed)
        s.seat(0).deck("Swamp", 20).deck("Mountain", 20).deck("Blood Crypt", 4).deck("Fatal Push", 4).deck("Lightning Bolt", 4)
            .deck("Thoughtseize", 4).deck("Monastery Swiftspear", 4)
            .library("Swamp", "Mountain", "Swamp", "Mountain")
            .hand("Fatal Push", "Lightning Bolt", "Thoughtseize")
            .battlefield("Swamp", "Mountain", "Blood Crypt");
        s.seat(1).deck("Plains", 52).deck("Sanctifier en-Vec", 4).deck("Monastery Swiftspear", 4)
            .library("Plains", "Plains", "Plains", "Plains")
            .hand("Plains", "Plains")
            .battlefield("Sanctifier en-Vec", "Monastery Swiftspear", "Plains", "Plains");
        String sanctifier = oracle("Sanctifier en-Vec");
        List<String> targetsOffered = new ArrayList<>();
        int[] casts = {0};
        List<String> trace = new ArrayList<>();
        s.script = r -> {
            StringBuilder cs = new StringBuilder();
            for (Candidate c : r.getCandidatesList()) {
                cs.append(c.hasCastSpell() ? "cast:" + shortId(oracleOf(r, c.getCastSpell().getCardId()))
                    : c.hasTarget() ? "tgt:" + (c.getTarget().hasPlayerSeat() ? "P" + c.getTarget().getPlayerSeat()
                        : shortId(oracleOf(r, c.getTarget().getEntityId())))
                    : c.getActionCase().toString()).append(' ');
            }
            trace.add("D" + r.getDecisionId() + " " + r.getType() + " t" + r.getObservation().getGame().getTurn() + " "
                + r.getObservation().getGame().getStep() + " [" + cs + "]");
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getGame().getStep() == Step.STEP_MAIN1
                    && r.getObservation().getGame().getActiveSeat() == 0 && casts[0] < 2) {
                String next = casts[0] == 0 ? "Fatal Push" : "Lightning Bolt";
                int i = castIndex(r, next);
                trace.add(next + " at " + i + " of " + castable(r, "Fatal Push", "Lightning Bolt", "Thoughtseize"));
                if (i >= 0) {
                    casts[0]++;
                    return pick(r, i);
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                int creature = -1;
                int opponent = -1;
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    Candidate c = r.getCandidates(i);
                    if (c.hasTarget() && c.getTarget().hasPlayerSeat()) {
                        if (c.getTarget().getPlayerSeat() == 1) {
                            opponent = i;
                        }
                    } else if (c.hasTarget()) {
                        String o = oracleOf(r, c.getTarget().getEntityId());
                        targetsOffered.add(o);
                        if (!o.equals(sanctifier) && creature < 0) {
                            creature = i;
                        }
                    }
                }
                return creature >= 0 ? pick(r, creature) : opponent >= 0 ? pick(r, opponent) : null;
            }
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && passIndex(r) >= 0) {
                return pick(r, passIndex(r));
            }
            return null;
        };
        ShadowGame.Result r = s.play(1);
        assertEquals(2, casts[0], "Fatal Push and Lightning Bolt were not both cast");
        assertFalse(targetsOffered.isEmpty(), "no targets were offered");
        assertFalse(targetsOffered.contains(sanctifier), "Sanctifier en-Vec offered as a target");
        for (String spell : new String[] {"Fatal Push", "Lightning Bolt"}) {
            assertTrue(moved(s, spell, Zone.ZONE_EXILE), spell + " was not exiled: " + trace);
            assertFalse(moved(s, spell, Zone.ZONE_GRAVEYARD), spell + " went to the graveyard: " + zoneMoves(s));
        }
        // the creature the spells killed (seat 1's red Swiftspear) is exiled too
        assertTrue(moved(s, "Monastery Swiftspear", Zone.ZONE_EXILE), "the dying red creature was not exiled: " + zoneMoves(s));
        for (Event e : s.events) {
            if (e.getViewerSeat() == 0 && e.hasZoneMove() && e.getZoneMove().getTo() == Zone.ZONE_EXILE) {
                assertTrue(e.getZoneMove().getPrevId() != 0, "an exiled card has no prev_id: " + e);
            }
        }
        clean(r);
    }
    /**
     * Sideboard cards the coverage run never cast (cover, 12-14): each is offered as a cast with enough mana, and the
     * shadow matches. Obsidian Charmaw reached a hand 11 times and was never offered there; here it has five Mountains
     * (its reduction counts opposing lands that make {C}: none).
     */
    @Test
    void neverCastSideboardCardsAreOfferedWithTheMana() throws Exception {
        String[][] cases = {
            {"Obsidian Charmaw", "Mountain", "5"},
            {"Voice of Victory", "Plains", "2"},
            {"Sanctifier en-Vec", "Plains", "2"},
            {"Containment Priest", "Plains", "2"},
        };
        for (String[] c : cases) {
            String card = c[0];
            int lands = Integer.parseInt(c[2]);
            Scenario s = new Scenario("castable-" + card, 5, 0);
            s.search = magicdosa.agent.search.SearchConfig.of(2);
            String[] field = new String[lands];
            java.util.Arrays.fill(field, c[1]);
            s.seat(0).deck(c[1], 56).deck(card, 4)
                .library(c[1], c[1], c[1], c[1])
                .hand(card)
                .battlefield(field);
            s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
            List<Set<String>> seen = new ArrayList<>();
            s.script = r -> {
                if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getGame().getStep() == Step.STEP_MAIN1
                        && r.getObservation().getGame().getActiveSeat() == 0) {
                    seen.add(castable(r, card));
                }
                return r.getType() == DecisionType.DECISION_TYPE_PRIORITY && passIndex(r) >= 0 ? pick(r, passIndex(r)) : null;
            };
            ShadowGame.Result r = s.play(1);
            assertFalse(seen.isEmpty(), card + ": no main-phase priority");
            assertEquals(Set.of(card), seen.get(0), card + " not offered with " + lands + " " + c[1]);
            clean(r);
        }
    }
    /**
     * High Noon (Azorius and Yawgmoth sideboards): each player casts at most one spell a turn. After seat 0 casts
     * Lightning Bolt, its second Bolt is no longer offered that turn (only High Noon's sacrifice ability and pass); the
     * next turn it is again. The shadow matches.
     */
    @Test
    void highNoonAllowsOneSpellATurn() throws Exception {
        Scenario s = new Scenario("high-noon-0", 5, 0);
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.seat(0).deck("Mountain", 30).deck("Plains", 22).deck("Lightning Bolt", 4).deck("High Noon", 4)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt", "Lightning Bolt")
            .battlefield("High Noon", "Mountain", "Mountain", "Mountain");
        s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
        List<String> seen = new ArrayList<>();
        int[] cast = {0};
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getGame().getActiveSeat() == 0
                    && r.getObservation().getGame().getStep() == Step.STEP_MAIN1) {
                seen.add("t" + r.getObservation().getGame().getTurn() + " " + castable(r, "Lightning Bolt"));
                if (r.getObservation().getGame().getTurn() == 5 && cast[0] == 0 && castIndex(r, "Lightning Bolt") >= 0) {
                    cast[0]++;
                    return pick(r, castIndex(r, "Lightning Bolt"));
                }
            }
            if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getCandidates(i).hasTarget() && r.getCandidates(i).getTarget().hasPlayerSeat()
                            && r.getCandidates(i).getTarget().getPlayerSeat() == 1) {
                        return pick(r, i);
                    }
                }
            }
            return r.getType() == DecisionType.DECISION_TYPE_PRIORITY && passIndex(r) >= 0 ? pick(r, passIndex(r)) : null;
        };
        ShadowGame.Result r = s.play(3);
        assertEquals(1, cast[0], "the first Bolt was not cast");
        assertTrue(seen.get(0).equals("t5 [Lightning Bolt]"), "the first main phase: " + seen);
        assertTrue(seen.stream().filter(x -> x.startsWith("t5")).skip(1).allMatch(x -> x.equals("t5 []")),
            "a second spell offered under High Noon: " + seen);
        assertTrue(seen.contains("t7 [Lightning Bolt]"), "the next turn's Bolt: " + seen);
        clean(r);
    }

    /**
     * cover2 cov7-2-g2 turn 17 (12-14): Chord of Calling ({X}{G}{G}{G}, convoke) dropped out of the potential casts once
     * its own Gaddock Teeg was cast (no noncreature spells with {X}). With two Forests alone it is not castable; with
     * Gilded Goose to convoke it is (X = 0), as a candidate and a potential cast; with Teeg too it is neither. The shadow
     * matches every decision (L1 potential casts, L3 legal actions). The Goose has no Food: its mana ability cannot be
     * activated, so it convokes (the cost check had skipped every card with a mana ability, and read Chord uncastable).
     */
    @Test
    void chordOfCallingConvokesAndTeegLocksIt() throws Exception {
        assertEquals("[] []", chordCastable(false, false), "two Forests");
        assertEquals("[Chord of Calling] [Chord of Calling]", chordCastable(true, false), "Goose to convoke");
        assertEquals("[] []", chordCastable(true, true), "Goose and Teeg");
    }

    /** Seat 0's first main-phase request: "candidates potential-casts", the Chord among each. */
    private static String chordCastable(boolean goose, boolean teeg) throws Exception {
        Scenario s = new Scenario("chord-" + goose + "-" + teeg, 5, 0);
        List<String> field = new ArrayList<>(List.of("Forest", "Forest"));
        if (goose) {
            field.add("Gilded Goose");
        }
        if (teeg) {
            field.add("Gaddock Teeg");
        }
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.seat(0).deck("Forest", 40).deck("Chord of Calling", 8).deck("Gilded Goose", 6).deck("Gaddock Teeg", 6)
            .library("Forest", "Forest", "Forest").hand("Chord of Calling")
            .battlefield(field.toArray(String[]::new));
        s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
        String chord = oracle("Chord of Calling");
        String[] seen = {null};
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && r.getObservation().getGame().getActiveSeat() == 0
                    && r.getObservation().getGame().getStep() == Step.STEP_MAIN1) {
                if (seen[0] == null) {
                    Set<String> potential = new TreeSet<>();
                    r.getObservation().getPotentialCastsList().stream()
                        .filter(p -> p.getSpell().getCard().getOracleId().equals(chord)).forEach(p -> potential.add("Chord of Calling"));
                    seen[0] = castable(r, "Chord of Calling") + " " + potential;
                }
                return pick(r, passIndex(r));
            }
            return r.getType() == DecisionType.DECISION_TYPE_PRIORITY && passIndex(r) >= 0 ? pick(r, passIndex(r)) : null;
        };
        ShadowGame.Result r = s.play(1);
        clean(r);
        assertTrue(seen[0] != null, "no main-phase request");
        return seen[0];
    }
}
