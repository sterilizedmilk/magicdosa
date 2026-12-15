package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

/**
 * gen1 round 1 (se12-gen1a-401-g1 seat 0 turn 15): the other seat's Ajani, Nacatl Avenger makes a Cat Warrior and, with a
 * red permanent, deals damage by a reflexive trigger. That trigger's target request names only its source, the search
 * copy did not find it in the record and chose a target itself, and seat 0's trigger on its own Cat's death, the root
 * (decision 287), never came: "root mismatch: the simulation never asked" in every simulation.
 */
class ReflexiveTargetLogTest {

    @Test
    void theRecordedTargetOfAReflexiveTriggerIsTaken() throws Exception {
        OpponentLibraryPickLogTest.searchedWithoutFailures("se12-gen1a-401-g1-t16.pb.gz", 287);
    }
}
