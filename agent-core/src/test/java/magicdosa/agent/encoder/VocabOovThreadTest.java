package magicdosa.agent.encoder;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One agent-core serving several games encodes their shards with one vocabulary: a game's shard counts only the misses
 * of its own encoding (the shard's {@code oov} column and metadata), not those of a game encoding at the same time.
 */
class VocabOovThreadTest {

    @Test
    void missesOnAnotherThreadAreNotThisThreads() throws Exception {
        Vocab v = Vocab.load();
        long here = v.oovCountOnThisThread();
        long all = v.oovCount();
        Thread other = new Thread(() -> {
            for (int i = 0; i < 5; i++) {
                v.of(Vocab.Kind.CARD, "no such card " + i);
            }
        });
        other.start();
        other.join();
        v.of(Vocab.Kind.CARD, "no such card here");
        assertEquals(here + 1, v.oovCountOnThisThread());
        assertEquals(all + 6, v.oovCount());
    }
}
