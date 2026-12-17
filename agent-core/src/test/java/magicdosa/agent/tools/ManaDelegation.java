package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaPaymentSurvey.Opt;
import magicdosa.agent.tools.ManaPaymentSurvey.ScriptCost;
import magicdosa.agent.tools.ManaPaymentSurvey.Scripts;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.Step;
import magicdosa.protocol.v1.Zone;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The mana payment steps still answered by the shadow's Forge AI (2026-12-05 measurement, "applyManaToCost" intended
 * delegations; no default changes). Reads existing logs only. For every MANA_PAYMENT decision record:
 * <ul>
 *   <li>who decided it (decider), the paid-for card and the cost left at the step, per game;</li>
 *   <li>what the candidates differ in: life (a Phyrexian symbol paid with 2 life, a source whose ability costs life:
 *       Fiery Islet), a non-plain source (a creature, a token, an exception ability), the colours made;</li>
 *   <li>per payment (a bundle of steps): every way to pay the cost left at its first asked step from the sources the
 *       payment offered (and the pool), each with what it leaves: the hand cards (and pairs of them) and the activated
 *       abilities of the seat's permanents still payable (mana only, timing ignored, X as 0, Phyrexian with life), the
 *       31 colour-set amounts of the mana left, and the life paid (Phyrexian 2, Fiery Islet 1). The way actually paid
 *       (the cast / activation event's payment) is compared with the others: a way leaving strictly more castable,
 *       more flexible mana or the same with less life marks a payment where the delegated choice lost something. A
 *       control counts the payments where some way is strictly worse than another (what a careless pick could lose).</li>
 * </ul>
 * Approximate: a multicolour source counts as one unit of any of its colours; a land played later may change what is
 * castable; what the cards could do (value) is not judged, only whether they can be paid.
 *
 * <p>Usage: {@code ManaDelegation --cards <cardsfolder> [--out report.txt] [--examples N] label=<log dir>...}
 */
public final class ManaDelegation {
    private ManaDelegation() {}

    /** Totals of one dataset. */
    static final class Tally {
        int games;
        final Map<String, Integer> byDecider = new TreeMap<>();
        final Map<String, Integer> perGame = new TreeMap<>();      // game -> delegated steps
        final Map<String, Integer> payments = new TreeMap<>();     // game -> delegated payments (bundles)
        final Map<String, Integer> byCard = new TreeMap<>();       // card | first cost -> delegated steps
        final Map<String, Integer> byChoiceSet = new TreeMap<>();  // candidate kinds -> steps
        int steps;
        int lifeChoice;
        int lifeChosenAvoidable;
        int lifeAvoided;
        int nonPlainChoice;
        int nonPlainChosenAvoidable;
        int colourChoice;
        int paymentsSeen;
        int noAfterState;
        int otherTaps;
        int actualNotFound;
        int judged;
        int tooMany;
        int creatureMatters;    // the ways tap different numbers of creatures
        int foodMatters;        // the ways sacrifice different numbers of Foods (Gilded Goose)
        int creatureAvoidable;  // a way no worse otherwise tapped fewer creatures
        int foodAvoidable;      // a way no worse otherwise kept a Food
        int dominated;          // a way no worse in every respect and better in one
        final Map<String, Integer> dominatedBy = new TreeMap<>();
        int castMatters;        // the ways to pay leave different sets of castable hand cards
        int lifeMatters;        // the ways to pay differ in life
        int lifeAvoidable;      // a way leaving at least the same castable cards paid less life
        int controlShape;       // some way's shape is covered and exceeded by another's
        int controlCast;        // some way leaves fewer castable cards than another
        int controlLife;        // some way pays more life than another leaving as many castable cards
        int shapeDiff;          // the ways leave mana of different colour shape
        int shapeWorse;         // another way leaves mana that covers the paid way's in every colour set, more in one
        final List<String> shapeExamples = new ArrayList<>();
        int tradeOff;           // another way keeps a castable card the paid way does not (and loses another)
        int lifeTradeOff;       // a way pays less life but keeps fewer castable cards
        int islet;              // payments where Fiery Islet was among the usable sources
        int isletUsed;          // ... and was used
        final Map<String, Integer> waysCount = new TreeMap<>();
        int pickLost;           // a way left a strict superset of castable hand cards
        int pickLostHand;       // ... a hand card or pair among the lost (not only an ability of a permanent)
        int pickLostInstant;    // ... an instant / flash card among the lost (the opponent's turn)
        int pickLostCastLater;  // ... and the seat cast a lost card later in the window anyway
        final Map<String, Integer> lostCards = new TreeMap<>();
        final List<String> examples = new ArrayList<>();
        final List<String> tradeExamples = new ArrayList<>();
    }

    static final Set<String> PAINLANDS = Set.of("Adarkar Wastes", "Battlefield Forge", "Caves of Koilos", "Llanowar Wastes",
        "Shivan Reef", "Sulfurous Springs", "Underground River", "Yavimaya Coast", "Brushland", "Karplusan Forest",
        "City of Brass", "Mana Confluence");

    static final boolean DEBUG = Boolean.getBoolean("md.debug");
    static int debugged;

    /** A hand card's cost, or an activated ability of a permanent ({@code tapSource}: the ability taps its own source). */
    record Item(String label, String oracle, boolean instant, List<Integer> specific, int generic, long tapSource) {
        Item(String label, String oracle, boolean instant, List<Integer> specific, int generic) {
            this(label, oracle, instant, specific, generic, 0);
        }
    }

    public static void main(String[] args) throws IOException {
        Path cards = null;
        Path out = null;
        int exampleCap = 40;
        Map<String, Path> sets = new java.util.LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--cards" -> cards = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--examples" -> exampleCap = Integer.parseInt(args[++i]);
                default -> {
                    int eq = args[i].indexOf('=');
                    sets.put(args[i].substring(0, eq), Path.of(args[i].substring(eq + 1)));
                }
            }
        }
        Scripts scripts = new Scripts(cards);
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, Path> set : sets.entrySet()) {
            Map<String, Tally> decks = new TreeMap<>(); // by the paying seat's deck; each seat is a game of its deck
            List<Path> files;
            try (Stream<Path> s = Files.walk(set.getValue())) {
                files = s.filter(p -> p.getFileName().toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path f : files) {
                List<LogRecord> records = magicdosa.agent.shadow.GameRecord.read(f);
                for (Map.Entry<Integer, Tally> e : seats(records, decks).entrySet()) {
                    e.getValue().games++;
                    game(set.getValue().relativize(f).toString().replace('\\', '/') + " seat " + e.getKey(), records, scripts,
                        e.getValue(), exampleCap, e.getKey());
                }
            }
            decks.forEach((deck, t) -> lines.addAll(report(set.getKey() + " / " + deck, set.getValue(), t)));
        }
        String text = String.join("\n", lines) + "\n";
        System.out.print(text);
        if (out != null) {
            Files.writeString(out, text, StandardCharsets.UTF_8);
        }
    }

    /** Each agent seat's tally: its deck's. */
    static Map<Integer, Tally> seats(List<LogRecord> records, Map<String, Tally> decks) {
        var h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElseThrow();
        Map<Integer, Tally> out = new TreeMap<>();
        for (int seat : h.getAgentSeatsList()) {
            String deck = h.getPlayersList().stream().filter(p -> p.getSeat() == seat).map(p -> p.getDeckName()).findFirst().orElse("?");
            out.put(seat, decks.computeIfAbsent(deck, k -> new Tally()));
        }
        return out;
    }

    static String deciderName(DecisionRecord d) {
        if (d.getDecider() == Decider.DECIDER_INTENDED_DELEGATION) {
            return "intended delegation (shadow Forge AI)";
        }
        return d.getDecider().name().replace("DECIDER_", "").toLowerCase(java.util.Locale.ROOT);
    }

    static int chosen(DecisionRecord d) {
        if (d.hasResponse() && d.getResponse().getChosenCount() > 0) {
            return d.getResponse().getChosen(0);
        }
        return d.getAppliedCount() > 0 ? d.getApplied(0) : -1;
    }

    static GameObject object(Observation o, long id) {
        for (GameObject g : o.getObjectsList()) {
            if (g.getId() == id) {
                return g;
            }
        }
        return null;
    }

    static String paidFor(DecisionRequest r, Scripts scripts) {
        GameObject g = object(r.getObservation(), r.getContext().getSourceId());
        String n = g == null ? null : ManaPaymentSurvey.nameOf(g, scripts);
        if (n == null && r.getContext().hasSpell()) {
            n = scripts.name(r.getContext().getSpell().getCard().getOracleId());
        }
        if (n == null) {
            n = "?";
        }
        if (r.getContext().hasAbility()) {
            n += " (ability)";
        }
        return n;
    }

    /** A candidate's kind, as text, and its colour mask, life and non-plain flags. */
    record Kind(String text, int mask, int life, boolean nonPlain, boolean source, List<Long> ids) {}

    static Kind kind(Candidate c, Observation o, Scripts scripts) {
        if (c.getPayLife()) {
            return new Kind("2 life", 0, 2, false, false, List.of());
        }
        if (c.hasPoolMana()) {
            return new Kind("pool " + c.getPoolMana().getColor(), ManaPaymentSurvey.bits(c.getPoolMana().getColor()), 0, false,
                false, List.of());
        }
        if (c.hasManaSource()) {
            var m = c.getManaSource();
            int mask = 0;
            StringBuilder col = new StringBuilder();
            for (var u : m.getProducedList()) {
                mask |= ManaPaymentSurvey.bits(u.getColor());
                col.append(u.getColor());
            }
            GameObject g = m.getSourceIdsCount() > 0 ? object(o, m.getSourceIds(0)) : null;
            String name = g == null ? "?" : ManaPaymentSurvey.nameOf(g, scripts);
            String types = g == null ? null : ManaPaymentSurvey.typesOf(g, scripts);
            boolean creature = types != null && types.contains("Creature");
            boolean nonPlain = creature || (g != null && g.getToken()) || m.getLife() > 0 || PAINLANDS.contains(name)
                || (types != null && !types.contains("Land"));
            int life = m.getLife() + (PAINLANDS.contains(name) && (mask & ManaPaymentSurvey.C) == 0 ? 1 : 0);
            return new Kind(name + (m.getSourceIdsCount() > 1 ? " x" + m.getSourceIdsCount() : "") + " " + col
                + (life > 0 ? " (" + life + " life)" : ""), mask, life, nonPlain, true, m.getSourceIdsList());
        }
        if (c.hasPass()) {
            return new Kind("do not pay", 0, 0, false, false, List.of());
        }
        return new Kind("other", 0, 0, false, false, List.of());
    }

    /** The seat's untapped mana units (one per source, its colours; a source making N makes N), with pool units. */
    static Map<Long, List<Integer>> units(Observation o, int seat, Scripts scripts, boolean legendary) {
        Set<String> landTypes = new HashSet<>();
        int foods = 0;
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == seat) {
                String t = ManaPaymentSurvey.typesOf(g, scripts);
                if (t != null && List.of(t.split(" ")).contains("Food")) {
                    foods++;
                }
                if (t != null && t.contains("Land")) {
                    landTypes.addAll(List.of(t.split(" ")));
                }
            }
        }
        var ctx = new ManaPaymentSurvey.Ctx(landTypes, 1, false, false, false, false, legendary, false, foods);
        Map<Long, List<Integer>> out = new java.util.LinkedHashMap<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() != Zone.ZONE_BATTLEFIELD || g.getControllerSeat() != seat) {
                continue;
            }
            List<Opt> opts = ManaPaymentSurvey.options(ManaPaymentSurvey.nameOf(g, scripts), ManaPaymentSurvey.typesOf(g, scripts),
                g, ctx, Map.of());
            if (opts == null) {
                continue;
            }
            int mask = 0;
            int amount = 1;
            for (Opt op : opts) {
                if (!op.filter()) {
                    mask |= op.mask();
                    amount = Math.max(amount, op.amount());
                }
            }
            if (mask != 0) {
                List<Integer> u = new ArrayList<>();
                for (int k = 0; k < amount; k++) {
                    u.add(mask);
                }
                out.put(g.getId(), u);
            }
        }
        long pseudo = -1;
        if (o.getPlayersCount() > seat) {
            for (PoolMana p : o.getPlayers(seat).getManaPoolList()) {
                List<Integer> u = new ArrayList<>();
                for (int k = 0; k < Math.max(1, p.getAmount()); k++) {
                    u.add(ManaPaymentSurvey.bits(p.getColor()));
                }
                out.put(pseudo--, u);
            }
        }
        return out;
    }

    /** Cards of the four decks whose activated abilities with a mana cost are used from the hand. */
    static final Set<String> HAND_ABILITIES = Set.of("Otawara, Soaring City", "Boseiju, Who Endures", "Troll of Khazad-dum");

    static List<Item> hand(Observation o, int seat, Scripts scripts) {
        List<Item> out = new ArrayList<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() != Zone.ZONE_HAND || g.getOwnerSeat() != seat) {
                continue;
            }
            String name = ManaPaymentSurvey.nameOf(g, scripts);
            String types = ManaPaymentSurvey.typesOf(g, scripts);
            if (name == null || types == null || types.contains("Land")) {
                continue;
            }
            boolean flash = scripts.script(name).stream().anyMatch(l -> l.startsWith("K:Flash"));
            boolean instant = types.contains("Instant") || flash;
            List<ScriptCost> costs = scripts.spellCosts(name, Math.max(1, g.getFace()));
            for (int k = 0; k < costs.size(); k++) {
                List<Integer> specific = new ArrayList<>();
                int generic = 0;
                for (String s : costs.get(k).shards()) {
                    if (s.matches("[0-9]+")) {
                        generic += Integer.parseInt(s);
                    } else if (s.equals("X") || (s.length() == 2 && s.endsWith("P"))) {
                        // X as 0; Phyrexian paid with life
                    } else {
                        specific.add(ManaPaymentSurvey.bits(s));
                    }
                }
                out.add(new Item(name + (k > 0 ? " (alt cost " + k + ")" : ""), g.getOracleId(), instant, specific, generic));
            }
        }
        // activated abilities with a mana cost of the seat's permanents (Fiery Islet's draw, equip, ...)
        for (GameObject g : o.getObjectsList()) {
            String name = ManaPaymentSurvey.nameOf(g, scripts);
            if (name == null) {
                continue;
            }
            // an ability used from the hand (channel, landcycling) counts for the card in hand, never on the battlefield
            boolean fromHand = HAND_ABILITIES.contains(name);
            if (fromHand ? g.getZone() != Zone.ZONE_HAND || g.getOwnerSeat() != seat
                    : g.getZone() != Zone.ZONE_BATTLEFIELD || g.getControllerSeat() != seat) {
                continue;
            }
            List<ScriptCost> costs = scripts.abilityCosts(name);
            for (int k = 0; k < costs.size(); k++) {
                List<Integer> specific = new ArrayList<>();
                int generic = 0;
                for (String s : costs.get(k).shards()) {
                    if (s.matches("[0-9]+")) {
                        generic += Integer.parseInt(s);
                    } else if (!s.equals("X") && !(s.length() == 2 && s.endsWith("P"))) {
                        specific.add(ManaPaymentSurvey.bits(s));
                    }
                }
                out.add(new Item(name + "#" + g.getId() + " ability" + (costs.size() > 1 ? " " + (k + 1) : ""), g.getOracleId(), true,
                    specific, generic, costs.get(k).usesSource() && !fromHand ? g.getId() : -g.getId()));
            }
        }
        return out;
    }

    /** Whether the units left pay the item (an ability that taps its source needs that source untapped, not spent). */
    static boolean pays(Item it, Map<Long, List<Integer>> units) {
        List<Integer> all = new ArrayList<>();
        for (Map.Entry<Long, List<Integer>> e : units.entrySet()) {
            if (it.tapSource() > 0 && e.getKey() == it.tapSource()) {
                continue;
            }
            all.addAll(e.getValue());
        }
        if (it.tapSource() > 0 && !units.containsKey(it.tapSource()) && !untappedNonSource.contains(it.tapSource())) {
            return false;
        }
        return ManaPaymentSurvey.pays(all, it.specific(), it.generic());
    }

    /** Permanents with an ability that taps them and no mana ability (not in the unit map): untapped, set per payment. */
    static Set<Long> untappedNonSource = Set.of();

    static String base(String label) {
        int i = label.indexOf(" (alt cost");
        return i < 0 ? label : label.substring(0, i);
    }

    static Set<String> castable(List<Item> hand, Map<Long, List<Integer>> units) {
        List<Integer> all = new ArrayList<>();
        units.values().forEach(all::addAll);
        Set<String> out = new LinkedHashSet<>();
        for (Item it : hand) {
            if (pays(it, units)) {
                out.add(it.label());
            }
        }
        // two hand cards together (different cards; the cheaper cost of each)
        for (int a = 0; a < hand.size(); a++) {
            for (int b = a + 1; b < hand.size(); b++) {
                Item x = hand.get(a);
                Item y = hand.get(b);
                if (x.tapSource() != 0 || y.tapSource() != 0) {
                    continue; // pairs of hand cards only
                }
                if (!x.label().equals(y.label()) && base(x.label()).equals(base(y.label()))) {
                    continue; // one card's two costs (or two copies' different costs: left out)
                }
                List<Integer> spec = new ArrayList<>(x.specific());
                spec.addAll(y.specific());
                if (ManaPaymentSurvey.pays(all, spec, x.generic() + y.generic())) {
                    out.add(x.label() + " + " + y.label());
                }
            }
        }
        return out;
    }

    /** For each of the 31 colour sets, how many units left can make a colour of it (the available mana's shape). */
    static int[] coverage(Map<Long, List<Integer>> units) {
        int[] c = new int[32];
        for (int set = 1; set < 32; set++) {
            for (List<Integer> u : units.values()) {
                for (int m : u) {
                    if ((m & set) != 0) {
                        c[set]++;
                    }
                }
            }
        }
        return c;
    }

    static boolean covers(int[] a, int[] b) {
        for (int i = 1; i < 32; i++) {
            if (a[i] < b[i]) {
                return false;
            }
        }
        return true;
    }

    static void game(String game, List<LogRecord> records, Scripts scripts, Tally t, int exampleCap, int onlySeat) {
        List<DecisionRecord> decisions = new ArrayList<>();
        List<magicdosa.protocol.v1.Event> events = new ArrayList<>();
        for (LogRecord r : records) {
            if (r.getRecordCase() == LogRecord.RecordCase.EVENT) {
                events.add(r.getEvent());
            }
            if (r.getRecordCase() == LogRecord.RecordCase.DECISION && r.getDecision().hasRequest()) {
                decisions.add(r.getDecision());
            }
        }
        // the log writes a cast's priority record after the steps asked inside it: go by decision ID (the asking order)
        decisions.sort(java.util.Comparator.comparingLong(d -> d.getRequest().getDecisionId()));
        Map<Long, String> bundleCost = new HashMap<>();
        Map<Long, List<Integer>> bundleSteps = new java.util.LinkedHashMap<>();
        for (int i = 0; i < decisions.size(); i++) {
            DecisionRecord d = decisions.get(i);
            DecisionRequest r = d.getRequest();
            if (r.getType() != DecisionType.DECISION_TYPE_MANA_PAYMENT || r.getSeat() != onlySeat) {
                continue;
            }
            t.byDecider.merge(deciderName(d), 1, Integer::sum);
            if (d.getDecider() != Decider.DECIDER_INTENDED_DELEGATION) {
                continue;
            }
            int seat = r.getSeat();
            long bundle = r.hasBundle() ? r.getBundle().getId() : r.getDecisionId();
            String card = paidFor(r, scripts);
            boolean first = !bundleCost.containsKey(bundle);
            bundleCost.putIfAbsent(bundle, r.getContext().getManaCost());
            t.steps++;
            t.perGame.merge(game, 1, Integer::sum);
            if (first) {
                t.payments.merge(game, 1, Integer::sum);
            }
            t.byCard.merge(card + " | " + bundleCost.get(bundle), 1, Integer::sum);
            Observation o = r.getObservation();
            List<Kind> kinds = new ArrayList<>();
            for (Candidate c : r.getCandidatesList()) {
                kinds.add(kind(c, o, scripts));
            }
            int c = chosen(d);
            if (c < 0 || c >= kinds.size()) {
                continue;
            }
            Kind pick = kinds.get(c);
            List<String> kindTexts = kinds.stream().map(k -> k.text().replaceAll(" x[0-9]+", "")).sorted().toList();
            t.byChoiceSet.merge(String.join(" / ", kindTexts), 1, Integer::sum);
            boolean lifeDiff = kinds.stream().map(Kind::life).distinct().count() > 1;
            if (lifeDiff) {
                t.lifeChoice++;
                boolean noLifeAlt = kinds.stream().anyMatch(k -> k.life() == 0 && (k.source() || k.text().startsWith("pool")));
                if (pick.life() > 0 && noLifeAlt) {
                    t.lifeChosenAvoidable++;
                } else if (pick.life() == 0) {
                    t.lifeAvoided++;
                }
            }
            if (kinds.stream().anyMatch(Kind::nonPlain)) {
                t.nonPlainChoice++;
                if (pick.nonPlain() && kinds.stream().anyMatch(k -> k.source() && !k.nonPlain())) {
                    t.nonPlainChosenAvoidable++;
                }
            }
            if (kinds.stream().filter(k -> k.mask() != 0).map(Kind::mask).distinct().count() > 1) {
                t.colourChoice++;
            }
            bundleSteps.computeIfAbsent(bundle, b -> new ArrayList<>()).add(i);
        }
        for (List<Integer> steps : bundleSteps.values()) {
            payment(game, decisions, events, steps, scripts, t, exampleCap);
        }
    }

    /** A way to pay the whole payment: the sources it spends, the life it pays, the hand cards still castable after. */
    record Way(Set<Long> spent, int life, int phyLife, Set<String> castable, int[] coverage, int creatures, int foods) {
        /** At least as good in every respect counted (castable cards, colours left, life, creatures tapped, Foods). */
        boolean noWorse(Way b) {
            return castable.containsAll(b.castable) && (java.util.Arrays.equals(coverage, b.coverage) || covers(coverage, b.coverage))
                && life <= b.life && creatures <= b.creatures && foods <= b.foods;
        }
    }

    /**
     * Mystic Gate makes {C}, or with another source of W or U feeding its filter W / U: as one unit of C, W or U where
     * such a source is there too (approximate: what feeds it could also change between W and U).
     */
    static Map<Long, List<Integer>> filtered(Map<Long, List<Integer>> units, Map<Long, String> names) {
        Map<Long, List<Integer>> out = new java.util.LinkedHashMap<>(units);
        int wu = ManaPaymentSurvey.bits("WU");
        for (long id : units.keySet()) {
            if ("Mystic Gate".equals(names.get(id)) && units.entrySet().stream().anyMatch(e -> e.getKey() != id
                    && e.getValue().stream().anyMatch(m -> (m & wu) != 0))) {
                out.put(id, List.of(ManaPaymentSurvey.C | wu));
            }
        }
        return out;
    }

    /** Mana symbols of a cost text ("{1}{R}", "{R/P}", "{W/U}"): specific masks, Phyrexian masks, generic. */
    static Object[] parse(String cost) {
        List<Integer> specific = new ArrayList<>();
        List<Integer> phy = new ArrayList<>();
        int generic = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^}]*)}").matcher(cost);
        while (m.find()) {
            String s = m.group(1);
            if (s.matches("[0-9]+")) {
                generic += Integer.parseInt(s);
            } else if (s.equals("X")) {
                // nothing left for X once it is announced
            } else if (s.endsWith("/P")) {
                phy.add(ManaPaymentSurvey.bits(s.substring(0, 1)));
            } else if (s.matches("2/[WUBRG]")) {
                specific.add(ManaPaymentSurvey.bits(s.substring(2))); // approximate: paid with the colour
            } else {
                specific.add(ManaPaymentSurvey.bits(s.replace("/", "")));
            }
        }
        return new Object[] {specific, phy, generic};
    }

    static final Set<String> LIFE_SOURCES = Set.of("Fiery Islet", "City of Brass");

    /**
     * One delegated payment (a bundle): every way to pay its cost (from the first asked step: its cost left and the
     * seat's untapped sources then, restricted to the sources the payment's steps offered and the pool) against the way
     * paid (the sources untapped at the first step and tapped at the seat's next request outside the payment).
     */
    @SuppressWarnings("unchecked")
    static void payment(String game, List<DecisionRecord> decisions, List<magicdosa.protocol.v1.Event> events, List<Integer> steps, Scripts scripts, Tally t, int exampleCap) {
        DecisionRequest first = decisions.get(steps.get(0)).getRequest();
        int seat = first.getSeat();
        long bundle = first.hasBundle() ? first.getBundle().getId() : first.getDecisionId();
        Observation o = first.getObservation();
        String card = paidFor(first, scripts);
        t.paymentsSeen++;
        int afterAt = steps.get(steps.size() - 1) + 1;
        // the sources the payment spent: the seat's own cast / activation / trigger event for the paid-for object
        long src = first.getContext().getSourceId();
        List<magicdosa.protocol.v1.ManaPayment> paid = null;
        for (magicdosa.protocol.v1.Event e : events) {
            if (e.getViewerSeat() != seat || e.getSeq() < first.getAppliedSeq()) {
                continue;
            }
            if (e.hasCastSpell() && e.getCastSpell().getSeat() == seat
                    && (e.getCastSpell().getSpellId() == src || e.getCastSpell().getCardId() == src)) {
                paid = e.getCastSpell().getPaymentList();
            } else if (e.hasActivateAbility() && e.getActivateAbility().getSeat() == seat
                    && (e.getActivateAbility().getSourceId() == src || e.getActivateAbility().getAbilityId() == src)) {
                paid = e.getActivateAbility().getPaymentList();
            } else if (e.hasTriggerStacked() && e.getTriggerStacked().getSeat() == seat
                    && e.getTriggerStacked().getAbilityId() == src) {
                paid = e.getTriggerStacked().getPaymentList();
            }
            if (paid != null) {
                break;
            }
        }
        if (paid == null) {
            t.noAfterState++;
            if (DEBUG && debugged++ < 10) {
                System.err.println("no event " + game + " B" + bundle + " src " + src + " " + card);
            }
            return;
        }
        Set<Long> offered = new HashSet<>();
        int lifePicked = 0;
        for (int s : steps) {
            DecisionRecord d = decisions.get(s);
            for (Candidate c : d.getRequest().getCandidatesList()) {
                if (c.hasManaSource()) {
                    offered.addAll(c.getManaSource().getSourceIdsList());
                }
            }
            int c = chosen(d);
            if (c >= 0 && c < d.getRequest().getCandidatesCount() && d.getRequest().getCandidates(c).getPayLife()) {
                lifePicked += 2;
            }
        }
        GameObject paidObject = object(o, src);
        String paidTypes = paidObject == null ? null : ManaPaymentSurvey.typesOf(paidObject, scripts);
        boolean legendary = !first.getContext().hasAbility() && paidTypes != null && paidTypes.contains("Legendary");
        Map<Long, List<Integer>> before = units(o, seat, scripts, legendary); // what can pay (Halfling: any colour for a legend)
        Map<Long, List<Integer>> plain = units(o, seat, scripts, false);      // what is left for other cards
        Set<Long> untapped = new HashSet<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_BATTLEFIELD && g.getControllerSeat() == seat && !g.getTapped() && !before.containsKey(g.getId())) {
                untapped.add(g.getId());
            }
        }
        untappedNonSource = untapped;
        List<Long> usable = new ArrayList<>();
        for (long id : before.keySet()) {
            if (id < 0 || offered.contains(id)) {
                usable.add(id);
            }
        }
        Set<Long> spentActually = new HashSet<>();
        for (magicdosa.protocol.v1.ManaPayment m : paid) {
            if (m.hasAbility()) {
                spentActually.add(m.getAbility().getSourceId());
            }
        }
        if (!usable.containsAll(spentActually)) {
            t.otherTaps++; // something else was tapped too (a later cost, an effect): not judged
            return;
        }
        Object[] cost = parse(first.getContext().getManaCost());
        List<Integer> specific = (List<Integer>) cost[0];
        List<Integer> phy = (List<Integer>) cost[1];
        int generic = (Integer) cost[2];
        List<Item> hand = hand(o, seat, scripts); // the paid-for card is on the stack already
        Map<Long, String> names = new HashMap<>();
        for (long id : usable) {
            GameObject g = object(o, id);
            names.put(id, g == null ? "pool" : ManaPaymentSurvey.nameOf(g, scripts));
        }
        for (long id : before.keySet()) {
            GameObject g = object(o, id);
            names.putIfAbsent(id, g == null ? "pool" : ManaPaymentSurvey.nameOf(g, scripts));
        }
        Set<Long> creatureSources = new HashSet<>();
        for (long id : usable) {
            GameObject g = object(o, id);
            String ty = g == null ? null : ManaPaymentSurvey.typesOf(g, scripts);
            if (ty != null && List.of(ty.split(" ")).contains("Creature")) {
                creatureSources.add(id);
            }
        }
        // sources of one name and the same colours are interchangeable: only the first k of each kind are spent
        Map<String, List<Long>> alike = new java.util.LinkedHashMap<>();
        for (long id : usable) {
            alike.computeIfAbsent(names.get(id) + before.get(id) + (id < 0 ? id : ""), k -> new ArrayList<>()).add(id);
        }
        usable.clear();
        alike.values().forEach(usable::addAll);
        int[] prev = new int[usable.size()]; // the alike source before this one, or -1
        for (int k = 0; k < prev.length; k++) {
            prev[k] = -1;
            for (List<Long> g : alike.values()) {
                if (k > 0 && g.contains(usable.get(k)) && g.contains(usable.get(k - 1))) {
                    prev[k] = k - 1;
                }
            }
        }
        List<Way> ways = new ArrayList<>();
        int n = usable.size();
        if (n > 20) {
            t.tooMany++;
            return;
        }
        masks:
        for (int mask = 0; mask < (1 << n); mask++) {
            for (int k = 0; k < n; k++) {
                if ((mask & (1 << k)) != 0 && prev[k] >= 0 && (mask & (1 << prev[k])) == 0) {
                    continue masks;
                }
            }
            List<Integer> u = new ArrayList<>();
            Map<Long, List<Integer>> used = new java.util.LinkedHashMap<>();
            Set<Long> spent = new HashSet<>();
            int life = 0;
            for (int k = 0; k < n; k++) {
                if ((mask & (1 << k)) != 0) {
                    long id = usable.get(k);
                    spent.add(id);
                    used.put(id, before.get(id));
                    if (LIFE_SOURCES.contains(names.get(id))) {
                        life++;
                    }
                }
            }
            filtered(used, names).values().forEach(u::addAll);
            for (int p = 0; p < (1 << phy.size()); p++) {
                List<Integer> spec = new ArrayList<>(specific);
                int lifeP = 0;
                for (int k = 0; k < phy.size(); k++) {
                    if ((p & (1 << k)) != 0) {
                        lifeP += 2;
                    } else {
                        spec.add(phy.get(k));
                    }
                }
                if (u.size() == spec.size() + generic && ManaPaymentSurvey.pays(u, spec, generic)) {
                    Map<Long, List<Integer>> rest = new java.util.LinkedHashMap<>(plain);
                    rest.keySet().removeAll(spent);
                    rest = filtered(rest, names);
                    int goose = (int) spent.stream().filter(id -> "Gilded Goose".equals(names.get(id))).count();
                    ways.add(new Way(spent, life + lifeP, lifeP, castable(hand, rest), coverage(rest),
                        (int) spent.stream().filter(creatureSources::contains).count(), goose));
                }
            }
        }
        Set<Long> spentKnown = new HashSet<>(spentActually);
        Way actual = null;
        for (Way w : ways) {
            Set<Long> real = new HashSet<>(w.spent());
            real.removeIf(id -> id < 0);
            if (kinds(real, names, before).equals(kinds(spentKnown, names, before)) && (actual == null || w.phyLife() == lifePicked)) {
                actual = w;
            }
        }
        if (actual == null) {
            t.actualNotFound++;
            if (DEBUG && debugged++ < 10) {
                System.err.println("not found " + game + " B" + bundle + " cost " + first.getContext().getManaCost() + " usable "
                    + usable + " spent " + spentActually + " ways " + ways.stream().map(Way::spent).toList());
            }
            return;
        }
        t.judged++;
        boolean creatureControl = false;
        boolean foodControl = false;
        for (Way a : ways) {
            for (Way b : ways) {
                creatureControl |= a.creatures() != b.creatures();
                foodControl |= a.foods() != b.foods();
            }
        }
        t.creatureMatters += creatureControl ? 1 : 0;
        t.foodMatters += foodControl ? 1 : 0;
        Way dominating = null;
        for (Way w : ways) {
            if (w.noWorse(actual) && !actual.noWorse(w)) {
                dominating = w;
            }
            if (w.noWorse(actual) && w.creatures() < actual.creatures()) {
                t.creatureAvoidable++;
                break;
            }
        }
        for (Way w : ways) {
            if (w.noWorse(actual) && w.foods() < actual.foods()) {
                t.foodAvoidable++;
                break;
            }
        }
        if (dominating != null) {
            t.dominated++;
            t.dominatedBy.merge(card + ": " + spentText(actual, names) + " -> " + spentText(dominating, names)
                + (dominating.life() < actual.life() ? " life" : "") + (dominating.creatures() < actual.creatures() ? " creature" : "")
                + (dominating.foods() < actual.foods() ? " Food" : "")
                + (dominating.castable().size() > actual.castable().size() ? " castable" : "")
                + (covers(dominating.coverage(), actual.coverage()) && !java.util.Arrays.equals(dominating.coverage(), actual.coverage())
                    ? " colours" : ""), 1, Integer::sum);
        }
        Set<Set<String>> sets = new HashSet<>();
        Set<Integer> lives = new HashSet<>();
        for (Way w : ways) {
            sets.add(w.castable());
            lives.add(w.life());
        }
        if (sets.size() > 1) {
            t.castMatters++;
        }
        if (lives.size() > 1) {
            t.lifeMatters++;
        }
        t.waysCount.merge(ways.size() >= 5 ? "5+" : String.valueOf(ways.size()), 1, Integer::sum);
        if (names.containsValue("Fiery Islet")) {
            t.islet++;
            if (actual.spent().stream().anyMatch(id -> "Fiery Islet".equals(names.get(id)))) {
                t.isletUsed++;
            }
        }
        boolean trade = false;
        boolean lifeTrade = false;
        for (Way w : ways) {
            Set<String> extra = new HashSet<>(w.castable());
            extra.removeAll(actual.castable());
            if (!extra.isEmpty() && !w.castable().containsAll(actual.castable())) {
                trade = true;
                if (t.tradeExamples.size() < exampleCap) {
                    t.tradeExamples.add(game + " B" + bundle + " turn " + o.getGame().getTurn()
                        + (o.getGame().getActiveSeat() == seat ? " (own)" : " (opponent's)") + ": paying " + card + " "
                        + first.getContext().getManaCost() + " with " + spentText(actual, names) + " left " + actual.castable()
                        + "; " + spentText(w, names) + " would leave " + w.castable());
                }
            }
            if (w.life() < actual.life() && !w.castable().containsAll(actual.castable())) {
                lifeTrade = true;
            }
        }
        if (trade) {
            t.tradeOff++;
        }
        boolean shapeDiff = false;
        boolean shapeWorse = false;
        for (Way w : ways) {
            if (!java.util.Arrays.equals(w.coverage(), actual.coverage())) {
                shapeDiff = true;
                if (covers(w.coverage(), actual.coverage())) {
                    shapeWorse = true; // another way leaves mana at least as able in every colour set, more in one
                }
            }
        }
        if (shapeDiff) {
            t.shapeDiff++;
        }
        // control: does some way lose against another at all (what a careless pick could lose)
        boolean anyShapeWorse = false;
        boolean anyCastWorse = false;
        boolean anyLifeWorse = false;
        for (Way a : ways) {
            for (Way b : ways) {
                if (a == b) {
                    continue;
                }
                if (!java.util.Arrays.equals(a.coverage(), b.coverage()) && covers(b.coverage(), a.coverage())) {
                    anyShapeWorse = true;
                }
                if (b.castable().containsAll(a.castable()) && b.castable().size() > a.castable().size()) {
                    anyCastWorse = true;
                }
                if (b.castable().containsAll(a.castable()) && b.life() < a.life()) {
                    anyLifeWorse = true;
                }
            }
        }
        t.controlShape += anyShapeWorse ? 1 : 0;
        t.controlCast += anyCastWorse ? 1 : 0;
        t.controlLife += anyLifeWorse ? 1 : 0;
        if (shapeWorse) {
            t.shapeWorse++;
            if (t.shapeExamples.size() < exampleCap) {
                t.shapeExamples.add(game + " B" + bundle + " turn " + o.getGame().getTurn() + ": paying " + card + " "
                    + first.getContext().getManaCost() + " with " + spentText(actual, names) + "; castable after " + actual.castable());
            }
        }
        if (lifeTrade) {
            t.lifeTradeOff++;
        }
        Way better = null;
        Way lessLife = null;
        for (Way w : ways) {
            if (w.castable().containsAll(actual.castable()) && w.castable().size() > actual.castable().size()
                    && (better == null || w.castable().size() > better.castable().size())) {
                better = w;
            }
            if (w.castable().containsAll(actual.castable()) && w.life() < actual.life()) {
                lessLife = w;
            }
        }
        if (lessLife != null) {
            t.lifeAvoidable++;
            if (t.examples.size() < exampleCap) {
                t.examples.add(game + " B" + bundle + " turn " + o.getGame().getTurn() + ": paying " + card + " "
                    + first.getContext().getManaCost() + " paid " + actual.life() + " life, " + lessLife.life()
                    + " was enough (" + spentText(actual, names) + " vs " + spentText(lessLife, names) + ")");
            }
        }
        if (better != null) {
            t.pickLost++;
            Set<String> lost = new LinkedHashSet<>(better.castable());
            lost.removeAll(actual.castable());
            t.pickLostHand += lost.stream().anyMatch(x -> !x.contains(" ability")) ? 1 : 0;
            boolean instant = false;
            boolean later = false;
            for (String s : lost) {
                boolean pairInstant = false;
                for (String part : s.split(" \\+ ")) { // a single card, or two cast together
                    Item it = hand.stream().filter(h -> h.label().equals(part)).findFirst().orElseThrow();
                    pairInstant |= it.instant();
                    later |= castLater(decisions, afterAt, seat, it.oracle(), o);
                }
                instant |= pairInstant;
                t.lostCards.merge(s + (pairInstant ? " [instant]" : ""), 1, Integer::sum);
            }
            if (instant) {
                t.pickLostInstant++;
            }
            if (later) {
                t.pickLostCastLater++;
            }
            if (t.examples.size() < exampleCap) {
                t.examples.add(game + " B" + bundle + " turn " + o.getGame().getTurn()
                    + (o.getGame().getActiveSeat() == seat ? " (own)" : " (opponent's)") + " "
                    + o.getGame().getStep().name().replace("STEP_", "") + ": paying " + card + " "
                    + first.getContext().getManaCost() + " with " + spentText(actual, names) + " left castable "
                    + actual.castable() + "; " + spentText(better, names) + " would leave " + better.castable()
                    + (later ? " (a lost card was cast later anyway)" : ""));
            }
        }
    }

    /** The sources as a multiset of name and colours. */
    static List<String> kinds(Set<Long> ids, Map<Long, String> names, Map<Long, List<Integer>> units) {
        return ids.stream().map(id -> names.get(id) + units.get(id)).sorted().toList();
    }

    static String spentText(Way w, Map<Long, String> names) {
        return w.spent().stream().map(id -> names.getOrDefault(id, "?")).sorted().toList().toString();
    }

    /** Whether the seat cast that card after the payment, before its lands untap (its next turn). */
    static boolean castLater(List<DecisionRecord> decisions, int from, int seat, String oracle, Observation at) {
        int turn = at.getGame().getTurn();
        int last = turn + (at.getGame().getActiveSeat() == seat ? 1 : 0);
        for (int j = Math.max(0, from); j < decisions.size(); j++) {
            DecisionRecord d = decisions.get(j);
            DecisionRequest q = d.getRequest();
            if (q.getObservation().getGame().getTurn() > last) {
                break;
            }
            if (q.getSeat() != seat || q.getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                continue;
            }
            int c = chosen(d);
            if (c >= 0 && c < q.getCandidatesCount() && q.getCandidates(c).hasCastSpell()
                    && q.getCandidates(c).getCastSpell().getSpell().getCard().getOracleId().equals(oracle)) {
                return true;
            }
        }
        return false;
    }

    static String pct(int a, int b) {
        return b == 0 ? "-" : String.format(java.util.Locale.ROOT, "%.1f%%", 100.0 * a / b);
    }

    static List<String> report(String label, Path dir, Tally t) {
        List<String> l = new ArrayList<>();
        l.add("===== " + label + " (" + dir + ")");
        l.add("games " + t.games + ", games with a delegated payment step " + t.perGame.size());
        l.add("MANA_PAYMENT records by decider: " + t.byDecider);
        int pay = t.payments.values().stream().mapToInt(Integer::intValue).sum();
        l.add("delegated steps " + t.steps + " in " + pay + " payments; per game: mean "
            + String.format(java.util.Locale.ROOT, "%.2f", t.games == 0 ? 0 : (double) t.steps / t.games) + " steps, "
            + String.format(java.util.Locale.ROOT, "%.2f", t.games == 0 ? 0 : (double) pay / t.games) + " payments");
        List<Integer> per = new ArrayList<>(t.perGame.values());
        for (int g = t.perGame.size(); g < t.games; g++) {
            per.add(0);
        }
        per.sort(null);
        if (!per.isEmpty()) {
            l.add("steps per game: min " + per.get(0) + ", median " + per.get(per.size() / 2) + ", max " + per.get(per.size() - 1));
        }
        l.add("");
        l.add("by paid-for card | cost at the payment's first asked step (steps):");
        t.byCard.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
            .forEach(e -> l.add(String.format(java.util.Locale.ROOT, "  %5d  %s", e.getValue(), e.getKey())));
        l.add("");
        l.add("by candidate set (steps):");
        t.byChoiceSet.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(25)
            .forEach(e -> l.add(String.format(java.util.Locale.ROOT, "  %5d  %s", e.getValue(), e.getKey())));
        l.add("");
        l.add("what the candidates differ in (of " + t.steps + " steps):");
        l.add("  colours made differ      " + t.colourChoice + " (" + pct(t.colourChoice, t.steps) + ")");
        l.add("  life differs             " + t.lifeChoice + " (" + pct(t.lifeChoice, t.steps) + "); life paid with a"
            + " no-life alternative " + t.lifeChosenAvoidable + ", no-life pick " + t.lifeAvoided);
        l.add("  a non-plain source       " + t.nonPlainChoice + " (" + pct(t.nonPlainChoice, t.steps)
            + "); non-plain picked over a plain land " + t.nonPlainChosenAvoidable);
        l.add("");
        l.add("whole-payment check (every way to pay the payment's cost from its first asked step; hand castability after it,"
            + " mana only, timing ignored):");
        l.add("  payments " + t.paymentsSeen + ", judged " + t.judged + "; not judged: no later request " + t.noAfterState
            + ", other sources tapped meanwhile " + t.otherTaps + ", paid way not among the ways " + t.actualNotFound);
        l.add("  the ways differ in what the hand can still cast: " + t.castMatters + " (" + pct(t.castMatters, t.judged)
            + "); differ in life: " + t.lifeMatters + " (" + pct(t.lifeMatters, t.judged) + ")");
        l.add("  paid way left fewer castable cards than another way: " + t.pickLost + " (" + pct(t.pickLost, t.judged)
            + "), a hand card or pair among them " + t.pickLostHand + ", an instant/flash card or ability among them " + t.pickLostInstant + ", a lost card cast later in the window anyway "
            + t.pickLostCastLater);
        l.add("  paid more life than a way leaving the same castable cards: " + t.lifeAvoidable);
        l.add("  trade-off (another way keeps a different castable card): " + t.tradeOff + "; a way paying less life keeps"
            + " fewer castable cards: " + t.lifeTradeOff);
        l.add("  Fiery Islet usable in " + t.islet + " payments, used in " + t.isletUsed);
        l.add("  ways differ in creatures tapped " + t.creatureMatters + ", avoidable creature tapped " + t.creatureAvoidable
            + "; in Foods " + t.foodMatters + ", avoidable Food " + t.foodAvoidable + "; too many sources " + t.tooMany);
        l.add("  DOMINATED (another way no worse in castable, colours, life, creatures, Foods, and better in one): " + t.dominated
            + " (" + pct(t.dominated, t.judged) + ")");
        t.dominatedBy.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(25)
            .forEach(e -> l.add(String.format(java.util.Locale.ROOT, "    %5d  %s", e.getValue(), e.getKey())));
        l.add("  number of ways to pay: " + t.waysCount);
        l.add("  control (some way is strictly worse than another, so a careless pick could lose): fewer castable cards "
            + t.controlCast + ", more life " + t.controlLife + ", less flexible colour shape " + t.controlShape);
        l.add("  colour shape of the mana left (31 colour-set amounts) differs between ways: " + t.shapeDiff
            + "; another way leaves a shape covering the paid way's and more (hand ignored): " + t.shapeWorse);
        if (!t.lostCards.isEmpty()) {
            l.add("  cards lost (alternative-swaps): " + t.lostCards);
        }
        if (!t.shapeExamples.isEmpty()) {
            l.add("");
            l.add("colour-shape examples (another way leaves more flexible mana):");
            t.shapeExamples.forEach(e -> l.add("  " + e));
        }
        if (!t.tradeExamples.isEmpty()) {
            l.add("");
            l.add("trade-off examples:");
            t.tradeExamples.forEach(e -> l.add("  " + e));
        }
        if (!t.examples.isEmpty()) {
            l.add("");
            l.add("examples:");
            t.examples.forEach(e -> l.add("  " + e));
        }
        l.add("");
        return l;
    }
}
