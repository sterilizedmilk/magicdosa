package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.LogSink;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PotentialCast;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 10's inputs on Forge boards (directive 2026-12-02 "입력 계산값 추가: 인코더 10"): seat 0 is the agent seat (an
 * {@code AgentPlayerController}), seat 1 the opponent.
 */
class EncoderTenFeaturesTest {

    /** Runs {@code body} on a "Game" thread (GameAction.invoke runs inline there). */
    static void onGameThread(String name, ThrowingRunnable body) throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-" + name);
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---- item 5: alternative costs in the potential casts ----

    @Test
    void potentialCastsJudgeGraveyardCastsAndTheirOtherCosts() throws Exception {
        onGameThread("e10-altcost", () -> {
            // Lava Dart's flashback sacrifices a Mountain: castable from the graveyard with one, not without
            Board b = new Board(List.of("humanbattlefield=Mountain|Tapped", "humangraveyard=Lava Dart"));
            assertTrue(casts(b, "Lava Dart"), "flashback: sacrifice the (tapped) Mountain");
            b = new Board(List.of("humanbattlefield=Island", "humangraveyard=Lava Dart"));
            assertFalse(casts(b, "Lava Dart"), "flashback without a Mountain to sacrifice");

            // Detective's Phoenix: bestow from the graveyard, {R} and collect evidence 6 among the other graveyard cards
            b = new Board(List.of("humanbattlefield=Mountain",
                "humangraveyard=Detective's Phoenix;Murktide Regent;Expressive Iteration;Lightning Bolt"));
            assertTrue(casts(b, "Detective's Phoenix"), "evidence 7+2+1 without the Phoenix itself");
            b = new Board(List.of("humanbattlefield=Mountain", "humangraveyard=Detective's Phoenix;Lightning Bolt;Opt"));
            assertFalse(casts(b, "Detective's Phoenix"), "evidence 2 only (the Phoenix's own 3 does not count)");
            b = new Board(List.of("humanbattlefield=Island",
                "humangraveyard=Detective's Phoenix;Murktide Regent;Expressive Iteration"));
            assertFalse(casts(b, "Detective's Phoenix"), "no red mana for the bestow cost");

            // Nethergoyf's escape: {2}{B} and exiling other graveyard cards with four or more card types among them
            b = new Board(List.of("humanbattlefield=Swamp;Swamp;Swamp",
                "humangraveyard=Nethergoyf;Lightning Bolt;Grizzly Bears;Mountain;Opt;Mishra's Bauble;Preordain"));
            assertTrue(casts(b, "Nethergoyf"), "instant, creature, land, artifact among the others");
            b = new Board(List.of("humanbattlefield=Swamp;Swamp;Swamp", "humangraveyard=Nethergoyf;Lightning Bolt;Opt"));
            assertFalse(casts(b, "Nethergoyf"), "one card type among the others");

            // a hand card is still judged by its own cost
            b = new Board(List.of("humanbattlefield=Mountain", "humanhand=Lightning Bolt;Counterspell"));
            assertTrue(casts(b, "Lightning Bolt"));
            assertFalse(casts(b, "Counterspell"));
        });
    }

    // ---- item 3: the library ----

