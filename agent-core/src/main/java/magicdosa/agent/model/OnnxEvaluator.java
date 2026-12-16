package magicdosa.agent.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import magicdosa.agent.AgentCore;
import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.Vocab;
import magicdosa.protocol.v1.DecisionRequest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The play network run by ONNX Runtime on the CPU (design: 학습·평가 "추론 위치"; the contract is
 * docs/python-training.md "ONNX contract"). The model's metadata must name agent-core's own model structure, encoder
 * and vocabulary versions, and the encoder's feature names; any difference refuses the model (CLAUDE.md: versions).
 * One request at a time (batch 1), one thread, so the same request always gives the same answer.
 */
public final class OnnxEvaluator implements Evaluator {
    /** Model inputs in the contract's order (Python {@code shards.MODEL_INPUTS}). */
    public static final List<String> INPUTS = List.of("global", "token_kind", "token_card", "token_key", "token_feat",
        "token_mask", "attr_token", "attr_string", "attr_value", "attr_mask", "rel_src", "rel_dst", "rel_kind", "rel_mask", "deck_card", "deck_count", "deck_group", "deck_mask", "deck_feat",
        "decision_type", "cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key", "cand_string", "cand_feat",
        "cand_mask");

    /** Thrown when a model does not fit this agent-core. */
    public static final class ModelMismatch extends RuntimeException {
        ModelMismatch(String why) {
            super(why);
        }
    }

    private final OrtEnvironment env;
    private final OrtSession session;
    private final Encoder encoder;
    private final Map<String, String> metadata;
    /** Whether the model exports {@code match_value} (model 5, a network trained with the match-result head). */
    private final boolean matchOutput;

    public OnnxEvaluator(Path model, Encoder encoder) {
        this.encoder = encoder;
        try {
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setIntraOpNumThreads(1); // parallelism is by process (2026-11-11), and one thread keeps answers fixed
            o.setInterOpNumThreads(1);
            o.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            session = env.createSession(model.toString(), o);
            metadata = Map.copyOf(session.getMetadata().getCustomMetadata());
        } catch (OrtException e) {
            throw new IllegalArgumentException("cannot load model " + model + ": " + e.getMessage(), e);
        }
        try {
            check(metadata, encoder.vocab());
            if (!List.copyOf(session.getInputNames()).equals(INPUTS)) {
                throw new ModelMismatch("model inputs " + session.getInputNames() + ", expected " + INPUTS);
            }
            if (!session.getOutputNames().containsAll(List.of("policy_logits", "value"))) {
                throw new ModelMismatch("model outputs " + session.getOutputNames() + ", expected policy_logits, value");
            }
            matchOutput = session.getOutputNames().contains(MATCH_OUTPUT);
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    /** Refuses metadata whose model structure, encoder, vocabulary or feature names differ from this agent-core's. */
    static void check(Map<String, String> meta, Vocab vocab) {
        check(meta, vocab, INPUTS);
    }

    /** {@link #check(Map, Vocab)} of a model with these inputs. */
    static void check(Map<String, String> meta, Vocab vocab, List<String> inputs) {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("model_version", String.valueOf(AgentCore.MODEL_VERSION));
        expected.put("encoder_version", String.valueOf(AgentCore.ENCODER_VERSION));
        expected.put("vocab_version", String.valueOf(vocab.version()));
        expected.put("inputs", String.join(",", inputs));
        // feature names are optional in the metadata; when present they must be the encoder's
        Map<String, String> features = new java.util.LinkedHashMap<>(); // in this order in a refusal's text
        features.put("global_features", String.join(",", Encoder.GLOBAL));
        features.put("token_features", String.join(",", Encoder.TOKEN));
        features.put("candidate_features", String.join(",", Encoder.CANDIDATE));
        features.put("deck_features", String.join(",", Encoder.DECK));
        List<String> wrong = new ArrayList<>();
        expected.forEach((k, v) -> {
            if (!v.equals(meta.get(k))) {
                wrong.add(k + " " + meta.get(k) + " (agent-core " + v + ")");
            }
        });
        features.forEach((k, v) -> {
            if (meta.containsKey(k) && !v.equals(meta.get(k))) {
                wrong.add(k + " differ");
            }
        });
        if (!wrong.isEmpty()) {
            throw new ModelMismatch("model refused: " + String.join(", ", wrong));
        }
    }

    /** The model's metadata (versions, model name). */
    public Map<String, String> metadata() {
        return metadata;
    }

    /** The trained instance's name ({@code model_name}, e.g. "gen0-run1"). */
    public String modelName() {
        return metadata.getOrDefault("model_name", "");
    }

    @Override
    public Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
        return evaluate(input(request, candidates, chosen));
    }

    /** The exact tensors' contents {@link #evaluate(DecisionRequest, List, List)} feeds the model for this step. */
    @Override
    public NetworkInput input(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
        return input(encoder, request, candidates, chosen);
    }

    static NetworkInput input(Encoder encoder, DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
        // a request has no privileged block (Q11: it is a separate log record), and the graph has no privileged input
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("a step without candidates");
        }
        Encoder.Encoded e = encoder.encode(request);
        Encoder.Step st = Encoder.step(e, candidates, chosen); // as the shards flag them (ShardWriter)
        if (e.global().length != Encoder.GLOBAL.size()) {
            throw new IllegalStateException("global width " + e.global().length);
        }
        return new NetworkInput(e.global(), e.tokenKind(), e.tokenCard(), e.tokenKey(), st.tokenFeat(), e.attrToken(),
            e.attrString(), e.attrValue(), e.relSrc(), e.relDst(), e.relKind(), e.deckCard(), e.deckCount(), e.deckGroup(),
            e.deckFeat(), request.getTypeValue(), candidates.size(), st.candKind(), st.candRef0(), st.candRef1(), st.candCard(),
            st.candKey(), st.candString(), st.candFeat());
    }

