"""What the searches of a run actually spent, per game, by matchup and setting (2026-12-17 user request:
"예산은 실제로 얼마나 썼는지 측정 및 통계가 필요하겠다 / 시간 측정은 불완전하잖아").

Reads the shards of one or more runs (one row per decision step; a search's columns sit on its step-0 row) and
reports, per (run, side, matchup) and per seat-game (one seat's searches in one game: a self-play game counts twice,
once per side):

- searches per game; simulations started per game, and their ratio to the budget asked for; carried root visits;
- tree decisions (backed-up simulations x mean tree depth, or the recorded count when the shard has it);
- playout decisions (the turn playout's requests answered by the policy head), leaf evaluations and the search
  thread's CPU time, when the shard has them (shard schema 21 and later; older runs print "n/a");
- deals (belief samples);
- per search: median, 90th percentile and maximum of simulations, tree and playout decisions, CPU ms.

A "side" is the shard directory's agent (shards-x1-A / shards-x1-B: HeadToHead's sides A and B), so a run whose
sides had different settings (capcheck: A capped, B uncapped) is compared within the same games. The matchup comes
from the run's h2h schedule (``match deck0 deck1 ...``: deck0 sits in seat 0), when given; the row's seat picks its
own deck, so a row reads "Yawgmoth (me) vs Rakdos".

Usage::

    python -m magicdosa.budget_stats capcheck=E:/runs/capcheck@E:/runs/sched-capcheck.txt special-A=E:/runs/A@...
    python -m magicdosa.budget_stats ... --by side,matchup --json out.json

Measurement only: nothing here feeds a decision or a training target.
"""

from __future__ import annotations

import argparse
import json
import math
import re
from collections import defaultdict
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Tuple

import pyarrow.ipc as ipc

# Recorded per search from shard schema 21 (protocol 56 provisional, Diagnostics.search_cost); -1 / NaN where not recorded.
OPTIONAL = ("search_tree_decisions", "search_playout_decisions", "search_leaf_evaluations", "search_network_runs",
            "search_cpu_ms")
BASE = ("game_id", "seat", "step", "search_ran", "search_simulations", "search_budget", "search_failed_sims",
        "search_depth_mean", "search_deals_n", "search_inherited_visits", "search_nodes")

MATCH_RE = re.compile(r"-(\d+)-g(\d+)$")


def read_schedule(path: Optional[str]) -> Dict[int, Tuple[str, str]]:
    if not path:
        return {}
    out = {}
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        f = line.split()
        if len(f) >= 3 and f[0].isdigit():
            out[int(f[0])] = (f[1].removesuffix(".dck"), f[2].removesuffix(".dck"))
    return out


def side_of(path: Path) -> str:
    for part in reversed(path.parts):
        m = re.fullmatch(r"shards-x\d+-(\w+)", part)
        if m:
            return m.group(1)
    return "?"


def searches(run: str, root: str, schedule: Dict[int, Tuple[str, str]]) -> Iterable[dict]:
    """One dict per search (step-0 rows where a search ran) of every shard under root."""
    for f in sorted(Path(root).rglob("*.arrow")):
        try:
            t = ipc.open_file(str(f)).read_all()
        except Exception as e:  # a shard still being written
            print(f"skip {f}: {e}")
            continue
        cols = [c for c in BASE + OPTIONAL if c in t.column_names]
        d = t.select(cols).to_pydict()
        side = side_of(f)
        for i in range(t.num_rows):
            game = d["game_id"][i]
            m = MATCH_RE.search(game)
            match = int(m.group(1)) if m else -1
            decks = schedule.get(match)
            seat = d["seat"][i]
            matchup = f"{decks[seat]} vs {decks[1 - seat]}" if decks else "?"
            row = {"run": run, "side": side, "matchup": matchup, "game": f"{run}/{side}/{game}"}
            if not d["search_ran"][i] or d["step"][i] != 0:
                yield {**row, "search": False}
                continue
            sims = d["search_simulations"][i]
            backed = sims - d["search_failed_sims"][i]
            row.update(search=True, sims=sims, budget=d["search_budget"][i], inherited=d["search_inherited_visits"][i],
                       deals=d["search_deals_n"][i], nodes=d["search_nodes"][i])
            rec = recorded(d, "search_tree_decisions", i)
            row["tree"] = rec if rec is not None else backed * d["search_depth_mean"][i]
            for c, k in (("search_playout_decisions", "playout"), ("search_leaf_evaluations", "leaf"),
                         ("search_network_runs", "net_runs"), ("search_cpu_ms", "cpu_ms")):
                row[k] = recorded(d, c, i)
            yield row


