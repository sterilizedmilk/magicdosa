package magicdosa.runner.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import magicdosa.adapter.forge.AgentUnavailableException;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.AgentCoreGrpc;
import magicdosa.protocol.v1.AgentMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * A dead agent-core fails the runner's pending decision (2026-12-09): when told the process ended, when the connection
 * closes, and, for a peer that keeps the connection open but no longer answers, through keepalive. A slow but live
 * agent-core is still waited for: there is no decision deadline.
 */
class GrpcDecisionClientTest {
    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (int i = closing.size() - 1; i >= 0; i--) {
            closing.get(i).close();
        }
    }

    /** answers a decision only when {@code answer} is set, after {@code delayMillis} */
    private Server server(boolean answer, long delayMillis) throws IOException {
        Server s = NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), InsecureServerCredentials.create())
            .permitKeepAliveTime(5, TimeUnit.SECONDS).permitKeepAliveWithoutCalls(true)
            .addService(new AgentCoreGrpc.AgentCoreImplBase() {
                @Override
                public StreamObserver<AdapterMessage> play(StreamObserver<AgentMessage> out) {
                    return new StreamObserver<>() {
                        @Override
                        public void onNext(AdapterMessage m) {
                            if (answer && m.hasDecisionRequest()) {
                                try {
                                    Thread.sleep(delayMillis);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                DecisionRequest r = m.getDecisionRequest();
                                out.onNext(AgentMessage.newBuilder().setDecisionResponse(DecisionResponse.newBuilder()
                                    .setGameId(r.getGameId()).setDecisionId(r.getDecisionId()).addChosen(0)).build());
                            }
                        }

                        @Override
                        public void onError(Throwable t) {
                        }

                        @Override
                        public void onCompleted() {
                            out.onCompleted();
                        }
                    };
                }
            }).build().start();
        closing.add(() -> s.shutdownNow().awaitTermination(5, TimeUnit.SECONDS));
        return s;
    }

    private GrpcDecisionClient client(GrpcDecisionClient c) {
        closing.add(c);
        return c;
    }

    private static DecisionRequest request(String game) {
        return DecisionRequest.newBuilder().setGameId(game).setDecisionId(1).build();
    }

    private static CompletableFuture<DecisionResponse> pending(GrpcDecisionClient c, String game) {
        CompletableFuture<DecisionResponse> f = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            try {
                f.complete(c.decide(request(game)));
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
        }, "decide " + game);
        t.setDaemon(true);
        t.start();
        return f;
    }

    private static Throwable failure(CompletableFuture<?> f, long seconds) throws Exception {
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(seconds, TimeUnit.SECONDS));
        return e.getCause();
    }

    @Test
    void theProcessEndingFailsThePendingDecisionAndEveryLaterOne() throws Exception {
        Server s = server(false, 0);
        GrpcDecisionClient c = client(new GrpcDecisionClient("localhost", s.getPort()));
        CompletableFuture<DecisionResponse> f = pending(c, "g1");
        Thread.sleep(300);
        assertFalse(f.isDone(), "nobody answers: the decision waits");
        c.agentGone("agent-core exited with code 3");
        Throwable t = failure(f, 5);
        assertTrue(t instanceof AgentUnavailableException, String.valueOf(t));
        assertEquals("agent-core exited with code 3", t.getMessage());
        assertTimeoutPreemptively(Duration.ofSeconds(5),
            () -> assertThrows(AgentUnavailableException.class, () -> c.decide(request("g2"))));
    }

    @Test
    void theConnectionClosingFailsThePendingDecision() throws Exception {
        Server s = server(false, 0);
        GrpcDecisionClient c = client(new GrpcDecisionClient("localhost", s.getPort()));
        CompletableFuture<DecisionResponse> f = pending(c, "g1");
        Thread.sleep(300);
        s.shutdownNow();
        Throwable t = failure(f, 10);
        assertTrue(t instanceof AgentUnavailableException, String.valueOf(t));
    }

    @Test
    void aPeerThatStopsAnsweringIsFoundByKeepalive() throws Exception {
        Server s = server(false, 0);
        FreezingProxy proxy = new FreezingProxy(s.getPort());
        closing.add(proxy);
        // gRPC raises the interval to its 10 s floor; the unanswered ping fails the connection 1 s later
        GrpcDecisionClient c = client(new GrpcDecisionClient("localhost", proxy.port(), 10, 1));
        CompletableFuture<DecisionResponse> f = pending(c, "g1");
        Thread.sleep(500);
        proxy.frozen = true; // the connection stays open, nothing comes through any more
        Throwable t = failure(f, 30);
        assertTrue(t instanceof AgentUnavailableException, String.valueOf(t));
    }

    @Test
    void aSlowLiveAgentIsStillWaitedFor() throws Exception {
        Server s = server(true, 12_000); // longer than the keepalive interval below: pings are answered meanwhile
        GrpcDecisionClient c = client(new GrpcDecisionClient("localhost", s.getPort(), 10, 1));
        DecisionResponse r = pending(c, "g1").get(60, TimeUnit.SECONDS);
        assertEquals(List.of(0), r.getChosenList());
    }

    /** Forwards one TCP connection; once frozen it drops what it reads both ways but keeps the sockets open. */
    private static final class FreezingProxy implements AutoCloseable {
        private final ServerSocket listen = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        private final List<Socket> sockets = new ArrayList<>();
        volatile boolean frozen;

        FreezingProxy(int target) throws IOException {
            Thread accept = new Thread(() -> {
                try {
                    while (true) {
                        Socket in = listen.accept();
                        Socket out = new Socket(InetAddress.getLoopbackAddress(), target);
                        synchronized (sockets) {
                            sockets.add(in);
                            sockets.add(out);
                        }
                        pump(in, out);
                        pump(out, in);
                    }
                } catch (IOException ignored) {
                    // closed
                }
            }, "proxy accept");
            accept.setDaemon(true);
            accept.start();
        }

        int port() {
            return listen.getLocalPort();
        }

        private void pump(Socket from, Socket to) {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[8192];
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (!frozen) {
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    }
                } catch (IOException ignored) {
                    // closed
                }
            }, "proxy pump");
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void close() throws IOException {
            listen.close();
            synchronized (sockets) {
                for (Socket s : sockets) {
                    s.close();
                }
            }
        }
    }
}
