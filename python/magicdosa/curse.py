"""The curse curriculum of self-play (docs/handicap-mulligan.md, user decisions 2026-12-17 and 2026-12-18).

Azorius Control is far behind in its cross matchups. In self-play a share (`share`, 0.5) of its cross matches are
cursed: the OPPONENT's seat takes N forced mulligans (never Azorius's). N is kept per opponent deck and starts at
`start` (6). When Azorius has won at least `rate` (60%) of the last `window` (30) cursed GAMES against that deck at
the current N, N goes down by one (the opponent keeps one more card; user 12-18 "승률 올라가면 상대한테 한장씩 더
주자"). It never goes back up. At N = 0 the curse of that matchup is over: its matches are played without one.
A draw counts as a game, not as a win.

The curse is self-play only: never promotion, benchmark, gates, acceptance or the holdout (they never call this
module, and league.check_full_budget refuses the agent switch there). Its games train only through
`finetune --handicap-train` (train split only); the forced mulligan rows are never targets.

State (league state.json "curse"): `levels` {opponent deck: N}, `games` (one entry per cursed game of Azorius: opponent,
match key (seed), game number, N, result win / loss / draw, generation), `steps` (each change of N). Every change is
also a league event "curse-step"; league_report puts the table into progress.md.
"""

from __future__ import annotations

import math
import random
import re
from pathlib import Path
from typing import Dict, List, Optional, Sequence

DEFAULT = {
    "on": False,                    # set in the league.json of a run that uses it (user 12-17: from generation 2)
    "deck": "AzoriousControl.dck",  # the deck the curse helps; the curse is always on its opponent
    "share": 0.5,                   # share of the deck's cross matches (per opponent deck with N > 0) that are cursed
    "start": 6,                     # N of an opponent deck the first time it is cursed
    "window": 30,                   # cursed games at the current N that are judged (the most recent ones)
    "rate": 0.6,                    # win share of `deck` in the window that lowers N by one
}


def config(lg) -> Dict:
    return {**DEFAULT, **(lg.config.get("selfplay", {}).get("curse") or {})}


def on(lg) -> bool:
    return bool(config(lg)["on"])


def state(lg) -> Dict:
    st = lg.state.setdefault("curse", {})
    for k, v in (("levels", {}), ("games", []), ("steps", [])):
        st.setdefault(k, v)
    return st


def level(lg, opponent: str) -> int:
    """The current N against `opponent` (the start value the first time; recorded with a league event then)."""
    st = state(lg)
    if opponent not in st["levels"]:
        st["levels"][opponent] = int(config(lg)["start"])
        lg.event("curse-start", None, opponent=opponent, n=st["levels"][opponent])
    return int(st["levels"][opponent])


def assign(lg, piece: Sequence[tuple], seed: int, first: int) -> List[tuple]:
    """The schedule entries of a unit's matches (`piece`, (deck0, deck1) per match, match keys first..): of the
    curse deck's cross matches against each opponent deck whose N is above 0, round(share x count) of them (a seeded
    draw) get N forced mulligans on the opponent's seat, (deck0, deck1, n0, n1). The curse deck's seat is never cursed.
    Without the curriculum (or at N = 0) the entries are (deck0, deck1)."""
    out = [tuple(e[:2]) for e in piece]
    cfg = config(lg)
    if not cfg["on"]:
        return out
    deck = cfg["deck"]
    by_opp: Dict[str, List[int]] = {}
    for i, (d0, d1) in enumerate(out):
        if (d0 == deck) != (d1 == deck):
            by_opp.setdefault(d1 if d0 == deck else d0, []).append(i)
    rng = random.Random(f"curse:{seed}:{first}")
    for opp in sorted(by_opp):
        n = level(lg, opp)
        idx = by_opp[opp]
        if n <= 0:
            continue
        k = int(math.floor(float(cfg["share"]) * len(idx) + 0.5))
        for i in sorted(rng.sample(idx, k)):
            d0, d1 = out[i]
            out[i] = (d0, d1, n if d0 == opp else 0, n if d1 == opp else 0)
    return out


def read_schedule(path: str | Path) -> Dict[int, tuple]:
    """A schedule file (league.write_schedule): match -> (deck0, deck1, n0, n1)."""
    out = {}
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        p = line.split()
        if len(p) >= 3:
            out[int(p[0])] = (p[1], p[2], int(p[3]) if len(p) > 3 else 0, int(p[4]) if len(p) > 4 else 0)
    return out


def _shard_head(path: Path) -> Optional[Dict]:
    import pyarrow as pa
    import pyarrow.ipc as ipc
    try:
        with open(path, "rb") as f:
            t = ipc.open_file(pa.BufferReader(f.read())).read_all()
    except (pa.ArrowInvalid, OSError):
        return None
    if not t.num_rows:
        return None
    meta = {k.decode(): v.decode() for k, v in (t.schema.metadata or {}).items()}
    m = re.search(r"(\d+)$", meta.get("match_id", ""))
    if not m:
        return None
    draw = bool(t.column("is_draw")[0].as_py())
    return {"match": int(m.group(1)), "game": int(meta.get("game_number", "0")), "seat": int(meta.get("agent_seat", "-1")),
            "result": "draw" if draw else ("win" if float(t.column("result")[0].as_py()) >= 0.5 else "loss")}


