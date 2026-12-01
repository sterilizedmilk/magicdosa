package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.LogSink;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.agent.search.CombatFeatures;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.Block;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateOutlook;
import magicdosa.protocol.v1.CombatPairing;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.ObjectRef;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 8's inputs on Forge boards (directive 2026-11-30 "입력 추가" items 1, 3, 4, 5): the opponent's available mana,
 * the graveyard aggregates, attack and block pairings, and the mana left after a cast. Also the plumbing (attach with a
 * session, record, asEncoded) and the encoder's columns.
 */
class EncoderEightFeaturesTest {

    @Test
    void encoderEightInputsOnForgeBoards() throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-encoder8-test"); // a "Game" thread: GameAction.invoke runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static final DecisionClient NO_CLIENT = new DecisionClient() {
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

    private static void check() throws Exception {
        // seat 0 (active, main 1): attackers, two lands and R R U U in the pool, Lightning Bolt and Remand in hand, a
        // graveyard of five cards (instant, creature, land, instant, creature: 3 types, 2 instants)
        Game g = newGame(List.of("humanbattlefield=Grizzly Bears;Craw Wurm;Serra Angel;Mountain;Island",
            "aibattlefield=Llanowar Elves;Hill Giant;Typhoid Rats;White Knight;Island;Swamp;Forest|Tapped",
            "humanhand=Lightning Bolt;Remand", "humanmanapool=R R U U",
            "humangraveyard=Lightning Bolt;Grizzly Bears;Mountain;Opt;Llanowar Elves", "aigraveyard=Opt"));
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        ForgeGameSession s = new ForgeGameSession(g, "encoder8-test", 1, List.of(deck, deck), new int[2], Set.of(0), NO_CLIENT,
            Scenario.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 1);
        s.attachToCopy();
        Player me = g.getRegisteredPlayers().get(0), opp = g.getRegisteredPlayers().get(1);
        s.observe(0); // IDs for the board as it stands

        // item 1: the opponent's mana from its untapped Island and Swamp (the Forest is tapped; its creatures make none
        // but the Elves, which make G)
        AvailableMana om = CombatFeatures.attach(DecisionRequest.newBuilder().setSeat(0)
            .setType(DecisionType.DECISION_TYPE_PRIORITY).build(), g).getObservation().getOpponentAvailableMana();
        assertEquals(3, om.getTotal(), "Island, Swamp and Llanowar Elves");
        assertEquals(Map.of("U", 1, "B", 1, "G", 1), singles(om));

        // items 3 and 5: an attack request's and a priority request's candidates
        DecisionRequest attacks = DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_DECLARE_ATTACKERS)
            .addCandidates(attack(s, card(me, "Grizzly Bears")))
            .addCandidates(attack(s, card(me, "Craw Wurm")))
            .addCandidates(attack(s, card(me, "Serra Angel")))
            .setObservation(s.observe(0)).build();
        DecisionRequest a = CombatFeatures.attach(attacks, g, s);
        CombatPairing bears = combat(a, 0);
        assertTrue(bears.getBlockable());
        assertTrue(bears.getAttackerDies(), "Hill Giant or White Knight destroys the Bears");
        assertFalse(bears.getBlockerDies(), "and survives");
        CombatPairing wurm = combat(a, 1);
        assertTrue(wurm.getAttackerDies(), "Typhoid Rats' deathtouch destroys the Wurm");
        assertTrue(wurm.getBlockerDies(), "and the Rats die");
        CombatPairing angel = combat(a, 2);
        assertFalse(angel.getBlockable(), "no flyer or reach to block Serra Angel");

        DecisionRequest blocks = DecisionRequest.newBuilder().setSeat(1).setType(DecisionType.DECISION_TYPE_DECLARE_BLOCKERS)
            .addCandidates(block(s, card(opp, "White Knight"), card(me, "Grizzly Bears")))
            .addCandidates(block(s, card(opp, "Typhoid Rats"), card(me, "Craw Wurm")))
            .addCandidates(block(s, card(opp, "Llanowar Elves"), card(me, "Craw Wurm")))
            .setObservation(s.observe(1)).build();
        DecisionRequest b = CombatFeatures.attach(blocks, g, s);
        CombatPairing knight = combat(b, 0);
        assertTrue(knight.getAttackerDies() && !knight.getBlockerDies(), "first strike: the Knight kills first");
        CombatPairing rats = combat(b, 1);
        assertTrue(rats.getAttackerDies() && rats.getBlockerDies(), "deathtouch: a trade");
        CombatPairing chump = combat(b, 2);
        assertTrue(!chump.getAttackerDies() && chump.getBlockerDies(), "a chump block");

