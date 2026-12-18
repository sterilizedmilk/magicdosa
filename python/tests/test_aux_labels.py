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
                   "--aux-life-weight", "0.1", "--aux-match-weight", "0.25",
                   "--allow-empty-heads"])   # the fixture predates the opponent labels and has no policy row
    events = [json.loads(x) for x in (out / "log.jsonl").read_text().splitlines()]
    assert any(e["event"] == "aux" for e in events)
    ck = torch.load(str(out / "best.pt"), map_location="cpu")
    assert ck["config"]["aux_life"] and ck["config"]["aux_match"]
    net, _ = finetune.load_net(out / "best.pt")
    assert hasattr(net, "life") and hasattr(net, "match")


def test_a_weighted_head_without_labelled_rows_is_refused():
    finetune.check_head_rows({"policy": (1.0, 5), "aux_life": (0.0, 0)})
    with pytest.raises(SystemExit, match="aux_opp_next"):
        finetune.check_head_rows({"policy": (1.0, 5), "aux_opp_next": (0.1, 0)})


def _with_opp_labels(table):
    """The fixture with shard-schema-19 labels: every row's opponent casts its first deck card next, rows alternate
    with an unknown kind, and the hidden hand holds every other hand-prior card."""
    from magicdosa import shards
    from magicdosa.model import DECK_HAND_PRIOR
    n = table.num_rows
    deck_card = [table.column("deck_card")[i].as_py() for i in range(n)]
    deck_group = [table.column("deck_group")[i].as_py() for i in range(n)]
    kind = np.where(np.arange(n) % 2 == 0, aux_labels.OPP_CAST, 0)
    card = np.array([dc[0] if dc else 0 for dc in deck_card])
    hidden = [[c for j, (c, g) in enumerate(zip(dc, dg)) if g == DECK_HAND_PRIOR and j % 2 == 0]
              for dc, dg in zip(deck_card, deck_group)]
    table = table.drop_columns([c for c in table.column_names if c.startswith("lbl_opp_")])   # read as unknown
    for name, values in (("lbl_opp_next_kind", kind), ("lbl_opp_next_card", card), ("lbl_opp_next_key", np.zeros(n)),
                         ("lbl_opp_hand_valid", np.ones(n))):
        table = table.append_column(pa.field(name, pa.int32(), nullable=False), pa.array(values.astype(np.int32)))
    return table.append_column("lbl_opp_hand_hidden", pa.array(hidden, pa.list_(pa.int32()))), shards


def test_opponent_heads_learn_through_the_encoder(table, config):
    torch = pytest.importorskip("torch")
    from magicdosa.model import PlayNet, add_aux_heads
    t, _ = _with_opp_labels(table)
    assert (aux_labels.opp_next_targets(table)[:, 0] == 0).all()     # older shards: unknown
    assert not aux_labels.opp_hand_valid(table).any()
    net = PlayNet(config)
    add_aux_heads(net, False, False, opp_next=True, opp_hand=True)
    rows = np.arange(min(8, t.num_rows))
    aux = {"life": np.full((t.num_rows, 4), np.nan, np.float32), "match": np.full(t.num_rows, np.nan, np.float32),
           "opp_next": aux_labels.opp_next_targets(t)}
    b = finetune.batch(t, rows, aux=aux)
    out = finetune.losses(net, b)
    assert out["n_opp_kind"] == int((aux["opp_next"][rows, 0] > 0).sum())
    assert torch.isfinite(out["aux_opp_next"])
    (out["aux_opp_next"] + out.get("aux_opp_hand", 0)).backward()
    assert net.encoder.card.weight.grad is not None and net.opp_kind[0].weight.grad is not None
    rep = finetune.opp_report(net, t, np.arange(t.num_rows))
    assert rep["rows_opp_kind"] == int((aux["opp_next"][:, 0] > 0).sum())
    # the sample shard predates the hand prior: make its first deck tokens prior tokens, the hidden hand their cards
    from magicdosa.model import DECK_HAND_PRIOR
    x = b["inputs"]
    x["deck_group"][:, :4] = np.where(x["deck_mask"][:, :4], DECK_HAND_PRIOR, x["deck_group"][:, :4])
    hidden = [sorted({int(c) for c in x["deck_card"][i, :4:2][x["deck_mask"][i, :4:2]]}) for i in range(len(rows))]
    t2 = t.drop_columns(["lbl_opp_hand_hidden"]).append_column(
        "lbl_opp_hand_hidden", pa.array(hidden + [[]] * (t.num_rows - len(rows)), pa.list_(pa.int32())))
    y, m = aux_labels.opp_hand_labels(t2, rows, x["deck_card"], x["deck_group"], x["deck_mask"])
    assert m.sum() == x["deck_mask"][:, :4].sum() and y[m].sum() >= x["deck_mask"][:, :4:2].sum() > 0
    b["targets"]["aux_opp_hand"], b["targets"]["aux_opp_hand_mask"] = y, m
    net.zero_grad()
    out = finetune.losses(net, b)
    assert out["n_opp_hand"] == int(m.sum()) and torch.isfinite(out["aux_opp_hand"])
    out["aux_opp_hand"].backward()
    assert net.opp_hand[0].weight.grad.abs().sum() > 0 and net.encoder.deck_feat.weight.grad is not None


