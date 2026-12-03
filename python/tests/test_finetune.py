"""Generation-1 fine-tuning on search shards: split by match across seats, accepted protocols, targets, AUC."""

from pathlib import Path

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc
import pytest

from magicdosa import finetune, shards, versions

from conftest import SAMPLE


def write(table: pa.Table, path: Path, **meta) -> Path:
    m = dict(table.schema.metadata)
    m.update({k.encode(): v.encode() for k, v in meta.items()})
    path.parent.mkdir(parents=True, exist_ok=True)
    with pa.OSFile(str(path), "wb") as sink:
        with ipc.new_file(sink, table.schema.with_metadata(m)) as w:
            w.write_table(table)
    return path


@pytest.fixture()
def run(table, tmp_path):
    """A fake head-to-head run: 10 matches, 2 games each, both seats' shards; plus a repro copy."""
    d = tmp_path / "gate9"
    for m in range(10):
        for g in (1, 2):
            for seat in ("shards-x1", "shards-x4"):
                write(table, d / "n0" / seat / f"n0{m}-g{g}.arrow")
    write(table, d / "repro" / "shards" / "n00-g1.arrow")
    return d


def test_split_keeps_matches_and_seats_together(run):
    s = finetune.split_runs([run], val=0.3, test=0.3)
    seen = {}
    for part, paths in s.items():
        for p in paths:
            assert "repro" not in p.parts
            seen.setdefault(finetune.match_key(p, run), set()).add(part)
    assert all(len(parts) == 1 for parts in seen.values())
    assert sum(len(v) for v in s.values()) == 40
    assert s == finetune.split_runs([run], val=0.3, test=0.3)


def test_older_protocol_only_when_listed(table, tmp_path):
    older = min(versions.COMPATIBLE_PROTOCOLS + (versions.PROTOCOL_VERSION,)) - 1  # neither current nor compatible
    old = write(table, tmp_path / "old.arrow", protocol_version=str(older))
    with pytest.raises(shards.VersionMismatch):
        shards.read_shard(old)
    assert shards.read_shard(old, [older]).num_rows == table.num_rows
    other_encoder = write(table, tmp_path / "enc.arrow", protocol_version=str(older),
                          encoder_version=str(versions.ENCODER_VERSION - 1))
    with pytest.raises(shards.VersionMismatch):
        shards.read_shard(other_encoder, [older])


def test_compatible_protocols_read_without_asking(table, tmp_path):
    # protocol 15 shards (gen2-c self-play b0021-b0033) train together with protocol 16 ones
    assert 15 in versions.COMPATIBLE_PROTOCOLS
    assert {16, 17, 18, 19, 20, 21, 22, 23, 24} <= set(versions.COMPATIBLE_PROTOCOLS)  # protocol 26 reads 15-24
    p15 = write(table, tmp_path / "p15.arrow", protocol_version="15")
    assert shards.read_shard(p15).num_rows == table.num_rows
    assert shards.read_shards([p15]).num_rows == table.num_rows


def test_protocol16_shards_read_with_the_schema2_columns(table, tmp_path):
    # protocol 17 / shard schema 2 added search_status, search_root_value and the per-candidate N, Q and prior
    added = ["search_status", "search_root_value", "cand_visits", "cand_q", "cand_prior", "search_tree_reuse",
             "search_inherited_visits", "kill_check", "kill_check_approximate", "search_algorithm",
             "search_gumbel_noise"]
    old = table.drop_columns([c for c in added if c in table.column_names])
    p16 = write(old, tmp_path / "p16.arrow", protocol_version="16")
    t = shards.read_shard(p16)
    ran = old.column("search_ran").to_pylist()
    assert t.column("search_status").to_pylist() == [
        shards.STATUS_COMPLETED if r else shards.search_status(old)[i] for i, r in enumerate(ran)]
    assert all(np.isnan(v) for v in t.column("search_root_value").to_pylist())
    assert t.column("cand_visits").to_pylist() == [[]] * table.num_rows
    assert t.column("search_inherited_visits").to_pylist() == [0] * table.num_rows
    assert t.column("kill_check").to_pylist() == [shards.KILL_CHECK_NOT_CHECKED] * table.num_rows
    assert t.column("search_algorithm").to_pylist() == [
        shards.SEARCH_UCB1 if s == shards.STATUS_COMPLETED else 0 for s in t.column("search_status").to_pylist()]
    # mixed with a schema-2 shard whose columns sit where agent-core puts them
    new = write(t.select(list(reversed(t.column_names))), tmp_path / "p17.arrow", protocol_version="17",
                shard_schema_version="2")
    assert shards.read_shards([p16, new]).num_rows == 2 * table.num_rows