    @Test
    void librarySummaryCountsLandsAndUsesAKnownTop() throws Exception {
        onGameThread("e10-library", () -> {
            Board b = new Board(List.of(), List.of("humanlibrary=Lightning Bolt;Island;Opt;Mountain;Preordain"));
            Observation o = b.s.observe(0);
            var l = magicdosa.agent.search.DerivedFeatures.library(b.me, 0, o, b.s);
            assertEquals(5, l.getCards());
            assertEquals(2, l.getLands());
            assertEquals(3, l.getNonlands());
            assertFalse(l.getNextKnown());
            assertEquals(0.4f, l.getLandNext(), 1e-6);

            // the viewer knows the top card (a Lightning Bolt) and the bottom one (Preordain): the draw is not a land,
            // and a known card out of the odds
            Card top = b.me.getCardsIn(ZoneType.Library).get(0);
            Card bottom = b.me.getCardsIn(ZoneType.Library).get(4);
            Observation known = withLibraryPlace(o, b.s.idOf(top), magicdosa.protocol.v1.LibraryPosition.newBuilder()
                .setFromTop(0).build());
            l = magicdosa.agent.search.DerivedFeatures.library(b.me, 0, known, b.s);
            assertTrue(l.getNextKnown());
            assertEquals(0f, l.getLandNext(), 1e-6);
            Observation bottomKnown = withLibraryPlace(o, b.s.idOf(bottom), magicdosa.protocol.v1.LibraryPosition.newBuilder()
                .setFromBottom(0).build());
            l = magicdosa.agent.search.DerivedFeatures.library(b.me, 0, bottomKnown, b.s);
            assertFalse(l.getNextKnown());
            assertEquals(0.5f, l.getLandNext(), 1e-6, "2 lands among the 4 cards whose place is unknown");

            // through attach: the request carries it and the encoder's columns read it
            DecisionRequest r = magicdosa.agent.search.CombatFeatures.attach(DecisionRequest.newBuilder().setSeat(0)
                .setType(magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY).setObservation(o).build(), b.g, b.s);
            assertEquals(5, r.getObservation().getDerivedInputs().getMyLibrary().getCards());
            DecisionResponse resp = magicdosa.agent.search.CombatFeatures.record(r, DecisionResponse.getDefaultInstance());
            assertTrue(resp.hasDerivedInputs());
            DecisionRequest replayed = magicdosa.agent.search.CombatFeatures.asEncoded(
                r.toBuilder().setObservation(o).build(), resp);
            assertEquals(r.getObservation().getDerivedInputs(), replayed.getObservation().getDerivedInputs());
        });
    }

    private static Observation withLibraryPlace(Observation o, long id, magicdosa.protocol.v1.LibraryPosition p) {
        Observation.Builder b = o.toBuilder();
        for (int i = 0; i < b.getObjectsCount(); i++) {
            if (b.getObjects(i).getId() == id) {
                b.setObjects(i, b.getObjects(i).toBuilder().setLibraryPosition(p));
                return b.build();
            }
        }
        throw new AssertionError("no object " + id);
    }

    // ---- item 4: the opponent's known hand cards ----

    @Test
    void opponentKnownHandCardsAreJudgedAgainstItsPublicMana() throws Exception {
        onGameThread("e10-oppcast", () -> {
            Board b = new Board(List.of("aibattlefield=Island;Mountain;Forest|Tapped",
                "aihand=Lightning Bolt;Counterspell;Murktide Regent;Mountain"));
            Observation o = b.s.observe(0);
            // the viewer saw the opponent's hand (as after a Thoughtseize): its objects with their identities
            Observation.Builder ob = o.toBuilder();
            for (String n : List.of("Lightning Bolt", "Counterspell", "Murktide Regent", "Mountain")) {
                Card c = b.card(b.opp, n);
                ob.addObjects(magicdosa.protocol.v1.GameObject.newBuilder().setId(b.s.idOf(c))
                    .setZone(magicdosa.protocol.v1.Zone.ZONE_HAND).setOwnerSeat(1).setControllerSeat(1)
                    .setOracleId("seen-" + n));
            }
            var list = magicdosa.agent.search.DerivedFeatures.opponentCastable(b.opp, 1, ob.build(), b.s);
            java.util.Map<String, magicdosa.protocol.v1.OpponentCastable> byName = new java.util.HashMap<>();
            for (var x : list) {
                byName.put(b.s.cardOf(x.getId()).getName(), x);
            }
            assertEquals(3, list.size(), "lands are not cast: " + byName.keySet());
            assertTrue(byName.get("Lightning Bolt").getCastable(), "R from the untapped Mountain");
            assertFalse(byName.get("Counterspell").getCastable(), "one blue source only");
            assertFalse(byName.get("Murktide Regent").getCastable());
            assertTrue(byName.get("Murktide Regent").getApproximate(), "delve left out");
            assertFalse(byName.get("Lightning Bolt").getApproximate());
        });
    }

    // ---- item 1: target outcomes ----

