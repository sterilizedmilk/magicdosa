"""Search health of a self-play run, from its shard columns (user decision 2026-12-03 item 5, after the depth-1
search defect: the tree had been one level deep on build 7499ef0 and nothing in the loop showed it).

Rows: the model's own decisions (decider MODEL). A search attempt is a row whose search ran (search_status
COMPLETED or REDUCED_BUDGET) or was lost on the way (skip reasons SEARCH_FAILED, SHADOW_STOPPED,
SHADOW_RECOVERY_FAILED); skips by design (one candidate, value-network pregame decisions, stack not copyable, no
anchor, ...) are not attempts.

| metric | definition |
| --- | --- |
| depth1_share | searched rows whose deepest node is at depth 1 or less (search_depth_max, shard schema 9) |
| depth_mean | mean of search_depth_mean over searched rows (schema 9) |
| nodes_mean | mean search_nodes over searched rows |
| nodes_per_depth | nodes_mean / depth_mean: the visits a depth level gets on average (schema 9) |
| failure_rate | SEARCH_FAILED / attempts |
| shadow_error_rate | SHADOW_STOPPED / attempts (the hang safeguard or a shadow error stopped the shadow) |
| shadow_recovery_failed_rate | SHADOW_RECOVERY_FAILED / attempts (fingerprint mismatch the recovery could not fix) |
| skipped_by_reason | every skip reason's rows / the model's rows |

Shards before schema 9 have no depth columns: the depth metrics are None and the depth alarm is reported as not
measured. Alarms against the baseline (the first measurement on the fixed build, kept in league state): depth1_share
more than `depth1_points` (10) points above it, or a search-failed / recovery-failed rate above `rate_ratio` (2) x
its baseline value (and above `rate_floor`, so that a baseline of 0 does not make one occurrence an alarm).

Shadow stops (user decision 2026-12-04, replacing the 2x-baseline rule for them): every stop is listed one by one
(`shadow_stops`: game, seat, first decision, decisions skipped, the shard's `shadow_error` line from agent-core's
full shadow-error logging; the full stack is in the unit's agent-core log), and each stays an open defect until a
person records its cause (the list file `<league root>/shadow-stop-causes.tsv`, kept by the shadow fix session;
`league shadow-cause` appends to it). The report counts the games stopped per cause. The loop stops only if the
stops of unknown cause exceed `shadow_unknown_share` (1%) of the generation's games, or if one cause (the error line
with its numbers blanked) repeats in `shadow_same_cause_games` (3) or more games. The rows after a stop stay skipped
searches (SHADOW_STOPPED), left out of the policy targets as before.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Dict, List, Optional

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc

DECIDER_MODEL = 1
STATUS_COMPLETED, STATUS_REDUCED_BUDGET = 1, 4
SKIP_REASONS = {1: "shadow recovery failed", 2: "policy confident", 3: "not available", 4: "single candidate",
                5: "search failed", 6: "shadow stopped", 7: "value network", 8: "stack not copyable", 9: "no anchor"}
SKIP_RECOVERY_FAILED, SKIP_SEARCH_FAILED, SKIP_SHADOW_STOPPED = 1, 5, 6
LOST = (SKIP_RECOVERY_FAILED, SKIP_SEARCH_FAILED, SKIP_SHADOW_STOPPED)
COLUMNS = ("decider", "search_status", "search_skip_reason", "search_nodes", "search_depth_mean", "search_depth_max")
RATES = ("failure_rate", "shadow_recovery_failed_rate")   # baseline rule; shadow stops have their own (12-04)
DEFAULTS = {"depth1_points": 10.0, "rate_ratio": 2.0, "rate_floor": 0.001,
            "shadow_unknown_share": 0.01, "shadow_same_cause_games": 3}
NO_CAUSE_LINE = "(no shadow_error line in the shard: a build before the full shadow-error logging)"


def _read(path: Path) -> Optional[Dict[str, object]]:
    """The needed columns of one shard, plus its game, seat and shadow stops; None for an unreadable one (empty, cut
    off), counted apart."""
    try:
        with open(str(path), "rb") as f:          # read fully: a memory map keeps the file locked on Windows
            t = ipc.open_file(pa.BufferReader(f.read())).read_all()
    except (OSError, pa.ArrowInvalid):
        return None
    out: Dict[str, object] = {c: t.column(c).to_numpy(zero_copy_only=False) for c in COLUMNS if c in t.column_names}
    meta = {k.decode(): v.decode() for k, v in (t.schema.metadata or {}).items()}
    game = str(t.column("game_id")[0]) if "game_id" in t.column_names and t.num_rows else path.stem
    seat = int(t.column("seat")[0].as_py()) if "seat" in t.column_names and t.num_rows else -1
    out["_game"] = game
    out["_stops"] = _stops(out, t, path, game, seat, meta.get("shadow_error"))
    return out


def _stops(cols: Dict, t: pa.Table, path: Path, game: str, seat: int, line: Optional[str]) -> List[Dict]:
    """The shadow stops of one shard (one game, one seat): runs of SHADOW_STOPPED rows in decision order (a stopped
    shadow restarted once and stopped again is two stops)."""
    if "search_skip_reason" not in cols or not t.num_rows:
        return []
    skip = cols["search_skip_reason"]
    dec = t.column("decision_id").to_numpy() if "decision_id" in t.column_names else np.arange(len(skip))
    order = np.argsort(dec, kind="stable")
    stopped = skip[order] == SKIP_SHADOW_STOPPED
    out, k = [], 0
    while k < len(order):
        if not stopped[k]:
            k += 1
            continue
        j = k
        while j + 1 < len(order) and stopped[j + 1]:
            j += 1
        out.append({"game": game, "seat": seat, "shard": str(path), "first_decision": int(dec[order[k]]),
                    "decisions_skipped": j - k + 1, "line": line if line else NO_CAUSE_LINE})
        k = j + 1
    return out


def columns(run_dir: str | Path) -> Dict[str, object]:
    """The needed columns of every shard under run_dir (depth columns only when every shard has them), the games and
    the shadow stops."""
    read = [_read(p) for p in sorted(Path(run_dir).rglob("*.arrow"))]
    parts = [p for p in read if p is not None]
    out: Dict[str, object] = {"unreadable": np.asarray(len(read) - len(parts))}
    for c in COLUMNS:
        if parts and all(c in p for p in parts):
            out[c] = np.concatenate([p[c] for p in parts])
    out["shards"] = np.asarray(len(parts))
    out["games"] = len({p["_game"] for p in parts})
    out["stops"] = [s for p in parts for s in p["_stops"]]
    return out


def cause_key(line: str) -> str:
    """A shadow error line with what differs from game to game blanked: the real decision, ids, numbers."""
    import re
    body = line.split(" | ", 1)[1] if line.startswith("realDecision=") and " | " in line else line
    return re.sub(r"\d+", "#", body)[:300]


def classify_stops(stops: List[Dict], known: Optional[List[Dict]] = None) -> List[Dict]:
    """Each stop with its status: "known: <cause>" when a recorded cause's `match` is in its line, else "open"."""
    out = []
    for s in stops:
        hit = next((k for k in (known or []) if k["match"] and k["match"] in s["line"]), None)
        out.append({**s, "status": f"known: {hit['cause']}" if hit else "open", "cause_key": cause_key(s["line"])})
    return out


