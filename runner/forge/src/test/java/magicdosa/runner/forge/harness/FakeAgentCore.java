package magicdosa.runner.forge.harness;

import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.AgentCoreGrpc;
import magicdosa.protocol.v1.AgentMessage;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * A stand-in agent-core for {@link AgentConnection#spawn(java.util.Map, String)} tests: started like the real one
 * ({@code --port 0 --until-stdin-closes}), it never answers a decision. With {@code -Dfake.oom=true} it runs out of memory
 * on the gRPC thread that got the decision request, as agent-core did in Lyra smoke1 (2026-12-09).
 */
public final class FakeAgentCore {
    private FakeAgentCore() {
    }

    /** Kept reachable so the heap fills. */
    static final List<long[]> HOLD = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        boolean oom = Boolean.getBoolean("fake.oom");
        Server server = NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
            InsecureServerCredentials.create()).addService(new AgentCoreGrpc.AgentCoreImplBase() {
                @Override
                public void handshake(Hello request, StreamObserver<HelloReply> out) {
                    out.onNext(HelloReply.newBuilder().setAccepted(true).build());
                    out.onCompleted();
                }

                @Override
                public StreamObserver<AdapterMessage> play(StreamObserver<AgentMessage> out) {
                    return new StreamObserver<>() {
                        @Override
                        public void onNext(AdapterMessage m) {
                            if (oom && m.hasDecisionRequest()) {
                                while (true) {
                                    HOLD.add(new long[1 << 20]);
                                }
                            }
                        }

                        @Override
                        public void onError(Throwable t) {
                        }

                        @Override
                        public void onCompleted() {
                        }
                    };
                }
            }).build().start();
        System.out.println("agent-core listening on port " + server.getPort());
        System.out.flush();
        while (System.in.read() >= 0) {
            // until the runner closes stdin
        }
        server.shutdownNow();
    }
}
