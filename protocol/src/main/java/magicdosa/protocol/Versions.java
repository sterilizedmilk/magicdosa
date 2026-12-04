package magicdosa.protocol;

/** Version numbers checked at game start (see the design doc, protocol section). Bump on every structural change. */
public final class Versions {
    /** Schema of the messages in proto/magicdosa/v1. */
    public static final int PROTOCOL = 37; // 37 here: measurement-only branch measure/f4-turnplayout-mix-e10 = e6fad55 (turn playout) + SearchRun.prior_mix (field 37, protocol 40 on main; shard schema 11). Before that: claude/leaf-root-view-e10 = da11845 (protocol 35, encoder 10) + SearchRun.leaf_view (audit-search F1), no encoder 11. 35 (2026-12-03, audit G5): SearchRun.node_key (tree nodes keyed canonically by default; shard schema 9; 34 is payUnlessCost's). 34 (2026-12-03): CHOOSE_OPTION "payUnlessCost" for an unless cost with a non-mana part (a shock land's life), DecisionContext.unless_cost. 33 (2026-12-03): SearchRun.q_floor, q_floor_tree (completed-Q normalizer floors, default 0; shard schema 8). 32 (2026-12-02): encoder 10 inputs (potential casts from the graveyard and exile with every cost part judged, ...). 31 (2026-12-02): SearchSkipReason STACK_NOT_COPYABLE, NO_ANCHOR (P4′ policy head where search cannot copy). 30 (2026-12-01): mana payment A′ (paid_source_ids, cost_after, ManaSourceCandidate.life)

    private Versions() {
    }
}
