"""Match module: a matchup model learned from sideboarding outcomes (design 학습·평가 "결정 모듈 구조", the match module;
docs/sideboard-learning.md).

Predicts, for a seat about to play game 2 or 3 of a Bo3 match, P(win this game) and P(win the match) from:
- my_delta [B, V]: the 60 it will play minus its registered main deck, copies per vocabulary card index;
- my_main [B, V]: its registered main deck; opp_main [B, V]: the opponent's registered main deck;
- context [B, 5]: game 2, game 3, my games won, opponent's games won, on the play (1 / 0, 0.5 not known yet; it is not
  known while sideboarding, so training always gives 0.5).

V is agent-core's vocabulary card table size (indices 0-2 reserved). Every input is a count agent-core reads from
MatchPlayer (main, current_deck) and MatchContext; nothing is classified by hand. The opponent's own swaps are not an
input (unknown when deciding); the model averages over them as the training games did.

Structure (small on purpose; the data is a few thousand games): the decks enter through two linear embeddings
(registered main / 60 -> d; the registered mains come from the shards, sideboard_data's
<table>.mains.json); a swap plan enters linearly, card c's effect = u_c + (E h_opp)_c + (F h_my)_c, so a card's value depends on
the opponent's deck and on my own and on my own (+ (F h_my)_c). Game and match logits share the card effects.

Train / validate (holdout by match) and export:
    python -m magicdosa.sideboard_model train <table.csv> <out dir> [--epochs N] [--dim d] [--seed s]
Outputs <out dir>/sideboard-match.onnx (metadata: model_kind, sideboard_model_version, vocab_version, card_count,
inputs) and report.json (validation log loss / Brier against the matchup-only and constant baselines, per-matchup land
effects).
"""

from __future__ import annotations

import argparse
import json
import math
import random
from collections import defaultdict
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

from . import versions
from .sideboard_data import CardTable, read_csv, read_mains

INPUTS = ("my_delta", "my_main", "opp_main", "context")
OUTPUTS = ("game_value", "match_value")
CONTEXT = ("game2", "game3", "my_games_won", "opp_games_won", "on_the_play")
MODEL_KIND = "sideboard-match"


def card_count(cards: CardTable) -> int:
    return 3 + len(cards.oracle_of)


def features(rows: List[dict], cards: CardTable, registered: Dict[str, Dict[str, int]]):
    """Input arrays for table rows (wins_before already applied). `registered` maps deck name -> registered main
    (oracle_id -> copies), see mains_from_decks."""
    V = card_count(cards)
    index = {o: i for i, o in cards.oracle_of.items()}
    n = len(rows)
    delta = np.zeros((n, V), np.float32)
    my_main = np.zeros((n, V), np.float32)
    opp_main = np.zeros((n, V), np.float32)
    ctx = np.zeros((n, len(CONTEXT)), np.float32)
    for k, r in enumerate(rows):
        for o in r["cards_in"]:
            delta[k, index[o]] += 1
        for o in r["cards_out"]:
            delta[k, index[o]] -= 1
        for o, c in registered[r["deck"]].items():
            my_main[k, index[o]] = c
        for o, c in registered[r["opp_deck"]].items():
            opp_main[k, index[o]] = c
        g = r["game_number"]
        # games won before this game: the match's results are not in the row, so rebuild them from game order
        ctx[k] = [g == 2, g == 3, r["_wins_before"], r["_losses_before"],
                  0.5]   # on the play: not known while sideboarding (agent-core passes 0.5), so not learned from
                         # the game's actual play/draw; the slot stays for a protocol that sideboards after the choice
    return {"my_delta": delta, "my_main": my_main, "opp_main": opp_main, "context": ctx}


def wins_before(rows: List[dict]) -> None:
    """Adds _wins_before / _losses_before to each row (per match and seat, from the earlier games' results)."""
    by = defaultdict(dict)
    for r in rows:
        by[(r["match_id"], r["seat"])][r["game_number"]] = r["result"]
    for r in rows:
        res = by[(r["match_id"], r["seat"])]
        earlier = [res[g] for g in range(1, r["game_number"]) if g in res]
        r["_wins_before"] = float(sum(1 for x in earlier if x == 1.0))
        r["_losses_before"] = float(sum(1 for x in earlier if x == 0.0))


ATTRS = ("land", "mana_value")


def card_attrs(cards: CardTable) -> np.ndarray:
    """[V, len(ATTRS)]: per vocabulary card index, Forge's land flag and the printed mana value / 10 (card-costs.tsv,
    built from Forge's card rules). Rows of cards not in card-costs.tsv (tokens, reserved indices) stay 0."""
    a = np.zeros((card_count(cards), len(ATTRS)), np.float32)
    for i, o in cards.oracle_of.items():
        if o in cards.land:
            a[i] = [1.0 if cards.land[o] else 0.0, cards.mana_value.get(o, 0) / 10.0]
    return a


