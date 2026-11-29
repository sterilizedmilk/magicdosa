package magicdosa.agent.encoder;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import magicdosa.agent.search.CombatFeatures;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.StackItem;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Which decision-request fields reach the network (design 관측·행동 "망 입력 목록": compared once per generation). Every
 * leaf field of {@link DecisionRequest} is changed in turn on logged requests (and, where no logged request has it, on
 * requests with the field filled in); a field whose change never changes the encoder's output is unread. Unread fields
 * are reported in two lists: the expected ones (bookkeeping, debugging text, inputs deferred by decision, each with its
 * reason) and the others, which are what a generation's check looks at.
 *
 * <pre>InputCoverage &lt;log dir or .pb.gz&gt;... [--per-type N]</pre> (about 60 logs, spread over the inputs, are read)
 * Requests are taken as agent-core encoded them (with the combat summary and available mana their answers recorded).
 */
public final class InputCoverage {
    private InputCoverage() {
    }

    /** Unread on purpose (path prefix -> reason). */
    static final Map<String, String> EXPECTED = new LinkedHashMap<>();

    static {
        for (String p : List.of("protocol_version", "game_id", "decision_id", "applied_seq", "seed", "bundle")) {
            EXPECTED.put(p, "bookkeeping");
        }
        EXPECTED.put("rejections", "refusal count and refused answers are not inputs (design: 뺀)");
        EXPECTED.put("observation.viewer_seat", "equals seat");
        EXPECTED.put("context.engine_prompt", "debugging text");
        EXPECTED.put("candidates.option.label", "debugging text");
        EXPECTED.put("observation.effects.description", "debugging text");
        EXPECTED.put("observation.match.match_id", "identifier");
        EXPECTED.put("observation.match.players.deck_name", "identifier");
        EXPECTED.put("observation.match.players.deck_version", "identifier");
        EXPECTED.put("observation.objects.characteristics.name", "the card embedding (oracle_id) names it");
        EXPECTED.put("observation.objects.characteristics.power", "printed P/T: the card embedding; current P/T is read");
        EXPECTED.put("observation.objects.characteristics.toughness", "printed P/T: the card embedding; current P/T is read");
        EXPECTED.put("observation.objects.characteristics.keywords.params", "keyword parameters (ward cost, ...) not encoded");
        EXPECTED.put("observation.objects.granted_abilities", "deferred 2026-11-29 (부여된 능력)");
        EXPECTED.put("constraints.required_ids", "deferred 2026-11-29 (선택 제약)");
        EXPECTED.put("constraints.pair_limits", "deferred 2026-11-29 (선택 제약)");
        EXPECTED.put("observation.players.mana_pool.restriction", "deferred 2026-11-29 (마나 풀 사용 제한)");
        EXPECTED.put("candidates.pool_mana.restriction", "deferred 2026-11-29 (마나 풀 사용 제한)");
        EXPECTED.put("candidates.pool_mana.persists", "deferred 2026-11-29 (마나 풀 지속)");
        EXPECTED.put("observation.potential_casts.spell", "potential casts flag their source token (2026-11-29 directive); which spell or ability is not encoded");
        EXPECTED.put("observation.potential_casts.ability", "potential casts flag their source token (2026-11-29 directive); which spell or ability is not encoded");
        EXPECTED.put("observation.players.mana_pool.persists", "deferred 2026-11-29 (마나 풀 지속)");
        EXPECTED.put("observation.players.mana_pool.source_id", "deferred 2026-11-29 (마나 풀)");
        EXPECTED.put("observation.objects.library_position.bottom_group.group", "a group number is a label; its size is read");
        EXPECTED.put("observation.objects.token_fallback", "read for a token without a Scryfall oracle_id only (not in these logs; EncoderTest.attributesManaAndFlags)");
        EXPECTED.put("observation.players.designations.name", "deferred 2026-11-29 (지정 종류); the count is read");
        EXPECTED.put("observation.players.designations.value", "deferred 2026-11-29 (지정 종류)");
        EXPECTED.put("observation.players.designations.text", "deferred 2026-11-29 (지정 종류)");
        EXPECTED.put("observation.players.designations.source_id", "deferred 2026-11-29 (지정 종류)");
    }

