package magicdosa.agent.tools;

import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameEndReason;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Deck-specific behaviour metrics ⑪–⑬ (user 2026-12-08, "셋ㄱㄱ"). <b>Observation only</b>: no combo shortcut, no loop
 * detection in play (12-07 decision); these only count. Definitions: docs/behavior-metrics.md. Each applies to one deck
 * (by the log header's deck name) and shows n/a elsewhere.
 */
final class DeckMetrics {
    private DeckMetrics() {
    }

    /** -Dmagicdosa.deckMetricsCases=true: one stderr line per counted ⑪ turn and ⑫ cast, to check them in the logs. */
    static final boolean CASES = Boolean.getBoolean("magicdosa.deckMetricsCases");

    static String gameId(List<LogRecord> records) {
        return records.stream().filter(LogRecord::hasHeader).map(r -> r.getHeader().getGameId()).findFirst().orElse("?");
    }

    static String key(String deck) {
        return deck.toLowerCase(Locale.ROOT).replaceAll("\\.dck$", "").replaceAll("[^a-z0-9]", "");
    }

    /** Yawgmoth (Samwise Gamgee Combo), the deck ⑪ applies to. */
    static boolean yawgmoth(String deck) {
        String k = key(deck);
        return k.equals("yawgmoth") || k.startsWith("yawgmothsamwise");
    }

    /** Rakdos Midrange, the deck ⑫ and ⑬ apply to. */
    static boolean rakdos(String deck) {
        return key(deck).equals("rakdosmidrange");
    }

    static final String SAMWISE = "Samwise Gamgee";
    static final String BOMBARDMENT = "Goblin Bombardment";
    static final String FAMILIAR = "Cauldron Familiar";
    static final String CHORD = "Chord of Calling";
    static final String RITUAL = "Birthing Ritual";
    static final String BLOOD_MOON = "Blood Moon";
    /** ⑬ cards whose cost or effect makes their controller pay or lose life by its own choice. */
    static final Set<String> LIFE_PAYMENT = Set.of("Thoughtseize", "Street Wraith", "Marsh Flats", "Bloodstained Mire",
        "Arid Mesa", "Blood Crypt", "Verdant Catacombs", "Windswept Heath", "Misty Rainforest", "Polluted Delta",
        "Flooded Strand", "Scalding Tarn", "Wooded Foothills", "Godless Shrine", "Overgrown Tomb", "Stomping Ground",
        "Temple Garden", "Hallowed Fountain", "Sacred Foundry", "Steam Vents", "Watery Grave", "Breeding Pool");
    /** ⑬ low life: a payment made at this life or less (before paying). */
    static final int LOW_LIFE = 8;

    static String name(GameObject o, BehaviorMetrics.Types types) {
        String n = o.getOracleId().isEmpty() ? null : types.name(o.getOracleId());
        return n != null ? n : o.getCharacteristics().getName();
    }

    private static boolean isFood(GameObject o, BehaviorMetrics.Types types) {
        return "Food".equals(name(o, types)) || o.getCharacteristics().getTypesList().contains("Food");
    }

    /** The pieces of the Samwise loop the seat has in one observation (⑪). */
    record Pieces(boolean samwise, boolean bombardment, boolean familiar, boolean food) {
        boolean assembled() {
            return samwise && bombardment && familiar && food;
        }
    }

    static Pieces pieces(Observation obs, int seat, BehaviorMetrics.Types types) {
        boolean samwise = false;
        boolean bombardment = false;
        boolean familiar = false;
        boolean food = false;
        for (GameObject o : obs.getObjectsList()) {
            String n = name(o, types);
            boolean mine = o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat;
            samwise |= mine && SAMWISE.equals(n);
            bombardment |= mine && BOMBARDMENT.equals(n);
            familiar |= FAMILIAR.equals(n) && (mine || o.getZone() == Zone.ZONE_GRAVEYARD && o.getOwnerSeat() == seat);
            food |= mine && isFood(o, types);
        }
        return new Pieces(samwise, bombardment, familiar, food);
    }

    /** Copies of a card the seat has left in its library: its current deck minus its copies seen in other zones. */
    static int inLibrary(Observation obs, int seat, String card, BehaviorMetrics.Types types) {
        int deck = 0;
        if (seat < obs.getMatch().getPlayersCount()) {
            for (var c : obs.getMatch().getPlayers(seat).getCurrentDeckList()) {
                if (card.equals(types.name(c.getOracleId()))) {
                    deck += c.getCount();
                }
            }
        }
        int out = 0;
        for (GameObject o : obs.getObjectsList()) {
            if (o.getOwnerSeat() == seat && o.getZone() != Zone.ZONE_LIBRARY && !o.getCopy() && card.equals(name(o, types))) {
                out++;
            }
        }
        return Math.max(0, deck - out);
    }

    /** ⑪ Yawgmoth: the Samwise loop assembled and not finished, its use, and tutors for a missing piece. */
    static void yawgmoth(BehaviorMetrics.Tally t, List<LogRecord> records, int seat, GameOver over,
                         BehaviorMetrics.Types types) {
        t.comboKnownGames = 1;
        boolean won = over.hasWinnerSeat() && over.getWinnerSeat() == seat;
        Set<Integer> assembled = new HashSet<>();
        Map<Integer, Set<String>> tutorChance = new TreeMap<>();   // turn -> missing creature pieces (tutor at hand)
        Map<Integer, Set<String>> onBattlefield = new HashMap<>(); // turn -> pieces seen on the battlefield
        Map<Integer, Integer> returns = new TreeMap<>();
        for (LogRecord r : records) {
            if (r.hasEvent() && r.getEvent().getViewerSeat() == seat && r.getEvent().hasActivateAbility()) {
                var a = r.getEvent().getActivateAbility();
                if (a.getSeat() == seat && a.getAbility().hasPrinted()
                    && FAMILIAR.equals(types.name(a.getAbility().getPrinted().getOracleId()))) {
                    returns.merge(r.getEvent().getTurn(), 1, Integer::sum);
                }
            }
            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat) {
                continue;
            }
            DecisionRequest q = r.getDecision().getRequest();
            Observation obs = q.getObservation();
            int turn = obs.getGame().getTurn();
            Set<String> seen = onBattlefield.computeIfAbsent(turn, k -> new HashSet<>());
            for (GameObject o : obs.getObjectsList()) {
                if (o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat) {
                    seen.add(name(o, types));
                }
            }
            if (q.getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                continue;
            }
            Pieces p = pieces(obs, seat, types);
            if (p.assembled()) {
                assembled.add(turn);
                continue;
            }
            // one creature piece missing (Samwise, or Familiar neither on the battlefield nor in the graveyard), the rest
            // there, the missing one still in the library, and Chord of Calling in hand or Birthing Ritual out
            String missing = p.bombardment() && p.familiar() && !p.samwise() ? SAMWISE
                : p.bombardment() && p.samwise() && !p.familiar() ? FAMILIAR : null;
            if (missing == null || inLibrary(obs, seat, missing, types) == 0) {
                continue;
            }
            boolean tutor = obs.getObjectsList().stream().anyMatch(o -> o.getOwnerSeat() == seat
                && (o.getZone() == Zone.ZONE_HAND && CHORD.equals(name(o, types))
                    || o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat && RITUAL.equals(name(o, types))));
            if (tutor) {
                tutorChance.computeIfAbsent(turn, k -> new HashSet<>()).add(missing);
            }
        }
        for (int turn : assembled) {
            t.comboTurns++;
            boolean closed = won && over.getTurns() == turn;
            if (CASES) {
                System.err.println("combo assembled: game " + gameId(records) + " seat " + seat + " turn " + turn
                    + " returns " + returns.getOrDefault(turn, 0) + (closed ? " won" : " not won that turn"));
            }
            if (!closed) {
                t.comboNotFinished++;
            }
            int n = returns.getOrDefault(turn, 0);
            if (n > 0) {
                t.comboStarted++;
                t.comboReturns += n;
                if (!closed) {
                    t.comboStopped++;
                }
            }
        }
        tutorChance.forEach((turn, missing) -> {
            t.comboTutorChances++;
            Set<String> later = new HashSet<>(onBattlefield.getOrDefault(turn, Set.of()));
            later.addAll(onBattlefield.getOrDefault(turn + 1, Set.of()));
            if (missing.stream().anyMatch(later::contains)) {
                t.comboTutorFetched++;
            }
        });
    }

    /** Black pips of a mana cost as Forge writes it ("2 B B", "B/P", "B R"): plain {B} only. */
    static int blackPips(String manaCost) {
        int n = 0;
        for (String s : manaCost.trim().split("\\s+")) {
            if (s.equals("B")) {
                n++;
            }
        }
        return n;
    }

    /** ⑫ Rakdos: Blood Moon cast while a black spell in hand needs more {B} than the seat's basic Swamps make. */
    static void bloodMoon(BehaviorMetrics.Tally t, List<LogRecord> records, int seat, GameOver over,
                          BehaviorMetrics.Types types) {
        t.rakdosKnownGames = 1;
        boolean won = over.hasWinnerSeat() && over.getWinnerSeat() == seat;
        for (LogRecord r : records) {
            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat
                || r.getDecision().getRequest().getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                continue;
            }
            DecisionRecord d = r.getDecision();
            DecisionRequest q = d.getRequest();
            boolean moon = d.getAppliedList().stream().anyMatch(i -> i < q.getCandidatesCount()
                && q.getCandidates(i).hasCastSpell()
                && BLOOD_MOON.equals(types.name(q.getCandidates(i).getCastSpell().getSpell().getCard().getOracleId())));
            if (!moon) {
                continue;
            }
            t.moonCasts++;
            int swamps = 0;
            int need = 0;
            for (GameObject o : q.getObservation().getObjectsList()) {
                String n = name(o, types);
                if (o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat && "Swamp".equals(n)) {
                    swamps++;
                }
                if (o.getZone() == Zone.ZONE_HAND && o.getOwnerSeat() == seat && !o.getOracleId().isEmpty()
                    && !"Street Wraith".equals(n)) {   // cycled for life, not cast
                    ManaWaste.Face f = types.face(o.getOracleId(), 1);
                    if (f != null && !f.is("Land")) {
                        need = Math.max(need, blackPips(f.manaCost()));
                    }
                }
            }
            if (CASES) {
                System.err.println("blood moon: game " + gameId(records) + " seat " + seat + " turn "
                    + q.getObservation().getGame().getTurn() + " swamps " + swamps + " most {B} in hand " + need);
            }
            if (need > swamps) {
                t.moonHarm++;
                if (won) {
                    t.moonHarmWon++;
                } else if (!over.hasWinnerSeat() || over.getReason() == GameEndReason.GAME_END_REASON_DRAW) {
                    t.moonHarmDraw++;
                } else {
                    t.moonHarmLost++;
                }
            }
        }
    }

    /**
     * ⑬ Rakdos: life the seat paid or lost by its own cards ({@link #LIFE_PAYMENT}) at {@link #LOW_LIFE} or less. Each
     * loss of life in the seat's own stream goes to the latest cause before it: a spell cast, an ability activated or
     * triggered (its card), a land played, or damage dealt to the seat (never a payment).
     */
    static void lifePaid(BehaviorMetrics.Tally t, List<LogRecord> records, int seat, GameOver over,
                         BehaviorMetrics.Types types) {
        t.rakdosKnownGames = 1;
        Map<Long, String> oracleOf = new HashMap<>();
        String cause = null;
        int low = 0;
        for (LogRecord r : records) {
            if (!r.hasEvent() || r.getEvent().getViewerSeat() != seat) {
                continue;
            }
            Event e = r.getEvent();
            switch (e.getBodyCase()) {
                case ZONE_MOVE -> {
                    if (!e.getZoneMove().getOracleId().isEmpty()) {
                        oracleOf.put(e.getZoneMove().getId(), e.getZoneMove().getOracleId());
                    }
                }
                case OBJECT_CREATED -> { }
                case CAST_SPELL -> {
                    String o = e.getCastSpell().getSpell().getCard().getOracleId();
                    oracleOf.put(e.getCastSpell().getSpellId(), o);
                    cause = (e.getCastSpell().getSeat() == seat ? "own:" : "opp:") + types.name(o);
                }
                case ACTIVATE_ABILITY -> {
                    var a = e.getActivateAbility();
                    String o = a.getAbility().hasPrinted() ? a.getAbility().getPrinted().getOracleId()
                        : oracleOf.getOrDefault(a.getSourceId(), "");
                    cause = (a.getSeat() == seat ? "own:" : "opp:") + types.name(o);
                }
                case ABILITY_TRIGGERED -> {
                    var a = e.getAbilityTriggered();
                    String o = a.getAbility().hasPrinted() ? a.getAbility().getPrinted().getOracleId()
                        : oracleOf.getOrDefault(a.getSourceId(), "");
                    cause = (a.getControllerSeat() == seat ? "own:" : "opp:") + types.name(o);
                }
                case PLAY_LAND -> cause = (e.getPlayLand().getSeat() == seat ? "own:" : "opp:")
                    + types.name(e.getPlayLand().getLand().getOracleId());
                case DAMAGE -> {
                    if (e.getDamage().getTarget().hasPlayerSeat() && e.getDamage().getTarget().getPlayerSeat() == seat) {
                        cause = "damage";
                    }
                }
                case LIFE -> {
                    var l = e.getLife();
                    if (l.getSeat() != seat || l.getDelta() >= 0 || cause == null || !cause.startsWith("own:")
                        || !LIFE_PAYMENT.contains(cause.substring(4))) {
                        continue;
                    }
                    int before = l.getLife() - l.getDelta();
                    if (before <= LOW_LIFE) {
                        t.lowLifePayments++;
                        t.lowLifePaid -= l.getDelta();
                        low++;
                    }
                }
                default -> { }
            }
        }
        if (low > 0) {
            t.lowLifeGames++;
            boolean lostByDamage = over.hasWinnerSeat() && over.getWinnerSeat() != seat
                && over.getReason() == GameEndReason.GAME_END_REASON_LIFE;
            if (lostByDamage) {
                t.lowLifeGamesLostByDamage++;
            }
        }
    }

    static String comboCell(BehaviorMetrics.Tally t) {
        if (t.comboKnownGames == 0) {
            return "n/a (not Yawgmoth)";
        }
        String cell = BehaviorMetrics.share(t.comboNotFinished, t.comboTurns);
        if (t.comboTurns > 0) {
            cell += String.format(Locale.ROOT, "; started %d turns (%.1f returns/turn), stopped %d", t.comboStarted,
                t.comboStarted == 0 ? 0.0 : (double) t.comboReturns / t.comboStarted, t.comboStopped);
        }
        return cell + "; tutor chances " + t.comboTutorChances + ", piece fetched " + t.comboTutorFetched;
    }

    static String moonCell(BehaviorMetrics.Tally t) {
        if (t.rakdosKnownGames == 0) {
            return "n/a (not Rakdos)";
        }
        String cell = BehaviorMetrics.share(t.moonHarm, t.moonCasts);
        if (t.moonHarm > 0) {
            cell += String.format(Locale.ROOT, "; after: won %d, lost %d, draw %d", t.moonHarmWon, t.moonHarmLost,
                t.moonHarmDraw);
        }
        return cell;
    }

    static String lifeCell(BehaviorMetrics.Tally t) {
        if (t.rakdosKnownGames == 0) {
            return "n/a (not Rakdos)";
        }
        return String.format(Locale.ROOT, "%d payments (%d life) at life <= %d in %d of %d games; those lost by damage %s",
            t.lowLifePayments, t.lowLifePaid, LOW_LIFE, t.lowLifeGames, t.rakdosKnownGames,
            BehaviorMetrics.share(t.lowLifeGamesLostByDamage, t.lowLifeGames));
    }
}
