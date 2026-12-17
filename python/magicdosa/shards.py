"""Reads agent-core's training shards and batches them (encoder E5-E7).

A shard is one game's Arrow IPC file written by agent-core: one row per decision step, variable-length values as flat
lists, feature names and versions in the schema metadata. This module only pads, reshapes and masks; it never
computes features (the encoder lives in agent-core alone).
"""

from __future__ import annotations

from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc

from . import versions

# Decider and Prior values (proto decision.proto)
DECIDER_MODEL = 1
PRIOR_UNIFORM = 2

INT_LISTS = ("token_kind", "token_card", "token_key", "attr_token", "attr_string", "rel_src", "rel_dst", "rel_kind", "deck_card", "deck_count",
             "deck_group", "cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key", "cand_string",
             "priv_opp_hand", "priv_my_library", "priv_opp_library")


class VersionMismatch(ValueError):
    """The shard was written with other protocol, encoder or vocabulary versions than this package expects."""


def metadata(table: pa.Table) -> Dict[str, str]:
    raw = table.schema.metadata or {}
    return {k.decode(): v.decode() for k, v in raw.items()}


def handicap_of(meta: Dict[str, str]) -> bool:
    """Whether shard metadata carries a handicap mulligan (forced_mulligans "n0,n1" with a nonzero count)."""
    return any(n not in ("", "0") for n in meta.get("forced_mulligans", "").split(","))


def is_handicap_shard(path: Path | str) -> bool:
    """Whether the shard file is a handicap mulligan game, read from the schema only (no rows loaded)."""
    try:
        with pa.OSFile(str(path), "rb") as f:
            raw = ipc.open_file(f).schema.metadata or {}
    except pa.ArrowInvalid:   # not a readable shard: whoever reads it for real refuses it with the reason
        return False
    return handicap_of({k.decode(): v.decode() for k, v in raw.items()})


class HandicapShard(ValueError):
    """A shard of a handicap mulligan measurement (meta forced_mulligans, 2026-12-17) given to a training or gate reader."""


def read_shard(path: Path | str, protocols: Optional[Sequence[int]] = None, handicap_ok: bool = False) -> pa.Table:
    """One game's samples; refuses a shard whose versions differ from versions.py (design: 버전 검증).
    `protocols` lists further accepted protocol versions, for training on older shards whose tensors are the same
    (versions.COMPATIBLE_PROTOCOLS are always accepted): the encoder version must be versions.ENCODER_VERSION or one of
    versions.COMPATIBLE_ENCODERS (same tensors), the vocabulary version too or be one of versions.COMPATIBLE_VOCABS
    (append-only)
    (the encoder version is what fixes the tensors)."""
    with open(str(path), "rb") as f:          # read fully: a memory map keeps the file locked on Windows
        table = ipc.open_file(pa.BufferReader(f.read())).read_all()
    meta = metadata(table)
    if not handicap_ok and handicap_of(meta):
        raise HandicapShard(f"{path}: a handicap mulligan game (forced_mulligans {meta['forced_mulligans']}): a measurement, "
                            "never training, gate, promotion, benchmark or holdout data")
    accepted = ({str(versions.PROTOCOL_VERSION)} | {str(p) for p in versions.COMPATIBLE_PROTOCOLS}
                | {str(p) for p in (protocols or ())})
    if meta.get("protocol_version") not in accepted:
        raise VersionMismatch(f"{path}: protocol_version {meta.get('protocol_version')}, expected one of "
                              f"{sorted(accepted)}")
    encoders = {str(versions.ENCODER_VERSION)} | {str(e) for e in versions.COMPATIBLE_ENCODERS}
    if meta.get("encoder_version") not in encoders:
        raise VersionMismatch(f"{path}: encoder_version {meta.get('encoder_version')}, expected one of {sorted(encoders)}")
    vocabs = {str(versions.VOCAB_VERSION)} | {str(v) for v in versions.COMPATIBLE_VOCABS}
    if meta.get("vocab_version") not in vocabs:
        raise VersionMismatch(f"{path}: vocab_version {meta.get('vocab_version')}, expected one of {sorted(vocabs)}")
    schema = int(meta.get("shard_schema_version", "1"))
    if schema > versions.SHARD_SCHEMA_VERSION:
        raise VersionMismatch(f"{path}: shard_schema_version {schema}, newer than {versions.SHARD_SCHEMA_VERSION}")
    return with_schema2_columns(table)


