package magicdosa.agent.search;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CastSpellCandidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Tree reuse matches the real game's request with a search copy's: the same information set numbered by another
 * session (the real one counts IDs over the whole game, a copy's from 1 at the root) gives the same key and the same
 * candidate names; another information set does not; what only the real session knows (mulligans, known library
 * cards) is left out.
 */
class CanonicalKeyTest {

    private static GameObject card(long id, Zone zone, String oracle) {
        return GameObject.newBuilder().setId(id).setZone(zone).setOwnerSeat(0).setOracleId(oracle).setFace(1).build();
    }

    private static DecisionRequest request(int mulligans, long bolt, long spear, long mountain, GameObject... extra) {
        Observation.Builder o = Observation.newBuilder()
            .addPlayers(PlayerState.newBuilder().setLife(20).setMulligans(mulligans))
            .addPlayers(PlayerState.newBuilder().setLife(17))
            .addObjects(card(bolt, Zone.ZONE_HAND, "bolt"))
            .addObjects(card(spear, Zone.ZONE_BATTLEFIELD, "spear"))
            .addObjects(card(mountain, Zone.ZONE_BATTLEFIELD, "mountain"));
        for (GameObject g : extra) {
            o.addObjects(g);
        }
        return DecisionRequest.newBuilder().setSeat(0).setSeed(7).setDecisionId(mulligans + 40).setObservation(o)
            .addCandidates(Candidate.newBuilder().setCastSpell(CastSpellCandidate.newBuilder().setCardId(bolt)))
            .addCandidates(Candidate.newBuilder().setPass(magicdosa.protocol.v1.PassCandidate.getDefaultInstance()))
            .build();
    }

    @Test
    void anotherSessionsNumberingGivesTheSameKeyAndNames() {
        CanonicalKey.Canon real = CanonicalKey.of(request(0, 512, 90, 300));
        CanonicalKey.Canon copy = CanonicalKey.of(request(0, 3, 17, 5));
        assertEquals(real.key(), copy.key());
        assertEquals(real.candidates(), copy.candidates());
    }

    @Test
    void anotherInformationSetGivesAnotherKey() {
        DecisionRequest a = request(0, 3, 17, 5);
        DecisionRequest b = a.toBuilder().setObservation(a.getObservation().toBuilder()
            .setPlayers(1, PlayerState.newBuilder().setLife(14))).build();
        assertNotEquals(CanonicalKey.of(a).key(), CanonicalKey.of(b).key());
    }

    @Test
    void mulligansAndKnownLibraryCardsAreLeftOut() {
        CanonicalKey.Canon real = CanonicalKey.of(request(2, 512, 90, 300, card(77, Zone.ZONE_LIBRARY, "bolt")));
        CanonicalKey.Canon copy = CanonicalKey.of(request(0, 3, 17, 5));
        assertEquals(real.key(), copy.key());
        assertEquals(real.candidates(), copy.candidates());
    }

    /** A library search's request: library cards the seat sees (fetch, scry), each a CHOOSE_CARDS candidate. */
    private static DecisionRequest librarySearch(GameObject... library) {
        Observation.Builder o = Observation.newBuilder()
            .addPlayers(PlayerState.newBuilder().setLife(20)).addPlayers(PlayerState.newBuilder().setLife(17));
        DecisionRequest.Builder r = DecisionRequest.newBuilder().setSeat(0).setDecisionId(9);
        for (GameObject g : library) {
            o.addObjects(g);
            r.addCandidates(Candidate.newBuilder().setCardId(g.getId()));
        }
        return r.setObservation(o).build();
    }

    /**
     * audit-search T1 / remark b: tree reuse's key leaves the library out, so a library card a candidate names had no
     * number and every such candidate was "card_id: 0" (one action). They are named by the card's content now:
     * different cards stay apart, identical ones share a name (one choice for the seat), and a card the observation
     * does not show keeps its place among the others.
     */
    @Test
    void libraryCandidatesKeepApartUnderTheReuseKey() {
        CanonicalKey.Canon c = CanonicalKey.of(librarySearch(card(41, Zone.ZONE_LIBRARY, "mountain"),
            card(17, Zone.ZONE_LIBRARY, "steam-vents"), card(93, Zone.ZONE_LIBRARY, "mountain")));
        assertNotEquals(c.candidates().get(0), c.candidates().get(1));
        assertEquals(c.candidates().get(0), c.candidates().get(2));
        assertEquals(3, c.outsideRefs());
        // another session's numbering of the same cards: the same names
        CanonicalKey.Canon copy = CanonicalKey.of(librarySearch(card(4, Zone.ZONE_LIBRARY, "mountain"),
            card(2, Zone.ZONE_LIBRARY, "steam-vents"), card(8, Zone.ZONE_LIBRARY, "mountain")));
        assertEquals(c.candidates(), copy.candidates());
        // the node key keeps the library: the cards have numbers, nothing is outside
        CanonicalKey.Canon node = CanonicalKey.node(librarySearch(card(41, Zone.ZONE_LIBRARY, "mountain"),
            card(17, Zone.ZONE_LIBRARY, "steam-vents"), card(93, Zone.ZONE_LIBRARY, "mountain")));
        assertEquals(0, node.outsideRefs());
        assertEquals(3, new java.util.HashSet<>(node.candidates()).size());
        // cards the observation does not show: apart by their place
        DecisionRequest hidden = librarySearch(card(41, Zone.ZONE_LIBRARY, "mountain"), card(17, Zone.ZONE_LIBRARY, "steam-vents"));
        hidden = hidden.toBuilder().setObservation(hidden.getObservation().toBuilder().clearObjects()).build();
        CanonicalKey.Canon unseen = CanonicalKey.of(hidden);
        assertNotEquals(unseen.candidates().get(0), unseen.candidates().get(1));
    }

    /**
     * Lazy hand's public node of the other seat (12-13 fix): its derived values read its hidden hand (a castable hand
     * card in potential_casts, its library composition), so with them two hands of one information set had two keys.
     */
    @Test
    void thePublicNodeLeavesOutWhatTheDecidingSeatDerivesFromItsHiddenHand() {
        DecisionRequest base = request(0, 3, 17, 5);
        java.util.Set<Long> hidden = java.util.Set.of(3L); // the hand card the root seat cannot see
        DecisionRequest holds = base.toBuilder().setObservation(base.getObservation().toBuilder()
            .addPotentialCasts(magicdosa.protocol.v1.PotentialCast.newBuilder().setSourceId(3))
            .setDerivedInputs(magicdosa.protocol.v1.DerivedInputs.newBuilder()
                .setMyLibrary(magicdosa.protocol.v1.LibrarySummary.newBuilder().setLandNext(0.4f)))).build();
        DecisionRequest none = base.toBuilder().setObservation(base.getObservation().toBuilder()
            .setDerivedInputs(magicdosa.protocol.v1.DerivedInputs.newBuilder()
                .setMyLibrary(magicdosa.protocol.v1.LibrarySummary.newBuilder().setLandNext(0.5f)))).build();
        assertEquals(CanonicalKey.publicNode(holds, hidden).key(), CanonicalKey.publicNode(none, hidden).key());
        // a public difference still gives another key
        DecisionRequest hurt = none.toBuilder().setObservation(none.getObservation().toBuilder()
            .setPlayers(1, PlayerState.newBuilder().setLife(14))).build();
        assertNotEquals(CanonicalKey.publicNode(none, hidden).key(), CanonicalKey.publicNode(hurt, hidden).key());
    }

    @Test
    void twoIdenticalHiddenCardsGiveOneActionAtThePublicNode() {
        // two copies of one card in the hidden hand that entered it at different times (one drawn, one dealt by a swap):
        // the root seat cannot tell them apart, so casting either is one action (12-13: two Spell Pierce, two edges)
        DecisionRequest base = request(0, 3, 17, 5, card(4, Zone.ZONE_HAND, "bolt").toBuilder().setEnteredTurn(4)
            .setEnteredStep(magicdosa.protocol.v1.Step.STEP_DRAW).setPosition(1).build());
        DecisionRequest r = base.toBuilder().setObservation(base.getObservation().toBuilder()
                .setObjects(0, base.getObservation().getObjects(0).toBuilder().setEnteredTurn(2).setPosition(0)))
            .addCandidates(Candidate.newBuilder().setCastSpell(CastSpellCandidate.newBuilder().setCardId(4))).build();
        java.util.List<String> names = CanonicalKey.publicNode(r, java.util.Set.of(3L, 4L)).candidates();
        assertEquals(3, names.size());
        assertEquals(names.get(0), names.get(2), names.toString());
        assertNotEquals(names.get(0), names.get(1));
    }
}
