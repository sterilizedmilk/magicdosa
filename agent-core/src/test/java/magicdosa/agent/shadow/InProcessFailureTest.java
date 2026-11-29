package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.DelegatingClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.FallbackReason;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No silent Forge AI answer (CLAUDE.md: 조용히 Forge AI로 넘어가는 코드를 만들지 않는다; 2026-11-29: a pregame answer
 * refused inside the shadow became the shadow's Forge AI answer in a session whose log nobody reads). An in-process
 * client (the shadow, a search copy) that fails, or answers outside the request's constraints, makes the decision
 * throw; a client over a stream (agent-core in another JVM) that fails gives Forge AI's answer recorded as an
 * unintended fallback, counted in the session's stats (the gate's "unintended fallbacks", RESULT FAIL).
 */
class InProcessFailureTest {

    /** An in-process client whose answer is {@code answer}'s (it may throw). */
    private record InProcess(Function<DecisionRequest, DecisionResponse> answer) implements DelegatingClient {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.newBuilder().setAccepted(true).build();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            return answer.apply(request);
        }

        @Override
        public boolean delegateLast() {
            return false;
        }

        @Override
        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
        }

        @Override
        public void unmapped(DecisionRequest request, String engineDecision) {
        }
    }

    /** agent-core over a stream that has gone away. */
    private static final class Remote implements DecisionClient {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.newBuilder().setAccepted(true).build();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new IllegalStateException("agent-core stream failed: UNAVAILABLE");
        }
    }

    /** Seat 0's mulligan question, answered through {@code client}; the session's log records go to {@code log}. */
    private static ForgeGameSession mulligan(DecisionClient client, List<LogRecord> log) throws Throwable {
        Scenario.keys(); // Forge, once per JVM
        AtomicReference<Throwable> failed = new AtomicReference<>();
        AtomicReference<ForgeGameSession> out = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
                List<RegisteredPlayer> ps = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    RegisteredPlayer p = new RegisteredPlayer(new Deck(deck));
                    p.setPlayer(GamePlayerUtil.createAiPlayer("P" + i, i));
                    ps.add(p);
                }
                Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "in-process-failure"));
                game.setNoGUIUser();
                forge.game.GameState st = new forge.game.GameState() { };
                st.parse(Arrays.asList("turn=1", "activeplayer=human", "activephase=MAIN1",
                    "humanlibrary=Island;Island;Island", "ailibrary=Island;Island;Island",
                    "humanhand=Mountain;Lightning Bolt", "aihand=Island"));
                st.applyToGame(game);
                ForgeGameSession session = new ForgeGameSession(game, "in-process-failure", 1, List.of(deck, deck),
                    new int[2], Set.of(0), client, Scenario.keys(), log::add,
                    Mode.MODE_TRAINING, 1);
                session.attachToCopy();
                Player me = game.getPlayers().get(0);
                AgentPlayerController c = new AgentPlayerController(game, me, me.getLobbyPlayer(), session);
                me.dangerouslySetController(c);
                out.set(session);
                c.mulliganKeepHand(me, 0);
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-in-process-failure-test"); // a "Game" thread: GameAction.invoke runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw failed.get();
        }
        return out.get();
    }

    @Test
    void anInProcessClientThatFailsIsNotReplacedByForgeAi() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> mulligan(
            new InProcess(r -> {
                throw new IllegalStateException("not a search root: DECISION_TYPE_MULLIGAN");
            }), new ArrayList<>()));
        assertEquals("not a search root: DECISION_TYPE_MULLIGAN", e.getMessage(), "the client's own failure goes up");
    }

    @Test
    void anInProcessAnswerOutsideTheConstraintsIsNotReplacedByForgeAi() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> mulligan(
            new InProcess(r -> DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId())
                .addChosen(5).build()), new ArrayList<>()));
        assertTrue(e.getMessage().contains("breaks the request's constraints"), e.getMessage());
    }

    @Test
    void aFailedStreamIsAnUnintendedFallbackOnRecord() throws Throwable {
        List<LogRecord> log = new ArrayList<>();
        ForgeGameSession s = mulligan(new Remote(), log);
        assertEquals(1, s.stats().fallbacks().size(), s.stats().fallbacks().toString());
        LogRecord d = log.stream().filter(LogRecord::hasDecision).findFirst().orElseThrow();
        assertEquals(Decider.DECIDER_UNINTENDED_FALLBACK, d.getDecision().getDecider());
        assertEquals(FallbackReason.FALLBACK_REASON_COMMUNICATION_ERROR, d.getDecision().getFallbackReason());
    }
}
