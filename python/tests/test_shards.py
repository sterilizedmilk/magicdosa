"""Reading agent-core's shards: versions, batch shapes, padding and the policy-row filter.

tests/data/sample-shard.arrow is the first rows of a real shard (IzzetProwess random policy vs EsperBlink Forge AI);
rebuild it from a new run when the protocol, encoder or vocabulary version changes.
"""

from pathlib import Path

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc
import pytest

from magicdosa import shards, versions

SAMPLE = Path(__file__).parent / "data" / "sample-shard.arrow"


def test_reads_and_checks_versions():
    table = shards.read_shard(SAMPLE)
    meta = shards.metadata(table)
    assert meta["encoder_version"] == str(versions.ENCODER_VERSION)
    assert table.num_rows > 0
    assert int(meta["oov"]) == 0


def test_refuses_other_versions(tmp_path):
    table = shards.read_shard(SAMPLE)
    meta = dict(table.schema.metadata)
    meta[b"encoder_version"] = b"999"
    other = tmp_path / "other.arrow"
    with pa.OSFile(str(other), "wb") as sink:
        with ipc.new_file(sink, table.schema.with_metadata(meta)) as writer:
            writer.write_table(table)
    with pytest.raises(shards.VersionMismatch):
        shards.read_shard(other)


def test_reads_compatible_encoder_shards(tmp_path):
    """Encoder 14 reads no older shard (encoder 12 and 13 shards lack the pass detail columns); the list's mechanism
    still admits a listed encoder (12 read under 13, user 12-14)."""
    assert versions.COMPATIBLE_ENCODERS == ()
    table = shards.read_shard(SAMPLE)
    for encoder, ok in (("13", False), ("12", False)):
        meta = dict(table.schema.metadata)
        meta[b"encoder_version"] = encoder.encode()
        path = tmp_path / f"e{encoder}.arrow"
        with pa.OSFile(str(path), "wb") as sink:
            with ipc.new_file(sink, table.schema.with_metadata(meta)) as writer:
                writer.write_table(table)
        if ok:
            old = shards.read_shard(path)
            assert shards.metadata(old)["encoder_version"] == "12"
            assert old.num_rows == table.num_rows
        else:
            with pytest.raises(shards.VersionMismatch):
                shards.read_shard(path)


def test_batch_shapes_and_masks():
    table = shards.read_shard(SAMPLE)
    batch = shards.make_batch(table)
    b = table.num_rows
    t_width = len(shards.feature_names(table, "token"))
    c_width = len(shards.feature_names(table, "candidate"))
    assert batch["global"].shape == (b, len(shards.feature_names(table, "global")))
    assert batch["token_feat"].shape[0] == b and batch["token_feat"].shape[2] == t_width
    assert batch["cand_feat"].shape[2] == c_width
    # every row has tokens (the two players at least) and candidates; the chosen one is a real candidate
    assert batch["token_mask"].sum(axis=1).min() >= 2
    counts = batch["cand_mask"].sum(axis=1)
    assert (counts >= 1).all()
    assert (batch["chosen"] < counts).all()
    # padding: references -1, vocabulary indices 0
    assert (batch["cand_ref0"][~batch["cand_mask"]] == -1).all()
    assert (batch["token_card"][~batch["token_mask"]] == 0).all()
    # references point inside the row's tokens
    refs = batch["cand_ref0"][batch["cand_mask"]]
    assert refs.max() < batch["token_feat"].shape[1]


def test_random_rows_are_not_policy_labels():
    table = shards.read_shard(SAMPLE)
    # phase 1: the random policy has a uniform prior and no search
    assert not shards.policy_rows(table).any()
    assert (table.column("prior").to_numpy() == shards.PRIOR_UNIFORM).all()


def test_privileged_labels_present():
    table = shards.read_shard(SAMPLE)
    batch = shards.make_batch(table)
    # training mode: the library order of both seats is recorded at every decision
    assert batch["priv_my_library_mask"].any()
    assert np.isin(batch["result"], [0.0, 1.0]).all()


def _with(table, **columns):
    for name, values in columns.items():
        i = table.column_names.index(name)
        table = table.set_column(i, name, pa.array(values, type=table.schema.field(name).type))
    return table


