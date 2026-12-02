package magicdosa.agent.shadow;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.Trigger;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Copy-cost study 2, item B prototype check ({@link AbstractLibrary}): from a search root, a full copy and a copy with
 * lazy library cards, all of them then materialised, must be the same card for card (name, state, every ability's ID)
 * with the same ID counters, and must play on to the next turn the same way (Forge AI on both seats, same seed). Also
 * times the lazy copy against the full one.
 */
final class AbstractFidelity {
    static final Map<String, Integer> RESULTS = new TreeMap<>();
    static int firstDiffs;
    private static int seed;

    private AbstractFidelity() {}

    static void study(Game source) {
        // learn the scripts' takes, then the timed pair
        new GameCopier(source).withStack(true).withAbstractLibrary(true).makeCopy();
        long[] lazy = CopyCostStudy.median3(() -> new GameCopier(source).withStack(true).withAbstractLibrary(true).makeCopy());
        CopyCost.addValue("side.copy.abstractLibrary", lazy[0], lazy[1]);

        Game full = new GameCopier(source).withStack(true).makeCopy();
        GameCopier lc = new GameCopier(source).withStack(true).withAbstractLibrary(true);
        Game lazyCopy = lc.makeCopy();
        AbstractLibrary al = lc.abstractLibrary();
        int placeholders = al == null ? 0 : al.pendingCount();
        RESULTS.merge("placeholders per copy (sum)", placeholders, Integer::sum);
        long m0 = System.nanoTime();
        if (al != null) {
            al.materialiseAll();
        }
        long m1 = System.nanoTime();
        CopyCost.addValue("side.materialiseAll", m1 - m0, 0);
        String a = signature(full);
        String b = signature(lazyCopy);
        RESULTS.merge("cards after materialising " + (a.equals(b) ? "same" : "different"), 1, Integer::sum);
        if (!a.equals(b) && firstDiffs++ < 3) {
            System.out.println("abstract fidelity diff:\n" + firstDiff(a, b));
        }
        long s = 104729L * ++seed;
        String pa = GraphFidelity.playOn(full, s);
        String pb = GraphFidelity.playOn(lazyCopy, s);
        RESULTS.merge("play-on " + (pa.equals(pb) ? "same" : "different"), 1, Integer::sum);
        if (!pa.equals(pb) && firstDiffs++ < 3) {
            System.out.println("abstract play-on diff:\n" + firstDiff(pa, pb));
        }
        RESULTS.put("stray references (total)", (int) AbstractLibrary.STRAY_REFERENCES.sum());
        RESULTS.put("take mismatches (total)", (int) AbstractLibrary.TAKE_MISMATCHES.sum());
    }

    static String signature(Game g) {
        StringBuilder b = new StringBuilder("counters " + java.util.Arrays.toString(AbilityIdCounters.read(g)) + "\n");
        for (Player p : g.getPlayers()) {
            for (ZoneType z : new ZoneType[] {ZoneType.Library, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Battlefield,
                    ZoneType.Exile}) {
                for (Card c : p.getCardsIn(z)) {
                    b.append(z).append(' ').append(c.getId()).append(' ').append(c.getName()).append(' ')
                        .append(c.getCurrentStateName()).append(" sa");
                    List<Integer> ids = new ArrayList<>();
                    for (forge.card.CardStateName n : c.getStates()) {
                        var st = c.getState(n);
                        st.getSpellAbilities().forEach(x -> ids.add(x.getId()));
                        st.getTriggers().forEach(x -> ids.add(x.getId()));
                        st.getStaticAbilities().forEach(x -> ids.add(x.getId()));
                        st.getReplacementEffects().forEach(x -> ids.add(x.getId()));
                        ids.add(-1);
                    }
                    b.append(ids).append(" kw ").append(c.getKeywords().size())
                        .append(" host ").append(hostsOk(c)).append('\n');
                }
            }
        }
        return b.toString();
    }

    /** Every trait of the card names this card object as its host. */
    private static boolean hostsOk(Card c) {
        for (forge.card.CardStateName n : c.getStates()) {
            var st = c.getState(n);
            if (st.getCard() != c) {
                return false;
            }
            for (SpellAbility x : st.getSpellAbilities()) {
                if (x.getHostCard() != c) {
                    return false;
                }
            }
            for (Trigger x : st.getTriggers()) {
                if (x.getHostCard() != c) {
                    return false;
                }
            }
            for (StaticAbility x : st.getStaticAbilities()) {
                if (x.getHostCard() != c) {
                    return false;
                }
            }
            for (ReplacementEffect x : st.getReplacementEffects()) {
                if (x.getHostCard() != c) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String firstDiff(String a, String b) {
        String[] x = a.split("\n");
        String[] y = b.split("\n");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            if (!x[i].equals(y[i])) {
                return "  full: " + x[i] + "\n  lazy: " + y[i];
            }
        }
        return "  lengths " + x.length + " / " + y.length;
    }

    static void report() {
        RESULTS.forEach((k, v) -> System.out.println("abstract " + v + " " + k));
    }
}
