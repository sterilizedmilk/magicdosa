package magicdosa.agent.shadow;

import forge.game.Game;

import java.util.Map;
import java.util.TreeMap;

/**
 * Copier determinism on real search states (2026-12-13): runs {@link SearchReplay} and, for every N-th new game the
 * searches copy from, makes two copies of it and a copy of the first copy, and compares them object by object
 * ({@link GameGraphDiff}): the copier must make the same copy of the same state, and a copy of a copy must equal the
 * copy. Also lists the source-game objects a copy still points to (by path). Arguments are {@link SearchReplay}'s.
 * {@code -DcopierCheck.every=N} checks every N-th new source game (default 1).
 */
public final class CopierDeterminismCheck {
    private static final int EVERY = Integer.getInteger("copierCheck.every", 1);
    private static final java.util.Set<String> COUNTERS = java.util.Set.of("spellAbilityIdCounter.value",
        "triggerIdCounter.value", "staticAbilityIdCounter.value", "replacementEffectIdCounter.value",
        "stackInstanceIdCounter.value");
    private static Game lastSource;
    private static int sources;
    private static int checked;
    private static int twice;
    private static int ofCopy;
    private static int refsLeft;
    private static int outside;
    private static final Map<String, Integer> FIRST = new TreeMap<>();
    private static final Map<String, String> SHARED = new TreeMap<>();
    private static final Map<String, Integer> UNBOUND = new TreeMap<>();

    public static void main(String[] args) throws Exception {
        CopyCost.sourceHook = CopierDeterminismCheck::onCopy;
        Runtime.getRuntime().addShutdownHook(new Thread(CopierDeterminismCheck::report));
        SearchReplay.main(args);
    }

    private static synchronized void report() {
        System.out.println("copier determinism check: sources " + sources + ", checked " + checked + ", copied twice different "
            + twice + ", copy of a copy different " + ofCopy + ", references the copier left unbound " + refsLeft
            + ", card states of cards outside the game kept " + outside);
        FIRST.forEach((k, v) -> System.out.println("  difference " + k + " x" + v));
        SHARED.forEach((k, v) -> System.out.println("  shared source object " + k + " (" + v + ")"));
        UNBOUND.forEach((k, v) -> System.out.println("  unbound " + k + " x" + v));
    }

    private static synchronized void onCopy(Game source) {
        boolean[] muted = CopyCost.MUTED.get();
        if (muted[0] || source == lastSource) {
            return;
        }
        lastSource = source;
        if (sources++ % EVERY != 0) {
            return;
        }
        muted[0] = true;
        try {
            GameCopier ca = new GameCopier(source).withStack(true).withSideboards(true);
            Game a = ca.makeCopy();
            refsLeft += ca.sourceRefsLeft();
            outside += ca.outsideGameStates();
            ca.sourceRefsSample().forEach(x -> UNBOUND.merge(x.replaceAll("\\(\\d+\\)", "(n)"), 1, Integer::sum));
            Game b = new GameCopier(source).withStack(true).withSideboards(true).makeCopy();
            GameGraphDiff.Result ab = GameGraphDiff.games(a, b, 20);
            // a copy of the copy: the ability ID counters start where the copy's build left them (not the source's),
            // so they are left out here and the rest must match
            Game c = new GameCopier(a).withStack(true).withSideboards(true).makeCopy();
            checked++;
            GameGraphDiff.Result ac = GameGraphDiff.games(a, c, 20, COUNTERS);
            String at = "source " + (sources - 1) + " (turn " + source.getPhaseHandler().getTurn() + " "
                + source.getPhaseHandler().getPhase() + ")";
            if (!ab.same()) {
                twice++;
                System.out.println("copied twice: difference at " + at + ": " + ab.differences);
                ab.differences.forEach(d -> FIRST.merge("twice: " + d.replaceAll("\\[\\d+]", "[]"), 1, Integer::sum));
            }
            if (!ac.same()) {
                ofCopy++;
                System.out.println("copy of a copy: difference at " + at + ": " + ac.differences);
                ac.differences.forEach(d -> FIRST.merge("of copy: " + d.replaceAll("\\[\\d+]", "[]"), 1, Integer::sum));
            }
            ab.shared.forEach((k, v) -> {
                if (SHARED.putIfAbsent(k, v) == null) {
                    System.out.println("shared source object at " + at + ": " + k + " (" + v + ")");
                }
            });
        } catch (ReflectiveOperationException | RuntimeException e) {
            FIRST.merge("error " + e, 1, Integer::sum);
            e.printStackTrace(System.out);
        } finally {
            muted[0] = false;
        }
    }
}
