"""Does removing lands lose games? Analysis of the sideboarding table (sideboard_data; docs/sideboard-learning.md).

Games 2 and 3 of self-play matches with random sideboarding on both seats. Reports, per deck and per matchup, the game
win rate by the number of lands the seat took out (Wilson 95% intervals), and a logistic regression of the game result
on the seat's and the opponent's lands out and non-land swaps, play/draw and game 3, with matchup fixed effects. One row
per game (seat 0's view): the two seats' rows of a self-play game are complements, so using both would count every game
twice.

Usage: python -m magicdosa.sideboard_analysis <table.csv> [--md out.md] [--json out.json]
"""

from __future__ import annotations

import argparse
import json
import math
from collections import defaultdict
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

from .sideboard_data import read_csv

SHORT = {"Izzet Prowess": "Izzet", "Rakdos Midrange": "Rakdos", "Azorius Control (Kaheera)": "Azorius",
         "Yawgmoth (Samwise Gamgee Combo)": "Yawgmoth"}


def short(d: str) -> str:
    return SHORT.get(d, d)


def wilson(w: float, n: int, z: float = 1.96):
    if n == 0:
        return (float("nan"), float("nan"))
    p = w / n
    den = 1 + z * z / n
    c = (p + z * z / (2 * n)) / den
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / den
    return (c - h, c + h)


def logistic(X: np.ndarray, y: np.ndarray, l2: float = 1e-6, iters: int = 50):
    """IRLS logistic regression (y may be fractional, a draw is 0.5); coefficients and standard errors."""
    w = np.zeros(X.shape[1])
    for _ in range(iters):
        p = 1 / (1 + np.exp(-(X @ w)))
        W = p * (1 - p)
        H = X.T @ (X * W[:, None]) + l2 * np.eye(X.shape[1])
        g = X.T @ (y - p) - l2 * w
        step = np.linalg.solve(H, g)
        w += step
        if np.max(np.abs(step)) < 1e-9:
            break
    p = 1 / (1 + np.exp(-(X @ w)))
    H = X.T @ (X * (p * (1 - p))[:, None]) + l2 * np.eye(X.shape[1])
    se = np.sqrt(np.diag(np.linalg.inv(H)))
    return w, se


def buckets(rows: List[dict], key, cap: int = 5) -> Dict[str, Dict[int, List[float]]]:
    out: Dict[str, Dict[int, List[float]]] = defaultdict(lambda: defaultdict(list))
    for r in rows:
        out[key(r)][min(r["lands_out"], cap)].append(r["result"])
    return out


def regression(games: List[dict], per_deck: bool) -> dict:
    """Game result ~ lands out (mine, opponent's), non-land swaps, play/draw, game 3, matchup fixed effects."""
    decks = sorted({short(r["deck"]) for r in games} | {short(r["opp_deck"]) for r in games})
    pairs = sorted({(short(r["deck"]), short(r["opp_deck"])) for r in games})
    names: List[str] = []
    if per_deck:
        names += [f"lands_out[{d}]" for d in decks] + [f"opp_lands_out[{d}]" for d in decks]
    else:
        names += ["lands_out", "opp_lands_out"]
    names += ["nonland_swaps", "opp_nonland_swaps", "on_the_play", "game3"]
    names += [f"matchup[{a} v {b}]" for a, b in pairs]
    X, y = [], []
    for r in games:
        x = np.zeros(len(names))
        d, o = short(r["deck"]), short(r["opp_deck"])
        if per_deck:
            x[names.index(f"lands_out[{d}]")] = r["lands_out"]
            x[names.index(f"opp_lands_out[{o}]")] = r["opp_lands_out"]
        else:
            x[0], x[1] = r["lands_out"], r["opp_lands_out"]
        x[names.index("nonland_swaps")] = r["swaps"] - r["lands_out"]
        x[names.index("opp_nonland_swaps")] = r["opp_swaps"] - r["opp_lands_out"]
        x[names.index("on_the_play")] = 1.0 if r["on_the_play"] else 0.0
        x[names.index("game3")] = 1.0 if r["game_number"] == 3 else 0.0
        x[names.index(f"matchup[{d} v {o}]")] = 1.0
        X.append(x)
        y.append(r["result"])
    X = np.array(X)
    used = np.abs(X).sum(0) > 0          # a term no game has (no play/draw known, no game 3) is left out
    w, se = logistic(X[:, used], np.array(y))
    names = [n for n, u in zip(names, used) if u]
    return {n: {"coef": float(c), "se": float(s), "z": float(c / s) if s > 0 else float("nan")}
            for n, c, s in zip(names, w, se)}


