package magicdosa.agent.tools;

import magicdosa.agent.tools.ManaPaymentSurvey.Scripts;
import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.SpellKey;
import magicdosa.protocol.v1.Zone;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Costs that pick cards or creatures besides mana (2026-12-01 directive, mana payment survey step 3): how often they come
 * up in existing logs, how many ways each could be paid, and who chose (agent-core, Forge AI as an intended delegation,
 * or Forge AI as an unclassified call). Reads logs only.
 *
 * <ul>
 * <li>Casts by cast method (escape, evoke, bestow, a printed alternative cost) and cycling activations, per deck.</li>
 * <li>Priority candidates with such a cast method: offered vs chosen (does the player take them).</li>
 * <li>Ways to pay at each such cast, from the last priority observation: escape's "other graveyard cards with four or
 * more card types among them" and collect evidence N (minimal sets, by object and by card names), evoke's "exile a
 * green card from hand" (cards, names), casualty (no, or a creature with enough power).</li>
 * <li>Cost decisions (engine method "cost:*", keyword-cost numbers, convoke): count, candidates, decider.</li>
 * </ul>
 */
public final class AltCostSurvey {
    private AltCostSurvey() {
    }

    static final Set<String> CARD_TYPES = Set.of("Artifact", "Battle", "Creature", "Enchantment", "Instant", "Kindred",
        "Land", "Planeswalker", "Sorcery", "Tribal");

    /** Counters, by table and row. */
    static final Map<String, Map<String, long[]>> TABLES = new ConcurrentHashMap<>();
    /** Candidate counts, by table and row (for distributions). */
    static final Map<String, Map<String, List<Long>>> VALUES = new ConcurrentHashMap<>();

    static synchronized void count(String table, String row, int col) {
        long[] c = TABLES.computeIfAbsent(table, k -> new TreeMap<>()).computeIfAbsent(row, k -> new long[4]);
        c[col]++;
    }

    static synchronized void value(String table, String row, long v) {
        VALUES.computeIfAbsent(table, k -> new TreeMap<>()).computeIfAbsent(row, k -> new ArrayList<>()).add(v);
    }

    static String method(SpellKey k, Scripts scripts) {
        if (!k.hasCastMethod()) {
            return "normal";
        }
        AbilityKey m = k.getCastMethod();
        if (m.hasKeyword()) {
            return m.getKeyword().getName();
        }
        String n = scripts.name(m.getPrinted().getOracleId());
        return "printed:" + (n == null ? "?" : n) + "#" + m.getPrinted().getIndex();
    }

    static boolean interesting(String method) {
        return !method.equals("normal");
    }

    static List<String> cardTypes(GameObject g) {
        List<String> out = new ArrayList<>();
        for (String t : g.getCharacteristics().getTypesList()) {
            if (CARD_TYPES.contains(t)) {
                out.add(t.equals("Tribal") ? "Kindred" : t);
            }
        }
        return out;
    }

    static int manaValue(String name, Scripts scripts) {
        for (String l : scripts.face(name, 1)) {
            if (l.startsWith("ManaCost:")) {
                int mv = 0;
                for (String s : ManaPaymentSurvey.shards(l.substring(9))) {
                    mv += s.matches("[0-9]+") ? Integer.parseInt(s) : s.equals("X") ? 0 : 1;
                }
                return mv;
            }
        }
        return 0;
    }

    /** Minimal ways (by object, and by multiset of names) to pick cards meeting {@code ok}, at most {@code maxSize}. */
    record Ways(long byObject, long byNames) {}

    interface Pred {
        boolean ok(List<Integer> picked);
    }

    static Ways minimalSets(int n, int maxSize, Pred ok, List<String> names) {
        long[] count = {0};
        Set<String> nameSets = new HashSet<>();
        List<Integer> cur = new ArrayList<>();
        walk(0, n, maxSize, ok, cur, count, nameSets, names);
        return new Ways(count[0], nameSets.size());
    }

