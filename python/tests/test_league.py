"""League skeleton: registry, run plan, promotion, alarms and rollback on fake results."""
import json
from pathlib import Path

import numpy as np
import pytest

from magicdosa import league


def _files(tmp_path, tag):
    pt, onnx = tmp_path / f"{tag}.pt", tmp_path / f"{tag}.onnx"
    pt.write_bytes(tag.encode() + b"-pt")
    onnx.write_bytes(tag.encode() + b"-onnx")
    return str(pt), str(onnx)


@pytest.fixture
def lg(tmp_path):
    root = tmp_path / "league"
    lg = league.init(root)
    pt, onnx = _files(tmp_path, "gen3")
    league.register(lg, "gen3", pt, onnx, "abc123", data="selfplay b0021-b0040", seeds="2,021,000+", bootstrap=True)
    pt, onnx = _files(tmp_path, "gen4")
    league.register(lg, "gen4", pt, onnx, "def456")
    return lg


def test_register_keeps_files_and_metadata(lg):
    d = lg.gen_dir("gen4")
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    assert (d / "model.pt").read_bytes() == b"gen4-pt" and meta["parent"] == "gen3" and meta["build"] == "def456"
    assert len(meta["onnx"]["sha256"]) == 64
    assert lg.state["champion"] == "gen3" and lg.state["generations"]["gen4"]["status"] == "candidate"
    again = league.League(lg.root)  # state survives a reload
    assert again.state["champion"] == "gen3" and [e["event"] for e in again.state["events"]] == \
        ["registered", "bootstrap", "registered"]
    with pytest.raises(SystemExit):
        league.register(again, "gen4", str(d / "model.pt"), str(d / "model.onnx"), "x")


def test_plan_has_promotion_and_twelve_cells_with_fixed_fresh_seeds(lg, tmp_path):
    p = league.plan(lg, "gen4", tmp_path / "runs")
    assert p[0]["kind"].endswith("promotion-sprt.json") and "cell" not in p[0]
    assert json.loads(Path(p[0]["kind"]).read_text())["p0"] == 0.45
    cells = [x["cell"] for x in p[1:]]
    assert len(cells) == 12 and "champion/net-sample" in cells and "forge-ai/search" in cells
    assert not any("gen0" in " ".join(x["props"]) for x in p)
    seeds = [x["seed"] for x in p]
    assert seeds == sorted(set(seeds)) and seeds[0] == 9_000_000 and seeds[1] - seeds[0] == 1000
    assert [x["seed"] for x in league.plan(league.League(lg.root), "gen4", tmp_path / "runs")] == seeds  # remembered
    champ = [x for x in p if x.get("cell") == "champion/value-greedy"][0]["props"]
    assert any(s.startswith("-Dmagicdosa.sideA.magicdosa.search.leafModel=") and "gen3" in s for s in champ)
    assert "-Dmagicdosa.sideB.magicdosa.search.algorithm=ucb1" in champ
    rnd = [x for x in p if x.get("cell") == "random/net-sample"][0]["props"]
    assert "-Dmagicdosa.agentPolicyA=random" in rnd and "-Dmagicdosa.sideB.magicdosa.network.temperature=1" in rnd


def _alarms(lg, triggered=()):
    (lg.gen_dir("gen4") / "alarms.json").write_text(json.dumps({"triggered": list(triggered)}), encoding="utf-8")


def test_promote_replaces_champion_when_sprt_accepts_h1(lg):
    _alarms(lg)
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)  # 67%
    assert d["outcome"] == "promoted" and d["decided_by"] == "sprt" and lg.state["champion"] == "gen4"
    assert lg.state["generations"]["gen3"]["status"] == "retired"
    assert json.loads((lg.gen_dir("gen4") / "promotion.json").read_text(encoding="utf-8"))["outcome"] == "promoted"


def test_promote_rejects_and_keeps_champion(lg):
    _alarms(lg)
    d = league.promote(lg, "gen4", [(0, 2), (2, 0), (2, 1)] * 170)  # 33%
    assert d["outcome"] == "rejected" and d["decided_by"] == "sprt" and lg.state["champion"] == "gen3"
    assert (lg.gen_dir("gen4") / "model.pt").exists()  # rejected generations stay registered


def test_promote_cap_decision_passes_equal_strength(lg):
    _alarms(lg)
    d = league.promote(lg, "gen4", [(0, 2), (2, 0)] * 400)  # 50% to the 800-game cap
    assert d["outcome"] == "promoted" and d["decided_by"] == "cap" and "cap decision at 800 games" in d["reason"]


def test_promote_settings_come_from_league_json(lg):
    _alarms(lg)
    lg.config["promotion"]["cap_score"] = 0.55
    d = league.promote(lg, "gen4", [(0, 2), (2, 0)] * 400)
    assert d["outcome"] == "rejected" and d["decided_by"] == "cap" and d["settings"]["cap_score"] == 0.55


def test_promote_waits_for_a_finished_run(lg):
    _alarms(lg)
    assert league.promote(lg, "gen4", [(0, 2), (2, 0)] * 5)["outcome"] == "not decided"
    assert lg.state["generations"]["gen4"]["status"] == "candidate"


def test_alarm_holds_promotion_until_accepted(lg):
    _alarms(lg, ["policy entropy, decision type 1: 0.1 < 0.5 x reference 0.9"])
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "held" and lg.state["champion"] == "gen3"
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100, accept_alarms="entropy drop is the pass bias fix")
    assert d["outcome"] == "promoted" and d["alarms_accepted"]


