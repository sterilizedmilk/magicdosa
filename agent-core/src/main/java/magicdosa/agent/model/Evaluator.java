package magicdosa.agent.model;

import magicdosa.protocol.v1.DecisionRequest;

import java.util.List;

/**
 * A network's answer to one decision step (design: 학습·평가 "추론 위치"): policy priors over the step's candidates and
 * the value of the deciding seat. Only the observation in the request is read (an inference-mode model has no
 * privileged input).
 */
public interface Evaluator extends AutoCloseable {

    /**
     * @param priors     softmax of the policy logits, parallel to {@code candidates}
     * @param value      P(win) of the request's deciding seat, in [0, 1]
     * @param matchValue P(the deciding seat wins the Bo3 match) of the match-result head (model 5,
     *                   docs/match-value.md), in [0, 1]; NaN when the model has no such head
     * @param state      the network's summary of the observation, for the stop net (docs/stop-net.md); null unless the
     *                   model file has the optional output {@code state}
     */
    record Evaluation(float[] priors, double value, double matchValue, float[] state) {
        public Evaluation(float[] priors, double value) {
            this(priors, value, Double.NaN, null);
        }

        public Evaluation(float[] priors, double value, double matchValue) {
            this(priors, value, matchValue, null);
        }
    }

    /** Whether the answers carry {@link Evaluation#matchValue()} (the model exports {@code match_value}). */
    default boolean hasMatchValue() {
        return false;
    }

    /**
     * Evaluates one step of {@code request}.
     *
     * @param candidates the step's candidates: indices into the request's candidates, -1 for "done"
     * @param chosen     candidates (indices) chosen in the request's earlier steps, in order
     */
    Evaluation evaluate(DecisionRequest request, List<Integer> candidates, List<Integer> chosen);

    /**
     * The exact input this evaluator reads for the step, for {@link NetworkCache}: equal inputs must give equal answers
     * from {@link #evaluate(NetworkInput)}. Null (the default): this evaluator cannot say, and is never cached.
     */
    default NetworkInput input(DecisionRequest request, List<Integer> candidates, List<Integer> chosen) {
        return null;
    }

    /** The answer to an input from {@link #input}; only evaluators that return inputs implement it. */
    default Evaluation evaluate(NetworkInput input) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " gives no inputs");
    }

    /**
     * The answers to several inputs from {@link #input} at once (the mulligan values' many start positions, 2026-12-07):
     * one call per input by default; {@link OnnxEvaluator} runs them as one padded batch. A batch's answers may differ
     * from batch-1 answers at the float level, never between two runs of the same batch.
     */
    default List<Evaluation> evaluateBatch(List<NetworkInput> inputs) {
        List<Evaluation> out = new java.util.ArrayList<>(inputs.size());
        for (NetworkInput x : inputs) {
            out.add(evaluate(x));
        }
        return out;
    }

    /** The first step of {@code request}: all its candidates, nothing chosen yet. */
    default Evaluation evaluate(DecisionRequest request) {
        List<Integer> all = new java.util.ArrayList<>();
        for (int i = 0; i < request.getCandidatesCount(); i++) {
            all.add(i);
        }
        return evaluate(request, all, List.of());
    }

    @Override
    void close();
}
