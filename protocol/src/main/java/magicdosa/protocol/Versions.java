package magicdosa.protocol;

/** Version numbers checked at game start (see the design doc, protocol section). Bump on every structural change. */
public final class Versions {
    /** Schema of the messages in proto/magicdosa/v1. */
    public static final int PROTOCOL = 40; // 40 (2026-12-05, user decision "탐색 보장"): SearchRun.prior_mix, the uniform share of the root's policy prior (shard schema 11). 39 (2026-12-05, audit-search F4 option 가): SearchRun.turn_playout, turn_playout_max_requests (in-turn tree exits played on by the policy head to the turn boundary by default; no shard change). 38 (2026-12-04, audit R2): optional costs (kicker) asked once per cast, not while the seat's abilities are listed; a replayed record from before is asked as it was. 37 (2026-12-04, audit-search F1): SearchRun.leaf_view (every leaf valued as the root seat by default; shard schema 10). 36 (2026-12-04, encoder 11): plotted, attacked_this_turn, exiled_until_leaves_id, loyalty_activated_this_turn on GameObject; StackItem.optional_costs, cant_be_countered; GameGlobal.extra_combats_pending; PlayerState.library_top_known_to_owner; OpponentCastable for graveyard and exile cards. 35 (2026-12-03, audit G5): SearchRun.node_key (tree nodes keyed canonically by default; shard schema 9; 34 is payUnlessCost's). 34 (2026-12-03): CHOOSE_OPTION "payUnlessCost" for an unless cost with a non-mana part (a shock land's life), DecisionContext.unless_cost. 33 (2026-12-03): SearchRun.q_floor, q_floor_tree (completed-Q normalizer floors, default 0; shard schema 8). 32 (2026-12-02): encoder 10 inputs (potential casts from the graveyard and exile with every cost part judged, ...). 31 (2026-12-02): SearchSkipReason STACK_NOT_COPYABLE, NO_ANCHOR (P4′ policy head where search cannot copy). 30 (2026-12-01): mana payment A′ (paid_source_ids, cost_after, ManaSourceCandidate.life)

    private Versions() {
    }
}
