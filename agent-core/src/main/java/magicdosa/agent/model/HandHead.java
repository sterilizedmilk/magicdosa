package magicdosa.agent.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import magicdosa.agent.encoder.Encoder;
import magicdosa.agent.encoder.HandPrior;
import magicdosa.agent.encoder.Vocab;
import magicdosa.protocol.v1.DecisionRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The opponent-hand head as its own ONNX file (Python {@code magicdosa.export --opp-hand}; docs/hand-belief.md): the
 * play network's observation encoder and the head, P(a copy of the name is in the opponent's hidden hand) per name of
 * {@link HandPrior}. The play model's own contract is unchanged. Run once per search, at the root. The input is the
 * root request's observation: a request carries no privileged block, and the graph has no such input.
 */
public final class HandHead implements HandModel {
    /** The inputs: the play contract's without the decision type and the candidates. */
    static final List<String> INPUTS = OnnxEvaluator.INPUTS.stream()
        .filter(s -> !s.startsWith("cand_") && !s.equals("decision_type")).toList();
    static final String OUTPUT = "opp_hand_logits";
    static final String KIND = "opp_hand";

    private static HandModel loaded;
    private static boolean tried;
    private static String fileName = "";
    private static String sha256 = "";

    private final OrtEnvironment env;
    private final OrtSession session;
    private final Encoder encoder;

    public HandHead(Path model, Encoder encoder) {
        this.encoder = encoder;
        try {
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setIntraOpNumThreads(1); // as the play network: one thread keeps answers fixed
            o.setInterOpNumThreads(1);
            o.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            session = env.createSession(model.toString(), o);
        } catch (OrtException e) {
            throw new IllegalArgumentException("cannot load hand model " + model + ": " + e.getMessage(), e);
        }
        try {
            Map<String, String> meta = session.getMetadata().getCustomMetadata();
            if (!KIND.equals(meta.get("kind"))) {
                throw new OnnxEvaluator.ModelMismatch("not a hand model (metadata kind " + meta.get("kind") + ")");
            }
            OnnxEvaluator.check(meta, encoder.vocab(), INPUTS);
            if (!List.copyOf(session.getInputNames()).equals(INPUTS) || !session.getOutputNames().contains(OUTPUT)) {
                throw new OnnxEvaluator.ModelMismatch("hand model inputs " + session.getInputNames() + ", outputs "
                    + session.getOutputNames());
            }
        } catch (OrtException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public Answer hand(DecisionRequest request, List<Integer> candidates) {
        HandPrior.Prior prior = HandPrior.of(request.getObservation(), request.getSeat(), encoder.vocab());
        if (prior.names().isEmpty() || prior.hidden() == 0) {
            return new Answer(prior, new double[0]);
        }
        NetworkInput x = OnnxEvaluator.input(encoder, request, candidates, List.of());
        Map<String, OnnxTensor> in = new HashMap<>();
        float[] logits;
        try {
            OnnxEvaluator.observation(env, x, in);
            try (OrtSession.Result r = session.run(in)) {
                logits = ((float[][]) r.get(OUTPUT).orElseThrow().getValue())[0];
            }
        } catch (OrtException e) {
            throw new IllegalStateException("hand inference failed: " + e.getMessage(), e);
        } finally {
            in.values().forEach(OnnxTensor::close);
        }
        // the encoder writes the prior's names as deck tokens in the prior's order
        double[] p = new double[prior.names().size()];
        int k = 0;
        for (int i = 0; i < x.deckGroup.length; i++) {
            if (x.deckGroup[i] == Encoder.OPP_HAND_PRIOR) {
                if (k >= p.length || x.deckCard[i] != prior.names().get(k).card()) {
                    throw new IllegalStateException("hand prior tokens differ from the prior's names at " + k);
                }
                p[k++] = 1 / (1 + Math.exp(-logits[i]));
            }
        }
        if (k != p.length) {
            throw new IllegalStateException(k + " hand prior tokens for " + p.length + " names");
        }
        return new Answer(prior, p);
    }

    /** The model of {@code -Dmagicdosa.search.handBelief=<file.onnx>}, null when unset. One that does not fit is refused. */
    public static synchronized HandModel get() {
        if (!tried) {
            tried = true;
            String path = System.getProperty("magicdosa.search.handBelief", "");
            if (!path.isEmpty()) {
                try {
                    loaded = new HandHead(Path.of(path), new Encoder(Vocab.load()));
                    fileName = Path.of(path).getFileName().toString();
                    sha256 = LeafNetwork.sha256(Path.of(path)).substring(0, 16);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        return loaded;
    }

    /** Tests and measurement: this model in place of the property's (null: none). */
    public static synchronized void use(HandModel model, String name, String sha) {
        tried = true;
        loaded = model;
        fileName = model == null ? "" : name;
        sha256 = model == null ? "" : sha;
    }

    /** The loaded model's file name, empty without one (SearchRun.hand_model). */
    public static synchronized String fileName() {
        return fileName;
    }

    /** The first 16 hex digits of its SHA-256, empty without one. */
    public static synchronized String sha256() {
        return sha256;
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (OrtException e) {
            // closing: nothing left to do
        }
    }
}
