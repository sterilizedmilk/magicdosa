"""Value calibration per matchup from shards (audit-1214 L6), and its progress.md section."""
import hashlib
import json
import math
from pathlib import Path

import pyarrow as pa
import pyarrow.ipc as ipc
import pytest

from magicdosa import league, league_report, value_calibration as vc

SHA = "a" * 16


def shard(path: Path, values, result, our="Yawgmoth", opp="Yawgmoth", sha=SHA):
    """One seat's game: a row per value (step 0, searched), plus a later step and an unsearched row, both ignored."""
    path.parent.mkdir(parents=True, exist_ok=True)
    n = len(values)
    t = pa.table({"step": pa.array([0] * n + [1, 0], pa.int32()),
                  "search_ran": [True] * n + [True, False],
                  "search_root_value": pa.array(list(values) + [0.99, float("nan")], pa.float32()),
                  "search_leaf_model_sha256": [sha] * (n + 2),
                  "result": pa.array([result] * (n + 2), pa.float32())})
    t = t.replace_schema_metadata({"our_deck": our, "opponent_deck": opp})
    with ipc.new_file(str(path), t.schema) as w:
        w.write_table(t)


def test_ece_and_overconfidence(tmp_path):
    shard(tmp_path / "c0" / "shards-x1" / "g1.arrow", [0.55, 0.95], 0.0)   # reached 0.9 and lost
    shard(tmp_path / "c0" / "shards-x1" / "g2.arrow", [0.55, 0.92], 1.0)   # reached 0.9 and won
    shard(tmp_path / "c0" / "shards-x1" / "g3.arrow", [0.15], 0.0)
    # a crashed chunk's copy: its game is played again, never counted
    shard(tmp_path / "c0.crashed.1" / "shards-x1" / "g1.arrow", [0.99], 0.0)
    # the other side's model in the same run, left out by the SHA prefix
    shard(tmp_path / "c0" / "shards-x1-A" / "g1.arrow", [0.99], 0.0, sha="b" * 16)
    cal = vc.calibrate([tmp_path], SHA)
    assert list(cal) == ["Yawgmoth vs Yawgmoth", "all"]
    s = cal["all"]
    assert (s["games"], s["won"], s["rows"], s["high_games"], s["high_won"]) == (3, 1, 5, 2, 1)
    # bins: 0.1 (0.15, lost), 0.5 (0.55 lost, 0.55 won), 0.9 (0.95 lost, 0.92 won)
    assert s["ece"] == pytest.approx((0.15 + abs(1.1 - 1.0) + abs(1.87 - 1.0)) / 5, abs=1e-6)
    assert s["mean_value"] == pytest.approx((0.55 + 0.95 + 0.55 + 0.92 + 0.15) / 5, abs=1e-6)
    assert vc.calibrate([tmp_path])["all"]["games"] == 4  # no SHA: both sides


def test_matchups_apart_and_markdown(tmp_path):
    shard(tmp_path / "a.arrow", [0.8], 1.0, our="Izzet", opp="Rakdos")
    shard(tmp_path / "b.arrow", [0.3], 0.0, our="Rakdos", opp="Izzet")
    cal = vc.calibrate([tmp_path])
    assert list(cal) == ["Izzet vs Rakdos", "Rakdos vs Izzet", "all"]
    md = vc.rows_md(cal, prefix="gen1: ")
    assert md[0] == "| gen1: Izzet vs Rakdos | 1 | 100.0 | 1 | 0.800 | 1.000 | 0.200 | 0 |"
    assert md[2].startswith("| gen1: all | 2 | 50.0 | 2 |")


def test_progress_has_a_calibration_section(tmp_path):
    root = tmp_path / "league"
    root.mkdir()
    (root / "league.json").write_text(json.dumps({"holdout": {"kind": "runs", "runs": []}}))
    lg = league.init(root)
    pt, onnx = tmp_path / "g4.pt", tmp_path / "g4.onnx"
    pt.write_bytes(b"x"); onnx.write_bytes(b"y")
    league.register(lg, "gen4", str(pt), str(onnx), "b", bootstrap=True)
    sha = hashlib.sha256(b"y").hexdigest()[:16]
    assert vc.model_sha(lg.model("gen4")) == sha
    runs = tmp_path / "runs"
    shard(runs / "league-gen4-bench-deck-yawgmoth-net-argmax" / "c0" / "shards-x1" / "g1.arrow", [0.95], 0.0, sha=sha)
    shard(runs / "league-gen4-bench-deck-yawgmoth-net-argmax" / "c0" / "shards-x1" / "g2.arrow", [0.97], 0.0, sha=sha)
    shard(runs / "league-gen5-promote" / "c0" / "shards-x1-B" / "g1.arrow", [0.5], 1.0, sha=sha)  # another generation's run
    league_report.write(root, runs)
    md = (root / "progress.md").read_text(encoding="utf-8")
    assert "## Value calibration" in md
    assert "| gen4: Yawgmoth vs Yawgmoth | 2 | 0.0 | 2 | 0.960 | 0.000 | 0.960 | 2 (0, 0%) |" in md
    cache = json.loads((lg.gen_dir("gen4") / "value-calibration.json").read_text(encoding="utf-8"))
    assert cache["files"] == 2 and cache["model_sha"] == sha
