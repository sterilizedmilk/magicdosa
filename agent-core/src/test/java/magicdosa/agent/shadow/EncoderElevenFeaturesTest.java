package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.LogSink;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.OpponentCastable;
import magicdosa.protocol.v1.StackItem;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static magicdosa.agent.shadow.EncoderTenFeaturesTest.onGameThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 11's observation facts on Forge boards (user decision 12-04, survey metrics/encoder11-survey-1204.md): seat 0
 * is an agent seat with an {@code AgentPlayerController}, seat 1 an agent seat whose controller is Forge AI, so both
 * seats' observations can be built. Public facts are checked from both seats.
 */
class EncoderElevenFeaturesTest {

    // ---- E1: plotted ----

    @Test
    void plottedCardsAreMarkedForBothSeats() throws Exception {
        onGameThread("e11-plot", () -> {
            Board b = new Board(List.of("humanexile=Slickshot Show-Off;Lightning Bolt"));
            Card plotted = b.card(b.me, "Slickshot Show-Off");
            setPlotted(plotted);
            for (int seat : new int[] {0, 1}) {
                Observation o = b.s.observe(seat);
                assertTrue(object(o, b.s.idOf(plotted)).getPlotted(), "seat " + seat);
                assertFalse(object(o, b.s.idOf(b.card(b.me, "Lightning Bolt"))).getPlotted());
            }
        });
    }

    // ---- E2: the opponent's graveyard and exile ----

    @Test
    void opponentGraveyardAndExileCastsAreJudgedOnPublicResources() throws Exception {
        onGameThread("e11-zonecasts", () -> {
            // Lava Dart's flashback (sacrifice a Mountain), Nethergoyf's escape, Cauldron Familiar's return (sacrifice
            // a Food), a plotted Slickshot Show-Off exiled on an earlier turn, a card in exile with no way to cast it
            Board b = new Board(List.of("aibattlefield=Mountain;Swamp;Swamp;Swamp;T:c_a_food_sac",
                "aigraveyard=Lava Dart;Nethergoyf;Cauldron Familiar;Lightning Bolt;Grizzly Bears;Mishra's Bauble;Island",
                "aiexile=Slickshot Show-Off;Counterspell"));
            Card slickshot = b.card(b.opp, "Slickshot Show-Off");
            setPlotted(slickshot);
            slickshot.setTurnInZone(2); // exiled the turn before
            Map<String, OpponentCastable> byName = opponentCastable(b);
            assertTrue(byName.get("Lava Dart").getCastable(), "flashback: sacrifice the Mountain");
            assertTrue(byName.get("Lava Dart").hasSpell());
            assertTrue(byName.get("Nethergoyf").getCastable(), "escape: {2}{B} and four card types among the others");
            assertTrue(byName.get("Cauldron Familiar").getCastable(), "return: sacrifice the Food");
            assertTrue(byName.get("Cauldron Familiar").hasAbility(), "an activated ability from the graveyard");
            assertTrue(byName.get("Slickshot Show-Off").getCastable(), "plotted on an earlier turn: free");
            assertFalse(byName.containsKey("Lightning Bolt"), "no way to cast it from the graveyard");
            assertFalse(byName.containsKey("Counterspell"), "no way to cast it from exile");
            assertFalse(byName.containsKey("Island"), "lands are left out");

            // without the resources: no Mountain, no Food, one black source, the plot made this turn
            b = new Board(List.of("aibattlefield=Swamp;Island",
                "aigraveyard=Lava Dart;Nethergoyf;Cauldron Familiar;Lightning Bolt;Grizzly Bears;Mishra's Bauble;Island",
                "aiexile=Slickshot Show-Off"));
            slickshot = b.card(b.opp, "Slickshot Show-Off");
            setPlotted(slickshot);
            slickshot.setTurnInZone(b.g.getPhaseHandler().getTurn());
            byName = opponentCastable(b);
            assertFalse(byName.get("Lava Dart").getCastable(), "no Mountain to sacrifice");
            assertFalse(byName.get("Nethergoyf").getCastable(), "one black source for {2}{B}");
            assertFalse(byName.get("Cauldron Familiar").getCastable(), "no Food");
            assertFalse(byName.containsKey("Slickshot Show-Off"), "plotted this turn: not castable before a later turn");
            for (OpponentCastable x : byName.values()) {
                assertFalse(x.getApproximate(), b.s.cardOf(x.getId()).getName());
            }
            // the agent seat's own graveyard is not in the opponent list
            b = new Board(List.of("humanbattlefield=Mountain", "humangraveyard=Lava Dart"));
            assertTrue(opponentCastable(b).isEmpty());
        });
    }