# search_status values (agent-core ShardWriter.STATUS_*): no search decision on the step, search ran (every step of a
# multi-step search), skipped for a cause (search_skip_reason), aborted by the wall-clock safety net (shadow stopped),
# and (shard schema 6, protocol 29) search ran on a reduced budget: budget randomization in self-play, a value target
# only, never a policy target (policy_target_rows).
STATUS_NONE, STATUS_COMPLETED, STATUS_SKIPPED, STATUS_ABORTED, STATUS_REDUCED_BUDGET = 0, 1, 2, 3, 4
# kill_check values (protocol KillCheckOutcome), from the deciding seat's view: not checked, checked with no confirmed
# kill or death, attacking with everything is a confirmed kill, the attack is lethal whatever is blocked
KILL_CHECK_NOT_CHECKED, KILL_CHECK_NONE, KILL_CHECK_KILL, KILL_CHECK_DEATH = 0, 1, 2, 3
# search_algorithm values (protocol SearchAlgorithm): no search on the row, UCB1, Gumbel
SEARCH_NONE, SEARCH_UCB1, SEARCH_GUMBEL = 0, 1, 2
SKIP_REASON_SHADOW_STOPPED = 6


def search_status(table: pa.Table) -> np.ndarray:
    """search_status as agent-core derives it, from search_ran and search_skip_reason (for shards written before it)."""
    ran = table.column("search_ran").to_numpy(zero_copy_only=False).astype(bool)
    skip = table.column("search_skip_reason").to_numpy()
    out = np.where(skip == SKIP_REASON_SHADOW_STOPPED, STATUS_ABORTED, np.where(skip != 0, STATUS_SKIPPED, STATUS_NONE))
    return np.where(ran, STATUS_COMPLETED, out).astype(np.int32)


