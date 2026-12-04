"""Generation-0 imitation loader: source tag, targets, split by match, streaming batches."""

from pathlib import Path

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc
import pytest

from magicdosa import imitation, shards

from conftest import SAMPLE


def write(table: pa.Table, path: Path, **meta) -> Path:
    m = dict(table.schema.metadata)
    m.update({k.encode(): v.encode() for k, v in meta.items()})
    with pa.OSFile(str(path), "wb") as sink:
        with ipc.new_file(sink, table.schema.with_metadata(m)) as w:
            w.write_table(table)
    return path


@pytest.fixture()
def run(table, tmp_path):
    """A fake run: 3 matches of 2 games each, all copies of the sample shard tagged as imitation data."""
    d = tmp_path / "fin9-layer"
    d.mkdir()
    for m in range(3):
        for g in (1, 2):
            write(table, d / f"IzzetProwess-vs-EsperBlink-m{m}-g{g}.arrow", source="imitation:forge-ai")
    return d


def test_refuses_untagged_shards():
    with pytest.raises(imitation.NotImitation):
        imitation.read_imitation_shard(SAMPLE)


def test_targets_are_chosen_candidates(table):
    rows = np.arange(table.num_rows)
    y = imitation.imitation_targets(table, rows)
    dtype = table.column("decision_type").to_numpy()
    assert (y["chosen"] == table.column("chosen").to_numpy()).all()
    assert (y["policy_mask"] == ~np.isin(dtype, shards.NOT_PLAY_POLICY)).all()
    assert (y["chosen"] < y["n_candidates"]).all()
    # imitation rows never become search policy targets (their decider is not the model)
    assert not shards.policy_target_rows(table).any()


def test_rows_not_the_teacher_choice_leave_the_policy_target(table):
    rows = np.arange(table.num_rows)
    marked = np.zeros(table.num_rows, dtype=bool)
    marked[:3] = True
    t = table.append_column(imitation.NOT_TEACHER_CHOICE, pa.array(marked))
    y, y0 = imitation.imitation_targets(t, rows), imitation.imitation_targets(table, rows)
    assert not y["policy_mask"][:3].any()
    assert (y["policy_mask"][3:] == y0["policy_mask"][3:]).all()
    assert (y["value_mask"] == y0["value_mask"]).all()  # value targets stay


def test_split_keeps_matches_together(run):
    s = imitation.split_games([run], fraction=0.5)
    for part in (s.train, s.held_out):
        matches = {imitation.match_key(p) for p in part}
        for m in matches:
            assert sum(imitation.match_key(p) == m for p in s.train + s.held_out) == 2
            assert all(imitation.match_key(p) != m for p in (s.held_out if part is s.train else s.train))
    assert s == imitation.split_games([run], fraction=0.5)          # deterministic
    p = imitation.split_games([run], 0.05, "fin9-layer", "IzzetProwess-vs-EsperBlink")
    assert len(p.held_out_pairing) == 6 and not p.train and not p.held_out


@pytest.mark.parametrize("shuffle", [True, False])
def test_stream_covers_every_row_once(run, table, shuffle):
    paths = sorted(run.glob("*.arrow"))
    seen = 0
    for b in imitation.stream(paths, 3, np.random.default_rng(0), games_per_chunk=4, shuffle=shuffle):
        assert set(b["inputs"]) == set(shards.MODEL_INPUTS)
        assert not any(k.startswith("priv_") for k in b["inputs"])
        seen += len(b["targets"]["chosen"])
    assert seen == len(paths) * table.num_rows


def test_stream_value_subsample_per_game(run, table):
    paths = sorted(run.glob("*.arrow"))
    full = sum(int(b["targets"]["value_mask"].sum()) for b in imitation.stream(paths, 7, np.random.default_rng(0)))
    sub = sum(int(b["targets"]["value_mask"].sum())
              for b in imitation.stream(paths, 7, np.random.default_rng(0), value_per_game=5))
    per_game = int(shards.value_target_rows(table).sum())
    assert full == len(paths) * per_game and sub == len(paths) * min(5, per_game)


def test_split_has_validation_and_reads_unit_folders(table, tmp_path):
    d = tmp_path / "regen"
    for u in ("u0", "u1", "u0.crashed.1"):
        (d / u).mkdir(parents=True)
        for m in range(20):
            write(table, d / u / f"IzzetProwess-vs-IzzetProwess-m{m}-g1.arrow", source="imitation:forge-ai")
    s = imitation.split_games([d], 0.2, val=0.3)
    every = s.train + s.val + s.held_out
    assert len(every) == 40 and len(set(every)) == 40 and s.val and s.held_out and s.train
    assert not any("crashed" in str(p) for p in every)


def test_pretrain_keeps_best_by_validation_value_loss(table, tmp_path):
    pytest.importorskip("torch")
    import json
    from magicdosa import pretrain
    d = tmp_path / "imit"
    d.mkdir()
    for m in range(12):
        write(table, d / f"IzzetProwess-vs-IzzetProwess-m{m}-g1.arrow", source="imitation:forge-ai")
    out = tmp_path / "out"
    pretrain.main(["--runs", str(d), "--out", str(out), "--no-fill-check", "--threads", "1", "--max-steps", "4", "--evals", "2",
                   "--batch", "32", "--d-model", "32", "--layers", "1", "--heads", "2", "--holdout", "0.1",
                   "--val", "0.4", "--log-every", "1000", "--value-target", "mc"])
    curves = json.loads((out / "curves.json").read_text())
    assert [c["step"] for c in curves] == [2, 4] and all("val_auc" in c and "val_ece" in c for c in curves)
    assert (out / "best.pt").exists() and (out / "curves.csv").exists()
    m = json.loads((out / "metrics.json").read_text())
    assert m["best_by"] == "validation value loss" and m["best_val_value_bce"] == min(c["val_value_bce"] for c in curves)
    assert {"auc", "ece", "value_bce"} <= set(m["val"])
