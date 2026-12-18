package magicdosa.agent;

import magicdosa.agent.policy.RandomPolicy;
import magicdosa.agent.server.AgentCoreServer;
import magicdosa.agent.session.Agent;
import magicdosa.protocol.Versions;

/**
 * agent-core entry point: serves adapters over gRPC. Phase 1 answers every decision with the uniform random policy.
 *
 * <pre>java magicdosa.agent.AgentCore [--port N] [--shards DIR] [--policy random|network|shadow-forge-ai|search] [--budget N | --budget-per-candidate N [--budget-multiplier M]] [--until-stdin-closes]</pre>
 *
 * The port defaults to 50051; 0 picks a free port. Prints {@code agent-core listening on port N} once it accepts
 * connections. With {@code --shards}, each finished game's training samples are written there as an Arrow file (the
 * JVM then needs {@code --add-opens=java.base/java.nio=ALL-UNNAMED} for Arrow). With {@code --until-stdin-closes} (a harness that started it as a child process) it prints its summary
 * and exits when its standard input closes.
 */
public final class AgentCore {
    /** Layout of the tensors the encoder produces. A model records the encoder version it was trained with. */
    public static final int ENCODER_VERSION = 14; // 14 (2026-12-18, provisional until the user approves the bundle): pass detail (candidate columns e14_pass_*, a pass on a stack refers to the top stack object; docs/encoder.md "Encoder 14"); 13 (2026-12-14): castable inputs respect static cast locks (Forge's CantBeCast check: Gaddock Teeg, Voice of Victory, High Noon, Silence), protection keeps what it is from (attribute keyword:protection:<from>); 12 (2026-12-13): encoder 12 inputs (docs/encoder.md "Encoder 12": match clock and score, abilities removed / granted by, choice bounds, the opponent hand prior's globals); 11 (2026-12-04): encoder 11 inputs (docs/encoder.md "Encoder 11": the other side of chosen pairs, plotted, kicker, can't be countered, extra combats, attacked this turn, exiled until a host leaves, loyalty used, library tops the owner looked at, reach margins); 10 (2026-12-02): rule-derived inputs (docs/encoder.md "Encoder 10"); 7 (2026-11-29): decision context token, available mana, characteristics, attributes; 8 (2026-11-30): opponent mana, graveyard aggregates, candidate outlooks; 9 (2026-12-01): mana payment A′ (paid_source, rest_*, life_cost)
    /**
     * Structure of the play network agent-core can run (inputs, heads, outputs: the ONNX contract of
     * docs/python-training.md); Python's {@code versions.MODEL_VERSION}. A model of another structure is refused.
     */
    public static final int MODEL_VERSION = 6; // 6 (2026-12-16): deck tokens also summed per group and copies (same ONNX inputs and outputs); 5 (2026-12-14): ONNX output match_value when the network has the match-result head (docs/match-value.md); 4 (2026-12-13): encoder 12 placement B, ONNX input deck_feat, deck group 8; 2 (2026-11-29): one shared policy head; 3 (2026-11-29): attribute inputs (attr_*)

    public static final int DEFAULT_PORT = 50051;

    private AgentCore() {
    }