def with_schema2_columns(table: pa.Table) -> pa.Table:
    """The table with the shard-schema-2 columns: an older shard gets search_status derived from its method columns,
    search_root_value NaN, no tree reuse and empty per-candidate lists (no N, Q or prior was recorded then)."""
    n = table.num_rows
    if "search_status" not in table.column_names:
        table = table.append_column(pa.field("search_status", pa.int32(), nullable=False),
                                    pa.array(search_status(table), type=pa.int32()))
    if "search_root_value" not in table.column_names:
        table = table.append_column(pa.field("search_root_value", pa.float32(), nullable=False),
                                    pa.array(np.full(n, np.nan, dtype=np.float32)))
    for name, kind in (("search_tree_reuse", pa.int32()), ("search_inherited_visits", pa.int64()),
                       ("kill_check", pa.int32()), ("kill_check_approximate", pa.int32())):
        if name not in table.column_names:   # no tree reuse and no kill-check verdict recorded before protocol 17
            table = table.append_column(pa.field(name, kind, nullable=False), pa.array(np.zeros(n), type=kind))
    if "search_algorithm" not in table.column_names:   # before protocol 18 every search was UCB1
        status = table.column("search_status").to_numpy()
        table = table.append_column(pa.field("search_algorithm", pa.int32(), nullable=False),
                                    pa.array(np.where(status == STATUS_COMPLETED, SEARCH_UCB1, 0).astype(np.int32)))
    if "search_gumbel_noise" not in table.column_names:
        table = table.append_column(pa.field("search_gumbel_noise", pa.int32(), nullable=False),
                                    pa.array(np.zeros(n, dtype=np.int32)))
    for name, kind in (("cand_visits", pa.int32()), ("cand_q", pa.float32()), ("cand_prior", pa.float32()),
                       ("cand_deals_n", pa.int32()), ("cand_deals_mean", pa.float32()), ("cand_deals_var", pa.float32())):
        if name not in table.column_names:
            # the writer's types (ShardWriter: nothing nullable): a buffer of old and new shards is concatenated
            item = pa.list_(pa.field("item", kind, nullable=False))
            table = table.append_column(pa.field(name, item, nullable=False), pa.array([[] for _ in range(n)], type=item))
    # shard schema 19: opponent-head labels read as unknown (kind 0, valid 0). finetune keeps only the columns every
    # shard of a buffer has, so without this one older shard would silently drop the labels of all the newer ones
    for name in ("lbl_opp_next_kind", "lbl_opp_next_card", "lbl_opp_next_key", "lbl_opp_hand_valid"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int32(), nullable=False), pa.array(np.zeros(n, dtype=np.int32)))
    if "lbl_opp_hand_hidden" not in table.column_names:
        item = pa.list_(pa.field("item", pa.int32(), nullable=False))
        table = table.append_column(pa.field("lbl_opp_hand_hidden", item, nullable=False),
                                    pa.array([[] for _ in range(n)], type=item))
    # shard schema 5 (protocol 27): settings not recorded before read as unknown (0, NaN, empty)
    for name in SCHEMA5_INT:
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int32(), nullable=False), pa.array(np.zeros(n, dtype=np.int32)))
    for name in ("search_c_visit", "search_c_scale"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.float32(), nullable=False),
                                        pa.array(np.full(n, np.nan, dtype=np.float32)))
    for name in ("search_leaf_model", "search_leaf_model_sha256"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.string(), nullable=False), pa.array([""] * n, type=pa.string()))
    # shard schema 6 (protocol 29): before budget randomization every search got its full budget
    if "search_full_budget" not in table.column_names:
        full = (table.column("search_budget").to_numpy().astype(np.int64) if "search_budget" in table.column_names
                else np.zeros(n, dtype=np.int64))
        table = table.append_column(pa.field("search_full_budget", pa.int64(), nullable=False), pa.array(full))
    # shard schema 7 (protocol 30, mana payment A′): payment_format, 0 for older shards (no A′ payment steps)
    if "payment_format" not in table.column_names:
        table = table.append_column(pa.field("payment_format", pa.int32(), nullable=False),
                                    pa.array(np.zeros(n, dtype=np.int32)))
    # shard schema 9 (protocol 35): the node key; older shards did not record it (0; they keyed nodes raw)
    # shard schema 13 (protocol 41): search_carry, the subtree carry-over outcome (0: not recorded)
    # shard schema 14 (protocol 43): the mulligan values a value-network MULLIGAN compared (NaN / 0 elsewhere and before)
    # shard schema 15 (protocol 44): mull_explored, a self-play exploration mulligan (0 before)
    # shard schema 16 (protocol 48): search_common_deals, Gumbel arms compared on shared deals (0 before: independent)
    for name in ("mull_hands6", "mull_hands5", "mull_hands4", "mull_cached", "mull_explored"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int32(), nullable=False), pa.array(np.zeros(n, dtype=np.int32)))
    for name in ("mull_keep", "mull_v6", "mull_v5", "mull_v4"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.float32(), nullable=False),
                                        pa.array(np.full(n, np.nan, dtype=np.float32)))
    # shard schema 18 (protocol 51): search_leaf_value (0 not recorded = game value), search_match_leverage below
    for name in ("search_node_key", "search_depth_max", "search_leaf_view", "search_carry",
                 "search_common_deals", "search_leaf_value", "search_deals_n"):   # 0: not recorded
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int32(), nullable=False), pa.array(np.zeros(n, dtype=np.int32)))
    for name in ("search_simulations", "search_failed_sims"):   # 0: not recorded
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int64(), nullable=False), pa.array(np.zeros(n, dtype=np.int64)))
    # shard schema 20 (protocol 52): the turn playout's cap was not recorded in shards before (-1); no quiet cut existed
    for name, unknown in (("search_playout_max_requests", -1), ("search_playout_cut_quiet", 0)):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int32(), nullable=False),
                                        pa.array(np.full(n, unknown, dtype=np.int32)))
    # shard schema 21 (protocol 56, recording only): the search's cost, -1 / NaN where not recorded
    for name in ("search_tree_decisions", "search_playout_decisions", "search_leaf_evaluations", "search_network_runs",
                 "search_network_calls"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.int64(), nullable=False), pa.array(np.full(n, -1, dtype=np.int64)))
    if "search_cpu_ms" not in table.column_names:
        table = table.append_column(pa.field("search_cpu_ms", pa.float32(), nullable=False),
                                    pa.array(np.full(n, np.nan, dtype=np.float32)))
    if "search_depth_mean" not in table.column_names:   # tree steps per simulation, not recorded before
        table = table.append_column(pa.field("search_depth_mean", pa.float32(), nullable=False),
                                    pa.array(np.full(n, np.nan, dtype=np.float32)))
    # shard schema 19 (protocol 51, docs/value-shape.md): the per-deal value spread, NaN where not recorded
    for name in ("search_deals_mean", "search_deals_var", "search_deals_below", "search_deals_above",
                 "search_deals_extreme"):
        if name not in table.column_names:
            table = table.append_column(pa.field(name, pa.float32(), nullable=False),
                                        pa.array(np.full(n, np.nan, dtype=np.float32)))
    if "search_match_leverage" not in table.column_names:   # shard schema 18: 0, game value
        table = table.append_column(pa.field("search_match_leverage", pa.float32(), nullable=False),
                                    pa.array(np.zeros(n, dtype=np.float32)))
    # shard schema 12 (F4): row kind (older shards hold decision rows only) and the uncapped game turn
    if "row_kind" not in table.column_names:
        table = table.append_column(pa.field("row_kind", pa.int32(), nullable=False),
                                    pa.array(np.zeros(n, dtype=np.int32)))
    if "game_turn" not in table.column_names:
        table = table.append_column(pa.field("game_turn", pa.int32(), nullable=False),
                                    pa.array(_turn_feature(table)))
    # shard schema 8 (protocol 33): the completed-Q normalizer floors; older searches ran without one (0), no search NaN
    # shard schema 11 (protocol 40): the root prior's uniform share, the same way (older searches mixed nothing)
    for name in ("search_q_floor", "search_q_floor_tree", "search_prior_mix"):
        if name not in table.column_names:
            searched = ~np.isnan(table.column("search_c_scale").to_numpy(zero_copy_only=False).astype(np.float32))
            table = table.append_column(pa.field(name, pa.float32(), nullable=False),
                                        pa.array(np.where(searched, 0, np.nan).astype(np.float32)))
    return table


