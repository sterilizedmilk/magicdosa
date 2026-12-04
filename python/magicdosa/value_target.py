"""Value targets (2026-12-04 audit-search F4: a time-consistent value target).

The search compares leaves valued at different moments: a simulation stops at its first request out of the tree, so one
arm is valued in the middle of the root seat's own turn and another at the next turn's start (the horizon). The game
result alone (`mc`) leaves the value net free to rate the same line differently at those moments (gen0: +0.08 in the
root seat's own turn against the horizon). Two parts:

- Turn-boundary rows (shard schema 11, `shards.boundary_rows`): at every turn start, each seat's value-only request,
  the very request the search values its horizon with (agent-core BoundaryHeader). With them the horizon request is
  inside the training distribution. Their target is the game result.
- `boundary-lambda`: a decision row of seat s in game turn T learns
  lambda * result + (1 - lambda) * V'(the boundary row of seat s in turn T + 1),
  V' a fixed target network (generation 0: the network trained on the result; the loop: the champion). The value of a
  state then is the value its seat expects at the next turn start, the moment the search's horizon is valued at. A row
  with no later boundary row of its seat (the game ended that turn) learns the result. lambda = 1 is `mc`.

Validation and holdout metrics keep the result on the decision rows (unbiased, comparable across targets); the time gap
(`time_gap`) is reported beside them.
"""
from __future__ import annotations

import json
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence

import numpy as np
import pyarrow as pa

from . import shards

MC = "mc"
BOUNDARY_LAMBDA = "boundary-lambda"
KINDS = (MC, BOUNDARY_LAMBDA)


@dataclass(frozen=True)
class Spec:
    """What the value head learns. `boundary_rows`: turn-boundary rows are value rows (their target: the result)."""
    kind: str = MC
    lam: float = 1.0
    boundary_rows: bool = True
    target_sha: str = ""

    def __post_init__(self):
        if self.kind not in KINDS:
            raise ValueError(f"value target {self.kind}: one of {KINDS}")
        if self.kind == BOUNDARY_LAMBDA and not 0.0 <= self.lam < 1.0:
            raise ValueError(f"boundary-lambda needs 0 <= lambda < 1 (1 is mc), got {self.lam}")

    def name(self) -> str:
        """The value_target recorded in checkpoints, ONNX metadata and the league; generations are compared or
        promoted only within one name (league.check_value_target)."""
        rows = "+boundary" if self.boundary_rows else ""
        if self.kind == MC:
            return MC + rows
        return f"{BOUNDARY_LAMBDA}{rows}(lambda={self.lam:g})"

    def to_json(self) -> Dict:
        return {**asdict(self), "name": self.name()}


def from_checkpoint(ck: Dict) -> str:
    """The value_target name a checkpoint was trained with; older checkpoints learned the result on decision rows."""
    v = ck.get("value_target")
    return v["name"] if isinstance(v, dict) else (v or MC)


def key(game: str, seat: int, turn: int) -> str:
    return f"{game}/{seat}/{turn}"


def _games(table: pa.Table) -> np.ndarray:
    return np.asarray(table.column("game_id").to_numpy(zero_copy_only=False))


def boundary_keys(table: pa.Table) -> np.ndarray:
    """Per row: the key of the row when it is a turn-boundary row, else ''."""
    b = shards.boundary_rows(table)
    out = np.full(table.num_rows, "", dtype=object)
    if b.any():
        g, s, t = _games(table), table.column("seat").to_numpy(), table.column("game_turn").to_numpy()
        for i in np.where(b)[0]:
            out[i] = key(g[i], int(s[i]), int(t[i]))
    return out


def next_boundary_keys(table: pa.Table) -> np.ndarray:
    """Per decision row: the key of its seat's turn-boundary row of the next game turn when the table has it, else ''."""
    have = set(k for k in boundary_keys(table) if k)
    out = np.full(table.num_rows, "", dtype=object)
    if not have:
        return out
    g, s, t = _games(table), table.column("seat").to_numpy(), table.column("game_turn").to_numpy()
    b = shards.boundary_rows(table)
    for i in np.where(~b)[0]:
        k = key(g[i], int(s[i]), int(t[i]) + 1)
        if k in have:
            out[i] = k
    return out


def value_rows(table: pa.Table, spec: Optional[Spec]) -> np.ndarray:
    """Rows the value loss reads: the decision rows of shards.value_target_rows, plus the turn-boundary rows of games
    without an unintended fallback when `spec.boundary_rows` (None: decision rows only, the evaluation's rows)."""
    rows = shards.value_target_rows(table)
    if spec is not None and spec.boundary_rows:
        rows = rows | (shards.boundary_rows(table) & ~shards.fallback_games(table))
    return rows


