package magicdosa.agent.shadow;

import forge.game.Game;

import java.util.Map;
import java.util.TreeMap;

/**
 * Card prototype check on real search states (2026-12-12): runs {@link SearchReplay} and, for every N-th new game the
 * searches copy from, makes one copy with card prototypes off ({@code CardFactory.getCard} per card) and one with them
 * on, and compares the two copies object by object ({@link CardPrototypes.Compare#games}), IDs and counters included.
 * Both copies keep the sideboards (the first copy of a game would otherwise teach the second to skip them).
 * Arguments are {@link SearchReplay}'s. {@code -DprotoCheck.every=N} checks every N-th new source game (default 1).
 */
public final class CardPrototypeCopyCheck {
    private static final int EVERY = Integer.getInteger("protoCheck.every", 1);
    private static Game lastSource;
    private static int sources;
    private static int checked;
    private static int different;
    private static int copierDifferent;
    private static final Map<String, Integer> FIRST = new TreeMap<>();

    public static void main(String[] args) throws Exception {
        CopyCost.sourceHook = CardPrototypeCopyCheck::onCopy;
        Runtime.getRuntime().addShutdownHook(new Thread(CardPrototypeCopyCheck::report));
        SearchReplay.main(args);
    }

    private static void report() {
        System.out.println("prototype copy check: sources " + sources + ", checked " + checked + ", different " + different
            + " (copier alone " + copierDifferent + ")" + ", clones " + CardPrototypes.CLONES.get() + ", plans " + CardPrototypes.plans().size() + ", unsupported "
            + CardPrototypes.UNSUPPORTED_WHY.size());
        CardPrototypes.UNSUPPORTED_WHY.forEach((k, v) -> System.out.println("  unsupported " + k + ": " + v));
        FIRST.forEach((k, v) -> System.out.println("  difference " + k + " x" + v));
    }

    private static void onCopy(Game source) {
        boolean[] muted = CopyCost.MUTED.get();
        if (muted[0] || source == lastSource) {
            return;
        }
        lastSource = source;
        if (sources++ % EVERY != 0) {
            return;
        }
        muted[0] = true;
        boolean on = CardPrototypes.ON;
        try {
            CardPrototypes.ON = false;
            Game plain = new GameCopier(source).withStack(true).withSideboards(true).makeCopy();
            CardPrototypes.ON = true;
            Game cloned = new GameCopier(source).withStack(true).withSideboards(true).makeCopy();
            String diff = CardPrototypes.Compare.games(plain, cloned);
            checked++;
            if (diff != null) {
                // the control: two copies without prototypes; a difference there is the copier's, not the clone's
                CardPrototypes.ON = false;
                Game again = new GameCopier(source).withStack(true).withSideboards(true).makeCopy();
                String control = CardPrototypes.Compare.games(plain, again);
                String side = control == null ? "prototypes only" : "also without prototypes (" + control + ")";
                System.out.println("difference at source " + (sources - 1) + " (turn " + source.getPhaseHandler().getTurn()
                    + " " + source.getPhaseHandler().getPhase() + "): " + diff + "; " + side);
                if (control == null) {
                    different++;
                } else {
                    copierDifferent++;
                }
                FIRST.merge((diff.length() > 300 ? diff.substring(0, 300) : diff) + " [" + side + "]", 1, Integer::sum);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            different++;
            FIRST.merge("error " + e, 1, Integer::sum);
        } finally {
            CardPrototypes.ON = on;
            muted[0] = false;
        }
    }
}