ROW_DECISION = 0
ROW_BOUNDARY = 1   # shard schema 12: a turn-boundary header (agent-core ShardWriter.ROW_BOUNDARY)


def _turn_feature(table: pa.Table) -> np.ndarray:
    """The game turn from the "turn" global feature (min(40, turn) / 40), for shards before schema 12."""
    if table.num_rows == 0:
        return np.zeros(0, dtype=np.int32)
    names = feature_names(table, "global")
    g = table.column("global").to_numpy(zero_copy_only=False)
    i = names.index("turn")
    return np.array([int(round(float(r[i]) * 40)) for r in g], dtype=np.int32)


def boundary_rows(table: pa.Table) -> np.ndarray:
    """Turn-boundary header rows (shard schema 12, F4): value only, never a policy target."""
    if "row_kind" not in table.column_names:
        return np.zeros(table.num_rows, dtype=bool)
    return table.column("row_kind").to_numpy() == ROW_BOUNDARY


def reduced_budget_rows(table: pa.Table) -> np.ndarray:
    """Rows whose search ran on a reduced budget (search_status 4, budget randomization in self-play, protocol 29):
    value targets only. Older shards have none."""
    if "search_status" not in table.column_names:
        return np.zeros(table.num_rows, bool)
    return table.column("search_status").to_numpy() == STATUS_REDUCED_BUDGET