def by_cause(stops: List[Dict]) -> Dict[str, Dict]:
    """Stops grouped by cause: games, stops and status (the report's per-cause table)."""
    out: Dict[str, Dict] = {}
    for s in stops:
        c = out.setdefault(s["cause_key"], {"games": set(), "stops": 0, "status": s["status"]})
        c["games"].add(s["game"])
        c["stops"] += 1
    return {k: {**v, "games": len(v["games"])} for k, v in sorted(out.items(), key=lambda kv: -len(kv[1]["games"]))}


def stop_alarms(m: Dict, cfg: Optional[Dict] = None) -> List[str]:
    """The loop-stopping shadow-stop alarms (12-04): unknown-cause stops above 1% of the games, or one cause in 3+
    games (the stops without a cause line are left out of the repeat count: they share no cause)."""
    c = {**DEFAULTS, **(cfg or {})}
    stops, games = m.get("shadow_stops", []), m.get("games", 0)
    out = []
    unknown = [s for s in stops if s["status"] == "open"]
    if games and len(unknown) > c["shadow_unknown_share"] * games:
        out.append(f"shadow stops of unknown cause: {len(unknown)} in {games} games "
                   f"(more than {100 * c['shadow_unknown_share']:g}%)")
    by_cause: Dict[str, set] = {}
    for s in stops:
        if s["line"] != NO_CAUSE_LINE:
            by_cause.setdefault(s["cause_key"], set()).add(s["game"])
    for key, g in sorted(by_cause.items()):
        if len(g) >= c["shadow_same_cause_games"]:
            out.append(f"shadow stops with the same cause in {len(g)} games: {key[:160]}")
    return out


