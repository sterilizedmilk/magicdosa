package magicdosa.agent.tools;

import magicdosa.adapter.forge.MatchClock;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.MatchClockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Encoder 12 item 1 re-encoding: the match clock (protocol 49 {@code MatchContext.clock}) of a match's logged requests,
 * rebuilt from the logs' own decision events the way the runner charges them ({@link MatchClock#counts}). Protocol 46
 * to 48 ran the clock but did not put it in the observation; protocol 49 logs carry it (rebuilding them is the check
 * that this replay equals the runner's clock).
 *
 * <p>One instance per match, fed the match's games in order. The clock is charged from the lowest agent seat's event
 * stream (the runner's rule); a request of another seat is stamped from a replay of its own stream on top of the
 * earlier games' charges, since applied_seq numbers that seat's stream.
 */
public final class MatchClockRebuild {
    private final double limitSeconds;
    /** (game, turn) of every charge of the earlier games, in order. */
    private final List<int[]> history = new ArrayList<>();

    public MatchClockRebuild(double limitSeconds) {
        this.limitSeconds = limitSeconds;
    }

    private MatchClock fresh() {
        MatchClock c = new MatchClock(limitSeconds, MatchClock.PER_DECISION_SECONDS, MatchClock.TURN_CAP_SECONDS,
            MatchClock.EXTRA_TURNS);
        for (int[] h : history) {
            c.charge(h[0], h[1]);
        }
        return c;
    }

    /**
     * The clock each request of game {@code game} saw, by request identity (the same object of {@code requests}); then
     * the game's charges are added to the match's history. {@code records}: the game's log.
     */
    public Map<DecisionRequest, MatchClockState> game(int game, List<LogRecord> records, List<DecisionRequest> requests,
                                                      List<Integer> agentSeats) {
        Map<DecisionRequest, MatchClockState> out = new HashMap<>();
        int lowest = agentSeats.stream().mapToInt(Integer::intValue).min().orElse(0);
        List<Event> charges = List.of();
        for (int seat : agentSeats) {
            List<Event> counted = new ArrayList<>();
            for (LogRecord r : records) {
                if (r.hasEvent() && r.getEvent().getViewerSeat() == seat && MatchClock.counts(r.getEvent())) {
                    counted.add(r.getEvent());
                }
            }
            List<DecisionRequest> asked = new ArrayList<>();
            for (DecisionRequest q : requests) {
                if (q.getSeat() == seat) {
                    asked.add(q);
                }
            }
            asked.sort(Comparator.comparingLong(DecisionRequest::getAppliedSeq));
            MatchClock clock = fresh();
            int next = 0;
            for (DecisionRequest q : asked) {
                while (next < counted.size() && counted.get(next).getSeq() <= q.getAppliedSeq()) {
                    clock.charge(game, counted.get(next++).getTurn());
                }
                out.put(q, clock.state(game, q.getObservation().getGame().getTurn()));
            }
            if (seat == lowest) {
                charges = counted;
            }
        }
        // the game's charges join the history only now: every seat of this game starts from the earlier games alone
        for (Event e : charges) {
            history.add(new int[] {game, e.getTurn()});
        }
        return out;
    }

    /** The request with {@code clock} in its observation's match context. */
    public static DecisionRequest stamped(DecisionRequest q, MatchClockState clock) {
        DecisionRequest.Builder b = q.toBuilder();
        b.getObservationBuilder().getMatchBuilder().setClock(clock);
        return b.build();
    }
}
