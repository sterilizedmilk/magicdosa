package magicdosa.agent.tools;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.Zone;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Per sideboard card, what a set of game logs did with it (random sideboarding 12-14, coordinator: a per-card coverage
 * table): how often it was sided in (applied sideboard swaps), entered its owner's hand, was cast, had an ability
 * activated, left the stack other than back to hand (resolved, or countered), the decisions tied to it that fell
 * back or were refused (a chosen candidate naming it), and the priority decisions that offered casting it. Counts come
 * from each seat's own stream; a card also in a main deck counts those copies too.
 *
 * <pre>SideboardCoverage &lt;decks dir&gt; &lt;log dir&gt;... (working directory forge/forge-gui)</pre>
 */
public final class SideboardCoverage {

    private static final String[] COLUMNS = {"sided in", "to hand", "cast", "activated", "left stack", "fallback", "refused",
        "offered"};

    public static void main(String[] args) throws Exception {
        CardKeys keys = ForgeTestSetup.keys();
        Map<String, String> sideboard = new LinkedHashMap<>(); // oracle -> "name (deck)"
        try (Stream<Path> s = Files.list(Path.of(args[0]))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".dck")).sorted().toList()) {
                Deck d = DeckFiles.load(f.toFile());
                if (d.has(DeckSection.Sideboard)) {
                    for (PaperCard pc : d.get(DeckSection.Sideboard).toFlatList()) {
                        String o = keys.oracleIdByName(pc.getName());
                        String deck = f.getFileName().toString().replace(".dck", "");
                        sideboard.merge(o, pc.getName() + " (" + deck + ")",
                            (a, b) -> a.contains(deck) ? a : a.replace(")", ", " + deck + ")"));
                    }
                }
            }
        }
        Map<String, int[]> count = new LinkedHashMap<>();
        sideboard.keySet().forEach(o -> count.put(o, new int[COLUMNS.length]));
        int games = 0;
        for (int a = 1; a < args.length; a++) {
            List<Path> logs;
            try (Stream<Path> s = Files.walk(Path.of(args[a]))) {
                logs = s.filter(p -> p.toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path log : logs) {
                List<LogRecord> records;
                try {
                    records = LogText.read(log);
                } catch (Exception e) {
                    System.err.println("skipped " + log + ": " + e);
                    continue;
                }
                games++;
                game(records, count);
            }
        }
        System.out.println("sideboard coverage: " + games + " games in " + (args.length - 1) + " folder(s)");
        System.out.println(String.format("%-48s", "card") + String.join(" | ", COLUMNS));
        sideboard.forEach((o, name) -> {
            int[] c = count.get(o);
            StringBuilder b = new StringBuilder(String.format("%-48s", name));
            for (int i = 0; i < c.length; i++) {
                b.append(String.format("%" + COLUMNS[i].length() + "d", c[i])).append(i + 1 < c.length ? " | " : "");
            }
            System.out.println(b);
        });
    }

    private static void game(List<LogRecord> records, Map<String, int[]> count) {
        Map<Integer, Map<Long, String>> ids = new HashMap<>(); // viewer seat -> entity ID -> oracle
        Map<Integer, Map<Long, String>> spells = new HashMap<>(); // viewer -> spell ID on the stack -> oracle
        for (LogRecord r : records) {
            if (r.hasSnapshot()) {
                remember(ids, r.getSnapshot().getSeat(), r.getSnapshot().getObservation(), count, true);
            } else if (r.hasDecision()) {
                DecisionRecord d = r.getDecision();
                int seat = d.getRequest().getSeat();
                remember(ids, seat, d.getRequest().getObservation(), count, false);
                if (d.getRequest().getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                    java.util.Set<String> offered = new java.util.HashSet<>();
                    for (Candidate c : d.getRequest().getCandidatesList()) {
                        if (c.hasCastSpell()) {
                            offered.add(ids.get(seat).get(c.getCastSpell().getCardId()));
                        }
                    }
                    offered.forEach(o -> add(count, o, 7));
                }
                if (d.getRequest().getType() == DecisionType.DECISION_TYPE_SIDEBOARD) {
                    for (int i : d.getAppliedList()) {
                        Candidate c = d.getRequest().getCandidates(i);
                        if (c.hasSideboardSwap()) {
                            add(count, c.getSideboardSwap().getInOracleId(), 0);
                        }
                    }
                }
                boolean fallback = d.getDecider() == Decider.DECIDER_UNINTENDED_FALLBACK;
                boolean refused = !d.getRejection().isEmpty();
                if (fallback || refused) {
                    List<Integer> chosen = new ArrayList<>(d.getAppliedList());
                    if (d.hasResponse()) {
                        chosen.addAll(d.getResponse().getChosenList());
                    }
                    for (int i : chosen) {
                        if (i < d.getRequest().getCandidatesCount()) {
                            String o = oracleOf(ids.get(seat), d.getRequest().getCandidates(i));
                            add(count, o, fallback ? 5 : 6);
                        }
                    }
                }
            } else if (r.hasEvent()) {
                Event e = r.getEvent();
                int v = e.getViewerSeat();
                Map<Long, String> m = ids.computeIfAbsent(v, k -> new HashMap<>());
                if (e.hasZoneMove()) {
                    var z = e.getZoneMove();
                    if (!z.getOracleId().isEmpty()) {
                        m.put(z.getId(), z.getOracleId());
                    }
                    if (z.getTo() == Zone.ZONE_HAND && z.getOwnerSeat() == v && !z.getOracleId().isEmpty()) {
                        add(count, z.getOracleId(), 1);
                    }
                    String spell = spells.computeIfAbsent(v, k -> new HashMap<>()).remove(z.getPrevId());
                    if (spell != null && z.getFrom() == Zone.ZONE_STACK && z.getTo() != Zone.ZONE_HAND) {
                        add(count, spell, 4);
                    }
                } else if (e.hasObjectCreated() && !e.getObjectCreated().getOracleId().isEmpty()) {
                    m.put(e.getObjectCreated().getId(), e.getObjectCreated().getOracleId());
                } else if (e.hasCastSpell() && e.getCastSpell().getSeat() == v) {
                    String o = e.getCastSpell().getSpell().getCard().getOracleId();
                    add(count, o, 2);
                    spells.computeIfAbsent(v, k -> new HashMap<>()).put(e.getCastSpell().getSpellId(), o);
                } else if (e.hasActivateAbility() && e.getActivateAbility().getSeat() == v) {
                    add(count, m.get(e.getActivateAbility().getSourceId()), 3);
                }
            }
        }
    }

    /** IDs and oracles of `o`; the first observation of a seat (its opening state) counts its hand. */
    private static void remember(Map<Integer, Map<Long, String>> ids, int seat, Observation o, Map<String, int[]> count,
                                 boolean snapshot) {
        Map<Long, String> m = ids.computeIfAbsent(seat, k -> new HashMap<>());
        for (GameObject g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty()) {
                m.put(g.getId(), g.getOracleId());
            }
        }
    }

    private static String oracleOf(Map<Long, String> m, Candidate c) {
        if (m == null) {
            return null;
        }
        if (c.hasCastSpell()) {
            return m.get(c.getCastSpell().getCardId());
        }
        if (c.hasActivateAbility()) {
            return m.get(c.getActivateAbility().getSourceId());
        }
        if (c.hasSideboardSwap()) {
            return c.getSideboardSwap().getInOracleId();
        }
        return null;
    }

    private static void add(Map<String, int[]> count, String oracle, int column) {
        int[] c = oracle == null ? null : count.get(oracle);
        if (c != null) {
            c[column]++;
        }
    }
}
