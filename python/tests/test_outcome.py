"""Auxiliary outcome-within-a-horizon targets, the training-only head, and the per-own-turn-bucket report."""

import dataclasses
import json

import numpy as np
import pyarrow as pa
import pytest

from magicdosa import outcome

from test_imitation import write

NAMES = ["turn", "my_turn", "on_the_play", "x"]


def fake(turns, last, win, draw=False, play=True) -> pa.Table:
    """Rows at the given game turns of one game ending on turn `last` (SYNTHETIC: only the columns read here)."""
    n = len(turns)
    glob = [[min(40, t) / 40, 1.0, 1.0 if play else 0.0, 0.0] for t in turns]
    t = pa.table({"global": pa.array(glob, pa.list_(pa.float32())), "turns": pa.array([last] * n, pa.int32()),
                  "result": pa.array([1.0 if win and not draw else 0.0] * n, pa.float32()),
                  "is_draw": pa.array([draw] * n, pa.bool_())})
    return t.replace_schema_metadata({"global_features": ",".join(NAMES)})


def test_classes_by_distance_and_winner():
    # game ends on turn 9: d = 9 - t + 1
    t = fake([9, 8, 7, 6, 5, 2, 1, 0], 9, win=True)
    assert outcome.targets(t).tolist() == [0, 0, 2, 2, 4, 4, 6, 6]
    lost = fake([9, 6, 0], 9, win=False)
    assert outcome.targets(lost).tolist() == [1, 3, 7]
    assert outcome.targets(fake([3, 0], 9, win=False, draw=True)).tolist() == [outcome.DRAW_CLASS] * 2


def test_horizon_labels_nest():
    cls = np.array([0, 1, 2, 3, 4, 5, 6, 7, 8])
    assert outcome.class_at(cls, 2).tolist() == [0, 1, 2, 2, 2, 2, 2, 2, 2]
    assert outcome.class_at(cls, 4).tolist() == [0, 1, 0, 1, 2, 2, 2, 2, 2]
    assert outcome.class_at(cls, 8).tolist() == [0, 1, 0, 1, 0, 1, 2, 2, 2]


def test_cumulative_is_monotone_and_sums_to_one():
    p = np.random.default_rng(0).dirichlet(np.ones(outcome.N_CLASSES), size=200)
    c = outcome.cumulative(p)
    for a, b in ((2, 4), (4, 8)):
        assert (c[a][:, 0] <= c[b][:, 0] + 1e-12).all() and (c[a][:, 1] <= c[b][:, 1] + 1e-12).all()
    for k in outcome.HORIZONS:
        assert np.allclose(c[k].sum(1), 1)


def test_capped_turn_has_no_target_unless_the_class_is_certain():
    # turn feature capped at 40: game ending on 41 gives d in [1, 2] (certain), on 45 an unknown distance
    assert outcome.targets(fake([45], 41, win=True)).tolist() == [0]
    assert outcome.targets(fake([45], 45, win=True)).tolist() == [outcome.NO_TARGET]
    assert outcome.targets(fake([39], 45, win=True)).tolist() == [4]


def test_own_turns_count_the_deciding_seats_turns():
    assert outcome.own_turns(fake([0, 1, 2, 3, 4], 9, True, play=True)).tolist() == [0, 1, 1, 2, 2]
    assert outcome.own_turns(fake([0, 1, 2, 3, 4], 9, True, play=False)).tolist() == [0, 0, 1, 1, 2]
    assert outcome.bucket_of(np.array([0, 3, 4, 6, 7, 20])).tolist() == ["1-3", "1-3", "4-6", "4-6", "7+", "7+"]


def test_horizon_errors_of_a_perfect_prediction():
    cls = np.array([0, 3, 8, outcome.NO_TARGET])
    p = np.eye(outcome.N_CLASSES)[np.clip(cls, 0, None)]
    e = outcome.horizon_errors(p, cls)
    assert e["2"]["rows"] == 3 and e["2"]["log_loss"] < 1e-5 and e["8"]["ece_win"] < 1e-9
    assert e["4"]["rate_loss"] == pytest.approx(1 / 3) and outcome.draw_rate(cls) == pytest.approx(1 / 3)


