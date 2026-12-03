package magicdosa.agent.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import magicdosa.protocol.v1.SearchNodeKey;
import org.junit.jupiter.api.Test;

/** SearchRun.node_key records the key the search's tree used (audit-data, 2026-12-03), not the JVM switch alone. */
class NodeKeyRecordTest {

    @Test
    void theRecordedKeyIsTheOneTheTreeUsed() {
        SearchConfig gumbel = SearchConfig.of(12).withGumbel(new SearchConfig.Gumbel(false, 16, 50, 0.1, true));
        boolean was = ForgeSearchGame.NODE_KEY_CANONICAL;
        try {
            ForgeSearchGame.NODE_KEY_CANONICAL = true;
            assertEquals(SearchNodeKey.SEARCH_NODE_KEY_CANONICAL, SearchResult.nodeKey(gumbel));
            ForgeSearchGame.NODE_KEY_CANONICAL = false;
            assertEquals(SearchNodeKey.SEARCH_NODE_KEY_RAW, SearchResult.nodeKey(gumbel));
            // UCB1 with tree reuse (on by default): tree reuse's key, whatever the switch says
            SearchNodeKey ucb = SearchResult.nodeKey(SearchConfig.of(12).withGumbel(null));
            assertEquals(TreeReuse.MODE == TreeReuse.Mode.ON ? SearchNodeKey.SEARCH_NODE_KEY_REUSE
                : SearchNodeKey.SEARCH_NODE_KEY_RAW, ucb); // switch false here
        } finally {
            ForgeSearchGame.NODE_KEY_CANONICAL = was;
        }
    }
}