# shard schema 5 integer columns (search settings that change the targets; agent-core ShardWriter)
SCHEMA5_INT = ("search_gumbel_k", "search_q_normalize", "search_combat_leaf", "search_root_arms", "search_copy_knowledge")
# shard schema 9 (protocol 35): how the tree's nodes below the root were keyed (0 not recorded, 1 raw, 2 canonical,
# 3 tree reuse's key)
NODE_KEY_RAW = 1
NODE_KEY_CANONICAL = 2
NODE_KEY_REUSE = 3


SKIP_REASON_SEARCH_FAILED = 5


def search_health(table: pa.Table) -> Dict[str, object]:
    """Search-health numbers of a shard table (2026-12-03 user decision B; the generation report reads them).

    Over the rows where a search ran (search_status completed or reduced budget):
    - searches: their number
    - node_per_sim_share: share where every simulation made a new node (search_nodes - 1 >= search_simulations), the
      symptom of a tree that never grows (audit G5)
    - depth1_share: share whose deepest walk was one tree step (search_depth_max <= 1); NaN without depth columns
    - depth_mean: mean of search_depth_mean; NaN without depth columns
    - failed_sim_rate: failed simulations / simulations started
    And over every row: skip_reasons (search_skip_reason value -> count, skipped rows only), search_failed_rows
    (rows skipped because every simulation failed). Shards before schema 9 read their depth and counts as not
    recorded: depth NaN, and the counts 0, so node_per_sim_share and failed_sim_rate are then NaN.
    """
    table = with_schema2_columns(table)
    status = table.column("search_status").to_numpy()
    ran = (status == STATUS_COMPLETED) | (status == STATUS_REDUCED_BUDGET)
    sims = table.column("search_simulations").to_numpy()[ran].astype(np.float64)
    nodes = table.column("search_nodes").to_numpy()[ran].astype(np.float64)
    failed = table.column("search_failed_sims").to_numpy()[ran].astype(np.float64)
    depth_max = table.column("search_depth_max").to_numpy()[ran]
    depth_mean = table.column("search_depth_mean").to_numpy(zero_copy_only=False)[ran].astype(np.float64)
    recorded = sims > 0
    known_depth = ~np.isnan(depth_mean)
    skip = table.column("search_skip_reason").to_numpy()
    skipped = status == STATUS_SKIPPED
    reasons, counts = np.unique(skip[skipped], return_counts=True)
    return {
        "searches": int(ran.sum()),
        "node_per_sim_share": float((nodes[recorded] - 1 >= sims[recorded]).mean()) if recorded.any() else float("nan"),
        "depth1_share": float((depth_max[known_depth] <= 1).mean()) if known_depth.any() else float("nan"),
        "depth_mean": float(depth_mean[known_depth].mean()) if known_depth.any() else float("nan"),
        "failed_sim_rate": float(failed[recorded].sum() / sims[recorded].sum()) if recorded.any() else float("nan"),
        "skip_reasons": {int(r): int(c) for r, c in zip(reasons, counts)},
        "search_failed_rows": int((skipped & (skip == SKIP_REASON_SEARCH_FAILED)).sum()),
    }


def feature_names(table: pa.Table, group: str) -> List[str]:
    """Feature names of 'global', 'token', 'candidate' or 'deck' (encoder 12) rows, in column order."""
    return metadata(table)[group + "_features"].split(",")


def policy_rows(table: pa.Table) -> np.ndarray:
    """Rows usable as policy labels: decided by the model with a learned prior or a search (not uniform random)."""
    decider = table.column("decider").to_numpy()
    prior = table.column("prior").to_numpy()
    searched = table.column("search_ran").to_numpy(zero_copy_only=False)
    return ((decider == DECIDER_MODEL) & ((prior != PRIOR_UNIFORM) | searched) & ~reduced_budget_rows(table)
            & ~boundary_rows(table))


def one_chunk(column: pa.ChunkedArray) -> pa.Array:
    """The column as one array, without a copy when it already is one: combine_chunks copies even a single chunk, which
    made every training batch copy whole columns of the buffer (2026-12-16)."""
    if column.num_chunks == 1:
        return column.chunk(0)
    return column.combine_chunks()


def list_lengths(table: pa.Table, name: str) -> np.ndarray:
    """Number of values of a list column in every row."""
    offsets = one_chunk(table.column(name)).offsets.to_numpy()
    return np.diff(offsets)