def build_net(V: int, dim: int, attrs: np.ndarray):
    import torch
    from torch import nn

    class MatchModule(nn.Module):
        def __init__(self):
            super().__init__()
            self.emb_my = nn.Linear(V, dim, bias=False)
            self.emb_opp = nn.Linear(V, dim, bias=False)
            self.card = nn.Parameter(torch.zeros(V))            # u: a card's effect against any deck
            self.card_vs = nn.Linear(dim, V, bias=False)         # E: its effect by the opponent's deck
            self.card_in = nn.Linear(dim, V, bias=False)         # F: its effect by my own deck (what it replaces)
            nn.init.zeros_(self.card_vs.weight)
            nn.init.zeros_(self.card_in.weight)
            self.base = nn.Linear(3 * dim + len(CONTEXT), 2)     # game and match logits without the swaps
            self.match_scale = nn.Parameter(torch.ones(1))
            # shared card attributes (constant, from Forge's card rules): a land or a 1-drop is worth the same in
            # every copy, so their effect is learned once per (my deck, opponent deck) instead of per card
            self.register_buffer("attrs", torch.from_numpy(attrs))
            self.attr_base = nn.Parameter(torch.zeros(attrs.shape[1]))
            self.attr_my = nn.Linear(dim, attrs.shape[1], bias=False)
            self.attr_opp = nn.Linear(dim, attrs.shape[1], bias=False)
            nn.init.zeros_(self.attr_my.weight)
            nn.init.zeros_(self.attr_opp.weight)

        def forward(self, my_delta, my_main, opp_main, context):
            hm = self.emb_my(my_main / 60.0)
            ho = self.emb_opp(opp_main / 60.0)
            eff = self.card + self.card_vs(ho) + self.card_in(hm)  # [B, V]
            eff = eff + (self.attr_base + self.attr_my(hm) + self.attr_opp(ho)) @ self.attrs.T
            swap = (my_delta * eff).sum(-1)
            base = self.base(torch.cat([hm, ho, hm * ho, context], -1))
            game = base[:, 0] + swap
            match = base[:, 1] + self.match_scale * swap
            return torch.sigmoid(game), torch.sigmoid(match), eff

        def l2(self):
            return (self.card ** 2).sum() + (self.card_vs.weight ** 2).sum() + (self.card_in.weight ** 2).sum()

    return MatchModule()


def _loss(p, y):
    p = np.clip(p, 1e-6, 1 - 1e-6)
    return float(-np.mean(y * np.log(p) + (1 - y) * np.log(1 - p))), float(np.mean((p - y) ** 2))


def train(rows: List[dict], mains: Dict[str, Dict[str, int]], cards: CardTable, epochs: int = 600, dim: int = 8,
          l2: float = 1e-1, seed: int = 0, holdout: float = 0.2, use_swaps: bool = True):
    import torch

    torch.manual_seed(seed)
    wins_before(rows)
    rows = [r for r in rows if r["deck"] in mains and r["opp_deck"] in mains]
    matches = sorted({r["match_id"] for r in rows})
    rnd = random.Random(seed)
    val_m = set(rnd.sample(matches, int(len(matches) * holdout))) if holdout > 0 else set()
    tr = [r for r in rows if r["match_id"] not in val_m]
    va = [r for r in rows if r["match_id"] in val_m]
    V = card_count(cards)
    net = build_net(V, dim, card_attrs(cards))
    opt = torch.optim.Adam(net.parameters(), lr=0.01)

    def tensors(rs):
        f = features(rs, cards, mains)
        if not use_swaps:
            f["my_delta"][:] = 0
        t = {k: torch.from_numpy(v) for k, v in f.items()}
        yg = torch.tensor([r["result"] for r in rs], dtype=torch.float32)
        ym = torch.tensor([r["match_result"] for r in rs], dtype=torch.float32)
        return t, yg, ym

    t_tr, yg_tr, ym_tr = tensors(tr)
    t_va, yg_va, ym_va = tensors(va) if va else (None, None, None)
    bce = torch.nn.BCELoss()
    best, best_state, history = math.inf, None, []
    for ep in range(epochs):
        net.train()
        opt.zero_grad()
        pg, pm, _ = net(**t_tr)
        loss = bce(pg, yg_tr) + bce(pm, ym_tr) + l2 * net.l2()
        loss.backward()
        opt.step()
        if va:
            net.eval()
            with torch.no_grad():
                vg, vm, _ = net(**t_va)
                vl = float(bce(vg, yg_va) + bce(vm, ym_va))
            history.append(vl)
            if vl < best:
                best, best_state = vl, {k: v.clone() for k, v in net.state_dict().items()}
    if best_state is not None:
        net.load_state_dict(best_state)
    net.eval()
    out = {"train_rows": len(tr), "val_rows": len(va), "best_val_loss": best if va else None,
           "best_epoch": int(np.argmin(history)) if history else None}
    if va:
        with torch.no_grad():
            vg, vm, _ = net(**t_va)
        later = np.array([r["game_number"] >= 2 for r in va])
        yg = yg_va.numpy()
        out["val_game_logloss_brier"] = _loss(vg.numpy(), yg)
        out["val_game_logloss_brier_games23"] = _loss(vg.numpy()[later], yg[later]) if later.any() else None
        out["val_match_logloss_brier"] = _loss(vm.numpy(), ym_va.numpy())
        const = float(np.mean([r["result"] for r in tr]))
        out["val_game_constant_baseline"] = _loss(np.full(len(va), const), yg)
    return net, out


