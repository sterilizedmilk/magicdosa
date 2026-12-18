"""Sideboarding table from self-play shards (match module data; docs/sideboard-learning.md).

One row per (game, seat) of every game 2 and 3: the seat's deck and the opponent's, the swaps the seat made against its
registered main deck (in and out by oracle_id), how many lands went out, the opponent's swaps, play/draw, the game result
and the match result. Nothing is classified by hand: a card is a land when Forge's card rules say so (agent-core's
card-costs.tsv, built by runner/forge tools.CardCostBuilder), and the registered main deck is the one the opponent's
observation carries (MatchPlayer.main, deck group OPP_MAIN).

The shards of one game are one file per agent seat (self-play writes both). Per seat the first decision row gives the
deck tokens: group 1 (MY_CURRENT) is the 60 the seat plays this game, group 3 (OPP_MAIN) the opponent's registered main.

Usage: python -m magicdosa.sideboard_data <out.csv> <shard dirs...>   (also writes <out>.mains.json)
"""

from __future__ import annotations

import argparse
import csv
import json
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence

import pyarrow as pa
import pyarrow.ipc as ipc

REPO = Path(__file__).resolve().parents[2]
VOCAB = REPO / "agent-core/src/main/resources/magicdosa/agent/encoder/vocab.tsv"
CARD_COSTS = REPO / "agent-core/src/main/resources/magicdosa/agent/encoder/card-costs.tsv"

MY_CURRENT, MY_SIDEBOARD, OPP_MAIN = 1, 2, 3
COLUMNS = ("deck_card", "deck_count", "deck_group", "global", "result", "is_draw", "seat", "row_kind", "decision_type")
DECISION_SIDEBOARD = 12


def mana_value(cost: str) -> int:
    """Mana value of a printed cost as card-costs.tsv writes it ("{1}{W}{W}", "{X}{R}", hybrid "{G/W}" counts 1)."""
    total = 0
    for sym in cost.replace("}", "").split("{")[1:]:
        if sym.isdigit():
            total += int(sym)
        elif sym not in ("X", "Y", "Z"):
            total += 1
    return total


@dataclass
class CardTable:
    """Vocabulary card index -> oracle_id, and oracle_id -> (name, land) from Forge's card rules."""
    oracle_of: Dict[int, str] = field(default_factory=dict)
    name: Dict[str, str] = field(default_factory=dict)
    land: Dict[str, bool] = field(default_factory=dict)
    mana_value: Dict[str, int] = field(default_factory=dict)

    @staticmethod
    def load(vocab: Path = VOCAB, costs: Path = CARD_COSTS) -> "CardTable":
        t = CardTable()
        n = 0
        for line in vocab.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            kind, value = line.split("\t", 1)
            if kind == "card":
                t.oracle_of[3 + n] = value
                n += 1
        for line in costs.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            t.name[parts[0]] = parts[1]
            t.land[parts[0]] = parts[2] == "1"
            t.mana_value[parts[0]] = mana_value(parts[3] if len(parts) > 3 else "")
        return t

    def is_land(self, oracle: str) -> bool:
        if oracle not in self.land:
            raise KeyError(f"card {oracle} is not in card-costs.tsv (rebuild it with tools.CardCostBuilder)")
        return self.land[oracle]


@dataclass
class SeatGame:
    match_id: str
    game_id: str
    game_number: int
    seat: int
    deck: str
    opp_deck: str
    on_the_play: Optional[bool]
    result: float              # 1 win, 0 loss, 0.5 draw (this seat)
    current: Counter           # oracle_id -> copies in the 60 played
    opp_registered_main: Counter


def _first_row(table: pa.Table) -> Optional[int]:
    """The first decision row after sideboarding: a sideboard request still shows the deck played last."""
    kinds = table.column("row_kind").to_pylist() if "row_kind" in table.column_names else [0] * table.num_rows
    types = table.column("decision_type").to_pylist()
    for i, (k, t) in enumerate(zip(kinds, types)):
        if k == 0 and t != DECISION_SIDEBOARD:
            return i
    return None


