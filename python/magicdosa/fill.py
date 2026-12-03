"""Per-column fill rates of shards, compared with a live reference set (audit 2026-12-03, finding 4).

Training data must carry each input the way live agent-core fills it. Imitation sets made before 2026-12-03 had every
agent-core derived input (combat summary, available mana, candidate outlooks, encoder 10's values) at 0 while live
play filled them; a fix on one producer path can also make the opposite mistake (a column filled in training that live
play leaves at 0). So training data is compared, column by column, with shards live agent-core wrote:

- every feature column (global per row, token per real token, candidate per real candidate): a column filled in one
  set (at least `presence` of its units nonzero) and never in the other is a mismatch;
- the derived inputs' `*_known` flags, per decision type: fill rates further apart than `tolerance` are a mismatch
  (live leaves PLAY_OR_DRAW and SIDEBOARD unfilled, for example, so the training data must too).

Values themselves are not compared: they follow the board, so the policy that played (Forge AI, the net) moves them.

    python -m magicdosa.fill --data <imitation run>... --reference <live shard dir or glob>... [--games N]
"""

from __future__ import annotations

import argparse
import glob
import json
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Sequence, Tuple

import numpy as np

from . import shards

# The derived inputs' "known" flags (agent-core attaches them), by feature group.
DERIVED_KNOWN = {
    "global": ["combat_known", "mana_known", "opp_mana_known", "e10_lib_known", "e10_my_reach_known",
               "e10_opp_reach_known"],
    "token": ["e10_castable_known"],
    "candidate": ["cmb_known", "after_known", "e10_tgt_known"],
}
GROUPS = (("global", "global", None), ("token", "token_feat", "token_mask"), ("candidate", "cand_feat", "cand_mask"))
MIN_UNITS = 30      # a decision type is compared only where both sets have this many units of it


@dataclass
class Fill:
    """Nonzero counts and unit counts per (group, column), and per (group, known flag, decision type)."""
    games: int = 0
    rows: int = 0
    nonzero: Dict[Tuple[str, str], int] = field(default_factory=dict)
    units: Dict[str, int] = field(default_factory=dict)
    known: Dict[Tuple[str, str, int], List[int]] = field(default_factory=dict)  # -> [nonzero, units]

    def rate(self, group: str, name: str) -> float:
        n = self.units.get(group, 0)
        return self.nonzero.get((group, name), 0) / n if n else 0.0


def fill_rates(paths: Sequence[Path | str]) -> Fill:
    f = Fill()
    for p in paths:
        t = shards.read_shard(p)
        if t.num_rows == 0:
            continue
        b = shards.make_batch(t)
        types = np.asarray(b["decision_type"])
        f.games += 1
        f.rows += t.num_rows
        for group, key, mask_key in GROUPS:
            names = shards.feature_names(t, group)
            x = np.asarray(b[key])
            if mask_key is None:
                units, typ = x, types
            else:
                m = np.asarray(b[mask_key])
                units, typ = x[m], np.broadcast_to(types[:, None], m.shape)[m]
            f.units[group] = f.units.get(group, 0) + len(units)
            nz = (units != 0)
            for i, n in enumerate(names):
                f.nonzero[(group, n)] = f.nonzero.get((group, n), 0) + int(nz[:, i].sum())
            for n in DERIVED_KNOWN[group]:
                if n not in names:
                    continue
                col = nz[:, names.index(n)]
                for d in np.unique(typ):
                    c = f.known.setdefault((group, n, int(d)), [0, 0])
                    sel = typ == d
                    c[0] += int(col[sel].sum())
                    c[1] += int(sel.sum())
    return f


