package magicdosa.adapter.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import forge.card.CardEdition;
import forge.model.FModel;
import forge.token.TokenDb;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Forge's token database fills its map lazily and unsynchronized: two games making a token at once corrupted it
 * (league gen1 benchmark 2026-12-07, NPE in {@code TokenDb.loadTokenFromSet}). After {@link GameCreation} loads every
 * edition's tokens, lookups from many threads read the map without adding to it.
 */
class TokenPreloadTest {
    @Test
    void tokenLookupsAfterThePreloadOnlyRead() throws Exception {
        System.setProperty("java.awt.headless", "true");
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        forge.gui.GuiBase.setInterface(new forge.GuiDesktop());
        FModel.initialize(null, null);
        int broken = GameCreation.loadTokens();
        assertTrue(broken < 100, "edition token entries without a script: " + broken);
        TokenDb db = FModel.getMagicDb().getAllTokens();
        int loaded = mapSize(db);
        assertTrue(loaded > 0, "tokens loaded");

        // token lookups as games make them: by edition, and by name alone (the fallback over editions)
        List<String[]> lookups = new ArrayList<>();
        for (CardEdition e : FModel.getMagicDb().getEditions()) {
            for (String name : e.getTokens().keySet()) {
                lookups.add(new String[] {name, e.getCode()});
                if (lookups.size() % 7 == 0) {
                    lookups.add(new String[] {name, null});
                }
            }
        }
        assertTrue(lookups.size() > 100, "token lookups " + lookups.size());

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                int from = t;
                done.add(pool.submit(() -> {
                    for (int i = from; i < lookups.size(); i += 3) {
                        String[] l = lookups.get(i);
                        try {
                            assertNotNull(l[1] == null ? db.getToken(l[0]) : db.getToken(l[0], l[1]), l[0]);
                        } catch (RuntimeException e) {
                            // an edition entry without a token script fails with or without the preload
                            if (!String.valueOf(e.getMessage()).startsWith("wrong token name")) {
                                throw e;
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : done) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(loaded, mapSize(db), "lookups after the preload added tokens (a write racing other games)");
    }

    private static int mapSize(TokenDb db) throws ReflectiveOperationException {
        Field f = TokenDb.class.getDeclaredField("allTokenByName");
        f.setAccessible(true);
        return ((com.google.common.collect.Multimap<?, ?>) f.get(db)).size();
    }
}