    /** The model's answer to {@code x}: the same input always gives the same answer (one thread, batch 1). */
    @Override
    public Evaluation evaluate(NetworkInput x) {
        float[] logits;
        float value;
        double match = Double.NaN;
        Map<String, OnnxTensor> in = new HashMap<>();
        try {
            observation(env, x, in);
            in.put("decision_type", OnnxTensor.createTensor(env, new long[] {x.decisionType}));
            in.put("cand_kind", longs(env, x.candKind, 0));
            in.put("cand_ref0", longs(env, x.candRef0, -1));
            in.put("cand_ref1", longs(env, x.candRef1, -1));
            in.put("cand_card", longs(env, x.candCard, 0));
            in.put("cand_key", longs(env, x.candKey, 0));
            in.put("cand_string", longs(env, x.candString, 0));
            in.put("cand_feat", OnnxTensor.createTensor(env, new float[][][] {rows(x.candFeat, x.candidates, Encoder.CANDIDATE.size())}));
            in.put("cand_mask", mask(env, x.candidates));
            try (OrtSession.Result r = session.run(in)) {
                logits = ((float[][]) value(r, "policy_logits"))[0];
                value = ((float[]) value(r, "value"))[0];
                if (matchOutput) {
                    match = ((float[]) value(r, MATCH_OUTPUT))[0];
                }
            }
        } catch (OrtException ex) {
            throw new IllegalStateException("inference failed: " + ex.getMessage(), ex);
        } finally {
            in.values().forEach(OnnxTensor::close);
        }
        if (logits.length != x.candidates) {
            throw new IllegalStateException("policy over " + logits.length + " candidates, the step has " + x.candidates);
        }
        return new Evaluation(softmax(logits), Math.min(1, Math.max(0, value)), clamp(match));
    }

    /** The observation's tensors (every input but the decision type and the candidates) of {@code x}, batch 1. */
    static void observation(OrtEnvironment env, NetworkInput x, Map<String, OnnxTensor> in) throws OrtException {
        int tw = Encoder.TOKEN.size();
        int tokens = x.tokenKind.length;
        in.put("global", OnnxTensor.createTensor(env, new float[][] {x.global}));
        in.put("token_kind", longs(env, x.tokenKind, 0));
        in.put("token_card", longs(env, x.tokenCard, 0));
        in.put("token_key", longs(env, x.tokenKey, 0));
        in.put("token_feat", OnnxTensor.createTensor(env, new float[][][] {rows(x.tokenFeat, Math.max(tokens, 1), tw)}));
        in.put("token_mask", mask(env, tokens));
        in.put("attr_token", longs(env, x.attrToken, -1));
        in.put("attr_string", longs(env, x.attrString, 0));
        in.put("attr_value", OnnxTensor.createTensor(env, new float[][] {x.attrValue.length == 0 ? new float[1] : x.attrValue}));
        in.put("attr_mask", mask(env, x.attrToken.length));
        in.put("rel_src", longs(env, x.relSrc, -1));
        in.put("rel_dst", longs(env, x.relDst, -1));
        in.put("rel_kind", longs(env, x.relKind, 0));
        in.put("rel_mask", mask(env, x.relSrc.length));
        in.put("deck_card", longs(env, x.deckCard, 0));
        in.put("deck_count", longs(env, x.deckCount, 0));
        in.put("deck_group", longs(env, x.deckGroup, 0));
        in.put("deck_mask", mask(env, x.deckCard.length));
        in.put("deck_feat", OnnxTensor.createTensor(env, new float[][][] {rows(x.deckFeat, Math.max(x.deckCard.length, 1),
            Encoder.DECK.size())}));
    }