def _padded(table: pa.Table, name: str, rows: np.ndarray, width: int, fill, dtype) -> tuple:
    """[B, N] (width 1) or [B, N, width] padded array of a list column and its [B, N] mask, N >= 1. Vectorized over
    the column's offsets (no per-row Python loop)."""
    column = one_chunk(table.column(name))
    offsets = column.offsets.to_numpy()
    values = column.values.to_numpy(zero_copy_only=False)
    starts = offsets[rows]
    counts = (offsets[rows + 1] - starts) // width
    n = max(int(counts.max()) if len(rows) else 0, 1)
    pos = np.arange(n)
    mask = pos[None, :] < counts[:, None]
    idx = starts[:, None] + pos[None, :] * width                               # [B, N] first element of each item
    if width > 1:
        idx = idx[:, :, None] + np.arange(width)[None, None, :]
        item_mask = mask[:, :, None]
    else:
        item_mask = mask
    taken = values[np.where(item_mask, idx, 0)] if len(values) else np.zeros(idx.shape, dtype=values.dtype)
    return np.where(item_mask, taken, fill).astype(dtype), mask


def make_batch(table: pa.Table, rows: Optional[Sequence[int]] = None) -> Dict[str, np.ndarray]:
    """Padded arrays for the given rows (all rows by default). Token and candidate references are positions in the
    row's token list (-1 = none); padding is 0 for vocabulary indices and -1 for references."""
    if rows is None:
        rows = range(table.num_rows)
    rows = np.asarray(list(rows), dtype=np.int64)
    t_width = len(feature_names(table, "token"))
    c_width = len(feature_names(table, "candidate"))
    batch: Dict[str, np.ndarray] = {}
    batch["global"], _ = _padded(table, "global", rows, len(feature_names(table, "global")), 0.0, np.float32)
    batch["global"] = batch["global"][:, 0]
    batch["token_feat"], batch["token_mask"] = _padded(table, "token_feat", rows, t_width, 0.0, np.float32)
    for name in ("token_kind", "token_card", "token_key"):
        batch[name], _ = _padded(table, name, rows, 1, 0, np.int64)
    # encoder 7: token attributes (keywords, types, counters), summed as string embeddings into their tokens
    batch["attr_token"], batch["attr_mask"] = _padded(table, "attr_token", rows, 1, -1, np.int64)
    batch["attr_string"], _ = _padded(table, "attr_string", rows, 1, 0, np.int64)
    batch["attr_value"], _ = _padded(table, "attr_value", rows, 1, 0.0, np.float32)
    batch["rel_src"], batch["rel_mask"] = _padded(table, "rel_src", rows, 1, -1, np.int64)
    for name in ("rel_dst", "rel_kind"):
        batch[name], _ = _padded(table, name, rows, 1, -1 if name == "rel_dst" else 0, np.int64)
    batch["deck_card"], batch["deck_mask"] = _padded(table, "deck_card", rows, 1, 0, np.int64)
    for name in ("deck_count", "deck_group"):
        batch[name], _ = _padded(table, name, rows, 1, 0, np.int64)
    # encoder 12 item 3 (placement B): per deck token the hand prior's features, zero for the other groups
    d_width = len(feature_names(table, "deck"))
    batch["deck_feat"], _ = _padded(table, "deck_feat", rows, d_width, 0.0, np.float32)
    if batch["deck_feat"].shape[1] != batch["deck_card"].shape[1]:
        raise ValueError("deck_feat and deck_card differ in length")
    batch["cand_feat"], batch["cand_mask"] = _padded(table, "cand_feat", rows, c_width, 0.0, np.float32)
    for name in ("cand_kind", "cand_card", "cand_key", "cand_string"):
        batch[name], _ = _padded(table, name, rows, 1, 0, np.int64)
    for name in ("cand_ref0", "cand_ref1"):
        batch[name], _ = _padded(table, name, rows, 1, -1, np.int64)
    batch["visit_ratio"], batch["has_visits"] = _padded(table, "visit_ratio", rows, 1, 0.0, np.float32)
    batch["has_visits"] = batch["has_visits"].any(axis=1)
    for name in ("chosen", "decision_type", "seat", "decider", "prior"):
        batch[name] = table.column(name).to_numpy()[rows]
    batch["result"] = table.column("result").to_numpy()[rows]
    batch["is_draw"] = table.column("is_draw").to_numpy(zero_copy_only=False)[rows]
    for name in ("priv_opp_hand", "priv_my_library", "priv_opp_library"):
        batch[name], batch[name + "_mask"] = _padded(table, name, rows, 1, 0, np.int64)
    return batch