    private static void walk(int from, int n, int maxSize, Pred ok, List<Integer> cur, long[] count, Set<String> nameSets,
                             List<String> names) {
        if (!cur.isEmpty() && ok.ok(cur)) {
            // minimal: no card can be left out
            for (int i = 0; i < cur.size(); i++) {
                List<Integer> less = new ArrayList<>(cur);
                less.remove(i);
                if (!less.isEmpty() && ok.ok(less)) {
                    return;
                }
            }
            count[0]++;
            List<String> ns = new ArrayList<>();
            cur.forEach(i -> ns.add(names.get(i)));
            ns.sort(null);
            nameSets.add(String.join("|", ns));
            return; // a superset of a set that pays is not minimal
        }
        if (cur.size() == maxSize) {
            return;
        }
        for (int i = from; i < n; i++) {
            cur.add(i);
            walk(i + 1, n, maxSize, ok, cur, count, nameSets, names);
            cur.remove(cur.size() - 1);
        }
    }

    static String nameOf(GameObject g, Scripts scripts) {
        return ManaPaymentSurvey.nameOf(g, scripts);
    }

    static void game(List<LogRecord> records, Scripts scripts) {
        LogHeader h = records.stream().filter(LogRecord::hasHeader).map(LogRecord::getHeader).findFirst().orElse(null);
        if (h == null) {
            return;
        }
        Map<Integer, String> decks = new HashMap<>();
        for (MatchPlayer p : h.getPlayersList()) {
            decks.put(p.getSeat(), p.getDeckName());
        }
        Map<Integer, Observation> last = new HashMap<>();
        Map<Long, GameObject> seen = new HashMap<>();
        for (LogRecord r : records) {
            if (r.hasDecision()) {
                DecisionRecord d = r.getDecision();
                int seat = d.getRequest().getSeat();
                String deck = decks.getOrDefault(seat, "?");
                Observation o = d.getRequest().getObservation();
                o.getObjectsList().forEach(g -> seen.put(g.getId(), g));
                String m = d.getEngineDecision();
                if (d.getRequest().getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                    last.put(seat, o);
                    // offered alternative casts, and whether the one applied is among them
                    Set<String> offered = new HashSet<>();
                    List<Candidate> cs = d.getRequest().getCandidatesList();
                    for (Candidate c : cs) {
                        if (c.hasCastSpell()) {
                            String meth = method(c.getCastSpell().getSpell(), scripts);
                            if (interesting(meth)) {
                                offered.add(scripts.name(c.getCastSpell().getSpell().getCard().getOracleId()) + " [" + meth + "]");
                            }
                        }
                    }
                    for (String k : offered) {
                        count("offered", deck + "\t" + k, 0);
                    }
                    for (int i : d.getAppliedList()) {
                        if (i < cs.size() && cs.get(i).hasCastSpell()) {
                            String meth = method(cs.get(i).getCastSpell().getSpell(), scripts);
                            if (interesting(meth)) {
                                count("offered", deck + "\t" + scripts.name(cs.get(i).getCastSpell().getSpell().getCard()
                                    .getOracleId()) + " [" + meth + "]", 1);
                            }
                        }
                    }
                } else if (m.startsWith("cost:") || m.contains("KeywordCost") || m.contains("Convoke")
                        || m.contains("CostReduction")) {
                    String card = "?";
                    var ctx = d.getRequest().getContext();
                    if (ctx.hasSpell()) {
                        card = scripts.name(ctx.getSpell().getCard().getOracleId());
                    } else if (seen.containsKey(ctx.getSourceId())) {
                        card = nameOf(seen.get(ctx.getSourceId()), scripts);
                    }
                    String row = deck + "\t" + m.replaceAll("\\(.*", "") + "\t" + card;
                    count("costDecisions", row, d.getDecider().getNumber() >= 0 && d.getDecider().getNumber() <= 3
                        ? d.getDecider().getNumber() : 0);
                    if (d.getRequest().getCandidatesCount() > 0) {
                        value("costCandidates", row, d.getRequest().getCandidatesCount());
                    }
                }
            } else if (r.hasOpponentDecision()) {
                String m = r.getOpponentDecision().getEngineDecision();
                if (m.contains("Cost") || m.contains("Convoke")) {
                    count("opponentDecisions", decks.getOrDefault(r.getOpponentDecision().getSeat(), "?") + "\t" + m, 0);
                }
            } else if (r.hasEvent()) {
                Event e = r.getEvent();
                if (e.hasCastSpell() && e.getCastSpell().getSeat() == e.getViewerSeat()) {
                    var c = e.getCastSpell();
                    int seat = c.getSeat();
                    String deck = decks.getOrDefault(seat, "?");
                    String name = scripts.name(c.getSpell().getCard().getOracleId());
                    String meth = method(c.getSpell(), scripts);
                    count("casts", deck + "\t" + name + "\t" + meth, 0);
                    if (c.getCostIdsCount() > 0) {
                        value("castCostObjects", deck + "\t" + name + "\t" + meth, c.getCostIdsCount());
                    }
                    ways(deck, name, meth, c.getCardId(), seat, last.get(seat), scripts);
                } else if (e.hasActivateAbility() && e.getActivateAbility().getSeat() == e.getViewerSeat()) {
                    var a = e.getActivateAbility();
                    if (a.getAbility().hasKeyword()) {
                        String kw = a.getAbility().getKeyword().getName();
                        if (kw.contains("cycling")) {
                            GameObject src = seen.get(a.getSourceId());
                            count("cycling", decks.getOrDefault(a.getSeat(), "?") + "\t"
                                + (src == null ? "?" : nameOf(src, scripts)) + "\t" + kw, 0);
                        }
                    }
                }
            }
        }
    }