def unit_games(lg, unit_dir: str | Path, schedule: str | Path, seed: int) -> List[Dict]:
    """The cursed games of the curse deck in a finished unit, in match and game order: read from the shards of the
    curse deck's seat (agent_seat) in the matches the schedule cursed. Match key (the seed of the match) = seed + match."""
    deck = config(lg)["deck"]
    sched = read_schedule(schedule)
    cursed = {m: e for m, e in sched.items() if e[2] or e[3]}
    out = []
    for p in sorted(Path(unit_dir).rglob("*.arrow")):
        h = _shard_head(p)
        if h is None or h["match"] not in cursed:
            continue
        d0, d1, n0, n1 = cursed[h["match"]]
        mine = 0 if d0 == deck else 1 if d1 == deck else None
        if mine is None or h["seat"] != mine:
            continue
        out.append({"opponent": d1 if mine == 0 else d0, "match_key": seed + h["match"], "game": h["game"],
                    "n": n1 if mine == 0 else n0, "result": h["result"]})
    out.sort(key=lambda g: (g["match_key"], g["game"]))
    return out


def record(lg, games: Sequence[Dict], gen: Optional[str]) -> int:
    """Adds the games not yet recorded (by match key and game: a replayed unit is not counted twice); returns how many."""
    st = state(lg)
    seen = {(g["match_key"], g["game"]) for g in st["games"]}
    new = [dict(g, generation=gen) for g in games if (g["match_key"], g["game"]) not in seen]
    st["games"].extend(new)
    return len(new)


def window(lg, opponent: str) -> List[Dict]:
    """The most recent `window` cursed games against `opponent` at its current N (fewer while there are fewer)."""
    n = state(lg)["levels"].get(opponent)
    g = [x for x in state(lg)["games"] if x["opponent"] == opponent and x["n"] == n]
    return g[-int(config(lg)["window"]):]


def decide(lg, gen: Optional[str]) -> List[Dict]:
    """One step per opponent deck at most: N - 1 where the window is full and the curse deck won at least `rate` of it.
    Returns the changes (each also a league event "curse-step" and an entry of state steps)."""
    cfg = config(lg)
    size = int(cfg["window"])
    need = math.ceil(float(cfg["rate"]) * size - 1e-9)
    changes = []
    for opp, n in sorted(state(lg)["levels"].items()):
        if n <= 0:
            continue
        w = window(lg, opp)
        wins = sum(g["result"] == "win" for g in w)
        if len(w) < size or wins < need:
            continue
        ch = {"opponent": opp, "from": n, "to": n - 1, "wins": wins, "draws": sum(g["result"] == "draw" for g in w),
              "games": len(w), "first_key": w[0]["match_key"], "last_key": w[-1]["match_key"], "generation": gen}
        state(lg)["levels"][opp] = n - 1
        state(lg)["steps"].append(ch)
        lg.event("curse-step", gen, **{k: v for k, v in ch.items() if k != "generation"})
        changes.append(ch)
    return changes


def markdown(lg) -> str:
    """The progress.md section: per opponent deck the current N, the window at N, and every step so far."""
    st = lg.state.get("curse")
    if not st or not st.get("levels"):
        return ""
    cfg = config(lg)
    lines = ["", f"## Curse curriculum ({Path(cfg['deck']).stem})", "",
             f"Opponent's forced mulligans N; N - 1 when {Path(cfg['deck']).stem} wins {100 * cfg['rate']:.0f}% of the "
             f"last {cfg['window']} cursed games at N (draws count as games, not wins); never back up; N = 0 ends it.",
             "", "| opponent | N now | games at N | wins in window | cursed games in all |",
             "| --- | ---: | ---: | ---: | ---: |"]
    for opp, n in sorted(st["levels"].items()):
        w = [g for g in st["games"] if g["opponent"] == opp and g["n"] == n][-int(cfg["window"]):]
        at_n = sum(1 for g in st["games"] if g["opponent"] == opp and g["n"] == n)
        total = sum(1 for g in st["games"] if g["opponent"] == opp)
        lines.append(f"| {Path(opp).stem} | {n}{' (over)' if n <= 0 else ''} | {at_n} | "
                     f"{sum(g['result'] == 'win' for g in w)}/{len(w)} | {total} |")
    if st.get("steps"):
        lines += ["", "| step | opponent | N | wins / window | match keys | generation |",
                  "| ---: | --- | --- | ---: | --- | --- |"]
        for i, s in enumerate(st["steps"], 1):
            lines.append(f"| {i} | {Path(s['opponent']).stem} | {s['from']} → {s['to']} | {s['wins']}/{s['games']} | "
                         f"{s['first_key']}–{s['last_key']} | {s.get('generation') or ''} |")
    return "\n".join(lines) + "\n"


def write_markdown(lg) -> Path:
    """<league root>/curse.md: the progress.md section, rewritten at every change of N (and at the first record)."""
    f = Path(lg.root) / "curse.md"
    f.write_text("# Curse curriculum\n" + (markdown(lg) or "\nno cursed games yet\n"), encoding="utf-8")
    return f
