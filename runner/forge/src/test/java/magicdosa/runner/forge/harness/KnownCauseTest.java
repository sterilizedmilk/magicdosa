package magicdosa.runner.forge.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;
import magicdosa.protocol.v1.Attack;
import magicdosa.protocol.v1.DeclareAttackers;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.PassPriority;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.TapChanged;
import org.junit.jupiter.api.Test;

/** Which differences between two logs of the same seed KnownCause puts down to upstream candidate 23. */
class KnownCauseTest {
    private static LogRecord event(Event.Builder e) {
        return LogRecord.newBuilder().setEvent(e.setTurn(5).setStep(Step.STEP_DECLARE_ATTACKERS)).build();
    }

    private static LogRecord tap(long seq, long id) {
        return event(Event.newBuilder().setSeq(seq).setTap(TapChanged.newBuilder().setId(id).setTapped(true)));
    }

    private static LogRecord declare(long seq, long... attackers) {
        DeclareAttackers.Builder d = DeclareAttackers.newBuilder().setSeat(1);
        for (long id : attackers) {
            d.addAttacks(Attack.newBuilder().setAttackerId(id).setDefender(ObjectRef.newBuilder().setPlayerSeat(0)));
        }
        return event(Event.newBuilder().setSeq(seq).setDeclareAttackers(d));
    }

    private static LogRecord pass(long seq) {
        return event(Event.newBuilder().setSeq(seq).setPassPriority(PassPriority.newBuilder().setSeat(1)));
    }

    /** A log: one shared record, then the given attack, then a record that tells the two games apart afterwards. */
    private static List<LogRecord> game(List<LogRecord> attack, long after) {
        List<LogRecord> log = new ArrayList<>();
        log.add(pass(1));
        log.addAll(attack);
        log.add(pass(after));
        return log;
    }

    @Test
    void forcedAttackersInAnotherOrderAreTheKnownCause() {
        List<LogRecord> a = game(List.of(tap(2, 11), tap(3, 12), declare(4, 11, 12)), 5);
        List<LogRecord> b = game(List.of(tap(2, 12), tap(3, 11), declare(4, 12, 11)), 99);
        assertEquals(KnownCause.CANDIDATE_23, KnownCause.of(a, b));
    }

    @Test
    void untappedAttackersInAnotherOrderAreTheKnownCause() { // vigilance: no tap events
        assertEquals(KnownCause.CANDIDATE_23, KnownCause.of(game(List.of(declare(2, 11, 12)), 3),
            game(List.of(declare(2, 12, 11)), 3)));
    }

    @Test
    void otherAttackersAreNotTheKnownCause() {
        assertNull(KnownCause.of(game(List.of(tap(2, 11), tap(3, 12), declare(4, 11, 12)), 5),
            game(List.of(tap(2, 11), tap(3, 13), declare(4, 11, 13)), 5)));
        assertNull(KnownCause.of(game(List.of(tap(2, 11), declare(3, 11)), 4),
            game(List.of(tap(2, 11), tap(3, 12), declare(4, 11, 12)), 5)));
    }

    @Test
    void aDifferenceBeforeTheDeclarationIsNotTheKnownCause() {
        assertNull(KnownCause.of(game(List.of(pass(2), declare(3, 11, 12)), 4),
            game(List.of(tap(2, 11), declare(3, 12, 11)), 4)));
    }

    @Test
    void identicalLogsHaveNoCause() {
        List<LogRecord> a = game(List.of(tap(2, 11), tap(3, 12), declare(4, 11, 12)), 5);
        assertNull(KnownCause.of(a, new ArrayList<>(a)));
    }
}