def test_older_shards_read_with_the_schema5_columns(table, tmp_path):
    # protocol 27 / shard schema 5 (pre-gen0 audit S3): the search settings that change the targets; older shards read
    # them as not recorded
    added = list(shards.SCHEMA5_INT) + ["search_c_visit", "search_c_scale", "search_leaf_model",
                                        "search_leaf_model_sha256"]
    old = table.drop_columns([c for c in added if c in table.column_names])
    p26 = write(old, tmp_path / "p26.arrow", protocol_version="26", shard_schema_version="4")
    t = shards.read_shard(p26)
    for c in shards.SCHEMA5_INT:
        assert t.column(c).to_pylist() == [0] * table.num_rows
    assert all(np.isnan(v) for v in t.column("search_c_visit").to_pylist())
    assert t.column("search_leaf_model").to_pylist() == [""] * table.num_rows
    new = write(t.select(list(reversed(t.column_names))), tmp_path / "p27.arrow", protocol_version="27",
                shard_schema_version="5")
    assert shards.read_shards([p26, new]).num_rows == 2 * table.num_rows


def test_a_newer_shard_schema_is_refused(table, tmp_path):
    newer = write(table, tmp_path / "s9.arrow", shard_schema_version=str(versions.SHARD_SCHEMA_VERSION + 1))
    with pytest.raises(shards.VersionMismatch):
        shards.read_shard(newer)


def test_load_drops_columns_only_some_shards_carry(table, tmp_path):
    a = write(table, tmp_path / "a.arrow")
    b = write(table.drop_columns(["search_rollout"]), tmp_path / "b.arrow")
    t = finetune.load([a, b], [])
    assert t.num_rows == 2 * table.num_rows and "search_rollout" not in t.column_names


def test_data_mix_counts_protocol_and_leaf(table):
    plain = table.drop_columns([c for c in ("search_leaf_evaluation",) if c in table.column_names])
    leaf = pa.array(np.where(np.arange(table.num_rows) % 2, 2, 0).astype(np.int32))
    with_leaf = plain.append_column("search_leaf_evaluation", leaf)
    mix = finetune.data_mix([plain, with_leaf, with_leaf])
    p = shards.metadata(table)["protocol_version"]
    assert mix == {f"protocol {p} / leaf -": 1, f"protocol {p} / leaf 2": 2}


def test_batch_targets(table):
    rows = np.arange(table.num_rows)
    b = finetune.batch(table, rows)
    y = b["targets"]
    assert y["visit_ratio"].shape == b["inputs"]["cand_mask"].shape
    assert (y["policy_mask"] == shards.policy_target_rows(table)).all()
    assert not finetune.batch(table, rows, value_only=True)["targets"]["policy_mask"].any()
    g = table.column("global").combine_chunks().values.to_numpy().reshape(table.num_rows, -1)
    assert (y["turn"] == np.rint(g[:, 0] * 40)).all()           # Encoder: min(40, turn) / 40
    assert (y["turn"] >= 0).all() and (y["turn"] <= table.column("turns").to_numpy()).all()


def test_auc():
    assert finetune.auc(np.array([0.1, 0.4, 0.35, 0.8]), np.array([0, 0, 1, 1])) == 0.75
    assert finetune.auc(np.array([0.5, 0.5]), np.array([0, 1])) == 0.5
    assert np.isnan(finetune.auc(np.array([0.5]), np.array([1])))


