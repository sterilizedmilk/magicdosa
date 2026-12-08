package magicdosa.runner.forge;

import magicdosa.adapter.forge.AgentUnavailableException;
import magicdosa.adapter.forge.DecisionClient;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.AgentCoreGrpc;
import magicdosa.protocol.v1.AgentMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * {@link DecisionClient} over gRPC (design: 설계에 미치는 영향 통신; Q12): Hello as a unary call, then one bidirectional
 * stream per game, opened by the game's first message and closed after its game over. A decision waits for agent-core
 * without a time limit (Q8); a closed or failed stream makes every later call of that game throw, which the session
 * records as an unintended fallback.
 * <p>
 * A dead agent-core fails every pending and later call at once with {@link AgentUnavailableException} (the game is
 * aborted): the spawning harness reports the process's exit ({@link #agentGone}), and HTTP/2 keepalive pings find a peer
 * that stopped answering on the connection (2026-12-09). Keepalive is a liveness check of the connection, not a decision
 * deadline: a slow decision of a live agent-core still waits as long as it takes.
 */
public final class GrpcDecisionClient implements DecisionClient, AutoCloseable {
    private final ManagedChannel channel;
    private final AgentCoreGrpc.AgentCoreBlockingStub blocking;
    private final AgentCoreGrpc.AgentCoreStub async;
    private final Map<String, GameStream> streams = new ConcurrentHashMap<>();
    /** Why agent-core is gone (null: not known to be). */
    private volatile String gone;

    /** Keepalive ping interval and how long an unanswered ping may wait; agent-core permits pings this often. */
    static final long KEEPALIVE_SECONDS = 30;
    static final long KEEPALIVE_TIMEOUT_SECONDS = 30;

    public GrpcDecisionClient(String host, int port) {
        this(host, port, KEEPALIVE_SECONDS, KEEPALIVE_TIMEOUT_SECONDS);
    }

    /** With other keepalive times (tests; gRPC raises an interval below 10 seconds to 10). */
    GrpcDecisionClient(String host, int port, long keepaliveSeconds, long keepaliveTimeoutSeconds) {
        channel = NettyChannelBuilder.forAddress(host, port).usePlaintext()
            .keepAliveTime(keepaliveSeconds, TimeUnit.SECONDS).keepAliveTimeout(keepaliveTimeoutSeconds, TimeUnit.SECONDS)
            .keepAliveWithoutCalls(true).build();
        blocking = AgentCoreGrpc.newBlockingStub(channel);
        async = AgentCoreGrpc.newStub(channel);
    }

    @Override
    public HelloReply hello(Hello hello) {
        if (gone != null) {
            throw new AgentUnavailableException(gone);
        }
        try {
            return blocking.handshake(hello);
        } catch (io.grpc.StatusRuntimeException e) {
            throw unavailable(e) ? new AgentUnavailableException(why(e), e) : e;
        }
    }

    /**
     * agent-core is gone ({@code reason}: e.g. its process exited): every pending call fails now, every later one at once.
     */
    public void agentGone(String reason) {
        gone = reason;
        for (GameStream s : streams.values()) {
            s.gone(reason);
        }
    }

    private String why(Throwable t) {
        String g = gone;
        return g != null ? g : "agent-core connection lost: " + t.getMessage();
    }

    /** The connection or the server went away (agent-core's own errors on a stream use other codes). */
    private static boolean unavailable(Throwable t) {
        Status.Code code = Status.fromThrowable(t).getCode();
        return code == Status.Code.UNAVAILABLE || code == Status.Code.CANCELLED;
    }

    @Override
    public void send(AdapterMessage message) throws Exception {
        String gameId = gameId(message);
        GameStream s = streams.computeIfAbsent(gameId, id -> new GameStream());
        s.send(message);
        if (message.hasGameOver()) {
            streams.remove(gameId);
            s.finish();
        }
    }

    @Override
    public DecisionResponse decide(DecisionRequest request) throws Exception {
        GameStream s = streams.computeIfAbsent(request.getGameId(), id -> new GameStream());
        s.send(AdapterMessage.newBuilder().setDecisionRequest(request).build());
        return s.response();
    }

    @Override
    public void close() throws InterruptedException {
        channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
    }

    private static String gameId(AdapterMessage m) {
        switch (m.getMessageCase()) {
            case EVENT:
                return m.getEvent().getGameId();
            case SNAPSHOT:
                return m.getSnapshot().getGameId();
            case DECISION_REQUEST:
                return m.getDecisionRequest().getGameId();
            case GAME_OVER:
                return m.getGameOver().getGameId();
            default:
                throw new IllegalArgumentException("empty adapter message");
        }
    }

    /** One game's stream. Calls come from the game's thread (or the AI threads it waits on), one at a time. */
    private final class GameStream implements StreamObserver<AgentMessage> {
        private static final Object CLOSED = new Object();
        private final StreamObserver<AdapterMessage> out = async.play(this);
        private final LinkedBlockingQueue<Object> responses = new LinkedBlockingQueue<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile Throwable error;
        private volatile boolean completed;

        synchronized void send(AdapterMessage m) {
            check();
            out.onNext(m);
        }

        GameStream() {
            String g = gone;
            if (g != null) {
                gone(g); // an agent-core gone before the game's first message
            }
        }

        void gone(String reason) {
            if (error == null) {
                error = new AgentUnavailableException(reason);
            }
            responses.add(CLOSED);
            done.countDown();
        }

        DecisionResponse response() throws InterruptedException {
            Object r = responses.take();
            if (r == CLOSED) {
                responses.add(CLOSED); // later calls fail too
                check();
                throw new IllegalStateException("agent-core closed the stream before answering");
            }
            return (DecisionResponse) r;
        }

        /** After the game over: agent-core closes the stream; any error it reports fails the game. */
        void finish() throws InterruptedException {
            synchronized (this) {
                out.onCompleted();
            }
            done.await();
            if (error instanceof AgentUnavailableException a) {
                throw new AgentUnavailableException(a.getMessage(), a);
            }
            if (error != null) {
                throw new IllegalStateException("agent-core stream failed: " + error.getMessage(), error);
            }
        }

        private void check() {
            if (error instanceof AgentUnavailableException a) {
                throw new AgentUnavailableException(a.getMessage(), a);
            }
            if (error != null) {
                throw new IllegalStateException("agent-core stream failed: " + error.getMessage(), error);
            }
            if (completed) {
                throw new IllegalStateException("agent-core stream already closed");
            }
        }

        @Override
        public void onNext(AgentMessage m) {
            if (m.hasDecisionResponse()) {
                responses.add(m.getDecisionResponse());
            } else {
                // Order is guaranteed within one stream, so a resend request (Q12) means something is wrong here.
                error = new IllegalStateException("unexpected " + m.getMessageCase() + " from agent-core");
                responses.add(CLOSED);
            }
        }

        @Override
        public void onError(Throwable t) {
            // UNAVAILABLE: the connection is gone (agent-core's process ended, or keepalive found it dead); CANCELLED: the
            // server shut down; other codes are agent-core's own errors on this stream (a protocol error)
            error = unavailable(t) || gone != null ? new AgentUnavailableException(why(t), t) : t;
            responses.add(CLOSED);
            done.countDown();
        }

        @Override
        public void onCompleted() {
            completed = true;
            responses.add(CLOSED);
            done.countDown();
        }
    }
}