    private static Map<String, OpponentCastable> opponentCastable(Board b) {
        Observation o = b.s.observe(0);
        Map<String, OpponentCastable> out = new HashMap<>();
        for (OpponentCastable x : magicdosa.agent.search.DerivedFeatures.opponentCastable(b.opp, 1, o, b.s)) {
            out.put(b.s.cardOf(x.getId()).getName(), x);
        }
        return out;
    }

    // ---- E3, E4: kicker and "can't be countered" on the stack ----

    @Test
    void stackItemsCarryKickerAndCantBeCountered() throws Exception {
        onGameThread("e11-stack", () -> {
            Board b = new Board(List.of("humanhand=Orim's Chant;Abrupt Decay;Lightning Bolt",
                "aibattlefield=Grizzly Bears"));
            SpellAbility chant = spell(b.card(b.me, "Orim's Chant"), b.me);
            chant.addOptionalCost(OptionalCost.Kicker1);
            chant.getTargets().add(b.opp);
            b.g.getStack().add(chant);
            SpellAbility decay = spell(b.card(b.me, "Abrupt Decay"), b.me);
            decay.getTargets().add(b.card(b.opp, "Grizzly Bears"));
            b.g.getStack().add(decay);
            SpellAbility bolt = spell(b.card(b.me, "Lightning Bolt"), b.me);
            bolt.getTargets().add(b.opp);
            b.g.getStack().add(bolt);
            for (int seat : new int[] {0, 1}) {
                Map<String, StackItem> byName = new HashMap<>();
                for (StackItem s : b.s.observe(seat).getStackList()) {
                    byName.put(b.s.cardOf(s.getId()).getName(), s);
                }
                assertEquals(List.of("kicker"), byName.get("Orim's Chant").getOptionalCostsList(), "seat " + seat);
                assertFalse(byName.get("Orim's Chant").getCantBeCountered());
                assertTrue(byName.get("Abrupt Decay").getCantBeCountered(), "This spell can't be countered.");
                assertTrue(byName.get("Abrupt Decay").getOptionalCostsList().isEmpty());
                assertFalse(byName.get("Lightning Bolt").getCantBeCountered());
            }
        });
    }

    // ---- E5: extra combats and attacked this turn ----

    @Test
    void extraCombatsAndAttackersThisTurnArePublic() throws Exception {
        onGameThread("e11-combat", () -> {
            Board b = new Board(List.of("humanbattlefield=Grizzly Bears;Craw Wurm"));
            Card bears = b.card(b.me, "Grizzly Bears");
            for (int seat : new int[] {0, 1}) {
                Observation o = b.s.observe(seat);
                assertEquals(0, o.getGame().getExtraCombatsPending());
                assertTrue(o.getGame().hasExtraCombatsPending());
                assertFalse(object(o, b.s.idOf(bears)).getAttackedThisTurn());
                assertTrue(object(o, b.s.idOf(bears)).hasAttackedThisTurn());
            }
            // Fear of Missing Out's extra combat after this combat, and the Bears' attack
            b.g.getPhaseHandler().addExtraPhase(PhaseType.COMBAT_END, List.of(PhaseType.COMBAT_BEGIN,
                PhaseType.COMBAT_DECLARE_ATTACKERS, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,
                PhaseType.COMBAT_DAMAGE, PhaseType.COMBAT_END), PhaseType.MAIN2);
            bears.getDamageHistory().setCreatureAttackedThisCombat(b.opp, 0);
            for (int seat : new int[] {0, 1}) {
                Observation o = b.s.observe(seat);
                assertEquals(1, o.getGame().getExtraCombatsPending(), "seat " + seat);
                assertTrue(object(o, b.s.idOf(bears)).getAttackedThisTurn());
                assertFalse(object(o, b.s.idOf(b.card(b.me, "Craw Wurm"))).getAttackedThisTurn());
            }
        });
    }

