"""Auxiliary "outcome within a horizon" target and the per-turn-bucket value report (directive 2026-11-30,
"시간대별 승패 보조 헤드와 턴 구간별 가치 정확도").

Early positions have a distant, noisy win/loss signal, so the value head learns them last. The auxiliary head predicts
how soon the game ends and who wins it, which does not depend on how the game is won, to speed up learning of the
shared encoder. It is a training-only head: agent-core never reads it, so it is not in the exported ONNX.

Classes (`N_CLASSES` = 9), from the deciding seat's view (the seat the value head is for, the row's `seat`):
    2*i + 0  the deciding seat wins, game ends in interval i
    2*i + 1  the opponent wins, game ends in interval i
    8        draw (counts as "not over" at every horizon)
with intervals i = 0..3 over d = (game's last turn) - (decision's game turn) + 1, the number of game turns from the
current one (counted as the first) to the one the game ends in: (0,2], (2,4], (4,8], after 8. Game turns count both
players' turns (Forge's turn counter, the unit of the behaviour metrics). The head outputs one softmax over the 9
classes; P(win within k) for k = 2, 4, 8 is the sum of the win classes of the intervals up to k, so a shorter
horizon's win (or loss) probability can never exceed a longer one's. The loss is the cross-entropy over the 9 classes;
the per-k three-class distributions (win within k / opponent wins within k / not over) are coarsenings of it.

Targets come from the shard columns `turns` (the game's last turn), `result` / `is_draw` and the global feature
`turn` (min(40, game turn) / 40, Encoder.java). A shard is one game, so nothing carries over between games of a Bo3
match. A row whose turn feature is at the cap (40) in a game longer than 40 turns has an unknown distance; it gets no
auxiliary target unless every possible distance gives the same class.

The per-turn-bucket report uses the deciding seat's OWN turn count (not game turns): the number of that seat's turns
begun so far, ceil(t / 2) on the play and floor(t / 2) on the draw for game turn t. Buckets 1-3, 4-6, 7+; rows before
the seat's first turn (own count 0: pregame decisions, the opponent's first turn when on the draw) are in 1-3.
"""

from __future__ import annotations

from typing import Dict, Sequence

import numpy as np
import pyarrow as pa

from . import shards

HORIZONS = (2, 4, 8)
EDGES = (2, 4, 8)                 # interval upper ends; interval 3 is "after 8"
N_CLASSES = 2 * (len(EDGES) + 1) + 1
DRAW_CLASS = N_CLASSES - 1
NO_TARGET = -1
TURN_SCALE = 40                   # Encoder.java: global "turn" = min(40, game turn) / 40
OWN_TURN_BUCKETS = ((0, 3, "1-3"), (4, 6, "4-6"), (7, 10 ** 6, "7+"))


def _global(table: pa.Table, name: str) -> np.ndarray:
    names = shards.feature_names(table, "global")
    col = table.column("global").combine_chunks()
    flat = col.flatten().to_numpy(zero_copy_only=False)
    return flat.reshape(table.num_rows, len(names))[:, names.index(name)]


def game_turns(table: pa.Table) -> np.ndarray:
    """Per row: the decision's game turn as the encoder saw it (0 before turn 1, capped at 40)."""
    return np.rint(_global(table, "turn") * TURN_SCALE).astype(np.int64)