    @Test
    void targetOutcomesFollowTheRules() throws Exception {
        onGameThread("e10-target", () -> {
            Board b = new Board(List.of("humanhand=Lightning Bolt;Doom Blade;Swords to Plowshares;Lava Dart;Unsummon",
                "humanbattlefield=Mountain;Swamp;Plains",
                "aibattlefield=Grizzly Bears;Craw Wurm;Darksteel Myr;Kor Firewalker;Typhoid Rats"));
            var bolt = spell(b, "Lightning Bolt");
            var t = magicdosa.agent.search.TargetFeatures.outcome(bolt, b.card(b.opp, "Grizzly Bears"));
            assertTrue(t.getKnown() && t.getRemoved() && !t.getApproximate());
            assertEquals(3, t.getDamage());
            t = magicdosa.agent.search.TargetFeatures.outcome(bolt, b.card(b.opp, "Craw Wurm"));
            assertFalse(t.getRemoved(), "6/4 survives 3 damage");
            assertEquals(3, t.getDamage());
            t = magicdosa.agent.search.TargetFeatures.outcome(bolt, b.card(b.opp, "Darksteel Myr"));
            assertFalse(t.getRemoved(), "indestructible");
            t = magicdosa.agent.search.TargetFeatures.outcome(bolt, b.card(b.opp, "Typhoid Rats"));
            assertTrue(t.getRemoved());
            assertEquals(null, magicdosa.agent.search.TargetFeatures.outcome(bolt, b.card(b.opp, "Kor Firewalker")),
                "protection from red: not a legal target, so no part takes it");
            t = magicdosa.agent.search.TargetFeatures.outcome(bolt, b.opp);
            assertEquals(-3, t.getLifeChange());
            assertFalse(t.getRemoved());

            var doom = spell(b, "Doom Blade");
            t = magicdosa.agent.search.TargetFeatures.outcome(doom, b.card(b.opp, "Grizzly Bears"));
            assertTrue(t.getRemoved());
            t = magicdosa.agent.search.TargetFeatures.outcome(doom, b.card(b.opp, "Darksteel Myr"));
            assertTrue(t.getStopped() && !t.getRemoved(), "destroy against indestructible");

            t = magicdosa.agent.search.TargetFeatures.outcome(spell(b, "Swords to Plowshares"), b.card(b.opp, "Darksteel Myr"));
            assertTrue(t.getRemoved(), "exile ignores indestructible");
            assertFalse(t.getBounced());
            t = magicdosa.agent.search.TargetFeatures.outcome(spell(b, "Unsummon"), b.card(b.opp, "Grizzly Bears"));
            assertTrue(t.getBounced() && !t.getRemoved(), "a bounce is not a death");

            // the plumbing: a TARGET request whose context names the Bolt; one outlook per candidate
            magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
            Card boltCard = b.card(b.me, "Lightning Bolt");
            DecisionRequest r = DecisionRequest.newBuilder().setSeat(0)
                .setType(magicdosa.protocol.v1.DecisionType.DECISION_TYPE_TARGET)
                .setContext(magicdosa.protocol.v1.DecisionContext.newBuilder().setSourceId(b.s.idOf(boltCard))
                    .setSpell(keys.spellKey(bolt)))
                .addCandidates(magicdosa.protocol.v1.Candidate.newBuilder().setTarget(
                    magicdosa.protocol.v1.ObjectRef.newBuilder().setEntityId(b.s.idOf(b.card(b.opp, "Grizzly Bears")))))
                .addCandidates(magicdosa.protocol.v1.Candidate.newBuilder().setTarget(
                    magicdosa.protocol.v1.ObjectRef.newBuilder().setPlayerSeat(1)))
                .setObservation(b.s.observe(0)).build();
            DecisionRequest a = magicdosa.agent.search.CombatFeatures.attach(r, b.g, b.s);
            assertEquals(2, a.getCandidateOutlooksCount());
            assertTrue(a.getCandidateOutlooks(0).getTarget().getRemoved());
            assertEquals(-3, a.getCandidateOutlooks(1).getTarget().getLifeChange());
        });
    }

    // ---- item 2: damage reach ----