def _searched(table, status):
    """The sample with every row a searched model decision: visit ratios, N, Q, prior logits per candidate, a root
    value and the given search_status per row."""
    from magicdosa import targets
    n_cand = shards.list_lengths(table, "cand_kind")
    rng = np.random.default_rng(0)
    visits = [list(rng.integers(0, 6, k)) for k in n_cand]
    q = [[float(rng.uniform()) if v else float("nan") for v in vs] for vs in visits]
    prior = [[float("nan")] * k for k in n_cand]
    ratio = [[v / max(sum(vs), 1) for v in vs] for vs in visits]
    cols = {"decider": pa.array(np.ones(table.num_rows, np.int32)),
            "visit_ratio": pa.array(ratio, type=pa.list_(pa.float32())),
            "cand_visits": pa.array(visits, type=pa.list_(pa.int32())),
            "cand_q": pa.array(q, type=pa.list_(pa.float32())),
            "cand_prior": pa.array(prior, type=pa.list_(pa.float32())),
            "search_root_value": pa.array(np.full(table.num_rows, 0.5, np.float32)),
            "search_status": pa.array(np.asarray(status, np.int32))}
    for name, values in cols.items():
        i = table.column_names.index(name)
        table = table.set_column(i, pa.field(name, values.type, nullable=table.schema.field(name).nullable), values)
    return table, visits, q


def test_completed_q_targets_only_on_completed_searches(table):
    from magicdosa import targets
    status = np.where(np.arange(table.num_rows) % 3 == 0, shards.STATUS_SKIPPED, shards.STATUS_COMPLETED)
    t, visits, q = _searched(table, status)
    rows = np.arange(t.num_rows)
    tgt = finetune.completed_q_target()
    b = finetune.batch(t, rows, target=tgt)
    y = b["targets"]
    play = ~np.isin(t.column("decision_type").to_numpy(), shards.NOT_PLAY_POLICY)
    assert (y["policy_mask"] == (play & (status == shards.STATUS_COMPLETED))).all()
    assert (y["value_mask"] == shards.value_target_rows(t)).all()          # skipped rows stay value samples
    mask = b["inputs"]["cand_mask"]
    for i in np.where(y["policy_mask"])[0]:
        k = len(visits[i])
        want = targets.completed_q([visits[i]], [q[i]], [0.5], [[True] * k])[0]
        assert np.allclose(y["policy_target"][i, :k], want, atol=1e-6) and not y["policy_target"][i, k:].any()
        assert np.isclose(y["policy_target"][i][mask[i]].sum(), 1)
    visits_mode = finetune.batch(t, rows)["targets"]                       # visit ratios ignore search_status
    assert (visits_mode["policy_mask"] == play).all()


def test_completed_q_leaves_shards_without_stats_value_only(table):
    t, _, _ = _searched(table, np.full(table.num_rows, shards.STATUS_COMPLETED))
    empty = pa.array([[] for _ in range(t.num_rows)], type=pa.list_(pa.int32()))
    t = t.set_column(t.column_names.index("cand_visits"), "cand_visits", empty)       # a protocol-16 shard
    y = finetune.batch(t, np.arange(t.num_rows), target=finetune.completed_q_target())["targets"]
    assert not y["policy_mask"].any() and y["value_mask"].any()


def test_split_leaves_out_excluded_shards(run):
    s = finetune.split_runs([run], val=0.3, test=0.3)
    gone = s["test"][:3]
    t = finetune.split_runs([run], val=0.3, test=0.3, exclude=[str(p) for p in gone])
    assert sum(len(v) for v in t.values()) == 37 and not set(gone) & set(t["test"])


def test_balanced_rows_equalize_matchups():
    labels = np.array(["a"] * 90 + ["b"] * 10)
    rows = np.arange(100)
    out = finetune.balanced_rows(rows, labels, np.random.default_rng(0))
    assert len(out) == 100 and (labels[out] == "a").sum() == 50 and (labels[out] == "b").sum() == 50
    assert len(np.unique(out[labels[out] == "a"])) == 50  # enough rows: no repeats
    assert (finetune.balanced_rows(rows[:90], labels, np.random.default_rng(0)) == rows[:90]).all()  # one matchup