    /** Ways to pay the card-picking part of an alternative or additional cost, from the seat's last observation. */
    static void ways(String deck, String name, String meth, long cardId, int seat, Observation o, Scripts scripts) {
        if (o == null || name == null) {
            return;
        }
        List<GameObject> grave = new ArrayList<>();
        List<GameObject> hand = new ArrayList<>();
        List<GameObject> creatures = new ArrayList<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getOwnerSeat() == seat && g.getId() != cardId && g.getZone() == Zone.ZONE_GRAVEYARD) {
                grave.add(g);
            } else if (g.getOwnerSeat() == seat && g.getId() != cardId && g.getZone() == Zone.ZONE_HAND) {
                hand.add(g);
            } else if (g.getControllerSeat() == seat && g.getZone() == Zone.ZONE_BATTLEFIELD
                    && g.getCharacteristics().getTypesList().contains("Creature")) {
                creatures.add(g);
            }
        }
        String row = deck + "\t" + name + "\t" + meth;
        if (meth.equals("escape")) {
            // Nethergoyf: other graveyard cards with four or more card types among them
            List<List<String>> types = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (GameObject g : grave) {
                types.add(cardTypes(g));
                names.add(nameOf(g, scripts));
            }
            Ways w = minimalSets(grave.size(), 4, picked -> {
                Set<String> u = new HashSet<>();
                picked.forEach(i -> u.addAll(types.get(i)));
                return u.size() >= 4;
            }, names);
            value("ways:object", row, w.byObject());
            value("ways:names", row, w.byNames());
            value("ways:pool", row, grave.size());
        } else if (meth.equals("bestow") && name.equals("Detective's Phoenix")) {
            // collect evidence 6: exile graveyard cards with total mana value 6 or more
            List<Integer> mv = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (GameObject g : grave) {
                String n = nameOf(g, scripts);
                names.add(n);
                mv.add(n == null ? 0 : manaValue(n, scripts));
            }
            Ways w = minimalSets(grave.size(), 6, picked -> picked.stream().mapToInt(mv::get).sum() >= 6, names);
            value("ways:object", row, w.byObject());
            value("ways:names", row, w.byNames());
            value("ways:pool", row, grave.size());
        } else if (meth.equals("evoke") || meth.startsWith("printed:Force of Vigor")) {
            // Endurance's evoke / Force of Vigor: exile another green card from hand (Ingot Chewer's evoke is {R})
            if (name.equals("Endurance") || name.equals("Force of Vigor")) {
                Set<String> names = new HashSet<>();
                int n = 0;
                for (GameObject g : hand) {
                    if (g.getCharacteristics().getColorsList().contains("G")) {
                        n++;
                        names.add(nameOf(g, scripts));
                    }
                }
                value("ways:object", row, n);
                value("ways:names", row, names.size());
                value("ways:pool", row, hand.size());
            }
        } else if (name.equals("Ob Nixilis, the Adversary")) {
            // casualty X: no, or sacrifice a creature (X = up to its power)
            Set<String> names = new HashSet<>();
            for (GameObject g : creatures) {
                names.add(nameOf(g, scripts) + "/" + (g.hasPower() ? g.getPower() : 0));
            }
            value("ways:object", row, creatures.size() + 1);
            value("ways:names", row, names.size() + 1);
            value("ways:pool", row, creatures.size());
        }
    }

    static String dist(List<Long> v) {
        List<Long> s = new ArrayList<>(v);
        s.sort(null);
        double mean = s.stream().mapToLong(Long::longValue).average().orElse(0);
        return String.format(Locale.ROOT, "%d | %.2f | %d | %d | %d", s.size(), mean, s.get(s.size() / 2),
            s.get(Math.min(s.size() - 1, (int) (0.99 * s.size()))), s.get(s.size() - 1));
    }

    public static void main(String[] args) throws IOException {
        Path cards = null;
        Path out = null;
        int threads = 8;
        List<Path> dirs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--cards" -> cards = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--threads" -> threads = Integer.parseInt(args[++i]);
                default -> dirs.add(Path.of(args[i]));
            }
        }
        if (cards == null || dirs.isEmpty()) {
            System.err.println("usage: AltCostSurvey --cards <cardsfolder> [--out report.md] [--threads N] <log dir>...");
            System.exit(2);
        }
        Scripts scripts = new Scripts(cards);
        List<Path> files = new ArrayList<>();
        for (Path d : dirs) {
            try (Stream<Path> s = Files.walk(d)) {
                s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().forEach(files::add);
            }
        }
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
        for (Path f : files) {
            fs.add(pool.submit(() -> {
                try {
                    game(LogText.read(f), scripts);
                } catch (IOException e) {
                    System.err.println("unreadable " + f + ": " + e);
                }
            }));
        }
        for (var f : fs) {
            try {
                f.get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        pool.shutdown();
        List<String> lines = new ArrayList<>();
        lines.add("Logs: " + files.size() + " games from " + dirs + ".");
        String[] heads = {"offered", "deck | card [method] | priority decisions offering it | chosen",
            "casts", "deck | card | method | casts",
            "cycling", "deck | card | keyword | activations",
            "costDecisions", "deck | engine decision | card | unspecified | model | intended delegation | unintended fallback",
            "opponentDecisions", "deck | engine decision | count"};
        for (int i = 0; i < heads.length; i += 2) {
            lines.add("");
            lines.add("### " + heads[i]);
            lines.add("");
            lines.add("| " + heads[i + 1] + " |");
            lines.add("|" + " --- |".repeat(heads[i + 1].split("\\|").length));
            Map<String, long[]> t = TABLES.getOrDefault(heads[i], Map.of());
            for (var e : t.entrySet()) {
                int keyCols = e.getKey().split("\t").length;
                int valCols = heads[i + 1].split("\\|").length - keyCols;
                StringBuilder sb = new StringBuilder("| " + e.getKey().replace("\t", " | "));
                for (int c = 0; c < valCols; c++) {
                    sb.append(" | ").append(e.getValue()[c]);
                }
                lines.add(sb.append(" |").toString());
            }
        }
        for (String v : List.of("costCandidates", "castCostObjects", "ways:object", "ways:names", "ways:pool")) {
            lines.add("");
            lines.add("### " + v);
            lines.add("");
            lines.add("| row | n | mean | median | p99 | max |");
            lines.add("| --- | ---: | ---: | ---: | ---: | ---: |");
            for (var e : VALUES.getOrDefault(v, Map.of()).entrySet()) {
                lines.add("| " + e.getKey().replace("\t", " / ") + " | " + dist(e.getValue()) + " |");
            }
        }
        lines.forEach(System.out::println);
        if (out != null) {
            Files.write(out, lines, StandardCharsets.UTF_8);
        }
    }
}