    @Test
    void damageReachCombinesBurnWithinTheManaAndCountsProwess() throws Exception {
        onGameThread("e10-reach", () -> {
            Board b = new Board(List.of("humanbattlefield=Monastery Swiftspear;Mountain;Mountain;Island",
                "humanhand=Lightning Bolt;Lightning Bolt;Lightning Bolt;Counterspell",
                "aibattlefield=Mountain", "aihand=Lightning Bolt", "aigraveyard=Lava Dart"));
            Observation o = b.s.observe(0);
            var mine = magicdosa.agent.search.DamageReachFeatures.reach(b.g, b.me, b.opp,
                magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY, o, b.s, false);
            assertEquals(1, mine.getCombatMin(), "Swiftspear unblocked");
            assertEquals(1, mine.getCombatMax());
            assertEquals(6, mine.getBurn(), "two Bolts: two red sources (the Island pays nothing red)");
            assertEquals(1 + 6 + 2, mine.getTotalMin(), "prowess: +1 for each of the two spells");
            assertEquals(1 + 6 + 2, mine.getTotalMax());
            assertTrue(mine.getApproximate(), "the prowess count is approximate");
            assertFalse(mine.getLethalPossible());

            // the opponent's reach from public information: its hand is hidden, its graveyard's Lava Dart is not
            var theirs = magicdosa.agent.search.DamageReachFeatures.reach(b.g, b.opp, b.me,
                magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY, o, b.s, true);
            assertEquals(0, theirs.getCombatMax(), "not its turn");
            assertEquals(1, theirs.getBurn(), "Lava Dart's flashback (its Bolt is not known)");
            // the viewer knows the Bolt: 3 more, paid by the Mountain the flashback also sacrifices (approximate)
            Observation.Builder ob = o.toBuilder();
            ob.addObjects(magicdosa.protocol.v1.GameObject.newBuilder().setId(b.s.idOf(b.card(b.opp, "Lightning Bolt")))
                .setZone(magicdosa.protocol.v1.Zone.ZONE_HAND).setOwnerSeat(1).setControllerSeat(1).setOracleId("seen"));
            theirs = magicdosa.agent.search.DamageReachFeatures.reach(b.g, b.opp, b.me,
                magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY, ob.build(), b.s, true);
            assertEquals(4, theirs.getBurn());
            assertTrue(theirs.getApproximate());

            // through attach: both reaches in the derived inputs
            DecisionRequest r = magicdosa.agent.search.CombatFeatures.attach(DecisionRequest.newBuilder().setSeat(0)
                .setType(magicdosa.protocol.v1.DecisionType.DECISION_TYPE_PRIORITY).setObservation(o).build(), b.g, b.s);
            assertEquals(mine, r.getObservation().getDerivedInputs().getMyReach());
            assertTrue(r.getObservation().getDerivedInputs().hasOpponentReach());
        });
    }

    private static forge.game.spellability.SpellAbility spell(Board b, String name) {
        Card c = b.card(b.me, name);
        for (var sa : c.getAllSpellAbilities()) {
            if (sa.isSpell()) {
                sa.setActivatingPlayer(b.me);
                return sa;
            }
        }
        throw new AssertionError("no spell on " + name);
    }

    private static boolean casts(Board b, String name) {
        Observation o = b.s.observe(0);
        for (PotentialCast pc : o.getPotentialCastsList()) {
            Card c = b.s.cardOf(pc.getSourceId());
            if (c != null && c.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    // ---- boards ----

    static final DecisionClient NO_CLIENT = new DecisionClient() {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new UnsupportedOperationException();
        }
    };

    /** A two-player game in seat 0's main phase 1 (turn 3) with the given Forge game-state lines, and its session. */
    static final class Board {
        final Game g;
        final ForgeGameSession s;
        final Player me;
        final Player opp;

        Board(List<String> extra) throws Exception {
            this(extra, List.of());
        }

        Board(List<String> extra, List<String> override) throws Exception {
            Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
            List<RegisteredPlayer> ps = new ArrayList<>();
            RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
            a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
            RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
            b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
            ps.add(a);
            ps.add(b);
            g = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "encoder10-test"));
            g.setNoGUIUser();
            forge.game.GameState st = new forge.game.GameState() { };
            List<String> lines = new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1",
                "humanlife=20", "ailife=20", "humanlibrary=Island;Island;Island", "ailibrary=Island;Island;Island"));
            lines.addAll(override);
            lines.addAll(extra);
            st.parse(lines);
            st.applyToGame(g);
            s = new ForgeGameSession(g, "encoder10-test", 1, List.of(deck, deck), new int[2], Set.of(0), NO_CLIENT,
                Scenario.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 1);
            s.attachToCopy();
            me = g.getRegisteredPlayers().get(0);
            opp = g.getRegisteredPlayers().get(1);
            me.dangerouslySetController(new magicdosa.adapter.forge.AgentPlayerController(g, me, me.getLobbyPlayer(), s));
            s.observe(0); // IDs for the board as it stands
        }

        Card card(Player p, String name) {
            for (ZoneType z : List.of(ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Library)) {
                for (Card c : p.getCardsIn(z)) {
                    if (c.getName().equals(name)) {
                        return c;
                    }
                }
            }
            throw new AssertionError("no " + name);
        }
    }
}