def test_league_defaults_from_generation_entry(tmp_path):
    import json
    from magicdosa import league
    f = tmp_path / "league.json"
    f.write_text(json.dumps(league.DEFAULT_CONFIG, ensure_ascii=False), encoding="utf-8")
    d = finetune.league_defaults(f)
    assert d == {"lr": 1e-3, "weight_decay": 1e-4, "value_weight": 1.0, "policy_weight": 1.0,
                 "balance_matchups": True, "value_positions_per_game": 32,
                 "epochs": 0.5}  # 2 passes per sample over a 4-generation buffer
    f.write_text(json.dumps({"generation": {"optimizer": "sgd"}}))
    with pytest.raises(ValueError):
        finetune.league_defaults(f)


def test_epochs_while_the_buffer_fills(tmp_path):
    """User decision 12-03 item 1: until the buffer is full, epochs = passes_per_sample / batches in the buffer."""
    import json
    from magicdosa import league
    f = tmp_path / "league.json"
    f.write_text(json.dumps(league.DEFAULT_CONFIG, ensure_ascii=False), encoding="utf-8")
    assert [finetune.league_defaults(f, n)["epochs"] for n in (1, 2, 3, 4, 7)] == [2.0, 1.0, 2 / 3, 0.5, 0.5]
    assert finetune.league_defaults(f, 0)["epochs"] == 2.0 and finetune.league_defaults(f)["epochs"] == 0.5


def test_main_with_league_config(table, config, tmp_path):
    torch = pytest.importorskip("torch")
    import json
    from dataclasses import asdict
    from magicdosa import league
    from magicdosa.model import PlayNet
    d = tmp_path / "sp"
    for m in range(12):
        deck = "Izzet Prowess" if m % 2 else "Esper Blink"
        write(table, d / "w0" / "shards-x1" / f"s{m}-g1.arrow", our_deck=deck)
    init = tmp_path / "init.pt"
    torch.save({"config": asdict(config), "state": PlayNet(config).state_dict(),
                "encoder_version": versions.ENCODER_VERSION,
                "model_version": versions.MODEL_VERSION}, init)
    cfg = tmp_path / "league.json"
    cfg.write_text(json.dumps(league.DEFAULT_CONFIG, ensure_ascii=False), encoding="utf-8")
    ex = tmp_path / "holdout.txt"
    ex.write_text(str(d / "w0" / "shards-x1" / "s0-g1.arrow") + "\n")
    out = tmp_path / "out"
    finetune.main(["--league-config", str(cfg), "--exclude", str(ex), "--runs", str(d), "--init", str(init),
                   "--out", str(out), "--val", "0.3", "--test", "0.3", "--batch", "16", "--threads", "1"])
    start = json.loads((out / "log.jsonl").read_text().splitlines()[0])
    assert start["args"]["epochs"] == 0.5 and start["args"]["lr"] == 1e-3 and start["args"]["balance_matchups"]
    assert start["args"]["weight_decay"] == 1e-4 and start["excluded_holdout_shards"] == 1
    assert sum(start["games"].values()) == 11 and len(start["train_rows_by_matchup"]) == 2
    assert (out / "best.pt").exists()
    # half an epoch, still evaluated at several points; learning curves next to the checkpoint
    curves = json.loads((out / "curves.json").read_text())
    assert len(curves) >= 2 and curves[-1]["epoch"] < 1   # half an epoch, rounded up to whole steps
    assert (out / "curves.csv").read_text().splitlines()[0].startswith("step,epoch,")
    metrics = json.loads((out / "metrics.json").read_text())
    assert metrics["best_by"] == "lowest val policy_excess within 0.005 of the lowest val value BCE"  # C4 and "signal" in metrics["capacity_check"]
    assert metrics["best_step"] in [c["step"] for c in curves]
    assert metrics["best_step"] == curves[finetune.select_best(curves)]["step"]