def test_value_targets_draws_half_and_fallback_games_dropped():
    table = shards.read_shard(SAMPLE)
    n = table.num_rows
    draw = np.zeros(n, bool)
    draw[:2] = True
    game = np.array(["g1"] * (n // 2) + ["g2"] * (n - n // 2))
    decider = table.column("decider").to_numpy().copy()
    decider[-1] = shards.DECIDER_UNINTENDED_FALLBACK
    t = _with(table, is_draw=draw, game_id=game, decider=decider)
    y = shards.value_targets(t)
    assert (y[:2] == 0.5).all() and np.isin(y[2:], [0.0, 1.0]).all()
    rows = shards.value_target_rows(t)
    assert not rows[game == "g2"].any()                     # the whole fallback game, not only its row
    dtype = t.column("decision_type").to_numpy()
    assert (rows[game == "g1"] == ~np.isin(dtype[game == "g1"], shards.NOT_PLAY_VALUE)).all()
    assert rows[:2].any() or np.isin(dtype[:2], shards.NOT_PLAY_VALUE).all()   # draws are value rows


def test_older_shards_read_no_normalizer_floor():
    """Shard schema 8 (protocol 33): search_q_floor and search_q_floor_tree; an older shard reads 0 where a search ran
    (no floor existed) and NaN where none did, like search_c_scale."""
    table = shards.read_shard(SAMPLE)
    c_scale = table.column("search_c_scale").to_numpy(zero_copy_only=False)
    for name in ("search_q_floor", "search_q_floor_tree", "search_prior_mix"):   # schema 11 reads the same way
        floor = table.column(name).to_numpy(zero_copy_only=False)
        assert np.array_equal(np.isnan(floor), np.isnan(c_scale))
        assert (floor[~np.isnan(floor)] == 0).all()


def test_filled_list_columns_have_the_writers_types():
    """A column filled for an older shard must concatenate with the same column of a newer shard: not null."""
    table = shards.read_shard(SAMPLE)
    for name in ("cand_deals_n", "cand_deals_mean", "cand_deals_var"):
        field = table.schema.field(name)
        assert not field.nullable and not field.type.value_field.nullable


def test_older_shards_read_unknown_opponent_labels():
    """Filled, not absent: finetune keeps only the columns all shards of a buffer share (schema 19 labels)."""
    table = shards.read_shard(SAMPLE)
    for name in ("lbl_opp_next_kind", "lbl_opp_next_card", "lbl_opp_next_key", "lbl_opp_hand_valid"):
        assert (table.column(name).to_numpy() == 0).all()
        assert not table.schema.field(name).nullable
    hidden = table.schema.field("lbl_opp_hand_hidden")
    assert not hidden.nullable and not hidden.type.value_field.nullable


def test_older_shards_read_an_unrecorded_playout_cap():
    """Shard schema 20 (protocol 52): an older shard never recorded the turn playout's cap: -1, not a guess; not quiet."""
    table = shards.read_shard(SAMPLE)
    assert (table.column("search_playout_max_requests").to_numpy() == -1).all()
    assert (table.column("search_playout_cut_quiet").to_numpy() == 0).all()


def test_older_shards_read_no_node_key():
    """Shard schema 9 (protocol 35): search_node_key; an older shard did not record it and reads 0 everywhere."""
    table = shards.read_shard(SAMPLE)
    assert (table.column("search_node_key").to_numpy() == 0).all()
    assert (table.column("search_common_deals").to_numpy() == 0).all()   # schema 16: independent deals before
    assert (table.column("search_depth_max").to_numpy() == 0).all()
    assert np.isnan(table.column("search_depth_mean").to_numpy(zero_copy_only=False)).all()


def test_search_health_over_new_and_old_columns():
    """search_health (decision B): an older shard has no depth or simulation counts (NaN); new columns give the shares."""
    table = shards.read_shard(SAMPLE)
    n = table.num_rows
    status = np.where(np.arange(n) < n // 2, shards.STATUS_COMPLETED, shards.STATUS_NONE).astype(np.int32)
    table = table.set_column(table.column_names.index("search_status"), "search_status", pa.array(status))
    old = shards.search_health(table)
    assert old["searches"] == n // 2 > 0
    assert np.isnan(old["depth1_share"]) and np.isnan(old["node_per_sim_share"]) and np.isnan(old["failed_sim_rate"])
    ran = status == shards.STATUS_COMPLETED
    k = int(ran.sum())
    depth_max = np.where(ran, np.arange(n) % 2 + 1, 0).astype(np.int32)          # alternately 1 and 2
    depth_mean = np.where(ran, depth_max.astype(np.float32), np.nan).astype(np.float32)
    sims = np.where(ran, 10, 0).astype(np.int64)
    failed = np.where(ran, 1, 0).astype(np.int64)
    for name, col in (("search_depth_max", pa.array(depth_max)), ("search_depth_mean", pa.array(depth_mean)),
                      ("search_simulations", pa.array(sims)), ("search_failed_sims", pa.array(failed))):
        table = table.set_column(table.column_names.index(name), name, col)
    new = shards.search_health(table)
    assert new["searches"] == k
    assert abs(new["failed_sim_rate"] - 0.1) < 1e-9
    assert abs(new["depth1_share"] - float((depth_max[ran] <= 1).mean())) < 1e-9
    assert 1.0 <= new["depth_mean"] <= 2.0


def test_an_exploration_mulligans_row_is_not_a_value_target():
    """Shard schema 15 (protocol 44, user decision 2026-12-08): an older shard reads mull_explored 0; a row marked
    explored (the self-play exploration mulligan itself) is neither a value nor a policy target, the others unchanged."""
    table = shards.read_shard(SAMPLE)
    n = table.num_rows
    assert "mull_explored" in table.column_names and not shards.explored_rows(table).any()
    before = shards.value_target_rows(table)
    i = int(np.where(before)[0][0])
    explored = np.zeros(n, np.int32)
    explored[i] = 1
    t = _with(table, mull_explored=explored)
    rows = shards.value_target_rows(t)
    assert not rows[i] and not shards.policy_target_rows(t)[i]
    others = np.arange(n) != i
    assert (rows[others] == before[others]).all()


def test_handicap_mulligan_shards_are_never_read_as_training_data(tmp_path):
    """Shards of a handicap mulligan measurement (meta forced_mulligans, 2026-12-17) are refused by every reader that does not
    ask for them; an empty or all-zero handicap is no handicap."""
    table = shards.read_shard(SAMPLE)
    for value, refused in (("", False), ("0,0", False), ("0,3", True), ("2,0", True)):
        meta = dict(table.schema.metadata)
        meta[b"forced_mulligans"] = value.encode()
        path = tmp_path / f"h{value or 'none'}.arrow".replace(",", "_")
        with pa.OSFile(str(path), "wb") as sink:
            with ipc.new_file(sink, table.schema.with_metadata(meta)) as writer:
                writer.write_table(table)
        if refused:
            with pytest.raises(shards.HandicapShard):
                shards.read_shard(path)
            assert shards.read_shard(path, handicap_ok=True).num_rows == table.num_rows
        else:
            assert shards.read_shard(path).num_rows == table.num_rows


def test_splits_never_contain_handicap_shards(tmp_path):
    """2026-12-17: a handicap mulligan game never lands in train, val, test or an imitation split, whatever its match hash."""
    from magicdosa import finetune, imitation
    table = shards.read_shard(SAMPLE)
    run = tmp_path / "run"
    run.mkdir()
    for i in range(60):
        meta = dict(table.schema.metadata)
        meta[b"forced_mulligans"] = (b"0,4" if i % 3 == 0 else b"")
        with pa.OSFile(str(run / f"m{i}-g1.arrow"), "wb") as sink:
            with ipc.new_file(sink, table.schema.with_metadata(meta)) as writer:
                writer.write_table(table)
    sp = finetune.split_runs([run], 0.2, 0.2)
    got = {p.name for part in sp.values() for p in part}
    assert got == {f"m{i}-g1.arrow" for i in range(60) if i % 3}
    assert all(shards.is_handicap_shard(run / f"m{i}-g1.arrow") == (i % 3 == 0) for i in range(60))
    sg = imitation.split_games([run], fraction=0.2, val=0.2)
    assert {p.name for part in (sg.train, sg.held_out, sg.val) for p in part} == got


def test_handicap_train_puts_handicap_games_in_the_train_split_only(tmp_path):
    """2026-12-17 (특훈): with the switch every handicap game is in train and none in val or test; without it, in none."""
    from magicdosa import finetune
    table = shards.read_shard(SAMPLE)
    run = tmp_path / "run"
    run.mkdir()
    for i in range(80):
        meta = dict(table.schema.metadata)
        meta[b"forced_mulligans"] = b"0,4" if i % 2 == 0 else b""
        with pa.OSFile(str(run / f"m{i}-g1.arrow"), "wb") as sink:
            with ipc.new_file(sink, table.schema.with_metadata(meta)) as writer:
                writer.write_table(table)
    hand = {f"m{i}-g1.arrow" for i in range(80) if i % 2 == 0}
    off = finetune.split_runs([run], 0.2, 0.2)
    assert not hand & {p.name for part in off.values() for p in part}
    on = finetune.split_runs([run], 0.2, 0.2, handicap_train=True)
    assert hand <= {p.name for p in on["train"]}
    assert not hand & {p.name for p in on["val"] + on["test"]}
    assert {p.name for p in on["val"] + on["test"]} == {p.name for p in off["val"] + off["test"]}   # others split as before
    assert len(finetune.load(on["train"][:3], [], handicap_ok=True).column(0)) > 0
    with pytest.raises(shards.HandicapShard):
        finetune.load([run / "m0-g1.arrow"], [])
