package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The shadow game's own state is not copied by {@code StateCopy}: recovery ① ({@code restore(TurnPoint)}) puts chosen
 * fields back by hand. This test pins, for every instance field of {@link ShadowGame} and of the classes its state is
 * split into, what that restore does to it. A new field, or one that moves to another class, fails until it has a row
 * here, so whoever adds it has to decide what a recovery does to it.
 *
 * <p>The table records a decision; only two things are checked mechanically: every field has a row, and the fields
 * marked {@link On#SAVED} are exactly the record cursors {@code TurnPoint} carries. That the restore really works is
 * what the recovery runs check ({@code -Dmagicdosa.shadowFaultAt}, ShadowCheck).
 */
class ShadowStateCensusTest {

    /** What {@code restore(TurnPoint)} does to a field. */
    enum On {
        /** Saved in {@code TurnPoint} at the turn start and put back. */
        SAVED,
        /** Set to a constant (cleared, -1, the recovery's timing labels). */
        RESET,
        /** Left as it is: configuration, results, or state whose users compare the recovery counters themselves. */
        KEPT
    }

    /** The classes that hold the shadow game's state. */
    static final Class<?>[] CLASSES = {ShadowGame.class, ShadowSearchBridge.class, ShadowLibrary.class, ShadowIdentity.class, ShadowRecovery.class, ShadowCompare.class};

    /** The {@code TurnPoint} components that are not record cursors: the turn and the game, session and controller state. */
    static final Set<String> GAME_STATE = Set.of("turn", "memento", "gaps", "session", "controllers");

    static final Map<String, On> TABLE = new TreeMap<>();

    private static void rows(On on, String... fields) {
        for (String f : fields) {
            TABLE.put(f, on);
        }
    }

    static {
        rows(On.SAVED, "ShadowGame.decisionIdx", "ShadowGame.opponentIdx", "ShadowGame.opponentUsed", "ShadowLibrary.shuffles",
            "ShadowGame.lastShadowSeq", "ShadowGame.shadowEvents", "ShadowIdentity.shownIds");
        rows(On.RESET, "ShadowIdentity.revealedThrough", "ShadowLibrary.plannedShuffle", "ShadowRecovery.reapplyKind",
            "ShadowRecovery.reapplyStart");
        // configuration and results
        rows(On.KEPT, "ShadowGame.live", "ShadowGame.rec", "ShadowGame.keys", "ShadowGame.forcedRegeneration",
            "ShadowGame.beliefSamples", "ShadowGame.result", "ShadowGame.viewer", "ShadowGame.opponent",
            "ShadowGame.firstTry", "ShadowGame.lastTry", "ShadowGame.stop", "ShadowGame.resumeAfterTurn",
            "ShadowGame.skipTestFrom", "ShadowGame.skipTestTo",
            "ShadowGame.gamesWon");
        // the game itself (restored in place by the memento, the session's checkpoint and the controllers' copies)
        rows(On.KEPT, "ShadowGame.game", "ShadowGame.session", "ShadowRecovery.controllers");
        // the record: what has been read of it does not go back
        rows(On.KEPT, "ShadowGame.opponentRecord", "ShadowGame.ingestedSeq", "ShadowGame.startDecisionIdx",
            "ShadowLibrary.realShuffles");
        // the event comparison's alignment (diagnostic, ShadowGame.alignedEvent): restore puts lastShadowSeq and
        // shadowEvents back, so the next shadow event numbers at or below alignedTo's last key; alignedEvent then drops
        // the matches from that number on and takes realCursor from the last one left. It follows the rewind itself.
        // A rebuild numbers from the real snapshot instead: ShadowGame.eventsRebuiltAt sets them (and lastShadowSeq,
        // shadowEvents) to the snapshot.
        rows(On.KEPT, "ShadowGame.alignedTo", "ShadowGame.realCursor");
        // recovery bookkeeping (the caller of restore sets the stage)
        rows(On.KEPT, "ShadowRecovery.recorder", "ShadowRecovery.candidate", "ShadowRecovery.turnStart", "ShadowRecovery.stage",
            "ShadowRecovery.stageCause", "ShadowRecovery.stageTurn", "ShadowRecovery.lastComparedTurn", "ShadowRecovery.rebuiltTurn",
            "ShadowRecovery.startSnapshot", "ShadowRecovery.lastRebuildGaps", "ShadowRecovery.skipCause", "ShadowGame.pregame");
        // search: invalidated by the recovery counters they are compared with
        rows(On.KEPT, "ShadowSearchBridge.anchorGame", "ShadowSearchBridge.anchorAt", "ShadowSearchBridge.anchorRecoveries", "ShadowSearchBridge.anchorSeq",
            "ShadowSearchBridge.reusePrev", "ShadowSearchBridge.reusePrevTurn", "ShadowSearchBridge.reusePrevRecoveries", "ShadowSearchBridge.justSearched",
            "ShadowSearchBridge.justSearchedGame", "ShadowLibrary.searchLooks", "ShadowLibrary.searchSeqs");
        // subtree carry-over: the previous search, invalidated by the recovery counters it is compared with; the just
        // searched root's sequence number and failure, read right after the search
        rows(On.KEPT, "ShadowSearchBridge.carryPrev", "ShadowSearchBridge.carryPrevTurn", "ShadowSearchBridge.carryPrevRecoveries",
            "ShadowSearchBridge.carryPrevSeq", "ShadowSearchBridge.justSearchedSeq", "ShadowSearchBridge.justSearchedFailed");
        rows(On.KEPT, "ShadowGame.searchBridge", "ShadowSearchBridge.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, "ShadowGame.shadowLibrary", "ShadowLibrary.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, "ShadowGame.shadowIdentity", "ShadowIdentity.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, "ShadowGame.shadowRecovery", "ShadowRecovery.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, "ShadowGame.shadowCompare", "ShadowCompare.shadowGame"); // the collaborator and its back-reference
        // identities and libraries
        rows(On.KEPT, "ShadowIdentity.pendingReveals", "ShadowIdentity.heldByEffect", "ShadowIdentity.revealsAheadAfterRebuild",
            "ShadowLibrary.libraryCorrections");
    }

    @Test
    void everyStateFieldHasARow() {
        Set<String> found = new TreeSet<>();
        for (Class<?> c : CLASSES) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
                    found.add(c.getSimpleName() + "." + f.getName());
                }
            }
        }
        assertEquals(new TreeSet<>(TABLE.keySet()), found,
            "instance fields of the shadow game's state classes and the rows of TABLE (what recovery 1 does to each)");
    }

    @Test
    void theSavedFieldsAreTheTurnPointsCursors() {
        Class<?> turnPoint = null;
        for (Class<?> c : CLASSES) {
            for (Class<?> n : c.getDeclaredClasses()) {
                if (n.getSimpleName().equals("TurnPoint")) {
                    turnPoint = n;
                }
            }
        }
        assertNotNull(turnPoint, "TurnPoint record");
        Set<String> carried = new TreeSet<>();
        for (RecordComponent rc : turnPoint.getRecordComponents()) {
            if (!GAME_STATE.contains(rc.getName())) {
                carried.add(rc.getName());
            }
        }
        Set<String> saved = new TreeSet<>();
        TABLE.forEach((field, on) -> {
            if (on == On.SAVED) {
                saved.add(field.substring(field.indexOf('.') + 1));
            }
        });
        assertEquals(carried, saved, "TurnPoint's cursor components and the fields marked SAVED");
    }
}