def analyse(rows: List[dict]) -> dict:
    later = [r for r in rows if r["game_number"] >= 2]
    games = [r for r in later if r["seat"] == 0]
    res: dict = {"rows_games_2_3": len(later), "games_2_3": len(games),
                 "mean_lands_out": float(np.mean([r["lands_out"] for r in later])) if later else None,
                 "mean_swaps": float(np.mean([r["swaps"] for r in later])) if later else None}
    tab = {}
    for name, key in (("deck", lambda r: short(r["deck"])),
                      ("matchup", lambda r: f"{short(r['deck'])} v {short(r['opp_deck'])}")):
        b = buckets(later, key)
        tab[name] = {k: {str(lo): {"n": len(v), "win": float(np.mean(v)), "ci": wilson(sum(v), len(v))}
                         for lo, v in sorted(d.items())} for k, d in sorted(b.items())}
    res["by_lands_out"] = tab
    res["regression_pooled"] = regression(games, per_deck=False)
    res["regression_per_deck"] = regression(games, per_deck=True)
    # baseline: game 1 (no swaps) win rate per deck, to read the bucket-0 rows against
    g1 = defaultdict(list)
    for r in rows:
        if r["game_number"] == 1:
            g1[short(r["deck"])].append(r["result"])
    res["game1_win_by_deck"] = {k: {"n": len(v), "win": float(np.mean(v))} for k, v in sorted(g1.items())}
    return res


def markdown(res: dict) -> str:
    out = [f"Games 2-3: {res['games_2_3']} games ({res['rows_games_2_3']} seat rows); mean swaps "
           f"{res['mean_swaps']:.2f}, mean lands out {res['mean_lands_out']:.2f}.", ""]
    out += ["### Win rate by lands out, per deck (seat rows, Wilson 95%)", "",
            "| deck | " + " | ".join(f"{i}{'+' if i == 5 else ''}" for i in range(6)) + " |",
            "|---|" + "---|" * 6]
    for deck, d in res["by_lands_out"]["deck"].items():
        cells = []
        for i in range(6):
            c = d.get(str(i))
            cells.append(f"{c['win']:.0%} [{c['ci'][0]:.0%}-{c['ci'][1]:.0%}] n={c['n']}" if c else "-")
        out.append(f"| {deck} | " + " | ".join(cells) + " |")
    for title, key in (("pooled", "regression_pooled"), ("per deck", "regression_per_deck")):
        out += ["", f"### Logistic regression ({title}; one row per game, matchup fixed effects not shown)", "",
                "| term | coef (log-odds) | se | z |", "|---|---|---|---|"]
        for n, v in res[key].items():
            if n.startswith("matchup["):
                continue
            out.append(f"| {n} | {v['coef']:+.3f} | {v['se']:.3f} | {v['z']:+.2f} |")
    return "\n".join(out) + "\n"


def main(argv: Optional[Sequence[str]] = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("table", type=Path)
    ap.add_argument("--md", type=Path)
    ap.add_argument("--json", type=Path)
    a = ap.parse_args(argv)
    res = analyse(read_csv(a.table))
    md = markdown(res)
    print(md)
    if a.md:
        a.md.write_text(md, encoding="utf-8")
    if a.json:
        a.json.write_text(json.dumps(res, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main()
