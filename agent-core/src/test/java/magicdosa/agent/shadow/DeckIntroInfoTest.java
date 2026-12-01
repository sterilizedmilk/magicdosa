package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Information handling of the four-deck lineup's cards (2026-12-01 directive "덱 도입 준비", step 3): what seat 0's
 * observations know after a hand reveal (Thoughtseize), a look at a library top (Mishra's Bauble), a library search with
 * a shuffle (Chord of Calling: protocol 26 re-issues every library ID), a look at seven with the rest put on the bottom
 * (Birthing Ritual), and a land under Blood Moon. Each scenario is played by Forge with a live shadow following seat 0
 * ({@link Scenario}); the shadow must match every decision.
 */
class DeckIntroInfoTest {

    private static String oracle(String name) {
        return Scenario.keys().oracleIdByName(name);
    }

    private static DecisionResponse pick(DecisionRequest r, int i) {
        return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(i).build();
    }

    private static int find(DecisionRequest r, Predicate<Candidate> p) {
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            if (p.test(r.getCandidates(i))) {
                return i;
            }
        }
        return -1;
    }

    private static GameObject object(DecisionRequest r, long id) {
        return r.getObservation().getObjectsList().stream().filter(g -> g.getId() == id).findFirst().orElse(null);
    }

    private static boolean isCard(DecisionRequest r, long id, String name) {
        GameObject g = object(r, id);
        return g != null && g.getOracleId().equals(oracle(name));
    }

    private static int castOf(DecisionRequest r, String name) {
        return find(r, c -> c.hasCastSpell() && isCard(r, c.getCastSpell().getCardId(), name));
    }

    /** A mana ability of a permanent named {@code name}. */
    private static int manaOf(DecisionRequest r, String name) {
        return find(r, c -> c.hasActivateAbility() && c.getActivateAbility().getManaAbility()
            && isCard(r, c.getActivateAbility().getSourceId(), name));
    }

    private static int pass(DecisionRequest r) {
        return find(r, Candidate::hasPass);
    }

    private static List<GameObject> zone(DecisionRequest r, Zone z, int owner) {
        return r.getObservation().getObjectsList().stream().filter(g -> g.getZone() == z && g.getOwnerSeat() == owner).toList();
    }

    private static void clean(ShadowGame.Result r) {
        String why = "samples: " + r.samples;
        assertEquals(0, r.identitySwapFailures, why);
        assertEquals(r.decisions, r.decisionsMatched, why);
        assertEquals(r.snapshots, r.snapshotsMatched, why);
    }

    /** Seat 0's own first main phase (a scenario's first turn may pass before seat 0 is first asked). */
    private static boolean myMain1(DecisionRequest r) {
        return r.getObservation().getGame().getStep() == Step.STEP_MAIN1 && r.getObservation().getGame().getActiveSeat() == 0;
    }

    /**
     * Thoughtseize: seat 0 sees seat 1's hand and takes one card (the shadow's own choice). The other cards seen there
     * keep their identity in seat 0's later observations (their IDs do not change while they stay in the hand); a card
     * seat 1 draws afterwards is a new, hidden object beside them.
     */
    @Test
    void handCardsSeenByThoughtseizeStayKnown() throws Exception {
        Scenario s = new Scenario("intro-tseize-0", 5, 0);
        s.seat(0).deck("Swamp", 26).deck("Mountain", 26).deck("Thoughtseize", 4).deck("Lightning Bolt", 4)
            .library("Swamp", "Mountain", "Swamp", "Mountain")
            .hand("Thoughtseize", "Lightning Bolt")
            .battlefield("Swamp", "Mountain");
        // seat 1 holds three spells it cannot cast with one land, and draws an Island in its turn 6
        s.seat(1).deck("Plains", 20).deck("Island", 20).deck("Supreme Verdict", 10).deck("Teferi, Time Raveler", 5)
            .deck("Day's Undoing", 5)
            .library("Supreme Verdict", "Supreme Verdict", "Island", "Plains") // draws it and cannot cast it
            .hand("Supreme Verdict", "Teferi, Time Raveler", "Day's Undoing")
            .battlefield("Plains");
        boolean[] cast = {false};
        int[] castTurn = {0};
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    if (!cast[0] && myMain1(r)) {
                        int c = castOf(r, "Thoughtseize");
                        if (c >= 0) {
                            cast[0] = true;
                            castTurn[0] = r.getObservation().getGame().getTurn();
                            return pick(r, c);
                        }
                        int m = manaOf(r, "Swamp");
                        if (m >= 0) {
                            return pick(r, m);
                        }
                    }
                    return pick(r, pass(r)); // seat 0 keeps its Lightning Bolt: nothing else changes the hands
                }
                case DECISION_TYPE_TARGET -> {
                    int t = find(r, c -> c.hasTarget() && c.getTarget().hasPlayerSeat() && c.getTarget().getPlayerSeat() == 1);
                    return t < 0 ? null : pick(r, t);
                }
                default -> {
                    return null; // the discard: the shadow's own answer
                }
            }
        };
        ShadowGame.Result result = s.play(4); // seat 0's turn (Thoughtseize), seat 1's (it draws), seat 0's again
        assertTrue(cast[0], "Thoughtseize not cast; requests: " + prompts(s));
        List<DecisionRequest> reqs = new ArrayList<>(s.requests);
        // the first request after the discard: seat 1's hand as seat 0 saw it
        DecisionRequest after = reqs.stream().filter(q -> !zone(q, Zone.ZONE_GRAVEYARD, 1).isEmpty())
            .findFirst().orElseThrow(() -> new AssertionError("seat 1 discarded nothing; requests: " + prompts(s)));
        Map<Long, String> seen = new HashMap<>();
        for (GameObject g : zone(after, Zone.ZONE_HAND, 1)) {
            assertFalse(g.getOracleId().isEmpty(), "a card of seat 1's hand seat 0 saw has no identity: " + g.getId());
            seen.put(g.getId(), g.getOracleId());
        }
        assertEquals(2, seen.size(), "seat 1's hand after the discard");
        // a request in seat 0's next turn: the two seen cards keep their identity; the drawn card is a new hidden object
        DecisionRequest later = reqs.stream().filter(q -> q.getObservation().getGame().getTurn() == castTurn[0] + 2).findFirst()
            .orElseThrow(() -> new AssertionError("no request in turn " + (castTurn[0] + 2)));
        List<GameObject> hand = zone(later, Zone.ZONE_HAND, 1);
        int known = 0;
        int hidden = 0;
        for (GameObject g : hand) {
            if (seen.containsKey(g.getId())) {
                assertEquals(seen.get(g.getId()), g.getOracleId(), "a seen hand card lost or changed its identity");
                known++;
            } else {
                assertTrue(g.getOracleId().isEmpty(), "a card seat 0 has not seen is named: " + g.getId());
                hidden++;
            }
        }
        assertEquals(2, known, "seen cards still in seat 1's hand: " + hand);
        assertEquals(hand.size() - 2, hidden);
        assertEquals(1, hidden, "seat 1 drew one card and cast nothing");
        clean(result);
    }

    /** Mishra's Bauble aimed at seat 1's library, seat 1 holding a card it cannot cast. {@code used[0]}: activated. */
    private static Scenario bauble(String name, boolean[] used) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 52).deck("Mishra's Bauble", 4).deck("Lightning Bolt", 4)
            .library("Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Mishra's Bauble", "Mountain");
        s.seat(1).deck("Plains", 20).deck("Island", 20).deck("Supreme Verdict", 20)
            .library("Supreme Verdict", "Island", "Plains")
            .hand("Supreme Verdict")
            .battlefield("Plains");
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    if (!used[0] && myMain1(r)) {
                        int a = find(r, c -> c.hasActivateAbility() && !c.getActivateAbility().getManaAbility()
                            && isCard(r, c.getActivateAbility().getSourceId(), "Mishra's Bauble"));
                        if (a >= 0) {
                            used[0] = true;
                            return pick(r, a);
                        }
                    }
                    return pick(r, pass(r));
                }
                case DECISION_TYPE_TARGET -> {
                    int t = find(r, c -> c.hasTarget() && c.getTarget().hasPlayerSeat() && c.getTarget().getPlayerSeat() == 1);
                    return t < 0 ? null : pick(r, t);
                }
                default -> {
                    return null;
                }
            }
        };
        return s;
    }

    /**
     * Mishra's Bauble: seat 0 looks at the top card of seat 1's library (a CardRevealed LOOKED_AT names it in seat 0's
     * stream). When seat 1 draws it, its move into the hand names it in seat 0's stream and the hand object stays named
     * in seat 0's observations (seen before it went there).
     */
    @Test
    void baublesLookedAtCardStaysKnownInTheHand() throws Exception {
        boolean[] used = {false};
        Scenario s = bauble("intro-bauble-0", used);
        ShadowGame.Result result = s.play(3);
        assertTrue(used[0], "Mishra's Bauble not activated; requests: " + prompts(s));
        String top = oracle("Supreme Verdict");
        Event look = s.events.stream().filter(e -> e.hasCardRevealed() && e.getCardRevealed().getZone() == Zone.ZONE_LIBRARY
            && e.getCardRevealed().getOracleId().equals(top)).findFirst()
            .orElseThrow(() -> new AssertionError("no reveal of the top card in seat 0's stream"));
        long lookedId = look.getCardRevealed().getId();
        Event draw = s.events.stream().filter(e -> e.hasZoneMove() && e.getZoneMove().getPrevId() == lookedId).findFirst()
            .orElseThrow(() -> new AssertionError("seat 1 never drew the looked-at card"));
        assertEquals(Zone.ZONE_HAND, draw.getZoneMove().getTo());
        assertEquals(top, draw.getZoneMove().getOracleId(), "the draw does not name the card seat 0 looked at");
        long inHand = draw.getZoneMove().getId();
        List<DecisionRequest> later = s.requests.stream().filter(q -> object(q, inHand) != null).toList();
        assertFalse(later.isEmpty(), "no request while the drawn card is in seat 1's hand");
        for (DecisionRequest q : later) {
            assertEquals(top, object(q, inHand).getOracleId(), "the drawn card lost its identity");
        }
        clean(result);
    }

    /**
     * Known gap (report deck-intro-1201, step 3): between the look and the draw, seat 0's observation does not name the
     * looked-at library card. ObservationBuilder names a library card only for E3 knowledge (scry, surveil, a card put
     * back: GameFacts) or while a choice shows it; a look without a choice (Mishra's Bauble's PeekAndReveal) reaches
     * only the event stream. Enable when the adapter records such looks as library knowledge.
     */
    @org.junit.jupiter.api.Disabled("known gap: a look without a choice is not library knowledge in the observation")
    @Test
    void baublesLookNamesTheTopCardInTheLibrary() throws Exception {
        boolean[] used = {false};
        Scenario s = bauble("intro-bauble-1", used);
        ShadowGame.Result result = s.play(1);
        assertTrue(used[0], "Mishra's Bauble not activated");
        String top = oracle("Supreme Verdict");
        DecisionRequest after = s.requests.stream().filter(q -> zone(q, Zone.ZONE_LIBRARY, 1).stream()
                .anyMatch(g -> g.getOracleId().equals(top)))
            .findFirst().orElseThrow(() -> new AssertionError("seat 1's top card never named in seat 0's observation"));
        GameObject named = zone(after, Zone.ZONE_LIBRARY, 1).stream().filter(g -> g.getOracleId().equals(top)).findFirst().orElseThrow();
        assertTrue(named.hasLibraryPosition() && named.getLibraryPosition().hasFromTop()
            && named.getLibraryPosition().getFromTop() == 0, "the looked-at card's place: " + named.getLibraryPosition());
        clean(result);
    }

    /** The library IDs a LibraryShuffled event of {@code seat} gave, last one first found from the end. */
    private static List<Long> lastShuffle(List<Event> events, int seat) {
        for (int i = events.size() - 1; i >= 0; i--) {
            Event e = events.get(i);
            if (e.hasLibraryShuffled() && e.getLibraryShuffled().getSeat() == seat) {
                return e.getLibraryShuffled().getIdsList();
            }
        }
        return null;
    }

    /**
     * Chord of Calling (X = 1, convoke): seat 0 searches its library for a creature, puts it onto the battlefield and
     * shuffles. The shuffle re-issues every library ID (protocol 26): seat 0's next observation shows exactly the
     * shuffle's IDs in its library, none with a known place, and the shadow follows the search and the shuffle.
     */
    @Test
    void chordsSearchAndShuffleReissueTheLibrary() throws Exception {
        Scenario s = new Scenario("intro-chord-0", 5, 0);
        s.seat(0).deck("Forest", 40).deck("Chord of Calling", 4).deck("Young Wolf", 4).deck("Viscera Seer", 6)
            .deck("Gilded Goose", 6)
            .library("Forest", "Viscera Seer", "Forest", "Gilded Goose", "Forest")
            .hand("Chord of Calling")
            .battlefield("Forest", "Forest", "Forest", "Young Wolf", "Young Wolf");
        s.seat(1).deck("Plains", 60).library("Plains", "Plains", "Plains").hand("Plains");
        boolean[] cast = {false};
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY && myMain1(r) && !cast[0]) {
                int c = castOf(r, "Chord of Calling");
                if (c >= 0) {
                    cast[0] = true;
                    return pick(r, c);
                }
                int m = manaOf(r, "Forest");
                return m >= 0 ? pick(r, m) : pick(r, pass(r));
            }
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                return pick(r, pass(r));
            }
            if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION && r.getContext().getEnginePrompt().contains("X")) {
                // announce X = 1 where X is asked as a number option
                int one = find(r, c -> c.hasOption() && c.getOption().getLabel().equals("1"));
                return one < 0 ? null : pick(r, one);
            }
            return null;
        };
        ShadowGame.Result result = s.play(1);
        List<Event> events = new ArrayList<>(s.events);
        assertTrue(cast[0], "Chord of Calling not cast; requests: " + prompts(s));
        boolean searched = events.stream().anyMatch(e -> e.hasZoneMove() && e.getZoneMove().getFrom() == Zone.ZONE_LIBRARY
            && e.getZoneMove().getTo() == Zone.ZONE_BATTLEFIELD && e.getZoneMove().getOwnerSeat() == 0);
        List<Long> shuffled = lastShuffle(events, 0);
        assertTrue(shuffled != null, "no shuffle of seat 0's library (searched: " + searched + ")");
        DecisionRequest next = s.requests.stream().filter(q -> {
            List<GameObject> lib = zone(q, Zone.ZONE_LIBRARY, 0);
            return lib.stream().allMatch(g -> shuffled.contains(g.getId())) && !lib.isEmpty();
        }).findFirst().orElseThrow(() -> new AssertionError("no request after the shuffle"));
        List<GameObject> lib = zone(next, Zone.ZONE_LIBRARY, 0);
        assertEquals(shuffled.size(), lib.size(), "library objects after the shuffle");
        for (GameObject g : lib) {
            assertFalse(g.hasLibraryPosition(), "a place is still known after the shuffle: " + g);
        }
        clean(result);
    }

    private static String prompts(Scenario s) {
        return s.requests.stream().map(q -> q.getObservation().getGame().getTurn() + "/" + q.getObservation().getGame().getStep()
            + "/a" + q.getObservation().getGame().getActiveSeat() + " " + q.getType() + ":" + q.getContext().getEnginePrompt()
            + " " + q.getCandidatesList().stream().map(c -> c.getActionCase().name()).toList()).toList().toString();
    }

    /**
     * Birthing Ritual at seat 0's end step: look at the top seven, sacrifice a creature, put a creature card with mana
     * value up to one more onto the battlefield, the rest on the bottom in a random order (no shuffle). The shadow
     * follows the look, the sacrifice and the dig.
     */
    @Test
    void birthingRitualLooksAndPutsTheRestOnTheBottom() throws Exception {
        Scenario s = new Scenario("intro-ritual-0", 5, 0);
        s.seat(0).deck("Forest", 40).deck("Birthing Ritual", 4).deck("Young Wolf", 4).deck("Viscera Seer", 6)
            .deck("Gilded Goose", 6)
            .library("Forest", "Viscera Seer", "Forest", "Gilded Goose", "Forest", "Young Wolf", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Birthing Ritual", "Forest", "Young Wolf");
        s.seat(1).deck("Plains", 60).library("Plains", "Plains", "Plains").hand("Plains");
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                return pick(r, pass(r));
            }
            return null; // the trigger's choices: the shadow's own (random) answers
        };
        ShadowGame.Result result = s.play(1);
        List<Event> events = new ArrayList<>(s.events);
        long looked = events.stream().filter(e -> e.hasCardRevealed() && e.getCardRevealed().getZone() == Zone.ZONE_LIBRARY
            && !e.getCardRevealed().getOracleId().isEmpty()).count();
        assertTrue(looked >= 7, "Birthing Ritual's look named " + looked + " library cards; requests: " + prompts(s));
        assertTrue(lastShuffle(events, 0) == null, "Birthing Ritual does not shuffle");
        clean(result);
    }

    /**
     * Blood Moon (seat 1) makes seat 0's Steam Vents a Mountain: its observation shows the land's current types, its only
     * mana ability makes R, and a blue spell is never offered.
     */
    @Test
    void bloodMoonLandIsAMountain() throws Exception {
        Scenario s = new Scenario("intro-moon-0", 5, 0);
        // no Island to draw: Steam Vents (a Mountain now) is seat 0's only blue source
        s.seat(0).deck("Steam Vents", 52).deck("Preordain", 4).deck("Lightning Bolt", 4)
            .library("Lightning Bolt", "Lightning Bolt", "Lightning Bolt")
            .hand("Preordain", "Lightning Bolt")
            .battlefield("Steam Vents");
        s.seat(1).deck("Mountain", 56).deck("Blood Moon", 4).library("Mountain", "Mountain", "Mountain").hand("Mountain")
            .battlefield("Blood Moon", "Mountain");
        List<String> manaKeys = new ArrayList<>();
        List<String> preordain = new ArrayList<>();
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                for (Candidate c : r.getCandidatesList()) {
                    if (c.hasActivateAbility() && isCard(r, c.getActivateAbility().getSourceId(), "Steam Vents")) {
                        manaKeys.add(com.google.protobuf.TextFormat.shortDebugString(c.getActivateAbility().getAbility()));
                    }
                }
                if (castOf(r, "Preordain") >= 0) {
                    preordain.add(r.getObservation().getGame().getTurn() + " " + r.getObservation().getGame().getStep());
                }
                return pick(r, pass(r));
            }
            return null;
        };
        ShadowGame.Result result = s.play(2);
        assertEquals(List.of(), preordain, "Preordain offered with only Steam Vents under Blood Moon");
        DecisionRequest first = s.requests.stream().filter(q -> q.getType() == DecisionType.DECISION_TYPE_PRIORITY)
            .findFirst().orElseThrow();
        GameObject vents = first.getObservation().getObjectsList().stream()
            .filter(g -> g.getOracleId().equals(oracle("Steam Vents"))).findFirst().orElseThrow();
        List<String> types = vents.getCharacteristics().getTypesList();
        assertTrue(types.contains("Mountain") && !types.contains("Island"), "Steam Vents' types under Blood Moon: " + types);
        assertFalse(manaKeys.isEmpty(), "Steam Vents has no mana ability candidate");
        assertTrue(manaKeys.stream().allMatch(k -> k.contains("{R}") || k.contains("Mountain")) && manaKeys.stream()
            .noneMatch(k -> k.contains("{U}") || k.contains("Island")), "Steam Vents' mana abilities: " + manaKeys);
        clean(result);
    }

    /**
     * Ajani, Nacatl Pariah transforms by leaving and coming back (exile, then the battlefield transformed): rule 400.7
     * makes each a new object, so each move issues a new ID with prev_id, and the returned object shows face 2 (Ajani,
     * Nacatl Avenger, a planeswalker) with its current characteristics.
     */
    @Test
    void ajaniTransformsAsANewObject() throws Exception {
        Scenario s = new Scenario("intro-ajani-0", 5, 0);
        s.seat(0).deck("Mountain", 50).deck("Lightning Bolt", 4).deck("Ajani, Nacatl Pariah", 3)
            .deck("Kaheera, the Orphanguard", 3)
            .library("Mountain", "Mountain", "Mountain")
            .hand("Lightning Bolt")
            .battlefield("Ajani, Nacatl Pariah", "Kaheera, the Orphanguard", "Mountain");
        s.seat(1).deck("Plains", 60).library("Plains", "Plains", "Plains").hand("Plains");
        boolean[] cast = {false};
        s.search = magicdosa.agent.search.SearchConfig.of(2); // the scripted answers are played (Scenario.script)
        s.script = r -> {
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    if (!cast[0] && myMain1(r)) {
                        int c = castOf(r, "Lightning Bolt");
                        if (c >= 0) {
                            cast[0] = true;
                            return pick(r, c);
                        }
                        int m = manaOf(r, "Mountain");
                        if (m >= 0) {
                            return pick(r, m);
                        }
                    }
                    return pick(r, pass(r));
                }
                case DECISION_TYPE_TARGET -> {
                    int t = find(r, c -> c.hasTarget() && isCard(r, c.getTarget().getEntityId(), "Kaheera, the Orphanguard"));
                    return t < 0 ? null : pick(r, t);
                }
                case DECISION_TYPE_CHOOSE_OPTION -> {
                    // Ajani's "you may exile": take the yes
                    int yes = find(r, c -> c.hasOption() && c.getOption().getLabel().toLowerCase().matches(".*(yes|true|accept).*"));
                    return yes < 0 ? null : pick(r, yes);
                }
                default -> {
                    return null;
                }
            }
        };
        ShadowGame.Result result = s.play(2);
        assertTrue(cast[0], "Lightning Bolt not cast; requests: " + prompts(s));
        String ajani = oracle("Ajani, Nacatl Pariah");
        List<Event> moves = s.events.stream().filter(e -> e.hasZoneMove() && e.getZoneMove().getOracleId().equals(ajani)).toList();
        Event toExile = moves.stream().filter(e -> e.getZoneMove().getFrom() == Zone.ZONE_BATTLEFIELD
            && e.getZoneMove().getTo() == Zone.ZONE_EXILE).findFirst()
            .orElseThrow(() -> new AssertionError("Ajani never left the battlefield; moves: " + moves + "; requests: " + prompts(s)));
        Event back = moves.stream().filter(e -> e.getZoneMove().getFrom() == Zone.ZONE_EXILE
            && e.getZoneMove().getTo() == Zone.ZONE_BATTLEFIELD).findFirst()
            .orElseThrow(() -> new AssertionError("Ajani did not return; moves: " + moves));
        assertEquals(toExile.getZoneMove().getId(), back.getZoneMove().getPrevId(), "the return's prev_id is the exiled object");
        assertTrue(toExile.getZoneMove().getId() != toExile.getZoneMove().getPrevId()
            && back.getZoneMove().getId() != back.getZoneMove().getPrevId(), "each move issues a new ID");
        assertEquals(2, back.getZoneMove().getFace(), "the returned Ajani's face");
        long id = back.getZoneMove().getId();
        DecisionRequest after = s.requests.stream().filter(q -> object(q, id) != null).findFirst()
            .orElseThrow(() -> new AssertionError("no request with the transformed Ajani"));
        GameObject g = object(after, id);
        assertEquals(2, g.getFace());
        assertEquals(ajani, g.getOracleId(), "one oracle_id for both faces");
        assertTrue(g.getCharacteristics().getTypesList().contains("Planeswalker"), "types: " + g.getCharacteristics().getTypesList());
        assertTrue(g.getCountersList().stream().anyMatch(c -> c.getKind().equals("loyalty")), "loyalty: " + g.getCountersList());
        clean(result);
    }
}