    /** The {@code match_value} output's name (model 5, docs/match-value.md). */
    public static final String MATCH_OUTPUT = "match_value";

    @Override
    public boolean hasMatchValue() {
        return matchOutput;
    }

    private static double clamp(double v) {
        return Double.isNaN(v) ? v : Math.min(1, Math.max(0, v));
    }

    /**
     * The model's answers to {@code xs} as one batch (2026-12-07, the mulligan values): every list padded to the batch's
     * longest with masked slots, as the training batches are. The same batch always gives the same answers (one thread).
     */
    @Override
    public List<Evaluation> evaluateBatch(List<NetworkInput> xs) {
        int b = xs.size();
        if (b == 0) {
            return List.of();
        }
        int tw = Encoder.TOKEN.size(), cw = Encoder.CANDIDATE.size();
        int tokens = 1, attrs = 1, rels = 1, deck = 1, cands = 1;
        for (NetworkInput x : xs) {
            tokens = Math.max(tokens, x.tokenKind.length);
            attrs = Math.max(attrs, x.attrToken.length);
            rels = Math.max(rels, x.relSrc.length);
            deck = Math.max(deck, x.deckCard.length);
            cands = Math.max(cands, x.candidates);
        }
        float[][] global = new float[b][];
        float[][][] tokenFeat = new float[b][][];
        float[][] attrValue = new float[b][attrs];
        float[][][] candFeat = new float[b][][];
        long[] type = new long[b];
        for (int i = 0; i < b; i++) {
            NetworkInput x = xs.get(i);
            global[i] = x.global;
            tokenFeat[i] = rows(x.tokenFeat, tokens, tw);
            System.arraycopy(x.attrValue, 0, attrValue[i], 0, x.attrValue.length);
            candFeat[i] = rows(x.candFeat, cands, cw);
            type[i] = x.decisionType;
        }
        Map<String, OnnxTensor> in = new HashMap<>();
        float[][] logits;
        float[] value;
        float[] match = null;
        try {
            in.put("global", OnnxTensor.createTensor(env, global));
            in.put("token_kind", longs(xs, x -> x.tokenKind, tokens, 0));
            in.put("token_card", longs(xs, x -> x.tokenCard, tokens, 0));
            in.put("token_key", longs(xs, x -> x.tokenKey, tokens, 0));
            in.put("token_feat", OnnxTensor.createTensor(env, tokenFeat));
            in.put("token_mask", masks(xs, x -> x.tokenKind.length, tokens));
            in.put("attr_token", longs(xs, x -> x.attrToken, attrs, -1));
            in.put("attr_string", longs(xs, x -> x.attrString, attrs, 0));
            in.put("attr_value", OnnxTensor.createTensor(env, attrValue));
            in.put("attr_mask", masks(xs, x -> x.attrToken.length, attrs));
            in.put("rel_src", longs(xs, x -> x.relSrc, rels, -1));
            in.put("rel_dst", longs(xs, x -> x.relDst, rels, -1));
            in.put("rel_kind", longs(xs, x -> x.relKind, rels, 0));
            in.put("rel_mask", masks(xs, x -> x.relSrc.length, rels));
            in.put("deck_card", longs(xs, x -> x.deckCard, deck, 0));
            in.put("deck_count", longs(xs, x -> x.deckCount, deck, 0));
            in.put("deck_group", longs(xs, x -> x.deckGroup, deck, 0));
            in.put("deck_mask", masks(xs, x -> x.deckCard.length, deck));
            float[][][] deckFeat = new float[b][][];
            for (int i = 0; i < b; i++) {
                deckFeat[i] = rows(xs.get(i).deckFeat, deck, Encoder.DECK.size());
            }
            in.put("deck_feat", OnnxTensor.createTensor(env, deckFeat));
            in.put("decision_type", OnnxTensor.createTensor(env, type));
            in.put("cand_kind", longs(xs, x -> x.candKind, cands, 0));
            in.put("cand_ref0", longs(xs, x -> x.candRef0, cands, -1));
            in.put("cand_ref1", longs(xs, x -> x.candRef1, cands, -1));
            in.put("cand_card", longs(xs, x -> x.candCard, cands, 0));
            in.put("cand_key", longs(xs, x -> x.candKey, cands, 0));
            in.put("cand_string", longs(xs, x -> x.candString, cands, 0));
            in.put("cand_feat", OnnxTensor.createTensor(env, candFeat));
            in.put("cand_mask", masks(xs, x -> x.candidates, cands));
            try (OrtSession.Result r = session.run(in)) {
                logits = (float[][]) value(r, "policy_logits");
                value = (float[]) value(r, "value");
                if (matchOutput) {
                    match = (float[]) value(r, MATCH_OUTPUT);
                }
            }
        } catch (OrtException ex) {
            throw new IllegalStateException("inference failed: " + ex.getMessage(), ex);
        } finally {
            in.values().forEach(OnnxTensor::close);
        }
        List<Evaluation> out = new ArrayList<>(b);
        for (int i = 0; i < b; i++) {
            float[] l = java.util.Arrays.copyOf(logits[i], xs.get(i).candidates);
            out.add(new Evaluation(softmax(l), Math.min(1, Math.max(0, value[i])), match == null ? Double.NaN : clamp(match[i])));
        }
        return out;
    }