def read_seat_game(path: Path, cards: CardTable) -> Optional[SeatGame]:
    with pa.OSFile(str(path), "rb") as f:
        reader = ipc.open_file(f)
        meta = {k.decode(): v.decode() for k, v in (reader.schema.metadata or {}).items()}
        table = reader.read_all().select([c for c in COLUMNS if c in reader.schema.names])
    if table.num_rows == 0:
        return None
    r = _first_row(table)
    if r is None:
        return None
    gnames = meta["global_features"].split(",")
    on_play = None
    if "on_the_play" in gnames:
        # the first row after the play/draw choice (start_known; before it the seat does not know who starts)
        known = gnames.index("start_known") if "start_known" in gnames else None
        col = table.column("global")
        for i in range(r, table.num_rows):
            g = col[i].as_py()
            if known is None or g[known] > 0.5:
                on_play = g[gnames.index("on_the_play")] > 0.5
                break
    cur, opp_main = Counter(), Counter()
    for c, n, g in zip(table.column("deck_card")[r].as_py(), table.column("deck_count")[r].as_py(),
                       table.column("deck_group")[r].as_py()):
        o = cards.oracle_of.get(int(c))
        if o is None:
            raise KeyError(f"{path}: deck card index {c} is not a vocabulary card")
        if g == MY_CURRENT:
            cur[o] += n
        elif g == OPP_MAIN:
            opp_main[o] += n
    draw = bool(table.column("is_draw")[r].as_py())
    res = 0.5 if draw else float(table.column("result")[r].as_py())
    return SeatGame(match_id=meta.get("match_id", ""), game_id=path.stem, game_number=int(meta.get("game_number", 0)),
                    seat=int(meta.get("agent_seat", table.column("seat")[r].as_py())), deck=meta.get("our_deck", ""),
                    opp_deck=meta.get("opponent_deck", ""), on_the_play=on_play, result=res, current=cur,
                    opp_registered_main=opp_main)


def shard_files(dirs: Sequence[str]) -> List[Path]:
    out: List[Path] = []
    for d in dirs:
        p = Path(d)
        out += sorted(p.rglob("*.arrow")) if p.is_dir() else [p]
    return out


def diff(registered: Counter, played: Counter):
    """(in, out): copies the played 60 has more / fewer of than the registered main, as oracle_id lists."""
    ins, outs = [], []
    for o in sorted(set(registered) | set(played)):
        d = played.get(o, 0) - registered.get(o, 0)
        ins += [o] * max(d, 0)
        outs += [o] * max(-d, 0)
    return ins, outs


