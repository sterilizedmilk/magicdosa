package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import magicdosa.adapter.forge.SnapshotBuilder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression scenarios for shadow classes found in the phase-2 gates: a mid-game state written by hand and played by
 * Forge with a live shadow (verification 2) following seat 0 (see {@link Scenario}). Each scenario played the class
 * before its fix (the decisions it names did not match) and plays clean after it.
 */
class ShadowScenarioTest {

    private static void clean(ShadowGame.Result r) {
        String why = "samples: " + r.samples;
        assertEquals(0, r.identitySwapFailures, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
        assertEquals(0, r.searchSkipped, why);
        assertEquals(List.of(), r.replayMismatches, "the other seat's replay: " + why);
    }

    /** Both seats have Geier Reach Sanitarium ({2}, {T}: each player draws a card, then discards a card). */
    private static Scenario sanitarium(String name, int active, String[] hand, String... libraryTop) {
        Scenario s = new Scenario(name, 5, active);
        s.seat(0).deck("Island", 26).deck("Plains", 30).deck("Geier Reach Sanitarium", 4)
            .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
            .hand("Plains")
            .battlefield("Geier Reach Sanitarium", "Island", "Island", "Plains");
        s.seat(1).deck("Island", 10).deck("Plains", 10).deck("Solitude", 4).deck("Prismatic Ending", 4)
            .deck("Wrath of the Skies", 4).deck("Day's Undoing", 4).deck("Orim's Chant", 4).deck("Teferi, Time Raveler", 4)
            .deck("Narset, Parter of Veils", 4).deck("Silence", 4).deck("Erode", 2).deck("Supreme Verdict", 4)
            .deck("Geier Reach Sanitarium", 2)
            .library(libraryTop)
            .hand(hand)
            .battlefield("Geier Reach Sanitarium", "Island", "Plains");
        return s;
    }

    /**
     * Yawgmoth mirror m7-g1 turn 8 (shadow-recovery-1208 section 8, found 2026-12-12): Forge AI cast Chord of Calling,
     * tapped its lands (City of Brass among them), could not pay the rest and abandoned the cast. Forge gave back what
     * it could undo, but City of Brass's "becomes tapped" trigger makes its mana ability not undoable: it stayed tapped,
     * its damage resolved and its mana floated, with no action in the record. The shadow could not replay that, the
     * next recorded cast fell into the wrong step, and recovery 1 and 2 did not hold. The abandoned action is now taken
     * back whole (as for the Eldrazi Spawn case, upstream candidate 8). Forge AI is made to try the cast here (X=1 with
     * three lands, no creature to convoke); in the game it sized X counting a creature it then did not convoke.
     */
    @Test
    void anAbandonedCastWithCityOfBrassIsTakenBackWhole() throws Exception {
        for (String name : new String[] {"city-abandon-a", "city-abandon-b"}) {
            Scenario s = new Scenario(name, 8, 1);
            s.seat(0).deck("Forest", 50).deck("Viscera Seer", 10)
                .library("Forest", "Forest", "Forest", "Forest", "Forest")
                .hand("Viscera Seer")
                .battlefield("Forest", "Forest");
            s.seat(1).deck("Forest", 40).deck("Chord of Calling", 4).deck("City of Brass", 4).deck("Young Wolf", 8)
                .deck("Yawgmoth, Thran Physician", 4)
                .library("Yawgmoth, Thran Physician", "Young Wolf", "Forest", "Young Wolf", "Forest")
                .hand("Chord of Calling", "Yawgmoth, Thran Physician")
                .battlefield("City of Brass", "Forest", "Forest");
            s.seat1Controller = (game, player, session) -> new magicdosa.adapter.forge.ObservedAiController(game, player,
                    player.getLobbyPlayer(), session) {
                private boolean tried;

                @Override
                public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                    if (!tried && game.getPhaseHandler().getPlayerTurn() == player
                            && game.getPhaseHandler().is(forge.game.phase.PhaseType.MAIN1)) {
                        tried = true;
                        forge.game.card.Card chord = player.getCardsIn(forge.game.zone.ZoneType.Hand).stream()
                            .filter(c -> c.getName().equals("Chord of Calling")).findFirst().orElseThrow();
                        forge.game.spellability.SpellAbility sa = chord.getFirstSpellAbility();
                        sa.setActivatingPlayer(player);
                        sa.setXManaCostPaid(1); // {1}{G}{G}{G} with three lands: the payment fails after tapping them
                        List<forge.game.spellability.SpellAbility> out = new java.util.ArrayList<>();
                        out.add(sa);
                        return out;
                    }
                    return super.chooseSpellAbilityToPlay();
                }
            };
            ShadowGame.Result r = s.play(2);
            assertEquals(1, s.sessionStats.notes().getOrDefault("Forge AI action abandoned after paying, taken back: Chord of Calling", 0),
                s.name + ": the abandoned cast was not taken back: " + s.sessionStats.notes());
            assertTrue(s.events.stream().noneMatch(e -> e.getTurn() == 8 && (e.hasDamage() || e.hasZoneMove()
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_STACK)),
                s.name + ": something of the abandoned cast reached the record (City of Brass's damage, the card back to hand)");
            clean(r);
        }
    }