def test_head_is_not_exported(config, table, tmp_path):
    torch = pytest.importorskip("torch")
    onnx = pytest.importorskip("onnx")
    from magicdosa import shards
    from magicdosa.export import export_onnx
    from magicdosa.model import PlayNet, to_tensors
    torch.manual_seed(3)
    plain = PlayNet(config).eval()
    torch.manual_seed(3)
    aux = PlayNet(dataclasses.replace(config, aux_outcome=True)).eval()
    # created last: every other weight is initialized as without the head
    for k, v in plain.state_dict().items():
        assert torch.equal(v, aux.state_dict()[k])
    assert {k for k in aux.state_dict() if k not in plain.state_dict()} == {
        "outcome.0.weight", "outcome.0.bias", "outcome.2.weight", "outcome.2.bias"}
    x = shards.training_batch(table, [0, 1])["inputs"]
    _, _, pooled = aux(to_tensors(x))
    assert aux.outcome_logits(pooled).shape == (2, outcome.N_CLASSES)
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    a = onnx.load(str(export_onnx(aux, x, tmp_path / "aux.onnx", "t", names)))
    b = onnx.load(str(export_onnx(plain, x, tmp_path / "plain.onnx", "t", names)))
    assert [o.name for o in a.graph.output] == [o.name for o in b.graph.output]
    size = lambda m: sum(int(np.prod(i.dims)) for i in m.graph.initializer)
    assert size(a) == size(b)


@pytest.mark.parametrize("weight", ["0.25", "0"])
def test_pretrain_reports_buckets_and_aux(table, tmp_path, weight):
    pytest.importorskip("torch")
    import torch
    from magicdosa import pretrain
    d = tmp_path / "imit"
    d.mkdir()
    for m in range(12):
        write(table, d / f"IzzetProwess-vs-IzzetProwess-m{m}-g1.arrow", source="imitation:forge-ai")
    out = tmp_path / "out"
    pretrain.main(["--runs", str(d), "--out", str(out), "--no-fill-check", "--threads", "1", "--max-steps", "2", "--evals", "1",
                   "--batch", "32", "--d-model", "32", "--layers", "1", "--heads", "2", "--holdout", "0.1",
                   "--val", "0.4", "--log-every", "1", "--aux-outcome-weight", weight,
                   "--value-target", "mc"])
    m = json.loads((out / "metrics.json").read_text())
    assert set(m["val"]["by_own_turn"]) == {"1-3", "4-6", "7+"}
    ck = torch.load(str(out / "best.pt"), map_location="cpu")
    if weight == "0":
        assert "aux" not in m["val"] and not ck["config"]["aux_outcome"]
        assert not any(k.startswith("outcome.") for k in ck["state"])
    else:
        assert ck["config"]["aux_outcome"] and set(m["val"]["aux"]["all"]) == {"2", "4", "8"}
        assert set(m["val"]["aux"]) == {"all", "1-3", "4-6", "7+"}


def test_holdout_value_and_trend_table(config, table, tmp_path):
    torch = pytest.importorskip("torch")
    from magicdosa import league, versions
    from magicdosa.model import PlayNet
    from conftest import SAMPLE
    net = PlayNet(dataclasses.replace(config, aux_outcome=True))
    ck = tmp_path / "aux.pt"
    torch.save({"config": net.config.__dict__, "state": net.state_dict(), "model_version": versions.MODEL_VERSION,
                "encoder_version": versions.ENCODER_VERSION, "vocab_version": versions.VOCAB_VERSION}, str(ck))
    v = league.holdout_value(ck, [table])
    assert set(v["by_own_turn"]) == {"1-3", "4-6", "7+"} and set(v["aux"]["all"]) == {"2", "4", "8"}
    assert sum(b["rows"] for b in v["by_own_turn"].values()) == v["rows"]

    root = tmp_path / "league"
    root.mkdir()
    (root / "league.json").write_text(json.dumps({"holdout": {"kind": "runs", "runs": [], "seed_range": "none",
                                                              "source": "test"}}))
    lg = league.init(root)
    league.register(lg, "gen0", str(ck), str(ck), "abc", bootstrap=True)
    assert league.value_trend(lg, "gen0") is None and not (root / "value-trend.md").exists()  # no holdout
    (root / "holdout.txt").write_text(str(SAMPLE) + "\n")
    out = league.value_trend(lg, "gen0")
    assert json.loads((lg.gen_dir("gen0") / "value.json").read_text())["rows"] == out["rows"]
    assert sum(m["rows"] for m in out["by_matchup"].values()) == out["rows"]  # per matchup (2026-12-07)
    md = (root / "value-trend.md").read_text()
    assert "OWN turns" in md and md.count("| gen0 |") == 1