# ---------------------------------------------------------------------------------------------------------------------
# Training view of a batch: model inputs, labels and privileged (critic / belief) labels kept apart.
# ---------------------------------------------------------------------------------------------------------------------

# DecisionType values (proto common.proto) the play module's policy does not learn (design 학습·평가 "결정 모듈 구조",
# 관측·행동 "행동 스키마"): mulligan, bottom cards and play/draw are computed from the observation-only value net;
# sideboarding belongs to the separate match module.
DECISION_MULLIGAN = 9
DECISION_BOTTOM_CARDS = 10
DECISION_PLAY_OR_DRAW = 11
DECISION_SIDEBOARD = 12
NOT_PLAY_POLICY = (DECISION_MULLIGAN, DECISION_BOTTOM_CARDS, DECISION_PLAY_OR_DRAW, DECISION_SIDEBOARD)
# Rewarded by the match result, not the game result (design: 보상 분리), so not a play-module value sample.
NOT_PLAY_VALUE = (DECISION_SIDEBOARD,)

# Observation tensors the play module reads, in ONNX input order. Nothing privileged is here.
MODEL_INPUTS = ("global", "token_kind", "token_card", "token_key", "token_feat", "token_mask", "attr_token",
                "attr_string", "attr_value", "attr_mask", "rel_src", "rel_dst",
                "rel_kind", "rel_mask", "deck_card", "deck_count", "deck_group", "deck_mask", "deck_feat", "decision_type",
                "cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key", "cand_string", "cand_feat", "cand_mask")
# Training-only columns (privileged record, Q11): critic and belief labels only.
PRIVILEGED = ("priv_opp_hand", "priv_opp_hand_mask", "priv_my_library", "priv_my_library_mask", "priv_opp_library",
              "priv_opp_library_mask")


def read_shards(paths: Sequence[Path | str]) -> pa.Table:
    """Several games' shards (each version-checked) as one table."""
    tables = [read_shard(p) for p in paths]
    if not tables:
        raise ValueError("no shards")
    names = [feature_names(t, g) for t in tables for g in ("global", "token", "candidate")]
    first = names[:3]
    for i in range(0, len(names), 3):
        if names[i:i + 3] != first:
            raise VersionMismatch(f"{paths[i // 3]}: feature names differ from {paths[0]}")
    meta = tables[0].schema.metadata
    order = tables[0].column_names
    # an older shard's added columns come at the end: in the first shard's column order for the concat
    tables = [t if t.column_names == order or set(t.column_names) != set(order) else t.select(order) for t in tables]
    tables = [t.cast(tables[0].schema.remove_metadata()) if set(t.column_names) == set(order) else t for t in tables]
    return pa.concat_tables(tables).replace_schema_metadata(meta)


def policy_target_rows(table: pa.Table) -> np.ndarray:
    """Rows with an ExIt policy target: decided by the model, with search visit ratios, of a decision type the play
    module's policy learns. Delegated or fallback rows are never policy samples (design: 폴백 검증 "학습 데이터"), and
    neither are reduced-budget searches (budget randomization, 2026-11-30 directive "처리량" item 3: value only)."""
    decider = table.column("decider").to_numpy()
    has_visits = list_lengths(table, "visit_ratio") > 0
    dtype = table.column("decision_type").to_numpy()
    return ((decider == DECIDER_MODEL) & has_visits & ~np.isin(dtype, NOT_PLAY_POLICY)
            & ~reduced_budget_rows(table) & ~boundary_rows(table) & ~explored_rows(table))


