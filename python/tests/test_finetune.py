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
                          encoder_version=str(min(versions.COMPATIBLE_ENCODERS + (versions.ENCODER_VERSION,)) - 1))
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


def test_load_mixes_schema_19_and_20_shards(table, tmp_path):
    # protocol 52 / shard schema 20: the playout cut's columns; gen1 trains on round 1 (schema 19) with newer shards
    cols = ["search_playout_max_requests", "search_playout_cut_quiet"]
    n = table.num_rows
    base = table.drop_columns([c for c in cols if c in table.column_names])
    old = write(base, tmp_path / "s19.arrow", protocol_version="51", shard_schema_version="19")
    for c in cols:
        base = base.append_column(pa.field(c, pa.int32(), nullable=False), pa.array(np.ones(n, dtype=np.int32)))
    new = write(base, tmp_path / "s20.arrow", protocol_version="52", shard_schema_version="20")
    t = finetune.load([old, new], [])
    assert t.column(cols[0]).to_pylist() == [-1] * n + [1] * n
    assert t.column(cols[1]).to_pylist() == [0] * n + [1] * n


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


def test_unmix_prior_option_changes_only_the_prior_the_target_reads(table):
    t, visits, q = _searched(table, np.full(table.num_rows, shards.STATUS_COMPLETED))
    rng = np.random.default_rng(1)
    n_cand = shards.list_lengths(t, "cand_kind")
    prior = pa.array([list(rng.normal(size=k).astype(np.float32)) for k in n_cand], type=pa.list_(pa.float32()))
    t = t.set_column(t.column_names.index("cand_prior"), "cand_prior", prior)
    rows = np.arange(t.num_rows)
    keep = finetune.completed_q_target(unmix_prior=False)                       # the target before 12-17 (--keep-prior-mix)
    base = finetune.batch(t, rows, target=keep)["targets"]["policy_target"]
    on = finetune.completed_q_target()
    assert on["unmix_prior"] is True and keep["unmix_prior"] is False          # unmixed is the default since 12-17
    for mix in (0.0, float("nan")):                                             # no mix recorded: the same target
        tm = t.set_column(t.column_names.index("search_prior_mix"), "search_prior_mix",
                          pa.array(np.full(t.num_rows, mix, np.float32)))
        assert np.array_equal(finetune.batch(tm, rows, target=on)["targets"]["policy_target"],
                              finetune.batch(tm, rows, target=keep)["targets"]["policy_target"])
    t2 = t.set_column(t.column_names.index("search_prior_mix"), "search_prior_mix", pa.array(np.full(t.num_rows, 0.2, np.float32)))
    off = finetune.batch(t2, rows, target=keep)["targets"]["policy_target"]
    assert not np.allclose(finetune.batch(t2, rows, target=on)["targets"]["policy_target"], off)
    both = finetune.batch(t2, rows, target=on, both_priors=True)["targets"]      # the log's two variants, whichever trains
    assert np.array_equal(both["policy_target_unmixed"], both["policy_target"])
    assert np.array_equal(both["policy_target_mixed"], off)
    assert np.array_equal(finetune.batch(t2, rows, target=keep, both_priors=True)["targets"]["policy_target_unmixed"],
                          both["policy_target_unmixed"])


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
                 "value_target": "boundary-lambda", "value_lambda": 0.6,   # F4, user decision 2026-12-05
                 "epochs": 0.5}  # 2 passes per sample over a 4-generation buffer
    f.write_text(json.dumps({"generation": {"optimizer": "sgd"}}))
    with pytest.raises(ValueError):
        finetune.league_defaults(f)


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
                   "--out", str(out), "--val", "0.3", "--test", "0.3", "--batch", "16", "--threads", "1",
                   "--value-target", "mc",    # the test shards have no turn-boundary rows
                   "--allow-empty-heads"])     # nor opponent labels or policy rows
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
    assert metrics["best_by"] == "validation value loss" and "signal" in metrics["capacity_check"]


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


def test_evaluate_logs_policy_and_both_target_entropies_per_decision_type(table, config):
    """2026-12-17: every evaluation records, per decision type, the net's policy entropy and the completed-Q target's
    entropy with the search's uniform prior mix removed and kept (the training log's way to see a target flatten)."""
    torch = pytest.importorskip("torch")
    from magicdosa.model import PlayNet
    t, _, _ = _searched(table, np.full(table.num_rows, shards.STATUS_COMPLETED))
    rng = np.random.default_rng(2)
    prior = pa.array([list(rng.normal(size=k).astype(np.float32)) for k in shards.list_lengths(t, "cand_kind")],
                     type=pa.list_(pa.float32()))
    t = t.set_column(t.column_names.index("cand_prior"), "cand_prior", prior)
    t = t.set_column(t.column_names.index("search_prior_mix"), "search_prior_mix", pa.array(np.full(t.num_rows, 0.2, np.float32)))
    torch.manual_seed(0)
    res = finetune.evaluate(PlayNet(config), t, np.arange(t.num_rows), finetune.completed_q_target())
    per = res["entropy_per_type"]
    assert per and all(v["rows"] >= 1 for v in per.values())
    for v in per.values():
        for k in ("policy_entropy", "target_entropy_unmixed", "target_entropy_mixed", "uniform_entropy"):
            assert 0 <= v[k] <= v["uniform_entropy"] + 1e-6, (k, v)
    assert any(abs(v["target_entropy_unmixed"] - v["target_entropy_mixed"]) > 1e-6 for v in per.values())
    import json
    json.dumps(res["entropy_per_type"])   # logged as JSON


def test_streamed_concat_equals_the_all_in_memory_concat(tmp_path):
    """12-18: finetune.load reads one game at a time (two passes); its table, matchup labels, game indices and data mix
    equal those of the old read-everything-then-concat path, also when a shard lacks a column the others carry."""
    from magicdosa import finetune, imitation, shards
    table = shards.read_shard(SAMPLE)
    paths = []
    for i in range(5):
        t = table
        if i == 2:   # a shard from before some column: it is dropped for everyone, like before
            t = table.drop_columns(["search_horizon"] if "search_horizon" in table.column_names else [table.column_names[-1]])
        paths.append(write(t, tmp_path / f"g{i}.arrow"))
    olds = [shards.read_shard(p) for p in paths]
    common = [c for c in olds[0].column_names if all(c in t.column_names for t in olds)]
    want = imitation.concat([t.select(common) for t in olds], consume=True)
    mix, matchups, games, keys = {}, [], [], []
    got = finetune.load(paths, [], mix, matchups, games, keys, [tmp_path])
    assert got.schema.equals(want.schema, check_metadata=True)
    for name in want.column_names:   # Table.equals reads NaN as different from NaN
        a, b = got.column(name), want.column(name)
        assert a.type == b.type and a.num_chunks == b.num_chunks == 1, name
        assert a.equals(b) or a.to_pylist() == pytest.approx(b.to_pylist(), nan_ok=True) \
            or str(a.to_pylist()) == str(b.to_pylist()), name
    assert games == [i for i in range(5) for _ in range(table.num_rows)]
    assert len(matchups) == len(keys) == got.num_rows == 5 * table.num_rows
    assert sum(mix.values()) == 5
