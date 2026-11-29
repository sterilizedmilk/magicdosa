package magicdosa.agent.shadow;

import forge.ai.AiCache;
import forge.game.Game;
import magicdosa.agent.search.SearchConfig;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Game copies made by search are freed once their games are over. Forge's per-game AiCache once kept every game it had
 * seen (a WeakHashMap whose cached values held the game's players), so agent-core ran out of heap within a game or two
 * of a real search run. Each copy here also gets an AiCache entry holding one of its players, as the AI's board
 * evaluation does, so the test fails on such a cache whether or not the rollouts happen to call it.
 */
class CopyReleaseTest {

    private static Scenario combat(String name) {
        Scenario s = new Scenario(name, 5, 0);
        s.seat(0).deck("Mountain", 30).deck("Monastery Swiftspear", 30)
            .library("Mountain", "Mountain", "Mountain", "Mountain", "Mountain", "Mountain")
            .hand("Mountain", "Monastery Swiftspear")
            .battlefield("Mountain", "Mountain", "Monastery Swiftspear", "Monastery Swiftspear");
        s.seat(1).deck("Forest", 30).deck("Monastery Swiftspear", 30)
            .library("Forest", "Forest", "Forest", "Forest")
            .hand("Forest")
            .battlefield("Forest", "Forest", "Monastery Swiftspear");
        s.search = SearchConfig.of(6);
        return s;
    }

    @Test
    void searchedCopiesAreFreedAfterTheirGames() throws Exception {
        List<WeakReference<Game>> copies = Collections.synchronizedList(new ArrayList<>());
        GameCopier.copyWatcher = g -> {
            copies.add(new WeakReference<>(g));
            AiCache.getCached(g, "CopyReleaseTest", () -> 0, List.of(AiCache::identity), g.getPlayers().get(0));
        };
        try {
            for (int i = 0; i < 3; i++) {
                combat("copy-release-" + i).play(2);
            }
        } finally {
            GameCopier.copyWatcher = null;
        }
        assertTrue(copies.size() > 10, "search made only " + copies.size() + " copies");
        int alive = copies.size();
        for (int round = 0; round < 20 && alive > 0; round++) {
            System.gc();
            Thread.sleep(100);
            alive = 0;
            for (WeakReference<Game> c : copies) {
                if (c.get() != null) {
                    alive++;
                }
            }
        }
        System.out.println("copy release: " + copies.size() + " copies, " + alive + " still reachable");
        assertEquals(0, alive, "of " + copies.size() + " copies made by search, " + alive + " are still reachable");
    }
}