def test_calibration():
    c = aux_labels.calibration(np.array([0.1, 0.1, 0.9, 0.9]), np.array([0, 0, 1, 1]))
    assert c["n"] == 4 and abs(c["ece"] - 0.1) < 1e-9 and c["rate"] == 0.5
    assert abs(c["log_loss"] - (-np.log(0.9))) < 1e-9


def test_handicap_weight_repeats_handicap_rows_in_every_pass(table, config, tmp_path):
    """2026-12-18 (drill2): --handicap-weight 2 doubles every handicap game's rows in a pass (steps per pass grow by
    exactly the handicap rows), and the start event reports the weighted share."""
    torch = pytest.importorskip("torch")
    from dataclasses import asdict
    from magicdosa.model import PlayNet
    from test_finetune import write
    d = tmp_path / "sp"
    for m in range(60):
        write(table, d / "shards-x1" / f"s{m}-g1.arrow", **({"forced_mulligans": "0,4"} if m % 2 == 0 else {}))
    init = tmp_path / "init.pt"
    torch.save({"config": asdict(config), "state": PlayNet(config).state_dict(),
                "encoder_version": versions.ENCODER_VERSION, "model_version": versions.MODEL_VERSION}, init)
    starts = {}
    for w in (1, 2):
        out = tmp_path / f"out{w}"
        finetune.main(["--runs", str(d), "--init", str(init), "--out", str(out), "--val", "0.25", "--test", "0.25",
                       "--batch", "16", "--threads", "1", "--epochs", "1", "--value-target", "mc",
                       "--handicap-train", "--handicap-weight", str(w), "--allow-empty-heads"])
        events = [json.loads(x) for x in (out / "log.jsonl").read_text().splitlines()]
        starts[w] = next(e for e in events if e["event"] == "start")["handicap"]
        starts[w]["epoch_step"] = next(e["step"] for e in events if e["event"] == "epoch")
    h = starts[1]["train_rows"]
    assert h > 0 and starts[1]["weight"] == 1 and starts[2]["weight"] == 2
    total = h / starts[1]["train_row_share"]
    assert starts[2]["weighted_row_share"] == pytest.approx(2 * h / (total + h))
    assert starts[1]["weighted_row_share"] == pytest.approx(h / total)
    assert starts[2]["epoch_step"] > starts[1]["epoch_step"]
    with pytest.raises(SystemExit, match="handicap-weight"):
        finetune.main(["--runs", str(d), "--init", str(init), "--out", str(tmp_path / "bad"), "--val", "0.25",
                       "--test", "0.25", "--batch", "16", "--threads", "1", "--epochs", "1", "--value-target", "mc",
                       "--handicap-weight", "2", "--allow-empty-heads"])