DECIDER_UNINTENDED_FALLBACK = 3
DRAW_VALUE = 0.5


def fallback_games(table: pa.Table) -> np.ndarray:
    """Per row: True when the row's game (game_id) has any unintended-fallback decision. Such a game is not
    agent-core's play, so none of its rows is a value sample (coordinator 2026-11-28, item 3)."""
    decider = table.column("decider").to_numpy()
    game = np.asarray(table.column("game_id").to_numpy(zero_copy_only=False))
    bad = np.unique(game[decider == DECIDER_UNINTENDED_FALLBACK])
    return np.isin(game, bad) if len(bad) else np.zeros(table.num_rows, bool)


def value_target_rows(table: pa.Table) -> np.ndarray:
    """Rows with a play-module value target (the result of that game, not the match): rows of every decider
    (model, intended delegation; the design excludes delegated rows from the policy only), draws included (target
    0.5, `value_targets`), not sideboard rows (rewarded by the match), no row of a game with an unintended fallback.
    Turn-boundary header rows (shard schema 12) are left out here; the time-consistent value target reads them.
    An exploration mulligan's own row (shard schema 15, `explored_rows`) is left out too: its result follows a forced
    action, not the state's value under the seat's choice (2026-12-08); the rows after it are value rows as usual."""
    dtype = table.column("decision_type").to_numpy()
    return ~np.isin(dtype, NOT_PLAY_VALUE) & ~fallback_games(table) & ~boundary_rows(table) & ~explored_rows(table)


def explored_rows(table: pa.Table) -> np.ndarray:
    """Rows of a self-play exploration mulligan (shard schema 15 mull_explored; user decision 2026-12-08): the seat took
    the mulligan whatever the values. Never a value target; a MULLIGAN row is never a policy target either."""
    if "mull_explored" not in table.column_names:
        return np.zeros(table.num_rows, dtype=bool)
    return table.column("mull_explored").to_numpy() == 1


def value_targets(table: pa.Table) -> np.ndarray:
    """Value target per row: the deciding seat's game result, 1 win / 0 loss / 0.5 draw."""
    result = table.column("result").to_numpy().astype(np.float32)
    draw = table.column("is_draw").to_numpy(zero_copy_only=False)
    return np.where(draw, np.float32(DRAW_VALUE), result)


def training_batch(table: pa.Table, rows: Optional[Sequence[int]] = None) -> Dict[str, Dict[str, np.ndarray]]:
    """make_batch split into {'inputs', 'targets', 'privileged'}. Only 'inputs' may reach the policy/value nets;
    'privileged' feeds the training-only critic and belief labels (design: critic 격리 규칙)."""
    if rows is None:
        rows = range(table.num_rows)
    rows = list(rows)
    b = make_batch(table, rows)
    inputs = {k: b[k].astype(np.int64) if b[k].dtype.kind == "i" else b[k] for k in MODEL_INPUTS}
    targets = {
        "chosen": b["chosen"].astype(np.int64),
        "visit_ratio": b["visit_ratio"],
        "policy_mask": policy_target_rows(table)[rows],
        "result": value_targets(table)[rows],
        "value_mask": value_target_rows(table)[rows],
    }
    return {"inputs": inputs, "targets": targets, "privileged": {k: b[k] for k in PRIVILEGED}}


def vocab_sizes(path: Path | str) -> Dict[str, int]:
    """Embedding table sizes from agent-core's vocab.tsv (append-only; indices from 3 per kind, 0 padding, 1 hidden,
    2 not in the vocabulary). Checks the vocabulary version against versions.py. Only counts lines; no encoding."""
    counts = {"card": 0, "ability": 0, "keyword": 0, "string": 0}
    version = None
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith("#version"):
                version = int(line.split()[1])
            elif line and not line.startswith("#"):
                counts[line.split("\t", 1)[0].lower()] += 1
    if version != versions.VOCAB_VERSION:
        raise VersionMismatch(f"{path}: vocab_version {version}, expected {versions.VOCAB_VERSION}")
    return {k: 3 + v for k, v in counts.items()}
