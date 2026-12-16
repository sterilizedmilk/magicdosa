"""Does the value head rise as the opponent's life falls? (2026-11-30 user question (b); observation only.)

    python -m magicdosa.life_probe --checkpoint <best.pt> --split <split.json> --part test [--games 120]
        [--shards <arrow or dir>...] --out <json>

Two checks, on the shards agent-core wrote (nothing is re-encoded here; the encoder lives in agent-core):

sensitivity: the direct test. For every sampled row, only the `life` feature of one player token (token kind 1) is
  changed, the opponent's (mine = 0) or the deciding seat's own (mine = 1), and the value head is run again.
  - deltas: life + d for d in DELTAS (rows where the new life would be below 1 are left out for that d);
  - grid: life set to each of GRID, the mean value curve;
  per delta the mean and quantiles of the value change and the share of rows that move the expected way (opponent
  life down: value up; own life down: value down), and the same for d = -3 by baseline life and by turn bucket.
  Derived inputs that also read life (encoder 6+ combat summaries: damage over the defender's life, lethal flags) are
  left as they were, so this isolates the life token itself; --consistent recomputes them for the new life too.
correlation: within-game regression of a value on opponent and own life with turn-bucket dummies (game fixed effects
  by demeaning): the value head on the original rows, and the logged search root value where the shards carry it
  (shard schema 2+, protocol 17+). Coefficients are value per life point.

Observation only: nothing here feeds a reward, a target or an input. Runs with the package of the shards' encoder
version (for an older encoder, put that commit's python/ first on PYTHONPATH and run this file from there).
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Dict, List

import numpy as np

DELTAS = (-5, -3, -1, 1, 3, 5)
GRID = (1, 3, 5, 10, 15, 20)
TURN_BUCKETS = ((1, 2), (3, 4), (5, 6), (7, 8), (9, 10), (11, 14), (15, 999))
PLAYER = 1


def load_any(path: str):
    """The checkpoint's PlayNet. A head the package does not know (an auxiliary head of an experiment branch) is
    dropped with a note; a missing PlayNet weight is an error."""
    import torch
    from magicdosa.model import ModelConfig, PlayNet, upgrade_state
    from magicdosa import versions
    ck = torch.load(path, map_location="cpu", weights_only=False)
    if ck.get("encoder_version") != versions.ENCODER_VERSION:
        raise SystemExit(f"{path}: encoder_version {ck.get('encoder_version')}, package {versions.ENCODER_VERSION}")
    import dataclasses
    known = {f.name for f in dataclasses.fields(ModelConfig)}
    config = {k: v for k, v in ck["config"].items() if k in known}
    net = PlayNet(ModelConfig(**config))
    missing, unexpected = net.load_state_dict(upgrade_state(ck["state"], net, ck.get("model_version")), strict=False)
    if missing:
        raise SystemExit(f"{path}: missing weights {missing[:5]}")
    net.eval()
    dropped = sorted({k.split(".")[0] for k in unexpected} | {f"config:{k}" for k in ck["config"] if k not in known})
    return net, dropped


def shard_paths(args) -> List[str]:
    if args.split:
        paths = json.load(open(args.split))[args.part]
    else:
        paths = []
        for s in args.shards:
            p = Path(s)
            paths += [str(x) for x in sorted(p.rglob("*.arrow"))] if p.is_dir() else [s]
    step = max(1, len(paths) // args.games) if args.games else 1
    return paths[::step][: args.games or None]


class Rows:
    """Sampled rows of one shard, batched, with the life columns located."""

    def __init__(self, table, rows, shards_mod):
        self.table = table
        self.batch = shards_mod.make_batch(table, rows)
        names = shards_mod.feature_names(table, "token")
        self.life = names.index("life")
        mine = names.index("mine")
        kind = self.batch["token_kind"]
        feat = self.batch["token_feat"]
        is_player = (kind == PLAYER) & self.batch["token_mask"]
        self.own_tok = np.argmax(is_player & (feat[:, :, mine] > 0.5), axis=1)
        self.opp_tok = np.argmax(is_player & (feat[:, :, mine] < 0.5), axis=1)
        ok_own = (is_player & (feat[:, :, mine] > 0.5)).any(1)
        ok_opp = (is_player & (feat[:, :, mine] < 0.5)).any(1)
        self.ok = ok_own & ok_opp
        idx = np.arange(len(rows))
        self.own_life = np.rint(feat[idx, self.own_tok, self.life] * 20).astype(int)
        self.opp_life = np.rint(feat[idx, self.opp_tok, self.life] * 20).astype(int)
        gnames = shards_mod.feature_names(table, "global")
        self.turn = np.rint(self.batch["global"][:, gnames.index("turn")] * scale_turn(gnames)).astype(int)
        self.inputs = shards_mod.MODEL_INPUTS
        self.g = {n: i for i, n in enumerate(gnames)}

    def derived(self, side: str, new_life: np.ndarray) -> np.ndarray | None:
        """The global row with the combat summary's life-dependent columns (encoder 6+: damage over the defender's life,
        lethal flags) recomputed for the defender's new life; None when the shards have no combat summary. The opponent
        defends the seat's attack (my_atk_*, my_lethal_with_noncombat), the seat defends the opponent's (opp_atk_*)."""
        g = self.g
        if "combat_known" not in g:
            return None
        out = self.batch["global"].copy()
        known = out[:, g["combat_known"]] > 0.5
        life = np.maximum(1, new_life).astype(np.float32)
        p = "my_atk_" if side == "opp" else "opp_atk_"
        lo, hi = out[:, g[p + "min"]] * 20, out[:, g[p + "max"]] * 20
        out[:, g[p + "min_ratio"]] = np.where(known, np.minimum(2, lo / life), out[:, g[p + "min_ratio"]])
        out[:, g[p + "max_ratio"]] = np.where(known, np.minimum(2, hi / life), out[:, g[p + "max_ratio"]])
        out[:, g[p + "lethal"]] = np.where(known, (np.rint(lo) >= new_life).astype(np.float32), out[:, g[p + "lethal"]])
        if side == "opp":
            k = g["my_lethal_with_noncombat"]
            total = np.rint(lo + out[:, g["my_noncombat"]] * 20)
            out[:, k] = np.where(known, (total >= new_life).astype(np.float32), out[:, k])
        return out


def scale_turn(gnames) -> float:
    return 40.0   # Encoder: min(40, turn) / 40 (encoder 5-8)


def value(net, batch, inputs, feat=None, glob=None) -> np.ndarray:
    import torch
    x = {k: torch.from_numpy(np.ascontiguousarray(batch[k])) for k in inputs}
    if feat is not None:
        x["token_feat"] = torch.from_numpy(feat)
    if glob is not None:
        x["global"] = torch.from_numpy(glob)
    with torch.no_grad():
        out = net(x)
    return out[1].numpy().astype(np.float64)


def summarize(dv: np.ndarray, expected_sign: int) -> Dict[str, float]:
    if len(dv) == 0:
        return {"n": 0}
    return {"n": int(len(dv)), "mean": float(dv.mean()), "p10": float(np.quantile(dv, 0.1)),
            "p50": float(np.median(dv)), "p90": float(np.quantile(dv, 0.9)),
            "expected_way": float((np.sign(dv) == expected_sign).mean()),
            "flat": float((np.abs(dv) < 1e-3).mean())}


def bucket(turn: int) -> str:
    for lo, hi in TURN_BUCKETS:
        if lo <= turn <= hi:
            return f"{lo}-{hi}" if hi < 999 else f"{lo}+"
    return "?"


def within_game_ols(v, opp, own, turn, game) -> Dict[str, float]:
    """value ~ opp + own + turn-bucket dummies, game fixed effects (all columns demeaned within game)."""
    ok = ~np.isnan(v)
    v, opp, own, turn, game = v[ok], opp[ok], own[ok], turn[ok], game[ok]
    if len(v) < 50:
        return {"n": int(len(v))}
    names = sorted({bucket(t) for t in turn})
    cols = [opp.astype(float), own.astype(float)] + [np.array([bucket(t) == b for t in turn], float) for b in names[1:]]
    X = np.stack(cols, 1)
    y = v.copy()
    for g in np.unique(game):
        m = game == g
        X[m] -= X[m].mean(0)
        y[m] -= y[m].mean()
    coef, *_ = np.linalg.lstsq(X, y, rcond=None)
    resid = y - X @ coef
    dof = max(1, len(y) - X.shape[1] - len(np.unique(game)))
    cov = np.linalg.pinv(X.T @ X) * (resid @ resid) / dof
    se = np.sqrt(np.diag(cov))
    r_opp = float(np.corrcoef(X[:, 0], y)[0, 1])
    r_own = float(np.corrcoef(X[:, 1], y)[0, 1])
    return {"n": int(len(y)), "games": int(len(np.unique(game))), "per_opp_life": float(coef[0]),
            "se_opp": float(se[0]), "per_own_life": float(coef[1]), "se_own": float(se[1]),
            "r_within_opp": r_opp, "r_within_own": r_own}


def auc(v: np.ndarray, r: np.ndarray) -> float:
    """Probability that a won row's value exceeds a lost row's (ties half)."""
    win, loss = v[r > 0.5], v[r < 0.5]
    if len(win) == 0 or len(loss) == 0:
        return float("nan")
    order = np.argsort(np.concatenate([loss, win]), kind="mergesort")
    ranks = np.empty(len(order)); ranks[order] = np.arange(1, len(order) + 1)
    return float((ranks[len(loss):].sum() - len(win) * (len(win) + 1) / 2) / (len(win) * len(loss)))


def main(argv=None) -> None:
    from magicdosa import shards
    p = argparse.ArgumentParser()
    p.add_argument("--checkpoint", required=True)
    p.add_argument("--split")
    p.add_argument("--part", default="test")
    p.add_argument("--shards", nargs="*", default=[])
    p.add_argument("--games", type=int, default=120)
    p.add_argument("--rows-per-game", type=int, default=16)
    p.add_argument("--protocols", type=int, nargs="*", default=list(range(15, 30)))
    p.add_argument("--consistent", action="store_true",
                   help="also recompute the combat summary's life-dependent inputs (encoder 6+) for the changed life")
    p.add_argument("--out", required=True)
    a = p.parse_args(argv)
    import torch
    torch.set_num_threads(2)
    net, dropped = load_any(a.checkpoint)
    paths = shard_paths(a)
    rng = np.random.default_rng(1)
    acc = {"opp": {d: [] for d in DELTAS}, "own": {d: [] for d in DELTAS}}
    grid = {"opp": {g: [] for g in GRID}, "own": {g: [] for g in GRID}}
    by_life = {"opp": {}, "own": {}}
    by_turn = {"opp": {}, "own": {}}
    corr = {"v": [], "root": [], "opp": [], "own": [], "turn": [], "game": []}
    base_all = []
    results = []
    for gi, path in enumerate(paths):
        t = shards.read_shard(path, a.protocols)
        dt = t.column("decision_type").to_numpy()
        cand = np.flatnonzero(~np.isin(dt, shards.NOT_PLAY_VALUE))
        if len(cand) == 0:
            continue
        # one row per decision (the first step), then a sample
        dec = t.column("decision_id").to_numpy()[cand]
        _, first = np.unique(dec, return_index=True)
        cand = cand[np.sort(first)]
        rows = np.sort(rng.choice(cand, size=min(a.rows_per_game, len(cand)), replace=False))
        r = Rows(t, rows, shards)
        keep = r.ok
        if not keep.any():
            continue
        v0 = value(net, r.batch, r.inputs)
        base_all.append(v0[keep])
        results.append(t.column("result").to_numpy()[rows].astype(float)[keep])
        root = (t.column("search_root_value").to_numpy(zero_copy_only=False)[rows].astype(float)
                if "search_root_value" in t.column_names else np.full(len(rows), np.nan))
        if "search_ran" in t.column_names:
            root = np.where(t.column("search_ran").to_numpy(zero_copy_only=False)[rows].astype(bool), root, np.nan)
        corr["v"].append(v0[keep]); corr["root"].append(root[keep])
        corr["opp"].append(r.opp_life[keep]); corr["own"].append(r.own_life[keep])
        corr["turn"].append(r.turn[keep]); corr["game"].append(np.full(keep.sum(), gi))
        idx = np.arange(len(rows))
        for side, tok, life in (("opp", r.opp_tok, r.opp_life), ("own", r.own_tok, r.own_life)):
            for d in DELTAS:
                new = life + d
                m = keep & (new >= 1)
                if not m.any():
                    continue
                feat = r.batch["token_feat"].copy()
                feat[idx, tok, r.life] = new / 20.0
                glob = r.derived(side, new) if a.consistent else None
                dv = (value(net, r.batch, r.inputs, feat, glob) - v0)[m]
                acc[side][d].append(dv)
                if d == -3:
                    for life_i, turn_i, x in zip(life[m], r.turn[m], dv):
                        lb = "1-5" if life_i <= 5 else "6-10" if life_i <= 10 else "11-15" if life_i <= 15 else "16+"
                        by_life[side].setdefault(lb, []).append(x)
                        by_turn[side].setdefault(bucket(int(turn_i)), []).append(x)
            for g in GRID:
                feat = r.batch["token_feat"].copy()
                feat[idx, tok, r.life] = g / 20.0
                glob = r.derived(side, np.full(len(rows), g)) if a.consistent else None
                grid[side][g].append((value(net, r.batch, r.inputs, feat, glob))[keep])
        if gi % 20 == 0:
            print(f"{gi + 1}/{len(paths)} {path}", flush=True)
    exp = {"opp": -1, "own": 1}     # sign of dv per unit of +life: opp life up -> value down
    out = {"checkpoint": a.checkpoint, "consistent": a.consistent, "dropped_heads": dropped, "games": len(paths),
           "rows": int(sum(len(x) for x in base_all)), "baseline_value_mean": float(np.concatenate(base_all).mean()),
           "baseline_value_std": float(np.concatenate(base_all).std()),
           "auc_vs_result": auc(np.concatenate(base_all), np.concatenate(results)),
           "deltas": {}, "grid": {}, "minus3_by_life": {}, "minus3_by_turn": {}}
    for side in ("opp", "own"):
        out["deltas"][side] = {str(d): summarize(np.concatenate(acc[side][d]) if acc[side][d] else np.array([]),
                                                 exp[side] * int(np.sign(d))) for d in DELTAS}
        out["grid"][side] = {str(g): float(np.concatenate(grid[side][g]).mean()) for g in GRID}
        out["minus3_by_life"][side] = {k: summarize(np.array(v), -exp[side]) for k, v in sorted(by_life[side].items())}
        out["minus3_by_turn"][side] = {k: summarize(np.array(v), -exp[side]) for k, v in by_turn[side].items()}
    c = {k: np.concatenate(v) for k, v in corr.items()}
    out["correlation"] = {"value_head": within_game_ols(c["v"], c["opp"], c["own"], c["turn"], c["game"]),
                          "search_root_value": within_game_ols(c["root"], c["opp"], c["own"], c["turn"], c["game"])}
    Path(a.out).parent.mkdir(parents=True, exist_ok=True)
    Path(a.out).write_text(json.dumps(out, indent=1))
    print(json.dumps({k: out[k] for k in ("rows", "baseline_value_mean", "baseline_value_std", "auc_vs_result",
                                          "correlation")}, indent=1))
    for side in ("opp", "own"):
        print(side, {d: (round(s.get("mean", 0), 4), round(s.get("expected_way", 0), 3))
                     for d, s in out["deltas"][side].items()})
        print(side, "grid", {g: round(v, 3) for g, v in out["grid"][side].items()})


if __name__ == "__main__":
    main()