def targets(table: pa.Table, spec: Optional[Spec], vprime: Optional[Dict[str, float]] = None) -> np.ndarray:
    """Value target per row (shards.value_targets for `mc` and for boundary rows; the lambda mix for decision rows
    whose seat has a boundary row next turn). `vprime`: the target network's value per boundary key."""
    y = shards.value_targets(table).astype(np.float32)
    if spec is None or spec.kind == MC:
        return y
    if vprime is None:
        raise ValueError("boundary-lambda needs the target network's boundary values (value_target.precompute)")
    nxt = next_boundary_keys(table)
    out = y.copy()
    missing = 0
    for i in np.where(nxt != "")[0]:
        v = vprime.get(nxt[i])
        if v is None:
            missing += 1
            continue
        out[i] = spec.lam * y[i] + (1.0 - spec.lam) * v
    if missing:
        raise ValueError(f"{missing} boundary rows without a target-network value (stale cache?)")
    return out


def precompute(checkpoint: str | Path, paths: Sequence[Path | str], read=None, batch: int = 512) -> Dict[str, float]:
    """The target network's value of every turn-boundary row in the games `paths` (its own seat's view, as the row
    is), by key. `read`: shard reader (default shards.read_shard)."""
    read = read or shards.read_shard
    return precompute_tables(checkpoint, (read(p) for p in paths), batch)


def precompute_tables(checkpoint: str | Path, tables: Iterable[pa.Table], batch: int = 512) -> Dict[str, float]:
    """precompute over loaded tables."""
    import torch
    from .finetune import load_net
    from .model import to_tensors
    net, _ = load_net(checkpoint)
    net.eval()
    out: Dict[str, float] = {}
    with torch.no_grad():
        for t in tables:
            keys = boundary_keys(t)
            rows = np.where(keys != "")[0]
            for j in range(0, len(rows), batch):
                r = rows[j:j + batch]
                x = shards.make_batch(t, r)
                inputs = {k: x[k].astype(np.int64) if x[k].dtype.kind == "i" else x[k] for k in shards.MODEL_INPUTS}
                v = net(to_tensors(inputs))[1].numpy()
                for k, vv in zip(keys[r], v):
                    out[k] = float(vv)
    return out


def save_cache(path: Path, values: Dict[str, float], checkpoint_sha: str) -> None:
    path.write_text(json.dumps({"target_sha256": checkpoint_sha, "values": values}), encoding="utf-8")


def load_cache(path: Path, checkpoint_sha: str) -> Optional[Dict[str, float]]:
    if not path.exists():
        return None
    d = json.loads(path.read_text(encoding="utf-8"))
    return d["values"] if d.get("target_sha256") == checkpoint_sha else None


def sha256(path: str | Path) -> str:
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class GapAccumulator:
    """Time gap of a value net (F4): per decision row with its seat's boundary row next turn, V(row) - V(that boundary
    row), split by whether the row is in its seat's own turn. Fed per evaluation batch with the batch's keys."""

    def __init__(self):
        self.boundary: Dict[str, float] = {}
        self.pending: List[tuple] = []

    def add(self, v: np.ndarray, self_keys: np.ndarray, next_keys: np.ndarray, my_turn: np.ndarray,
            value_mask: np.ndarray) -> None:
        for i in np.where(self_keys != "")[0]:
            self.boundary[self_keys[i]] = float(v[i])
        for i in np.where((next_keys != "") & value_mask)[0]:
            self.pending.append((next_keys[i], float(v[i]), bool(my_turn[i])))

    def result(self) -> Dict[str, Dict[str, float]]:
        out = {}
        for name, sel in (("all", None), ("own_turn", True), ("opponent_turn", False)):
            d = [v - self.boundary[k] for k, v, mine in self.pending
                 if k in self.boundary and (sel is None or mine == sel)]
            out[name] = {"rows": len(d), "mean": float(np.mean(d)) if d else float("nan"),
                         "median": float(np.median(d)) if d else float("nan"),
                         "mean_abs": float(np.mean(np.abs(d))) if d else float("nan")}
        return out


def my_turn(table: pa.Table) -> np.ndarray:
    """Per row: the deciding seat is the active player (the 'my_turn' global feature)."""
    names = shards.feature_names(table, "global")
    i = names.index("my_turn")
    g = table.column("global").to_numpy(zero_copy_only=False)
    return np.array([float(r[i]) > 0.5 for r in g], dtype=bool)
