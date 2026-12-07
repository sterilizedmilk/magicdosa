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

    /**
     * ⑪ sacrifice outlets for the Samwise loop (oracle text, 2026-12-08): each sacrifices a creature with no mana;
     * Yawgmoth also costs 1 life (the loop gives it back with Familiar's drain), so it needs 2 life or more.
     */
    static final Set<String> FREE_OUTLETS = Set.of("Goblin Bombardment", "Viscera Seer", "Carrion Feeder");
    static final String YAWGMOTH = "Yawgmoth, Thran Physician";
    /** ⑪ a turn with this many Familiar returns or more counts as a long loop. */
    static final int LONG_LOOP = 5;

    /**
     * The pieces of the Samwise loop the seat has in one observation (⑪): Samwise on its battlefield, Cauldron Familiar
     * on its battlefield or in its graveyard, a Food it controls, and a sacrifice outlet it controls. Sacrificing
     * Familiar, then a Food to return it, drains 1 (Familiar) and makes a Food (Samwise): a loop with no mana.
     */
    record Pieces(boolean samwise, boolean familiar, boolean food, Set<String> outlets, int life) {
        boolean outlet() {
            return outlets.stream().anyMatch(FREE_OUTLETS::contains) || outlets.contains(YAWGMOTH) && life >= 2;
        }

        boolean assembled() {
            return samwise && familiar && food && outlet();
        }

        boolean bombardment() {
            return outlets.contains(BOMBARDMENT);
        }
    }

    static Pieces pieces(Observation obs, int seat, BehaviorMetrics.Types types) {
        boolean samwise = false;
        boolean familiar = false;
        boolean food = false;
        Set<String> outlets = new HashSet<>();
        for (GameObject o : obs.getObjectsList()) {
            String n = name(o, types);
            boolean mine = o.getZone() == Zone.ZONE_BATTLEFIELD && o.getControllerSeat() == seat;
            samwise |= mine && SAMWISE.equals(n);
            familiar |= FAMILIAR.equals(n) && (mine || o.getZone() == Zone.ZONE_GRAVEYARD && o.getOwnerSeat() == seat);
            food |= mine && isFood(o, types);
            if (mine && (FREE_OUTLETS.contains(n) || YAWGMOTH.equals(n))) {
                outlets.add(n);
            }
        }
        int life = seat < obs.getPlayersCount() ? obs.getPlayers(seat).getLife() : 0;
        return new Pieces(samwise, familiar, food, outlets, life);
    }

    /** The seat whose event stream to read for {@code seat}: its own, else the lowest viewer in the log (public events). */
    static int viewer(List<LogRecord> records, int seat) {
        int lowest = Integer.MAX_VALUE;
        for (LogRecord r : records) {
            if (r.hasEvent()) {
                if (r.getEvent().getViewerSeat() == seat) {
                    return seat;
                }
                lowest = Math.min(lowest, r.getEvent().getViewerSeat());
            }
        }
        return lowest == Integer.MAX_VALUE ? seat : lowest;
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

    /** ⑪ Cauldron Familiar returns (its graveyard ability activated) by the seat, per turn: one loop iteration each. */
    static Map<Integer, Integer> returns(List<LogRecord> records, int seat, BehaviorMetrics.Types types) {
        int viewer = viewer(records, seat);
        Map<Integer, Integer> returns = new TreeMap<>();
        for (LogRecord r : records) {
            if (r.hasEvent() && r.getEvent().getViewerSeat() == viewer && r.getEvent().hasActivateAbility()) {
                var a = r.getEvent().getActivateAbility();
                if (a.getSeat() == seat && a.getAbility().hasPrinted()
                    && FAMILIAR.equals(types.name(a.getAbility().getPrinted().getOracleId()))) {
                    returns.merge(r.getEvent().getTurn(), 1, Integer::sum);
                }
            }
        }
        return returns;
    }

    /** ⑪ Yawgmoth for an agent seat: assembled at its own priority decisions. */
    static void yawgmoth(BehaviorMetrics.Tally t, List<LogRecord> records, int seat, GameOver over,
                         BehaviorMetrics.Types types) {
        yawgmoth(t, records, seat, over, types, true);
    }

    /**
     * ⑪ Yawgmoth: the Samwise loop assembled and not finished, its use, and tutors for a missing piece. With
     * {@code ownPriority} the pieces are read at the seat's own priority decisions (an agent seat: it could start the
     * loop there); without, at every decision in the log (any seat's view of the public zones), for a seat with no
     * decision records (Forge AI, reference only).
     */
    static void yawgmoth(BehaviorMetrics.Tally t, List<LogRecord> records, int seat, GameOver over,
                         BehaviorMetrics.Types types, boolean ownPriority) {
        t.comboKnownGames = 1;
        boolean won = over.hasWinnerSeat() && over.getWinnerSeat() == seat;
        Set<Integer> assembled = new HashSet<>();
        Set<Integer> withBombardment = new HashSet<>();
        Map<Integer, Set<String>> tutorChance = new TreeMap<>();   // turn -> missing creature pieces (tutor at hand)
        Map<Integer, Set<String>> onBattlefield = new HashMap<>(); // turn -> pieces seen on the battlefield
        Map<Integer, Integer> returns = returns(records, seat, types);
        for (LogRecord r : records) {
            if (!r.hasDecision() || ownPriority && r.getDecision().getRequest().getSeat() != seat) {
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
            if (ownPriority && q.getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                continue;
            }
            Pieces p = pieces(obs, seat, types);
            if (p.assembled()) {
                assembled.add(turn);
                if (p.bombardment()) {
                    withBombardment.add(turn);
                }
                continue;
            }
            if (!ownPriority) {
                continue;   // tutor chances need the seat's own view of its hand
            }
            // one creature piece missing (Samwise, or Familiar neither on the battlefield nor in the graveyard), an
            // outlet and the other there, the missing one still in the library, Chord of Calling in hand or Birthing
            // Ritual out
            String missing = p.outlet() && p.familiar() && !p.samwise() ? SAMWISE
                : p.outlet() && p.samwise() && !p.familiar() ? FAMILIAR : null;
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
        // a turn the seat returned Familiar twice or more ran the loop (sacrificed it again after a return), so the
        // pieces were there even when no recorded decision showed them: the engine seat's opponent often gets no
        // decision during the loop (only-pass priority is not recorded)
        returns.forEach((turn, n) -> {
            if (n >= 2) {
                assembled.add(turn);
            }
        });
        for (int turn : assembled) {
            t.comboTurns++;
            boolean closed = won && over.getTurns() == turn;
            int n = returns.getOrDefault(turn, 0);
            if (CASES) {
                System.err.println("combo assembled: game " + gameId(records) + " seat " + seat + " turn " + turn
                    + (withBombardment.contains(turn) ? " (bombardment)" : "") + " returns " + n
                    + (closed ? " won" : " not won that turn"));
            }
            if (withBombardment.contains(turn)) {
                t.comboBombardment++;
            }
            if (!closed) {
                t.comboNotFinished++;
            }
            if (n > 0) {
                t.comboStarted++;
                t.comboReturns += n;
                if (n >= LONG_LOOP) {
                    t.comboLong++;
                }
                if (!closed) {
                    t.comboStopped++;
                }
            }
        }
        for (var e : returns.entrySet()) {
            t.comboMaxReturns = Math.max(t.comboMaxReturns, e.getValue());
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
            cell += String.format(Locale.ROOT, " (with Bombardment %d); started %d turns (%.1f returns/turn, %d with >= %d),"
                    + " stopped %d", t.comboBombardment, t.comboStarted,
                t.comboStarted == 0 ? 0.0 : (double) t.comboReturns / t.comboStarted, t.comboLong, LONG_LOOP,
                t.comboStopped);
        }
        return cell + "; most returns in a turn " + t.comboMaxReturns + "; tutor chances " + t.comboTutorChances
            + ", piece fetched " + t.comboTutorFetched;
    }

    /**
     * ⑪ for every Yawgmoth seat, agent or not (the non-agent seat read from the public zones, reference only), with
     * the Familiar returns per turn as a histogram. Usage: DeckMetrics [--cards res/cardsfolder] log dir or file...
     */
    public static void main(String[] args) throws java.io.IOException {
        java.nio.file.Path cards = java.nio.file.Path.of("res/cardsfolder");
        List<java.nio.file.Path> inputs = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--cards")) {
                cards = java.nio.file.Path.of(args[++i]);
            } else {
                inputs.add(java.nio.file.Path.of(args[i]));
            }
        }
        BehaviorMetrics.Types types = new BehaviorMetrics.CardScripts(cards);
        Map<String, BehaviorMetrics.Tally> groups = new TreeMap<>();
        Map<String, int[]> histogram = new TreeMap<>();   // group -> turns with 1, 2-4, 5-9, 10+ returns
        Map<String, int[]> games = new TreeMap<>();       // group -> games, wins
        for (java.nio.file.Path in : inputs) {
            List<java.nio.file.Path> files;
            try (var s = java.nio.file.Files.isDirectory(in) ? java.nio.file.Files.walk(in) : java.util.stream.Stream.of(in)) {
                files = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (java.nio.file.Path f : files) {
                List<LogRecord> records = LogText.read(f);
                var h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElse(null);
                GameOver over = records.stream().filter(LogRecord::hasGameOver).map(LogRecord::getGameOver).findFirst()
                    .orElse(null);
                if (h == null || over == null) {
                    continue;
                }
                for (var p : h.getPlayersList()) {
                    if (!yawgmoth(p.getDeckName())) {
                        continue;
                    }
                    int seat = p.getSeat();
                    boolean agent = h.getAgentSeatsList().contains(seat);
                    String opp = h.getPlayersList().stream().filter(o -> o.getSeat() != seat).map(o -> o.getDeckName())
                        .findFirst().orElse("?");
                    String g = p.getDeckName() + " vs " + opp + "	" + (agent ? "agent" : "engine");
                    BehaviorMetrics.Tally t = new BehaviorMetrics.Tally();
                    yawgmoth(t, records, seat, over, types, agent);
                    groups.computeIfAbsent(g, k -> new BehaviorMetrics.Tally()).add(t);
                    int[] gw = games.computeIfAbsent(g, k -> new int[2]);
                    gw[0]++;
                    gw[1] += over.hasWinnerSeat() && over.getWinnerSeat() == seat ? 1 : 0;
                    int[] hist = histogram.computeIfAbsent(g, k -> new int[4]);
                    for (int n : returns(records, seat, types).values()) {
                        hist[n >= 10 ? 3 : n >= LONG_LOOP ? 2 : n >= 2 ? 1 : 0]++;
                    }
                }
            }
        }
        System.out.println("| matchup | seat | games | wins | ⑪ combo assembled, not finished | turns with 1 / 2-4 / 5-9 / 10+ returns |");
        System.out.println("| --- | --- | --- | --- | --- | --- |");
        for (var e : groups.entrySet()) {
            String[] k = e.getKey().split("	");
            int[] hist = histogram.get(e.getKey());
            int[] gw = games.get(e.getKey());
            System.out.println("| " + k[0] + " | " + k[1] + " | " + gw[0] + " | " + gw[1] + " | " + comboCell(e.getValue())
                + " | " + hist[0] + " / " + hist[1] + " / " + hist[2] + " / " + hist[3] + " |");
        }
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
