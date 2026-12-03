"""Play audit: rule-computable weak-play metrics from training shards (observation only).

Reads agent-core's Arrow shards (one per game, both seats' rows when both are recorded) and counts, per seat and
decision, the play patterns that the shard's derived inputs let us judge without replaying the game:

1. lethal: a confirmed kill this turn (KillCheck's combat least damage, or encoder 10's least total with burn)
   that the seat does not close in the same turn.
2. combat: attacks into a losing single block, chump blocks while not facing lethal, free-kill blocks not made,
   attacks not made into an empty board.
3. mana: own turns passed in the last main phase with a mana-spending spell castable; land drops not made.
4. targeting: targets whose computed outcome is nothing, own permanents or self harmed, face burn while a creature
   kill was offered.
5. card use: how often each castable card or activatable ability is chosen when offered.
6. mulligan: keep rate by lands in the opening hand.

Definitions are fixed here so the teacher (Forge AI) imitation games and our model's self-play or evaluation games
are measured the same way. Nothing here feeds training (it is a report, like BehaviorMetrics); the encoder stays in
agent-core, this only reads its columns.

Usage: python -m magicdosa.playaudit <shard dir or files...> [--out report.json] [--md report.md]
       [--deciders 1,2] [--examples 5] [--limit N]
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np
import pyarrow as pa

from . import shards

# Candidate kinds (Candidate oneof field numbers, encoder: 31 = done)
K_PLAY_LAND, K_CAST, K_ACTIVATE, K_PASS, K_TARGET, K_ATTACK, K_BLOCK = 1, 2, 3, 4, 5, 6, 7
K_KEEP, K_DONE = 13, 31
# Decision types (common.proto)
D_PRIORITY, D_TARGET, D_ATTACK, D_BLOCK, D_MULLIGAN = 1, 2, 3, 4, 9
# Steps (common.proto Step)
S_UPKEEP, S_DRAW, S_MAIN1, S_BEGIN_COMBAT, S_DECLARE_ATTACKERS, S_COMBAT_DAMAGE, S_MAIN2, S_END = 3, 4, 5, 6, 7, 10, 12, 13
# Token kinds
T_PLAYER, T_OBJECT, T_CONTEXT = 1, 2, 5
FETCH_LANDS = {"Scalding Tarn", "Bloodstained Mire", "Arid Mesa", "Polluted Delta", "Flooded Strand", "Windswept Heath",
               "Wooded Foothills", "Verdant Catacombs", "Misty Rainforest", "Marsh Flats", "Prismatic Vista"}
# spells whose cast costs (or whose resolution makes the caster lose) this much life in the decks that play them
LIFE_COST_SPELLS = {"Mutagenic Growth": 2, "Gitaxian Probe": 2, "Gut Shot": 2, "Mental Misstep": 2, "Thoughtseize": 2}
# lands whose untapped entry costs 2 life (the decision layer pays it whenever it can: at 2 life playing one loses)
SHOCK_LANDS = {"Steam Vents", "Blood Crypt", "Hallowed Fountain", "Watery Grave", "Godless Shrine", "Sacred Foundry",
               "Overgrown Tomb", "Stomping Ground", "Temple Garden", "Breeding Pool"}
ZONE_HAND, ZONE_BATTLEFIELD = 2, 3

REPO = Path(__file__).resolve().parents[2]
VOCAB = REPO / "agent-core/src/main/resources/magicdosa/agent/encoder/vocab.tsv"
ORACLE = REPO / "adapter/forge/src/main/resources/magicdosa/adapter/forge/oracle-ids.tsv"


# ---------------------------------------------------------------------------------------------------------------------
# Names
# ---------------------------------------------------------------------------------------------------------------------

class Names:
    """Vocabulary indices to readable names (cards by oracle_id through the adapter's oracle table)."""

    def __init__(self, vocab: Path = VOCAB, oracle: Path = ORACLE):
        by_oracle: Dict[str, str] = {}
        if oracle.exists():
            for line in oracle.read_text(encoding="utf-8").splitlines():
                parts = line.split("\t")
                if len(parts) >= 3 and not line.startswith("#"):
                    by_oracle.setdefault(parts[2], parts[1])
        self.card: Dict[int, str] = {}
        self.ability: Dict[int, str] = {}
        self.string: Dict[str, int] = {}
        counts = Counter()
        if vocab.exists():
            for line in vocab.read_text(encoding="utf-8").splitlines():
                if not line or line.startswith("#"):
                    continue
                kind, value = line.split("\t", 1)
                idx = 3 + counts[kind]
                counts[kind] += 1
                if kind == "card":
                    self.card[idx] = by_oracle.get(value, value)
                elif kind == "ability":
                    self.ability[idx] = self._ability_name(value, by_oracle)
                elif kind == "string":
                    self.string[value] = idx

    @staticmethod
    def _ability_name(key: str, by_oracle: Dict[str, str]) -> str:
        parts = key.split(":")
        if len(parts) >= 2 and parts[1] in by_oracle:
            return by_oracle[parts[1]] + ":" + ":".join(parts[2:])
        return key

    def card_name(self, idx: int) -> str:
        return self.card.get(int(idx), f"card#{int(idx)}")

    def ability_name(self, idx: int) -> str:
        return self.ability.get(int(idx), f"ability#{int(idx)}")


# ---------------------------------------------------------------------------------------------------------------------
# Row access
# ---------------------------------------------------------------------------------------------------------------------

class _Lists:
    """A list column as offsets and flat values (no per-row Python lists)."""

    def __init__(self, table: pa.Table, name: str, width: int = 1):
        col = table.column(name).combine_chunks()
        self.off = col.offsets.to_numpy()
        self.val = col.values.to_numpy(zero_copy_only=False)
        self.width = width

    def get(self, r: int) -> np.ndarray:
        a = self.val[self.off[r]:self.off[r + 1]]
        return a.reshape(-1, self.width) if self.width > 1 else a


class Game:
    """One shard's rows with the columns the audit reads."""

    def __init__(self, table: pa.Table, path: str = ""):
        self.path = path
        self.audit_seats: Optional[set] = None   # None: every seat; else only these seats are audited
        meta = shards.metadata(table)
        self.match_id = meta.get("match_id", "")
        self.n = table.num_rows
        gn, tn, cn = (shards.feature_names(table, g) for g in ("global", "token", "candidate"))
        self.g = {k: i for i, k in enumerate(gn)}
        self.t = {k: i for i, k in enumerate(tn)}
        self.c = {k: i for i, k in enumerate(cn)}
        self.glob = _Lists(table, "global", len(gn))
        self.tok = _Lists(table, "token_feat", len(tn))
        self.cand = _Lists(table, "cand_feat", len(cn))
        self.tkind = _Lists(table, "token_kind")
        self.tcard = _Lists(table, "token_card")
        self.ckind = _Lists(table, "cand_kind")
        self.ccard = _Lists(table, "cand_card")
        self.ckey = _Lists(table, "cand_key")
        self.cref0 = _Lists(table, "cand_ref0")
        self.attr_tok = _Lists(table, "attr_token")
        self.attr_str = _Lists(table, "attr_string")
        col = lambda k: table.column(k).to_numpy(zero_copy_only=False)
        self.game_id = [str(x) for x in col("game_id")]
        self.decision_id = col("decision_id")
        self.seat = col("seat")
        self.dtype = col("decision_type")
        self.step = col("step")
        self.decider = col("decider")
        self.chosen = col("chosen")
        self.result = col("result")
        self.is_draw = col("is_draw")
        # turn index: counts changes of (turn number, active seat); the turn column is capped at 40
        self.turn = np.zeros(self.n, dtype=np.int64)
        self.active = np.zeros(self.n, dtype=np.int64)
        prev, k = None, 0
        for r in range(self.n):
            gl = self.glob.get(r)[0]
            num = int(round(gl[self.g["turn"]] * 40))
            act = int(self.seat[r]) if gl[self.g["my_turn"]] > 0.5 else 1 - int(self.seat[r])
            if num > 0 and (num, act) != prev:
                k += 1
                prev = (num, act)
            self.turn[r] = k
            self.active[r] = act
        self.last_turn = int(self.turn.max()) if self.n else 0
        self.winner = None
        for r in range(self.n):
            if not self.is_draw[r] and self.result[r] > 0.5:
                self.winner = int(self.seat[r])
                break
        if self.winner is None and self.n and not self.is_draw[0]:
            self.winner = 1 - int(self.seat[0])

    # globals
    def gv(self, r: int, name: str) -> float:
        return float(self.glob.get(r)[0][self.g[name]])

    def phase_step(self, r: int) -> int:
        gl = self.glob.get(r)[0]
        for i in range(15):
            if gl[self.g[f"step_{i}"]] > 0.5:
                return i
        return 0

    def tv(self, r: int, tok: int, name: str) -> float:
        return float(self.tok.get(r)[tok][self.t[name]])

    def cv(self, r: int, cand: int, name: str) -> float:
        return float(self.cand.get(r)[cand][self.c[name]])

    def mana_spent(self, r: int, cand: int) -> int:
        """Available mana the candidate uses up (available mana minus encoder 8's mana left after it), 0 unknown."""
        if self.cv(r, cand, "after_known") < 0.5 or self.gv(r, "mana_known") < 0.5:
            return 0
        return round((self.gv(r, "mana_total") - self.cv(r, cand, "after_total")) * 10)

    def types(self, r: int, names: Names) -> Dict[int, set]:
        """Token index -> set of attribute strings of interest (type:*, keyword:flash)."""
        want = {names.string.get(s): s for s in ("type:Land", "type:Creature", "type:Instant", "type:Sorcery",
                                                    "keyword:flash") if s in names.string}
        out: Dict[int, set] = defaultdict(set)
        for tk, st in zip(self.attr_tok.get(r), self.attr_str.get(r)):
            if int(st) in want:
                out[int(tk)].add(want[int(st)])
        return out

    def players(self, r: int):
        """(my player token, opponent player token) indices."""
        mine = opp = None
        for i, k in enumerate(self.tkind.get(r)):
            if k == T_PLAYER:
                if self.tv(r, i, "mine") > 0.5:
                    mine = i
                else:
                    opp = i
        return mine, opp

    def life(self, r: int):
        me, opp = self.players(r)
        lf = lambda i: round(self.tv(r, i, "life") * 20) if i is not None else None
        return lf(me), lf(opp)

    def context_card(self, r: int) -> int:
        for i, k in enumerate(self.tkind.get(r)):
            if k == T_CONTEXT:
                return int(self.tcard.get(r)[i])
        return 0

    def ref(self, r: int) -> dict:
        return {"game": self.game_id[r] if self.n else "", "match": self.match_id, "decision": int(self.decision_id[r]),
                "turn": int(self.turn[r]), "seat": int(self.seat[r])}


def decisions(game: Game, rows: Iterable[int]) -> Dict[int, List[int]]:
    """decision_id -> its rows (steps of one multi-select decision) in order."""
    out: Dict[int, List[int]] = defaultdict(list)
    for r in rows:
        out[int(game.decision_id[r])].append(r)
    return out


# ---------------------------------------------------------------------------------------------------------------------
# Audit
# ---------------------------------------------------------------------------------------------------------------------

class Audit:
    def __init__(self, names: Names, deciders: Optional[Sequence[int]] = None, examples: int = 5):
        self.names = names
        self.deciders = set(deciders) if deciders else None
        self.max_examples = examples
        self.c: Counter = Counter()
        self.ex: Dict[str, list] = defaultdict(list)
        self.card_offer: Counter = Counter()
        self.card_chosen: Counter = Counter()
        self.card_games_offer: Counter = Counter()
        self.card_games_chosen: Counter = Counter()
        self.keep_by_lands: Dict[str, Counter] = defaultdict(Counter)
        self.waste_cards: Counter = Counter()
        self.noeffect_cards: Counter = Counter()
        self.self_kill_actions: Counter = Counter()

    def example(self, key: str, item: dict):
        if len(self.ex[key]) < self.max_examples:
            self.ex[key].append(item)

    def audited(self, game: Game, r: int) -> bool:
        if game.audit_seats is not None and int(game.seat[r]) not in game.audit_seats:
            return False
        return self.deciders is None or int(game.decider[r]) in self.deciders

    def add(self, game: Game):
        self.c["games"] += 1
        seats = sorted({int(s) for r, s in enumerate(game.seat) if self.audited(game, r)})
        self.c["seat_games"] += len(seats)
        self.c["rows"] += sum(1 for r in range(game.n) if self.audited(game, r))
        self.c["decisions"] += len({(int(game.seat[r]), int(game.decision_id[r])) for r in range(game.n)
                                    if self.audited(game, r)})
        self.c["turns"] += game.last_turn
        by_turn: Dict[tuple, List[int]] = defaultdict(list)
        for r in range(game.n):
            by_turn[(int(game.turn[r]), int(game.seat[r]))].append(r)
        for seat in seats:
            own_turns = sorted({int(game.turn[r]) for r in range(game.n)
                                if int(game.seat[r]) == seat and game.active[r] == seat and game.turn[r] > 0})
            self.c["own_turns"] += len(own_turns)
            for t in own_turns:
                rows = [r for r in by_turn[(t, seat)] if self.audited(game, r)]
                if rows:
                    self.lethal(game, seat, t, rows)
                    self.mana(game, seat, t, rows, by_turn.get((t + 1, seat), []))
        for dec, rows in decisions(game, [r for r in range(game.n) if self.audited(game, r)]).items():
            dt = int(game.dtype[rows[0]])
            if dt == D_ATTACK:
                self.attack(game, rows)
            elif dt == D_BLOCK:
                self.block(game, rows)
            elif dt == D_TARGET:
                self.target(game, rows)
            elif dt == D_MULLIGAN:
                self.mulligan(game, rows)
        self.card_use(game)
        self.self_kill(game)

    # 7 ---------------------------------------------------------------------------------------------------------------
    def self_kill(self, game: Game):
        """The losing seat's own action whose own cost or effect is at least its life: a shock land played (2 life),
        a fetch land activated (1), a spell with a life cost (Phyrexian mana paid with life, as in decks without that
        colour), or its own targeted damage to itself (exact outcome). The action must sit in the loser's final run of
        decisions (no decision of the other seat after it), so the opponent's combat, burn or a concession in a lost
        position is not counted (audit-direction R18). Pay-life mana abilities used in a payment are not visible."""
        if not game.n or game.winner is None:
            return
        loser = 1 - game.winner
        tail = []
        for r in range(game.n - 1, -1, -1):
            if int(game.seat[r]) != loser:
                break
            tail.append(r)
        for r in reversed(tail):
            if not self.audited(game, r):
                continue
            kinds = game.ckind.get(r)
            ch = int(game.chosen[r])
            if not 0 <= ch < len(kinds):
                continue
            me, opp = game.life(r)
            if me is None:
                continue
            kind = int(kinds[ch])
            cost, label = 0, None
            if game.dtype[r] == D_PRIORITY and kind == K_PLAY_LAND:
                name = self.names.card_name(game.ccard.get(r)[ch])
                if name in SHOCK_LANDS:
                    cost, label = 2, "play " + name
            elif game.dtype[r] == D_PRIORITY and kind == K_ACTIVATE and game.cv(r, ch, "mana_ability") < 0.5:
                tok = int(game.cref0.get(r)[ch])
                name = self.names.card_name(game.tcard.get(r)[tok]) if tok >= 0 else ""
                if name in FETCH_LANDS:
                    cost, label = 1, "activate " + name
            elif game.dtype[r] == D_PRIORITY and kind == K_CAST:
                name = self.names.card_name(game.ccard.get(r)[ch])
                if name in LIFE_COST_SPELLS:
                    cost, label = LIFE_COST_SPELLS[name], "cast " + name
            elif game.dtype[r] == D_TARGET and kind == K_TARGET and game.cv(r, ch, "e10_tgt_known") > 0.5                     and game.cv(r, ch, "e10_tgt_approx") < 0.5:
                tok = int(game.cref0.get(r)[ch])
                if tok >= 0 and game.tkind.get(r)[tok] == T_PLAYER and game.tv(r, tok, "mine") > 0.5:
                    cost, label = -round(game.cv(r, ch, "e10_tgt_life") * 10), "target self"
            if label is None or cost < me:
                continue
            own = game.active[r] == loser
            self.c["self_kill." + ("own_turn" if own else "other_turn")] += 1
            self.self_kill_actions[label] += 1
            self.example("self_kill", dict(game.ref(r), action=label, life_cost=cost, my_life=me, opp_life=opp))
            return

    # 1 ---------------------------------------------------------------------------------------------------------------
    def lethal(self, game: Game, seat: int, t: int, rows: List[int]):
        """Confirmed kill on an own turn before attackers are declared: closed this turn, later, or the game lost."""
        combat = total = None
        for r in rows:
            st = game.phase_step(r)
            if st > S_DECLARE_ATTACKERS or (st == S_DECLARE_ATTACKERS and game.dtype[r] != D_ATTACK):
                break
            if combat is None and game.gv(r, "combat_known") > 0.5 and game.gv(r, "my_atk_this_turn") > 0.5 \
                    and game.gv(r, "my_atk_lethal") > 0.5:
                combat = r
            if total is None and game.gv(r, "e10_my_reach_known") > 0.5 \
                    and game.gv(r, "e10_my_reach_lethal_confirmed") > 0.5:
                total = r
        for kind, r in (("combat", combat), ("total", total)):
            if r is None:
                continue
            approx = game.gv(r, "my_atk_approx" if kind == "combat" else "e10_my_reach_approx") > 0.5
            open_mana = game.gv(r, "opp_mana_total") > 0 if game.gv(r, "opp_mana_known") > 0.5 else True
            tier = "approx" if approx else ("exact_open" if open_mana else "exact_tapped_out")
            ended = t == game.last_turn and game.winner == seat
            outcome = "closed" if ended else ("won_later" if game.winner == seat else
                                              ("draw" if game.winner is None else "lost"))
            self.c[f"lethal.{kind}.{tier}.{outcome}"] += 1
            if outcome != "closed":
                atk = self._attack_summary(game, seat, t)
                me, opp = game.life(r)
                item = dict(game.ref(r), kind=kind, tier=tier, outcome=outcome, my_life=me, opp_life=opp,
                            attackers_offered=atk[0], attackers_declared=atk[1],
                            later_turns=(game.last_turn - t) if outcome == "won_later" else None)
                self.c[f"lethal.{kind}.{tier}.missed_attack.{'none' if atk[1] == 0 else ('partial' if atk[1] < atk[0] else 'all')}"] += 1
                if tier != "approx":
                    self.example(f"lethal_missed_{kind}", item)

    def _attack_summary(self, game: Game, seat: int, t: int):
        rows = [r for r in range(game.n) if game.turn[r] == t and game.seat[r] == seat and game.dtype[r] == D_ATTACK]
        if not rows:
            return 0, 0
        first = rows[0]
        attackers = {int(game.cref0.get(first)[i]) for i, k in enumerate(game.ckind.get(first)) if k == K_ATTACK}
        declared = sum(1 for r in rows if 0 <= game.chosen[r] < len(game.ckind.get(r))
                       and game.ckind.get(r)[game.chosen[r]] == K_ATTACK)
        return len(attackers), declared

    # 2 ---------------------------------------------------------------------------------------------------------------
    def attack(self, game: Game, rows: List[int]):
        first = rows[0]
        self.c["combat.attack_decisions"] += 1
        alpha = game.gv(first, "my_atk_lethal") > 0.5 or game.gv(first, "e10_my_reach_lethal_confirmed") > 0.5
        types = game.types(first, self.names)
        opp_creatures = any(game.tkind.get(first)[i] == T_OBJECT and game.tv(first, i, "mine") < 0.5
                            and game.tv(first, i, "zone_3") > 0.5 and "type:Creature" in types.get(i, ())
                            for i in range(len(game.tkind.get(first))))
        # confirmed kill at the declaration itself (KillCheck with every possible attacker, exact): how many attack
        if game.gv(first, "combat_known") > 0.5 and game.gv(first, "my_atk_this_turn") > 0.5                 and game.gv(first, "my_atk_lethal") > 0.5 and game.gv(first, "my_atk_approx") < 0.5:
            offered = {int(game.cref0.get(first)[i]) for i, k in enumerate(game.ckind.get(first)) if k == K_ATTACK}
            n = sum(1 for r in rows if 0 <= game.chosen[r] < len(game.ckind.get(r))
                    and game.ckind.get(r)[game.chosen[r]] == K_ATTACK)
            seat = int(game.seat[first])
            closed = int(game.turn[first]) == game.last_turn and game.winner == seat
            how = "none" if n == 0 else ("partial" if n < len(offered) else "all")
            self.c[f"combat.decl_lethal.{how}"] += 1
            if how != "all" and not closed:
                self.c[f"combat.decl_lethal_missed.{how}"] += 1
                me, opp = game.life(first)
                self.example("decl_lethal_missed", dict(game.ref(first), declared=n, offered=len(offered), my_life=me,
                                                        opp_life=opp, opp_open_mana=round(game.gv(first, "opp_mana_total") * 10),
                                                        outcome="won_later" if game.winner == seat else "lost"))
        chosen_attackers = set()
        for r in rows:
            ch = int(game.chosen[r])
            kinds = game.ckind.get(r)
            if 0 <= ch < len(kinds) and kinds[ch] == K_ATTACK:
                self.c["combat.attacks"] += 1
                card = int(game.tcard.get(r)[game.cref0.get(r)[ch]]) if game.cref0.get(r)[ch] >= 0 else 0
                chosen_attackers.add(card)
                if game.cv(r, ch, "cmb_known") > 0.5 and game.cv(r, ch, "cmb_approx") < 0.5 \
                        and game.cv(r, ch, "cmb_blockable") > 0.5 and game.cv(r, ch, "cmb_attacker_dies") > 0.5 \
                        and game.cv(r, ch, "cmb_blocker_dies") < 0.5:
                    key = "alpha" if alpha else "plain"
                    self.c[f"combat.attack_into_losing_block.{key}"] += 1
                    if not alpha:
                        me, opp = game.life(r)
                        self.example("attack_into_losing_block", dict(game.ref(r), attacker=self.names.card_name(card),
                                                                      my_life=me, opp_life=opp))
        # free attack: the opponent has no creature on the battlefield and cannot attack back next turn
        if not opp_creatures and game.gv(first, "opp_atk_max") == 0:
            offered = {}
            kinds = game.ckind.get(first)
            for i, k in enumerate(kinds):
                if k == K_ATTACK:
                    tok = int(game.cref0.get(first)[i])
                    if tok >= 0 and game.tv(first, tok, "power") > 0:
                        offered[tok] = int(game.tcard.get(first)[tok])
            if offered:
                self.c["combat.empty_board_attack_chances"] += 1
                n_chosen = sum(1 for r in rows if 0 <= game.chosen[r] < len(game.ckind.get(r))
                               and game.ckind.get(r)[game.chosen[r]] == K_ATTACK)
                self.c["combat.empty_board_attackers_offered"] += len(offered)
                self.c["combat.empty_board_attackers_held"] += max(0, len(offered) - n_chosen)
                if n_chosen < len(offered):
                    self.c["combat.empty_board_held_back"] += 1
                    me, opp = game.life(first)
                    self.example("empty_board_held_back", dict(game.ref(first), offered=[self.names.card_name(c) for c in offered.values()],
                                                               declared=n_chosen, my_life=me, opp_life=opp))

    def block(self, game: Game, rows: List[int]):
        first = rows[0]
        self.c["combat.block_decisions"] += 1
        my_life, _ = game.life(first)
        facing = game.gv(first, "e10_opp_reach_lethal_possible") > 0.5 or game.gv(first, "opp_atk_max_ratio") >= 1
        free = [i for i, k in enumerate(game.ckind.get(first)) if k == K_BLOCK
                and game.cv(first, i, "cmb_known") > 0.5 and game.cv(first, i, "cmb_approx") < 0.5
                and game.cv(first, i, "cmb_attacker_dies") > 0.5 and game.cv(first, i, "cmb_blocker_dies") < 0.5]
        took_free = False
        used_blockers = set()
        for r in rows:
            ch = int(game.chosen[r])
            kinds = game.ckind.get(r)
            if not (0 <= ch < len(kinds) and kinds[ch] == K_BLOCK):
                continue
            self.c["combat.blocks"] += 1
            used_blockers.add(int(game.cref0.get(r)[ch]))
            if game.cv(r, ch, "cmb_known") < 0.5 or game.cv(r, ch, "cmb_approx") > 0.5:
                continue
            dies, kills = game.cv(r, ch, "cmb_blocker_dies") > 0.5, game.cv(r, ch, "cmb_attacker_dies") > 0.5
            if kills and not dies:
                took_free = True
            if dies and not kills:
                key = "facing_lethal" if facing else "not_facing_lethal"
                self.c[f"combat.chump.{key}"] += 1
                if not facing:
                    blocker = int(game.tcard.get(r)[game.cref0.get(r)[ch]]) if game.cref0.get(r)[ch] >= 0 else 0
                    self.example("chump_not_facing_lethal", dict(game.ref(r), blocker=self.names.card_name(blocker), my_life=my_life,
                                                                 opp_max_unblocked=round(game.gv(r, "opp_atk_max") * 20)))
        doomed = game.gv(first, "opp_atk_min_ratio") >= 1   # dead whatever is blocked: blocks do not matter
        if free and doomed:
            self.c["combat.free_block_doomed"] += 1
        elif free:
            self.c["combat.free_block_chances"] += 1
            if not took_free and any(int(game.cref0.get(first)[i]) in used_blockers for i in free):
                self.c["combat.free_block_blocker_used_elsewhere"] += 1
            elif not took_free:
                self.c["combat.free_block_missed"] += 1
                c = free[0]
                blocker = int(game.tcard.get(first)[game.cref0.get(first)[c]]) if game.cref0.get(first)[c] >= 0 else 0
                self.example("free_block_missed", dict(game.ref(first), blocker=self.names.card_name(blocker), my_life=my_life,
                                                       opp_open_mana=round(game.gv(first, "opp_mana_total") * 10)))

    # 3 ---------------------------------------------------------------------------------------------------------------
    def mana(self, game: Game, seat: int, t: int, rows: List[int], next_turn_rows: List[int]):
        """Own turn: land drop missed, and the last main-phase pass with a mana-spending spell castable."""
        pri = [r for r in rows if game.dtype[r] == D_PRIORITY]
        if not pri:
            return
        def safe_land(r: int, i: int) -> bool:
            if game.ckind.get(r)[i] != K_PLAY_LAND:
                return False
            me = game.life(r)[0]
            return not (me is not None and me <= 2 and self.names.card_name(game.ccard.get(r)[i]) in SHOCK_LANDS)

        land_offered = any(safe_land(r, i) for r in pri for i in range(len(game.ckind.get(r))))
        land_played = any(0 <= game.chosen[r] < len(game.ckind.get(r)) and game.ckind.get(r)[game.chosen[r]] == K_PLAY_LAND
                          for r in pri)
        if not land_offered and any(K_PLAY_LAND in game.ckind.get(r) for r in pri) and not land_played:
            self.c["mana.land_withheld_shock_lethal"] += 1
        if land_offered:
            self.c["mana.land_turns"] += 1
            if not land_played:
                self.c["mana.land_not_played"] += 1
                me, opp = game.life(pri[-1])
                self.example("land_not_played", dict(game.ref(pri[-1]), my_life=me, opp_life=opp))
        mains = [r for r in pri if game.phase_step(r) == S_MAIN2] or [r for r in pri if game.phase_step(r) == S_MAIN1]
        if not mains:
            return
        r = mains[-1]
        kinds = game.ckind.get(r)
        ch = int(game.chosen[r])
        if not (0 <= ch < len(kinds) and kinds[ch] == K_PASS):
            return
        casts = [i for i, k in enumerate(kinds) if k == K_CAST and game.mana_spent(r, i) > 0]
        if not casts:
            return
        self.c["mana.turns_with_castable"] += 1
        types = game.types(r, self.names)
        def instant(i):
            tok = int(game.cref0.get(r)[i])
            return tok >= 0 and bool(types.get(tok, set()) & {"type:Instant", "keyword:flash"})
        instants = [i for i in casts if instant(i)]
        sorcery_speed = [i for i in casts if not instant(i)]
        cast_on_opp_turn = any(game.active[x] != seat and game.dtype[x] == D_PRIORITY
                               and 0 <= game.chosen[x] < len(game.ckind.get(x))
                               and game.ckind.get(x)[game.chosen[x]] == K_CAST for x in next_turn_rows)
        if sorcery_speed:
            cls = "sorcery_speed_left"
        elif cast_on_opp_turn:
            cls = "instant_held_used"
        else:
            cls = "instant_held_unused"
        self.c[f"mana.pass_with_castable.{cls}"] += 1
        for i in casts:
            self.waste_cards[self.names.card_name(game.ccard.get(r)[i])] += 1
        if cls != "instant_held_used":
            me, opp = game.life(r)
            self.example(f"mana_{cls}", dict(game.ref(r), mana=round(game.gv(r, "mana_total") * 10),
                                             castable=sorted({self.names.card_name(game.ccard.get(r)[i]) for i in casts}),
                                             my_life=me, opp_life=opp))

    # 4 ---------------------------------------------------------------------------------------------------------------
    def target(self, game: Game, rows: List[int]):
        r = rows[0]
        kinds = game.ckind.get(r)
        ch = int(game.chosen[r])
        if not (0 <= ch < len(kinds) and kinds[ch] == K_TARGET) or game.cv(r, ch, "e10_tgt_known") < 0.5:
            return
        self.c["target.known"] += 1
        src_card = game.context_card(r)
        if not src_card:
            for x in range(r - 1, max(-1, r - 6), -1):
                if game.seat[x] == game.seat[r] and game.dtype[x] == D_PRIORITY:
                    k = game.ckind.get(x)
                    if 0 <= game.chosen[x] < len(k) and k[game.chosen[x]] == K_CAST:
                        src_card = int(game.ccard.get(x)[game.chosen[x]])
                    break
        src = self.names.card_name(src_card) if src_card else "(unknown)"
        tok = int(game.cref0.get(r)[ch])
        mine = tok >= 0 and game.tv(r, tok, "mine") > 0.5
        is_player = tok >= 0 and game.tkind.get(r)[tok] == T_PLAYER
        removed = game.cv(r, ch, "e10_tgt_removed") > 0.5 or game.cv(r, ch, "e10_tgt_bounced") > 0.5
        dmg = game.cv(r, ch, "e10_tgt_damage") * 10
        life = game.cv(r, ch, "e10_tgt_life") * 10
        stopped = game.cv(r, ch, "e10_tgt_stopped") > 0.5
        approx = game.cv(r, ch, "e10_tgt_approx") > 0.5
        harmful = removed or dmg > 0 or life < 0
        if approx:
            self.c["target.approx"] += 1
            return
        self.c["target.exact"] += 1
        if stopped or not (harmful or life > 0):
            # damage-free effects that were recognised (e.g. a pump) also land here when nothing changed
            if dmg == 0 and not removed and life == 0:
                any_effect = any(game.cv(r, i, "e10_tgt_known") > 0.5 and (game.cv(r, i, "e10_tgt_damage") > 0
                                 or game.cv(r, i, "e10_tgt_removed") > 0.5 or game.cv(r, i, "e10_tgt_life") != 0)
                                 for i, k in enumerate(kinds) if k == K_TARGET)
                if any_effect or stopped:
                    self.c["target.no_effect_while_effect_offered"] += 1
                    self.noeffect_cards[src] += 1
                    self.example("target_no_effect", dict(game.ref(r), source=src, stopped=stopped,
                                                          target="player" if is_player else self.names.card_name(game.tcard.get(r)[tok])))
        if mine and harmful:
            key = "self_player" if is_player else "own_permanent"
            self.c[f"target.own_harm.{key}"] += 1
            self.example("target_own_harm", dict(game.ref(r), source=src, kind=key, damage=round(dmg, 1), life=round(life, 1), removed=bool(removed),
                                                 target="me" if is_player else self.names.card_name(game.tcard.get(r)[tok])))
        if is_player and not mine and (dmg > 0 or life < 0):
            self.c["target.face"] += 1
            kill = [i for i, k in enumerate(kinds) if k == K_TARGET and game.cv(r, i, "e10_tgt_known") > 0.5
                    and game.cv(r, i, "e10_tgt_approx") < 0.5 and game.cv(r, i, "e10_tgt_removed") > 0.5
                    and game.cref0.get(r)[i] >= 0 and game.tv(r, int(game.cref0.get(r)[i]), "mine") < 0.5]
            if kill:
                me, opp = game.life(r)
                amount = max(dmg, -life)
                lethalish = opp is not None and opp <= amount
                key = "face_lethal" if lethalish else ("face_low" if opp is not None and opp <= 2 * amount + 3 else "face_high")
                self.c[f"target.face_over_kill.{key}"] += 1
                if key == "face_high":
                    self.example("face_over_kill", dict(game.ref(r), source=src, opp_life=opp, my_life=me,
                                                        could_kill=sorted({self.names.card_name(game.tcard.get(r)[int(game.cref0.get(r)[i])]) for i in kill})))

    # 5 ---------------------------------------------------------------------------------------------------------------
    def card_use(self, game: Game):
        offered_games, chosen_games = set(), set()
        for r in range(game.n):
            if game.dtype[r] != D_PRIORITY or not self.audited(game, r):
                continue
            kinds = game.ckind.get(r)
            seen = set()
            for i, k in enumerate(kinds):
                if k == K_CAST:
                    key = int(game.ckey.get(r)[i])
                    label = "cast " + self.names.card_name(game.ccard.get(r)[i]) + (f" [{self.names.ability_name(key)}]" if key else "")
                elif k == K_ACTIVATE and game.cv(r, i, "mana_ability") < 0.5:
                    tok = int(game.cref0.get(r)[i])
                    card = self.names.card_name(game.tcard.get(r)[tok]) if tok >= 0 else "?"
                    label = f"activate {card} [{self.names.ability_name(game.ckey.get(r)[i])}]"
                else:
                    continue
                if label not in seen:
                    seen.add(label)
                    self.card_offer[label] += 1
                    offered_games.add((int(game.seat[r]), label))
                if i == game.chosen[r]:
                    self.card_chosen[label] += 1
                    chosen_games.add((int(game.seat[r]), label))
        for _, label in offered_games:
            self.card_games_offer[label] += 1
        for _, label in chosen_games:
            self.card_games_chosen[label] += 1

    # 6 ---------------------------------------------------------------------------------------------------------------
    def mulligan(self, game: Game, rows: List[int]):
        r = rows[0]
        kinds = game.ckind.get(r)
        ch = int(game.chosen[r])
        if not (0 <= ch < len(kinds)):
            return
        keep = game.cv(r, ch, "keep") > 0.5
        types = game.types(r, self.names)
        hand = [i for i, k in enumerate(game.tkind.get(r)) if k == T_OBJECT and game.tv(r, i, "mine") > 0.5
                and game.tv(r, i, "zone_2") > 0.5]
        lands = sum(1 for i in hand if "type:Land" in types.get(i, ()))
        me, _ = game.players(r)
        mulls = round(game.tv(r, me, "mulligans") * 10) if me is not None else 0  # scale checked in the report
        key = f"{len(hand)}cards_{lands}lands"
        self.keep_by_lands[key]["keep" if keep else "mulligan"] += 1
        if len(hand) == 7 and ((keep and lands in (0, 1, 6, 7)) or (not keep and lands in (2, 3, 4))):
            self.c["mulligan.odd_" + ("keep" if keep else "mulligan")] += 1
            self.example("mulligan_odd", dict(game.ref(r), keep=keep, lands=lands, hand=len(hand)))

    # report ----------------------------------------------------------------------------------------------------------
    def summary(self, min_offers: int = 30) -> dict:
        c = self.c
        rate = lambda a, b: round(a / b, 4) if b else None
        lethal = {}
        for kind in ("combat", "total"):
            for tier in ("exact_tapped_out", "exact_open", "approx"):
                d = {o: c[f"lethal.{kind}.{tier}.{o}"] for o in ("closed", "won_later", "lost", "draw")}
                n = sum(d.values())
                d["turns"] = n
                d["not_closed_rate"] = rate(n - d["closed"], n)
                d["missed_attack"] = {a: c[f"lethal.{kind}.{tier}.missed_attack.{a}"] for a in ("none", "partial", "all")}
                lethal[f"{kind}.{tier}"] = d
        cards = []
        for label, n in self.card_offer.items():
            if n >= min_offers:
                cards.append({"action": label, "offered_rows": n, "chosen": self.card_chosen[label],
                              "chosen_rate": rate(self.card_chosen[label], n),
                              "games_offered": self.card_games_offer[label], "games_used": self.card_games_chosen[label],
                              "games_used_rate": rate(self.card_games_chosen[label], self.card_games_offer[label])})
        cards.sort(key=lambda x: (x["games_used_rate"] or 0, -x["offered_rows"]))
        mana_turns = c["mana.turns_with_castable"]
        out = {
            "totals": {k: c[k] for k in ("games", "seat_games", "rows", "decisions", "turns", "own_turns")},
            "lethal": lethal,
            "combat": {
                "attack_decisions": c["combat.attack_decisions"], "attacks": c["combat.attacks"],
                "decl_lethal": {k: c[f"combat.decl_lethal.{k}"] for k in ("all", "partial", "none")},
                "decl_lethal_missed": {k: c[f"combat.decl_lethal_missed.{k}"] for k in ("partial", "none")},
                "attack_into_losing_block": c["combat.attack_into_losing_block.plain"],
                "attack_into_losing_block_rate": rate(c["combat.attack_into_losing_block.plain"], c["combat.attacks"]),
                "attack_into_losing_block_alpha": c["combat.attack_into_losing_block.alpha"],
                "block_decisions": c["combat.block_decisions"], "blocks": c["combat.blocks"],
                "chump_not_facing_lethal": c["combat.chump.not_facing_lethal"],
                "chump_facing_lethal": c["combat.chump.facing_lethal"],
                "chump_not_facing_lethal_rate": rate(c["combat.chump.not_facing_lethal"], c["combat.blocks"]),
                "free_block_chances": c["combat.free_block_chances"], "free_block_missed": c["combat.free_block_missed"],
                "free_block_missed_rate": rate(c["combat.free_block_missed"], c["combat.free_block_chances"]),
                "free_block_blocker_used_elsewhere": c["combat.free_block_blocker_used_elsewhere"],
                "free_block_doomed": c["combat.free_block_doomed"],
                "empty_board_attack_chances": c["combat.empty_board_attack_chances"],
                "empty_board_held_back": c["combat.empty_board_held_back"],
                "empty_board_held_back_rate": rate(c["combat.empty_board_held_back"], c["combat.empty_board_attack_chances"]),
                "empty_board_attackers_held": c["combat.empty_board_attackers_held"],
                "empty_board_attackers_offered": c["combat.empty_board_attackers_offered"],
            },
            "mana": {
                "land_turns": c["mana.land_turns"], "land_not_played": c["mana.land_not_played"],
                "land_withheld_shock_lethal": c["mana.land_withheld_shock_lethal"],
                "land_not_played_rate": rate(c["mana.land_not_played"], c["mana.land_turns"]),
                "own_turns": c["own_turns"], "turns_pass_with_castable": mana_turns,
                "turns_pass_with_castable_rate": rate(mana_turns, c["own_turns"]),
                **{k: c[f"mana.pass_with_castable.{k}"] for k in ("sorcery_speed_left", "instant_held_unused", "instant_held_used")},
                "sorcery_speed_left_rate": rate(c["mana.pass_with_castable.sorcery_speed_left"], c["own_turns"]),
                "left_castable_cards": dict(self.waste_cards.most_common(15)),
            },
            "targeting": {
                "known": c["target.known"], "exact": c["target.exact"], "approx": c["target.approx"],
                "no_effect_while_effect_offered": c["target.no_effect_while_effect_offered"],
                "no_effect_sources": dict(self.noeffect_cards.most_common(10)),
                "own_permanent": c["target.own_harm.own_permanent"], "self_player": c["target.own_harm.self_player"],
                "face": c["target.face"],
                "face_over_kill": {k: c[f"target.face_over_kill.{k}"] for k in ("face_lethal", "face_low", "face_high")},
            },
            "self_kill": {"own_turn": c["self_kill.own_turn"], "other_turn": c["self_kill.other_turn"],
                          "rate_per_game": rate(c["self_kill.own_turn"] + c["self_kill.other_turn"], c["games"]),
                          "actions": dict(self.self_kill_actions)},
            "card_use": cards,
            "mulligan": {
                "odd_keep": c["mulligan.odd_keep"], "odd_mulligan": c["mulligan.odd_mulligan"],
                "by_hand": {k: dict(v) for k, v in sorted(self.keep_by_lands.items())},
            },
            "examples": dict(self.ex),
        }
        g = c["seat_games"]
        out["per_seat_game"] = {
            "decl_lethal_missed": rate(c["combat.decl_lethal_missed.partial"] + c["combat.decl_lethal_missed.none"], g),
            "lethal_not_closed_exact": rate(sum(lethal[k]["turns"] - lethal[k]["closed"] for k in lethal if "approx" not in k
                                                and k.startswith("total")), g),
            "attack_into_losing_block": rate(c["combat.attack_into_losing_block.plain"], g),
            "chump_not_facing_lethal": rate(c["combat.chump.not_facing_lethal"], g),
            "free_block_missed": rate(c["combat.free_block_missed"], g),
            "empty_board_held_back": rate(c["combat.empty_board_held_back"], g),
            "land_not_played": rate(c["mana.land_not_played"], g),
            "sorcery_speed_left": rate(c["mana.pass_with_castable.sorcery_speed_left"], g),
            "target_no_effect": rate(c["target.no_effect_while_effect_offered"], g),
            "self_kill": rate(c["self_kill.own_turn"] + c["self_kill.other_turn"], g),
            "target_own_harm": rate(c["target.own_harm.own_permanent"] + c["target.own_harm.self_player"], g),
        }
        return out


def markdown(s: dict, top_cards: int = 25) -> str:
    L = ["# Play audit", ""]
    t = s["totals"]
    L.append(f"games {t['games']}, seat-games {t['seat_games']}, decisions {t['decisions']}, own turns {t['own_turns']}")
    L += ["", "## Per seat-game", "", "| metric | per seat-game |", "| --- | ---: |"]
    L += [f"| {k} | {v} |" for k, v in s["per_seat_game"].items()]
    L += ["", "## 1 Lethal", "", "| verdict.tier | turns | closed | won later | lost | draw | not closed | no attack | partial | all |",
          "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for k, d in s["lethal"].items():
        m = d["missed_attack"]
        L.append(f"| {k} | {d['turns']} | {d['closed']} | {d['won_later']} | {d['lost']} | {d['draw']} | {d['not_closed_rate']} "
                 f"| {m['none']} | {m['partial']} | {m['all']} |")
    for sec in ("combat", "mana", "targeting", "self_kill"):
        L += ["", f"## {sec}", ""]
        L += [f"- {k}: {v}" for k, v in s[sec].items()]
    L += ["", "## Card use (lowest games-used rate first)", "", "| action | offered rows | chosen | games offered | games used | rate |",
          "| --- | ---: | ---: | ---: | ---: | ---: |"]
    for x in s["card_use"][:top_cards]:
        L.append(f"| {x['action']} | {x['offered_rows']} | {x['chosen']} | {x['games_offered']} | {x['games_used']} | {x['games_used_rate']} |")
    L += ["", "## Mulligan", "", f"- odd keeps {s['mulligan']['odd_keep']}, odd mulligans {s['mulligan']['odd_mulligan']}", ""]
    L += [f"- {k}: {v}" for k, v in s["mulligan"]["by_hand"].items()]
    L += ["", "## Examples", ""]
    for k, items in s["examples"].items():
        L.append(f"### {k}")
        L += [f"- {json.dumps(i, ensure_ascii=False)}" for i in items]
        L.append("")
    return "\n".join(L) + "\n"


def shard_paths(inputs: Sequence[str]) -> List[Path]:
    out: List[Path] = []
    for p in map(Path, inputs):
        out += sorted(p.rglob("*.arrow")) if p.is_dir() else [p]
    return out


def pair_seats(tables: Sequence[Tuple[pa.Table, Path]]) -> List[Tuple[pa.Table, str]]:
    """Join per-seat shards of one game (self-play writes one shard per agent seat, same file name in sibling
    folders) into one table in decision order, so cross-seat metrics (self-kill, kills closed later) see both
    seats. Shards that are not one game's distinct seats with disjoint decision ids stay separate."""
    if len(tables) < 2:
        return [(t, str(p)) for t, p in tables]
    metas = [shards.metadata(t) for t, _ in tables]
    seats = [m.get("agent_seat") for m in metas]
    keys = {(m.get("match_id"), m.get("game_number")) for m in metas}
    ids = [set(t.column("decision_id").to_pylist()) for t, _ in tables]
    disjoint = sum(len(x) for x in ids) == len(set().union(*ids))
    if len(keys) != 1 or None in seats or len(set(seats)) != len(seats) or not disjoint:
        return [(t, str(p)) for t, p in tables]
    first = tables[0][0]
    joined = pa.concat_tables([t.replace_schema_metadata(first.schema.metadata) for t, _ in tables])
    order = np.argsort(joined.column("decision_id").to_numpy(), kind="stable")
    return [(joined.take(pa.array(order)), "+".join(str(p) for _, p in tables))]


def low_priority():
    """Idle CPU priority (Windows) or nice 19, so an audit never competes with training."""
    try:
        if sys.platform == "win32":
            import ctypes
            k = ctypes.windll.kernel32
            k.SetPriorityClass(k.GetCurrentProcess(), 0x40)
        else:
            import os
            os.nice(19)
    except Exception:
        pass


def run(paths: Sequence[Path], deciders=None, examples: int = 5, limit: Optional[int] = None,
        names: Optional[Names] = None, protocols: Sequence[int] = (), side: str = "") -> dict:
    audit = Audit(names or Names(), deciders, examples)
    errors = 0
    groups: Dict[str, List[Path]] = {}
    for p in (paths[:limit] if limit else paths):
        groups.setdefault(p.name, []).append(p)
    done = 0
    for name, group in groups.items():
        tables = []
        for p in group:
            try:
                tables.append((shards.read_shard(p, protocols=protocols), p))
            except Exception as e:  # noqa: BLE001 - a bad shard is counted, not fatal
                errors += 1
                print(f"skip {p}: {e}", file=sys.stderr)
        seats = None
        if side:
            seats = {int(shards.metadata(t).get("agent_seat", -1)) for t, p in tables if side in str(p)}
            if not seats:
                continue
        for table, label in pair_seats(tables):
            game = Game(table, label)
            game.audit_seats = seats
            audit.add(game)
        done += len(group)
        if done // 500 != (done - len(group)) // 500:
            print(f"{done} shards", file=sys.stderr)
    s = audit.summary()
    s["totals"]["shard_errors"] = errors
    return s


def main(argv: Optional[Sequence[str]] = None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("inputs", nargs="+", help="shard files or folders (searched recursively for *.arrow)")
    ap.add_argument("--out", help="JSON report")
    ap.add_argument("--md", help="markdown report")
    ap.add_argument("--deciders", default="", help="audit only rows with these decider values (1 model, 2 Forge AI)")
    ap.add_argument("--examples", type=int, default=5)
    ap.add_argument("--limit", type=int)
    ap.add_argument("--protocols", default="", help="further protocol versions to accept")
    ap.add_argument("--side", default="", help="audit only the seats whose shard path contains this text "
                                               "(one side of a match between two agent settings; games stay joined)")
    a = ap.parse_args(argv)
    low_priority()
    deciders = [int(x) for x in a.deciders.split(",") if x]
    protocols = [int(x) for x in a.protocols.split(",") if x]
    s = run(shard_paths(a.inputs), deciders or None, a.examples, a.limit, protocols=protocols, side=a.side)
    text = json.dumps(s, indent=1, ensure_ascii=False)
    if a.out:
        Path(a.out).write_text(text, encoding="utf-8")
    if a.md:
        Path(a.md).write_text(markdown(s), encoding="utf-8")
    if not a.out and not a.md:
        print(text)


if __name__ == "__main__":
    main()