def compare(data: Fill, ref: Fill, presence: float = 0.01, tolerance: float = 0.05,
            allow: Sequence[str] = ()) -> List[str]:
    """The mismatches between training data and the live reference (empty: they agree)."""
    out = []
    for (group, name) in sorted(set(data.nonzero) | set(ref.nonzero)):
        if name in allow:
            continue
        a, b = data.rate(group, name), ref.rate(group, name)
        if (a >= presence and data.nonzero.get((group, name), 0) and ref.nonzero.get((group, name), 0) == 0) or \
                (b >= presence and ref.nonzero.get((group, name), 0) and data.nonzero.get((group, name), 0) == 0):
            out.append(f"{group} {name}: filled in {a:.1%} of training units, {b:.1%} of live units (one of them never)")
    for key in sorted(set(data.known) & set(ref.known)):
        group, name, d = key
        (an, au), (bn, bu) = data.known[key], ref.known[key]
        if name in allow or au < MIN_UNITS or bu < MIN_UNITS:
            continue
        if abs(an / au - bn / bu) > tolerance:
            out.append(f"{group} {name} at decision type {d}: known in {an / au:.1%} of training units ({au}), "
                       f"{bn / bu:.1%} of live units ({bu})")
    return out


def sample(paths: Sequence[Path], games: int) -> List[Path]:
    """At most `games` paths spread evenly over the sorted list (deterministic)."""
    paths = sorted(paths)
    if games <= 0 or len(paths) <= games:
        return paths
    step = len(paths) / games
    return [paths[int(i * step)] for i in range(games)]


def expand(specs: Sequence[str]) -> List[Path]:
    """Shard files under each directory or glob of directories / files."""
    out: List[Path] = []
    for s in specs:
        for m in sorted(glob.glob(s)) or [s]:
            p = Path(m)
            out += sorted(p.rglob("*.arrow")) if p.is_dir() else ([p] if p.suffix == ".arrow" and p.exists() else [])
    return out


def report(data: Fill, ref: Fill, problems: Sequence[str]) -> str:
    lines = [f"fill check: training {data.games} games / {data.rows} rows, live reference {ref.games} games / "
             f"{ref.rows} rows", "derived known flags by decision type (training | live):"]
    for key in sorted(set(data.known) | set(ref.known)):
        a, b = data.known.get(key, [0, 0]), ref.known.get(key, [0, 0])
        ra = f"{a[0] / a[1]:.1%} of {a[1]}" if a[1] else "-"
        rb = f"{b[0] / b[1]:.1%} of {b[1]}" if b[1] else "-"
        lines.append(f"  {key[0]} {key[1]} type {key[2]}: {ra} | {rb}")
    lines.append(f"mismatches: {len(problems)}")
    lines += [f"  {p}" for p in problems]
    lines.append("RESULT " + ("PASS" if not problems else "FAIL"))
    return "\n".join(lines)


def check(data_paths: Sequence[Path], reference: Sequence[str], games: int = 200, allow: Sequence[str] = ()) \
        -> Tuple[bool, str, dict]:
    ref_paths = expand(reference)
    if not ref_paths:
        raise SystemExit(f"fill check: no reference shards under {list(reference)}")
    data, ref = fill_rates(sample(list(data_paths), games)), fill_rates(sample(ref_paths, games))
    problems = compare(data, ref, allow=allow)
    js = {"training_games": data.games, "reference_games": ref.games, "reference": list(reference),
          "mismatches": problems}
    return not problems, report(data, ref, problems), js


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--data", nargs="+", required=True, help="training shard dirs or globs (imitation runs)")
    p.add_argument("--reference", nargs="+", required=True, help="live agent-core shard dirs or globs")
    p.add_argument("--games", type=int, default=200, help="games read from each side (spread evenly)")
    p.add_argument("--allow", default="", help="comma-separated columns left out of the comparison")
    p.add_argument("--out", help="also write the report (text) and <out>.json")
    a = p.parse_args(argv)
    ok, text, js = check(expand(a.data), a.reference, a.games, [x for x in a.allow.split(",") if x])
    print(text)
    if a.out:
        Path(a.out).write_text(text + "\n", encoding="utf-8")
        Path(a.out + ".json").write_text(json.dumps(js, indent=1), encoding="utf-8")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