def own_turns(table: pa.Table) -> np.ndarray:
    """Per row: how many of the deciding seat's own turns have begun (on the play ceil(t/2), on the draw floor(t/2))."""
    t = game_turns(table)
    play = _global(table, "on_the_play") > 0.5
    return np.where(play, (t + 1) // 2, t // 2)


def interval(d: np.ndarray) -> np.ndarray:
    """Interval index 0..3 of a distance d >= 1 in game turns."""
    return np.searchsorted(np.asarray(EDGES), d, side="left")


def targets(table: pa.Table) -> np.ndarray:
    """Per row: the auxiliary class (0..8), or NO_TARGET when the distance is unknown (turn at the encoder's cap)."""
    t = game_turns(table)
    last = table.column("turns").to_numpy().astype(np.int64)
    win = table.column("result").to_numpy() > 0.5
    draw = table.column("is_draw").to_numpy(zero_copy_only=False).astype(bool)
    d = np.maximum(last - t + 1, 1)
    i = interval(d)
    # capped rows: the true turn is anywhere in [40, last]; the class is known only if d's interval is the same for all
    capped = t >= TURN_SCALE
    i_far = interval(np.maximum(last - TURN_SCALE + 1, 1))
    known = ~capped | (i_far == interval(np.ones_like(d)))
    cls = 2 * i + np.where(win, 0, 1)
    cls = np.where(draw, DRAW_CLASS, cls)
    return np.where(draw | known, cls, NO_TARGET).astype(np.int64)


def cumulative(probs: np.ndarray) -> Dict[int, np.ndarray]:
    """{k: [rows, 3]} of (win within k, opponent wins within k, not over) from the 9-class probabilities."""
    out = {}
    for j, k in enumerate(HORIZONS):
        win = probs[:, 0:2 * (j + 1):2].sum(1)
        loss = probs[:, 1:2 * (j + 1):2].sum(1)
        out[k] = np.stack([win, loss, np.clip(1 - win - loss, 0, 1)], axis=1)
    return out


def class_at(cls: np.ndarray, k: int) -> np.ndarray:
    """The three-class label at horizon k (0 win within k, 1 opponent wins within k, 2 not over) of 9-class labels."""
    j = HORIZONS.index(k)
    within = (cls != DRAW_CLASS) & (cls // 2 <= j)
    return np.where(within, cls % 2, 2)


def _ece(p: np.ndarray, y: np.ndarray, bins: int = 10) -> float:
    idx = np.minimum((p * bins).astype(int), bins - 1)
    e = 0.0
    for b in range(bins):
        s = idx == b
        if s.any():
            e += s.mean() * abs(float(p[s].mean()) - float(y[s].mean()))
    return float(e)


def horizon_errors(probs: np.ndarray, cls: np.ndarray) -> Dict[str, Dict[str, float]]:
    """Per horizon k: three-class log loss, base-rate log loss (the class frequencies of these rows), the outcome
    rates, and the ECE of P(win within k) and P(opponent wins within k) as binary events."""
    keep = cls != NO_TARGET
    probs, cls = probs[keep], cls[keep]
    out: Dict[str, Dict[str, float]] = {}
    if not len(cls):
        return out
    for k, p in cumulative(probs).items():
        y = class_at(cls, k)
        q = np.clip(p[np.arange(len(y)), y], 1e-7, 1)
        rate = np.bincount(y, minlength=3) / len(y)
        base = -float(np.log(np.clip(rate[y], 1e-7, 1)).mean())
        out[str(k)] = {"rows": int(len(y)), "log_loss": float(-np.log(q).mean()), "base_log_loss": base,
                       "rate_win": float(rate[0]), "rate_loss": float(rate[1]), "rate_not_over": float(rate[2]),
                       "ece_win": _ece(p[:, 0], (y == 0).astype(float)),
                       "ece_loss": _ece(p[:, 1], (y == 1).astype(float))}
    return out


def bucket_of(own: np.ndarray) -> np.ndarray:
    out = np.empty(len(own), dtype=object)
    for lo, hi, name in OWN_TURN_BUCKETS:
        out[(own >= lo) & (own <= hi)] = name
    return out


def value_by_bucket(v: np.ndarray, y: np.ndarray, own: np.ndarray) -> Dict[str, Dict[str, float]]:
    """Value BCE / Brier / ECE / AUC per own-turn bucket."""
    from .finetune import auc
    from .measure import value_errors
    out = {}
    for lo, hi, name in OWN_TURN_BUCKETS:
        s = (own >= lo) & (own <= hi)
        out[name] = {**value_errors(v[s], y[s]), "auc": auc(v[s], y[s]) if s.any() else float("nan")}
    return out


def aux_by_bucket(probs: np.ndarray, cls: np.ndarray, own: np.ndarray) -> Dict[str, Dict[str, Dict[str, float]]]:
    """horizon_errors overall ("all") and per own-turn bucket."""
    out = {"all": horizon_errors(probs, cls)}
    for lo, hi, name in OWN_TURN_BUCKETS:
        s = (own >= lo) & (own <= hi)
        out[name] = horizon_errors(probs[s], cls[s])
    return out


def draw_rate(cls: Sequence[int]) -> float:
    c = np.asarray(cls)
    c = c[c != NO_TARGET]
    return float((c == DRAW_CLASS).mean()) if len(c) else float("nan")
