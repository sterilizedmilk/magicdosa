"""Encoder 12 item 4: the training-only life and match-result labels and heads."""

import json

import numpy as np
import pyarrow as pa
import pytest

from magicdosa import aux_labels, finetune, versions


def _games(rows):
    """rows: (key, game, seat, result, draw, reason)."""
    k, g, s, r, d, e = zip(*rows)
    return pa.table({"seat": pa.array(s, pa.int32()), "game_number": pa.array(g, pa.int32()),
                     "result": pa.array(r, pa.float32()), "is_draw": pa.array(d), "end_reason": pa.array(e, pa.int32())}), list(k)


def test_match_results():
    t, keys = _games([
        # m1: seat 0 wins games 1 and 2 (both seats' rows)
        ("m1", 1, 0, 1.0, False, 1), ("m1", 1, 1, 0.0, False, 1), ("m1", 2, 1, 0.0, False, 1),
        # m2: 1-1 then game 3 drawn on the clock: a drawn match
        ("m2", 1, 0, 1.0, False, 1), ("m2", 2, 0, 0.0, False, 1), ("m2", 3, 0, 0.0, True, 8),
        # m3: game 1 drawn on the clock: no later game, a drawn match
        ("m3", 1, 1, 0.0, True, 8),
        # m4: game 2 missing from the buffer
        ("m4", 1, 0, 1.0, False, 1), ("m4", 3, 0, 1.0, False, 1),
        # m5: only game 1, seat 1 won: the match is not over
        ("m5", 1, 1, 1.0, False, 1),
        # m6: 1-0 then game 2 drawn on time: seat 1 wins the match
        ("m6", 1, 1, 1.0, False, 1), ("m6", 2, 0, 0.0, True, 8),
    ])
    out = aux_labels.match_results(t, keys)
    np.testing.assert_array_equal(out[:3], [1.0, 0.0, 0.0])
    np.testing.assert_array_equal(out[3:6], [0.5, 0.5, 0.5])
    assert out[6] == 0.5
    assert np.isnan(out[7:10]).all()
    np.testing.assert_array_equal(out[10:12], [1.0, 0.0])


def test_life_targets_older_shards_are_nan(table):
    life = aux_labels.life_targets(table)
    assert life.shape == (table.num_rows, 4)
    if "lbl_life_my_1" not in table.column_names:
        assert np.isnan(life).all()


def test_heads_are_training_only_and_masked(table, config):
    torch = pytest.importorskip("torch")
    from magicdosa.model import PlayNet, add_aux_heads, to_tensors
    from magicdosa import shards
    net = PlayNet(config)
    before = {k for k in net.state_dict()}
    add_aux_heads(net, True, True)
    assert net.config.aux_life and net.config.aux_match
    assert {k.split(".")[0] for k in set(net.state_dict()) - before} == {"life", "match"}
    rows = np.arange(min(8, table.num_rows))
    b = finetune.batch(table, rows, aux={"life": np.full((table.num_rows, 4), np.nan, np.float32),
                                         "match": np.full(table.num_rows, np.nan, np.float32)})
    b["targets"]["aux_life"][0] = [0.5, 1.0, 0.25, np.nan]
    b["targets"]["aux_match"][1] = 1.0
    out = finetune.losses(net, b)
    assert torch.isfinite(out["aux_life"]) and torch.isfinite(out["aux_match"])
    out["aux_life"].backward(retain_graph=True)
    assert net.life[0].weight.grad is not None
    # forward (the exported graph) is unchanged: three outputs, no head of the new ones called
    logits, value, pooled = net(to_tensors(b["inputs"]))
    assert logits.shape[0] == len(rows)


def test_finetune_with_aux_heads(table, config, tmp_path):
    torch = pytest.importorskip("torch")
    from dataclasses import asdict
    from magicdosa.model import PlayNet
    from test_finetune import write
    d = tmp_path / "sp"
    for m in range(8):
        write(table, d / "shards-x1" / f"s{m}-g1.arrow")
    init = tmp_path / "init.pt"
    torch.save({"config": asdict(config), "state": PlayNet(config).state_dict(),
                "encoder_version": versions.ENCODER_VERSION, "model_version": versions.MODEL_VERSION}, init)
    out = tmp_path / "out"
    finetune.main(["--runs", str(d), "--init", str(init), "--out", str(out), "--val", "0.25", "--test", "0.25",
                   "--batch", "16", "--threads", "1", "--epochs", "0.5", "--value-target", "mc",
                   "--aux-life-weight", "0.1", "--aux-match-weight", "0.25"])
    events = [json.loads(x) for x in (out / "log.jsonl").read_text().splitlines()]
    assert any(e["event"] == "aux" for e in events)
    ck = torch.load(str(out / "best.pt"), map_location="cpu")
    assert ck["config"]["aux_life"] and ck["config"]["aux_match"]
    net, _ = finetune.load_net(out / "best.pt")
    assert hasattr(net, "life") and hasattr(net, "match")