        SpellAbility bolt = card(me, "Lightning Bolt").getFirstSpellAbility();
        SpellAbility remand = card(me, "Remand").getFirstSpellAbility();
        bolt.setActivatingPlayer(me);
        remand.setActivatingPlayer(me);
        DecisionRequest casts = DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY)
            .addCandidates(Candidate.newBuilder().setPass(magicdosa.protocol.v1.PassCandidate.getDefaultInstance()))
            .addCandidates(AgentPlayerController.candidateOf(s, bolt))
            .addCandidates(AgentPlayerController.candidateOf(s, remand))
            .setObservation(s.observe(0)).build();
        int idBefore = g.nextSpellAbilityId();
        DecisionRequest c = CombatFeatures.attach(casts, g, s);
        assertEquals(idBefore + 1, g.nextSpellAbilityId(),
            "the lookup's ability copies leave the game's ID counter as it was (the shadow's Forge AI plays on)");
        assertEquals(List.of(1, 2), c.getCandidateOutlooksList().stream().map(CandidateOutlook::getIndex).toList(),
            "outlooks for the casts only");
        AvailableMana afterBolt = c.getCandidateOutlooks(0).getManaAfter();
        assertEquals(5, afterBolt.getTotal(), "pool R U U and the two lands");
        assertEquals(Map.of("R", 2, "U", 3), singles(afterBolt));
        assertFalse(afterBolt.getApproximate(), "the red mana was the only choice");
        AvailableMana afterRemand = c.getCandidateOutlooks(1).getManaAfter();
        assertEquals(4, afterRemand.getTotal(), "Remand {1}{U} leaves two pool mana and the lands");
        // protocol 30 (mana payment A′): each entry at its best over the payments, exact
        assertEquals(Map.of("R", 3, "U", 2), singles(afterRemand), "paid U U: R R and the Mountain; paid R U: U and the Island");
        assertFalse(afterRemand.getApproximate(), "every entry is exact (the payment is not fixed by the cast)");

        // plumbing: recorded on the answer and restored from the logged pair
        DecisionResponse resp = CombatFeatures.record(c, DecisionResponse.getDefaultInstance());
        assertEquals(c.getCandidateOutlooksList(), resp.getCandidateOutlooksList());
        assertEquals(c.getObservation().getOpponentAvailableMana(), resp.getOpponentAvailableMana());
        assertEquals(c, CombatFeatures.asEncoded(casts, resp));

        // the encoder's columns
        Encoder enc = new Encoder(Vocab.load());
        Encoder.Encoded e = enc.encode(c);
        assertEquals(0.3f, e.global()[Encoder.globalColumn("opp_mana_total")], 1e-6);
        assertEquals(1f, e.global()[Encoder.globalColumn("opp_mana_known")]);
        int cw = Encoder.CANDIDATE.size();
        assertEquals(1f, e.candFeat()[cw + Encoder.candidateColumn("after_known")]);
        assertEquals(0.5f, e.candFeat()[cw + Encoder.candidateColumn("after_total")], 1e-6);
        assertEquals(0.2f, e.candFeat()[cw + Encoder.candidateColumn("after_r")], 1e-6);
        assertEquals(0f, e.candFeat()[Encoder.candidateColumn("after_known")], "pass has none");
        Encoder.Encoded ea = enc.encode(a);
        assertEquals(1f, ea.candFeat()[Encoder.candidateColumn("cmb_attacker_dies")]);
        assertEquals(0f, ea.candFeat()[2 * cw + Encoder.candidateColumn("cmb_blockable")]);
        assertEquals(1f, ea.candFeat()[2 * cw + Encoder.candidateColumn("cmb_known")]);
        // item 4: the graveyard aggregates on the player tokens
        int tw = Encoder.TOKEN.size();
        int mine = e.tokenOfPlayer().get(0), theirs = e.tokenOfPlayer().get(1);
        assertEquals(5 / 20f, e.tokenFeat()[mine * tw + Encoder.tokenColumn("gy_size")], 1e-6);
        assertEquals(3 / 8f, e.tokenFeat()[mine * tw + Encoder.tokenColumn("gy_types")], 1e-6);
        assertEquals(2 / 10f, e.tokenFeat()[mine * tw + Encoder.tokenColumn("gy_instants_sorceries")], 1e-6);
        assertEquals(1 / 20f, e.tokenFeat()[theirs * tw + Encoder.tokenColumn("gy_size")], 1e-6);
    }

    private static Map<String, Integer> singles(AvailableMana m) {
        Map<String, Integer> out = new HashMap<>();
        m.getColorSetsList().stream().filter(x -> x.getColors().length() == 1).forEach(x -> out.put(x.getColors(), x.getAmount()));
        return out;
    }

    private static CombatPairing combat(DecisionRequest r, int index) {
        return r.getCandidateOutlooksList().stream().filter(x -> x.getIndex() == index).findFirst()
            .orElseThrow(() -> new AssertionError("no outlook for candidate " + index + " in " + r.getCandidateOutlooksList()))
            .getCombat();
    }

    private static Candidate attack(ForgeGameSession s, Card c) {
        return Candidate.newBuilder().setAttack(Attack.newBuilder().setAttackerId(s.idOf(c))
            .setDefender(ObjectRef.newBuilder().setPlayerSeat(1))).build();
    }

    private static Candidate block(ForgeGameSession s, Card blocker, Card attacker) {
        return Candidate.newBuilder().setBlock(Block.newBuilder().setBlockerId(s.idOf(blocker))
            .setAttackerId(s.idOf(attacker))).build();
    }

    private static Card card(Player p, String name) {
        for (ZoneType z : List.of(ZoneType.Battlefield, ZoneType.Hand)) {
            for (Card c : p.getCardsIn(z)) {
                if (c.getName().equals(name)) {
                    return c;
                }
            }
        }
        throw new AssertionError("no " + name);
    }

    private static Game newGame(List<String> extra) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "encoder8-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        List<String> lines = new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1",
            "humanlife=20", "ailife=20", "humanlibrary=Island;Island;Island", "ailibrary=Island;Island;Island"));
        lines.addAll(extra);
        st.parse(lines);
        st.applyToGame(game);
        return game;
    }
}
