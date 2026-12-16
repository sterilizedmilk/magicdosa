"""Mulligan metrics per generation (user decision 2026-12-07: the value network makes the mulligan decisions although
the gen0 start-position calibration check failed; we watch these numbers per generation, observation only, no alarm).

Three sources, each optional, merged into <league>/generations/<name>/pregame.json; the table over every generation
is <league>/pregame-trend.md (and a section of progress.md, league_report):

- **start values** (`holdout`): the generation's value head on the start positions of the league holdout (Forge AI
  games, never trained on): MULLIGAN and PLAY_OR_DRAW requests, the value of the position as it is against the
  seat's result. ECE overall and per start bucket (on the play / on the draw x hand 7 / 6 / <=5), as the gen0
  check 5c-1 (K1) measured it.
- **Forge AI agreement** (`calibration`): agent-core's PregameCalibration TSV (the module's keep / mulligan on the same
  held-out Forge AI hands): module and Forge AI mulligan share per hand size, agreement.
- **play** (`play`): the generation's own games (the self-play it played as champion): mulligan share per hand size,
  the seat's win rate after keeping 7 against after a mulligan, on the play and on the draw.

    python -m magicdosa.league pregame-metrics <root> <generation> [--calibration rows.tsv] [--play run ...]
"""
from __future__ import annotations

import csv
import glob
import json
import os
from collections import defaultdict
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence

import numpy as np

D_MULLIGAN, D_PLAY_OR_DRAW = 9, 11
T_OBJECT = 2
ZONE_HAND = 2
HANDS = ("7", "6", "<=5")


def hand_label(n: int) -> str:
    return "7" if n >= 7 else "6" if n == 6 else "<=5"


def bucket(on_play: bool, hand: int) -> str:
    return f"{'play' if on_play else 'draw'} {hand_label(hand)}"


BUCKETS = tuple(f"{s} {h}" for s in ("play", "draw") for h in HANDS)


def land_tokens(game, r: int, land: int) -> set:
    """Token indices at row r that carry the attribute string `land` (the vocabulary index of "type:Land")."""
    return {int(tk) for tk, st in zip(game.attr_tok.get(r), game.attr_str.get(r)) if int(st) == land}


def land_index() -> Optional[int]:
    """The vocabulary index of the "type:Land" attribute string (playaudit.Names), None if the vocabulary lacks it."""
    from .playaudit import Names
    return Names().string.get("type:Land")


LAND_GROUPS = (("0-1", 0, 1), ("2-5", 2, 5), ("6-7", 6, 7))


def start_rows(game, land: Optional[int] = None) -> List[Dict]:
    """The first row of each MULLIGAN and PLAY_OR_DRAW decision of a shard (playaudit.Game): row, seat, decision type,
    hand size (the seat's hand cards), lands in hand (with `land`, the vocabulary index of the "type:Land" attribute
    string), on the play, keep (MULLIGAN: the chosen candidate keeps), result (1 won, 0 lost; drawn games are left
    out)."""
    out, seen = [], set()
    for r in range(game.n):
        dt = int(game.dtype[r])
        if dt not in (D_MULLIGAN, D_PLAY_OR_DRAW) or game.is_draw[r]:
            continue
        key = (int(game.seat[r]), int(game.decision_id[r]))
        if key in seen:
            continue
        seen.add(key)
        cards = [i for i, k in enumerate(game.tkind.get(r)) if k == T_OBJECT and game.tv(r, i, "mine") > 0.5
                 and game.tv(r, i, f"zone_{ZONE_HAND}") > 0.5]
        hand = len(cards)
        lands = None
        if land is not None:
            lt = land_tokens(game, r, land)
            lands = sum(1 for i in cards if i in lt)
        keep = None
        if dt == D_MULLIGAN:
            ch = int(game.chosen[r])
            if 0 <= ch < len(game.ckind.get(r)):
                keep = game.cv(r, ch, "keep") > 0.5
        explored = getattr(game, "mull_explored", None)
        out.append({"row": r, "seat": key[0], "decision": key[1], "type": dt, "hand": hand, "lands": lands,
                    "on_play": game.gv(r, "on_the_play") > 0.5, "keep": keep, "result": int(game.result[r] > 0.5),
                    "decider": int(game.decider[r]), "explored": bool(explored is not None and explored[r] == 1),
                    # PLAY_OR_DRAW: the chosen candidate plays first (candidate 0 is "play")
                    "play_chosen": (int(game.chosen[r]) == 0) if dt == D_PLAY_OR_DRAW else None})
    return out