def recorded(d: dict, column: str, i: int):
    """The row's value of an optional column, None where the shard lacks it or did not record it (-1, NaN)."""
    if column not in d:
        return None
    v = d[column][i]
    return None if v is None or v == -1 or (isinstance(v, float) and math.isnan(v)) else v


def pct(xs: List[float], q: float) -> float:
    if not xs:
        return float("nan")
    s = sorted(xs)
    return s[min(len(s) - 1, max(0, math.ceil(q * len(s)) - 1))]


def summarize(rows: List[dict], keys: List[str]) -> List[dict]:
    groups: Dict[tuple, List[dict]] = defaultdict(list)
    for r in rows:
        groups[tuple(r[k] for k in keys)].append(r)
    out = []
    for key, rs in sorted(groups.items()):
        games = {r["game"] for r in rs}
        s = [r for r in rs if r["search"]]
        n = len(games)
        res = dict(zip(keys, key))
        res.update(games=n, searches_per_game=len(s) / n if n else float("nan"))
        for k in ("sims", "tree", "playout", "leaf", "net_runs", "deals", "cpu_ms", "inherited"):
            vals = [r[k] for r in s if r.get(k) is not None]
            have = len(vals) == len(s) and s
            res[f"{k}_per_game"] = sum(vals) / n if have else None
            if k in ("sims", "tree", "playout", "cpu_ms"):
                res[f"{k}_search"] = [pct(vals, .5), pct(vals, .9), max(vals)] if have else None
        budget = sum(r["budget"] for r in s)
        res["sims_over_budget"] = sum(r["sims"] for r in s) / budget if budget else None
        res["sims_plus_carried_over_budget"] = sum(r["sims"] + r["inherited"] for r in s) / budget if budget else None
        res["sims_per_search"] = sum(r["sims"] for r in s) / len(s) if s else None
        out.append(res)
    return out


def fmt(v, nd=0) -> str:
    if v is None:
        return "n/a"
    if isinstance(v, list):
        return "/".join(fmt(x, nd) for x in v)
    return f"{v:,.{nd}f}"


def table(stats: List[dict], keys: List[str]) -> str:
    head = keys + ["seat-games", "searches/sg", "sims/sg", "sims/budget (+carried)", "sims/search", "tree dec/sg",
                   "playout dec/sg", "leaf evals/sg", "net runs/sg", "deals/sg", "CPU s/sg",
                   "per search sims p50/p90/max", "tree p50/p90/max", "playout p50/p90/max", "CPU ms p50/p90/max"]
    lines = ["| " + " | ".join(head) + " |", "|" + "---|" * len(head)]
    for s in stats:
        cpu = None if s["cpu_ms_per_game"] is None else s["cpu_ms_per_game"] / 1000
        ratio = "n/a" if s["sims_over_budget"] is None else f"{s['sims_over_budget']:.2f} ({s['sims_plus_carried_over_budget']:.2f})"
        lines.append("| " + " | ".join([str(s[k]) for k in keys] + [
            str(s["games"]), fmt(s["searches_per_game"], 1), fmt(s["sims_per_game"]), ratio, fmt(s["sims_per_search"], 1),
            fmt(s["tree_per_game"]), fmt(s["playout_per_game"]), fmt(s["leaf_per_game"]), fmt(s["net_runs_per_game"]),
            fmt(s["deals_per_game"]),
            fmt(cpu, 1), fmt(s["sims_search"]), fmt(s["tree_search"]), fmt(s["playout_search"]), fmt(s["cpu_ms_search"])]) + " |")
    return "\n".join(lines)


def main(argv=None) -> None:
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    p.add_argument("runs", nargs="+", help="label=shard_dir[@schedule.txt]")
    p.add_argument("--by", default="run,side,matchup", help="grouping keys among run, side, matchup")
    p.add_argument("--json", help="also write the statistics here")
    a = p.parse_args(argv)
    rows: List[dict] = []
    for spec in a.runs:
        label, _, rest = spec.partition("=")
        root, _, sched = rest.partition("@")
        rows.extend(searches(label, root, read_schedule(sched or None)))
    keys = [k for k in a.by.split(",") if k]
    stats = summarize(rows, keys)
    print(table(stats, keys))
    if len(keys) > 1:
        print()
        print(table(summarize(rows, keys[:-1]), keys[:-1]))
    if a.json:
        Path(a.json).write_text(json.dumps(stats, indent=1, ensure_ascii=False), encoding="utf-8")


if __name__ == "__main__":
    main()
