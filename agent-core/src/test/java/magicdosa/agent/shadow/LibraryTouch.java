package magicdosa.agent.shadow;

import com.google.common.eventbus.Subscribe;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.card.CardType;
import forge.card.ICardFace;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.card.CardState;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventShuffle;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.ForgeRandom;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Copy-cost study 2 (2026-12-02, item B, measurement only): how much of the library a simulation touches. From a copy
 * of a search root it plays on with Forge AI on both seats to the search horizon (the next turn's start) and counts the
 * library cards that leave the library, the effects that look at its top, and the searches (which filter every library
 * card by its characteristics). Also times what a characteristics-only placeholder card costs against
 * {@code CardFactory.getCard}.
 */
final class LibraryTouch {
    static final List<int[]> PLAYOUTS = new ArrayList<>(); // exits, toHand, looks, searches, shuffles, steps, finished
    static final Map<String, Integer> APIS = new TreeMap<>();
    static final Map<String, Integer> EXITS_TO = new TreeMap<>();
    static long getCardNs, getCardBytes, placeholderNs, placeholderBytes, cards;
    private static final com.sun.management.ThreadMXBean THREADS =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    static int playoutsPerRoot = Integer.getInteger("copyStudy.playouts", 3);
    private static int seed;

    private LibraryTouch() {}

    static void study(Game source) {
        placeholders(source);
        for (int r = 0; r < playoutsPerRoot; r++) {
            playout(source, 1000003L * ++seed);
        }
    }

    // ---- placeholder cost

    private static void placeholders(Game source) {
        Game g = new GameCopier(source).withStack(true).makeCopy();
        List<Card> lib = new ArrayList<>();
        for (Player p : g.getPlayers()) {
            p.getCardsIn(ZoneType.Library).forEach(lib::add);
        }
        for (int round = 0; round < 2; round++) {
            long b0 = THREADS.getCurrentThreadAllocatedBytes();
            long t0 = System.nanoTime();
            for (Card c : lib) {
                CardFactory.getCard(c.getPaperCard(), c.getOwner(), c.getId(), g);
            }
            long t1 = System.nanoTime();
            long b1 = THREADS.getCurrentThreadAllocatedBytes();
            for (Card c : lib) {
                placeholder(c, g);
            }
            long t2 = System.nanoTime();
            long b2 = THREADS.getCurrentThreadAllocatedBytes();
            if (round == 1) {
                getCardNs += t1 - t0;
                getCardBytes += b1 - b0;
                placeholderNs += t2 - t1;
                placeholderBytes += b2 - b1;
                cards += lib.size();
            }
        }
    }

    /** A card with the front face's characteristics (name, types, cost, colour, power, toughness) and no abilities. */
    static Card placeholder(Card like, Game g) {
        Card c = new Card(like.getId(), like.getPaperCard(), g);
        c.setOwner(like.getOwner());
        ICardFace f = like.getPaperCard().getRules().getMainPart();
        CardState st = c.getState(forge.card.CardStateName.Original);
        st.setName(f.getName());
        st.setType(new CardType(f.getType()));
        st.setManaCost(f.getManaCost());
        st.setColor(f.getColor());
        st.setBasePower(f.getIntPower());
        st.setBaseToughness(f.getIntToughness());
        return c;
    }

    // ---- playouts

    private static void playout(Game source, long s) {
        Game copy = new GameCopier(source).withStack(true).makeCopy();
        for (Player p : copy.getRegisteredPlayers()) {
            p.dangerouslySetController(new PlayerControllerAi(copy, p,
                new LobbyPlayerAi(p.getName(), Collections.emptySet())));
        }
        int[] row = new int[7];
        Object listener = new Object() {
            @Subscribe
            public void zone(GameEventCardChangeZone e) {
                if (e.from() != null && e.from().zoneType() == ZoneType.Library && e.to() != null
                        && e.to().zoneType() != ZoneType.Library) {
                    row[0]++;
                    if (e.to().zoneType() == ZoneType.Hand) {
                        row[1]++;
                    }
                    EXITS_TO.merge(String.valueOf(e.to().zoneType()), 1, Integer::sum);
                }
            }

            @Subscribe
            public void shuffle(GameEventShuffle e) {
                row[4]++;
            }
        };
        copy.subscribeToEvents(listener);
        Set<SpellAbility> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Thread t = new Thread(() -> {
            ForgeRandom.seed(s); // this thread's own stream: the caller's is left as it is
            PhaseHandler ph = copy.getPhaseHandler();
            int rootTurn = ph.getTurn();
            try {
                while (!copy.isGameOver() && ph.getTurn() == rootTurn && row[5] < 20000) {
                    for (SpellAbilityStackInstance si : copy.getStack()) {
                        SpellAbility sa = si.getSpellAbility();
                        if (sa != null && seen.add(sa)) {
                            classify(sa, row);
                        }
                    }
                    ph.mainLoopStep();
                    row[5]++;
                }
                row[6] = 1;
            } catch (RuntimeException e) {
                APIS.merge("playout failed: " + e.getClass().getSimpleName(), 1, Integer::sum);
            }
        }, "Game-libtouch");
        t.start();
        try {
            t.join(120_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            APIS.merge("playout timed out", 1, Integer::sum);
            t.interrupt();
        }
        synchronized (PLAYOUTS) {
            PLAYOUTS.add(row);
        }
    }

    private static void classify(SpellAbility top, int[] row) {
        for (SpellAbility sa = top; sa != null; sa = sa.getSubAbility()) {
            if (sa.getApi() == null) {
                continue;
            }
            String api = sa.getApi().name();
            String origin = sa.getParamOrDefault("Origin", "");
            boolean library;
            switch (api) {
                case "ChangeZone", "ChangeZoneAll" -> library = origin.contains("Library");
                case "Dig", "DigMultiple", "DigUntil", "PeekAndReveal", "RearrangeTopOfLibrary", "Scry", "Surveil",
                     "Explore", "Discover", "Seek", "Mill", "Draw", "Shuffle" -> library = true;
                default -> library = false;
            }
            if (library) {
                APIS.merge(api + (origin.isEmpty() ? "" : " Origin$ " + origin) + "  [" + top.getHostCard().getName() + "]", 1,
                    Integer::sum);
                if (api.startsWith("ChangeZone")) {
                    row[3]++; // a search: every library card is filtered by its characteristics
                } else if (!api.equals("Draw") && !api.equals("Shuffle")) {
                    row[2]++;
                }
            }
        }
    }

    static void report() {
        if (cards > 0) {
            System.out.printf("placeholder: library cards %d, getCard %.1f us / %.1f KB per card, placeholder %.1f us / %.1f KB%n",
                cards, getCardNs / 1e3 / cards, getCardBytes / 1024.0 / cards, placeholderNs / 1e3 / cards,
                placeholderBytes / 1024.0 / cards);
        }
        if (PLAYOUTS.isEmpty()) {
            return;
        }
        int n = PLAYOUTS.size();
        double[] mean = new double[7];
        int withSearch = 0;
        int withExit = 0;
        int withLook = 0;
        int[] exitHist = new int[8];
        for (int[] r : PLAYOUTS) {
            for (int i = 0; i < 7; i++) {
                mean[i] += r[i] / (double) n;
            }
            withSearch += r[3] > 0 ? 1 : 0;
            withExit += r[0] > 0 ? 1 : 0;
            withLook += r[2] > 0 ? 1 : 0;
            exitHist[Math.min(7, r[0])]++;
        }
        System.out.printf("library touch: playouts %d (finished %.0f%%), mean exits %.2f (to hand %.2f), look effects %.2f, "
                + "searches %.2f, shuffles %.2f, loop steps %.0f%n", n, 100 * mean[6], mean[0], mean[1], mean[2], mean[3],
            mean[4], mean[5]);
        System.out.printf("library touch: playouts with a search %.1f%%, with a card leaving %.1f%%, with a look %.1f%%%n",
            100.0 * withSearch / n, 100.0 * withExit / n, 100.0 * withLook / n);
        System.out.println("library touch: exits per playout histogram 0..7+ " + java.util.Arrays.toString(exitHist));
        EXITS_TO.forEach((k, v) -> System.out.println("library exit to " + k + " " + v));
        APIS.forEach((k, v) -> System.out.println("library api " + v + " " + k));
    }
}
