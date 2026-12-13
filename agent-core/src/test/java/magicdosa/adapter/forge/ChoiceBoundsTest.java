package magicdosa.adapter.forge;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.agent.search.CandidateFeatures;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateOutlook;
import magicdosa.protocol.v1.ChoiceBound;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.OptionCandidate;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encoder 12 item 2b (protocol 49): the bounds an X or target choice sets for a later step, read on a real game
 * (ChoiceBounds through CandidateFeatures). Seat 0 has Plains, Island, Swamp and a Forest untapped (four colours) and
 * five creature cards in its library with mana values 0 to 4; seat 1 has nonland permanents with mana values 1, 2, 3 and
 * 5 (one an artifact, one an enchantment) and a land.
 */
class ChoiceBoundsTest {

    @Test
    void xAndTargetBoundsAreReadFromTheGame() throws Exception {
        onGameThread(() -> {
            Game game = game(List.of("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
                "humanhand=Chord of Calling;Prismatic Ending;March of Otherworldly Light",
                "humanlibrary=Memnite;Llanowar Elves;Grizzly Bears;Hill Giant;Island;Craw Wurm",
                "ailibrary=Island;Mountain",
                "humanbattlefield=Plains;Island;Swamp;Forest",
                "aibattlefield=Ornithopter;Llanowar Elves;Mind Stone;Sylvan Library;Hill Giant;Serra Angel;Mountain"));
            ForgeGameSession session = session(game);
            session.syncZones();
            long chord = id(session, game, "Chord of Calling");
            long ending = id(session, game, "Prismatic Ending");
            long march = id(session, game, "March of Otherworldly Light");

            // Chord of Calling: own library creatures with mana value <= X (Memnite 0, Elves 1, Bears 2, Giant 4, Wurm 6)
            List<ChoiceBound> c = bounds(game, session, xRequest(chord, 5));
            assertEquals(List.of(1, 2, 3, 3, 4), hits(c));
            assertTrue(c.get(1).getReachable(), "X=1 costs 4: four lands");
            assertFalse(c.get(2).getReachable(), "X=2 costs 5");

            // Prismatic Ending: X+1 mana, at most four colours here; targets are nonland permanents of either seat
            // (Ornithopter 0, Elves 1, Mind Stone 2, Sylvan Library 2, Giant 4, Angel 5)
            List<ChoiceBound> p = bounds(game, session, xRequest(ending, 5));
            assertEquals(List.of(2, 4, 4, 5, 5), hits(p), "colours = min(X+1, 4)");
            List<Long> targets = new ArrayList<>();
            for (String n : List.of("Ornithopter", "Hill Giant", "Serra Angel")) {
                targets.add(ids(session, game, n, 1));
            }
            DecisionRequest t = targetRequest(ending, 2, targets); // X=2: three colours
            List<ChoiceBound> pt = bounds(game, session, t);
            assertEquals(0, pt.get(0).getNeed());
            assertTrue(pt.get(0).getReachable());
            assertEquals(4, pt.get(1).getNeed());
            assertFalse(pt.get(1).getReachable(), "mana value 4 > three colours");
            assertFalse(pt.get(2).getReachable());

            // March of Otherworldly Light: artifacts, creatures, enchantments with mana value <= X
            List<ChoiceBound> m = bounds(game, session, xRequest(march, 3));
            assertEquals(List.of(1, 2, 4), hits(m), "Ornithopter; + Elves; + Mind Stone, Sylvan Library");
        });
    }

    @Test
    void choicesWithoutABoundHaveNone() throws Exception {
        onGameThread(() -> {
            Game game = game(List.of("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
                "humanhand=Lightning Bolt", "humanlibrary=Island;Island", "ailibrary=Island;Mountain",
                "humanbattlefield=Mountain", "aibattlefield=Hill Giant"));
            ForgeGameSession session = session(game);
            session.syncZones();
            long bolt = id(session, game, "Lightning Bolt");
            DecisionRequest t = targetRequest(bolt, -1, List.of(ids(session, game, "Hill Giant", 1)));
            for (CandidateOutlook o : CandidateFeatures.outlooks(t, game, session)) {
                assertFalse(o.hasBound(), o.toString());
            }
        });
    }

    private static List<ChoiceBound> bounds(Game game, ForgeGameSession session, DecisionRequest r) {
        ChoiceBound[] out = new ChoiceBound[r.getCandidatesCount()];
        for (CandidateOutlook o : CandidateFeatures.outlooks(r, game, session)) {
            out[o.getIndex()] = o.getBound();
        }
        for (int i = 0; i < out.length; i++) {
            assertTrue(out[i] != null && out[i].getKnown(), "candidate " + i + " without a bound");
        }
        return List.of(out);
    }

    private static List<Integer> hits(List<ChoiceBound> l) {
        return l.stream().map(b -> {
            assertTrue(b.hasHits());
            return b.getHits();
        }).toList();
    }

    private static DecisionRequest xRequest(long source, int values) {
        DecisionRequest.Builder b = DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_CHOOSE_OPTION)
            .setContext(DecisionContext.newBuilder().setSourceId(source).setChoiceKind("x"));
        for (int x = 0; x < values; x++) {
            b.addCandidates(Candidate.newBuilder().setOption(OptionCandidate.newBuilder().setIndex(x).setX(x)));
        }
        return b.build();
    }

    private static DecisionRequest targetRequest(long source, long x, List<Long> targets) {
        DecisionContext.Builder ctx = DecisionContext.newBuilder().setSourceId(source);
        if (x >= 0) {
            ctx.setX(x);
        }
        DecisionRequest.Builder b = DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_TARGET)
            .setContext(ctx);
        for (long t : targets) {
            b.addCandidates(Candidate.newBuilder().setTarget(ObjectRef.newBuilder().setEntityId(t)));
        }
        return b.build();
    }

    private static long id(ForgeGameSession session, Game game, String name) {
        return ids(session, game, name, 0);
    }

    /** The session's ID of the named card of {@code seat}. */
    private static long ids(ForgeGameSession session, Game game, String name, int seat) {
        for (Card c : game.getPlayers().get(seat).getAllCards()) {
            if (c.getName().equals(name) && c.getZone() != null && !c.getZone().is(ZoneType.Library)) {
                return session.ids().idOf(c);
            }
        }
        throw new AssertionError("no " + name);
    }

    private static Game game(List<String> state) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "choice-bounds-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(new ArrayList<>(state));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        ForgeGameSession s = new ForgeGameSession(game, "choice-bounds-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
            Set.of(0), new Client(), ForgeTestSetup.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 5L);
        return s;
    }

    private interface Check {
        void run() throws Exception;
    }

    private static void onGameThread(Check check) throws Exception {
        ForgeTestSetup.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check.run();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-choice-bounds-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private static final class Client implements DecisionClient {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) {
            return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(0).build();
        }
    }
}
