package magicdosa.agent.search;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Tree reuse ({@code -Dmagicdosa.search.treeReuse}): a decision's information key and its candidates' names with the
 * entity IDs replaced by an order of the objects' contents, so the same information set has the same key in the real
 * game's session and in a search copy's (a copy's session numbers its objects from 1 at the root, the real one over the
 * whole game). An object's place in the order is the sorted position of its content with every ID cleared (ties: by
 * ID); an ID that names no object of the key (a hidden card) becomes 0. A rare tie between objects of equal content
 * but different references may give the two sessions different keys: then a tree is not reused, never a wrong node.
 */
public final class CanonicalKey {
    /** The key of the request's information set and its candidates' canonical names (candidate order). */
    public record Canon(String key, List<String> candidates, int outsideRefs) {
        public Canon(String key, List<String> candidates) {
            this(key, candidates, 0);
        }
    }

    private CanonicalKey() {
    }

    public static Canon of(DecisionRequest r) {
        return of(r, null);
    }

    /** Diagnosis ({@code -Dmagicdosa.search.reuseDebug}): the renumbered message the key hashes. */
    public static Message message(DecisionRequest r) {
        Message[] out = new Message[1];
        of(r, out);
        return out[0];
    }

    /**
     * A tree node's key inside one search (2026-12-03 audit G5, {@code magicdosa.search.nodeKey=canonical}): the
     * information key ({@link ForgeSearchGame#infoMessage}: the request without candidates, constraints and the hidden
     * cards' objects) with the entity IDs renumbered as in {@link #of}. A copy's session numbers its objects in an order
     * of its own (protocol 26: secret start order, a library reissued at each shuffle), so the raw information key of
     * one information set differed in every simulation and the tree never grew past the first new request. Unlike
     * {@link #of} (tree reuse across sessions) it keeps what the seat knows of its library and its mulligans: every
     * copy of one search starts from the same shadow and knows the same (copy_knowledge).
     */
    public static Canon node(DecisionRequest r) {
        return canon(ForgeSearchGame.infoMessage(r), r, null);
    }

    /**
     * Lazy hand (docs/search-lazy-hand.md): a node of the other seat keyed by what the root seat can see, the request's
     * information key without the objects {@code hidden} (that seat's hand and library cards the root seat does not know).
     * Candidates naming a hidden card are named by its content ({@link #canon}), the same in every deal.
     */
    public static Canon publicNode(DecisionRequest r, java.util.Set<Long> hidden) {
        // the deciding seat's derived values read its hidden hand (potential_casts: its castable hand cards;
        // derived_inputs.my_library: its deck minus its hand; available mana and reach may count hand cards): the
        // root seat's information set has none of them. Each is a function of the board (kept, as objects) and the
        // hidden cards, so leaving them out merges no two public states (12-13 check: the toy's "holds Spell Pierce"
        // and "holds none" were two nodes).
        magicdosa.protocol.v1.Observation.Builder o = r.getObservation().toBuilder().clearObjects()
            .clearPotentialCasts().clearAvailableMana().clearOpponentAvailableMana().clearCombatSummary()
            .clearDerivedInputs();
        for (GameObject g : r.getObservation().getObjectsList()) {
            if (!hidden.contains(g.getId())) {
                o.addObjects(g);
            }
        }
        // a candidate naming a hidden card is named by what the root seat could know of it: its card, not its hand
        // position or when it entered the hand (two identical copies are one action; 12-13: two Spell Pierce, two edges)
        magicdosa.protocol.v1.Observation.Builder named = r.getObservation().toBuilder();
        for (int i = 0; i < named.getObjectsCount(); i++) {
            if (hidden.contains(named.getObjects(i).getId())) {
                named.setObjects(i, named.getObjects(i).toBuilder().clearPosition().clearEnteredTurn().clearEnteredStep()
                    .clearControlledSinceTurn().clearLibraryPosition());
            }
        }
        return canon(ForgeSearchGame.infoMessage(r.toBuilder().setObservation(o).build()), r.toBuilder().setObservation(named).build(), null);
    }