def measure(cols: Dict[str, object], known: Optional[List[Dict]] = None) -> Dict:
    n_shards = int(cols.get("shards", 0))
    bad = int(cols.get("unreadable", 0))
    if "decider" not in cols:
        return {"shards": n_shards, "unreadable_shards": bad, "model_rows": 0, "attempts": 0, "searched": 0,
                "skipped_by_reason": {}, "games": int(cols.get("games", 0)),
                "shadow_stops": classify_stops(cols.get("stops", []), known)}
    model = cols["decider"] == DECIDER_MODEL
    status = cols["search_status"][model]
    skip = cols["search_skip_reason"][model]
    searched = np.isin(status, (STATUS_COMPLETED, STATUS_REDUCED_BUDGET))
    lost = {r: int((skip == r).sum()) for r in LOST}
    attempts = int(searched.sum()) + sum(lost.values())

    def rate(k: int) -> Optional[float]:
        return lost[k] / attempts if attempts else None

    out = {"shards": n_shards, "unreadable_shards": bad, "model_rows": int(model.sum()), "attempts": attempts, "searched": int(searched.sum()),
           "failure_rate": rate(SKIP_SEARCH_FAILED), "shadow_error_rate": rate(SKIP_SHADOW_STOPPED),
           "shadow_recovery_failed_rate": rate(SKIP_RECOVERY_FAILED),
           "skipped_by_reason": {SKIP_REASONS.get(int(r), str(int(r))): int(c) / int(model.sum())
                                 for r, c in zip(*np.unique(skip[skip != 0], return_counts=True))},
           "nodes_mean": float(cols["search_nodes"][model][searched].mean()) if searched.any() else None,
           "depth1_share": None, "depth_mean": None, "nodes_per_depth": None,
           "not_measured": [], "games": int(cols.get("games", 0)),
           "shadow_stops": classify_stops(cols.get("stops", []), known)}
    if "search_depth_max" in cols and "search_depth_mean" in cols and searched.any():
        dmax = cols["search_depth_max"][model][searched]
        dmean = cols["search_depth_mean"][model][searched].astype(np.float64)
        out["depth1_share"] = float((dmax <= 1).mean())
        out["depth_mean"] = float(dmean.mean())
        out["nodes_per_depth"] = out["nodes_mean"] / out["depth_mean"] if out["depth_mean"] else None
    elif searched.any():   # never a silent pass: the depth-1 alarm cannot be checked without the depth columns
        out["not_measured"] = ["depth (no search_depth_max / search_depth_mean columns: shard schema before 9)"]
    return out


def notes(m: Dict, baseline: Optional[Dict] = None) -> List[str]:
    """What a check could not cover, said out loud: metrics not measured here or in the baseline."""
    out = [f"not measured: {x}" for x in m.get("not_measured", [])]
    if baseline is not None and m.get("depth1_share") is not None and baseline.get("depth1_share") is None:
        out.append("not measured: depth-1 alarm (the baseline has no depth columns; rebaseline on a schema 9 build)")
    return out


def measure_run(run_dir: str | Path, known: Optional[List[Dict]] = None) -> Dict:
    return {"run": str(run_dir), **measure(columns(run_dir), known)}


