package magicdosa.adapter.forge;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * audit-adapter G1 (2026-12-03): the card of a chosen kind of mana source ({@link AgentPlayerController#sourceInKind})
 * is decided once per payment step. A search copy names the recorded card on the first call only; the step asked for
 * it again to note the source it paid with, so the payment's paid_source_ids could name the kind's first card while
 * the other one was tapped. Here a controller names the second Mountain on its first call only, as the copy does.
 */
class SourceInKindTest {

    @Test
    void thePaidSourceIsTheSourceTapped() throws Exception {
        List<DecisionRequest> asked = new ArrayList<>();
        long[] tappedId = {0};
        onGameThread(() -> {
            Game game = game();
            ForgeGameSession session = session(game, asked);
            session.syncZones();
            Player human = game.getPlayers().get(0);
            boolean[] first = {true};
            AgentPlayerController controller = new AgentPlayerController(game, human, human.getLobbyPlayer(), session) {
                @Override
                protected Card sourceInKind(List<Card> kind) {
                    if (!first[0]) {
                        return null;
                    }
                    first[0] = false;
                    return kind.size() > 1 ? kind.get(1) : null;
                }
            };
            human.dangerouslySetController(controller);
            Card slickshot = human.getCardsIn(ZoneType.Hand).get(0);
            SpellAbility sa = slickshot.getFirstSpellAbility();
            sa.setActivatingPlayer(human);
            ManaCostBeingPaid cost = new ManaCostBeingPaid(sa.getPayCosts().getTotalMana());
            assertTrue(controller.applyManaToCost(cost, sa, null, null, false), "paid");
        });
        DecisionRequest second = asked.size() > 1 ? asked.get(1) : null;
        assertTrue(second != null, "the second payment step was asked: " + asked.size());
        // the Mountain the first step tapped, as the second step's request shows it
        List<Long> tapped = new ArrayList<>();
        for (var o : second.getObservation().getObjectsList()) {
            if (o.getZone() == magicdosa.protocol.v1.Zone.ZONE_BATTLEFIELD && o.getTapped()
                    && o.getCharacteristics().getName().equals("Mountain")) {
                tapped.add(o.getId());
            }
        }
        assertEquals(1, tapped.size(), "one Mountain tapped by the first step: " + tapped);
        tappedId[0] = tapped.get(0);
        assertEquals(List.of(tappedId[0]), second.getContext().getPaidSourceIdsList(),
            "paid_source_ids against the Mountain tapped");
    }

    private static Game game() throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "source-in-kind-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20", "ailife=20",
            "humanhand=Slickshot Show-Off", "humanlibrary=Island;Mountain;Island", "ailibrary=Island;Mountain",
            "humanbattlefield=Mountain;Mountain;Island", "aibattlefield=Island"));
        st.applyToGame(game);
        return game;
    }

    private static ForgeGameSession session(Game game, List<DecisionRequest> asked) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        return new ForgeGameSession(game, "source-in-kind-test", 1, List.of(new Deck(deck), new Deck(deck)), new int[2],
            Set.of(0), new Client(asked), ForgeTestSetup.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 5L);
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
        }, "Game-source-in-kind-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    /** Answers each payment step with the red source first (the Mountains' kind), then anything. */
    private static final class Client implements DecisionClient {
        private final List<DecisionRequest> asked;

        Client(List<DecisionRequest> asked) {
            this.asked = asked;
        }

        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) {
            asked.add(r);
            int pick = 0;
            if (r.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT) {
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    var c = r.getCandidates(i);
                    if (c.hasManaSource() && c.getManaSource().getSourceIdsCount() > 1) {
                        pick = i; // the two Mountains' kind
                        break;
                    }
                }
            }
            return DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(pick).build();
        }
    }
}
