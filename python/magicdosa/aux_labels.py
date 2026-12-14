"""Training-only auxiliary labels of encoder 12 item 4 (user 12-13): life at the next game turns and the match result.

- Life (shard schema 17, agent-core ShardWriter): `lbl_life_my_1`, `lbl_life_opp_1`, `lbl_life_my_2`, `lbl_life_opp_2`
  (the row seat's and its opponent's life /20 at the start of game turn game_turn + 1 and + 2, the last observed life
  when the game ended first; NaN unknown). Older shards have none: NaN.
- Match result: the row seat's final Bo3 result (1 win, 0.5 drawn match, 0 loss), derived here by grouping a buffer's
  shards by match (a shard is written when its game ends, before the match result exists). A match counts only when
  every game of it up to the last one is in the buffer and the match is over: a seat won two games, game 3 was played,
  or a game ended on the match clock (GameEndReason TIME: no later game). Otherwise NaN.

Neither is a model input; the heads that read them (model.PlayNet.life_out / match_logit) are not in the exported ONNX.
"""

from __future__ import annotations

from typing import Dict, Sequence, Tuple

import numpy as np

LIFE_COLUMNS = ("lbl_life_my_1", "lbl_life_opp_1", "lbl_life_my_2", "lbl_life_opp_2")
END_REASON_TIME = 8


def life_targets(table) -> np.ndarray:
    """[rows, 4] float32 life /20 targets (LIFE_COLUMNS order), NaN where unknown or the shard predates schema 17."""
    out = np.full((table.num_rows, len(LIFE_COLUMNS)), np.nan, np.float32)
    for j, c in enumerate(LIFE_COLUMNS):
        if c in table.column_names:
            out[:, j] = table.column(c).to_numpy(zero_copy_only=False).astype(np.float32)
    return out


def _col(table, name):
    return table.column(name).to_numpy(zero_copy_only=False)


def match_results(table, keys: Sequence[str]) -> np.ndarray:
    """Per row, the row seat's match result (1 / 0.5 / 0) or NaN; `keys` is each row's match key
    (finetune.match_key: run and match, so both seats' shards and every game of a match share it)."""
    keys = np.asarray(keys)
    seat = _col(table, "seat").astype(np.int64)
    game = _col(table, "game_number").astype(np.int64)
    result = _col(table, "result").astype(np.float64)
    draw = _col(table, "is_draw").astype(bool)
    reason = _col(table, "end_reason").astype(np.int64)
    # per (match, game): the winning seat (-1 drawn game), and whether the game ended on the clock
    games: Dict[str, Dict[int, Tuple[int, bool]]] = {}
    for k, g, s, r, d, e in zip(keys, game, seat, result, draw, reason):
        winner = -1 if d else (int(s) if r > 0.5 else 1 - int(s))
        games.setdefault(str(k), {})[int(g)] = (winner, int(e) == END_REASON_TIME)
    value: Dict[Tuple[str, int], float] = {}
    for k, gs in games.items():
        last = max(gs)
        if sorted(gs) != list(range(1, last + 1)):
            continue
        wins = [sum(1 for w, _ in gs.values() if w == s) for s in (0, 1)]
        over = max(wins) >= 2 or last >= 3 or gs[last][1]
        if not over:
            continue
        for s in (0, 1):
            value[(k, s)] = 1.0 if wins[s] > wins[1 - s] else 0.5 if wins[s] == wins[1 - s] else 0.0
    return np.array([value.get((str(k), int(s)), np.nan) for k, s in zip(keys, seat)], np.float32)


# ---------------------------------------------------------------------------------------------------------------------
# Opponent heads (user 12-14 "상대헤드는 넣고 지켜보자", shard schema 19): watched, never gated.
# - Next action: lbl_opp_next_kind (0 unknown, 1 cast, 2 activate, 3 land, 4 attack, 5 block, 6 none up to the end of
#   the next game turn), lbl_opp_next_card (cast and land: the card's vocabulary index), lbl_opp_next_key (activate:
#   the ability key's index). From the row seat's own event stream; passes, mana abilities and resolution choices are
#   not actions.
# - Hand: per name of the hand prior (deck group model.DECK_HAND_PRIOR), whether a copy is among the opponent's hand
#   cards hidden from the row seat (lbl_opp_hand_hidden, from the privileged block; lbl_opp_hand_valid 1 when the row
#   had one). Compared with the prior's own P(at least one copy), deck feature e12_prior_any.
# ---------------------------------------------------------------------------------------------------------------------

OPP_NEXT_COLUMNS = ("lbl_opp_next_kind", "lbl_opp_next_card", "lbl_opp_next_key")
OPP_CAST, OPP_ACTIVATE, OPP_LAND = 1, 2, 3
PRIOR_ANY = "e12_prior_any"


def opp_next_targets(table) -> np.ndarray:
    """[rows, 3] int64 (kind, card, key); kind 0 (unknown) where the shard predates schema 19."""
    out = np.zeros((table.num_rows, 3), np.int64)
    for j, c in enumerate(OPP_NEXT_COLUMNS):
        if c in table.column_names:
            out[:, j] = _col(table, c).astype(np.int64)
    return out


def opp_hand_valid(table) -> np.ndarray:
    """[rows] bool: the row has the hidden-hand label (schema 19 and a privileged record)."""
    if "lbl_opp_hand_valid" not in table.column_names:
        return np.zeros(table.num_rows, bool)
    return _col(table, "lbl_opp_hand_valid").astype(bool)


def opp_hand_labels(table, rows: np.ndarray, deck_card: np.ndarray, deck_group: np.ndarray,
                    deck_mask: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """(labels [B, D] float32, mask [B, D] bool) per deck token of `rows`: 1 when a hidden copy of the token's card is in
    the opponent's hand; masked to the hand prior's tokens of rows with the label."""
    from .model import DECK_HAND_PRIOR
    valid = opp_hand_valid(table)[rows]
    mask = deck_mask.astype(bool) & (deck_group == DECK_HAND_PRIOR) & valid[:, None]
    y = np.zeros(deck_card.shape, np.float32)
    if "lbl_opp_hand_hidden" in table.column_names:
        col = table.column("lbl_opp_hand_hidden")
        for i, r in enumerate(rows):
            if valid[i]:
                hidden = set(col[int(r)].as_py())
                y[i] = np.isin(deck_card[i], list(hidden)) if hidden else 0.0
    return y, mask


def calibration(p: np.ndarray, y: np.ndarray, bins: int = 10) -> Dict[str, float]:
    """Log-loss and ECE (equal-width bins) of probabilities `p` for 0/1 labels `y` (flat arrays)."""
    p = np.clip(np.asarray(p, np.float64), 1e-6, 1 - 1e-6)
    y = np.asarray(y, np.float64)
    if p.size == 0:
        return {"n": 0, "log_loss": float("nan"), "ece": float("nan"), "rate": float("nan")}
    ll = float(-(y * np.log(p) + (1 - y) * np.log(1 - p)).mean())
    idx = np.minimum((p * bins).astype(int), bins - 1)
    ece = 0.0
    for b in range(bins):
        m = idx == b
        if m.any():
            ece += m.mean() * abs(p[m].mean() - y[m].mean())
    return {"n": int(p.size), "log_loss": ll, "ece": float(ece), "rate": float(y.mean())}