def test_missing_alarms_holds(lg):
    assert league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)["outcome"] == "held"


def test_rollback_to_previous_champion(lg):
    _alarms(lg)
    league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert league.rollback(lg, None, "gen4 loses to Forge AI") == "gen3"
    assert lg.state["generations"]["gen4"]["status"] == "rolled back"
    with pytest.raises(SystemExit):
        league.rollback(lg, "gen3", "again")


def test_policy_stats_and_alarm_thresholds():
    mask = np.array([[1, 1, 0], [1, 1, 1], [1, 0, 0]] * 40, bool)
    dtype = np.array([1, 1, 2] * 40)
    ref = np.where(mask, 1.0, 0) / mask.sum(-1, keepdims=True)
    new = np.where(mask, [0.98, 0.01, 0.01], 0)
    new = new / new.sum(-1, keepdims=True)
    st = league.policy_stats(new, ref, mask, dtype)
    assert list(st) == ["1"]  # type 2 rows have one candidate
    assert st["1"]["rows"] == 80 and st["1"]["entropy_ref"] == pytest.approx(np.mean([np.log(2), np.log(3)]))
    al = league.check_alarms(league.DEFAULT_CONFIG, st, None, None)
    assert any("entropy" in a for a in al) and any("KL" in a for a in al)
    assert league.check_alarms(league.DEFAULT_CONFIG, league.policy_stats(ref, ref, mask, dtype), None, None) == []


def test_benchmark_alarms_matchup_drop_and_behaviour():
    def bench(score, pass_share):
        return {"cells": {"random/search": {"matches": 40, "score": score,
                                            "behaviour": {"④ pass share": pass_share, "⑤ mean turns": 17.0}}}}
    al = league.check_alarms(league.DEFAULT_CONFIG, None, bench(0.60, 60.0), bench(0.75, 46.0))
    assert len(al) == 2 and "match score 60.0%" in al[0] and "④ pass share" in al[1]
    assert league.check_alarms(league.DEFAULT_CONFIG, None, bench(0.70, 50.0), bench(0.75, 46.0)) == []


def test_behaviour_rows_parse_metrics_table():
    md = ("| matchup | mode | games | win % | ④ pass share | ⑤ mean turns |\n| --- | --- | ---: | ---: | ---: | ---: |\n"
          "| all | search | 956 | 50.0 | 46.1% (15824/34340) | 17.5 |\n")
    assert league.behaviour_rows(md)["all|search"] == {"games": 956, "win %": 50.0, "④ pass share": 46.1,
                                                       "⑤ mean turns": 17.5}


def _chunk(root, first, matches):
    d = root / f"c{first}"
    d.mkdir(parents=True)
    (root / f"c{first}.range").write_text(f"{first} {len(matches)}\n")
    lines = [f"match lb-{first + i}: a in seat 0; games won a {x}, b {y}" for i, (x, y) in enumerate(matches)]
    (d / "summary.txt").write_text("\n".join(lines) + "\n")


def test_bench_summary_and_alarms_end_to_end(lg, tmp_path):
    runs, metrics = tmp_path / "runs", tmp_path / "metrics"
    metrics.mkdir()
    for p in league.plan(lg, "gen4", runs):
        _chunk(Path(p["dir"]), 0, [(0, 2), (1, 2), (2, 0)])
    (metrics / "league-gen4-bench-random-search.md").write_text(
        "| matchup | mode | games | ④ pass share |\n| --- | --- | ---: | ---: |\n| all | search | 8 | 40.0% (4/10) |\n",
        encoding="utf-8")
    b = league.bench_summary(lg, "gen4", runs, metrics)
    c = b["cells"]["random/search"]
    assert c["matches"] == 3 and c["score"] == pytest.approx(2 / 3) and c["behaviour"]["④ pass share"] == 40.0
    out = league.alarms(lg, "gen4", use_policy=False)
    assert out["triggered"] == [] and any("champion has no benchmark" in n for n in out["notes"])
    results, _ = league.run_results(lg, runs / "league-gen4-promote")
    assert results == [(0, 2), (1, 2), (2, 0)]


def test_alarms_with_policy_fn_on_holdout(lg, tmp_path, table):
    (lg.root / "holdout.txt").write_text(str(Path(__file__).parent / "data" / "sample-shard.arrow") + "\n")
    calls = []

    def fake(ck, tables):
        calls.append(Path(ck).parent.name)
        n = sum(t.num_rows for t in tables)
        mask = np.ones((n, 3), bool)
        p = np.full((n, 3), 1 / 3) if "gen3" in str(ck) else np.tile([0.9, 0.05, 0.05], (n, 1))
        return p, mask, np.ones(n, int)

    lg.config["alarms"]["min_rows"] = 1  # the sample shard has few rows
    out = league.alarms(lg, "gen4", policy_fn=fake)
    assert calls == ["gen4", "gen3"] and len(out["triggered"]) == 2


def test_policy_outputs_runs_a_checkpoint(tmp_path, table, config):
    torch = pytest.importorskip("torch")
    from dataclasses import asdict
    from magicdosa import versions
    from magicdosa.model import PlayNet
    ck = tmp_path / "m.pt"
    torch.save({"config": asdict(config), "state": PlayNet(config).state_dict(),
                "model_version": versions.MODEL_VERSION}, ck)
    p, mask, dtype = league.policy_outputs(ck, [table])
    assert p.shape == mask.shape and len(dtype) == table.num_rows
    assert np.allclose(np.where(mask, p, 0).sum(-1)[mask.sum(-1) > 0], 1, atol=1e-4)
