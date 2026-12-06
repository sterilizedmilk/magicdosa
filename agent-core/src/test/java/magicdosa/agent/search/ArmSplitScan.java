package magicdosa.agent.search;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import magicdosa.agent.shadow.GameRecord;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Measurement (search-redundant-1206 item C): over game logs, root decisions whose candidates are the same action on
 * the same card (no IDs) yet get different {@link CanonicalKey#contentName}s, and which GameObject fields differ.
 * {@code ArmSplitScan <log dir or file>...}
 */
public final class ArmSplitScan {
    public static void main(String[] args) throws Exception {
        List<Path> files = new ArrayList<>();
        for (String a : args) {
            Path p = Path.of(a);
            if (Files.isDirectory(p)) {
                try (var s = Files.walk(p)) {
                    s.filter(f -> f.toString().endsWith(".pb.gz")).sorted().forEach(files::add);
                }
            } else {
                files.add(p);
            }
        }
        Map<String, Integer> byFields = new TreeMap<>();
        Map<String, String> example = new HashMap<>();
        Map<String, Integer> pairs = new TreeMap<>();
        int roots = 0;
        int splitRoots = 0;
        int mergedNew = 0;
        int splitRootsNew = 0;
        for (Path f : files) {
            List<LogRecord> recs = GameRecord.read(f);
            for (int seat = 1; seat <= 2; seat++) {
                GameRecord g = GameRecord.of(f, recs, seat);
                for (GameRecord.Decision d : g.decisions) {
                    DecisionRequest r = d.record().getRequest();
                    if (!ForgeSearchGame.ROOTS.contains(r.getType()) && !ForgeSearchGame.INNER_ROOTS.contains(r.getType())) {
                        continue;
                    }
                    roots++;
                    Map<Long, GameObject> objs = new HashMap<>();
                    for (GameObject o : r.getObservation().getObjectsList()) {
                        objs.put(o.getId(), o);
                    }
                    Map<String, List<Integer>> plain = new HashMap<>();
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        plain.computeIfAbsent(plainName(r.getCandidates(i), objs), k -> new ArrayList<>()).add(i);
                    }
                    boolean split = false;
                    TreeSet<String> before = new TreeSet<>();
                    TreeSet<String> after = new TreeSet<>();
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        before.add(CanonicalKey.contentName(r, r.getCandidates(i)));
                        after.add(CanonicalKey.armName(r, r.getCandidates(i)));
                    }
                    for (List<Integer> same : plain.values()) {
                        if (same.size() < 2) {
                            continue;
                        }
                        Candidate a = r.getCandidates(same.get(0));
                        for (int k = 1; k < same.size(); k++) {
                            Candidate b = r.getCandidates(same.get(k));
                            if (CanonicalKey.contentName(r, a).equals(CanonicalKey.contentName(r, b))) {
                                continue;
                            }
                            split = true;
                            GameObject oa = objs.get(objId(a));
                            GameObject ob = objs.get(objId(b));
                            String key = oa == null || ob == null ? "(object missing)"
                                : oa.getZone() + " " + diff(oa, ob);
                            byFields.merge(key, 1, Integer::sum);
                            example.putIfAbsent(key, f.getFileName() + " d" + r.getDecisionId() + " " + r.getType());
                        }
                    }
                    if (split) {
                        splitRoots++;
                    }
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        for (int j = i + 1; j < r.getCandidatesCount(); j++) {
                            Candidate a = r.getCandidates(i);
                            Candidate b = r.getCandidates(j);
                            boolean was = CanonicalKey.contentName(r, a).equals(CanonicalKey.contentName(r, b));
                            boolean now = CanonicalKey.armName(r, a).equals(CanonicalKey.armName(r, b));
                            if (was != now) {
                                GameObject o = objs.get(objId(a));
                                String k = (now ? "newly merged " : "newly split ") + r.getType().name().replace("DECISION_TYPE_", "")
                                    + " " + (o == null ? "?" : o.getZone() + " " + o.getCharacteristics().getName());
                                pairs.merge(k, 1, Integer::sum);
                            }
                        }
                    }
                    mergedNew += before.size() - after.size();
                    if (after.size() < before.size()) {
                        splitRootsNew++;
                    }
                }
            }
        }
        System.out.println("root-type decisions " + roots + ", with same-card arms split " + splitRoots);
        byFields.forEach((k, v) -> System.out.println(v + "\t" + k + "\t e.g. " + example.get(k)));
        pairs.forEach((k, v) -> System.out.println(v + "	" + k));
        System.out.println("armName: roots with newly merged arms " + splitRootsNew + ", arms merged " + mergedNew);
    }

    private static long objId(Candidate c) {
        List<Long> ids = new ArrayList<>();
        CanonicalKey.idsOf(c, ids);
        return ids.isEmpty() ? 0 : ids.get(0);
    }

    /** The candidate without IDs, with its first object's oracle_id. */
    private static String plainName(Candidate c, Map<Long, GameObject> objs) {
        GameObject o = objs.get(objId(c));
        return com.google.protobuf.TextFormat.shortDebugString(CanonicalKey.renumber(c, Map.of()))
            + "|" + (o == null ? "?" : o.getOracleId() + "/" + o.getZone());
    }

    private static String diff(Message a, Message b) {
        TreeSet<String> out = new TreeSet<>();
        TreeSet<FieldDescriptor> fields = new TreeSet<>(java.util.Comparator.comparing(FieldDescriptor::getNumber));
        fields.addAll(a.getAllFields().keySet());
        fields.addAll(b.getAllFields().keySet());
        for (FieldDescriptor f : fields) {
            if (f.getName().equals("id")) {
                continue;
            }
            Object x = a.hasField(f) || f.isRepeated() ? a.getField(f) : null;
            Object y = b.hasField(f) || f.isRepeated() ? b.getField(f) : null;
            if (!java.util.Objects.equals(x, y)) {
                out.add(f.getName());
            }
        }
        return out.toString();
    }
}
