package magicdosa.agent.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import magicdosa.agent.search.StopFeatures;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * The stop net (docs/stop-net.md): a small model beside the play network that a simulation asks, at each request after it
 * left the tree, how much the value would still change if the turn were played to its end. Below the threshold the
 * simulation is valued there; else the policy head plays on. Off by default
 * ({@code -Dmagicdosa.search.stopNet=<file.onnx>}; {@code magicdosa.search.stopNetThreshold} overrides the model's own
 * threshold). It reads the state and the search's own numbers, never the time.
 */
public final class StopNet implements Stopper {
    static final String KIND = "stop";

    private static Stopper loaded;
    private static boolean tried;
    private static String fileName = "";
    private static String sha256 = "";

    private final OrtEnvironment env;
    private final OrtSession session;
    private final double threshold;

    public StopNet(Path model) {
        try {
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setIntraOpNumThreads(1); // as the play network: one thread keeps answers fixed
            o.setInterOpNumThreads(1);
            o.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            session = env.createSession(model.toString(), o);
            Map<String, String> meta = session.getMetadata().getCustomMetadata();
            if (!KIND.equals(meta.get("kind"))) {
                throw new OnnxEvaluator.ModelMismatch("not a stop net (metadata kind " + meta.get("kind") + ")");
            }
            if (!String.join(",", StopFeatures.NAMES).equals(meta.get("features"))) {
                throw new OnnxEvaluator.ModelMismatch("stop net trained on other features: " + meta.get("features"));
            }
            String set = System.getProperty("magicdosa.search.stopNetThreshold", "");
            threshold = Double.parseDouble(set.isEmpty() ? meta.get("threshold") : set);
        } catch (OrtException e) {
            throw new IllegalArgumentException("cannot load stop net " + model + ": " + e.getMessage(), e);
        }
    }

    @Override
    public double change(float[] features) {
        try (OnnxTensor x = OnnxTensor.createTensor(env, new float[][] {features});
             OrtSession.Result r = session.run(Map.of("features", x))) {
            return ((float[]) r.get("change").orElseThrow().getValue())[0];
        } catch (OrtException e) {
            throw new IllegalStateException("stop net inference failed: " + e.getMessage(), e);
        }
    }

    @Override
    public double threshold() {
        return threshold;
    }

    /** The model the property names, null when unset. One that does not fit is refused (thrown). */
    public static synchronized Stopper get() {
        if (!tried) {
            tried = true;
            String path = System.getProperty("magicdosa.search.stopNet", "");
            if (!path.isEmpty()) {
                try {
                    loaded = new StopNet(Path.of(path));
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
    public static synchronized void use(Stopper model, String name, String sha) {
        tried = true;
        loaded = model;
        fileName = model == null ? "" : name;
        sha256 = model == null ? "" : sha;
    }

    /** The loaded model's file name, empty without one (SearchRun.stop_model). */
    public static synchronized String fileName() {
        return fileName;
    }

    /** The first 16 hex digits of its SHA-256, empty without one. */
    public static synchronized String sha256() {
        return sha256;
    }
}