    // ---- E6: exiled until a host leaves ----

    @Test
    void exiledUntilItsHostLeavesIsLinkedToTheHost() throws Exception {
        onGameThread("e11-seamrip", () -> {
            Board b = new Board(List.of("humanbattlefield=Seam Rip", "aiexile=Monastery Swiftspear;Lightning Bolt"));
            Card host = b.card(b.me, "Seam Rip");
            Card exiled = b.card(b.opp, "Monastery Swiftspear");
            host.addUntilLeavesBattlefield(exiled);
            for (int seat : new int[] {0, 1}) {
                Observation o = b.s.observe(seat);
                assertEquals(b.s.idOf(host), object(o, b.s.idOf(exiled)).getExiledUntilLeavesId(), "seat " + seat);
                assertEquals(0, object(o, b.s.idOf(b.card(b.opp, "Lightning Bolt"))).getExiledUntilLeavesId());
            }
            // the card leaves exile (cast, returned): a new object, no link
            Card moved = b.g.getAction().moveToGraveyard(exiled, null, null);
            Observation o = b.s.observe(0);
            assertEquals(0, object(o, b.s.idOf(moved)).getExiledUntilLeavesId());
        });
    }

    // ---- E7: a planeswalker's loyalty ability this turn ----

    @Test
    void loyaltyActivatedThisTurnIsMarked() throws Exception {
        onGameThread("e11-loyalty", () -> {
            Board b = new Board(List.of("aibattlefield=Teferi, Time Raveler|Counters:LOYALTY=4;Narset, Parter of Veils|Counters:LOYALTY=5"));
            Card teferi = b.card(b.opp, "Teferi, Time Raveler");
            Card narset = b.card(b.opp, "Narset, Parter of Veils");
            teferi.addPlaneswalkerAbilityActivated();
            for (int seat : new int[] {0, 1}) {
                Observation o = b.s.observe(seat);
                assertTrue(object(o, b.s.idOf(teferi)).getLoyaltyActivatedThisTurn(), "seat " + seat);
                assertFalse(object(o, b.s.idOf(narset)).getLoyaltyActivatedThisTurn());
                assertTrue(object(o, b.s.idOf(narset)).hasLoyaltyActivatedThisTurn());
            }
        });
    }

    // ---- E8: the library tops their owners looked at ----

