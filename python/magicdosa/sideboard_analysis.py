"""Does removing lands lose games? Analysis of the sideboarding table (sideboard_data; docs/sideboard-learning.md).

Games 2 and 3 of self-play matches with random sideboarding on both seats. Reports, per deck and per matchup, the game
win rate by the number of lands the seat took out (Wilson 95% intervals), and a logistic regression of the game result
on the seat's and the opponent's lands out and non-land swaps, play/draw and game 3, with matchup fixed effects. One row
per game (seat 0's view): the two seats' rows of a self-play game are complements, so using both would count every game
twice.

Card effects (12-18 user: "이 덱을 상대로 이걸 넣으면 좋다와 이걸 빼는게 좋고 이건 빼면 안된다"): per (my deck,
opponent's deck) and card, two values learned from results only - the effect of putting a sideboard card in and the
effect of taking a main card out, in log-odds per copy. One game is one sample: logit P(seat 0 wins) = matchup + play
+ f(seat 0's swaps) - f(seat 1's swaps), where f sums each copy's in / out effect for its own deck against its opponent.
An effect is a deck-level part plus a matchup part, both with a ridge prior (Gaussian, `--ridge`), so a matchup with
few games leans on the deck's average; intervals are the posterior's (Laplace). "<deck> v any" rows come from a separate
fit with one effect per (deck, card) against every opponent. Lands come out card by card, and a
separate fit with every land's out effect replaced by one "lands out" count gives the total row.

Usage: python -m magicdosa.sideboard_analysis <table.csv> [--md out.md] [--json out.json] [--cards-md cards.md]
"""

from __future__ import annotations

import argparse
import json
import math
from collections import Counter, defaultdict
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

from .sideboard_data import CardTable, read_csv, read_mains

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


def _games(rows: List[dict]):
    """(seat 0 row, seat 1 row) per game, games 2 and 3."""
    by = defaultdict(dict)
    for r in rows:
        if r["game_number"] >= 2:
            by[r["game_id"]][r["seat"]] = r
    return [(g[0], g[1]) for g in by.values() if 0 in g and 1 in g]


def card_effects(rows: List[dict], names: Dict[str, str], land: Dict[str, bool], mains: Dict[str, Dict[str, int]],
                 ridge: float = 1.0, lands_total: bool = False, matchup: bool = True) -> dict:
    """In / out effects per (deck, opponent, card) from games 2-3 (see the module docstring).
    With lands_total, every land's out copies count as one key ("lands out") per deck and matchup instead.
    With matchup False, one effect per (deck, card) against every opponent, reported as opponent "any".
    `mains`: registered mains by short deck name (the contrasts' weights)."""
    games = _games(rows)
    keys: Dict[tuple, int] = {}
    prior: List[float] = []

    def key(k, lam):
        if k not in keys:
            keys[k] = len(keys)
            prior.append(lam)
        return keys[k]

    def phi(r, opp_row):
        d, o = short(r["deck"]), short(r["opp_deck"])
        out = defaultdict(float)
        for kind, cards_ in (("in", r["cards_in"]), ("out", r["cards_out"])):
            for c in cards_:
                if kind == "out" and lands_total and land.get(c, False):
                    c = "LANDS"
                out[key((kind, d, None, c), ridge)] += 1
                if matchup:
                    out[key((kind, d, o, c), ridge)] += 1
        return out

    X_rows, y = [], []
    for a, b in games:
        fa, fb = phi(a, b), phi(b, a)
        x = defaultdict(float)
        for k, v in fa.items():
            x[k] += v
        for k, v in fb.items():
            x[k] -= v
        x[key(("matchup", short(a["deck"]), short(b["deck"])), 1e-4)] += 1
        if a["on_the_play"] is not None:
            x[key(("play",), 1e-4)] += 1.0 if a["on_the_play"] else -1.0
        X_rows.append(x)
        y.append(a["result"])
    n, m = len(X_rows), len(keys)
    X = np.zeros((n, m))
    for i, x in enumerate(X_rows):
        for k, v in x.items():
            X[i, k] = v
    yv = np.array(y)
    lam = np.array(prior)
    w = np.zeros(m)
    for _ in range(100):
        p = 1 / (1 + np.exp(-(X @ w)))
        H = X.T @ (X * (p * (1 - p))[:, None]) + np.diag(lam)
        step = np.linalg.solve(H, X.T @ (yv - p) - lam * w)
        w += step
        if np.max(np.abs(step)) < 1e-9:
            break
    p = 1 / (1 + np.exp(-(X @ w)))
    cov = np.linalg.inv(X.T @ (X * (p * (1 - p))[:, None]) + np.diag(lam))
    # samples: seat-games of the matchup with that card swapped (in or out)
    count = Counter()
    for a, b in games:
        for r in (a, b):
            d, o = short(r["deck"]), short(r["opp_deck"])
            for kind, cards_ in (("in", r["cards_in"]), ("out", r["cards_out"])):
                for c in set("LANDS" if (kind == "out" and lands_total and land.get(c, False)) else c for c in cards_):
                    count[(kind, d, o, c)] += 1
                    count[(kind, d, "any", c)] += 1
    # Every game swaps one for one, so only in(c) + out(c') is identified: a shift of every in effect up and every out
    # effect down fits the same. Reported contrasts (identified): out(c) against taking out an average main card
    # (copy-weighted over the registered main), and in(c) as putting c in for an average main card.
    def vec(kind, d, o, c):
        v = np.zeros(m)
        if (kind, d, None, c) in keys:
            v[keys[(kind, d, None, c)]] = 1
        if o is not None and (kind, d, o, c) in keys:
            v[keys[(kind, d, o, c)]] = 1
        return v

    out = {}
    groups = sorted({(k[1], k[2]) for k in keys if k[0] in ("in", "out") and (k[2] is not None) == matchup})
    for d, o in groups:
        main = mains[d]
        tot = sum(main.values())
        mean = np.zeros(m)
        for c, cnt in main.items():
            mean += cnt / tot * vec("out", d, o, "LANDS" if lands_total and land.get(c, False) else c)
        for k in keys:
            if k[0] not in ("in", "out") or k[1] != d or k[2] != o:
                continue
            kind, c = k[0], k[3]
            L = vec(kind, d, o, c) + (mean if kind == "in" else -mean)
            eff = float(L @ w)
            se = math.sqrt(max(float(L @ cov @ L), 0))
            oo = o if matchup else "any"
            out[f"{kind}|{d}|{oo}|{c}"] = {"kind": kind, "deck": d, "opp": oo, "card": c,
                                            "name": "lands out (per land)" if c == "LANDS" else names.get(c, c),
                                            "land": c == "LANDS" or land.get(c, False), "effect": eff, "se": se,
                                            "lo": eff - 1.96 * se, "hi": eff + 1.96 * se, "n": count[(kind, d, oo, c)]}
    return {"games": n, "ridge": ridge, "play": float(w[keys[("play",)]]) if ("play",) in keys else None,
            "effects": out}


