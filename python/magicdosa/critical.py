"""Automatic selection of critical positions from finished self-play shards (offline, read-only).

Design: docs/critical-positions.md. Nothing here runs in the decision path or in training; the selector reads the
search results the agent already wrote (root value, per-candidate visits, Q, prior logits, per-deal statistics)
and the game result, and names decisions worth a second look. No card lists, no hand rules: every criterion is a
number computed from search output and outcome.

Criteria (one seat's searched decisions of one game; `v` = search_root_value, `z` = game result for that seat,
1 win / 0 loss / .5 draw):

- ``closing``  lost (or drawn) game whose root value reached ``closing_v``: the last ``closing_k`` decisions with
  v >= closing_v (the failed conversion).
- ``drop``     the root value at the next own searched decision in the same game turn fell by >= ``drop``
  (what we just did, or what it revealed, cost value).
- ``surprise`` KL(visit ratio || prior softmax) >= ``surprise_kl`` nats (KataGo's policy surprise: the search
  disagrees with the net).
- ``error``    |z - v| >= ``error_abs``; the last ``error_k`` such decisions per game (confident value mistakes,
  either side of the result).
- ``close``    the two best visited arms by Q are within ``close_se`` standard errors of each other (per-deal
  variance) and that standard error is at least ``close_se_min``: the answer is unsettled at this budget and the
  arms may differ by points, an in-shard proxy for "a larger budget may answer differently".
- ``delay``    the root value first reached ``delay_v`` at game turn T, the game went on for >= ``delay_turns``
  more game turns: the first searched decision of every own turn from T on with v >= delay_v, at most
  ``delay_k`` (slow or missed conversion, also in games that were won).
"""
from __future__ import annotations

import collections
import dataclasses
import math
from pathlib import Path

import numpy as np
import pyarrow.ipc as ipc

COLUMNS = ["decision_id", "row_kind", "search_ran", "search_root_value", "game_turn", "acting_seat", "chosen",
           "visit_ratio", "cand_prior", "cand_q", "cand_visits", "cand_deals_n", "cand_deals_var",
           "result", "is_draw"]
CRITERIA = ("closing", "drop", "surprise", "error", "close", "delay")


@dataclasses.dataclass
class Params:
    closing_v: float = 0.7
    closing_k: int = 5
    drop: float = 0.15
    surprise_kl: float = 0.5
    error_abs: float = 0.8
    error_k: int = 5
    close_se: float = 1.0
    close_se_min: float = 0.03         # only roots whose top-two difference is this uncertain
    close_band: tuple = (0.0, 1.0)     # only roots whose value lies in this band
    delay_v: float = 0.9
    delay_turns: int = 4
    delay_k: int = 5


@dataclasses.dataclass
class Decision:
    d: int
    turn: int
    v: float
    kl: float
    gap: float         # |Q1 - Q2| of the two best visited arms by Q (inf when fewer than two)
    se: float          # standard error of that difference from the per-deal variances (0 when unknown)


@dataclasses.dataclass
class Game:
    name: str          # shard file stem, e.g. se12-gen1a-78-g1
    seat: int
    z: float           # 1 win, 0 loss, .5 draw
    decisions: list


def _softmax(x):
    x = np.asarray(x, np.float64)
    e = np.exp(x - x.max())
    return e / e.sum()


def kl_surprise(visit_ratio, prior_logits) -> float:
    """KL(visit ratio || softmax(prior logits)) in nats; 0 when there is nothing to compare."""
    if len(visit_ratio) < 2 or len(prior_logits) != len(visit_ratio):
        return 0.0
    p = np.asarray(visit_ratio, np.float64)
    if p.sum() <= 0:
        return 0.0
    p = p / p.sum()
    q = _softmax(prior_logits)
    m = p > 0
    return float(np.sum(p[m] * np.log(p[m] / np.maximum(q[m], 1e-12))))