    /** Diagnosis: the renumbered message {@link #node} hashes. */
    public static Message nodeMessage(DecisionRequest r) {
        Message[] out = new Message[1];
        canon(ForgeSearchGame.infoMessage(r), r, out);
        return out[0];
    }

    private static Canon of(DecisionRequest r, Message[] keep) {
        return canon(sessionFree(ForgeSearchGame.infoMessage(r)), r, keep);
    }

    /**
     * A candidate naming an object the key does not hold (its ID would become 0) is never lost to "a key offered twice
     * is one action" (audit-search T1): when the request's observation shows the object (tree reuse's key leaves out
     * the library, so a fetch's or a scry's cards), the name carries its content (IDs blanked), so different cards keep
     * different names and identical ones share one; when it does not (a card the seat does not know), the name gets
     * its place among the candidates of the same name, the seat being unable to tell those objects apart.
     * {@link Canon#outsideRefs} counts such candidates.
     */
    private static Canon canon(Message info, DecisionRequest r, Message[] keep) {
        Map<Long, String> content = new HashMap<>();
        collect(info, content);
        List<Map.Entry<Long, String>> order = new ArrayList<>(content.entrySet());
        order.sort(Map.Entry.<Long, String>comparingByValue().thenComparing(Map.Entry.comparingByKey()));
        Map<Long, Long> ordinal = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            ordinal.put(order.get(i).getKey(), (long) i + 1);
        }
        Message canonical = renumber(info, ordinal);
        if (keep != null) {
            keep[0] = canonical;
        }
        String key = magicdosa.agent.shadow.Fingerprint.hash(canonical);
        List<String> names = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        Map<Long, String> shown = null;
        int outside = 0;
        for (Candidate c : r.getCandidatesList()) {
            String name = com.google.protobuf.TextFormat.shortDebugString(renumber(c, ordinal));
            if (refersOutside(c, ordinal)) {
                outside++;
                if (shown == null) {
                    shown = new HashMap<>();
                    collect(r.getObservation(), shown);
                }
                List<Long> ids = new ArrayList<>();
                ids(c, ids);
                StringBuilder by = new StringBuilder();
                boolean known = true;
                for (long id : ids) {
                    if (id != 0 && !ordinal.containsKey(id)) {
                        String obj = shown.get(id);
                        known &= obj != null;
                        by.append(" | ").append(obj);
                    }
                }
                name = known ? name + by : name + " ~" + seen.merge(name, 1, Integer::sum);
            }
            names.add(name);
        }
        return new Canon(key, names, outside);
    }

    /**
     * The whole observation of a request (the deciding seat's, hidden objects and what its session knows included), with
     * the entity IDs renumbered as in {@link #of} and without the candidates, constraints, the combat summary and the
     * available mana (agent-core's own, derived from the copy's game at its leaves): equal for the real request and a search copy's request of the same state exactly when the copy
     * observes what the real game does (2026-11-29 audit B1).
     */
    public static Message observation(DecisionRequest r) {
        DecisionRequest n = magicdosa.agent.shadow.Fingerprint.normalise(r.toBuilder().clearCandidates().clearConstraints()
            .clearCandidateOutlooks().setObservation(r.getObservation().toBuilder().clearCombatSummary()
                .clearAvailableMana().clearOpponentAvailableMana().clearDerivedInputs()).build());
        Map<Long, String> content = new HashMap<>();
        collect(n, content);
        // objects of identical content share a number: which of three identical tapped lands made a pool's mana is not
        // something the two sessions number alike
        List<String> distinct = new ArrayList<>(new java.util.TreeSet<>(content.values()));
        Map<Long, Long> ordinal = new HashMap<>();
        content.forEach((id, c) -> ordinal.put(id, (long) java.util.Collections.binarySearch(distinct, c) + 1));
        return renumber(n, ordinal);
    }

    /**
     * Measurement only (the root-observation check): what differs between two observations once the objects are matched
     * by content rather than by number. {@link #observation} numbers objects by the order of their contents, so one
     * object that differs renumbers the others and they all look different; here objects (game objects, stack items,
     * effects) with equal content (IDs blanked) are matched first, the rest are paired by kind and name and compared
     * field by field (IDs blanked), and the observation without its objects is compared as a whole. Each entry is a
     * kind of difference ("objects.tapped", "only in real: GameObject Monk Token", "players[1].life").
     */
    public static List<String> contentDiff(DecisionRequest real, DecisionRequest copy) {
        Map<String, List<Message>> a = new TreeMap<>();
        Map<String, List<Message>> b = new TreeMap<>();
        DecisionRequest ra = stripForContent(real, a);
        DecisionRequest rb = stripForContent(copy, b);
        List<String> out = new ArrayList<>();
        // unmatched objects by kind and name
        Map<String, List<Message>> onlyA = new TreeMap<>();
        Map<String, List<Message>> onlyB = new TreeMap<>();
        for (String c : a.keySet()) {
            int n = a.get(c).size() - b.getOrDefault(c, List.of()).size();
            for (int i = 0; i < n; i++) {
                onlyA.computeIfAbsent(label(a.get(c).get(0)), k -> new ArrayList<>()).add(a.get(c).get(0));
            }
        }
        for (String c : b.keySet()) {
            int n = b.get(c).size() - a.getOrDefault(c, List.of()).size();
            for (int i = 0; i < n; i++) {
                onlyB.computeIfAbsent(label(b.get(c).get(0)), k -> new ArrayList<>()).add(b.get(c).get(0));
            }
        }
        java.util.Set<String> labels = new java.util.TreeSet<>(onlyA.keySet());
        labels.addAll(onlyB.keySet());
        for (String l : labels) {
            List<Message> x = onlyA.getOrDefault(l, List.of());
            List<Message> y = onlyB.getOrDefault(l, List.of());
            int pairs = Math.min(x.size(), y.size());
            // two identical lands, one changed: each real object is paired with the copy object closest to it (fewest
            // differences), not by list order, so the difference counted is the one there is
            y = new ArrayList<>(y);
            for (int i = 0; i < pairs; i++) {
                int best = i;
                int bestSize = Integer.MAX_VALUE;
                for (int j = i; j < y.size(); j++) {
                    int size = magicdosa.agent.shadow.Fingerprint.diff(x.get(i), y.get(j)).size();
                    if (size < bestSize) {
                        best = j;
                        bestSize = size;
                    }
                }
                java.util.Collections.swap(y, i, best);
            }
            for (int i = 0; i < pairs; i++) {
                for (magicdosa.agent.shadow.Fingerprint.Diff d : magicdosa.agent.shadow.Fingerprint.diff(x.get(i), y.get(i))) {
                    String k = d.toString();
                    k = k.contains(": ") ? k.substring(0, k.indexOf(": ")) : k;
                    out.add(l.substring(0, l.indexOf(' ')) + " " + k.replaceAll("^L[0-9][!~] ", "").replaceAll("#[0-9]+", "#K"));
                }
            }
            for (int i = pairs; i < x.size(); i++) {
                out.add("only in real: " + l);
            }
            for (int i = pairs; i < y.size(); i++) {
                out.add("only in copy: " + l);
            }
        }
        for (magicdosa.agent.shadow.Fingerprint.Diff d : magicdosa.agent.shadow.Fingerprint.diff(ra, rb)) {
            String k = d.toString();
            out.add((k.contains(": ") ? k.substring(0, k.indexOf(": ")) : k).replaceAll("#[0-9]+", "#K"));
        }
        return out;
    }

    /** The request without its objects, stack and effects, which go into {@code into} by their content (IDs blanked). */
    private static DecisionRequest stripForContent(DecisionRequest r, Map<String, List<Message>> into) {
        DecisionRequest n = magicdosa.agent.shadow.Fingerprint.normalise(r.toBuilder().clearCandidates().clearConstraints()
            .clearCandidateOutlooks().setObservation(r.getObservation().toBuilder().clearCombatSummary()
                .clearAvailableMana().clearOpponentAvailableMana().clearDerivedInputs()).build());
        magicdosa.protocol.v1.Observation o = n.getObservation();
        // references by what they point at (a game object's name, else the kind), not by number
        Map<Long, Long> byName = new HashMap<>();
        for (magicdosa.protocol.v1.GameObject g : o.getObjectsList()) {
            byName.put(g.getId(), (long) label(g).hashCode() & 0xffffffffL);
        }
        for (magicdosa.protocol.v1.StackItem si : o.getStackList()) {
            byName.putIfAbsent(si.getId(), (long) ("StackItem " + si.getKind()).hashCode() & 0xffffffffL);
        }
        List<Message> objects = new ArrayList<>();
        objects.addAll(o.getObjectsList());
        objects.addAll(o.getStackList());
        objects.addAll(o.getEffectsList());
        for (Message m : objects) {
            Message blank = renumber(m, byName);
            into.computeIfAbsent(blank.getDescriptorForType().getName() + ":"
                + com.google.protobuf.TextFormat.shortDebugString(blank), k -> new ArrayList<>()).add(blank);
        }
        DecisionRequest bare = n.toBuilder().setObservation(o.toBuilder().clearObjects().clearStack().clearEffects()).build();
        return (DecisionRequest) renumber(bare, byName);
    }

    /** "GameObject Monk Token", "StackItem", "Effect": the kind of an object and, for game objects, its name. */
    private static String label(Message m) {
        if (m instanceof magicdosa.protocol.v1.GameObject g) {
            return "GameObject " + (g.hasCharacteristics() ? g.getCharacteristics().getName() : "(hidden)");
        }
        return m.getDescriptorForType().getName() + " -";
    }

    /**
     * Without what only a session that saw the whole game knows: the mulligans taken, and library cards the seat knows
     * (the cards a mulligan put on the bottom, a scry's); a copy's session starts at the search root and knows neither.
     * The library's size stays in the player states.
     */
    private static DecisionRequest sessionFree(DecisionRequest r) {
        magicdosa.protocol.v1.Observation.Builder o = r.getObservation().toBuilder().clearObjects()
            .clearCombatSummary() // protocol 21: derived by agent-core, on the root only
            .clearAvailableMana() // protocol 25: the same
            .clearOpponentAvailableMana() // protocol 28: the same
            .clearDerivedInputs(); // protocol 32: the same
        for (magicdosa.protocol.v1.GameObject g : r.getObservation().getObjectsList()) {
            if (g.getZone() != magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                o.addObjects(g);
            }
        }
        for (int i = 0; i < o.getPlayersCount(); i++) {
            o.setPlayers(i, o.getPlayers(i).toBuilder().clearMulligans());
        }
        return r.toBuilder().clearCandidateOutlooks().setObservation(o).build();
    }

    /**
     * Equal for two candidates of one request exactly when they are the same action on objects of identical content
     * (2026-11-29 log review, finding 5: two Mountains of a library search split the budget): the candidate with its
     * entity IDs cleared, then the content (every field but IDs) of each object it refers to, in field order. An ID
     * that names no object of the observation keeps its number, so such candidates never compare equal.
     */
    public static String contentName(DecisionRequest r, Candidate c) {
        Map<Long, String> content = new HashMap<>();
        collect(r.getObservation(), content);
        return contentName(content, c);
    }

    /** {@link #contentName} of every candidate of the request, the observation's contents collected once. */
    public static List<String> contentNames(DecisionRequest r) {
        Map<Long, String> content = new HashMap<>();
        collect(r.getObservation(), content);
        List<String> out = new ArrayList<>();
        for (Candidate c : r.getCandidatesList()) {
            out.add(contentName(content, c));
        }
        return out;
    }

    private static String contentName(Map<Long, String> content, Candidate c) {
        StringBuilder out = new StringBuilder(com.google.protobuf.TextFormat.shortDebugString(renumber(c, Map.of())));
        List<Long> ids = new ArrayList<>();
        ids(c, ids);
        for (long id : ids) {
            String obj = content.get(id);
            out.append(" | ").append(obj == null ? "#" + id : obj);
        }
        return out.toString();
    }

    /**
     * The root arm a candidate belongs to: {@link #contentName} with two classes of objects compared more loosely
     * (2026-12-06 user decision, search-redundant-1206 item C: "패에있는 동일한 카드는 구분할 이유가 없고 전장에 있는대지는
     * 이번턴 입장 여부 외에는 부여마법 붙어있는거 아닌한 합쳐도 될듯"; coordinator: tapped state, counters and anything
     * attached also keep lands apart, and animated lands stay as other permanents):
     * <ul>
     * <li>a card in hand: without the turn and step it entered the hand (two Lightning Bolts drawn on different turns);
     * <li>a land on the battlefield that is not a creature: whether it entered (and came under its controller's control)
     * this turn instead of the turn and step, plus the contents of every object attached to it.
     * </ul>
     * Every other field (tapped, counters, characteristics, ...) and every other object compare as in contentName. A
     * land without characteristics is not known to be a land and stays as today.
     */
    public static String armName(DecisionRequest r, Candidate c) {
        Map<Long, String> content = new HashMap<>();
        collect(r.getObservation(), content);
        int turn = r.getObservation().getGame().getTurn();
        Map<Long, GameObject> objects = new HashMap<>();
        Map<Long, List<String>> attached = new HashMap<>();
        for (GameObject o : r.getObservation().getObjectsList()) {
            objects.put(o.getId(), o);
            if (o.getAttachedToId() != 0) {
                attached.computeIfAbsent(o.getAttachedToId(), k -> new ArrayList<>())
                    .add(com.google.protobuf.TextFormat.shortDebugString(renumber(o, Map.of())));
            }
        }
        StringBuilder out = new StringBuilder(com.google.protobuf.TextFormat.shortDebugString(renumber(c, Map.of())));
        List<Long> ids = new ArrayList<>();
        ids(c, ids);
        for (long id : ids) {
            GameObject o = objects.get(id);
            String obj = o == null ? null : looseContent(o, turn, attached.getOrDefault(id, List.of()));
            if (obj == null) {
                obj = content.get(id);
            }
            out.append(" | ").append(obj == null ? "#" + id : obj);
        }
        return out.toString();
    }

    /** {@link #armName}'s content of a hand card or a non-creature land; null for any other object. */
    private static String looseContent(GameObject o, int turn, List<String> attachments) {
        if (o.getZone() == Zone.ZONE_HAND) {
            GameObject g = o.toBuilder().clearEnteredTurn().clearEnteredStep().clearControlledSinceTurn().build();
            return "GameObject:" + com.google.protobuf.TextFormat.shortDebugString(renumber(g, Map.of()));
        }
        List<String> types = o.getCharacteristics().getTypesList();
        if (o.getZone() != Zone.ZONE_BATTLEFIELD || !types.contains("Land") || types.contains("Creature")) {
            return null;
        }
        GameObject.Builder g = o.toBuilder().clearEnteredStep();
        if (o.hasEnteredTurn()) {
            g.setEnteredTurn(o.getEnteredTurn() == turn ? 1 : 0);
        }
        if (o.hasControlledSinceTurn()) {
            g.setControlledSinceTurn(o.getControlledSinceTurn() == turn ? 1 : 0);
        }
        List<String> sorted = new ArrayList<>(attachments);
        java.util.Collections.sort(sorted);
        return "GameObject:" + com.google.protobuf.TextFormat.shortDebugString(renumber(g.build(), Map.of()))
            + (sorted.isEmpty() ? "" : " attached " + sorted);
    }

    /** The entity IDs a message refers to, in field order. */
    static void idsOf(Message m, List<Long> out) {
        ids(m, out);
    }

    /** The entity IDs a message refers to, in field order. */
    static void ids(Message m, List<Long> out) {
        for (Map.Entry<FieldDescriptor, Object> e : new TreeMap<>(m.getAllFields()).entrySet()) {
            FieldDescriptor f = e.getKey();
            if (isId(f)) {
                if (f.isRepeated()) {
                    for (Object o : (List<?>) e.getValue()) {
                        out.add((Long) o);
                    }
                } else {
                    out.add((Long) e.getValue());
                }
            } else if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                if (f.isRepeated()) {
                    for (Object o : (List<?>) e.getValue()) {
                        ids((Message) o, out);
                    }
                } else {
                    ids((Message) e.getValue(), out);
                }
            }
        }
    }

    /** The objects of the key (game objects, stack items, effects) by entity ID: their contents without IDs. */
    private static void collect(Message m, Map<Long, String> content) {
        String type = m.getDescriptorForType().getName();
        if (type.equals("GameObject") || type.equals("StackItem") || type.equals("Effect")) {
            FieldDescriptor id = m.getDescriptorForType().findFieldByName("id");
            long v = (Long) m.getField(id);
            String c = com.google.protobuf.TextFormat.shortDebugString(renumber(m, Map.of()));
            content.merge(v, type + ":" + c, (a, b) -> a.compareTo(b) <= 0 ? a + "&" + b : b + "&" + a);
        }
        for (Map.Entry<FieldDescriptor, Object> e : m.getAllFields().entrySet()) {
            if (e.getKey().getJavaType() != FieldDescriptor.JavaType.MESSAGE) {
                continue;
            }
            if (e.getKey().isRepeated()) {
                for (Object o : (List<?>) e.getValue()) {
                    collect((Message) o, content);
                }
            } else {
                collect((Message) e.getValue(), content);
            }
        }
    }

    /** Whether {@code m} holds an entity ID (not 0) that {@code ordinal} does not number. */
    private static boolean refersOutside(Message m, Map<Long, Long> ordinal) {
        for (Map.Entry<FieldDescriptor, Object> e : m.getAllFields().entrySet()) {
            FieldDescriptor f = e.getKey();
            List<?> values = f.isRepeated() ? (List<?>) e.getValue() : List.of(e.getValue());
            for (Object v : values) {
                if (isId(f) && (Long) v != 0 && !ordinal.containsKey((Long) v)) {
                    return true;
                }
                if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE && refersOutside((Message) v, ordinal)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Repeated messages that are sets listed in entity-ID order (potential casts, attacks, blocks). */
    private static final java.util.Set<String> UNORDERED = java.util.Set.of("PotentialCast", "OpponentCastable", "Attack",
        "Block");

    private static boolean isId(FieldDescriptor f) {
        if (f.getJavaType() != FieldDescriptor.JavaType.LONG) {
            return false;
        }
        String n = f.getName();
        return n.equals("id") || n.equals("ids") || n.endsWith("_id") || n.endsWith("_ids");
    }

    /** {@code m} with every entity ID replaced by its ordinal (0 when it has none). */
    @SuppressWarnings("unchecked")
    static Message renumber(Message m, Map<Long, Long> ordinal) {
        Message.Builder b = m.toBuilder();
        for (Map.Entry<FieldDescriptor, Object> e : new TreeMap<>(m.getAllFields()).entrySet()) {
            FieldDescriptor f = e.getKey();
            if (isId(f)) {
                if (f.isRepeated()) {
                    b.clearField(f);
                    for (Object o : (List<?>) e.getValue()) {
                        b.addRepeatedField(f, ordinal.getOrDefault((Long) o, 0L));
                    }
                } else {
                    b.setField(f, ordinal.getOrDefault((Long) e.getValue(), 0L));
                }
            } else if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                if (f.isRepeated()) {
                    b.clearField(f);
                    List<Message> items = new ArrayList<>();
                    for (Object o : (List<?>) e.getValue()) {
                        items.add(renumber((Message) o, ordinal));
                    }
                    String t = f.getMessageType().getName();
                    if (UNORDERED.contains(t)) {
                        // a set listed in the session's entity-ID order (search-health check, 2026-12-03 decision B): in
                        // content order here, or a copy that numbers its objects otherwise gets another key
                        items.sort(java.util.Comparator.comparing(com.google.protobuf.TextFormat::shortDebugString));
                    } else if (t.equals("GameObject") || t.equals("Effect")) {
                        // in entity-ID order in a normalised observation: in the new IDs' order here
                        FieldDescriptor id = f.getMessageType().findFieldByName("id");
                        items.sort(java.util.Comparator.<Message>comparingLong(x -> (Long) x.getField(id))
                            .thenComparing(com.google.protobuf.TextFormat::shortDebugString));
                    }
                    items.forEach(x -> b.addRepeatedField(f, x));
                } else {
                    b.setField(f, renumber((Message) e.getValue(), ordinal));
                }
            }
        }
        return b.build();
    }
}