def check(m: Dict, baseline: Optional[Dict], cfg: Optional[Dict] = None) -> List[str]:
    """Alarms of a measurement: the shadow-stop rule always (12-04), the baseline rules when there is a baseline."""
    c = {**DEFAULTS, **(cfg or {})}
    out = stop_alarms(m, c)
    if not baseline:
        return out
    d, b = m.get("depth1_share"), baseline.get("depth1_share")
    if d is not None and b is not None and 100 * (d - b) > c["depth1_points"]:
        out.append(f"search depth-1 share {100 * d:.1f}% vs baseline {100 * b:.1f}% "
                   f"(more than {c['depth1_points']:g} points above)")
    for k in RATES:
        v, bv = m.get(k), baseline.get(k)
        if v is not None and bv is not None and v > c["rate_ratio"] * bv and v > c["rate_floor"]:
            out.append(f"search {k.replace('_', ' ')} {100 * v:.2f}% vs baseline {100 * bv:.2f}% "
                       f"(more than {c['rate_ratio']:g}x)")
    return out


def _pct(v: Optional[float], digits: int = 1) -> str:
    return "not measured" if v is None else f"{100 * v:.{digits}f}%"


def _num(v: Optional[float]) -> str:
    return "not measured" if v is None else f"{v:.2f}"


def markdown(rows: Dict[str, Dict], baseline: Optional[Dict]) -> str:
    """The search-health table of the generation report (league_report)."""
    lines = ["## Search health", "",
             "Self-play shards of each generation (magicdosa/search_health.py). Depth from shard schema 9; "
             "rates over search attempts; skips over the model's decisions."
             + (f" Baseline: {baseline.get('generation')} (alarms: depth-1 share +10 points, rates 2x)."
                if baseline else " No baseline yet."), "",
             "| generation | attempts | depth-1 share | mean depth | nodes | nodes / depth | search failed | "
             "shadow stopped | recovery failed | skipped by reason |",
             "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |"]
    stop_lines = []
    for g, m in rows.items():
        for s in m.get("shadow_stops", []):
            stop_lines.append(f"| {g} | {s['game']} | {s['seat']} | {s['first_decision']} | {s['decisions_skipped']} | "
                              f"{s['status']} | {s['line'][:200].replace('|', '/')} |")
    for g, m in rows.items():
        skips = ", ".join(f"{k} {_pct(v)}" for k, v in sorted(m.get("skipped_by_reason", {}).items(),
                                                              key=lambda kv: -kv[1])) or "-"
        lines.append(f"| {g} | {m.get('attempts', 0)} | {_pct(m.get('depth1_share'))} | {_num(m.get('depth_mean'))} | "
                     f"{_num(m.get('nodes_mean'))} | {_num(m.get('nodes_per_depth'))} | "
                     f"{_pct(m.get('failure_rate'), 2)} | {_pct(m.get('shadow_error_rate'), 2)} | "
                     f"{_pct(m.get('shadow_recovery_failed_rate'), 2)} | {skips} |")
    lines += ["", "### Shadow stops", "",
              "Every stop, one by one (12-04): open until its cause is recorded (`league shadow-cause`). The full "
              "stack is in the unit's agent-core log (`shadow error game=<game>`). The loop stops on unknown-cause "
              "stops above 1% of the games or one cause in 3+ games.", ""]
    if stop_lines:
        lines += ["| generation | game | seat | first decision | decisions skipped | status | shadow_error line |",
                  "| --- | --- | ---: | ---: | ---: | --- | --- |"] + stop_lines
        lines += ["", "Games stopped per cause (the error line with numbers blanked):", "",
                  "| generation | cause | games | stops | status |", "| --- | --- | ---: | ---: | --- |"]
        for g, m in rows.items():
            for key, c in by_cause(m.get("shadow_stops", [])).items():
                lines.append(f"| {g} | {key[:160].replace('|', '/')} | {c['games']} | {c['stops']} | {c['status']} |")
    else:
        lines.append("None.")
    return "\n".join(lines) + "\n"


def main(argv=None) -> None:
    p = argparse.ArgumentParser(description="search health of a run's shards")
    p.add_argument("run")
    print(json.dumps(measure_run(p.parse_args(argv).run), indent=1))


if __name__ == "__main__":
    main()