def build(paths: Iterable[Path], cards: CardTable, log=print, mains: Optional[Dict[str, Dict[str, int]]] = None) -> List[dict]:
    """Rows for games 2 and 3 (and game 1 as the k=0 reference), one per seat whose registered main is known.
    `mains`, when given, collects each deck's registered main (deck name -> oracle_id -> copies); a deck whose
    registered main differs between games is refused (the table would mix two deck versions)."""
    by_game: Dict[tuple, Dict[int, SeatGame]] = defaultdict(dict)
    bad = 0
    for p in paths:
        try:
            sg = read_seat_game(p, cards)
        except (pa.ArrowInvalid, OSError) as e:
            bad += 1
            log(f"skip {p}: {e}")
            continue
        if sg is not None:
            by_game[(sg.match_id, sg.game_number, sg.game_id)][sg.seat] = sg
    if bad:
        log(f"{bad} unreadable shard files skipped")
    # match results: wins per seat over the match's games
    wins: Dict[str, Counter] = defaultdict(Counter)
    games: Dict[str, int] = Counter()
    for (mid, gn, _), seats in by_game.items():
        games[mid] = max(games[mid], gn)
        for s, sg in seats.items():
            if sg.result == 1.0:
                wins[mid][s] += 1
    rows = []
    for (mid, gn, gid), seats in sorted(by_game.items()):
        if len(seats) != 2:
            continue   # the registered main of a seat comes from the other seat's observation
        for s, sg in seats.items():
            other = seats[1 - s]
            reg = other.opp_registered_main
            if sum(reg.values()) == 0:
                continue
            if mains is not None:
                known = mains.setdefault(sg.deck, dict(reg))
                if known != dict(reg):
                    raise ValueError(f"{sg.deck}: two registered main decks in the shards ({gid})")
            ins, outs = diff(reg, sg.current)
            oreg = sg.opp_registered_main
            oins, oouts = diff(oreg, other.current)
            w, l = wins[mid][s], wins[mid][1 - s]
            rows.append(dict(
                match_id=mid, game_id=gid, game_number=gn, seat=s, deck=sg.deck, opp_deck=sg.opp_deck,
                on_the_play="" if sg.on_the_play is None else int(sg.on_the_play),
                swaps=len(ins), lands_out=sum(cards.is_land(o) for o in outs),
                lands_in=sum(cards.is_land(o) for o in ins),
                lands_played=sum(n for o, n in sg.current.items() if cards.is_land(o)),
                lands_registered=sum(n for o, n in reg.items() if cards.is_land(o)),
                opp_swaps=len(oins), opp_lands_out=sum(cards.is_land(o) for o in oouts),
                cards_in=";".join(ins), cards_out=";".join(outs), opp_cards_in=";".join(oins),
                opp_cards_out=";".join(oouts),
                result=sg.result, match_wins=w, match_losses=l,
                match_result=1.0 if w > l else (0.0 if l > w else 0.5)))
    return rows


FIELDS = ("match_id", "game_id", "game_number", "seat", "deck", "opp_deck", "on_the_play", "swaps", "lands_out",
          "lands_in", "lands_played", "lands_registered", "opp_swaps", "opp_lands_out", "cards_in", "cards_out",
          "opp_cards_in", "opp_cards_out", "result", "match_wins", "match_losses", "match_result")


def write_csv(rows: List[dict], out: Path) -> None:
    with out.open("w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS)
        w.writeheader()
        for r in rows:
            w.writerow(r)


def read_csv(path: Path) -> List[dict]:
    num = {"game_number", "seat", "swaps", "lands_out", "lands_in", "lands_played", "lands_registered", "opp_swaps",
           "opp_lands_out", "match_wins", "match_losses"}
    rows = []
    with path.open(encoding="utf-8") as f:
        for r in csv.DictReader(f):
            for k in num:
                r[k] = int(r[k])
            r["result"] = float(r["result"])
            r["match_result"] = float(r["match_result"])
            r["on_the_play"] = None if r["on_the_play"] == "" else int(r["on_the_play"])
            for k in ("cards_in", "cards_out", "opp_cards_in", "opp_cards_out"):
                r[k] = [x for x in r[k].split(";") if x]
            rows.append(r)
    return rows


def mains_path(table: Path) -> Path:
    """Where the registered mains of a table are written (deck name -> oracle_id -> copies)."""
    return table.with_name(table.stem + ".mains.json")


def read_mains(table: Path) -> Dict[str, Dict[str, int]]:
    return json.loads(mains_path(table).read_text(encoding="utf-8"))


def main(argv: Optional[Sequence[str]] = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("out", type=Path)
    ap.add_argument("dirs", nargs="+")
    a = ap.parse_args(argv)
    cards = CardTable.load()
    mains: Dict[str, Dict[str, int]] = {}
    rows = build(shard_files(a.dirs), cards, log=lambda s: print(s, file=sys.stderr), mains=mains)
    write_csv(rows, a.out)
    mains_path(a.out).write_text(json.dumps(mains, indent=1, sort_keys=True), encoding="utf-8")
    by = Counter(r["game_number"] for r in rows)
    print(json.dumps({"rows": len(rows), "by_game_number": dict(by)}))


if __name__ == "__main__":
    main()
