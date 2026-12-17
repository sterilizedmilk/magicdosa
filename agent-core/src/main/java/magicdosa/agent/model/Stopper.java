package magicdosa.agent.model;

/** Predicts how much a simulation's value would still change by the end of the turn ({@link StopNet}; tests use their own). */
public interface Stopper {
    double change(float[] features);

    /** A simulation is valued where {@link #change} is below this. */
    double threshold();
}
