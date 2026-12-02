package magicdosa.agent.shadow;

import forge.card.CardStateName;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.player.Player;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Copy-cost study (2026-12-01, measurement only): runs {@link SearchReplay} with {@code -Dmagicdosa.copyCost=true} so
 * {@link CopyCost} splits every copy the searches make by part and zone, and, on a sample of the games copies are made
 * from, times what three ways of copying less would cost on that same state:
 * <ul>
 *   <li>{@code side.copy}: our copy as it is (the reference, same state);</li>
 *   <li>{@code side.copy.noLibrary}: the copy without libraries ({@link GameCopier#LIBRARY_LIMIT} 0), the most that
 *       sharing unchanged zones could save on the library;</li>
 *   <li>{@code side.card.getCard} against {@code side.card.protoClone}: every card of the state built from its script
 *       ({@code CardFactory.getCard}, what the copy does) or cloned from a cached prototype (characteristics copied
 *       state by state, as Forge's token copy does); {@code side.proto.mismatch} counts clones whose abilities,
 *       triggers, statics, replacement effects or keywords differ from the fresh card;</li>
 *   <li>{@code side.memento.capture} / {@code side.memento.restore}: Forge's {@link GameMemento} on a copy, restored
 *       after a small change (each player draws a card, permanents tap), the per-simulation cost of rewinding one copy
 *       instead of making a new one.</li>
 * </ul>
 * Arguments are {@link SearchReplay}'s. {@code -DcopyStudy.every=N} measures every N-th new source game (default 1, 0 for
 * none), {@code -DcopyStudy.warm=N} resets the counts after the first N copies (default 300).
 */
public final class CopyCostStudy {
    private static final int EVERY = Integer.getInteger("copyStudy.every", 1);
    private static final int WARM = Integer.getInteger("copyStudy.warm", 300);
    private static Game lastSource;
    private static int sources;
    private static int copiesSeen;
    private static final Map<IPaperCard, Card> PROTOTYPES = new IdentityHashMap<>();
    private static final Map<String, Integer> MISMATCH = new TreeMap<>();
    private static final List<Long> OBJECTS = new ArrayList<>();
    private static final com.sun.management.ThreadMXBean THREADS =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

    public static void main(String[] args) throws Exception {
        if (!CopyCost.ON) {
            throw new IllegalStateException("run with -Dmagicdosa.copyCost=true");
        }
        CopyCost.sourceHook = CopyCostStudy::onCopy;
        Runtime.getRuntime().addShutdownHook(new Thread(CopyCostStudy::report));
        SearchReplay.main(args);
    }

    private static void report() {
        System.out.println(CopyCost.report());
        System.out.println("study: sources seen " + sources + ", copies seen " + copiesSeen + ", prototypes " + PROTOTYPES.size());
        if (!OBJECTS.isEmpty()) {
            System.out.println("memento objects per copy: mean " + OBJECTS.stream().mapToLong(x -> x).average().orElse(0)
                + " max " + OBJECTS.stream().mapToLong(x -> x).max().orElse(0));
        }
        MISMATCH.forEach((k, v) -> System.out.println("proto mismatch " + k + " = " + v));
        graphReport();
        LibraryTouch.report();
        GraphFidelity.report();
        AbstractFidelity.report();
    }

    private static void onCopy(Game source) {
        boolean[] muted = CopyCost.MUTED.get();
        if (muted[0]) {
            return;
        }
        copiesSeen++;
        if (copiesSeen == WARM) {
            CopyCost.reset();
        }
        if (source == lastSource || EVERY <= 0) {
            return;
        }
        lastSource = source;
        if (sources++ % EVERY != 0 || copiesSeen < WARM) {
            return;
        }
        muted[0] = true;
        try {
            side(source);
        } catch (RuntimeException e) {
            CopyCost.addValue("side.failed", 0, 0);
            System.out.println("side measurement failed: " + e);
        } finally {
            muted[0] = false;
        }
    }

    /** Median of three runs of {@code r}, as {time ns, allocated bytes}. */
    static long[] median3(Runnable r) {
        long[][] m = new long[3][];
        for (int i = 0; i < 3; i++) {
            long b0 = THREADS.getCurrentThreadAllocatedBytes();
            long t0 = System.nanoTime();
            r.run();
            m[i] = new long[] {System.nanoTime() - t0, THREADS.getCurrentThreadAllocatedBytes() - b0};
        }
        Arrays.sort(m, (a, b) -> Long.compare(a[0], b[0]));
        return m[1];
    }

    private static void side(Game source) {
        long[] full = median3(() -> new GameCopier(source).withStack(true).makeCopy());
        CopyCost.addValue("side.copy", full[0], full[1]);
        int limit = GameCopier.LIBRARY_LIMIT;
        try {
            GameCopier.LIBRARY_LIMIT = 0;
            long[] noLib = median3(() -> new GameCopier(source).withStack(true).makeCopy());
            CopyCost.addValue("side.copy.noLibrary", noLib[0], noLib[1]);
        } finally {
            GameCopier.LIBRARY_LIMIT = limit;
        }

        if (LIBRARY) {
            LibraryTouch.study(source);
        }
        if (GRAPH) {
            graphClone(source);
        }
        if (FIDELITY) {
            GraphFidelity.study(source);
        }
        if (ABSTRACT) {
            AbstractFidelity.study(source);
        }
        if (LIBRARY || GRAPH || FIDELITY || ABSTRACT) {
            return;
        }
        Game g = new GameCopier(source).withStack(true).makeCopy();
        prototypes(g);
        memento(g);
    }

    /** {@code -DcopyStudy.graph=true}: time the generic deep copy ({@link GraphClone}) instead of prototypes / memento. */
    private static final boolean GRAPH = Boolean.getBoolean("copyStudy.graph");
    /** {@code -DcopyStudy.abstract=true}: check and time the lazy library ({@link AbstractLibrary}) prototype. */
    private static final boolean ABSTRACT = Boolean.getBoolean("copyStudy.abstract");
    /** {@code -DcopyStudy.library=true}: library touches per playout to the horizon ({@link LibraryTouch}). */
    private static final boolean LIBRARY = Boolean.getBoolean("copyStudy.library");
    /** {@code -DcopyStudy.fidelity=true}: playouts from a graph copy against a getCard copy ({@link GraphFidelity}). */
    private static final boolean FIDELITY = Boolean.getBoolean("copyStudy.fidelity");
    private static final Map<String, Integer> GRAPH_SHARED = new TreeMap<>();
    private static final Map<String, Integer> GRAPH_LEAKS = new TreeMap<>();
    private static final Map<String, Integer> GRAPH_REBUILT = new TreeMap<>();
    private static final List<long[]> GRAPH_COUNTS = new ArrayList<>();

    private static void graphClone(Game source) {
        long[] full = median3(() -> GraphClone.copy(source, true, new GraphClone(false)));
        CopyCost.addValue("side.graph", full[0], full[1]);
        long[] noLib = median3(() -> GraphClone.copy(source, false, new GraphClone(false)));
        CopyCost.addValue("side.graph.noLibrary", noLib[0], noLib[1]);
        GraphClone d = new GraphClone(true);
        GraphClone.copy(source, true, d);
        GRAPH_COUNTS.add(new long[] {d.objects, d.rebuildChecked, d.rebuilt});
        d.shared.forEach((k, v) -> GRAPH_SHARED.merge(k, v, Integer::sum));
        d.leaks.forEach((k, v) -> GRAPH_LEAKS.merge(k, v, Integer::sum));
        d.rebuiltByClass.forEach((k, v) -> GRAPH_REBUILT.merge(k, v, Integer::sum));
    }

    private static void graphReport() {
        if (GRAPH_COUNTS.isEmpty()) {
            return;
        }
        System.out.printf("graph clone: states %d, objects mean %.0f, containers checked mean %.0f, rebuilt mean %.1f%n",
            GRAPH_COUNTS.size(), GRAPH_COUNTS.stream().mapToLong(x -> x[0]).average().orElse(0),
            GRAPH_COUNTS.stream().mapToLong(x -> x[1]).average().orElse(0),
            GRAPH_COUNTS.stream().mapToLong(x -> x[2]).average().orElse(0));
        GRAPH_REBUILT.forEach((k, v) -> System.out.println("graph rebuilt " + v + " " + k));
        GRAPH_LEAKS.forEach((k, v) -> System.out.println("graph leak " + v + " " + k));
        GRAPH_SHARED.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(150)
            .forEach(e -> System.out.println("graph shared " + e.getValue() + " " + e.getKey()));
    }

    private static void prototypes(Game g) {
        long getNs = 0, getB = 0, cloneNs = 0, cloneB = 0;
        int n = 0;
        for (Card c : new ArrayList<>(g.getCardsInGame())) {
            if (c.isToken() || c.isImmutable() || c.getPaperCard() == null || c.getId() <= 0) {
                continue;
            }
            IPaperCard pc = c.getPaperCard();
            Player owner = c.getOwner();
            long b0 = THREADS.getCurrentThreadAllocatedBytes();
            long t0 = System.nanoTime();
            Card fresh = CardFactory.getCard(pc, owner, c.getId(), g);
            getNs += System.nanoTime() - t0;
            getB += THREADS.getCurrentThreadAllocatedBytes() - b0;
            Card proto = PROTOTYPES.computeIfAbsent(pc, k -> CardFactory.getCard(k, owner, c.getId(), g));
            b0 = THREADS.getCurrentThreadAllocatedBytes();
            t0 = System.nanoTime();
            Card clone = protoClone(proto, owner, c.getId(), g);
            cloneNs += System.nanoTime() - t0;
            cloneB += THREADS.getCurrentThreadAllocatedBytes() - b0;
            n++;
            compare(fresh, clone);
        }
        if (n > 0) {
            CopyCost.addValue("side.card.getCard(all cards)", getNs, getB);
            CopyCost.addValue("side.card.protoClone(all cards)", cloneNs, cloneB);
            CopyCost.cards("side.card.getCard(all cards)", n);
        }
    }

    /** A card cloned from its prototype: characteristics and intrinsic abilities copied state by state, no script read. */
    static Card protoClone(Card proto, Player owner, int id, Game g) {
        Card out = new Card(id, proto.getPaperCard(), g);
        out.setOwner(owner);
        out.setSetCode(proto.getSetCode());
        for (CardStateName st : proto.getStates()) {
            if (!out.getStates().contains(st)) {
                out.addAlternateState(st, false);
            }
            out.getState(st).copyFrom(proto.getState(st), false);
        }
        out.setState(proto.getCurrentStateName(), false);
        out.setGamePieceType(proto.getGamePieceType());
        out.setImageKey(proto.getImageKey());
        out.updateStateForView();
        return out;
    }

    private static void compare(Card a, Card b) {
        if (!a.getStates().equals(b.getStates())) {
            MISMATCH.merge("states", 1, Integer::sum);
            return;
        }
        check("spellAbilities", texts(a.getSpellAbilities()), texts(b.getSpellAbilities()), a);
        check("triggers", texts(a.getTriggers()), texts(b.getTriggers()), a);
        check("statics", texts(a.getStaticAbilities()), texts(b.getStaticAbilities()), a);
        check("replacements", texts(a.getReplacementEffects()), texts(b.getReplacementEffects()), a);
        check("keywords", texts(a.getKeywords()), texts(b.getKeywords()), a);
    }

    private static List<String> texts(Iterable<?> xs) {
        List<String> out = new ArrayList<>();
        for (Object x : xs) {
            out.add(String.valueOf(x));
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static void check(String what, List<String> a, List<String> b, Card c) {
        if (!a.equals(b)) {
            MISMATCH.merge(what + " " + c.getName(), 1, Integer::sum);
        }
    }

    private static void memento(Game g) {
        GameMemento.Recorder rec = new GameMemento.Recorder();
        long b0 = THREADS.getCurrentThreadAllocatedBytes();
        long t0 = System.nanoTime();
        GameMemento m = rec.capture(g);
        CopyCost.addValue("side.memento.capture", System.nanoTime() - t0, THREADS.getCurrentThreadAllocatedBytes() - b0);
        OBJECTS.add((long) m.objectCount());
        long[] restore = median3(() -> {
            change(g);
            if (!m.restore()) {
                throw new IllegalStateException("memento not restorable");
            }
        });
        CopyCost.addValue("side.memento.change+restore", restore[0], restore[1]);
        long[] change = median3(() -> change(g));
        CopyCost.addValue("side.memento.changeOnly", change[0], change[1]);
        m.restore();
        if (!m.problems.isEmpty()) {
            CopyCost.addValue("side.memento.problems", 0, 0);
        }
    }

    /** A small change of the kind a simulation makes: each player draws a card, untapped permanents become tapped. */
    private static void change(Game g) {
        for (Player p : g.getPlayers()) {
            if (!p.getCardsIn(ZoneType.Library).isEmpty()) {
                g.getAction().moveToHand(p.getCardsIn(ZoneType.Library).get(0), null);
            }
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (!c.isTapped()) {
                    c.setTapped(true);
                }
            }
        }
    }
}
