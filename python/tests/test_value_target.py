"""Time-consistent value target (2026-12-04 F4): turn-boundary rows (shard schema 12) and the boundary-lambda mix."""

import json

import numpy as np
import pyarrow as pa
import pytest

from magicdosa import imitation, shards, value_target

from conftest import with_derived
from test_imitation import write


def with_boundaries(table: pa.Table, game: str = "g1") -> pa.Table:
    """The sample shard as one game: its rows are decision rows of seat 0 in game turns 1, 2, 3 (by thirds), then
    one turn-boundary row of seat 0 per turn 2 and 3 (copies of a decision row, SYNTHETIC). The game is won by seat 0."""
    n = table.num_rows
    turns = np.repeat([1, 2, 3], [n // 3, n // 3, n - 2 * (n // 3)]).astype(np.int32)
    t = table
    for name, values, kind in (("game_id", [game] * n, pa.string()), ("seat", np.zeros(n, np.int32), pa.int32()),
                               ("result", np.ones(n, np.float32), pa.float32()),
                               ("is_draw", np.zeros(n, bool), pa.bool_()),
                               ("row_kind", np.zeros(n, np.int32), pa.int32()), ("game_turn", turns, pa.int32())):
        i = t.schema.get_field_index(name)
        arr = pa.array(values, type=kind)
        t = t.set_column(i, pa.field(name, kind), arr) if i >= 0 else t.append_column(pa.field(name, kind), arr)
    b = t.take([0, 1])
    b = b.set_column(b.schema.get_field_index("row_kind"), pa.field("row_kind", pa.int32()),
                     pa.array([1, 1], pa.int32()))
    b = b.set_column(b.schema.get_field_index("game_turn"), pa.field("game_turn", pa.int32()),
                     pa.array([2, 3], pa.int32()))
    b = b.set_column(b.schema.get_field_index("decider"), pa.field("decider", pa.int32()), pa.array([0, 0], pa.int32()))
    out = pa.concat_tables([t, b.cast(t.schema)])
    return out.replace_schema_metadata(table.schema.metadata)


def test_spec_names_and_checks():
    assert value_target.Spec().name() == "mc+boundary"
    assert value_target.Spec(boundary_rows=False).name() == "mc"
    assert value_target.Spec(kind="boundary-lambda", lam=0.3).name() == "boundary-lambda+boundary(lambda=0.3)"
    with pytest.raises(ValueError):
        value_target.Spec(kind="boundary-lambda", lam=1.0)
    assert value_target.from_checkpoint({}) == "mc"
    assert value_target.from_checkpoint({"value_target": value_target.Spec().to_json()}) == "mc+boundary"


def test_boundary_rows_are_value_only(table):
    t = with_boundaries(table)
    b = shards.boundary_rows(t)
    assert b.sum() == 2 and b[-2:].all()
    assert not shards.policy_target_rows(t)[b].any()
    assert not imitation.imitation_targets(t, np.arange(t.num_rows))["policy_mask"][b].any()
    # the decision rows only, unless a spec takes the boundary rows in
    assert not shards.value_target_rows(t)[b].any()
    assert value_target.value_rows(t, value_target.Spec())[b].all()
    assert not value_target.value_rows(t, value_target.Spec(boundary_rows=False))[b].any()


def test_older_shards_read_as_decision_rows(table):
    assert "row_kind" in table.column_names and not shards.boundary_rows(table).any()
    names = shards.feature_names(table, "global")
    g = np.stack(table.column("global").to_numpy(zero_copy_only=False))
    assert (table.column("game_turn").to_numpy() == np.rint(g[:, names.index("turn")] * 40)).all()


def test_lambda_mix_uses_the_seats_next_boundary(table):
    t = with_boundaries(table)
    turn = t.column("game_turn").to_numpy()
    b = shards.boundary_rows(t)
    nxt = value_target.next_boundary_keys(t)
    assert (nxt[~b & (turn == 1)] == "g1/0/2").all() and (nxt[~b & (turn == 2)] == "g1/0/3").all()
    assert (nxt[~b & (turn == 3)] == "").all() and (nxt[b] == "").all()
    spec = value_target.Spec(kind="boundary-lambda", lam=0.3)
    y = value_target.targets(t, spec, {"g1/0/2": 0.2, "g1/0/3": 0.6})
    assert np.allclose(y[~b & (turn == 1)], 0.3 + 0.7 * 0.2)
    assert np.allclose(y[~b & (turn == 2)], 0.3 + 0.7 * 0.6)
    assert np.allclose(y[~b & (turn == 3)], 1.0)      # no later boundary: the result
    assert np.allclose(y[b], 1.0)                      # boundary rows: the result
    assert np.allclose(value_target.targets(t, value_target.Spec()), 1.0)
    with pytest.raises(ValueError):
        value_target.targets(t, spec, {"g1/0/2": 0.2})


def test_gap_accumulator():
    g = value_target.GapAccumulator()
    g.add(np.array([0.7, 0.5, 0.4]), np.array(["", "", "k"], object), np.array(["k", "k", ""], object),
          np.array([True, False, False]), np.array([True, True, False]))
    r = g.result()
    assert r["all"]["rows"] == 2 and np.isclose(r["own_turn"]["mean"], 0.3) and np.isclose(r["opponent_turn"]["mean"], 0.1)


def test_pretrain_boundary_lambda_records_its_target(table, tmp_path):
    torch = pytest.importorskip("torch")
    from conftest import VOCAB
    from magicdosa import pretrain
    d = tmp_path / "run"
    d.mkdir()
    t = with_boundaries(with_derived(table))
    for m in range(6):
        write(with_boundaries(with_derived(table), f"g{m}"), d / f"A-vs-B-m{m}-g1.arrow", source="imitation:forge-ai")
    base = ["--runs", str(d), "--vocab", str(VOCAB), "--threads", "1", "--max-steps", "2", "--batch", "8",
            "--d-model", "16", "--layers", "1", "--heads", "2", "--holdout", "0.2", "--val", "0.2", "--evals", "1",
            "--no-fill-check"]
    with pytest.raises(SystemExit, match="value-target-net"):   # the default (boundary-lambda 0.6) needs V'
        pretrain.main(base + ["--out", str(tmp_path / "none")])
    pretrain.main(base + ["--out", str(tmp_path / "mc"), "--value-target", "mc"])
    ck = torch.load(str(tmp_path / "mc" / "best.pt"), map_location="cpu")
    assert value_target.from_checkpoint(ck) == "mc+boundary"
    m = json.loads((tmp_path / "mc" / "metrics.json").read_text())
    assert m["val"]["time_gap"]["all"]["rows"] > 0
    pretrain.main(base + ["--out", str(tmp_path / "bl"), "--value-target", "boundary-lambda", "--value-lambda", "0.3",
                          "--value-target-net", str(tmp_path / "mc" / "best.pt")])
    ck = torch.load(str(tmp_path / "bl" / "best.pt"), map_location="cpu")
    assert value_target.from_checkpoint(ck) == "boundary-lambda+boundary(lambda=0.3)"
    cache = json.loads((tmp_path / "bl" / "value-target-cache.json").read_text())
    assert len(cache["values"]) > 0