    /**
     * Azorius search cell 3-g1 turn 55 (shadow-recovery-1208 section 9, 2026-12-13; 25 decisions without search in 6
     * logs): seat 0's own dig looks at its top cards, takes one and puts the rest on the bottom; later in the turn the
     * other seat's Geier Reach Sanitarium makes it draw, with no decision of seat 0 in between. When the dig had
     * resolved, the shadow put the record's next departures on top, counted from its own event number; that lags the
     * record (the dig's looks are reveals in the record only), so the looks, already done, counted again: the rest went
     * back on top and the draw took one of them (identity swap failed, recovery 1 and 2 did not hold). The departures now
     * count from the record's number of the move the effect made.
     */
    @Test
    void ownDigThenADrawWithoutADecisionTakesTheRecordedCard() throws Exception {
        String narset = Scenario.keys().oracleIdByName("Narset, Parter of Veils");
        String sanitarium = Scenario.keys().oracleIdByName("Geier Reach Sanitarium");
        int both = 0;
        StringBuilder seen = new StringBuilder();
        for (String name : new String[] {"dig-draw-a", "dig-draw-b", "dig-draw-c", "dig-draw-d"}) {
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 16).deck("Plains", 4).deck("Silence", 18).deck("Orim's Chant", 18).deck("Narset, Parter of Veils", 4)
                .library("Island", "Plains", "Silence", "Island", "Island", "Plains", "Orim's Chant", "Island")
                .hand("Island")
                .battlefieldWith("Narset, Parter of Veils", "loyalty", 5)
                .battlefield("Island", "Island", "Island", "Plains");
            s.seat(1).deck("Island", 20).deck("Plains", 20).deck("Supreme Verdict", 4).deck("Narset, Parter of Veils", 4)
                .deck("Geier Reach Sanitarium", 4)
                .library("Plains", "Island", "Supreme Verdict", "Plains", "Island", "Island", "Plains", "Island")
                .hand("Plains")
                .battlefieldWith("Narset, Parter of Veils", "loyalty", 5)
                .battlefield("Geier Reach Sanitarium", "Island", "Island", "Plains");
            // seat 1 (Forge AI) uses its Narset in its turn 5: seat 0's record is told which objects it looked at, the
            // shadow emits no such events, and from there its event numbers lag the record's, as in the game. In seat
            // 0's turn 6 it uses Sanitarium in the end step, as the other seat did in the game, and nothing else (Forge
            // AI would answer seat 0's Narset with it, before the dig)
            s.seat1Controller = (game, player, session) -> new magicdosa.adapter.forge.ObservedAiController(game, player,
                    player.getLobbyPlayer(), session) {
                private boolean dug;
                private boolean used;

                @Override
                public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                    var ph = game.getPhaseHandler();
                    forge.game.card.Card land = player.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream()
                        .filter(c -> c.getName().equals("Geier Reach Sanitarium")).findFirst().orElseThrow();
                    if (ph.getPlayerTurn() == player && ph.getTurn() == 5) {
                        if (!dug && ph.is(forge.game.phase.PhaseType.MAIN1) && game.getStack().isEmpty()) {
                            dug = true;
                            forge.game.card.Card pw = player.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream()
                                .filter(c -> c.getName().equals("Narset, Parter of Veils")).findFirst().orElseThrow();
                            for (forge.game.spellability.SpellAbility sa : pw.getSpellAbilities()) {
                                if (sa.getApi() == forge.game.ability.ApiType.Dig) {
                                    sa.setActivatingPlayer(player);
                                    List<forge.game.spellability.SpellAbility> out = new java.util.ArrayList<>();
                                    out.add(sa);
                                    return out;
                                }
                            }
                        }
                        magicdosa.adapter.forge.ScenarioPass.pass(session, player);
                        return null;
                    }
                    if (ph.getPlayerTurn() != player && ph.getTurn() == 6) {
                        if (!used && !land.isTapped() && ph.is(forge.game.phase.PhaseType.END_OF_TURN)) {
                            used = true;
                            for (forge.game.spellability.SpellAbility sa : land.getSpellAbilities()) {
                                if (sa.getApi() == forge.game.ability.ApiType.Draw) {
                                    sa.setActivatingPlayer(player);
                                    List<forge.game.spellability.SpellAbility> out = new java.util.ArrayList<>();
                                    out.add(sa);
                                    return out;
                                }
                            }
                        }
                        magicdosa.adapter.forge.ScenarioPass.pass(session, player);
                        return null;
                    }
                    return super.chooseSpellAbilityToPlay();
                }
            };
            ShadowGame.Result r = s.play(2);
            long theirs = s.events.stream().filter(e -> e.getTurn() == 5 && e.hasActivateAbility() && e.getActivateAbility().getSeat() == 1
                && e.getActivateAbility().getAbility().getPrinted().getOracleId().equals(narset)).count();
            long narsetAt = s.events.stream().filter(e -> e.getTurn() == 6 && e.hasActivateAbility() && e.getActivateAbility().getSeat() == 0
                && e.getActivateAbility().getAbility().getPrinted().getOracleId().equals(narset)).mapToLong(magicdosa.protocol.v1.Event::getSeq).min().orElse(-1);
            long sanitariumAt = s.events.stream().filter(e -> e.getTurn() == 6 && e.hasActivateAbility()
                && e.getActivateAbility().getAbility().getPrinted().getOracleId().equals(sanitarium)).mapToLong(magicdosa.protocol.v1.Event::getSeq).min().orElse(-1);
            if (theirs > 0 && narsetAt > 0 && sanitariumAt > narsetAt) {
                both++;
            }
            seen.append(name).append(": seat 1 Narset ").append(theirs).append(", seat 0 Narset ").append(narsetAt)
                .append(", Sanitarium ").append(sanitariumAt).append("; ");
            clean(r);
        }
        assertTrue(both > 0, "no game had seat 1's Narset in turn 5, then seat 0's Narset and Geier Reach Sanitarium in turn 6: "
            + "the scenario did not test the class: " + seen);
    }

    /**
     * Section 8 of shadow-recovery-1208 (Azorius mirror m5-g1 turn 16, 2026-12-09): the other seat's Narset looks at its
     * top four and takes one; the three others go to the bottom unnamed. The shadow had put the cards the record takes
     * next on top in a row (the one Narset takes, then the card a later draw takes), so its own Narset sent the later
     * draw's card to the bottom with the unnamed three, and Geier Reach Sanitarium then drew another object (L2 library
     * objects at seat 0's discard, recovery 1 and 2 did not hold, the rest of the turn without search). After an effect
     * has taken cards from a library, the cards the record takes next go on top again.
     */
    @Test
    void theOtherSeatsDigLeavesTheNextDrawOnTop() throws Exception {
        String narset = Scenario.keys().oracleIdByName("Narset, Parter of Veils");
        String sanitarium = Scenario.keys().oracleIdByName("Geier Reach Sanitarium");
        String verdict = Scenario.keys().oracleIdByName("Supreme Verdict");
        for (String name : new String[] {"narset-draw-a", "narset-draw-b", "narset-draw-c"}) {
            // seat 1 is Forge AI (its dig names only the card it takes, as in the game): it uses Narset, then Sanitarium
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 26).deck("Plains", 30).deck("Geier Reach Sanitarium", 4)
                .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
                .hand("Plains", "Island")
                .battlefield("Island", "Plains");
            s.seat(1).deck("Island", 20).deck("Plains", 20).deck("Supreme Verdict", 4).deck("Narset, Parter of Veils", 4)
                .deck("Geier Reach Sanitarium", 4).deck("Teferi, Time Raveler", 4)
                // the turn's draw takes the first; Narset looks at the next four and takes Supreme Verdict; Sanitarium's
                // draw takes the sixth
                .library("Plains", "Island", "Supreme Verdict", "Plains", "Island", "Teferi, Time Raveler", "Island")
                .hand("Island")
                .battlefieldWith("Narset, Parter of Veils", "loyalty", 5)
                .battlefield("Geier Reach Sanitarium", "Island", "Plains", "Island");
            ShadowGame.Result r = s.play(2);
            long narsetAt = s.events.stream().filter(e -> e.getTurn() == 5 && e.hasActivateAbility()
                && e.getActivateAbility().getAbility().getPrinted().getOracleId().equals(narset)).mapToLong(magicdosa.protocol.v1.Event::getSeq).min().orElse(-1);
            long sanitariumAt = s.events.stream().filter(e -> e.getTurn() == 5 && e.hasActivateAbility()
                && e.getActivateAbility().getAbility().getPrinted().getOracleId().equals(sanitarium)).mapToLong(magicdosa.protocol.v1.Event::getSeq).min().orElse(-1);
            assertTrue(narsetAt > 0 && sanitariumAt > narsetAt, s.name + ": seat 1 did not use Narset and then Geier Reach Sanitarium");
            assertTrue(s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 1
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_HAND && e.getZoneMove().getOracleId().equals(verdict)),
                s.name + ": Narset did not take Supreme Verdict");
            assertTrue(s.requests.stream().anyMatch(q -> q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS),
                s.name + ": seat 0 was not asked its discard");
            clean(r);
        }
    }

    /**
     * Section 8 of shadow-recovery-1208 (Azorius mirror m1-g3 turn 11, 2026-12-09): the other seat's Narset (Forge AI)
     * takes the one noncreature, nonland card among its top four; its choice names the card before the reveal shows what
     * it is. The shadow's sampled identity there was a land, so its Narset had nothing to take and the turn went out of
     * step (the Teferi cast and +1 that followed, the rest of the turn without search). The card takes the identity the
     * record shows before the dig resolves.
     */
    @Test
    void theOtherSeatsDigTakesTheRecordedCard() throws Exception {
        String narset = Scenario.keys().oracleIdByName("Narset, Parter of Veils");
        String verdict = Scenario.keys().oracleIdByName("Supreme Verdict");
        int taken = 0;
        for (String name : new String[] {"narset-take-a", "narset-take-b", "narset-take-c", "narset-take-d", "narset-take-e", "narset-take-f",
                "narset-take-g", "narset-take-h"}) {
            Scenario s = new Scenario(name, 5, 1);
            s.saltedLibraryIds = true; // the shadow cannot read the library order off the IDs, as in a real game
            s.seat(0).deck("Island", 26).deck("Plains", 30)
                .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
                .hand("Plains", "Island")
                .battlefield("Island", "Plains");
            // mostly lands: the sample gives the looked-at card a land's identity more often than not
            s.seat(1).deck("Island", 20).deck("Plains", 20).deck("Supreme Verdict", 8).deck("Narset, Parter of Veils", 4)
                .deck("Flooded Strand", 4)
                // the turn's draw takes the first; Narset looks at the next four, Supreme Verdict the only one it may take
                .library("Plains", "Island", "Plains", "Supreme Verdict", "Island", "Plains")
                .hand("Island")
                .battlefieldWith("Narset, Parter of Veils", "loyalty", 5)
                .battlefield("Island", "Plains", "Island", "Flooded Strand");
            String strand = Scenario.keys().oracleIdByName("Flooded Strand");
            int[] step = {0}; // 0: Flooded Strand next, 1: Narset next, 2: done
            // seat 1 cracks Flooded Strand in its second main phase (a shuffle: new library IDs), then uses Narset, with
            // no move between them that would take the reveal early (no land played); its choices are Forge AI's
            s.seat1Script = q -> {
                int pick = -1;
                var o = q.getObservation();
                if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                    boolean main2 = o.getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN2 && o.getGame().getActiveSeat() == 1;
                    String want = !main2 ? null : step[0] == 0 ? strand : step[0] == 1 ? narset : null;
                    for (int i = 0; i < q.getCandidatesCount() && pick < 0 && want != null; i++) {
                        var c = q.getCandidates(i);
                        if (c.hasActivateAbility() && !c.getActivateAbility().getManaAbility()) {
                            long src = c.getActivateAbility().getSourceId();
                            if (o.getObjectsList().stream().anyMatch(g -> g.getId() == src && g.getOracleId().equals(want))) {
                                pick = i;
                                step[0]++;
                            }
                        }
                    }
                    for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                        if (q.getCandidates(i).hasPass()) {
                            pick = i;
                        }
                    }
                } else if (q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                    // the fetch's search: the first land; Narset's look: Supreme Verdict
                    for (int i = 0; i < q.getCandidatesCount() && pick < 0; i++) {
                        long id = q.getCandidates(i).hasTarget() ? q.getCandidates(i).getTarget().getEntityId() : q.getCandidates(i).getCardId();
                        boolean isVerdict = o.getObjectsList().stream().anyMatch(g -> g.getId() == id && g.getOracleId().equals(verdict));
                        if (step[0] == 1 && id != 0 || step[0] == 2 && isVerdict) {
                            pick = i;
                        }
                    }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(q.getGameId())
                    .setDecisionId(q.getDecisionId()).addChosen(pick).build();
            };
            ShadowGame.Result r = s.play(2);
            assertEquals(2, step[0], s.name + ": seat 1 did not crack Flooded Strand and then use Narset");
            if (s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 1
                    && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_HAND && e.getZoneMove().getOracleId().equals(verdict))) {
                taken++;
            }
            clean(r);
        }
        assertTrue(taken > 0, "Narset never took Supreme Verdict: the scenario did not test the class");
    }

    /**
     * a7143fc: the other seat discards a hidden card it chooses inside an effect. Live, its choice is answered before
     * the record shows the card, so the effect holds the shadow's sampled object; the card's reveal must not swap
     * another object under the chosen ID while the effect holds it (before the fix: 1 or 2 decisions of each
     * scenario did not match).
     */
    @Test
    void discardOfAHiddenCardChosenInsideAnEffect() throws Exception {
        Scenario[] scenarios = {
            sanitarium("hold-1-2-0", 1, new String[] {"Silence", "Orim's Chant", "Day's Undoing"}, "Island", "Silence", "Plains"),
            sanitarium("hold-0-1-0", 0, new String[] {"Solitude", "Solitude", "Wrath of the Skies"}, "Island", "Silence", "Plains"),
            sanitarium("hold-1-0-0", 1, new String[] {"Solitude", "Prismatic Ending", "Wrath of the Skies"}, "Island", "Silence", "Plains"),
        };
        for (Scenario s : scenarios) {
            ShadowGame.Result r = s.play(4);
            assertTrue(s.events.stream().anyMatch(e -> e.hasResolutionChoice() && e.getResolutionChoice().getSeat() == 1
                && e.getResolutionChoice().getEnginePrompt().equals("chooseCardsToDiscardFrom")), s.name + ": no discard by seat 1");
            clean(r);
        }
    }

    /**
     * Yawgmoth mirror m5-g1 turn 8 (2026-12-12): the other seat's Pia, Aether Ascetic enters, "you may discard a card. If
     * you do, search your library for an enchantment card". The discard is the triggered ability's cost, paid while it
     * resolves: no recorded action lists its card, only the record's move from the hand. The replayed seat's Forge AI
     * picked its own card from the sampled hand (real 130, shadow 193); the cost now takes the card the record moves.
     */
    @Test
    void aCostPaidWhileATriggerResolvesUsesTheCardTheRecordMoves() throws Exception {
        String pia = Scenario.keys().oracleIdByName("Pia, Aether Ascetic");
        String thoughtseize = Scenario.keys().oracleIdByName("Thoughtseize");
        int discarded = 0;
        for (String name : new String[] {"pia-a", "pia-b", "pia-c", "pia-d"}) { // names seed the games and the sample
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 30).deck("Plains", 30)
                .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
                .hand("Plains")
                .battlefield("Island", "Plains");
            s.seat(1).deck("Forest", 20).deck("Pia, Aether Ascetic", 4).deck("Seam Rip", 4).deck("Young Wolf", 8)
                .deck("Thoughtseize", 8).deck("Verdant Catacombs", 8).deck("Gilded Goose", 8)
                .library("Forest", "Young Wolf", "Seam Rip", "Forest", "Gilded Goose", "Forest")
                .hand("Pia, Aether Ascetic", "Verdant Catacombs", "Thoughtseize", "Young Wolf", "Gilded Goose")
                .battlefield("Forest", "Forest", "Forest");
            // Forge AI casts Pia in its first main phase and discards for her trigger, as the other seat did in the game
            s.seat1Controller = (game, player, session) -> new magicdosa.adapter.forge.ObservedAiController(game, player,
                    player.getLobbyPlayer(), session) {
                private boolean cast;

                @Override
                public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                    if (!cast && game.getPhaseHandler().getPlayerTurn() == player
                            && game.getPhaseHandler().is(forge.game.phase.PhaseType.MAIN1) && game.getStack().isEmpty()) {
                        cast = true;
                        forge.game.card.Card card = player.getCardsIn(forge.game.zone.ZoneType.Hand).stream()
                            .filter(c -> c.getName().equals("Pia, Aether Ascetic")).findFirst().orElseThrow();
                        forge.game.spellability.SpellAbility sa = card.getFirstSpellAbility();
                        sa.setActivatingPlayer(player);
                        List<forge.game.spellability.SpellAbility> out = new java.util.ArrayList<>();
                        out.add(sa);
                        return out;
                    }
                    return super.chooseSpellAbilityToPlay();
                }

                @Override
                protected boolean answerConfirmTrigger(forge.game.trigger.WrappedAbility sa) {
                    return sa.getHostCard().getName().equals("Pia, Aether Ascetic") || super.answerConfirmTrigger(sa);
                }

                // the real seat discards Thoughtseize, a card Forge AI would keep: the shadow's Forge AI, on its sample,
                // would discard another card (Forge AI pays the trigger's cost as ComputerUtil.playNoStack does)
                @Override
                public void playSpellAbilityNoStack(forge.game.spellability.SpellAbility effectSA, boolean canSetupTargets) {
                    if (canSetupTargets || effectSA.getHostCard() == null || !effectSA.getHostCard().getName().equals("Pia, Aether Ascetic")) {
                        super.playSpellAbilityNoStack(effectSA, canSetupTargets);
                        return;
                    }
                    forge.game.player.Player p = player;
                    forge.game.cost.CostPayment pay = new forge.game.cost.CostPayment(effectSA.getPayCosts(), effectSA);
                    boolean paid = pay.payComputerCosts(new forge.ai.AiCostDecision(p, effectSA, true) {
                        @Override
                        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostDiscard cost) {
                            forge.game.card.Card t = p.getCardsIn(forge.game.zone.ZoneType.Hand).stream()
                                .filter(c -> c.getName().equals("Thoughtseize")).findFirst().orElse(null);
                            return t == null ? super.visit(cost)
                                : forge.game.cost.PaymentDecision.card(new forge.game.card.CardCollection(t));
                        }
                    });
                    if (paid) {
                        forge.game.ability.AbilityUtils.resolve(effectSA);
                    }
                }
            };
            ShadowGame.Result r = s.play(2);
            boolean entered = s.events.stream().anyMatch(e -> e.getTurn() == 5 && e.hasZoneMove()
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD && e.getZoneMove().getOracleId().equals(pia));
            boolean discard = s.events.stream().anyMatch(e -> e.getTurn() == 5 && e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 1
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_HAND
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
                && e.getZoneMove().getOracleId().equals(thoughtseize));
            if (entered && discard) {
                discarded++;
            }
            clean(r);
        }
        assertTrue(discarded > 0, "Pia never entered with Thoughtseize discarded: the scenario did not test the class");
    }

    /**
     * The other seat activates Geier Reach Sanitarium in its second main phase, draws Teferi, discards another hidden
     * card and then casts the Teferi. Live, its discard choice comes before the record shows what the discarded card is,
     * and the sample may have made that card the Teferi; the Teferi's reveal (taken after our own discard answer, inside
     * the effect) must not trade identities with the card the effect holds, or the effect discards the Teferi under the
     * drawn card's ID and the recorded cast finds no card (before the fix: 1 of 32 decisions did not match).
     */
    @Test
    void castOfACardDrawnInsideAnEffectThatDiscardsAnother() throws Exception {
        for (String name : new String[] {"tefcast-1-0-0", "tefcast-1-0-1"}) { // names seed the games and the sample
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 26).deck("Plains", 30).deck("Geier Reach Sanitarium", 4)
                .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
                .hand("Plains")
                .battlefield("Island", "Plains");
            s.seat(1).deck("Island", 14).deck("Plains", 14).deck("Wrath of the Skies", 4).deck("Teferi, Time Raveler", 24)
                .deck("Geier Reach Sanitarium", 4)
                .library("Island", "Teferi, Time Raveler", "Plains")
                .hand("Wrath of the Skies", "Island", "Plains")
                .battlefield("Geier Reach Sanitarium", "Island", "Plains", "Plains", "Island", "Island");
            ShadowGame.Result r = s.play(3);
            assertTrue(s.events.stream().anyMatch(e -> e.hasResolutionChoice() && e.getResolutionChoice().getSeat() == 1
                && e.getResolutionChoice().getEnginePrompt().equals("chooseCardsToDiscardFrom")), name + ": no discard by seat 1");
            assertTrue(casts(s, 1, "Teferi, Time Raveler"), name + ": Teferi not cast");
            clean(r);
        }
    }

    /**
     * The other seat's Soul-Guide Lantern enters ("exile target card from a graveyard") with two or three non-basic lands
     * in seat 0's graveyard: Forge AI picks one of them at random (ComputerUtilCard.getBestLandAI), so the replayed seat
     * takes the targets the real stream shows for its trigger (before: about half the seeds targeted another land).
     */
    @Test
    void replayedTriggerTakesItsRecordedTargets() throws Exception {
        String[][] yards = {{"Marsh Flats", "Polluted Delta"}, {"Marsh Flats", "Polluted Delta", "Flooded Strand"},
            {"Watery Grave", "Hallowed Fountain"}};
        String[] names = {"lantern-0-1", "lantern-1-0", "lantern-2-0"}; // names seed the games
        for (int y = 0; y < yards.length; y++) {
            Scenario s = new Scenario(names[y], 5, 1);
            s.seat(0).deck("Island", 26).deck("Plains", 26).deck("Marsh Flats", 2).deck("Polluted Delta", 2).deck("Flooded Strand", 2)
                .deck("Watery Grave", 1).deck("Hallowed Fountain", 1)
                .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
                .hand("Plains")
                .battlefield("Island", "Plains")
                .graveyard(yards[y]);
            s.seat(1).deck("Forest", 52).deck("Soul-Guide Lantern", 4).deck("Ancient Stirrings", 4)
                .library("Forest", "Forest", "Forest")
                .hand("Soul-Guide Lantern", "Forest")
                .battlefield("Forest", "Forest");
            ShadowGame.Result r = s.play(2);
            assertTrue(s.events.stream().anyMatch(e -> e.hasTriggerStacked() && e.getTriggerStacked().getSeat() == 1
                && e.getTriggerStacked().getTargetsCount() == 1), s.name + ": no targeted trigger of seat 1");
            clean(r);
        }
    }

    /**
     * 2026-11-28: library cards a seat is shown for a choice (a fetchland's search, Expressive Iteration's look at the
     * top three) carry their identity in that seat's observation while the choice is open; before, each was an unknown
     * library card (no oracle_id, so no token: the network could not tell the candidates apart). The shadow must still
     * match every decision.
     */
    @Test
    void libraryCardsShownForAChoiceCarryTheirIdentity() throws Exception {
        for (String name : new String[] {"shown-0", "shown-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 0);
            s.seat(0).deck("Mountain", 18).deck("Island", 10).deck("Steam Vents", 4).deck("Bloodstained Mire", 4)
                .deck("Lightning Bolt", 4).deck("Preordain", 4).deck("Lava Dart", 4).deck("Expressive Iteration", 4)
                .deck("Monastery Swiftspear", 4).deck("Mishra's Bauble", 4)
                .library("Lightning Bolt", "Preordain", "Lava Dart", "Monastery Swiftspear", "Mountain", "Island", "Steam Vents")
                .hand("Expressive Iteration")
                .battlefield("Bloodstained Mire", "Steam Vents", "Mountain");
            s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
            ShadowGame.Result r = s.play(3);
            List<magicdosa.protocol.v1.DecisionRequest> shown = s.requests.stream()
                .filter(q -> q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS)
                .filter(q -> q.getCandidatesList().stream().anyMatch(c -> zoneOf(q, c) == magicdosa.protocol.v1.Zone.ZONE_LIBRARY))
                .toList();
            String what = name + ": " + shown.stream().map(q -> q.getContext().getEnginePrompt()).toList();
            assertTrue(shown.stream().anyMatch(q -> q.getContext().getEnginePrompt().equals("Select a card from your library")),
                what + ": no fetchland search");
            assertTrue(shown.stream().anyMatch(q -> q.getContext().getEnginePrompt().equals("Choose card(s) to put into hand")),
                what + ": no Expressive Iteration look");
            for (magicdosa.protocol.v1.DecisionRequest q : shown) {
                java.util.Set<Long> ids = new java.util.HashSet<>();
                for (magicdosa.protocol.v1.Candidate c : q.getCandidatesList()) {
                    long id = candidateId(c);
                    assertTrue(ids.add(id), what + ": candidate " + id + " offered twice");
                    String oracle = q.getObservation().getObjectsList().stream().filter(g -> g.getId() == id)
                        .map(magicdosa.protocol.v1.GameObject::getOracleId).findFirst().orElse("");
                    assertTrue(!oracle.isEmpty(), what + ": candidate " + id + " of \"" + q.getContext().getEnginePrompt()
                        + "\" has no identity");
                }
            }
            // a fetch before the look shuffles the library, so the top three may repeat a name
            magicdosa.protocol.v1.DecisionRequest look = shown.stream()
                .filter(q -> q.getContext().getEnginePrompt().equals("Choose card(s) to put into hand")).findFirst().orElseThrow();
            assertTrue(look.getCandidatesCount() >= 2, name + ": the look offers " + look.getCandidatesCount() + " cards");
            // the encoder makes each a token of its own card: every candidate points at a different token with a card
            magicdosa.agent.encoder.Encoder enc = new magicdosa.agent.encoder.Encoder(magicdosa.agent.encoder.Vocab.load());
            for (magicdosa.protocol.v1.DecisionRequest q : shown) {
                magicdosa.agent.encoder.Encoder.Encoded e = enc.encode(q);
                java.util.Set<Integer> tokens = new java.util.HashSet<>();
                for (int i = 0; i < q.getCandidatesCount(); i++) {
                    int t = e.candRef0()[i];
                    assertTrue(t >= 0 && tokens.add(t), what + ": candidate " + i + " has no token of its own (" + t + ")");
                    assertTrue(e.tokenCard()[t] != magicdosa.agent.encoder.Vocab.PAD, what + ": candidate " + i + "'s token has no card");
                }
            }
            clean(r);
        }
    }

    private static long candidateId(magicdosa.protocol.v1.Candidate c) {
        return c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
    }

    private static magicdosa.protocol.v1.Zone zoneOf(magicdosa.protocol.v1.DecisionRequest q, magicdosa.protocol.v1.Candidate c) {
        long id = candidateId(c);
        return q.getObservation().getObjectsList().stream().filter(g -> g.getId() == id).map(magicdosa.protocol.v1.GameObject::getZone)
            .findFirst().orElse(magicdosa.protocol.v1.Zone.ZONE_NONE);
    }

    private static boolean casts(Scenario s, int seat, String card) {
        String oracle = Scenario.keys().oracleIdByName(card);
        return s.events.stream().anyMatch(e -> e.hasCastSpell() && e.getCastSpell().getSeat() == seat
            && e.getCastSpell().getSpell().getCard().getOracleId().equals(oracle));
    }

    /**
     * 738b927, 0bd2dc8: seat 0's Forge AI weighs Kozilek's Command ({X}{C}{C}, a Charm) over several priorities and
     * leaves an X on it; the potential-cast check must not count that X, and the X a cast announced must survive Forge
     * AI's target and mode logic (before the fixes 2 of 65 decisions did not match).
     */
    @Test
    void kozileksCommandKeepsItsAnnouncedX() throws Exception {
        for (int v = 0; v < 3; v++) {
            Scenario s = new Scenario("kozilek-" + v, 5, 0);
            s.seat(0).deck("Forest", 26).deck("Eldrazi Temple", 4).deck("Kozilek's Command", 4).deck("Basking Broodscale", 4)
                .deck("Ancient Stirrings", 4).deck("Malevolent Rumble", 4).deck("Sowing Mycospawn", 4).deck("Urza's Saga", 4)
                .deck("Ugin's Labyrinth", 4).deck("Dismember", 2)
                .library("Forest", "Basking Broodscale", "Forest", "Eldrazi Temple", "Forest", "Ancient Stirrings")
                .hand(v == 2 ? new String[] {"Kozilek's Command", "Forest"} : new String[] {"Kozilek's Command", "Kozilek's Command"})
                .battlefield(v == 1 ? new String[] {"Eldrazi Temple", "Eldrazi Temple", "Forest"}
                    : new String[] {"Eldrazi Temple", "Forest", "Forest", "Forest"});
            s.seat(1).deck("Mountain", 20).deck("Monastery Swiftspear", 4).deck("Lightning Bolt", 4).deck("Dragon's Rage Channeler", 4)
                .deck("Slickshot Show-Off", 4).deck("Preordain", 4).deck("Lava Dart", 4).deck("Mishra's Bauble", 4)
                .deck("Expressive Iteration", 4).deck("Cori-Steel Cutter", 4).deck("Steam Vents", 4)
                .library("Mountain", "Lightning Bolt", "Mountain", "Preordain", "Mountain", "Lava Dart")
                .hand("Preordain", "Lava Dart", "Mishra's Bauble")
                .battlefield("Monastery Swiftspear", "Dragon's Rage Channeler", "Mountain", "Steam Vents");
            ShadowGame.Result r = s.play(4);
            assertTrue(casts(s, 0, "Kozilek's Command"), s.name + ": Kozilek's Command not cast");
            clean(r);
        }
    }

    /**
     * Seat 0's Forge AI casts Kozilek's Command (two modes, each targeting a player) with Eldrazi Temple mana during the
     * other seat's attack. Asked for the modes inside CharmEffect.makeChoices, Forge AI's weighing (CharmAi) chains the
     * modes onto the spell, and makeChoices appends them again unless the weighing's chain is undone: the shadow then
     * asks two more targets than the real game (before the fix: a TARGET where the real game asks priority).
     */
    @Test
    void kozileksCommandCarriesItsModesOnce() throws Exception {
        String[][] hands = {{"Kozilek's Command", "Forest"}, {"Kozilek's Command", "Kozilek's Command"}};
        for (int h = 0; h < hands.length; h++) {
            Scenario s = new Scenario("kcatk-" + (h + 1) + "-2-0", 5, 1); // the name seeds the game
            s.seat(0).deck("Forest", 26).deck("Eldrazi Temple", 4).deck("Kozilek's Command", 4).deck("Basking Broodscale", 4)
                .deck("Ancient Stirrings", 4).deck("Malevolent Rumble", 4).deck("Sowing Mycospawn", 4).deck("Urza's Saga", 4)
                .deck("Ugin's Labyrinth", 4).deck("Dismember", 2)
                .library("Forest", "Basking Broodscale", "Forest", "Eldrazi Temple", "Forest", "Ancient Stirrings")
                .hand(hands[h])
                .battlefield("Eldrazi Temple", "Eldrazi Temple", "Forest");
            s.seat(1).deck("Mountain", 20).deck("Monastery Swiftspear", 4).deck("Lightning Bolt", 4).deck("Dragon's Rage Channeler", 4)
                .deck("Slickshot Show-Off", 4).deck("Preordain", 4).deck("Lava Dart", 4).deck("Mishra's Bauble", 4)
                .deck("Expressive Iteration", 4).deck("Cori-Steel Cutter", 4).deck("Steam Vents", 4)
                .library("Mountain", "Mountain", "Mountain", "Preordain", "Mountain", "Lava Dart")
                .hand("Mountain")
                .battlefield("Monastery Swiftspear", "Mountain", "Steam Vents");
            ShadowGame.Result r = s.play(3);
            String oracle = Scenario.keys().oracleIdByName("Kozilek's Command");
            assertTrue(s.events.stream().anyMatch(e -> e.hasCastSpell() && e.getCastSpell().getSeat() == 0
                && e.getStep() == magicdosa.protocol.v1.Step.STEP_DECLARE_ATTACKERS
                && e.getCastSpell().getSpell().getCard().getOracleId().equals(oracle)
                && e.getCastSpell().getTargetsCount() == 2), s.name + ": Kozilek's Command not cast with two targets in the attack");
            clean(r);
        }
    }

    /**
     * New Forge (2.0.17) shadow class: the other seat pays with Gemstone Caverns that has a luck counter ("add one mana
     * of any color" is a sub-ability, so Forge asks its controller for the colour as the mana is made). Forge AI chose
     * the colour inside its payment, so the record has no chooseColor; the shadow's replay asked one, found none and
     * made another colour, so the recorded spell could not be paid as in the real game (AllPairings seeds 85000+,
     * Broodscale mirror m2-g2). The replay now makes the recorded colour.
     */
    @Test
    void gemstoneCavernsMakesTheRecordedColour() throws Exception {
        for (String name : new String[] {"caverns-0", "caverns-1", "caverns-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Forest", 56).deck("Basking Broodscale", 4)
                .library("Forest", "Forest", "Forest").hand("Forest")
                .battlefield("Basking Broodscale", "Forest");
            // the real case: a {1}{G} spell paid with a Forest and the Caverns' any-colour mana for the generic
            s.seat(1).deck("Forest", 20).deck("Gemstone Caverns", 4).deck("Malevolent Rumble", 36)
                .library("Malevolent Rumble", "Forest", "Malevolent Rumble")
                .hand("Malevolent Rumble", "Malevolent Rumble")
                .battlefieldWith("Gemstone Caverns", "luck", 1).battlefield("Forest");
            ShadowGame.Result r = s.play(2);
            assertTrue(casts(s, 1, "Malevolent Rumble"), s.name + ": Malevolent Rumble not cast");
            assertEquals(List.of(), r.replayMismatches, s.name + ": the other seat's replay");
            clean(r);
        }
    }

    /**
     * f7bcbe3: a rebuilt Urza's Saga with lore counters has the abilities its chapters gave it for good (I: "{T}: Add
     * {C}", II: the Construct ability); a recovery-2 rebuild without them left the mana ability out of the candidates.
     */
    @Test
    void rebuiltSagaKeepsItsChapterAbilities() throws Exception {
        Scenario s = new Scenario("saga", 5, 0);
        s.seat(0).deck("Forest", 52).deck("Urza's Saga", 4).deck("Ancient Stirrings", 4)
            .library("Forest", "Forest", "Forest").hand("Forest")
            .battlefieldWith("Urza's Saga", "lore", 2).battlefield("Forest");
        s.seat(1).deck("Mountain", 56).deck("Lightning Bolt", 4).library("Mountain", "Mountain").hand("Lightning Bolt");
        SnapshotBuilder.Result built = s.build();
        assertEquals(List.of(), built.gaps());
        forge.game.card.Card saga = built.game().getCardsIn(forge.game.zone.ZoneType.Battlefield).stream()
            .filter(c -> c.getName().equals("Urza's Saga")).findFirst().orElseThrow();
        assertEquals(2, saga.getCounters(forge.game.card.CounterEnumType.LORE));
        assertEquals(1, saga.getManaAbilities().size(), "Urza's Saga gains {T}: Add {C}");
        assertTrue(saga.getSpellAbilities().stream().anyMatch(sa -> sa.getApi() == forge.game.ability.ApiType.Token),
            "Urza's Saga gains the Construct ability");
    }

    /**
     * Final four-deck test 12-14 (c3-3-1-g3 seat 0, turn 10: "rebuilt turn start differs", objects#.attacked_this_turn):
     * the turn start is taken at the end of the turn before, whose attackers Forge still counts as having attacked this
     * turn; a rebuilt turn start had none. The builder gives them an attack this turn (no combat under way); the others
     * have none.
     */
    @Test
    void rebuildKeepsTheAttackersOfTheTurnBefore() throws Exception {
        Scenario s = new Scenario("attacked-rebuild", 5, 1);
        s.seat(0).deck("Mountain", 52).deck("Monastery Swiftspear", 8).library("Mountain", "Mountain").hand("Mountain")
            .battlefield("Monastery Swiftspear", "Mountain").attacked("Monastery Swiftspear");
        s.seat(1).deck("Mountain", 56).deck("Monastery Swiftspear", 4).library("Mountain", "Mountain")
            .battlefield("Monastery Swiftspear", "Mountain");
        SnapshotBuilder.Result built = s.build();
        assertEquals(List.of(), built.gaps());
        List<String> attacks = new java.util.ArrayList<>();
        for (forge.game.card.Card c : built.game().getCardsIn(forge.game.zone.ZoneType.Battlefield)) {
            if (c.isCreature()) {
                attacks.add(built.game().getPlayers().indexOf(c.getController()) + ":" + c.isTapped() + ":"
                    + c.getDamageHistory().getCreatureAttacksThisTurn() + ":" + c.getDamageHistory().getCreatureAttackedThisCombat());
            }
        }
        java.util.Collections.sort(attacks);
        // seat 0: the untapped Swiftspear did not attack, the tapped one did; seat 1's did not; no combat under way
        assertEquals(List.of("0:false:0:0", "0:true:1:0", "1:false:0:0"), attacks);
    }

    /**
     * 2026-12-14 (cover2 ShadowCheck, cov2-0-g2 seat 1, turns 19-20: "rebuilt turn start differs", objects#.zone): with
     * Containment Priest on the battlefield ("if a nontoken creature would enter the battlefield and it wasn't cast,
     * exile it instead"), a rebuild put the other creatures it placed after the Priest into exile (Samwise Gamgee,
     * Ajani, Nacatl Avenger). The builder places permanents with the replacement effects of those already there off.
     */
    @Test
    void rebuildPlacesCreaturesUnderContainmentPriest() throws Exception {
        Scenario s = new Scenario("containment-priest-rebuild", 5, 0);
        s.seat(0).deck("Forest", 52).deck("Containment Priest", 4).deck("Monastery Swiftspear", 4)
            .library("Forest", "Forest").hand("Forest")
            .battlefield("Containment Priest", "Monastery Swiftspear", "Forest");
        s.seat(1).deck("Mountain", 56).deck("Monastery Swiftspear", 4).library("Mountain", "Mountain")
            .battlefield("Monastery Swiftspear", "Mountain");
        SnapshotBuilder.Result built = s.build();
        forge.game.Game game = built.game();
        List<String> field = game.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream().map(forge.game.card.Card::getName)
            .sorted().toList();
        assertEquals(List.of("Containment Priest", "Forest", "Monastery Swiftspear", "Monastery Swiftspear", "Mountain"), field);
        assertEquals(List.of(), game.getCardsIn(forge.game.zone.ZoneType.Exile).stream().map(forge.game.card.Card::getName).toList());
        // the Priest's replacement works again once the state is built
        assertTrue(game.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream()
            .filter(c -> c.getName().equals("Containment Priest"))
            .allMatch(c -> c.getReplacementEffects().stream().noneMatch(forge.game.CardTraitBase::isSuppressed)));
    }

    /**
     * 2026-12-14 (random sideboarding coverage run, cov8-3-g2 D74-D82): Ob Nixilis, the Adversary (casualty X) with no
     * creature to sacrifice. Paying casualty was offered; paid, the sacrifice could not be made, the cast was undone, and
     * the third time the action was refused as illegal (an unintended fallback). Casualty is offered only when a
     * creature can be sacrificed for it; with one, paying it sacrifices the creature and copies Ob Nixilis.
     */
    @Test
    void casualtyIsOfferedOnlyWithACreatureToSacrifice() throws Exception {
        for (boolean creature : new boolean[] {false, true}) {
            Scenario s = new Scenario("casualty-" + creature, 5, 0);
            s.seat(0).deck("Swamp", 20).deck("Mountain", 20).deck("Ob Nixilis, the Adversary", 4).deck("Monastery Swiftspear", 4)
                .deck("Lightning Bolt", 12)
                .library("Swamp", "Mountain", "Swamp", "Mountain")
                .hand("Ob Nixilis, the Adversary")
                .battlefield("Swamp", "Mountain", "Swamp");
            if (creature) {
                s.seat(0).battlefield("Monastery Swiftspear");
            }
            s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
            String obn = Scenario.keys().oracleIdByName("Ob Nixilis, the Adversary");
            boolean[] cast = {false};
            List<Integer> casualty = new java.util.ArrayList<>();
            s.script = r -> {
                magicdosa.protocol.v1.DecisionResponse.Builder out = magicdosa.protocol.v1.DecisionResponse.newBuilder()
                    .setGameId(r.getGameId()).setDecisionId(r.getDecisionId());
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        if (r.getCandidates(i).hasCastSpell()) {
                            long id = r.getCandidates(i).getCastSpell().getCardId();
                            if (r.getObservation().getObjectsList().stream()
                                    .anyMatch(o -> o.getId() == id && o.getOracleId().equals(obn))) {
                                cast[0] = true;
                                return out.addChosen(i).build();
                            }
                        }
                    }
                }
                if (r.getContext().getEnginePrompt().startsWith("Pay for Casualty")) {
                    casualty.add(r.getCandidatesCount());
                    return out.addChosen(r.getCandidatesCount() - 1).build(); // pay it when offered
                }
                return null;
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], creature + ": Ob Nixilis was not cast");
            assertEquals(creature ? List.of(2) : List.of(), casualty, creature + ": casualty asked (0 or 1) only with a creature");
            long onBattlefield = s.events.stream().filter(e -> e.getViewerSeat() == 0 && e.hasZoneMove()
                && e.getZoneMove().getOracleId().equals(obn)
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD).count();
            assertTrue(onBattlefield >= 1, creature + ": Ob Nixilis did not resolve");
            String swiftspear = Scenario.keys().oracleIdByName("Monastery Swiftspear");
            assertEquals(creature, s.events.stream().anyMatch(e -> e.getViewerSeat() == 0 && e.hasZoneMove()
                && e.getZoneMove().getOracleId().equals(swiftspear)
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD), creature + ": casualty's sacrifice");
            assertEquals(1, s.events.stream().filter(e -> e.getViewerSeat() == 0 && e.hasCastSpell()
                && e.getCastSpell().getSpell().getCard().getOracleId().equals(obn)).count(), creature + ": cast once");
            clean(r);
        }
    }

    /**
     * 2026-12-14 (random sideboarding smoke, rsbI-0-g3 and rsbI-2-g2, recovery 2 failed): the other seat is an agent and
     * casts Murktide Regent (delve). The adapter's castability checks answer delve with the first graveyard cards and
     * recorded that answer as a chooseCardsToDelve choice too, one of them between the cast and the real choice; the
     * shadow paid the cast with that check's cards and exiled the wrong ones. Cost-check answers are no longer recorded.
     */
    @Test
    void theOtherSeatsDelveIsTheRecordedChoiceNotACostCheck() throws Exception {
        String[] grave = {"Lightning Bolt", "Preordain", "Mishra's Bauble", "Lava Dart", "Expressive Iteration",
            "Consign to Memory", "Spell Pierce"};
        Scenario s = new Scenario("delve-0", 5, 1);
        s.seat(0).deck("Island", 30).deck("Mountain", 26).deck("Lightning Bolt", 4)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Lightning Bolt") // an instant: seat 0 is asked again after the other seat's cast
            .battlefield("Island", "Mountain");
        s.seat(1).deck("Island", 14).deck("Steam Vents", 14).deck("Murktide Regent", 4).deck("Lightning Bolt", 4)
            .deck("Preordain", 4).deck("Mishra's Bauble", 4).deck("Lava Dart", 4).deck("Expressive Iteration", 4)
            .deck("Consign to Memory", 4).deck("Spell Pierce", 4)
            .library("Island", "Island", "Island", "Island")
            .hand("Murktide Regent")
            .battlefield("Island", "Island", "Steam Vents")
            .graveyard(grave);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        boolean[] cast = {false};
        java.util.List<Long> delved = new java.util.ArrayList<>();
        String murktide = Scenario.keys().oracleIdByName("Murktide Regent");
        s.seat1Script = r -> {
            magicdosa.protocol.v1.DecisionResponse.Builder out = magicdosa.protocol.v1.DecisionResponse.newBuilder()
                .setGameId(r.getGameId()).setDecisionId(r.getDecisionId());
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                    && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getCandidates(i).hasCastSpell()) {
                        long id = r.getCandidates(i).getCastSpell().getCardId();
                        if (r.getObservation().getObjectsList().stream()
                                .anyMatch(o -> o.getId() == id && o.getOracleId().equals(murktide))) {
                            cast[0] = true;
                            return out.addChosen(i).build();
                        }
                    }
                }
            }
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS
                    && r.getContext().getEnginePrompt().equals("delve")) {
                // the last cards: a castability check takes the first ones
                int n = r.getConstraints().getMin();
                for (int i = r.getCandidatesCount() - n; i < r.getCandidatesCount(); i++) {
                    out.addChosen(i);
                    delved.add(r.getCandidates(i).getCardId());
                }
                return out.build();
            }
            return null;
        };
        ShadowGame.Result r = s.play(2);
        assertTrue(cast[0], "seat 1 did not cast Murktide Regent");
        assertTrue(!delved.isEmpty(), "seat 1 was not asked to delve");
        for (long id : delved) {
            assertTrue(s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getPrevId() == id
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_EXILE), "card " + id + " was not exiled");
        }
        assertEquals(1, s.events.stream().filter(e -> e.getViewerSeat() == 0 && e.hasResolutionChoice()
            && e.getResolutionChoice().getEnginePrompt().equals("chooseCardsToDelve")).count(),
            "one recorded delve choice: the cast's");
        clean(r);
    }

    /**
     * 2026-11-30 (sf8 rerun, sf-4-g1 D101 and sf-2-g3 D257, recovery 3): the other seat is an agent and casts Lava Dart
     * by flashback, sacrificing a basic Mountain where Forge AI would sacrifice its Steam Vents. The shadow plays a
     * recorded action Forge AI also chose Forge AI's own way, and Forge AI picked the cost's card itself: the shadow
     * sacrificed the Steam Vents, and every later decision of the turn differed. A cost that uses a card other than the
     * action's own source is now paid with the recorded cards (the recorded action played the scripted way).
     */
    @Test
    void theOtherSeatsSacrificeForAFlashbackCostIsTheRecordedOne() throws Exception {
        String sacrificed = "a3fb7228-e76b-4e96-a40e-20b5fed75685"; // the basic Mountain
        // as in sf-4-g1: seat 0's turn, the other seat's lands tapped, Slickshot Show-Off on its side; the other seat
        // flashes Lava Dart back in seat 0's first main phase, where the shadow's Forge AI makes the same play (and,
        // before the fix, sacrificed the Steam Vents)
        Scenario s = new Scenario("flashback-sac-0", 5, 0);
        s.seat(0).deck("Island", 30).deck("Mountain", 26).deck("Lightning Bolt", 4)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Mountain", "Lightning Bolt") // an instant: seat 0 is asked again after the other seat's cast
            .battlefield("Island", "Mountain");
        s.seat(0).life = 5;
        s.seat(1).deck("Mountain", 20).deck("Steam Vents", 20).deck("Lava Dart", 10).deck("Slickshot Show-Off", 10)
            .library("Slickshot Show-Off", "Slickshot Show-Off", "Slickshot Show-Off", "Slickshot Show-Off")
            .battlefield("Slickshot Show-Off")
            .tapped("Mountain", "Steam Vents")
            .graveyard("Lava Dart");
        // seat 0 holds its Lightning Bolt and passes (so it is asked at every stop after the other seat's cast)
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        boolean[] cast = {false};
        s.seat1Script = r -> {
            int pick = -1;
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
                    for (int i = 0; i < r.getCandidatesCount() && !cast[0] && main; i++) {
                        if (r.getCandidates(i).hasCastSpell()) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                }
                case DECISION_TYPE_TARGET -> {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasTarget() && r.getCandidates(i).getTarget().hasPlayerSeat()
                                && r.getCandidates(i).getTarget().getPlayerSeat() == 0) {
                            pick = i;
                        }
                    }
                }
                case DECISION_TYPE_CHOOSE_CARDS -> {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        long id = r.getCandidates(i).getCardId();
                        if (r.getObservation().getObjectsList().stream()
                                .anyMatch(o -> o.getId() == id && o.getOracleId().equals(sacrificed))) {
                            pick = i;
                        }
                    }
                }
                default -> { }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(2); // seat 0 is first asked in its turn 6; the shadow follows turn 5 from the start
        assertTrue(cast[0], "seat 1 did not cast Lava Dart by flashback");
        assertTrue(s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 1
            && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
            && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
            && e.getZoneMove().getOracleId().equals(sacrificed)), "seat 1 did not sacrifice the scripted land");
        clean(r);
    }

    /**
     * 2026-11-30 (tm-12-g1 D113, tm-32-g2, tm-102-g2; recovery 3): an agent seat floats R from two Mountains (and U) and
     * pays a {1}{R} spell choosing the second Mountain's R first. Forge's pool removes the first unit equal to the chosen
     * one (Mana.equals ignores the source of a basic land's mana), so the pool spent the other Mountain's R while the
     * payment recorded the chosen one: the record named one Mountain twice, and the other seat's shadow kept another
     * unit than the real game. The decision layer now takes the chosen unit itself out of the pool: the recorded payment
     * and the units the pool spent agree, and the shadow follows.
     */
    /**
     * Expressive Iteration exiles a card the other seat's shadow does not know until it is shown in exile, and "you may
     * play the exiled card" remembers the card it exiled. The shadow's sampled card there takes the shown identity by
     * trading places with a card of that name from the library: the effect (and the card's own links) must follow the
     * game object, or the recorded cast from exile is not among the seat's abilities (audit-adapter P1, sgen1-101-g3).
     */
    @Test
    void aCardCastFromExpressiveIterationsExileIsReplayed() throws Exception {
        // seat 0 has turn 4 and nothing to do in seat 1's turn 5 (no lands, no spells): as in sgen1-101-g3 turn 8, its
        // shadow meets the exile on its own events, not ahead at a decision of its own
        Scenario s = new Scenario("ei-exile-0", 4, 0);
        s.seat(0).deck("Island", 30).deck("Mountain", 26).deck("Lightning Bolt", 4)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Island");
        s.seat(1).deck("Mountain", 24).deck("Island", 23).deck("Mishra's Bauble", 1).deck("Expressive Iteration", 4)
            .deck("Preordain", 8)
            .library("Island", "Preordain", "Mishra's Bauble", "Mountain", "Mountain")
            .hand("Expressive Iteration")
            .battlefield("Mountain", "Island");
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        String ei = "c7aecca5-2f67-4245-ab2d-e723d8b23a67";
        String bauble = "63afc3d1-7653-476e-838f-fc18d4a62a21";
        boolean[] castEi = {false};
        boolean[] castBauble = {false};
        s.seat1Script = r -> {
            int pick = -1;
            boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && main) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    var c = r.getCandidates(i);
                    String oracle = c.hasCastSpell() ? c.getCastSpell().getSpell().getCard().getOracleId() : "";
                    if (!castEi[0] && oracle.equals(ei)) {
                        pick = i;
                        castEi[0] = true;
                    } else if (castEi[0] && !castBauble[0] && oracle.equals(bauble)) {
                        pick = i;
                        castBauble[0] = true;
                    }
                }
            } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS) {
                // keep the Bauble out of the hand and off the bottom: it is the card exiled
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    long id = r.getCandidates(i).getCardId() != 0 ? r.getCandidates(i).getCardId()
                        : r.getCandidates(i).hasTarget() ? r.getCandidates(i).getTarget().getEntityId() : 0;
                    boolean isBauble = false;
                    for (var o : r.getObservation().getObjectsList()) {
                        if (o.getId() == id && o.getOracleId().equals(bauble)) {
                            isBauble = true;
                        }
                    }
                    if (id != 0 && !isBauble) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(2);
        assertTrue(castEi[0], "seat 1 did not cast Expressive Iteration");
        assertTrue(castBauble[0], "seat 1 did not cast the exiled Mishra's Bauble");
        String why = "replay: " + r.replayMismatches + "; samples: " + r.samples;
        assertTrue(r.replayMismatches.stream().noneMatch(m -> m.contains("not found among the seat's abilities")), why);
        clean(r);
    }

    /**
     * Plot exiles a card from the hand face up; plotted is a field of the card, and a later turn casts it from exile
     * without paying its mana cost. The other seat's shadow learns the plotted card only as it is exiled: its sampled
     * hand card takes the identity there, and the plotted mark must go with the game object, or the recorded cast in
     * the later turn is not among the seat's abilities (audit-adapter P1, the card-field form of it).
     */
    @Test
    void aPlottedCardTheShadowLearnsInExileIsCastLater() throws Exception {
        Scenario s = new Scenario("plot-exile-0", 4, 0);
        s.seat(0).deck("Island", 30).deck("Mountain", 26).deck("Lightning Bolt", 4)
            .library("Island", "Mountain", "Island", "Mountain", "Island", "Mountain")
            .hand("Island");
        s.seat(1).deck("Mountain", 40).deck("Island", 19).deck("Slickshot Show-Off", 1)
            .library("Mountain", "Island", "Mountain", "Island")
            .hand("Slickshot Show-Off")
            .battlefield("Mountain", "Mountain");
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        String slickshot = "74c7a029-59aa-4511-8e4c-f8f167cda4e2";
        boolean[] plotted = {false};
        boolean[] cast = {false};
        s.seat1Script = r -> {
            int pick = -1;
            boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
            int turn = r.getObservation().getGame().getTurn();
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && main) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    var c = r.getCandidates(i);
                    long source = c.hasActivateAbility() ? c.getActivateAbility().getSourceId() : 0;
                    String sourceOracle = "";
                    for (var o : r.getObservation().getObjectsList()) {
                        if (o.getId() == source) {
                            sourceOracle = o.getOracleId();
                        }
                    }
                    if (!plotted[0] && turn == 5 && sourceOracle.equals(slickshot)
                            && c.getActivateAbility().getAbility().hasKeyword()) {
                        pick = i; // the plot special action
                        plotted[0] = true;
                    } else if (plotted[0] && !cast[0] && turn == 7 && c.hasCastSpell()
                            && c.getCastSpell().getSpell().getCard().getOracleId().equals(slickshot)) {
                        pick = i;
                        cast[0] = true;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(4);
        assertTrue(plotted[0], "seat 1 did not plot Slickshot Show-Off");
        assertTrue(cast[0], "seat 1 did not cast the plotted Slickshot Show-Off");
        String why = "replay: " + r.replayMismatches + "; samples: " + r.samples;
        assertTrue(r.replayMismatches.stream().noneMatch(m -> m.contains("not found among the seat's abilities")), why);
        clean(r);
    }

    /**
     * audit-adapter R1 (2026-12-04): a game rebuilt from a snapshot (recovery 2) where Seam Rip holds a card exiled until
     * it leaves the battlefield (protocol 36 exiled_until_leaves_id). The rebuilt Seam Rip must hold the card and return
     * it when it leaves; before, the card stayed in exile for good and every comparison differed while it was held.
     */
    @Test
    void aRebuiltSeamRipStillReturnsTheCardItHolds() throws Exception {
        Scenario s = new Scenario("seam-rip-0", 5, 0);
        s.seat(0).deck("Mountain", 56).deck("Monastery Swiftspear", 4)
            .library("Mountain", "Mountain")
            .battlefield("Mountain")
            .exiledUntilLeaves("Monastery Swiftspear", 1, "Seam Rip");
        s.seat(1).deck("Plains", 56).deck("Seam Rip", 4)
            .library("Plains", "Plains")
            .battlefield("Seam Rip", "Plains");
        SnapshotBuilder.Result built = s.build();
        String[] got = new String[1];
        Thread t = new Thread(() -> {
            forge.game.Game game = built.game();
            forge.game.player.Player p0 = game.getPlayers().get(0);
            forge.game.player.Player p1 = game.getPlayers().get(1);
            forge.game.card.Card rip = null;
            for (forge.game.card.Card c : p1.getCardsIn(forge.game.zone.ZoneType.Battlefield)) {
                if (c.getName().equals("Seam Rip")) {
                    rip = c;
                }
            }
            forge.game.card.Card held = p0.getCardsIn(forge.game.zone.ZoneType.Exile).get(0);
            String linked = rip.getUntilLeavesBattlefield().contains(held) + " " + (held.getExiledWith() == rip);
            game.getAction().moveToGraveyard(rip, null, null);
            got[0] = linked + " " + p0.getCardsIn(forge.game.zone.ZoneType.Exile).size() + " "
                + p0.getCardsIn(forge.game.zone.ZoneType.Battlefield).size();
        }, "Game-seam-rip-test");
        t.start();
        t.join();
        assertEquals("true true 0 2", got[0], "held and linked; after Seam Rip left: seat 0's exile, its battlefield");
        assertTrue(built.gaps().stream().noneMatch(g -> g.contains("links unknown")), "gaps: " + built.gaps());
    }

    /**
     * audit-adapter (encoder-11 verification, 2026-12-04): a kicker spell the other seat cast without its kicker. Forge AI
     * does not cast this instant here, so the replay sets the cast up itself; Forge lists one ability per optional-cost
     * combination, the one the replaying controller prefers (kicked, as it can pay), and spell keys do not tell kicker
     * apart: the shadow cast it kicked. The cast's recorded optional costs now come first (Orim's Chant has the same shape).
     */
    @Test
    void aKickerSpellCastWithoutItsKickerIsReplayedWithout() throws Exception {
        Scenario s = new Scenario("kicker-0", 4, 0);
        s.seat(0).deck("Mountain", 56).deck("Monastery Swiftspear", 4)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain");
        s.seat(1).deck("Island", 52).deck("Consult the Star Charts", 4).deck("Preordain", 4)
            .library("Island", "Preordain", "Island", "Island", "Preordain", "Island")
            .hand("Consult the Star Charts")
            .battlefield("Island", "Island", "Island", "Island");
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        String consult = Scenario.keys().oracleIdByName("Consult the Star Charts");
        boolean[] cast = {false};
        boolean[] unkicked = {false};
        s.seat1Script = r -> {
            int pick = -1;
            boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && main && !cast[0]) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasCastSpell()
                            && r.getCandidates(i).getCastSpell().getSpell().getCard().getOracleId().equals(consult)) {
                        pick = i;
                        cast[0] = true;
                    }
                }
            } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
                    && r.getContext().getEnginePrompt().equals("optional costs")) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).getOption().getOptionalCostsCount() == 0) {
                        pick = i; // without the kicker
                        unkicked[0] = true;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(2);
        assertTrue(cast[0] && unkicked[0], "seat 1 cast Consult the Star Charts without its kicker: " + cast[0] + " " + unkicked[0]);
        clean(r);
    }

    @Test
    void theRecordedPaymentNamesTheUnitsThePoolSpent() throws Exception {
        Scenario s = new Scenario("pool-twice-0", 5, 1);
        s.seat(0).deck("Island", 30).deck("Mountain", 26).deck("Lightning Bolt", 4)
            .library("Island", "Mountain", "Island", "Mountain")
            .hand("Lightning Bolt") // an instant: seat 0 is asked after the other seat's cast
            .battlefield("Island", "Mountain");
        s.seat(1).deck("Mountain", 20).deck("Island", 20).deck("Slickshot Show-Off", 16).deck("Preordain", 4)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Slickshot Show-Off", "Preordain") // {1}{R} and {U}: every land stays worth tapping
            .battlefield("Mountain", "Mountain", "Island");
        // seat 0 holds its Lightning Bolt and passes
        s.search = magicdosa.agent.search.SearchConfig.of(2);
        s.script = r -> {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                    return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                        .setDecisionId(r.getDecisionId()).addChosen(i).build();
                }
            }
            return null;
        };
        // seat 1 casts Slickshot Show-Off in its first main phase and pays it with the two Mountains (mana payment A′,
        // protocol 30: the sources are tapped while paying; the record must name the units the pool spent)
        boolean[] cast = {false};
        s.seat1Script = r -> {
            int pick = -1;
            boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
            if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && main && !cast[0]) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    if (r.getCandidates(i).hasCastSpell() && r.getCandidates(i).getCastSpell().getSpell().getCard()
                            .getOracleId().equals("74c7a029-59aa-4511-8e4c-f8f167cda4e2")) { // Slickshot Show-Off
                        pick = i;
                        cast[0] = true;
                    }
                }
            } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                    var c = r.getCandidates(i);
                    if (c.hasManaSource() && c.getManaSource().getProduced(0).getColor().equals("R")
                            || c.hasPoolMana() && c.getPoolMana().getColor().equals("R")) {
                        pick = i;
                    }
                }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(2); // seat 0 is asked again in turn 6
        assertTrue(cast[0], "seat 1 did not cast Slickshot Show-Off");
        // the Slickshot cast's recorded payment against the units the pool spent right after it
        List<magicdosa.protocol.v1.Event> ev = new java.util.ArrayList<>(s.events);
        int at = -1;
        for (int i = 0; i < ev.size(); i++) {
            if (ev.get(i).hasCastSpell() && ev.get(i).getCastSpell().getSeat() == 1 && ev.get(i).getCastSpell().getSpell()
                    .getCard().getOracleId().equals("74c7a029-59aa-4511-8e4c-f8f167cda4e2")) {
                at = i;
            }
        }
        List<String> recorded = new java.util.ArrayList<>();
        for (var piece : ev.get(at).getCastSpell().getPaymentList()) {
            recorded.add(piece.getAbility().getProduced(0).getColor() + "/" + piece.getAbility().getSourceId());
        }
        List<String> spent = new java.util.ArrayList<>();
        for (int i = at + 1; i < ev.size() && spent.size() < recorded.size(); i++) {
            if (ev.get(i).hasManaSpent() && ev.get(i).getManaSpent().getSeat() == 1) {
                for (var m : ev.get(i).getManaSpent().getManaList()) {
                    for (int k = 0; k < Math.max(1, m.getAmount()); k++) {
                        spent.add(m.getColor() + "/" + m.getSourceId());
                    }
                }
            }
        }
        java.util.Collections.sort(recorded);
        java.util.Collections.sort(spent);
        assertEquals(2, new java.util.HashSet<>(spent).size(), "the scenario spends R from two Mountains: " + spent);
        assertEquals(spent, recorded, "recorded payment against the units the pool spent");
        // and no unit comes back to the pool in the cast's priority window (a unit spent in its place, then corrected):
        // since mana payment A′ the sources make their mana while paying, so every unit added there is spent
        int added = 0;
        for (int i = at + 1; i < ev.size() && !ev.get(i).hasPassPriority(); i++) {
            if (ev.get(i).hasManaAdded() && ev.get(i).getManaAdded().getSeat() == 1) {
                for (var m : ev.get(i).getManaAdded().getManaList()) {
                    added += Math.max(1, m.getAmount());
                }
            }
        }
        assertEquals(spent.size(), added, "mana added in the cast's window that was not spent (it came back to the pool)");
        clean(r);
    }

    /**
     * 2026-12-02: an agent seat whose trigger order Forge AI gives (a delegated decision) reports one TRIGGER_ORDER
     * event, in the order the decision layer stacks the triggers (last to first). The Forge AI call used to report its
     * own list as well, first, so the shadow replaying that seat took the wrong order and left the right one unread.
     */
    @Test
    void aDelegatedTriggerOrderIsReportedOnceAsStacked() throws Exception {
        Scenario s = new Scenario("delegated-trigger-order", 5, 1);
        s.seat(0).deck("Mountain", 40).deck("Lightning Bolt", 20)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Mountain");
        s.seat(1).deck("Mountain", 30).deck("Monastery Swiftspear", 15).deck("Lightning Bolt", 15)
            .library("Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Monastery Swiftspear", "Monastery Swiftspear", "Mountain", "Mountain");
        boolean[] cast = {false};
        s.seat1Script = r -> {
            int pick = -1;
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
                    for (int i = 0; i < r.getCandidatesCount() && !cast[0] && main; i++) {
                        if (r.getCandidates(i).hasCastSpell()) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                }
                case DECISION_TYPE_TARGET -> {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasTarget() && r.getCandidates(i).getTarget().hasPlayerSeat()
                                && r.getCandidates(i).getTarget().getPlayerSeat() == 0) {
                            pick = i;
                        }
                    }
                }
                default -> { } // the trigger order (and the rest) is Forge AI's: an intended delegation
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(2);
        assertTrue(cast[0], "seat 1 did not cast Lightning Bolt");
        long asked = s.events.stream().filter(e -> e.hasTriggerOrder() && e.getTriggerOrder().getSeat() == 1).count();
        assertEquals(1, asked, "seat 1's TRIGGER_ORDER events: " + asked);
        clean(r);
    }

    /**
     * 2026-12-03 (forge-ai-weakness finding): a shock land's "pay 2 life or it enters tapped" was paid by the adapter with
     * no decision, so a seat paid its last life. It is now CHOOSE_OPTION "payUnlessCost" naming the life, answered here
     * by the shadow's Forge AI (TapAi: pays at 20 life to cast the Cutter this turn, not at 3), and the shadow matches every decision.
     */
    @Test
    void aShockLandsLifeIsADecision() throws Exception {
        for (int life : new int[] {20, 3}) {
            Scenario s = new Scenario("shock-life-" + life, 5, 0);
            s.seat(0).deck("Mountain", 20).deck("Steam Vents", 20).deck("Cori-Steel Cutter", 20)
                .library("Cori-Steel Cutter", "Cori-Steel Cutter", "Cori-Steel Cutter") // no other land to play
                .hand("Steam Vents", "Cori-Steel Cutter") // the land untapped casts the Cutter this turn
                .battlefield("Mountain");
            s.seat(0).life = life;
            s.seat(1).deck("Mountain", 60).library("Mountain", "Mountain", "Mountain").hand("Mountain");
            ShadowGame.Result r = s.play(1);
            List<magicdosa.protocol.v1.DecisionRequest> asked = s.requests.stream()
                .filter(q -> q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION)
                .filter(q -> q.getContext().getUnlessCostCount() > 0).toList();
            assertEquals(1, asked.size(), s.name + ": unless-cost requests " + asked);
            magicdosa.protocol.v1.DecisionRequest q = asked.get(0);
            assertEquals("pay_life", q.getContext().getUnlessCost(0).getKind(), s.name);
            assertEquals(2, q.getContext().getUnlessCost(0).getAmount(), s.name);
            assertEquals(2, q.getCandidatesCount(), s.name);
            assertTrue(q.getContext().hasAbility(), s.name + ": the request names the shock land's ability");
            assertTrue(Scenario.keys().unmapped().stream().noneMatch(u -> u.contains("Steam Vents")),
                s.name + ": unmapped " + Scenario.keys().unmapped());
            int chosen = s.responses.stream().filter(a -> a.getDecisionId() == q.getDecisionId())
                .findFirst().orElseThrow().getChosen(0);
            assertEquals(life == 20 ? 1 : 0, q.getCandidates(chosen).getOption().getIndex(),
                s.name + ": Forge AI pays 2 life at 20, not at 3");
            clean(r);
        }
    }

    /**
     * gen0 acceptance c4 (2026-12-03): a replicate copy's new targets, chosen by an agent seat (the decision layer asks
     * chooseNewTargetsFor while stacking the copy), are replayed from the record. The replayed seat stacked copies with
     * Forge AI's own retargeting, which never reads the record, so the shadow's copy targeted another trigger (real
     * 622, shadow 623) and every later decision of the turn differed. Seat 1 counters one of seat 0's three triggers
     * (two prowess, Dragon's Rage Channeler's surveil, from a noncreature spell seat 0's Forge AI casts) with Consign to Memory, replicate once, and gives the copy each
     * other trigger in turn.
     */
    @Test
    void aReplicateCopysNewTargetIsReplayed() throws Exception {
        for (int v = 0; v < 5; v++) {
            Scenario s = new Scenario("replicate-retarget-" + v, 5, 0);
            s.seat(0).deck("Mountain", 30).deck("Cori-Steel Cutter", 16).deck("Monastery Swiftspear", 10)
                .deck("Dragon's Rage Channeler", 4)
                .library("Mountain", "Mountain", "Mountain", "Mountain")
                .hand("Cori-Steel Cutter") // a noncreature spell Forge AI casts in its main phase
                .battlefield("Monastery Swiftspear", "Monastery Swiftspear", "Dragon's Rage Channeler", "Mountain", "Mountain");
            s.seat(1).deck("Island", 50).deck("Consign to Memory", 10)
                .library("Island", "Island", "Island", "Island")
                .hand("Consign to Memory")
                .battlefield("Island", "Island", "Island", "Island");
            int variant = v;
            boolean[] cast = {false};
            int replicate = v < 3 ? 1 : 2; // 12-03 audit A: two identical copies, each given its own trigger
            int[] copies = {0};
            long[] retargeted = {0};
            s.seat1Script = r -> {
                int pick = -1;
                List<Long> triggers = r.getObservation().getStackList().stream()
                    .filter(g -> g.getKind() == magicdosa.protocol.v1.StackItemKind.STACK_ITEM_KIND_TRIGGERED && g.getControllerSeat() == 0)
                    .map(magicdosa.protocol.v1.StackItem::getId).toList();
                switch (r.getType()) {
                    case DECISION_TYPE_PRIORITY -> {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0 && !cast[0] && triggers.size() == 3; i++) {
                            if (r.getCandidates(i).hasCastSpell()) {
                                pick = i;
                                cast[0] = true;
                            }
                        }
                    }
                    case DECISION_TYPE_CHOOSE_OPTION -> {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            if (r.getContext().getEnginePrompt().contains("Replicate") && r.getCandidates(i).getOption().getX() == replicate) {
                                pick = i;
                            }
                        }
                    }
                    case DECISION_TYPE_TARGET -> {
                        // the spell: seat 0's first trigger; its copy: another one, a different one per variant
                        List<Long> others = triggers.stream().filter(t -> !r.getContext().getNewTargets()
                            || r.getContext().getTargetsList().stream().noneMatch(o -> o.getEntityId() == t)).toList();
                        long want = r.getContext().getNewTargets() ? others.get((variant + copies[0]) % others.size()) : triggers.get(0);
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            if (r.getCandidates(i).getTarget().getEntityId() == want) {
                                pick = i;
                            }
                        }
                        if (r.getContext().getNewTargets()) {
                            retargeted[0] = want;
                            copies[0]++;
                        }
                    }
                    default -> { }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            ShadowGame.Result r = s.play(1);
            assertTrue(cast[0], s.name + ": seat 1 did not cast Consign to Memory");
            assertEquals(replicate, copies[0], s.name + ": copies given new targets");
            clean(r);
        }
    }

    /**
     * 12-03 audit B1/B2: an agent seat casts Wrath of the Skies (X=2, pays 2 energy). Its unless cost is
     * PayEnergy<Y>, whose Cost.toSimpleString threw (Integer.parseInt("Y")) and killed the game; after "pay", Forge's
     * payment asked confirmPayment again (an UnlessCost is never mandatory). The payment is now asked once. The other
     * seat's shadow pays it from the record without asking Forge AI's confirmPayment (12-07).
     */
    @Test
    void wrathOfTheSkiesEnergyIsAskedOnce() throws Exception {
        Scenario s = new Scenario("wrath-energy", 5, 1);
        s.seat(0).deck("Mountain", 40).deck("Monastery Swiftspear", 10).deck("Dragon's Rage Channeler", 10)
            .library("Mountain", "Mountain", "Mountain")
            .hand("Mountain")
            .battlefield("Monastery Swiftspear", "Dragon's Rage Channeler", "Mountain");
        s.seat(1).deck("Plains", 50).deck("Wrath of the Skies", 10)
            .library("Plains", "Plains", "Plains")
            .hand("Wrath of the Skies")
            .battlefield("Plains", "Plains", "Plains", "Plains");
        boolean[] cast = {false};
        List<magicdosa.protocol.v1.DecisionRequest> asked = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        s.seat1Script = r -> {
            asked.add(r);
            int pick = -1;
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    boolean main = r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1;
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0 && main && !cast[0]; i++) {
                        if (r.getCandidates(i).hasCastSpell()) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                }
                case DECISION_TYPE_CHOOSE_OPTION -> {
                    if (r.getContext().getUnlessCostCount() > 0) {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            if (r.getCandidates(i).getOption().getIndex() == 1) {
                                pick = i; // pay
                            }
                        }
                    } else {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            if (r.getCandidates(i).getOption().hasX() && r.getCandidates(i).getOption().getX() == 2) {
                                pick = i; // X = 2, then 2 energy
                            }
                        }
                    }
                }
                default -> { }
            }
            return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                .setDecisionId(r.getDecisionId()).addChosen(pick).build();
        };
        ShadowGame.Result r = s.play(1);
        assertTrue(cast[0], "seat 1 did not cast Wrath of the Skies");
        List<magicdosa.protocol.v1.DecisionRequest> unless = asked.stream()
            .filter(q -> q.getContext().getUnlessCostCount() > 0).toList();
        assertEquals(1, unless.size(), "payUnlessCost requests");
        assertEquals("pay_energy", unless.get(0).getContext().getUnlessCost(0).getKind());
        assertEquals(2, unless.get(0).getContext().getUnlessCost(0).getAmount());
        assertTrue(asked.stream().noneMatch(q -> q.getContext().getEnginePrompt().toLowerCase(java.util.Locale.ROOT).contains("energy")
            && q.getContext().getUnlessCostCount() == 0 && q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
            && q.getCandidatesCount() == 2 && !q.getCandidates(0).getOption().hasX()), "asked again to spend the energy");
        long destroyed = s.events.stream().filter(e -> e.hasZoneMove() && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
            && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD && e.getZoneMove().getOwnerSeat() == 0).count();
        assertEquals(2, destroyed, "seat 0's two creatures (mana value 1) destroyed");
        // 12-07: seat 0's shadow replays the payment Forge AI declines (it pays to keep its own permanents, here none):
        // Forge asked confirmPayment for the energy, which Forge AI does not implement (it threw, one shadow error)
        assertEquals(0, s.stats.shadowErrors, "shadow errors");
        clean(r);
    }

    /**
     * G5 (error-sweep-1205, efyawgmoth-0-g2 D39 and efyawgmoth-2-g1 D27): the other seat's Endurance puts seat 0's
     * graveyard on the bottom of its library in a random order. The real moves name each new ID's card; the shadow's own
     * random order gave the IDs to other cards of the group, all shown and so locked, and the identities stayed swapped
     * (L2 oracle_id at the next decision, recovery 1 and 2 did not hold). The shown library cards now trade identities
     * among themselves.
     */
    @Test
    void randomOrderToLibraryBottomKeepsShownIdentities() throws Exception {
        int moved = 0;
        int swaps = 0;
        for (String name : new String[] {"endurance-a", "endurance-b", "endurance-c", "endurance-d"}) {
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 20).deck("Lava Dart", 4).deck("Cori-Steel Cutter", 4).deck("Bloodstained Mire", 4)
                .deck("Arid Mesa", 4).deck("Lightning Bolt", 4).deck("Mishra's Bauble", 4)
                .library("Mountain", "Mountain", "Mountain", "Mountain").hand("Mountain")
                .graveyard("Lava Dart", "Bloodstained Mire", "Arid Mesa", "Lightning Bolt", "Cori-Steel Cutter", "Mishra's Bauble")
                .battlefield("Mountain");
            s.seat(1).deck("Forest", 30).deck("Endurance", 4)
                .library("Forest", "Forest", "Forest", "Forest").hand("Endurance")
                .battlefield("Forest", "Forest", "Forest");
            s.script = r -> {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && r.getCandidates(i).hasPass()) {
                        return magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                            .setDecisionId(r.getDecisionId()).addChosen(i).build();
                    }
                }
                return null;
            };
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasCastSpell()) {
                            pick = i;
                            cast[0] = true;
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
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], s.name + ": seat 1 did not cast Endurance");
            long n = s.events.stream().filter(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 0
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY).count();
            assertEquals(6, n, s.name + ": seat 0's graveyard did not go to its library");
            moved += n;
            swaps += r.identitySwaps;
            clean(r);
        }
        assertTrue(moved > 0);
        assertTrue(swaps > 0, "the shadow's random order always matched: the scenario did not test the class");
    }

    /**
     * Section 8 of shadow-recovery-1208 (Yawgmoth mirror m4-g1 turn 17, 2026-12-09): the Endurance group's trades took
     * their partner from the top of the library down among every shown library card, so a card shown earlier and right
     * (Birthing Ritual's looked-at cards, put on the bottom before Endurance's) gave its identity to an Endurance card
     * and could not get it back (identity swap failed, L2 oracle_id, search skipped). Here seat 0's Birthing Ritual
     * looks at a Lava Dart and a Lightning Bolt, then the other seat's Endurance puts seat 0's graveyard, a Lava Dart and
     * a Lightning Bolt in it, under them: the looked-at cards keep their identities, Endurance's trade among themselves.
     */
    @Test
    void endurancesCardsDoNotTakeALookedAtLibraryCardsIdentity() throws Exception {
        int looked = 0;
        int swaps = 0;
        String ritual = Scenario.keys().oracleIdByName("Birthing Ritual");
        for (String name : new String[] {"endurance-ritual-a", "endurance-ritual-b", "endurance-ritual-c", "endurance-ritual-d",
                "endurance-ritual-e", "endurance-ritual-f"}) {
            Scenario s = new Scenario(name, 5, 0);
            s.realSeedSalt = 1; // the shadow's random orders are its own, as in a real game
            s.seat(0).deck("Mountain", 20).deck("Lava Dart", 4).deck("Cori-Steel Cutter", 4).deck("Bloodstained Mire", 4)
                .deck("Arid Mesa", 4).deck("Lightning Bolt", 4).deck("Birthing Ritual", 4).deck("Monastery Swiftspear", 4)
                // the turn's draw takes the first; Birthing Ritual looks at the next seven
                .library("Mountain", "Lava Dart", "Mountain", "Mountain", "Lightning Bolt", "Mountain", "Mountain", "Mountain")
                .hand("Mountain")
                .graveyard("Lava Dart", "Bloodstained Mire", "Arid Mesa", "Lightning Bolt", "Cori-Steel Cutter")
                .battlefield("Mountain", "Birthing Ritual", "Monastery Swiftspear");
            s.seat(1).deck("Forest", 30).deck("Endurance", 4)
                .library("Forest", "Forest", "Forest", "Forest").hand("Endurance")
                .battlefield("Forest", "Forest", "Forest");
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                var o = r.getObservation();
                // in seat 1's own turn, after Birthing Ritual's look at seat 0's end step
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && o.getGame().getTurn() == 6 && o.getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasCastSpell()) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                    // pass (Forge AI would cast Endurance before Birthing Ritual has looked)
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasPass()) {
                            pick = i;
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
            ShadowGame.Result r = s.play(3); // seat 0 decides again after Endurance (seat 1's turn 6)
            assertTrue(cast[0], s.name + ": seat 1 did not cast Endurance");
            assertTrue(s.events.stream().anyMatch(e -> e.hasAbilityTriggered() && e.getAbilityTriggered().getAbility().hasPrinted()
                && e.getAbilityTriggered().getAbility().getPrinted().getOracleId().equals(ritual)), s.name + ": Birthing Ritual did not trigger");
            String dart = Scenario.keys().oracleIdByName("Lava Dart");
            String bolt = Scenario.keys().oracleIdByName("Lightning Bolt");
            looked += (int) s.events.stream().filter(e -> e.hasCardRevealed()
                && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                && (e.getCardRevealed().getOracleId().equals(dart) || e.getCardRevealed().getOracleId().equals(bolt))).count();
            assertTrue(s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 0
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY
                && e.getZoneMove().getOracleId().equals(dart)), s.name + ": the graveyard's Lava Dart did not go to the library");
            swaps += r.identitySwaps;
            clean(r);
        }
        assertTrue(looked > 0, "Birthing Ritual showed seat 0 none of the cards Endurance brings");
        assertTrue(swaps > 0, "the shadow's random order always matched: the scenario did not test the class");
    }

    /**
     * 2026-12-08 gen1 re-judge (Azorius, 1,428 decisions without search): Narset's -2 looks at the top four and may take a
     * noncreature, nonland card. The seat saw all four, but only the takeable ones were told; the shadow filled the
     * other places from its belief sample, and a sampled card it could take was a candidate the real request did not
     * have (the recovery failed and the turn went on without search). Every looked-at card is now told (protocol 45),
     * so the shadow takes their identities and offers what the real game offered.
     */
    @Test
    void aDigTellsEveryLookedAtCard() throws Exception {
        String narset = Scenario.keys().oracleIdByName("Narset, Parter of Veils");
        for (String name : new String[] {"dig-0", "dig-1", "dig-2"}) { // names seed the games and the belief sample
            Scenario s = new Scenario(name, 5, 0);
            // most of the deck is takeable: a sampled stranger in the top four is likely a candidate
            s.seat(0).deck("Island", 16).deck("Plains", 4).deck("Silence", 18).deck("Orim's Chant", 18).deck("Narset, Parter of Veils", 4)
                .library("Island", "Plains", "Silence", "Island", "Island", "Plains")
                .hand("Narset, Parter of Veils")
                .battlefield("Island", "Island", "Island", "Plains");
            s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
            ShadowGame.Result r = s.play(2);
            clean(r);
            assertTrue(s.events.stream().anyMatch(e -> e.hasActivateAbility()
                    && e.getActivateAbility().getAbility().getPrinted().getOracleId().equals(narset)),
                name + ": Narset's -2 was not activated");
            long looked = s.events.stream().filter(e -> e.hasCardRevealed()
                && e.getCardRevealed().getReason() == magicdosa.protocol.v1.RevealReason.REVEAL_REASON_LOOKED_AT
                && e.getCardRevealed().getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY).count();
            assertTrue(looked >= 4, name + ": " + looked + " looked-at library cards told, 4 expected");
        }
    }

    /**
     * 2026-12-08 gen1 re-judge (Yawgmoth, 237 decisions without search): the other seat's Forge AI casts a spell paid
     * with City of Brass. Forge AI moves the spell to the stack before it pays, so the spell takes its ID before the
     * land's damage trigger. The shadow made the recorded mana before the cast, so the trigger took the first ID and
     * the stack's IDs were swapped at the next priority (the recovery failed). The recorded mana is now made when Forge
     * AI pays.
     */
    @Test
    void cityOfBrassTriggersAfterTheSpellIsOnTheStack() throws Exception {
        for (String name : new String[] {"brass-0", "brass-1", "brass-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            // seat 0 holds an instant: it is asked with the spell and the trigger on the stack
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt")
                .battlefield("Mountain");
            s.seat(1).deck("Forest", 20).deck("City of Brass", 4).deck("Samwise Gamgee", 36)
                .library("Samwise Gamgee", "Forest", "Samwise Gamgee")
                .hand("Samwise Gamgee")
                .battlefield("City of Brass", "City of Brass");
            ShadowGame.Result r = s.play(2);
            assertTrue(casts(s, 1, "Samwise Gamgee"), name + ": Samwise Gamgee not cast");
            clean(r);
        }
    }

    /**
     * 2026-12-08 Yawgmoth mirror (m0-g2 turn 10, m1-g3 turn 14): the other seat casts Chord of Calling, which the shadow's
     * Forge AI also chooses and prepares its own way; it sized X itself while weighing the cast, and the real game's X
     * could differ (real X=4 paid with a Gilded Goose's Food mana, the shadow's X=3 with that mana left floating). The
     * recorded X is now the X of the prepared cast. Here the other seat is an agent that announces X=1, where Forge AI
     * would fetch the Endurance (X=3).
     */
    @Test
    void theOtherSeatsChordOfCallingHasTheRecordedX() throws Exception {
        String chord = Scenario.keys().oracleIdByName("Chord of Calling");
        for (String name : new String[] {"chord-0", "chord-1", "chord-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt")
                .battlefield("Mountain");
            s.seat(1).deck("Forest", 20).deck("Chord of Calling", 4).deck("Young Wolf", 16).deck("Endurance", 16).deck("Delighted Halfling", 4)
                .library("Forest", "Endurance", "Young Wolf", "Endurance")
                .hand("Chord of Calling")
                .battlefield("Forest", "Forest", "Forest", "Forest", "Delighted Halfling", "Delighted Halfling");
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasCastSpell()
                                && r.getCandidates(i).getCastSpell().getSpell().getCard().getOracleId().equals(chord)) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
                        && r.getContext().getEnginePrompt().equals("X")) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).getOption().getX() == 1) {
                            pick = i;
                        }
                    }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], name + ": seat 1 did not cast Chord of Calling");
            assertTrue(s.events.stream().anyMatch(e -> e.hasCastSpell() && e.getCastSpell().getSeat() == 1
                && e.getCastSpell().getX() == 1), name + ": Chord of Calling not cast with X=1");
            clean(r);
        }
    }

    /**
     * 2026-12-08 (found building the scenario below): the other seat is an agent and its Endurance's "up to one target
     * player" targets seat 0. The shadow's Forge AI chose no target there (seat 0's graveyard holds only basic lands), and
     * the recorded targets replaced only as many targets as Forge AI had chosen: the trigger stayed without one and moved
     * no graveyard. A trigger with one targeting part now takes as many recorded targets as it allows.
     */
    @Test
    void theOtherSeatsUpToOneTriggerTakesItsRecordedTarget() throws Exception {
        String endurance = Scenario.keys().oracleIdByName("Endurance");
        for (String name : new String[] {"upto-0", "upto-1", "upto-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 30).deck("Plains", 30)
                .library("Island", "Plains", "Island", "Plains").hand("Island")
                .battlefield("Island", "Plains")
                .graveyard("Island", "Plains", "Island");
            s.seat(1).deck("Forest", 30).deck("Endurance", 4)
                .library("Forest", "Forest", "Forest", "Forest").hand("Endurance")
                .battlefield("Forest", "Forest", "Forest");
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasCastSpell()
                                && r.getCandidates(i).getCastSpell().getSpell().getCard().getOracleId().equals(endurance)) {
                            pick = i;
                            cast[0] = true;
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
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], name + ": seat 1 did not cast Endurance");
            assertEquals(3, s.events.stream().filter(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 0
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY).count(), name + ": seat 0's graveyard did not go to its library");
            clean(r);
        }
    }

    /**
     * cover2 ShadowCheck 12-14 (Yawgmoth, three streams): the other seat is an agent and sacrifices Carrion Feeder to its
     * own "Sacrifice a creature". The replay took a cost card that is the action's own source for a cost of the source
     * itself (a fetch land) and let Forge AI pay it: the shadow's Forge AI sacrificed Cauldron Familiar, and the seat's
     * later Familiar activation was not found. The recorded card is now the cost whenever the cost chooses among cards.
     */
    @Test
    void theOtherSeatsCarrionFeederSacrificesItselfAsRecorded() throws Exception {
        String feeder = Scenario.keys().oracleIdByName("Carrion Feeder");
        for (String name : new String[] {"feeder-0", "feeder-1", "feeder-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 30).deck("Plains", 30)
                .library("Island", "Plains", "Island", "Plains").hand("Island")
                .battlefield("Island", "Plains");
            s.seat(1).deck("Swamp", 30).deck("Carrion Feeder", 4).deck("Cauldron Familiar", 4)
                .library("Swamp", "Swamp", "Swamp", "Swamp", "Swamp", "Swamp").hand("Swamp")
                .battlefield("Swamp", "Swamp", "Carrion Feeder", "Cauldron Familiar");
            boolean[] activated = {false};
            s.seat1Script = r -> {
                int pick = -1;
                switch (r.getType()) {
                    case DECISION_TYPE_PRIORITY -> {
                        for (int i = 0; i < r.getCandidatesCount() && !activated[0]; i++) {
                            long source = r.getCandidates(i).hasActivateAbility() ? r.getCandidates(i).getActivateAbility().getSourceId() : -1;
                            if (r.getObservation().getObjectsList().stream()
                                    .anyMatch(o -> o.getId() == source && o.getOracleId().equals(feeder))) {
                                pick = i;
                                activated[0] = true;
                            }
                        }
                    }
                    case DECISION_TYPE_CHOOSE_CARDS -> {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            long id = r.getCandidates(i).getCardId();
                            if (r.getObservation().getObjectsList().stream()
                                    .anyMatch(o -> o.getId() == id && o.getOracleId().equals(feeder))) {
                                pick = i;
                            }
                        }
                    }
                    default -> { }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(activated[0], name + ": seat 1 did not activate Carrion Feeder");
            assertTrue(s.events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getOwnerSeat() == 1
                && e.getZoneMove().getFrom() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD
                && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_GRAVEYARD
                && e.getZoneMove().getOracleId().equals(feeder)), name + ": seat 1 did not sacrifice Carrion Feeder");
            clean(r);
        }
    }

    /**
     * cover2 ShadowCheck 12-14 (cov7-3-g2 turn 12): the other seat's Yawgmoth, Thran Physician targets the creature it then
     * sacrifices. The record names the target by the ID the sacrifice gave it (targets are chosen before costs are paid,
     * reported after), which the shadow had not issued yet: its ability went on without a target and drew a card, where
     * the real one, its only target gone, did nothing. The target is now the cost card the record moved to that ID.
     */
    @Test
    void theOtherSeatsYawgmothTargetsTheCreatureItSacrifices() throws Exception {
        String yawgmoth = Scenario.keys().oracleIdByName("Yawgmoth, Thran Physician");
        String familiar = Scenario.keys().oracleIdByName("Cauldron Familiar");
        for (String name : new String[] {"yawg-self-0", "yawg-self-1", "yawg-self-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Island", 30).deck("Plains", 30)
                .library("Island", "Plains", "Island", "Plains").hand("Island")
                .battlefield("Island", "Plains");
            s.seat(1).deck("Swamp", 30).deck("Yawgmoth, Thran Physician", 4).deck("Cauldron Familiar", 4)
                .library("Swamp", "Swamp", "Swamp", "Swamp", "Swamp", "Swamp").hand("Swamp")
                .battlefield("Swamp", "Swamp", "Yawgmoth, Thran Physician", "Cauldron Familiar");
            boolean[] activated = {false};
            java.util.function.BiPredicate<magicdosa.protocol.v1.DecisionRequest, Long> isFamiliar = (q, id) ->
                q.getObservation().getObjectsList().stream().anyMatch(o -> o.getId() == id && o.getOracleId().equals(familiar));
            s.seat1Script = r -> {
                int pick = -1;
                switch (r.getType()) {
                    case DECISION_TYPE_PRIORITY -> {
                        for (int i = 0; i < r.getCandidatesCount() && !activated[0]; i++) {
                            long source = r.getCandidates(i).hasActivateAbility() ? r.getCandidates(i).getActivateAbility().getSourceId() : -1;
                            if (r.getObservation().getObjectsList().stream()
                                    .anyMatch(o -> o.getId() == source && o.getOracleId().equals(yawgmoth))) {
                                pick = i;
                                activated[0] = true;
                            }
                        }
                    }
                    case DECISION_TYPE_TARGET -> {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            if (r.getCandidates(i).hasTarget() && isFamiliar.test(r, r.getCandidates(i).getTarget().getEntityId())) {
                                pick = i;
                            }
                        }
                    }
                    case DECISION_TYPE_CHOOSE_CARDS -> {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            if (isFamiliar.test(r, r.getCandidates(i).getCardId())) {
                                pick = i;
                            }
                        }
                    }
                    default -> { }
                }
                return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
                    .setDecisionId(r.getDecisionId()).addChosen(pick).build();
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(activated[0], name + ": seat 1 did not activate Yawgmoth");
            assertTrue(s.events.stream().anyMatch(e -> e.hasActivateAbility() && e.getActivateAbility().getSeat() == 1
                && e.getActivateAbility().getTargetsCount() == 1 && e.getActivateAbility().getCostIdsCount() == 1),
                name + ": no activation of seat 1 targeting what it sacrificed");
            clean(r);
        }
    }

    /**
     * 2026-12-08 Yawgmoth mirror (m0-g2 turn 14, m1-g3 turns 12-15, a whole turn without search): Endurance put the
     * seat's graveyard on the bottom of its library, under a dig's bottom group holding a card of the same name. The
     * shadow's identity swap traded the two cards' IDs and places but left what the seat knew of each place (exact from
     * the bottom, or one of a group) on the objects, so each showed the other's; no rebuild held. The knowledge now goes
     * with the swap.
     */
    @Test
    void anIdentitySwapCarriesWhatTheSeatKnowsOfEachPlace() throws Exception {
        String consult = Scenario.keys().oracleIdByName("Consult the Star Charts");
        String endurance = Scenario.keys().oracleIdByName("Endurance");
        int swaps = 0;
        for (String name : new String[] {"endurance-0", "endurance-1", "endurance-2"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            // seat 0 answers seat 1's Endurance with Consult the Star Charts: it takes one card and puts the rest on the
            // bottom in a random order (a group) before Endurance resolves; its graveyard holds cards of the same names
            s.seat(0).deck("Island", 24).deck("Plains", 24).deck("Consult the Star Charts", 4).deck("Silence", 8)
                .library("Island", "Plains", "Island", "Plains", "Island", "Plains")
                .hand("Consult the Star Charts")
                .battlefield("Island", "Island", "Island", "Plains")
                .graveyard("Island", "Plains", "Island", "Plains");
            s.seat(1).deck("Forest", 30).deck("Endurance", 4)
                .library("Forest", "Forest", "Forest", "Forest").hand("Endurance")
                .battlefield("Forest", "Forest", "Forest");
            boolean[] consulted = {false};
            s.script = r -> {
                if (r.getType() != magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY) {
                    return null;
                }
                int pick = -1;
                for (int i = 0; i < r.getCandidatesCount() && pick < 0 && !consulted[0] && r.getObservation().getStackCount() > 0; i++) {
                    if (r.getCandidates(i).hasCastSpell()
                            && r.getCandidates(i).getCastSpell().getSpell().getCard().getOracleId().equals(consult)) {
                        pick = i;
                        consulted[0] = true;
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
            boolean[] cast = {false};
            s.seat1Script = r -> { // seat 1 casts Endurance at its first priority, and targets seat 0
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).hasCastSpell()
                                && r.getCandidates(i).getCastSpell().getSpell().getCard().getOracleId().equals(endurance)) {
                            pick = i;
                            cast[0] = true;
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
            ShadowGame.Result r = s.play(2);
            assertTrue(consulted[0], name + ": seat 0 did not cast Consult the Star Charts");
            assertTrue(cast[0], name + ": seat 1 did not cast Endurance");
            swaps += r.identitySwaps;
            clean(r);
        }
        assertTrue(swaps > 0, "no identity swap: the scenario did not test the class");
    }

    /** A seat 1 response choosing candidate {@code pick}, or null (Forge AI decides: an intended delegation). */
    private static magicdosa.protocol.v1.DecisionResponse pick(magicdosa.protocol.v1.DecisionRequest r, int pick) {
        return pick < 0 ? null : magicdosa.protocol.v1.DecisionResponse.newBuilder().setGameId(r.getGameId())
            .setDecisionId(r.getDecisionId()).addChosen(pick).build();
    }

    /**
     * Random-sideboard coverage 12-14 (Rakdos, 29 decisions without search): Nihil Spellbomb's "you may pay {B}. If you
     * do, draw a card" is the trigger's own cost, asked "payOrNot" while it resolves. The other seat declined; nothing in
     * the record said so, and the shadow's Forge AI paid and drew (hand and library one card off, a land tapped). The
     * answer is now a public choice (protocol 50) the replay follows. Seat 1 exiles seat 0's graveyard with the
     * Spellbomb and declines, then pays, the {B}.
     */
    @Test
    void theOtherSeatsDeclinedSpellbombDrawIsNotDrawn() throws Exception {
        String spellbomb = Scenario.keys().oracleIdByName("Nihil Spellbomb");
        for (boolean pays : new boolean[] {false, true}) {
            Scenario s = new Scenario("spellbomb-" + pays, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Mountain")
                .battlefield("Mountain", "Mountain")
                .graveyard("Lightning Bolt", "Mountain");
            s.seat(1).deck("Swamp", 56).deck("Nihil Spellbomb", 4)
                .library("Swamp", "Swamp", "Swamp", "Swamp").hand("Swamp")
                .battlefield("Swamp", "Swamp", "Nihil Spellbomb");
            boolean[] activated = {false};
            int[] asked = {0};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !activated[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        var c = r.getCandidates(i);
                        if (c.hasActivateAbility() && c.getActivateAbility().getAbility().getPrinted().getOracleId().equals(spellbomb)
                                && c.getActivateAbility().getAbility().getPrinted().getIndex() == 1) {
                            pick = i;
                            activated[0] = true;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).getTarget().hasPlayerSeat() && r.getCandidates(i).getTarget().getPlayerSeat() == 0) {
                            pick = i;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION
                        && !r.getContext().getManaCost().isEmpty()) {
                    asked[0]++;
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).getOption().getIndex() == (pays ? 1 : 0)) {
                            pick = i;
                        }
                    }
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(activated[0], s.name + ": seat 1 did not activate Nihil Spellbomb");
            assertEquals(1, asked[0], s.name + ": pay {B} asked");
            assertTrue(s.events.stream().anyMatch(e -> e.hasResolutionChoice() && e.getResolutionChoice().getSeat() == 1
                && e.getResolutionChoice().getEnginePrompt().equals("payOrNot")
                && e.getResolutionChoice().getValues(0).getFlag() == pays), s.name + ": the answer is not public");
            clean(r);
        }
    }

    /**
     * Random-sideboard coverage 12-14 (Azorius against Rakdos, 17 decisions without search and the other seat's land
     * play not found): an evoked Solitude with no creature in play. Its "exile up to one other target creature" was
     * stacked by the agent seat with no target; the shadow's Forge AI dropped it (it finds no target it wants), the
     * record's passes for it went to later priorities, and the next land play fell into combat. The replay now stacks
     * such a trigger with no target when the record shows it stacked.
     */
    @Test
    void theOtherSeatsSolitudeTriggerWithNoTargetIsStacked() throws Exception {
        String solitude = Scenario.keys().oracleIdByName("Solitude");
        for (String name : new String[] {"solitude-0", "solitude-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt")
                .battlefield("Mountain", "Mountain");
            s.seat(1).deck("Plains", 48).deck("Solitude", 4).deck("Prismatic Ending", 8)
                .library("Plains", "Plains", "Plains", "Plains").hand("Solitude", "Prismatic Ending", "Plains")
                .battlefield("Plains");
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        var c = r.getCandidates(i);
                        if (c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(solitude)
                                && c.getCastSpell().getSpell().getCastMethod().getKeyword().getName().equals("evoke")) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], name + ": seat 1 did not evoke Solitude");
            assertTrue(s.events.stream().anyMatch(e -> e.hasTriggerStacked() && e.getTriggerStacked().getSeat() == 1
                && e.getTriggerStacked().getTargetsCount() == 0), name + ": no trigger stacked without a target");
            clean(r);
        }
    }

    /**
     * Random-sideboard coverage 12-14 (Rakdos, 13 decisions without search): Nethergoyf's escape exiles "other cards
     * from your graveyard with four or more card types among them" (Card.Other+withTypesGE4). The replay took the
     * recorded cost cards only where each card itself matched that type, which none did, and Forge AI found none
     * either: the recorded escape was not played, its mana stayed floating. The condition on the whole set is no longer
     * read per card.
     */
    @Test
    void theOtherSeatsNethergoyfEscapesWithTheRecordedCards() throws Exception {
        String goyf = Scenario.keys().oracleIdByName("Nethergoyf");
        for (String name : new String[] {"goyf-0", "goyf-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Mountain")
                .battlefield("Mountain", "Mountain");
            s.seat(1).deck("Swamp", 40).deck("Nethergoyf", 4).deck("Thoughtseize", 4).deck("Mishra's Bauble", 4)
                .deck("Bloodstained Mire", 4).deck("Street Wraith", 4)
                .library("Swamp", "Swamp", "Swamp", "Swamp").hand("Swamp")
                .battlefield("Swamp", "Swamp", "Swamp")
                .graveyard("Nethergoyf", "Thoughtseize", "Mishra's Bauble", "Bloodstained Mire", "Street Wraith");
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        var c = r.getCandidates(i);
                        if (c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(goyf)
                                && c.getCastSpell().getSpell().getCastMethod().getKeyword().getName().equalsIgnoreCase("escape")) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], name + ": seat 1 did not cast Nethergoyf by escape");
            assertTrue(s.events.stream().anyMatch(e -> e.hasCastSpell() && e.getCastSpell().getSeat() == 1
                && e.getCastSpell().getSpell().getCard().getOracleId().equals(goyf) && e.getCastSpell().getCostIdsCount() >= 4),
                name + ": Nethergoyf not escaped with four cards");
            clean(r);
        }
    }

    /**
     * Random-sideboard coverage 12-14 (Azorius, 10 decisions without search): Orim's Chant cast kicked on the other
     * seat's draw step in response to its own Silence, on itself, paid with Mystic Gate's {W}{W}. The shadow cast it
     * without its kicker, one {W} stayed floating.
     */
    @Test
    void theOtherSeatsKickedOrimsChantIsKicked() throws Exception {
        String chant = Scenario.keys().oracleIdByName("Orim's Chant");
        for (String name : new String[] {"chant-0", "chant-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt") // seat 0 is asked, its request shows the stack
                .battlefield("Mountain", "Mountain");
            s.seat(1).deck("Plains", 44).deck("Island", 4).deck("Orim's Chant", 4).deck("Mystic Gate", 4).deck("Silence", 4)
                .library("Plains", "Plains", "Plains", "Plains").hand("Orim's Chant", "Silence")
                .battlefield("Mystic Gate", "Island", "Plains");
            String silenceId = Scenario.keys().oracleIdByName("Silence");
            boolean[] silence = {false};
            boolean[] cast = {false};
            int[] kicked = {0};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_DRAW) {
                    // in a draw step, where Forge AI casts neither: both are replayed the human way
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        var c = r.getCandidates(i);
                        if (!silence[0] && c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(silenceId)) {
                            pick = i; // then Orim's Chant in response, on itself (the coverage game)
                            silence[0] = true;
                        } else if (silence[0] && c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(chant)) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_OPTION) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).getOption().getOptionalCostsList().contains("kicker")) {
                            pick = i;
                            kicked[0]++;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        if (r.getCandidates(i).getTarget().hasPlayerSeat() && r.getCandidates(i).getTarget().getPlayerSeat() == 1) {
                            pick = i;
                        }
                    }
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], name + ": seat 1 did not cast Orim's Chant");
            assertEquals(1, kicked[0], name + ": kicker chosen");
            clean(r);
        }
    }

    /**
     * Random-sideboard coverage 12-14 (Azorius, 3 decisions without search): High Noon paid with Mystic Gate's {U}{U},
     * the Gate's own {W/U} paid with an Island, then a Plains for the {W}. The record's payment names the Gate and the
     * Plains, not the Island (its mana goes to the Gate): the replay's Forge AI paid the Gate's cost with the Plains and
     * the {W} with another, leaving the Island untapped.
     */
    @Test
    void theOtherSeatsFilterCostIsPaidByTheRecordedSource() throws Exception {
        String noon = Scenario.keys().oracleIdByName("High Noon");
        for (String name : new String[] {"gate-0", "gate-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt")
                .battlefield("Mountain", "Mountain");
            s.seat(1).deck("Plains", 48).deck("Island", 4).deck("High Noon", 4).deck("Mystic Gate", 4)
                .library("Plains", "Plains", "Plains", "Plains").hand("High Noon")
                .battlefield("Mystic Gate", "Island", "Plains", "Plains");
            boolean[] cast = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !cast[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                        var c = r.getCandidates(i);
                        if (c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(noon)) {
                            pick = i;
                            cast[0] = true;
                        }
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                    // the Gate for {U}{U} first, its {W/U} with the Island, then a Plains
                    String want = r.getContext().getManaCost().contains("W/U") ? "U" : "UU";
                    for (String w : new String[] {want, "W"}) {
                        for (int i = 0; i < r.getCandidatesCount() && pick < 0; i++) {
                            var c = r.getCandidates(i);
                            if (!c.hasManaSource()) {
                                continue;
                            }
                            StringBuilder made = new StringBuilder();
                            for (var u : c.getManaSource().getProducedList()) {
                                made.append(u.getColor().repeat(Math.max(1, u.getAmount())));
                            }
                            if (made.toString().equals(w)) {
                                pick = i;
                            }
                        }
                    }
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(cast[0], name + ": seat 1 did not cast High Noon");
            assertTrue(s.events.stream().anyMatch(e -> e.hasManaAdded() && e.getManaAdded().getSeat() == 1
                && e.getManaAdded().getManaCount() == 2), name + ": Mystic Gate did not make two");
            clean(r);
        }
    }

    /** Seat 1's priority candidate activating the printed ability {@code index} of {@code oracle}, or -1. */
    private static int activation(magicdosa.protocol.v1.DecisionRequest r, String oracle, int index) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            var c = r.getCandidates(i);
            if (c.hasActivateAbility() && c.getActivateAbility().getAbility().getPrinted().getOracleId().equals(oracle)
                    && c.getActivateAbility().getAbility().getPrinted().getIndex() == index) {
                return i;
            }
        }
        return -1;
    }

    /** Seat 1's priority candidate casting {@code oracle}, or -1. */
    private static int cast(magicdosa.protocol.v1.DecisionRequest r, String oracle) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            var c = r.getCandidates(i);
            if (c.hasCastSpell() && c.getCastSpell().getSpell().getCard().getOracleId().equals(oracle)) {
                return i;
            }
        }
        return -1;
    }

    /** The candidate naming the object named {@code name} {@code nth} in ID order (a card or a target), or -1. */
    private static int object(magicdosa.protocol.v1.DecisionRequest r, String name, int nth) {
        List<long[]> found = new java.util.ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            var c = r.getCandidates(i);
            long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
            if (id != 0 && r.getObservation().getObjectsList().stream().anyMatch(g -> g.getId() == id
                    && g.getCharacteristics().getName().equals(name))) {
                found.add(new long[] {id, i});
            }
        }
        found.sort(java.util.Comparator.comparingLong(a -> a[0]));
        return found.size() > nth ? (int) found.get(nth)[1] : -1;
    }

    /**
     * Random-sideboard cover2 12-14 (Yawgmoth, 4 streams): Gilded Goose's "{T}, Sacrifice a Food: Add one mana", played
     * at priority or for a payment. The record names the ability, not the Food the seat sacrificed, and the replay's
     * Forge AI sacrificed another one. Seat 1 makes two Foods (two more Geese) and taps the first Goose for mana,
     * sacrificing the older Food, then the newer one.
     */
    @Test
    void theOtherSeatsGooseSacrificesTheRecordedFood() throws Exception {
        String goose = Scenario.keys().oracleIdByName("Gilded Goose");
        for (int which = 0; which < 2; which++) {
            final int nth = which;
            Scenario s = new Scenario("goose-food-" + which, 5, 1);
            s.seat(0).deck("Island", 56).deck("Spell Pierce", 4) // an instant that cannot kill the Goose
                .library("Island", "Island", "Island").hand("Spell Pierce")
                .battlefield("Island", "Island");
            s.seat(1).deck("Forest", 52).deck("Gilded Goose", 8)
                .library("Forest", "Forest", "Forest", "Forest").hand("Gilded Goose", "Gilded Goose")
                .battlefield("Gilded Goose", "Forest", "Forest", "Forest", "Forest");
            int[] step = {0};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1
                        && r.getObservation().getStackCount() == 0) {
                    if (step[0] < 2) {
                        pick = cast(r, goose);
                        step[0] += pick >= 0 ? 1 : 0;
                    } else if (step[0] == 2) {
                        pick = activation(r, goose, 3);
                        step[0] += pick >= 0 ? 1 : 0;
                    }
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 3) {
                    pick = object(r, "Food Token", nth);
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertEquals(3, step[0], s.name + ": seat 1 did not tap the Goose for mana");
            long sacrificed = s.events.stream().filter(e -> e.hasZoneMove() && e.getZoneMove().getTo() == magicdosa.protocol.v1.Zone.ZONE_NONE)
                .mapToLong(e -> e.getZoneMove().getPrevId()).findFirst().orElse(0);
            long[] foods = s.events.stream().filter(e -> e.hasObjectCreated()).mapToLong(e -> e.getObjectCreated().getId()).toArray();
            assertEquals(foods[nth], sacrificed, s.name + ": the chosen Food");
            assertEquals(2, s.events.stream().filter(e -> e.hasObjectCreated()).count(), s.name + ": two Foods");
            clean(r);
        }
    }

    /**
     * Random-sideboard cover2 12-14 (Yawgmoth, 2 streams): Carrion Feeder's "Sacrifice a creature" with Carrion Feeder
     * itself chosen. The replay left a cost on the action's own source to Forge AI (a fetch land's), which sacrificed
     * Cauldron Familiar instead.
     */
    @Test
    void theOtherSeatsSourceSacrificedForItsOwnCostIsTheRecordedOne() throws Exception {
        String feeder = Scenario.keys().oracleIdByName("Carrion Feeder");
        for (String name : new String[] {"feeder-0", "feeder-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt")
                .battlefield("Mountain", "Mountain");
            s.seat(1).deck("Swamp", 52).deck("Carrion Feeder", 4).deck("Cauldron Familiar", 4)
                .library("Swamp", "Swamp", "Swamp", "Swamp").hand("Swamp")
                .battlefield("Carrion Feeder", "Cauldron Familiar", "Swamp", "Swamp", "Swamp");
            boolean[] done = {false};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && !done[0]
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    for (int index = 1; index <= 3 && pick < 0; index++) {
                        int a = activation(r, feeder, index);
                        if (a >= 0 && r.getCandidates(a).getActivateAbility().getAbility().getPrinted().getIndex() > 0) {
                            pick = a;
                        }
                    }
                    done[0] = pick >= 0;
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && done[0]) {
                    pick = object(r, "Carrion Feeder", 0);
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertTrue(done[0], name + ": seat 1 did not activate Carrion Feeder");
            assertTrue(s.events.stream().anyMatch(e -> e.hasActivateAbility() && e.getActivateAbility().getSeat() == 1
                && e.getActivateAbility().getCostIdsList().contains(e.getActivateAbility().getSourceId())),
                name + ": Carrion Feeder not sacrificed for its own cost");
            clean(r);
        }
    }

    /**
     * Random-sideboard cover2 12-14 (Yawgmoth, 4 streams): Goblin Bombardment targeting the creature it sacrifices
     * (and Yawgmoth's ability the same way). The record names the target by its ID after the cost was paid, its
     * graveyard ID, unknown in the shadow before the cost: the activation was not played, or played with no target
     * (Yawgmoth's then drew a card the real game did not draw).
     */
    @Test
    void theOtherSeatsTargetSacrificedForTheCostIsTheRecordedOne() throws Exception {
        String bombardment = Scenario.keys().oracleIdByName("Goblin Bombardment");
        for (String name : new String[] {"bombard-0", "bombard-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 1);
            s.seat(0).deck("Mountain", 56).deck("Lightning Bolt", 4)
                .library("Mountain", "Mountain", "Mountain").hand("Lightning Bolt")
                .battlefield("Mountain", "Mountain");
            s.seat(1).deck("Mountain", 52).deck("Goblin Bombardment", 4).deck("Young Wolf", 4)
                .library("Mountain", "Mountain", "Mountain", "Mountain").hand("Mountain")
                .battlefield("Goblin Bombardment", "Young Wolf", "Young Wolf", "Mountain");
            int[] step = {0};
            s.seat1Script = r -> {
                int pick = -1;
                if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY && step[0] == 0
                        && r.getObservation().getGame().getStep() == magicdosa.protocol.v1.Step.STEP_MAIN1) {
                    pick = activation(r, bombardment, 1);
                    step[0] = pick >= 0 ? 1 : 0;
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET && step[0] == 1) {
                    pick = object(r, "Young Wolf", 1); // the newer Young Wolf
                    step[0] = 2;
                } else if (r.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_CHOOSE_CARDS && step[0] == 2) {
                    pick = object(r, "Young Wolf", 1); // the same one
                    step[0] = 3;
                }
                return pick(r, pick);
            };
            ShadowGame.Result r = s.play(2);
            assertEquals(3, step[0], name + ": seat 1 did not sacrifice its target");
            clean(r);
        }
    }

    /**
     * Final four-deck test 12-14, cover3 c3-6-3-g2 seat 0 (14 decisions without search in turn 9): with Murktide Regent
     * in hand, the shadow reads each priority request's candidate features (the mana left after each cast), and the
     * cost check of Murktide's delve asked the shadow's seat which graveyard cards to exile: the shadow's request was
     * that choice, not the real priority, and the turn went on without search. Offline verification does not read the
     * features (the recorded answer is followed), so only a live shadow showed it. The read answers delve without asking.
     */
    @Test
    void delveInHandIsNotAskedWhileTheFeaturesAreRead() throws Exception {
        for (String name : new String[] {"delve-0", "delve-1"}) { // names seed the games
            Scenario s = new Scenario(name, 5, 0);
            s.seat(0).deck("Island", 30).deck("Murktide Regent", 4).deck("Preordain", 26)
                .library("Island", "Preordain", "Island", "Island", "Preordain", "Island")
                .hand("Murktide Regent", "Preordain")
                .graveyard("Preordain", "Island", "Preordain", "Island", "Preordain")
                .battlefield("Island", "Island");
            s.seat(1).deck("Forest", 60).library("Forest", "Forest", "Forest").hand("Forest");
            ShadowGame.Result r = s.play(2);
            clean(r);
        }
    }
}
