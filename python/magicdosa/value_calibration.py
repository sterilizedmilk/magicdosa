"""Value calibration per matchup (audit-1214 L6): how well the network's value of the root position predicts the game's
result, read from shards. Observation only, never a training signal.

The value is the shard column search_root_value, which holds SearchRun.root_estimate: the leaf network's value of the
root request for the root seat (not the search's visit-weighted mean, SearchRun.root_value). The same estimate is the
completed-Q value target (targets.py), so a network that is overconfident in a matchup also teaches itself that.
Rows: the first step of every searched decision (step 0, search_ran, a finite value). Per matchup (our deck vs the
opponent's, shard metadata):

- ECE: expected calibration error over 10 equal-width value bins, |mean value - win share| weighted by the bin's rows
  (rows, not games: a long game weighs more). The result is the row's game result (1 won, 0 lost, 0.5 drawn).
- v >= 0.9: games in which some row reached 0.9, and how many of them the seat won (gen1 on Yawgmoth against Forge AI,
  q005: 37 games, 11 won).

    python -m magicdosa.value_calibration <run dir or shard>... [--model-sha <first 16 hex>] [--json out.json]

A run dir is searched for *.arrow below it; copies of crashed chunks (<unit>.crashed.<k>) are left out, since their
games are played again. --model-sha keeps the rows whose leaf model has that SHA-256 prefix (search_leaf_model_sha256),
which picks one side when both sides of a run are models.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
from typing import Dict, Iterable, List, Optional

import pyarrow as pa
import pyarrow.ipc as ipc

HIGH = 0.9
BINS = 10
COLUMNS = ["step", "search_ran", "search_root_value", "search_leaf_model_sha256", "result"]


def shard_files(paths: Iterable[str | Path]) -> List[Path]:
    """*.arrow files under the given dirs (or the files themselves), without crashed chunk copies, sorted."""
    out = []
    for p in map(Path, paths):
        files = [p] if p.is_file() else p.rglob("*.arrow")
        out += [f for f in files if not any(".crashed." in part for part in f.parts)]
    return sorted(set(out))


def model_sha(onnx: str | Path) -> str:
    """The first 16 hex digits of a model file's SHA-256, as search_leaf_model_sha256 records it."""
    h = hashlib.sha256()
    with open(onnx, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()[:16]


def game(path: Path, sha: Optional[str] = None) -> Optional[Dict]:
    """One shard (one seat's game): matchup, result and the root values of its searched first steps, or None when it
    has no such row (of the model with that SHA prefix)."""
    with pa.memory_map(str(path), "r") as src:
        t = ipc.open_file(src).read_all()
        meta = {k.decode(): v.decode() for k, v in (t.schema.metadata or {}).items()}
        if t.num_rows == 0 or any(c not in t.column_names for c in COLUMNS):
            return None
        cols = {c: t.column(c).to_pylist() for c in COLUMNS}
    values = [v for st, ran, v, s in zip(cols["step"], cols["search_ran"], cols["search_root_value"],
                                         cols["search_leaf_model_sha256"])
              if st == 0 and ran and v is not None and not math.isnan(v) and (sha is None or s == sha)]
    if not values:
        return None
    return {"matchup": f"{meta.get('our_deck', '?')} vs {meta.get('opponent_deck', '?')}",
            "result": float(cols["result"][0]), "values": values, "file": str(path)}


def summarize(games: List[Dict], high: float = HIGH, bins: int = BINS) -> Dict:
    """ECE and the v >= high count of a list of games (game() records)."""
    n = [0] * bins
    sv = [0.0] * bins
    sr = [0.0] * bins
    for g in games:
        for v in g["values"]:
            b = min(bins - 1, max(0, int(v * bins)))
            n[b] += 1
            sv[b] += v
            sr[b] += g["result"]
    rows = sum(n)
    ece = sum(abs(sv[b] - sr[b]) for b in range(bins)) / rows if rows else float("nan")
    hi = [g for g in games if max(g["values"]) >= high]
    return {"games": len(games), "won": sum(1 for g in games if g["result"] > 0.5), "rows": rows,
            "mean_value": sum(sv) / rows if rows else float("nan"),
            "row_win_share": sum(sr) / rows if rows else float("nan"), "ece": ece,
            "high_games": len(hi), "high_won": sum(1 for g in hi if g["result"] > 0.5),
            "bins": [{"rows": n[b], "mean_value": sv[b] / n[b], "win_share": sr[b] / n[b]} if n[b] else {"rows": 0}
                     for b in range(bins)]}


def calibrate(paths: Iterable[str | Path], sha: Optional[str] = None) -> Dict[str, Dict]:
    """matchup -> summary, plus "all"; the matchups in name order."""
    by: Dict[str, List[Dict]] = {}
    for f in shard_files(paths):
        g = game(f, sha)
        if g is not None:
            by.setdefault(g["matchup"], []).append(g)
    out = {k: summarize(v) for k, v in sorted(by.items())}
    if out:
        out["all"] = summarize([g for v in by.values() for g in v])
    return out


HEADER = ["| matchup | games | won % | search rows | mean value | row win share | ECE | games with v ≥ 0.9 (won) |",
          "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]


def rows_md(cal: Dict[str, Dict], prefix: str = "") -> List[str]:
    out = []
    for k, s in cal.items():
        hi = f"{s['high_games']} ({s['high_won']}, {100.0 * s['high_won'] / s['high_games']:.0f}%)" if s["high_games"] else "0"
        out.append(f"| {prefix}{k} | {s['games']} | {100.0 * s['won'] / max(1, s['games']):.1f} | {s['rows']} | "
                   f"{s['mean_value']:.3f} | {s['row_win_share']:.3f} | {s['ece']:.3f} | {hi} |")
    return out


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(prog="magicdosa.value_calibration")
    ap.add_argument("paths", nargs="+")
    ap.add_argument("--model-sha", default=None)
    ap.add_argument("--json", default=None)
    a = ap.parse_args(argv)
    cal = calibrate(a.paths, a.model_sha)
    print("\n".join(HEADER + rows_md(cal)))
    if a.json:
        Path(a.json).write_text(json.dumps(cal, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main()