def land_effects(net, mains: Dict[str, Dict[str, int]], cards: CardTable) -> Dict[str, Dict[str, float]]:
    """Per (my deck, opponent deck): the predicted log-odds change of taking one land out (mean over the main's lands,
    copy-weighted; the card that comes in instead is not counted)."""
    import torch

    index = {o: i for i, o in cards.oracle_of.items()}
    V = card_count(cards)
    res: Dict[str, Dict[str, float]] = {}
    def vec(m):
        v = torch.zeros(1, V)
        for o, c in m.items():
            v[0, index[o]] = c
        return v / 60.0

    for opp, om in sorted(mains.items()):
        for me, mm in sorted(mains.items()):
            with torch.no_grad():
                hm, ho = net.emb_my(vec(mm)), net.emb_opp(vec(om))
                eff = (net.card + net.card_vs(ho) + net.card_in(hm)
                       + (net.attr_base + net.attr_my(hm) + net.attr_opp(ho)) @ net.attrs.T)[0].numpy()
            lands = [(o, c) for o, c in mm.items() if cards.is_land(o)]
            if not lands:
                continue
            tot = sum(c for _, c in lands)
            res[f"{me} v {opp}"] = {"one_land_out": float(-sum(eff[index[o]] * c for o, c in lands) / tot)}
    return res


def export(net, cards: CardTable, path: Path, model_name: str) -> Path:
    import onnx
    import torch

    class Wrapper(torch.nn.Module):
        def __init__(self, n):
            super().__init__()
            self.n = n

        def forward(self, my_delta, my_main, opp_main, context):
            g, m, _ = self.n(my_delta, my_main, opp_main, context)
            return g, m

    V = card_count(cards)
    ex = (torch.zeros(2, V), torch.zeros(2, V), torch.zeros(2, V), torch.zeros(2, len(CONTEXT)))
    batch = torch.export.Dim("batch", min=1)
    program = torch.onnx.export(Wrapper(net).eval(), ex, input_names=list(INPUTS), output_names=list(OUTPUTS),
                                dynamic_shapes=({0: batch}, {0: batch}, {0: batch}, {0: batch}), opset_version=18,
                                dynamo=True, verbose=False)
    model = program.model_proto
    meta = {"model_kind": MODEL_KIND, "sideboard_model_version": str(versions.SIDEBOARD_MODEL_VERSION),
            "vocab_version": str(versions.VOCAB_VERSION), "card_count": str(V), "inputs": ",".join(INPUTS),
            "context": ",".join(CONTEXT), "outputs": ",".join(OUTPUTS), "model_name": model_name}
    for k, v in meta.items():
        p = model.metadata_props.add()
        p.key, p.value = k, v
    onnx.checker.check_model(model)
    path.parent.mkdir(parents=True, exist_ok=True)
    onnx.save(model, str(path))
    return path


def main(argv: Optional[Sequence[str]] = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("train")
    t.add_argument("table", type=Path)
    t.add_argument("out", type=Path)
    t.add_argument("--epochs", type=int, default=600)
    t.add_argument("--dim", type=int, default=8)
    t.add_argument("--l2", type=float, default=1e-1)
    t.add_argument("--seed", type=int, default=0)
    t.add_argument("--name", default="sideboard-match")
    a = ap.parse_args(argv)
    cards = CardTable.load()
    mains = read_mains(a.table)
    rows = read_csv(a.table)
    report = {"decks": sorted(mains)}
    _, base = train([dict(r) for r in rows], mains, cards, a.epochs, a.dim, a.l2, a.seed, use_swaps=False)
    report["matchup_only"] = base
    net, full = train([dict(r) for r in rows], mains, cards, a.epochs, a.dim, a.l2, a.seed)
    report["with_swaps"] = full
    report["land_effects"] = land_effects(net, mains, cards)
    # the exported model is refit on every match (no holdout), with the epoch count validation chose
    epochs = (full["best_epoch"] or a.epochs - 1) + 1
    net, _ = train([dict(r) for r in rows], mains, cards, epochs, a.dim, a.l2, a.seed, holdout=0)
    path = export(net, cards, a.out / "sideboard-match.onnx", a.name)
    report["onnx"] = str(path)
    (a.out / "report.json").write_text(json.dumps(report, indent=1), encoding="utf-8")
    print(json.dumps(report, indent=1))


if __name__ == "__main__":
    main()
