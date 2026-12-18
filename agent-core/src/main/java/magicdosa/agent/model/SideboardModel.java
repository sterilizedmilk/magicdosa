package magicdosa.agent.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import magicdosa.agent.encoder.Vocab;
import magicdosa.protocol.v1.CardCount;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The match module's matchup model (docs/sideboard-learning.md; design 학습·평가 "결정 모듈 구조", the match module), an
 * ONNX file exported by python {@code magicdosa.sideboard_model}: P(win the game) and P(win the match) for a seat about to
 * play game 2 or 3 with a given 60.
 *
 * <p>Inputs, all counts per vocabulary card index (agent-core's {@link Vocab}, the same table the play network uses):
 * {@code my_in} and {@code my_out} (the 60 minus the registered main: copies put in, and copies taken out as positive
 * counts; the model gives every card an effect put in and another taken out), {@code my_main}, {@code opp_main}
 * (registered mains), and
 * {@code context} = game 2, game 3, my games won, the opponent's games won, on the play (1 / 0, 0.5 not known yet).
 * Outputs {@code game_value}, {@code match_value} [batch]. The metadata must name this model kind, {@link #VERSION} and
 * this agent-core's vocabulary version and card table size; anything else is refused at load (no silent fallback).
 *
 * <p>Loaded once per JVM from {@code -Dmagicdosa.sideboard.model=<file.onnx>}; {@code -Dmagicdosa.sideboard=model} without
 * it refuses to start (AgentCore).
 */
public final class SideboardModel implements AutoCloseable {
    /** Model structure version; python versions.SIDEBOARD_MODEL_VERSION. */
    public static final int VERSION = 2;
    public static final String KIND = "sideboard-match";
    public static final List<String> INPUTS = List.of("my_in", "my_out", "my_main", "opp_main", "context");
    public static final int CONTEXT = 5;

    private static SideboardModel loaded;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final Vocab vocab;
    private final int cards;
    private final Map<String, String> metadata;

    public SideboardModel(Path file, Vocab vocab) {
        this.vocab = vocab;
        this.cards = vocab.size(Vocab.Kind.CARD);
        try {
            OrtNative.prepare(); // one fixed native folder, not a temporary folder per JVM (docs/inference.md)
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setIntraOpNumThreads(1);
            o.setInterOpNumThreads(1);
            o.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            session = env.createSession(file.toString(), o);
            metadata = Map.copyOf(session.getMetadata().getCustomMetadata());
        } catch (OrtException e) {
            throw new IllegalArgumentException("cannot load sideboard model " + file + ": " + e.getMessage(), e);
        }
        try {
            check(metadata, vocab.version(), cards);
            if (!List.copyOf(session.getInputNames()).equals(INPUTS)) {
                throw new OnnxEvaluator.ModelMismatch("sideboard model inputs " + session.getInputNames() + ", expected " + INPUTS);
            }
            if (!session.getOutputNames().containsAll(List.of("game_value", "match_value"))) {
                throw new OnnxEvaluator.ModelMismatch("sideboard model outputs " + session.getOutputNames()
                    + ", expected game_value, match_value");
            }
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    /** Refuses a model of another kind, structure version, vocabulary version or card table size. */
    static void check(Map<String, String> meta, int vocabVersion, int cards) {
        String[][] want = {{"model_kind", KIND}, {"sideboard_model_version", String.valueOf(VERSION)},
            {"vocab_version", String.valueOf(vocabVersion)}, {"card_count", String.valueOf(cards)}};
        for (String[] w : want) {
            if (!w[1].equals(meta.get(w[0]))) {
                throw new OnnxEvaluator.ModelMismatch("sideboard model " + w[0] + "=" + meta.get(w[0]) + ", this agent-core needs " + w[1]);
            }
        }
    }

    /** The model named by -Dmagicdosa.sideboard.model; refuses (throws) when it is unset or does not fit. */
    public static synchronized SideboardModel get() {
        if (loaded == null) {
            String path = System.getProperty("magicdosa.sideboard.model", "");
            if (path.isEmpty()) {
                throw new IllegalArgumentException("-Dmagicdosa.sideboard=model needs -Dmagicdosa.sideboard.model=<file.onnx>"
                    + " (python -m magicdosa.sideboard_model train)");
            }
            try {
                loaded = new SideboardModel(Path.of(path), Vocab.load());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return loaded;
    }

    /** The model's metadata (model_name and versions). */
    public Map<String, String> metadata() {
        return metadata;
    }

    /** Counts per vocabulary card index; an oracle_id outside the vocabulary is refused (it would be scored as OOV). */
    public float[] counts(Map<String, Integer> deck) {
        float[] v = new float[cards];
        deck.forEach((oracle, n) -> {
            int i = vocab.card(oracle);
            if (i < 3) { // 0 padding, 1 hidden, 2 not in the vocabulary
                throw new IllegalArgumentException("sideboard model: card " + oracle + " is not in the vocabulary");
            }
            v[i] += n;
        });
        return v;
    }

    public static Map<String, Integer> map(List<CardCount> counts) {
        Map<String, Integer> m = new HashMap<>();
        counts.forEach(c -> m.merge(c.getOracleId(), c.getCount(), Integer::sum));
        return m;
    }

    /**
     * P(win the match) for each 60 in {@code plays} against the opponent's registered main, with {@code context} as
     * described above.
     */
    public float[] matchValues(Map<String, Integer> myMain, List<Map<String, Integer>> plays, Map<String, Integer> oppMain,
                               float[] context) {
        if (context.length != CONTEXT) {
            throw new IllegalArgumentException("sideboard model context has " + CONTEXT + " values");
        }
        int b = plays.size();
        float[] main = counts(myMain);
        float[] opp = counts(oppMain);
        float[][] ins = new float[b][], outs = new float[b][], mains = new float[b][], opps = new float[b][],
            ctx = new float[b][];
        for (int i = 0; i < b; i++) {
            float[] p = counts(plays.get(i));
            ins[i] = new float[cards];
            outs[i] = new float[cards];
            for (int j = 0; j < cards; j++) {
                float d = p[j] - main[j];
                ins[i][j] = Math.max(d, 0);
                outs[i][j] = Math.max(-d, 0);
            }
            mains[i] = main;
            opps[i] = opp;
            ctx[i] = context;
        }
        Map<String, OnnxTensor> in = new HashMap<>();
        try {
            in.put("my_in", OnnxTensor.createTensor(env, ins));
            in.put("my_out", OnnxTensor.createTensor(env, outs));
            in.put("my_main", OnnxTensor.createTensor(env, mains));
            in.put("opp_main", OnnxTensor.createTensor(env, opps));
            in.put("context", OnnxTensor.createTensor(env, ctx));
            try (OrtSession.Result r = session.run(in)) {
                return ((float[]) r.get("match_value").orElseThrow().getValue()).clone();
            }
        } catch (OrtException e) {
            throw new IllegalStateException("sideboard model: " + e.getMessage(), e);
        } finally {
            in.values().forEach(OnnxTensor::close);
        }
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (OrtException e) {
            // closing only
        }
    }
}