    public static void main(String[] args) throws Exception {
        int perType = 30;
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--per-type")) {
                perType = Integer.parseInt(args[++i]);
            } else {
                inputs.add(Path.of(args[i]));
            }
        }
        List<DecisionRequest> samples = samples(inputs, perType);
        Report r = run(new Encoder(Vocab.load()), samples);
        System.out.print(r.text(samples.size()));
    }

    /** Up to {@code perType} requests of each decision type, as agent-core encoded them. */
    static List<DecisionRequest> samples(List<Path> inputs, int perType) throws Exception {
        Map<Integer, List<DecisionRequest>> byType = new TreeMap<>();
        List<Path> files = new ArrayList<>();
        for (Path p : inputs) {
            if (Files.isDirectory(p)) {
                try (Stream<Path> s = Files.walk(p)) {
                    s.filter(f -> f.toString().endsWith(".pb.gz")).sorted().forEach(files::add);
                }
            } else {
                files.add(p);
            }
        }
        int stride = Math.max(1, files.size() / 60); // at most about 60 logs, spread over the inputs
        for (int fi = 0; fi < files.size(); fi += stride) {
            Path f = files.get(fi);
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(f)))) {
                LogRecord rec;
                while ((rec = LogRecord.parseDelimitedFrom(in)) != null) {
                    if (!rec.hasDecision() || !rec.getDecision().hasRequest()) {
                        continue;
                    }
                    var d = rec.getDecision();
                    List<DecisionRequest> l = byType.computeIfAbsent(d.getRequest().getTypeValue(), k -> new ArrayList<>());
                    if (l.size() < perType) {
                        l.add(CombatFeatures.asEncoded(d.getRequest(), d.getResponse()));
                    }
                }
            }
        }
        List<DecisionRequest> out = new ArrayList<>();
        byType.values().forEach(out::addAll);
        return out;
    }

    /** The outcome per leaf path. */
    record Report(Map<String, Boolean> read, Map<String, Boolean> seen, java.util.Set<String> untested) {
        String text(int samples) {
            StringBuilder sb = new StringBuilder();
            List<String> expected = new ArrayList<>(), unexpected = new ArrayList<>(), ok = new ArrayList<>();
            for (var e : read.entrySet()) {
                String note = untested.contains(e.getKey()) ? "  (could not be tested: a oneof holds another member)"
                    : seen.get(e.getKey()) ? "" : "  (not in the samples; tested filled in)";
                if (e.getValue()) {
                    ok.add(e.getKey() + note);
                } else {
                    String why = reason(e.getKey());
                    (why == null ? unexpected : expected).add(e.getKey() + (why == null ? "" : "  -- " + why) + note);
                }
            }
            sb.append("InputCoverage: ").append(samples).append(" requests, ").append(read.size())
                .append(" leaf fields: ").append(ok.size()).append(" read, ").append(expected.size())
                .append(" unread as expected, ").append(unexpected.size()).append(" unread otherwise\n");
            sb.append("\n== unread, not expected (review these) ==\n");
            unexpected.forEach(s -> sb.append("  ").append(s).append('\n'));
            sb.append("\n== unread, expected ==\n");
            expected.forEach(s -> sb.append("  ").append(s).append('\n'));
            sb.append("\n== read ==\n");
            ok.forEach(s -> sb.append("  ").append(s).append('\n'));
            return sb.toString();
        }
    }

    static String reason(String path) {
        for (var e : EXPECTED.entrySet()) {
            if (path.equals(e.getKey()) || path.startsWith(e.getKey() + ".")) {
                return e.getValue();
            }
        }
        return null;
    }

    static Report run(Encoder encoder, List<DecisionRequest> samples) {
        List<List<FieldDescriptor>> paths = new ArrayList<>();
        leaves(DecisionRequest.getDescriptor(), new ArrayList<>(), paths);
        Map<String, Boolean> read = new TreeMap<>(), seen = new TreeMap<>();
        java.util.Set<String> untested = new java.util.TreeSet<>();
        List<String> baselines = new ArrayList<>();
        for (DecisionRequest q : samples) {
            baselines.add(look(encoder, q));
        }
        for (List<FieldDescriptor> path : paths) {
            String name = name(path);
            boolean changed = false;
            boolean present = false;
            boolean tested = false;
            for (int i = 0; i < samples.size() && !changed; i++) {
                DecisionRequest q = samples.get(i);
                present |= has(q, path, 0);
                DecisionRequest base = (DecisionRequest) mutate(q, path, 0, ids(q), false);
                DecisionRequest m = (DecisionRequest) mutate(q, path, 0, ids(q), true);
                if (m.equals(base)) {
                    continue; // the path cannot be filled in here (a oneof holds another member)
                }
                tested = true;
                try {
                    String before = base.equals(q) ? baselines.get(i) : look(encoder, base);
                    changed = !look(encoder, m).equals(before);
                } catch (RuntimeException e) {
                    changed = true; // the encoder looked at it (and refused the changed value)
                }
            }
            read.put(name, changed);
            seen.put(name, present);
            if (!tested) {
                untested.add(name);
            }
        }
        return new Report(read, seen, untested);
    }

    /** Leaf field paths below {@code d} (a message type does not repeat along a path). */
    static void leaves(Descriptor d, List<FieldDescriptor> prefix, List<List<FieldDescriptor>> out) {
        for (FieldDescriptor f : d.getFields()) {
            List<FieldDescriptor> p = new ArrayList<>(prefix);
            p.add(f);
            if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                boolean cycle = prefix.stream().anyMatch(x -> x.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                    && x.getMessageType() == f.getMessageType()) || f.getMessageType() == d && !prefix.isEmpty();
                if (!cycle && p.size() < 8) {
                    leaves(f.getMessageType(), p, out);
                }
            } else if (f.getJavaType() != FieldDescriptor.JavaType.BYTE_STRING) {
                out.add(p);
            }
        }
    }

    static String name(List<FieldDescriptor> path) {
        StringBuilder sb = new StringBuilder();
        for (FieldDescriptor f : path) {
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(f.getName());
        }
        return sb.toString();
    }

    /** Whether the field is set (non-empty) anywhere along the path in {@code m}. */
    static boolean has(Message m, List<FieldDescriptor> path, int i) {
        FieldDescriptor f = path.get(i);
        if (f.isRepeated()) {
            int n = m.getRepeatedFieldCount(f);
            if (i == path.size() - 1) {
                return n > 0;
            }
            for (int k = 0; k < n; k++) {
                if (has((Message) m.getRepeatedField(f, k), path, i + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (!m.hasField(f)) {
            return false;
        }
        return i == path.size() - 1 || has((Message) m.getField(f), path, i + 1);
    }

    /**
     * {@code m} with the path's messages filled in where missing (a new element of a repeated field when none can hold
     * the path; ID fields of a new message point at an existing entity) and, with {@code change}, every occurrence of
     * the leaf changed. The same call without {@code change} is the baseline the change is compared with.
     */
    static Message mutate(Message m, List<FieldDescriptor> path, int i, List<Long> ids, boolean change) {
        FieldDescriptor f = path.get(i);
        if (!canHold(m, path, i)) {
            return m;
        }
        Message.Builder b = m.toBuilder();
        if (i == path.size() - 1) {
            if (!change) {
                return m;
            }
            if (f.isRepeated()) {
                int n = m.getRepeatedFieldCount(f);
                if (n == 0) {
                    b.addRepeatedField(f, changed(f, null, ids));
                } else {
                    for (int k = 0; k < n; k++) {
                        b.setRepeatedField(f, k, changed(f, m.getRepeatedField(f, k), ids));
                    }
                }
            } else {
                b.setField(f, changed(f, m.getField(f), ids));
            }
            return b.build();
        }
        if (f.isRepeated()) {
            int n = m.getRepeatedFieldCount(f);
            boolean any = false;
            for (int k = 0; k < n; k++) {
                Message e = (Message) m.getRepeatedField(f, k);
                if (canHold(e, path, i + 1)) {
                    any = true;
                    b.setRepeatedField(f, k, mutate(e, path, i + 1, ids, change));
                }
            }
            if (!any) {
                // no element can hold the path (empty, or each one is another member of a oneof): add one that does
                b.addRepeatedField(f, mutate(fresh(b.newBuilderForField(f), ids, path.get(i + 1)), path, i + 1, ids, change));
            }
        } else {
            Message child = m.hasField(f) ? (Message) m.getField(f) : fresh(b.newBuilderForField(f), ids, path.get(i + 1));
            b.setField(f, mutate(child, path, i + 1, ids, change));
        }
        return b.build();
    }

    /** Whether the path can be filled in below {@code m} without replacing another member of a oneof. */
    static boolean canHold(Message m, List<FieldDescriptor> path, int i) {
        FieldDescriptor f = path.get(i);
        var oneof = f.getRealContainingOneof();
        if (oneof != null && m.hasOneof(oneof) && !m.hasField(f)) {
            return false;
        }
        if (i == path.size() - 1 || !f.isRepeated() && !m.hasField(f)) {
            return true;
        }
        if (f.isRepeated()) {
            return true; // an element that cannot hold it is joined by one that can
        }
        return canHold((Message) m.getField(f), path, i + 1);
    }

    /** A new message whose plain ID fields name an existing entity (so a filled-in reference resolves). */
    static Message fresh(Message.Builder b, List<Long> ids, FieldDescriptor next) {
        if (ids.isEmpty()) {
            return b.build();
        }
        Descriptor d = b.getDescriptorForType();
        for (FieldDescriptor f : d.getFields()) {
            String n = f.getName();
            if (f.isRepeated() || f == next || next != null && f.getRealContainingOneof() != null
                    && f.getRealContainingOneof() == next.getRealContainingOneof()) {
                continue; // the path goes through it, or through another member of its oneof
            }
            if (f.getJavaType() == FieldDescriptor.JavaType.LONG && (n.equals("id") || n.endsWith("_id"))
                    && (f.getRealContainingOneof() == null || d == magicdosa.protocol.v1.ObjectRef.getDescriptor())) {
                b.setField(f, ids.get(0));
            } else if (f.getJavaType() == FieldDescriptor.JavaType.INT
                    && (n.equals("amount") || n.equals("count") || n.equals("total"))) {
                b.setField(f, 1); // a filled-in amount of one, so what it qualifies (a colour) counts
            } else if (f.getJavaType() == FieldDescriptor.JavaType.STRING && (n.equals("color") || n.equals("colors"))) {
                b.setField(f, "W");
            } else if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                    && f.getMessageType() == magicdosa.protocol.v1.ObjectRef.getDescriptor() && f.getRealContainingOneof() == null) {
                b.setField(f, fresh(b.newBuilderForField(f), ids, null)); // a reference that resolves
            }
        }
        return b.build();
    }

    /** A different value of the same kind (an entity reference moves to another existing entity). */
    static Object changed(FieldDescriptor f, Object v, List<Long> ids) {
        String n = f.getName();
        switch (f.getJavaType()) {
            case BOOLEAN:
                return v == null || !(Boolean) v;
            case ENUM: {
                EnumValueDescriptor e = (EnumValueDescriptor) v;
                var values = f.getEnumType().getValues();
                int at = e == null ? 0 : values.indexOf(e);
                return values.get((at + 1) % values.size());
            }
            case FLOAT:
                return (v == null ? 0f : (Float) v) + 0.5f;
            case DOUBLE:
                return (v == null ? 0d : (Double) v) + 0.5d;
            case STRING: {
                String s = v == null ? "" : (String) v;
                if (s.matches("[WUBRGC]+")) {
                    StringBuilder sb = new StringBuilder();
                    for (char c : s.toCharArray()) {
                        sb.append("UBRGWW".charAt("WUBRGC".indexOf(c)));
                    }
                    return sb.toString();
                }
                if (n.equals("color") || n.equals("colors")) {
                    return "W";
                }
                if (s.contains("{") || n.equals("mana_cost")) {
                    return s + "{1}";
                }
                return s + "x";
            }
            case INT:
            case LONG: {
                boolean ref = n.equals("id") || n.endsWith("_id") || n.endsWith("_ids") || n.equals("card_id");
                long cur = v == null ? 0 : ((Number) v).longValue();
                long next;
                if (n.endsWith("seat")) {
                    next = cur == 0 ? 1 : 0;
                } else if (ref && !ids.isEmpty()) {
                    next = ids.get(0) == cur && ids.size() > 1 ? ids.get(1) : ids.get(0);
                } else {
                    next = cur + 1;
                }
                return f.getJavaType() == FieldDescriptor.JavaType.INT ? (Object) (int) next : (Object) next;
            }
            default:
                throw new IllegalArgumentException(f.getFullName());
        }
    }

    /** Entity IDs the request names: objects that are tokens of the encoding first, then stack items and effects. */
    static List<Long> ids(DecisionRequest q) {
        List<Long> out = new ArrayList<>();
        for (GameObject g : q.getObservation().getObjectsList()) {
            boolean token = g.getZone() != magicdosa.protocol.v1.Zone.ZONE_STACK
                && !(g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY && g.getOracleId().isEmpty());
            if (token) {
                out.add(g.getId());
            }
        }
        for (StackItem s : q.getObservation().getStackList()) {
            out.add(s.getId());
        }
        q.getObservation().getEffectsList().forEach(e -> out.add(e.getId()));
        return out;
    }

    /**
     * What the encoder made of {@code q} and the vocabulary misses it looked up while doing so: two values that both
     * miss the vocabulary give the same index, but the lookup shows the field was read.
     */
    static String look(Encoder encoder, DecisionRequest q) {
        Map<String, Long> before = encoder.vocab().oovValues();
        String out = fingerprint(encoder.encode(q));
        Map<String, Long> missed = new TreeMap<>();
        encoder.vocab().oovValues().forEach((k, n) -> {
            long d = n - before.getOrDefault(k, 0L);
            if (d > 0) {
                missed.put(k, d);
            }
        });
        return out + missed;
    }

    static String fingerprint(Encoder.Encoded e) {
        return Arrays.toString(e.global()) + Arrays.toString(e.tokenKind()) + Arrays.toString(e.tokenCard())
            + Arrays.toString(e.tokenKey()) + Arrays.toString(e.tokenFeat()) + Arrays.toString(e.attrToken())
            + Arrays.toString(e.attrString()) + Arrays.toString(e.attrValue()) + Arrays.toString(e.relSrc())
            + Arrays.toString(e.relDst()) + Arrays.toString(e.relKind()) + Arrays.toString(e.deckCard())
            + Arrays.toString(e.deckCount()) + Arrays.toString(e.deckGroup()) + Arrays.toString(e.candKind())
            + Arrays.toString(e.candRef0()) + Arrays.toString(e.candRef1()) + Arrays.toString(e.candCard())
            + Arrays.toString(e.candKey()) + Arrays.toString(e.candString()) + Arrays.toString(e.candFeat());
    }
}
