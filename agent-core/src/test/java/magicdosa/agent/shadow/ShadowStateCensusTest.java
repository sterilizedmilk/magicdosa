package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shadow game's own state is not copied by {@code StateCopy}: recovery ① ({@code restore(TurnPoint)}) puts chosen
 * fields back by hand, and a rebuild (recovery ②, recovery ③'s skip to a later turn, forced regeneration) sets others
 * from the real snapshot. This test pins, for every instance field of {@link ShadowGame}, of the collaborators its state
 * is split into and of their inner classes, what each of the two does to it. A new field, or one that moves to another
 * class, fails until it has a row in both tables, so whoever adds it has to decide what a recovery does to it.
 *
 * <p>The collaborators are found, not listed: ShadowGame's fields whose type (in this package) holds a ShadowGame
 * back-reference, and every inner class of those (Client, Replay). A field of another type of this package is a
 * collaborator unless {@link #NOT_COLLABORATORS} says why not (audit 12-07 M3: a hand-written list let a new
 * collaborator's fields go uncounted).
 *
 * <p>The tables record decisions; only two things are checked mechanically: every field has a row in each, and the
 * fields marked {@link On#SAVED} are exactly the record cursors {@code TurnPoint} carries. That the restore and the
 * rebuild really work is what the recovery runs check ({@code -Dmagicdosa.shadowFaultAt}, ShadowCheck) and, for the
 * event comparison, ShadowEventAlignmentTest.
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

    /** What a rebuild ({@code ShadowRecovery.rebuild}) does to a field. */
    enum Rebuilt {
        /** Set from the snapshot, cleared or made anew (some only with belief samples, where only they are used). */
        SET,
        /** Left as it is: configuration, results, the record, or state whose users compare the turn or the counters. */
        KEPT
    }

    /** Types of ShadowGame's fields in this package that hold no shadow state of their own. */
    static final Map<Class<?>, String> NOT_COLLABORATORS = Map.of(
        GameRecord.class, "the record (read, never written by the shadow)",
        ShadowGame.Result.class, "the results");

    /** The classes that hold the shadow game's state. */
    static final Set<Class<?>> CLASSES = classes();

    static Set<Class<?>> classes() {
        Set<Class<?>> out = new LinkedHashSet<>();
        out.add(ShadowGame.class);
        for (Field f : ShadowGame.class.getDeclaredFields()) {
            Class<?> t = f.getType();
            if (!Modifier.isStatic(f.getModifiers()) && t.getPackage() == ShadowGame.class.getPackage() && !t.isInterface()
                    && !t.isEnum() && !t.isRecord() && t != ShadowGame.class && !NOT_COLLABORATORS.containsKey(t)) {
                out.add(t);
            }
        }
        for (Class<?> c : new ArrayList<>(out)) {
            for (Class<?> n : c.getDeclaredClasses()) {
                if (!Modifier.isStatic(n.getModifiers()) && !n.isInterface()) {
                    out.add(n); // an inner class: its fields are the shadow's state too
                }
            }
        }
        return out;
    }

    /** The {@code TurnPoint} components that are not record cursors: the turn and the game, session and controller state. */
    static final Set<String> GAME_STATE = Set.of("turn", "memento", "gaps", "session", "controllers");

    static final Map<String, On> TABLE = new TreeMap<>();
    static final Map<String, Rebuilt> REBUILD = new TreeMap<>();

    private static void rows(On on, Rebuilt rebuilt, String... fields) {
        for (String f : fields) {
            TABLE.put(f, on);
            REBUILD.put(f, rebuilt);
        }
    }

    static {
        // the record cursors: a rebuild finds them again from the snapshot (lastShadowSeq, shadowEvents:
        // ShadowGame.eventsRebuiltAt; shownIds: a new belief sample)
        rows(On.SAVED, Rebuilt.SET, "ShadowGame.decisionIdx", "ShadowGame.opponentIdx", "ShadowGame.opponentUsed", "ShadowLibrary.shuffles",
            "ShadowGame.lastShadowSeq", "ShadowGame.shadowEvents", "ShadowIdentity.shownIds");
        rows(On.RESET, Rebuilt.SET, "ShadowIdentity.revealedThrough", "ShadowLibrary.plannedShuffle", "ShadowGame.libraryTaken", "ShadowRecovery.reapplyKind",
            "ShadowRecovery.reapplyStart");
        // configuration and results
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.live", "ShadowGame.rec", "ShadowGame.keys", "ShadowGame.forcedRegeneration",
            "ShadowGame.beliefSamples", "ShadowGame.result", "ShadowGame.viewer", "ShadowGame.opponent",
            "ShadowGame.firstTry", "ShadowGame.lastTry", "ShadowGame.stop", "ShadowGame.resumeAfterTurn",
            "ShadowGame.skipTestFrom", "ShadowGame.skipTestTo",
            "ShadowGame.progress"); // the offline hang check counts every event emitted, recovered or not
        rows(On.KEPT, Rebuilt.SET, "ShadowGame.gamesWon"); // the snapshot's match context
        // the game itself (restored in place by the memento, the session's checkpoint and the controllers' copies, all
        // three in TurnPoint; a rebuild makes a new game, session and controllers)
        rows(On.KEPT, Rebuilt.SET, "ShadowGame.game", "ShadowGame.session");
        // the record: what has been read of it does not go back; a rebuild reads it again from the snapshot on
        rows(On.KEPT, Rebuilt.SET, "ShadowGame.opponentRecord", "ShadowGame.ingestedSeq", "ShadowLibrary.realShuffles");
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.startDecisionIdx");
        // the event comparison's alignment (diagnostic, ShadowGame.alignedEvent): restore puts lastShadowSeq and
        // shadowEvents back, so the next shadow event numbers at or below alignedTo's last key; alignedEvent then drops
        // the matches from that number on and takes realCursor from the last one left. It follows the rewind itself.
        // A rebuild numbers from the real snapshot instead: ShadowGame.eventsRebuiltAt sets them to the snapshot.
        rows(On.KEPT, Rebuilt.SET, "ShadowGame.alignedTo", "ShadowGame.realCursor");
        // recovery bookkeeping (the caller of restore sets the stage; recovery ②'s caller keeps it over the rebuild)
        rows(On.KEPT, Rebuilt.SET, "ShadowRecovery.recorder", "ShadowRecovery.candidate", "ShadowRecovery.turnStart", "ShadowRecovery.stage",
            "ShadowRecovery.lastComparedTurn", "ShadowRecovery.rebuiltTurn", "ShadowRecovery.lastRebuildGaps", "ShadowGame.pregame");
        rows(On.KEPT, Rebuilt.KEPT, "ShadowRecovery.stageCause", "ShadowRecovery.stageTurn", "ShadowRecovery.startSnapshot",
            "ShadowRecovery.skipCause");
        // search: invalidated by the turn and the recovery counters they are compared with; a rebuild lets go of the
        // ones that hold the old game (ShadowSearchBridge.rebuilt: the anchor copy, the previous search's tree and copy)
        rows(On.KEPT, Rebuilt.KEPT, "ShadowSearchBridge.anchorAt", "ShadowSearchBridge.anchorRecoveries", "ShadowSearchBridge.anchorSeq",
            "ShadowSearchBridge.reusePrevTurn", "ShadowSearchBridge.reusePrevRecoveries");
        // the anchor's turn, step and kind: set with anchorGame (anchored) and read only while it is valid, which the
        // recovery counter (recovery 1) and the rebuild (anchorGame let go) already end
        rows(On.KEPT, Rebuilt.KEPT, "ShadowSearchBridge.anchorTurn", "ShadowSearchBridge.anchorPhase",
            "ShadowSearchBridge.anchorUnasked");
        rows(On.KEPT, Rebuilt.SET, "ShadowSearchBridge.anchorGame", "ShadowSearchBridge.reusePrev", "ShadowSearchBridge.justSearched",
            "ShadowSearchBridge.justSearchedGame");
        // subtree carry-over: the previous search, invalidated by the turn and the recovery counters it is compared
        // with (let go at a rebuild); the just searched root's sequence number and failure, read right after the search
        rows(On.KEPT, Rebuilt.KEPT, "ShadowSearchBridge.carryPrevTurn", "ShadowSearchBridge.carryPrevRecoveries",
            "ShadowSearchBridge.carryPrevSeq", "ShadowSearchBridge.justSearchedSeq", "ShadowSearchBridge.justSearchedFailed");
        rows(On.KEPT, Rebuilt.SET, "ShadowSearchBridge.carryPrev");
        // the last search's network cache and its turn: inputs and answers only (no game object), exact whatever the
        // shadow's state, so a recovery or rebuild keeps them; another turn starts empty
        rows(On.KEPT, Rebuilt.KEPT, "ShadowSearchBridge.lastNetCache", "ShadowSearchBridge.lastNetCacheTurn");
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.searchBridge", "ShadowSearchBridge.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.shadowLibrary", "ShadowLibrary.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.shadowIdentity", "ShadowIdentity.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.shadowRecovery", "ShadowRecovery.shadowGame"); // the collaborator and its back-reference
        rows(On.KEPT, Rebuilt.KEPT, "ShadowGame.shadowCompare", "ShadowCompare.shadowGame"); // the collaborator and its back-reference
        // identities and libraries (a new belief sample: nothing pending, nothing held)
        rows(On.KEPT, Rebuilt.SET, "ShadowIdentity.pendingReveals", "ShadowIdentity.heldByEffect", "ShadowIdentity.revealsAheadAfterRebuild");
        rows(On.KEPT, Rebuilt.KEPT, "ShadowLibrary.libraryCorrections"); // a count (result)
        // the searches' looks: facts of the record, keyed by its decision IDs and applied sequence numbers; not
        // compared with the recovery counters
        rows(On.KEPT, Rebuilt.KEPT, "ShadowLibrary.searchLooks", "ShadowLibrary.searchSeqs");
        // the session's client (inner class): the delegation of the decision just answered, taken by the decision
        // layer right after decide (DecisionExchange: delegateLast); a rebuild makes a new client
        rows(On.KEPT, Rebuilt.SET, "Client.delegateNext", "Client.pendingReal");
    }

    @Test
    void theCollaboratorsAreFound() {
        Set<String> names = new TreeSet<>();
        CLASSES.forEach(c -> names.add(c.getSimpleName()));
        assertTrue(names.containsAll(Set.of("ShadowGame", "ShadowSearchBridge", "ShadowLibrary", "ShadowIdentity", "ShadowRecovery",
            "ShadowCompare", "Client", "Replay")), "classes found: " + names);
        for (Class<?> c : CLASSES) {
            if (c != ShadowGame.class && c.getEnclosingClass() == null) {
                assertTrue(java.util.Arrays.stream(c.getDeclaredFields()).anyMatch(f -> f.getType() == ShadowGame.class),
                    c.getSimpleName() + " holds no ShadowGame back-reference: a collaborator, or one of NOT_COLLABORATORS?");
            }
        }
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
        assertEquals(new TreeSet<>(REBUILD.keySet()), found,
            "instance fields of the shadow game's state classes and the rows of REBUILD (what a rebuild does to each)");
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