def _cells(v: np.ndarray, y: np.ndarray, keys: Sequence[str], min_rows: int) -> Dict[str, Dict]:
    out = {}
    for b in BUCKETS:
        sel = np.array([k == b for k in keys], dtype=bool)
        n = int(sel.sum())
        if n:
            mv, wr = float(v[sel].mean()), float(y[sel].mean())
            out[b] = {"rows": n, "mean_v": mv, "win_rate": wr, "gap": mv - wr, "counts": n >= min_rows}
    return out


def start_values(checkpoint: str | Path, tables, min_rows: int = 100) -> Dict:
    """The value head on the holdout's start positions (start_rows) against the seat's result: ECE overall (10 bins,
    measure.value_errors, MULLIGAN and PLAY_OR_DRAW rows) and per start bucket of the MULLIGAN rows (rows, mean value,
    win rate, gap; `counts` from min_rows rows). The shards hold the request as agent-core encoded it live (with the
    summaries it attached), which is what PregameValue values."""
    import torch
    from . import finetune, shards
    from .measure import value_errors
    from .model import to_tensors
    from .playaudit import Game
    net, _ = finetune.load_net(checkpoint)
    net.eval()
    vs, ys, keys = [], [], []
    with torch.no_grad():
        for t in tables:
            if t.num_rows == 0:
                continue
            rows = start_rows(Game(t))
            if not rows:
                continue
            idx = np.array([s["row"] for s in rows])
            _, v, _ = net(to_tensors(shards.training_batch(t, idx)["inputs"]))
            vs.append(v.numpy())
            ys.append(np.array([s["result"] for s in rows], dtype=np.float64))
            # cells from MULLIGAN rows only: a PLAY_OR_DRAW request comes before the hands are dealt
            keys += [bucket(s["on_play"], s["hand"]) if s["type"] == D_MULLIGAN else "play or draw" for s in rows]
    if not vs:
        return {"rows": 0}
    v, y = np.concatenate(vs).astype(np.float64), np.concatenate(ys)
    return {**value_errors(v, y), "auc": finetune.auc(v, y), "cells": _cells(v, y, keys, min_rows)}


def calibration(tsv: str | Path) -> Dict:
    """Module against Forge AI on the same hands (PregameCalibration TSV): per hand size the requests, Forge AI's and
    the module's mulligan share and their agreement; play share on PLAY_OR_DRAW."""
    rows = [r for r in csv.DictReader(open(tsv, encoding="utf-8"), delimiter="\t")]
    mull = [r for r in rows if r["type"] == "MULLIGAN" and r["teacher"] in ("keep", "mulligan")]
    out: Dict = {"requests": len(mull), "by_hand": {}}
    for h in HANDS:
        x = [r for r in mull if hand_label(int(r["hand_size"])) == h]
        if x:
            out["by_hand"][h] = {"requests": len(x),
                                 "forge_ai_mulligan": sum(r["teacher"] == "mulligan" for r in x) / len(x),
                                 "module_mulligan": sum(r["module"] == "mulligan" for r in x) / len(x),
                                 "agree": sum(r["teacher"] == r["module"] for r in x) / len(x)}
    if mull:
        out["agree"] = sum(r["teacher"] == r["module"] for r in mull) / len(mull)
    pd = [r for r in rows if r["type"] == "PLAY_OR_DRAW"]
    if pd:
        out["module_play"] = sum(r["module"] == "play" for r in pd) / len(pd)
    return out


def play(paths: Iterable[str], deciders: Optional[Sequence[int]] = None) -> Dict:
    """The generation's own games: per hand size the MULLIGAN decisions and the mulligan share; the mulligan share of
    7-card hands by lands (0-1 / 2-5 / 6-7, a land-light keep shows here); per seat-game the hand it kept, and the win
    rate after keeping 7 against after one or more mulligans, overall and on the play / draw."""
    from . import shards
    from .playaudit import Game
    land = land_index()

    def games_of():
        for p in paths:
            try:
                t = shards.read_shard(p)
            except Exception:  # an empty or unreadable shard (a crashed game) is left out of an observation
                continue
            if t.num_rows:
                yield Game(t, p)
    return play_games(games_of(), deciders, land)