    /** [B, width] int64 of one list per input, padded with {@code fill} (masked slots). */
    private OnnxTensor longs(List<NetworkInput> xs, java.util.function.Function<NetworkInput, int[]> f, int width, long fill)
            throws OrtException {
        long[][] out = new long[xs.size()][width];
        for (int i = 0; i < xs.size(); i++) {
            int[] a = f.apply(xs.get(i));
            java.util.Arrays.fill(out[i], fill);
            for (int j = 0; j < a.length; j++) {
                out[i][j] = a[j];
            }
        }
        return OnnxTensor.createTensor(env, out);
    }

    private OnnxTensor masks(List<NetworkInput> xs, java.util.function.ToIntFunction<NetworkInput> n, int width)
            throws OrtException {
        boolean[][] out = new boolean[xs.size()][width];
        for (int i = 0; i < xs.size(); i++) {
            java.util.Arrays.fill(out[i], 0, n.applyAsInt(xs.get(i)), true);
        }
        return OnnxTensor.createTensor(env, out);
    }

    private static Object value(OrtSession.Result r, String name) throws OrtException {
        OnnxValue v = r.get(name).orElseThrow(() -> new IllegalStateException("no output " + name));
        return v.getValue();
    }

    /** [1, max(n, 1)] int64; an empty list is one masked slot holding {@code fill}. */
    private static OnnxTensor longs(OrtEnvironment env, int[] a, long fill) throws OrtException {
        long[] out = new long[Math.max(a.length, 1)];
        if (a.length == 0) {
            out[0] = fill;
        }
        for (int i = 0; i < a.length; i++) {
            out[i] = a[i];
        }
        return OnnxTensor.createTensor(env, new long[][] {out});
    }

    private static OnnxTensor mask(OrtEnvironment env, int n) throws OrtException {
        boolean[] out = new boolean[Math.max(n, 1)];
        java.util.Arrays.fill(out, 0, n, true);
        return OnnxTensor.createTensor(env, new boolean[][] {out});
    }

    /** A flat row-major array as {@code n} rows of {@code width} (zero rows beyond the data: padding). */
    private static float[][] rows(float[] flat, int n, int width) {
        float[][] out = new float[n][width];
        for (int i = 0; i * width < flat.length && i < n; i++) {
            System.arraycopy(flat, i * width, out[i], 0, width);
        }
        return out;
    }

    static float[] softmax(float[] logits) {
        float max = Float.NEGATIVE_INFINITY;
        for (float l : logits) {
            max = Math.max(max, l);
        }
        double sum = 0;
        double[] ex = new double[logits.length];
        for (int i = 0; i < logits.length; i++) {
            ex[i] = Math.exp(logits[i] - max);
            sum += ex[i];
        }
        float[] out = new float[logits.length];
        for (int i = 0; i < logits.length; i++) {
            out[i] = (float) (ex[i] / sum);
        }
        return out;
    }

    @Override
    public void close() {
        try {
            if (session != null) {
                session.close();
            }
        } catch (OrtException e) {
            // closing: nothing left to do
        }
    }
}