    public static void main(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        boolean untilStdinCloses = false;
        java.nio.file.Path shardDir = null;
        String policyName = "random";
        long budget = 0;
        int perCandidate = 0;
        int multiplier = 1;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--port") && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if (args[i].equals("--shards") && i + 1 < args.length) {
                shardDir = java.nio.file.Path.of(args[++i]);
            } else if (args[i].equals("--policy") && i + 1 < args.length) {
                policyName = args[++i];
            } else if (args[i].equals("--budget") && i + 1 < args.length) {
                budget = Long.parseLong(args[++i]);
            } else if (args[i].equals("--budget-per-candidate") && i + 1 < args.length) {
                perCandidate = Integer.parseInt(args[++i]);
            } else if (args[i].equals("--budget-multiplier") && i + 1 < args.length) {
                multiplier = Integer.parseInt(args[++i]);
            } else if (args[i].equals("--until-stdin-closes")) {
                untilStdinCloses = true;
            } else {
                throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        magicdosa.agent.policy.Policy policy;
        magicdosa.adapter.forge.CardKeys shadowKeys = null;
        if (policyName.equals("random")) {
            policy = new RandomPolicy();
        } else if (policyName.equals("shadow-forge-ai") || policyName.equals("search")
                || policyName.equals("network")) {
            // the shadow game's Forge AI decides (phase-2 gate): a live shadow per game, Forge in this JVM (run it with
            // forge-gui as the working directory); the random policy answers what the shadow cannot
            System.setProperty("java.awt.headless", "true");
            System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
            forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
            forge.model.FModel.initialize(null, null);
            shadowKeys = magicdosa.adapter.forge.CardKeys.load();
            RandomPolicy random = new RandomPolicy();
            String name = policyName.equals("search") ? "search-uniform"
                : policyName.equals("network") ? "network:" + (magicdosa.agent.model.LeafNetwork.get() == null ? ""
                    : magicdosa.agent.model.LeafNetwork.fileName())
                    + magicdosa.agent.policy.NetworkPolicy.temperatureTag(magicdosa.agent.policy.NetworkPolicy.TEMPERATURE)
                : policyName;
            // what answers without the shadow (search skipped: recovery 3, search failed, shadow stopped; and requests the
            // shadow does not take): the network alone when a model is loaded (design 그림자·탐색: recovery 3 is "망 단독";
            // 2026-11-29 audit S1: the policy head's most probable candidate, recorded with the learned prior and the skip
            // reason), the uniform random policy without one
            magicdosa.agent.model.Evaluator net = magicdosa.agent.model.LeafNetwork.get();
            magicdosa.agent.policy.Policy alone = net == null ? random
                : new magicdosa.agent.policy.NetworkPolicy(net, magicdosa.agent.model.LeafNetwork.fileName());
            policy = new magicdosa.agent.policy.Policy() {
                @Override
                public String modelVersion() {
                    return name;
                }

                @Override
                public magicdosa.protocol.v1.DecisionResponse decide(magicdosa.protocol.v1.DecisionRequest request) {
                    return alone.decide(request);
                }
            };
        } else {
            throw new IllegalArgumentException("unknown policy " + policyName + " (random, network, shadow-forge-ai, search)");
        }
        magicdosa.agent.search.SearchConfig search = null;
        if (policyName.equals("search") || policyName.equals("network")) {
            // phase 3: IS-MCTS on the live shadow; the node budget has no default (3단계 기획 쟁점 5: measured, not set)
            // 2026-11-25 planning decision: the budget by root, simulations per root action (1x = 12) times a multiplier
            if (perCandidate > 0) {
                search = magicdosa.agent.search.SearchConfig.fromSystemProperties(1).perCandidate(perCandidate, multiplier);
            } else if (budget >= 1) {
                search = magicdosa.agent.search.SearchConfig.fromSystemProperties(budget);
            } else if (policyName.equals("network")) {
                search = magicdosa.agent.search.SearchConfig.fromSystemProperties(1);
            } else {
                throw new IllegalArgumentException("--policy search needs --budget-per-candidate N [--budget-multiplier M]"
                    + " or --budget N");
            }
        }
        if (policyName.equals("network")) {
            // gate 1 (2026-11-27, "does search beat the net"): as the search policy, with the leaf model's policy head
            // answering each search root (-Dmagicdosa.search.leafModel)
            if (magicdosa.agent.model.LeafNetwork.get() == null) {
                throw new IllegalArgumentException("--policy network needs -Dmagicdosa.search.leafModel=<model.onnx>");
            }
            search = search.withNetworkAlone(true);
        }
        if (magicdosa.agent.policy.RandomSideboard.MODE == magicdosa.agent.policy.RandomSideboard.Mode.RANDOM) {
            // self-play only (audit 1214 D1); the league loop refuses it on gates, promotion and benchmarks
            System.out.println("agent-core: random sideboarding (up to " + magicdosa.agent.policy.RandomSideboard.MAX_SWAPS
                + " swaps per game from the 75)");
        }
        if (magicdosa.agent.policy.RandomSideboard.MODE == magicdosa.agent.policy.RandomSideboard.Mode.MODEL) {
            // docs/sideboard-learning.md: the match module's matchup model; refused (thrown) when it is missing or does
            // not fit, never a silent fall back to random or none
            var sm = magicdosa.agent.model.SideboardModel.get();
            System.out.println("agent-core: sideboarding by the matchup model " + sm.metadata().get("model_name")
                + " (exploring " + magicdosa.agent.policy.RandomSideboard.EXPLORE + " of plans at random, up to "
                + magicdosa.agent.policy.RandomSideboard.MAX_SWAPS + " swaps)");
        }
        if (magicdosa.agent.shadow.SideboardStart.on()) {
            // the game-start term (mulligan table's way) is part of the model mode and needs the value network
            if (magicdosa.agent.policy.RandomSideboard.MODE != magicdosa.agent.policy.RandomSideboard.Mode.MODEL
                    || magicdosa.agent.model.LeafNetwork.get() == null) {
                throw new IllegalArgumentException("-Dmagicdosa.sideboard.pregame needs -Dmagicdosa.sideboard=model and a"
                    + " leaf model (-Dmagicdosa.search.leafModel)");
            }
            System.out.println("agent-core: sideboarding adds the game-start term (" + magicdosa.agent.shadow.SideboardStart.HANDS
                + " hands per card and side, weight " + magicdosa.agent.shadow.SideboardStart.WEIGHT + ")");
        }
        if (magicdosa.agent.search.MatchValue.ON) {
            // docs/match-value.md: match value at the leaves needs a leaf model with the match-result head; never a
            // silent fall back to game value
            magicdosa.agent.model.Evaluator net = magicdosa.agent.model.LeafNetwork.get();
            if (search == null || net == null || !net.hasMatchValue()) {
                throw new IllegalArgumentException("-Dmagicdosa.search.leafValue=match needs --policy search and a leaf model"
                    + " with the match-result head (-Dmagicdosa.search.leafModel=<model.onnx> exporting match_value)");
            }
            System.out.println("agent-core: search leaves valued by match value (docs/match-value.md)");
        }
        if (magicdosa.agent.search.BudgetRandomization.SETTING != null) {
            // self-play only (2026-11-30 directive item 3); the league loop refuses it on gates and benchmarks
            System.out.println("agent-core: " + magicdosa.agent.search.BudgetRandomization.SETTING.describe()
                + " (reduced-budget decisions train the value only)");
        }
        Agent agent = new Agent(policy, shardDir == null ? null : new magicdosa.agent.encoder.ShardWriter(
            new magicdosa.agent.encoder.Encoder(magicdosa.agent.encoder.Vocab.load()), shardDir,
            magicdosa.agent.encoder.ShardWriter.NO_MODEL, policy.modelVersion()),
            shadowKeys, search);
        AgentCoreServer server = AgentCoreServer.start(port, agent);
        System.out.println("agent-core: protocol " + Versions.PROTOCOL + ", encoder " + ENCODER_VERSION + ", model "
            + policy.modelVersion());
        Timing.started(); // measurement only
        System.out.println("agent-core listening on port " + server.port());
        System.out.flush();
        if (untilStdinCloses) {
            while (System.in.read() >= 0) {
                // wait for the harness to close the pipe
            }
            server.shutdown();
            System.out.println("agent-core: " + agent.summary());
            System.exit(0);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("agent-core: " + agent.summary())));
        server.awaitTermination();
    }
}