def play_games(games_in: Iterable, deciders: Optional[Sequence[int]] = None, land: Optional[int] = None) -> Dict:
    """play() over playaudit.Game objects (or anything with the same row accessors)."""
    dec: Dict[str, List[int]] = defaultdict(lambda: [0, 0])          # hand -> [decisions, mulligans]
    by_lands: Dict[str, List[int]] = defaultdict(lambda: [0, 0])     # 7-card hands: land group -> [decisions, mulligans]
    kept: Dict[str, List[int]] = defaultdict(lambda: [0, 0])         # "7" / "mulligan" (+ " play"/" draw") -> [n, wins]
    seat_games = [0, 0]  # the deciders' seat-games [all, on the play]: how often they sit first, whoever chose
    chose = [0, 0]  # PLAY_OR_DRAW decisions of the deciders: [decisions, chose to play first] (2026-12-17, per generation)
    explored = 0   # exploration mulligans (2026-12-08): not the module's choice, left out of the mulligan shares
    games = 0
    for g in games_in:
        games += 1
        final: Dict[int, Dict] = {}
        for s in start_rows(g, land):
            if s["type"] == D_PLAY_OR_DRAW and s["play_chosen"] is not None and not (deciders and s["decider"] not in deciders):
                chose[0] += 1
                chose[1] += bool(s["play_chosen"])
            if s["type"] != D_MULLIGAN or s["keep"] is None or (deciders and s["decider"] not in deciders):
                continue
            if s.get("explored"):
                explored += 1
                continue
            c = dec[hand_label(s["hand"])]
            c[0] += 1
            c[1] += not s["keep"]
            if s["hand"] >= 7 and s["lands"] is not None:
                for name, lo, hi in LAND_GROUPS:
                    if lo <= s["lands"] <= hi:
                        by_lands[name][0] += 1
                        by_lands[name][1] += not s["keep"]
            if s["keep"]:
                final[s["seat"]] = s
        for s in final.values():
            seat_games[0] += 1
            seat_games[1] += bool(s["on_play"])
            k = "7" if s["hand"] >= 7 else "mulligan"
            for key in (k, f"{k} {'play' if s['on_play'] else 'draw'}"):
                kept[key][0] += 1
                kept[key][1] += s["result"]
    return {"games": games, "explored_mulligans": explored,
            "play_choice": {"decisions": chose[0], "play": chose[1], "share": chose[1] / chose[0] if chose[0] else None},
            "on_play_games": {"seat_games": seat_games[0], "on_play": seat_games[1],
                              "share": seat_games[1] / seat_games[0] if seat_games[0] else None},
            "by_hand": {h: {"decisions": dec[h][0], "mulligan": dec[h][1] / dec[h][0]} for h in HANDS if dec[h][0]},
            "seven_by_lands": {k: {"decisions": n, "mulligan": m / n} for k, (n, m) in by_lands.items() if n},
            "kept": {k: {"seat_games": n, "win_rate": w / n} for k, (n, w) in sorted(kept.items()) if n}}


def run_shards(runs: Sequence[str | Path]) -> List[str]:
    out = []
    for r in runs:
        out += sorted(glob.glob(os.path.join(str(r), "**", "*.arrow"), recursive=True))
    return out


def update(gen_dir: Path, name: str, **parts) -> Dict:
    """Merge the given parts (start_values / calibration / play) into <gen_dir>/pregame.json."""
    f = gen_dir / "pregame.json"
    cur = json.loads(f.read_text(encoding="utf-8")) if f.exists() else {"generation": name}
    cur.update({k: v for k, v in parts.items() if v is not None})
    f.write_text(json.dumps(cur, indent=1), encoding="utf-8")
    return cur


def _p(x, pct: bool = True) -> str:
    if x is None:
        return "-"
    return f"{100 * x:.1f}%" if pct else f"{x:.3f}"


def trend_rows(gens: Iterable[tuple]) -> List[str]:
    """Markdown table rows, one per (name, pregame.json dict)."""
    lines = []
    for g, d in gens:
        sv, cal, pl = d.get("start_values") or {}, d.get("calibration") or {}, d.get("play") or {}
        cells = sv.get("cells") or {}
        gaps = " / ".join(f"{cells[b]['gap']:+.3f}" if b in cells else "-" for b in BUCKETS)
        ch = cal.get("by_hand") or {}
        cal_s = " / ".join(f"{_p(ch[h]['module_mulligan'])} vs {_p(ch[h]['forge_ai_mulligan'])}" if h in ch else "-"
                           for h in HANDS)
        ph = pl.get("by_hand") or {}
        play_s = " / ".join(_p(ph[h]["mulligan"]) if h in ph else "-" for h in HANDS)
        bl = pl.get("seven_by_lands") or {}
        lands_s = " / ".join(_p(bl[k]["mulligan"]) if k in bl else "-" for k, _, _ in LAND_GROUPS)
        kp = pl.get("kept") or {}
        kept_s = " / ".join(f"{_p(kp[k]['win_rate'])} ({kp[k]['seat_games']})" if k in kp else "-"
                            for k in ("7", "mulligan"))
        pc, og = pl.get("play_choice") or {}, pl.get("on_play_games") or {}
        pd_s = f"{_p(pc.get('share'))} ({pc.get('decisions', 0)}) / {_p(og.get('share'))} ({og.get('seat_games', 0)})" \
            if pc or og else "-"
        lines.append(f"| {g} | {_p(sv.get('ece'), False)} | {gaps} | {cal_s} | {_p(cal.get('agree'))} | {play_s} | "
                     f"{lands_s} | {kept_s} | {pd_s} |")
    return lines


