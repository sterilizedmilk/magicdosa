package magicdosa.adapter.forge;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.player.GamePlayerUtil;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.agent.encoder.Encoder;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;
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
 * Encoder 12 item 2a (protocol 49): the opponent's Blood Moon makes Steam Vents a Mountain with only {T}: Add {R}
 * (abilities removed; a basic Island keeps its own), and Cryptolith Rite grants a creature a mana ability (granted by
 * the Rite, related to it as SOURCE in the encoder).
 */
class GrantedAbilitiesTest {

    @Test
    void bloodMoonRemovesAndCryptolithRiteGrants() throws Exception {
        onGameThread(() -> {
            Game game = game(List.of("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
                "humanhand=Island", "humanlibrary=Island;Island", "ailibrary=Mountain;Mountain",
                "humanbattlefield=Steam Vents;Island;Cryptolith Rite;Llanowar Elves", "aibattlefield=Blood Moon;Mountain"));
            ForgeGameSession session = session(game);
            session.syncZones();
            Observation o = session.observe(0);
            GameObject vents = only(o, "Steam Vents", game);
            GameObject island = only(o, "Island", game);
            GameObject elves = only(o, "Llanowar Elves", game);
            GameObject rite = only(o, "Cryptolith Rite", game);
            GameObject moon = only(o, "Blood Moon", game);
            assertTrue(vents.getAbilitiesRemoved(), "Steam Vents under Blood Moon");
            assertFalse(island.getAbilitiesRemoved(), "a basic Island");
            assertFalse(moon.getAbilitiesRemoved());
            assertFalse(elves.getAbilitiesRemoved(), "a grant removes nothing");
            assertEquals(List.of(rite.getId()), elves.getGrantedByIdsList(), "the Elves' mana ability comes from the Rite");
            assertEquals(List.of(), vents.getGrantedByIdsList(), "Blood Moon changes a type, it grants nothing");
            assertEquals(List.of(), rite.getGrantedByIdsList());

            DecisionRequest r = DecisionRequest.newBuilder().setSeat(0).setObservation(o).build();
            Encoder.Encoded enc = new Encoder(magicdosa.agent.encoder.Vocab.load()).encode(r);
            int tv = enc.tokenOfEntity().get(vents.getId());
            int te = enc.tokenOfEntity().get(elves.getId());
            int tr = enc.tokenOfEntity().get(rite.getId());
            assertEquals(1f, tf(enc, tv, "e12_abilities_removed"));
            assertEquals(0f, tf(enc, te, "e12_abilities_removed"));
            assertEquals(1 / 3f, tf(enc, te, "e12_granted"), 1e-6f);
            boolean related = false;
            for (int k = 0; k < enc.relSrc().length; k++) {
                related |= enc.relSrc()[k] == te && enc.relDst()[k] == tr && enc.relKind()[k] == Encoder.SOURCE;
            }
            assertTrue(related, "the Elves are related to the Rite");
        });
    }

    private static float tf(Encoder.Encoded e, int token, String column) {
        return e.tokenFeat()[token * Encoder.TOKEN.size() + Encoder.tokenColumn(column)];
    }

    /** The one battlefield object of that card (by the session's ID of the Forge card, the observation may not name it). */
    private static GameObject only(Observation o, String name, Game game) {
        List<forge.game.card.Card> cs = game.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream()
            .filter(c -> c.getName().equals(name)).toList();
        assertEquals(1, cs.size(), name);
        long id = cs.get(0).getId();
        return o.getObjectsList().stream().filter(g -> g.getZone() == Zone.ZONE_BATTLEFIELD)
            .filter(g -> g.getId() == SESSION.get().ids().idOf(cs.get(0))).findFirst()
            .orElseThrow(() -> new AssertionError(name + " (" + id + ") not observed"));
    }

    private static final ThreadLocal<ForgeGameSession> SESSION = new ThreadLocal<>();

    private static Game game(List<String> state) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "granted-abilities-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(new ArrayList<>(state));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        ForgeGameSession s = new ForgeGameSession(game, "granted-abilities-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
            Set.of(0), new Client(), ForgeTestSetup.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 5L);
        SESSION.set(s);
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
        }, "Game-granted-abilities-test"); // a "Game" thread: GameState.applyToGame runs inline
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