def test_select_best_lowest_policy_excess_within_the_value_band():
    """User decision 12-03 item 2: among points with val value loss <= min + 0.005, the lowest policy excess."""
    c = [{"step": 1, "val_value_bce": 0.500, "val_policy_excess": 0.90},
         {"step": 2, "val_value_bce": 0.452, "val_policy_excess": 0.60},
         {"step": 3, "val_value_bce": 0.450, "val_policy_excess": 0.55},   # lowest value loss
         {"step": 4, "val_value_bce": 0.454, "val_policy_excess": 0.40},   # within 0.005: lower policy excess
         {"step": 5, "val_value_bce": 0.456, "val_policy_excess": 0.30}]   # 0.006 above: outside the band
    assert finetune.select_best(c) == 3
    assert finetune.select_best(c, value_tol=0.0) == 2          # the old rule: lowest value loss
    assert finetune.select_best(c, value_tol=0.01) == 4
    no_policy = [dict(x, val_policy_excess=None) for x in c]
    assert finetune.select_best(no_policy) == 2                 # no policy rows: lowest value loss
    assert finetune.select_best([dict(c[0]), dict(c[0], step=9)]) == 0  # ties: the earlier point
    with pytest.raises(ValueError):
        finetune.select_best([])


def test_value_subsample_caps_rows_per_game():
    games = np.repeat([0, 1, 2], [50, 10, 40])
    rows = np.arange(100)[np.arange(100) != 5]               # one row of game 0 not in the training rows
    keep = finetune.value_subsample(rows, games, 32, np.random.default_rng(0))
    assert [int(keep[games == g].sum()) for g in range(3)] == [32, 10, 32]
    assert not keep[5]
    again = finetune.value_subsample(rows, games, 32, np.random.default_rng(1))
    assert not np.array_equal(keep, again)                   # drawn anew
    assert finetune.value_subsample(rows, games, 0, np.random.default_rng(0)).sum() == len(rows)


def test_capacity_check():
    flat = [{"train_policy_ce": 1.000 - 0.001 * i, "val_policy_ce": 1.010 - 0.001 * i, "val_policy_excess": 0.2}
            for i in range(8)]
    assert finetune.capacity_check(flat)["signal"] is True
    floor = [dict(c, val_policy_excess=0.02) for c in flat]     # flat at the target's entropy: nothing left to learn
    assert finetune.capacity_check(floor)["signal"] is False and finetune.capacity_check(floor)["at_target_floor"]
    learning = [{"train_policy_ce": 1.2 - 0.05 * i, "val_policy_ce": 1.25 - 0.04 * i} for i in range(8)]
    assert finetune.capacity_check(learning)["signal"] is False
    overfit = [{"train_policy_ce": 0.6, "val_policy_ce": 1.1} for _ in range(8)]
    assert finetune.capacity_check(overfit)["signal"] is False     # flat but far apart: overfitting, not capacity
    assert finetune.capacity_check([])["signal"] is None


def test_league_defaults_fill_keys_missing_from_league_json(tmp_path):
    import json
    from magicdosa import finetune
    f = tmp_path / "league.json"
    f.write_text(json.dumps({"generation": {"lr": 5e-4}}))
    d = finetune.league_defaults(f)
    assert d["lr"] == 5e-4 and d["weight_decay"] == 1e-4 and d["epochs"] == 0.5
    assert d["balance_matchups"] is True and d["value_positions_per_game"] == 32
    f.write_text("{}")
    assert finetune.league_defaults(f)["epochs"] == 0.5


def test_checkpoint_of_other_encoder_or_features_is_refused():
    from magicdosa import finetune, versions
    ck = {"model_version": versions.MODEL_VERSION, "encoder_version": versions.ENCODER_VERSION,
          "vocab_version": versions.VOCAB_VERSION, "config": {"global_width": 2, "token_width": 1, "candidate_width": 1},
          "features": {"global": ["turn", "life"], "token": ["t"], "candidate": ["c"]}}
    names = {"global": ["turn", "life"], "token": ["t"], "candidate": ["c"]}
    finetune.check_checkpoint(ck, "x.pt", names)
    with pytest.raises(ValueError, match="feature names differ"):
        finetune.check_checkpoint(ck, "x.pt", {**names, "global": ["life", "turn"]})  # same width, other meaning
    with pytest.raises(ValueError, match="encoder_version"):
        finetune.check_checkpoint({**ck, "encoder_version": versions.ENCODER_VERSION - 1}, "x.pt")
    old = {k: v for k, v in ck.items() if k != "features"}
    finetune.check_checkpoint(old, "x.pt", names)  # no names saved: widths are checked
    with pytest.raises(ValueError, match="width"):
        finetune.check_checkpoint(old, "x.pt", {**names, "global": ["turn", "life", "x"]})


