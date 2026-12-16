package magicdosa.agent.model;

import magicdosa.agent.encoder.HandPrior;
import magicdosa.protocol.v1.DecisionRequest;

import java.util.List;

/** What tells a search how likely each name is in the opponent's hidden hand (docs/hand-belief.md), from a request alone. */
public interface HandModel extends AutoCloseable {
    /** The names with their counts, and P(a copy is in the hidden hand) in the same order (empty: nothing hidden). */
    record Answer(HandPrior.Prior prior, double[] p) {
    }

    /** {@code candidates}: the root's first step, as the play network is asked there. */
    Answer hand(DecisionRequest request, List<Integer> candidates);

    @Override
    void close();
}
