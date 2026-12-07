"""League progress table and graph on fake runs."""
import json
from pathlib import Path

import pytest

from magicdosa import league, league_report


def _summary(d: Path, seconds: float, matches=()):
    d.mkdir(parents=True, exist_ok=True)
    lines = [f"match x-{j}: a in seat 0; games won a {a}, b {b}" for j, (a, b) in enumerate(matches)]
    lines.append(f"throughput: {seconds} s, 80.0 s/game, 600 ms/decision waiting for agent-core")
    (d / "summary.txt").write_text("\n".join(lines) + "\n")
    if matches:
        (d.parent / (d.name + ".range")).write_text(f"0 {len(matches)}\n")


def test_elo():
    assert league_report.elo(0.5) == 0 and league_report.elo(0.76) == pytest.approx(200, abs=1)
    assert league_report.elo(1.0) == league_report.elo(0.99) and league_report.elo(None) is None


def test_training_seconds(tmp_path):
    log = tmp_path / "log.jsonl"
    log.write_text("\n".join(json.dumps(e) for e in [{"event": "start", "args": {"threads": 4}},
                                                      {"event": "epoch", "elapsed_s": 100.0},
                                                      {"event": "epoch", "elapsed_s": 250.5}]))
    assert league_report.training_seconds(str(log)) == 1002.0 and league_report.training_seconds(None) == 0


def test_progress_rows_and_files(tmp_path):
    root = tmp_path / "league"
    root.mkdir()
    (root / "league.json").write_text(json.dumps({"holdout": {"kind": "runs", "runs": []}}))
    lg = league.init(root)
    sp = tmp_path / "selfplay" / "b0"
    _summary(sp / "w0", 7200)
    for k, boot in ((3, True), (4, False)):
        pt, onnx = tmp_path / f"g{k}.pt", tmp_path / f"g{k}.onnx"
        pt.write_bytes(b"x"); onnx.write_bytes(b"y")
        log = tmp_path / f"log{k}.jsonl"
        log.write_text(json.dumps({"event": "start", "args": {"threads": 2}}) + "\n" + json.dumps({"elapsed_s": 1800}))
        if k == 4:
            league.add_selfplay(lg, "gen3", [str(sp)])
        league.register(lg, f"gen{k}", str(pt), str(onnx), "b", bootstrap=boot, train_log=str(log))
    runs = tmp_path / "runs"
    _summary(runs / "league-gen4-bench-forge-ai-search" / "c0", 3600, [(0, 2), (0, 2), (2, 1), (1, 2)])
    _summary(runs / "league-gen4-gate-search-search" / "c0", 1800, [(2, 0), (0, 2)])
    rs = league_report.write(root, runs)
    g3, g4 = rs
    assert g3["promoted"] and not g4["promoted"] and g3["plain"] is None
    assert g4["seconds"] == {"selfplay": 7200, "training": 3600, "evaluation": 5400}
    assert g4["cumulative"]["training"] == 7200 and g4["plain"]["score"] == 0.75
    assert g4["elo_plain"] == pytest.approx(190.8, abs=0.1) and g4["elo_flatmc"] == 0
    md = (root / "progress.md").read_text(encoding="utf-8")
    assert "| gen4 | candidate | no | 75.0% (4) | +191 |" in md
    page = (root / "progress.html").read_text(encoding="utf-8")
    assert page.count("<circle") == 2 and "prefers-color-scheme" in page


def test_summary_seconds_counts_concurrent_games_and_prefers_process_cpu():
    nl = chr(10)
    one = nl.join(["match x-0: a", "match x-1: a", "throughput: 100.0 s, 50 s/game, 1 match at a time on 1 thread"])
    assert league_report.summary_seconds(one) == 100.0
    assert league_report.summary_seconds(one, threads=8) == 200.0  # threads mode, two matches in the summary
    eight = "throughput: 100.0 s, 5 s/game, 8 matches at a time on 8 threads"
    assert league_report.summary_seconds(eight) == 800.0
    assert league_report.summary_seconds("process cpu: 654.5 s" + nl + eight) == 654.5
    assert league_report.summary_seconds("no throughput") == 0.0


def test_progress_shows_budget_randomization_per_deck(tmp_path):
    root = tmp_path / "league"
    root.mkdir()
    (root / "league.json").write_text(json.dumps({"holdout": {"kind": "runs", "runs": []}, "budget_random": {
        "on": ["IzzetProwess.dck", "Yawgmoth.dck"],
        "settings": {"IzzetProwess.dck": {"full_budget_p": 0.25, "reduced_budget_fraction": 0.25}}}}))
    lg = league.init(root)
    for g in ("gen3", "gen4"):
        lg.state["generations"][g] = {"status": "rejected", "parent": None}
        lg.gen_dir(g).mkdir(parents=True, exist_ok=True)
    lg.gen_dir("gen3").joinpath("benchmark.json").write_text(json.dumps({"deck_cells": {
        "IzzetProwess.dck": {"matches": 30, "score": 0.55, "finished": True},
        "AzoriousControl.dck": {"matches": 30, "score": 0.6, "finished": True}}}))
    lg.gen_dir("gen4").joinpath("benchmark.json").write_text(json.dumps({"deck_cells": {
        "IzzetProwess.dck": {"matches": 30, "score": 0.5, "finished": True},
        "AzoriousControl.dck": {"matches": 12, "score": 0.9, "finished": False}}}))
    lg.save()
    league_report.write(root, tmp_path / "runs")
    md = (root / "progress.md").read_text(encoding="utf-8")
    assert "## Budget randomization per deck" in md and "reference only" in md and "consecutive" not in md
    assert "| IzzetProwess.dck | on | 0.25 / 0.25 | gen4 50.0% (30 matches) |" in md
    assert "| AzoriousControl.dck | off | - | gen3 60.0% (30 matches) |" in md  # unfinished gen4 cell skipped
    assert "| Yawgmoth.dck | on (p / f not set" in md and "| RakdosMidrange.dck | off | - | - |" in md
