package magicdosa.adapter.forge;

import magicdosa.protocol.v1.Event;

import java.util.List;

/**
 * What a replayed seat did in the real game, as its events show it (shadow game, phase 2): its actions (priority
 * passes, casts, activations, land plays, attacks, blocks, trigger order) and its public choices
 * ({@code ResolutionChoice}), in stream order. Live, {@link #peek} waits until the next one has arrived.
 */
public interface ReplaySource {
    /** The seat's next recorded action or choice, not consumed; null when the record has no more. */
    Event peek(int seat);

    /** Consumes what {@link #peek} returned. */
    void consume(int seat);

    /**
     * The seat's next recorded choice made by {@code method}, consumed; null if there is none before the seat's next
     * action. A choice Forge asks while answering another (paying a cost inside "pay or counter") is recorded before
     * the outer one, so choices are found by method, not taken in strict order.
     */
    Event takeChoice(int seat, String method);

    /**
     * As {@link #takeChoice(int, String)}, the first such choice that {@code fits}: Forge may ask the same thing in
     * another order (the combat damage of each blocker).
     */
    default Event takeChoice(int seat, String method, java.util.function.Predicate<magicdosa.protocol.v1.ResolutionChoice> fits) {
        return takeChoice(seat, method);
    }

    /** Whether {@link #takeChoice(int, String)} would find a choice made by {@code method} now (nothing consumed). */
    default boolean hasChoice(int seat, String method) {
        return false;
    }

    /**
     * The seat's library as it really was right after the event {@code seq} (top first, entity IDs), when the source
     * knows hidden cards (verification 1: from the privileged records); empty otherwise.
     */
    default List<Long> libraryAfter(int seat, long seq) {
        return List.of();
    }

    /**
     * The cards of {@code seat} the record moves out of {@code from} next (their entity IDs before the move, in record
     * order), before the seat's next action: the cards a cost paid while something resolves used (a triggered
     * ability's "you may discard a card. If you do, ..."), which no recorded action lists. Empty when unknown.
     */
    default List<Long> movesAhead(int seat, magicdosa.protocol.v1.Zone from) {
        return List.of();
    }

    /**
     * Whether the record has {@code seat} spend mana before its next action, after the last of its record entries taken
     * (a cost paid while something resolves); null when unknown. Used for records that do not hold the seat's
     * "payOrNot" answer (before protocol 50).
     */
    default Boolean spendsManaAhead(int seat) {
        return null;
    }

    /** The ID the object of {@code id} had before the zone move that gave it {@code id} in the record; 0 if none. */
    default long movedFrom(long id) {
        return 0;
    }

    /** Whether the record moves the object {@code id} to no zone (a token that left the battlefield): no later ID names it. */
    default boolean ceased(long id) {
        return false;
    }

    /**
     * The mana the record has {@code seat} add to its pool before its next action, after the last of its record entries
     * taken, in record order: with an action just taken, the mana its payment made (a filter's own cost paid by a source
     * the payment does not name). Empty when unknown.
     */
    default List<magicdosa.protocol.v1.PoolMana> manaAddedAhead(int seat) {
        return List.of();
    }

    /**
     * Whether a choice the record does not hold means "the seat chose nothing" where nothing may be chosen: true where
     * the replayed seat's hidden cards are a sample (verification 2), so Forge AI's own answer would weigh the sample
     * (it may see a card the real game did not have, as in "look at the top five, you may take a historic card").
     */
    default boolean noRecordMeansNone() {
        return false;
    }

    /**
     * The optional costs the recorded cast {@code cast} was made with, as its spell shows them on the stack in the
     * record's next observation (protocol 36 names: "kicker", ...), or null when no observation shows it.
     */
    default List<String> castOptionalCosts(int seat, Event cast) {
        return null;
    }

    /** The shadow game asked something the record does not answer, or the record holds something it did not ask. */
    void mismatch(int seat, String what);

    /**
     * The engine refused the recorded answer and asks again (an attack declaration that is not legal in this game): the
     * replay cannot go on as recorded. Never returns. The shadow game counts it as a critical mismatch and recovers;
     * without recovery the replay stops with an error.
     */
    default void refused(int seat, String what) {
        mismatch(seat, what);
        throw new IllegalStateException("replay refused by the engine: " + what);
    }

    /**
     * A recorded action the seat cannot take here (not among its abilities): the real game took it, so the game differs
     * from the record from now on. By default reported, and the replay goes on without it; the shadow game counts it as
     * a critical mismatch and recovers (sgen1-101-g3, 2026-12-03: a cast skipped this way left the shadow behind the
     * record until a refused attack declaration spun forever).
     */
    default void cannotApply(int seat, String what) {
        mismatch(seat, what);
    }
}