HEADER = ["| generation | start ECE | gap (mean v - win rate) play 7 / 6 / <=5, draw 7 / 6 / <=5 | mulligan share "
          "module vs Forge AI, hands 7 / 6 / <=5 | agreement | own games: mulligan share 7 / 6 / <=5 | own games: "
          "mulligan share of 7-card hands with 0-1 / 2-5 / 6-7 lands | own games: win rate after keeping 7 / after a "
          "mulligan (seat-games) | own games: chose to play first (choices) / seat-games on the play |",
          "| --- | ---: | --- | --- | ---: | --- | --- | --- | --- |"]

INTRO = ("Mulligan metrics per generation (user decision 2026-12-07: the value network decides mulligans, bottom cards "
         "and play or draw; observation only, no alarm reads this table). Start ECE and gaps: the generation's value "
         "head on the holdout's start positions (MULLIGAN and PLAY_OR_DRAW requests of Forge AI games) against the "
         "seat's result, per bucket (on the play / on the draw x hand size). Module vs Forge AI: agent-core "
         "PregameCalibration on held-out Forge AI hands (the module's answer and Forge AI's on the same request). "
         "Own games: the self-play the generation played as champion. Code: magicdosa/pregame_metrics.py.")


def write_trend(root: Path, gens: Sequence[str], gen_dir) -> str:
    rows = [(g, json.loads((gen_dir(g) / "pregame.json").read_text(encoding="utf-8")))
            for g in gens if (gen_dir(g) / "pregame.json").exists()]
    text = "\n".join(["# Mulligan trend", "", INTRO, ""] + HEADER + trend_rows(rows)) + "\n"
    (root / "pregame-trend.md").write_text(text, encoding="utf-8")
    return text


# ---------------- exploration mulligans actually played (2026-12-13 mulligan calibration review, defect D)

EXPLORE_MIN_ROWS = 60   # value-network MULLIGAN rows a run needs before 0 explored is an alarm: 0.9^60 < 0.002


def explore_problems(runs: Sequence[str | Path], p: float, min_rows: int = EXPLORE_MIN_ROWS) -> List[str]:
    """Self-play runs that did not play the exploration mulligans the league expects (selfplay.explore_mulligan `p` >
    0). The gen1-2x / x4b3 / x4b4 runs (12-09/10) were launched by hand from a command line copied before the 12-08
    decision: no -Dmagicdosa.pregame.exploreMulligan, so every mulligan of the data was chosen and none explored.
    A shard that records its agent-core's setting (meta pregame_explore_mulligan, 2026-12-13) is checked against `p`
    (when its value-network pregame was on); an older one of shard schema 15 or later by its rows (no explored mulligan
    among at least `min_rows` value-network MULLIGAN rows of the run). Shards before schema 15 had no exploration."""
    import pyarrow as pa
    from pyarrow import ipc
    out = []
    if p <= 0:
        return out
    for run in runs:
        wrong, rows, explored = {}, 0, 0
        for path in run_shards([run]):
            with open(path, "rb") as f:
                data = f.read()
            try:
                table = ipc.open_file(pa.BufferReader(data)).read_all()
            except pa.ArrowInvalid:
                continue   # not a shard this check can read (training's reader refuses it on its own)
            meta = {k.decode(): v.decode() for k, v in (table.schema.metadata or {}).items()}
            if "pregame_explore_mulligan" in meta:
                if meta.get("pregame_value_network") == "true" and abs(float(meta["pregame_explore_mulligan"]) - p) > 1e-9:
                    wrong[meta["pregame_explore_mulligan"]] = wrong.get(meta["pregame_explore_mulligan"], 0) + 1
                continue
            if int(meta.get("shard_schema_version", "1")) < 15 or "mull_explored" not in table.column_names:
                continue
            module = (table.column("decision_type").to_numpy() == D_MULLIGAN) \
                & ~np.isnan(table.column("mull_keep").to_numpy(zero_copy_only=False).astype(np.float64))
            rows += int(module.sum())
            explored += int((table.column("mull_explored").to_numpy()[module] == 1).sum())
        for v, n in sorted(wrong.items()):
            out.append(f"{run}: {n} shards played with exploreMulligan={v}, league selfplay.explore_mulligan={p:g}")
        if rows >= min_rows and explored == 0:
            out.append(f"{run}: 0 exploration mulligans in {rows} value-network MULLIGAN rows (expected about "
                       f"{p * rows:.0f} at selfplay.explore_mulligan={p:g}); was the run launched without "
                       f"-Dmagicdosa.pregame.exploreMulligan?")
    return out