    @Test
    void libraryTopsTheOwnerLookedAtAreCountedFromThePublicArrangement() throws Exception {
        onGameThread("e11-scry", () -> {
            Board b = new Board(List.of("aihand=Swamp"),
                List.of("ailibrary=Island;Mountain;Lightning Bolt;Opt;Preordain;Island;Opt"));
            assertEquals(0, playerState(b.s.observe(0), 1).getLibraryTopKnownToOwner());
            // the opponent (Forge AI) scries 2: the cards it keeps on top are counted, the ones it bottoms are not
            Set<Card> looked = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            looked.addAll(b.opp.getCardsIn(ZoneType.Library, 2));
            b.g.getAction().scry(List.of(b.opp), 2, null);
            int kept = onTop(b, looked);
            for (int seat : new int[] {0, 1}) {
                assertEquals(kept, playerState(b.s.observe(seat), 1).getLibraryTopKnownToOwner(), "seat " + seat);
                assertEquals(0, playerState(b.s.observe(seat), 0).getLibraryTopKnownToOwner());
            }
            // scry 3 more: the count follows what is on top
            looked.addAll(b.opp.getCardsIn(ZoneType.Library, 3));
            b.g.getAction().scry(List.of(b.opp), 3, null);
            int after = onTop(b, looked);
            assertEquals(after, playerState(b.s.observe(0), 1).getLibraryTopKnownToOwner());
            // a draw takes a known top card; a card put on top it did not look at stops the count; a shuffle ends it
            if (after > 0) {
                b.opp.drawCard();
                assertEquals(after - 1, playerState(b.s.observe(0), 1).getLibraryTopKnownToOwner());
            }
            // from the hand (the library has no Swamp: a library card moved to the top inside the library is a
            // scry's or surveil's kept card, which the count keeps)
            b.g.getAction().moveToLibrary(b.card(b.opp, "Swamp"), 0, null, null);
            assertEquals(0, playerState(b.s.observe(0), 1).getLibraryTopKnownToOwner());
            b.g.getAction().scry(List.of(b.opp), 1, null);
            b.opp.shuffle(null);
            assertEquals(0, playerState(b.s.observe(0), 1).getLibraryTopKnownToOwner());
        });
    }

    /** The test's own count: the looked-at cards on top, from the top down (the real game moves its cards only). */
    private static int onTop(Board b, Set<Card> looked) {
        int n = 0;
        for (Card c : b.opp.getCardsIn(ZoneType.Library)) {
            if (!looked.contains(c)) {
                break;
            }
            n++;
        }
        return n;
    }

    // ---- helpers ----

    static void setPlotted(Card c) {
        try {
            var f = Card.class.getDeclaredField("plotted");
            f.setAccessible(true);
            f.setBoolean(c, true); // setPlotted(true) would fire the plot trigger
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static SpellAbility spell(Card c, Player p) {
        for (SpellAbility sa : c.getAllSpellAbilities()) {
            if (sa.isSpell()) {
                sa.setActivatingPlayer(p);
                return sa;
            }
        }
        throw new AssertionError("no spell on " + c);
    }

    static GameObject object(Observation o, long id) {
        for (GameObject g : o.getObjectsList()) {
            if (g.getId() == id) {
                return g;
            }
        }
        throw new AssertionError("no object " + id);
    }

    static magicdosa.protocol.v1.PlayerState playerState(Observation o, int seat) {
        for (var p : o.getPlayersList()) {
            if (p.getSeat() == seat) {
                return p;
            }
        }
        throw new AssertionError("no player " + seat);
    }

    /** {@link EncoderTenFeaturesTest.Board} with both seats agent seats (seat 1 keeps Forge AI's controller). */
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
            RegisteredPlayer c = new RegisteredPlayer(new Deck(deck));
            c.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
            ps.add(a);
            ps.add(c);
            g = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "encoder11-test"));
            g.setNoGUIUser();
            forge.game.GameState st = new forge.game.GameState() { };
            List<String> lines = new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1",
                "humanlife=20", "ailife=20", "humanlibrary=Island;Island;Island", "ailibrary=Island;Island;Island"));
            lines.addAll(override);
            lines.addAll(extra);
            st.parse(lines);
            st.applyToGame(g);
            s = new ForgeGameSession(g, "encoder11-test", 1, List.of(deck, deck), new int[2], Set.of(0, 1),
                EncoderTenFeaturesTest.NO_CLIENT, Scenario.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 1);
            s.attachToCopy();
            me = g.getRegisteredPlayers().get(0);
            opp = g.getRegisteredPlayers().get(1);
            me.dangerouslySetController(new magicdosa.adapter.forge.AgentPlayerController(g, me, me.getLobbyPlayer(), s));
            s.observe(0); // IDs for the board as it stands
            assertNotNull(s.observe(1));
        }

        Card card(Player p, String name) {
            for (ZoneType z : List.of(ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile,
                    ZoneType.Library, ZoneType.Stack)) {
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