def card_tables(eff: dict, totals: dict, min_n: int = 1) -> str:
    """Per matchup: cards good to put in, good to take out, and not to take out (log-odds per copy, 95% interval)."""
    by = defaultdict(list)
    for e in eff["effects"].values():
        by[(e["deck"], e["opp"])].append(e)
    tot = {(e["deck"], e["opp"]): e for e in totals["effects"].values() if e["card"] == "LANDS"}
    out = [f"Card effects from {eff['games']} games 2-3 (log-odds per copy, ridge {eff['ridge']}; "
           "+0.1 is about +2.5 points of win rate near 50%). Learned from results only.",
           "",
           "Every game swaps one for one, so only an (in, out) pair's sum is identified. Out effects are measured "
           "against taking out an average main card (copy-weighted): > 0 good to take out, < 0 do not take out. "
           "In effects are putting the card in for an average main card. A pair's effect is in + out.", ""]

    def row(e):
        return (f"| {e['name']}{' (land)' if e['land'] and e['card'] != 'LANDS' else ''} | {e['effect']:+.3f} | "
                f"[{e['lo']:+.2f}, {e['hi']:+.2f}] | {e['n']} |")

    for (d, o) in sorted(by, key=lambda k: (k[0], k[1] != "any", k[1])):
        es = [e for e in by[(d, o)] if e["n"] >= min_n]
        ins = sorted([e for e in es if e["kind"] == "in"], key=lambda e: -e["effect"])
        outs = [e for e in es if e["kind"] == "out"]
        good_out = sorted([e for e in outs if e["effect"] > 0], key=lambda e: -e["effect"])
        keep = sorted([e for e in outs if e["effect"] <= 0], key=lambda e: e["effect"])
        out += [f"### {d} v {o}", ""]
        for title, lst in (("Good to put in (in effect, best first)", ins),
                           ("Good to take out (out effect > 0)", good_out),
                           ("Do not take out (out effect < 0, worst first)", keep)):
            out += [f"**{title}**", "", "| card | effect | 95% | n |", "|---|---|---|---|"]
            out += [row(e) for e in lst] or ["| - | | | |"]
            out.append("")
        if (d, o) in tot:
            out += ["**Lands out, total (one coefficient per land taken out)**", "", "| card | effect | 95% | n |",
                    "|---|---|---|---|", row(tot[(d, o)]), ""]
    return "\n".join(out) + "\n"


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
    ap.add_argument("--cards-md", type=Path, help="per-matchup card effect tables")
    ap.add_argument("--ridge", type=float, default=1.0)
    a = ap.parse_args(argv)
    rows = read_csv(a.table)
    res = analyse(rows)
    cards = CardTable.load()
    mains = {short(k): v for k, v in read_mains(a.table).items()}
    eff = card_effects(rows, cards.name, cards.land, mains, a.ridge)
    totals = card_effects(rows, cards.name, cards.land, mains, a.ridge, lands_total=True)
    eff["effects"].update(card_effects(rows, cards.name, cards.land, mains, a.ridge, matchup=False)["effects"])
    totals["effects"].update(card_effects(rows, cards.name, cards.land, mains, a.ridge, lands_total=True,
                                          matchup=False)["effects"])
    res["card_effects"] = eff
    res["card_effects_lands_total"] = totals
    if a.cards_md:
        a.cards_md.write_text(card_tables(eff, totals), encoding="utf-8")
    md = markdown(res)
    print(md)
    if a.md:
        a.md.write_text(md, encoding="utf-8")
    if a.json:
        a.json.write_text(json.dumps(res, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main()
