import math

import pyarrow as pa
import pyarrow.ipc as ipc

from magicdosa import budget_stats


def _shard(path, rows):
    cols = {k: [r[k] for r in rows] for k in rows[0]}
    t = pa.table(cols)
    with ipc.new_file(str(path), t.schema) as w:
        w.write_table(t)


def _row(step=0, ran=True, sims=10, budget=12, depth=2.0, inherited=2, cost=None):
    r = {"game_id": "x-3-g1", "seat": 1, "step": step, "search_ran": ran, "search_simulations": sims,
         "search_budget": budget, "search_failed_sims": 0, "search_depth_mean": depth, "search_deals_n": sims,
         "search_inherited_visits": inherited, "search_nodes": sims + 1}
    if cost is not None:
        tree, playout, cpu = cost
        r.update(search_tree_decisions=tree, search_playout_decisions=playout, search_leaf_evaluations=-1 if tree < 0 else sims,
                 search_network_runs=-1 if tree < 0 else 5, search_cpu_ms=float("nan") if tree < 0 else cpu)
    return r


def test_old_shards_estimate_tree_decisions(tmp_path):
    d = tmp_path / "shards-x1-B"
    d.mkdir()
    _shard(d / "x-3-g1.arrow", [_row(), _row(step=1), _row(ran=False, sims=0, budget=0, depth=float("nan"), inherited=0)])
    sched = tmp_path / "s.txt"
    sched.write_text("3 IzzetProwess.dck Yawgmoth.dck\n", encoding="utf-8")
    rows = list(budget_stats.searches("r", str(tmp_path), budget_stats.read_schedule(str(sched))))
    s = budget_stats.summarize(rows, ["run", "side", "matchup"])
    assert len(s) == 1
    s = s[0]
    assert (s["side"], s["matchup"], s["games"]) == ("B", "Yawgmoth vs IzzetProwess", 1)
    assert s["searches_per_game"] == 1
    assert s["tree_per_game"] == 20  # 10 backed-up simulations x depth 2
    assert s["playout_per_game"] is None and s["cpu_ms_per_game"] is None
    assert math.isclose(s["sims_over_budget"], 10 / 12) and s["sims_plus_carried_over_budget"] == 1


def test_recorded_costs_are_used(tmp_path):
    d = tmp_path / "shards-x1-A"
    d.mkdir()
    _shard(d / "x-3-g1.arrow", [_row(cost=(17, 40, 12.5)), _row(sims=20, budget=24, cost=(30, 60, 7.5)),
                                _row(step=1, cost=(-1, -1, 0.0))])
    s = budget_stats.summarize(list(budget_stats.searches("r", str(tmp_path), {})), ["run"])[0]
    assert s["tree_per_game"] == 47 and s["playout_per_game"] == 100 and s["cpu_ms_per_game"] == 20
    assert s["playout_search"] == [40, 60, 60]
    assert s["net_runs_per_game"] == 10
    assert "| r |" in budget_stats.table([s], ["run"])