def test_older_shards_read_with_the_schema6_columns(table, tmp_path):
    # protocol 29 / shard schema 6 (budget randomization): older shards' searches all got their full budget
    old = table.drop_columns([c for c in ("search_full_budget",) if c in table.column_names])
    p28 = write(old, tmp_path / "p28.arrow", protocol_version="28", shard_schema_version="5")
    t = shards.read_shard(p28)                                  # protocol 28 is read without being asked
    assert t.column("search_full_budget").to_pylist() == old.column("search_budget").to_pylist()
    assert not shards.reduced_budget_rows(t).any()
    new = write(t.select(list(reversed(t.column_names))), tmp_path / "p29.arrow", protocol_version="29",
                shard_schema_version="6")
    assert shards.read_shards([p28, new]).num_rows == 2 * table.num_rows


def test_reduced_budget_rows_train_the_value_only(table):
    # 2026-11-30 directive "처리량" item 3: a reduced-budget search (search_status 4) is no policy target, in either
    # target mode, and stays a value sample
    status = np.where(np.arange(table.num_rows) % 2 == 0, shards.STATUS_REDUCED_BUDGET, shards.STATUS_COMPLETED)
    t, _, _ = _searched(table, status)
    rows = np.arange(t.num_rows)
    play = ~np.isin(t.column("decision_type").to_numpy(), shards.NOT_PLAY_POLICY)
    reduced = status == shards.STATUS_REDUCED_BUDGET
    assert (shards.reduced_budget_rows(t) == reduced).all()
    assert (shards.policy_target_rows(t) == (play & ~reduced)).all()
    assert not (shards.policy_rows(t) & reduced).any()
    for tgt in (None, finetune.completed_q_target()):
        y = finetune.batch(t, rows, target=tgt)["targets"]
        assert (y["policy_mask"] == (play & ~reduced)).all()
        assert (y["value_mask"] == shards.value_target_rows(t)).all()
        assert y["value_mask"][reduced].any()                 # reduced rows are value samples
    # the same rows all at full budget: every play row is a policy target
    full, _, _ = _searched(table, np.full(table.num_rows, shards.STATUS_COMPLETED))
    assert (finetune.batch(full, rows)["targets"]["policy_mask"] == play).all()


def test_reduced_budget_rows_add_nothing_to_the_policy_loss(table, config):
    torch = pytest.importorskip("torch")
    from magicdosa.model import PlayNet
    net = PlayNet(config).eval()
    rows = np.arange(table.num_rows)
    reduced = np.where(rows % 2 == 0, shards.STATUS_REDUCED_BUDGET, shards.STATUS_COMPLETED)
    t_mixed, _, _ = _searched(table, reduced)
    t_full, _, _ = _searched(table, np.full(table.num_rows, shards.STATUS_COMPLETED))
    keep = rows[reduced == shards.STATUS_COMPLETED]
    with torch.no_grad():
        mixed = finetune.losses(net, finetune.batch(t_mixed, rows))
        only_full = finetune.losses(net, finetune.batch(t_full, keep))
        everything = finetune.losses(net, finetune.batch(t_full, rows))
    # the policy loss over the mixed rows is the policy loss over their full-budget rows alone
    assert mixed["n_policy"] == only_full["n_policy"] < everything["n_policy"]
    assert torch.isclose(mixed["policy"], only_full["policy"], atol=1e-5)
    # the value loss keeps every row
    assert mixed["n_value"] == everything["n_value"]
    assert torch.isclose(mixed["value"], everything["value"], atol=1e-5)
