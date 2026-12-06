package magicdosa.agent.model;

import magicdosa.agent.tools.LogText;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.LogRecord;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Diagnostic (2026-12-07, gen0 step 5c-1): the exact network inputs of a game's pregame requests, as the shards encode
 * the recorded request ("request") and as PregameValue values a start position (the "header" it builds: the request as
 * a MULLIGAN with plain keep / mulligan candidates). One JSON object per line, for a comparison with the shard rows.
 *
 * <pre>PregameInputDump &lt;out.jsonl&gt; &lt;log.pb.gz&gt;...   (-Dmagicdosa.search.leafModel=&lt;model.onnx&gt;)</pre>
 */
public final class PregameInputDump {
    private PregameInputDump() {
    }

    public static void main(String[] args) throws Exception {
        OnnxEvaluator net = (OnnxEvaluator) LeafNetwork.get();
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(Path.of(args[0]), StandardCharsets.UTF_8))) {
            for (int i = 1; i < args.length; i++) {
                Path log = Path.of(args[i]);
                String game = log.getFileName().toString().replaceFirst("\\.pb\\.gz$", "");
                for (LogRecord r : LogText.read(log)) {
                    if (!r.hasDecision()) {
                        continue;
                    }
                    DecisionRecord d = r.getDecision();
                    DecisionRequest q = d.getRequest();
                    if (q.getType() != DecisionType.DECISION_TYPE_MULLIGAN && q.getType() != DecisionType.DECISION_TYPE_PLAY_OR_DRAW) {
                        continue;
                    }
                    DecisionRequest header = DecisionRequest.newBuilder(q).setType(DecisionType.DECISION_TYPE_MULLIGAN)
                        .clearCandidates().addCandidates(Candidate.newBuilder().setKeep(true))
                        .addCandidates(Candidate.newBuilder().setKeep(false))
                        .setConstraints(magicdosa.protocol.v1.SelectionConstraints.newBuilder().setMin(1).setMax(1))
                        .build();
                    w.println(json(game, q, "request", net, q));
                    w.println(json(game, q, "header", net, header));
                }
            }
        }
    }

    private static String json(String game, DecisionRequest q, String variant, OnnxEvaluator net, DecisionRequest x) {
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i < x.getCandidatesCount(); i++) {
            all.add(i);
        }
        NetworkInput in = net.input(x, all, List.of());
        double v = net.evaluate(in).value();
        return "{\"game\":\"" + game + "\",\"seat\":" + q.getSeat() + ",\"decision\":" + q.getDecisionId()
            + ",\"type\":" + q.getTypeValue() + ",\"variant\":\"" + variant + "\",\"value\":" + v
            + ",\"global\":" + Arrays.toString(in.global) + ",\"token_kind\":" + Arrays.toString(in.tokenKind)
            + ",\"token_card\":" + Arrays.toString(in.tokenCard) + ",\"token_key\":" + Arrays.toString(in.tokenKey)
            + ",\"token_feat\":" + Arrays.toString(in.tokenFeat) + ",\"attr_token\":" + Arrays.toString(in.attrToken)
            + ",\"attr_string\":" + Arrays.toString(in.attrString) + ",\"attr_value\":" + Arrays.toString(in.attrValue)
            + ",\"rel_src\":" + Arrays.toString(in.relSrc) + ",\"rel_kind\":" + Arrays.toString(in.relKind)
            + ",\"deck_card\":" + Arrays.toString(in.deckCard) + ",\"deck_count\":" + Arrays.toString(in.deckCount)
            + ",\"deck_group\":" + Arrays.toString(in.deckGroup) + "}";
    }
}