def top_two_gap(q, visits, deals_n, deals_var) -> tuple:
    """(|Q1 - Q2|, SE of the difference) for the two best visited candidates by Q; (inf, 0) with fewer than two."""
    idx = [i for i in range(len(q)) if i < len(visits) and visits[i] > 0 and not math.isnan(q[i])]
    if len(idx) < 2:
        return math.inf, 0.0
    idx.sort(key=lambda i: -q[i])
    a, b = idx[0], idx[1]
    se2 = 0.0
    for i in (a, b):
        n = deals_n[i] if i < len(deals_n) else 0
        var = deals_var[i] if i < len(deals_var) else 0.0
        se2 += var / n if n > 0 else 0.0
    return abs(q[a] - q[b]), math.sqrt(se2)


def load(path) -> Game | None:
    """One seat's view of one game from its shard; None when the shard has no searched decision."""
    reader = ipc.open_file(str(path))
    seat = int(reader.schema.metadata.get(b"agent_seat", b"-1"))
    t = reader.read_all().select(COLUMNS)
    rows = t.to_pylist()
    if not rows:
        return None
    z = 0.5 if rows[0]["is_draw"] else float(rows[0]["result"])
    out = []
    for r in rows:
        if r["row_kind"] != 0 or not r["search_ran"] or r["search_root_value"] is None:
            continue
        if r["acting_seat"] != seat:
            continue
        gap, se = top_two_gap(r["cand_q"], r["cand_visits"], r["cand_deals_n"], r["cand_deals_var"])
        out.append(Decision(d=r["decision_id"], turn=r["game_turn"], v=float(r["search_root_value"]),
                            kl=kl_surprise(r["visit_ratio"], r["cand_prior"]), gap=gap, se=se))
    if not out:
        return None
    return Game(name=Path(path).stem, seat=seat, z=z, decisions=out)


def select(g: Game, p: Params = Params()) -> dict:
    """Criterion name -> set of selected decision ids for one seat of one game."""
    ds = g.decisions
    sel = {c: set() for c in CRITERIA}
    if g.z < 1.0 and any(x.v >= p.closing_v for x in ds):
        sel["closing"] = {x.d for x in [x for x in ds if x.v >= p.closing_v][-p.closing_k:]}
    for a, b in zip(ds, ds[1:]):
        if a.turn == b.turn and b.v - a.v <= -p.drop:
            sel["drop"].add(a.d)
    sel["surprise"] = {x.d for x in ds if x.kl >= p.surprise_kl}
    sel["error"] = {x.d for x in [x for x in ds if abs(g.z - x.v) >= p.error_abs][-p.error_k:]}
    lo, hi = p.close_band
    sel["close"] = {x.d for x in ds if x.se >= p.close_se_min and x.gap <= p.close_se * x.se and lo <= x.v <= hi}
    first = next((x for x in ds if x.v >= p.delay_v), None)
    if first is not None and ds[-1].turn - first.turn >= p.delay_turns:
        seen, picks = set(), []
        for x in ds:
            if x.turn >= first.turn and x.v >= p.delay_v and x.turn not in seen:
                seen.add(x.turn)
                picks.append(x.d)
        sel["delay"] = set(picks[:p.delay_k])
    return sel


def union(sel: dict, names=CRITERIA) -> set:
    out = set()
    for n in names:
        out |= sel.get(n, set())
    return out


def turns_of(g: Game, ids) -> set:
    by = {x.d: x.turn for x in g.decisions}
    return {by[d] for d in ids if d in by}


def volume(games, p: Params = Params()) -> dict:
    """Per criterion (and 'any'): selected decisions, share of searched decisions, per seat-game, games touched."""
    tot = collections.Counter()
    touched = collections.Counter()
    n_dec = 0
    for g in games:
        s = select(g, p)
        n_dec += len(g.decisions)
        for c in CRITERIA:
            tot[c] += len(s[c])
            touched[c] += bool(s[c])
        u = union(s)
        tot["any"] += len(u)
        touched["any"] += bool(u)
    n = max(1, len(games))
    return {c: {"selected": tot[c], "share": tot[c] / max(1, n_dec), "per_seat_game": tot[c] / n,
                "seat_games": touched[c] / n} for c in (*CRITERIA, "any")} | {"_decisions": n_dec, "_seat_games": n}
