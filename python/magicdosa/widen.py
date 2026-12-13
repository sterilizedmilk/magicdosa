"""Widen an encoder-11 checkpoint (model 3) to encoder 12 (model 4), user decision 2026-12-13 (Q11).

    python -m magicdosa.widen --init <gen1 model.pt> --shard <an encoder-12 shard> --out <widened.pt>

The widened net computes exactly the old net's outputs at the start:
- the input layers `global_in`, `token_feat`, `cand_feat` gain zero columns for every feature the old net did not have
  (columns are matched by name, so an inserted column is handled as well as an appended one);
- deck group 8 (the opponent's hand prior, placement B) gets a zero embedding row, and its tokens stay out of the deck
  mean; `deck_feat` (no bias) starts at zero, and `hand_mix`'s last layer starts at zero, so the expected-hand vector
  adds nothing until training moves it;
- every other weight is copied. The auxiliary heads are not carried (they are added fresh by finetune).
The encoder-12 inputs then reach the network only through weights that start at zero.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict
from pathlib import Path
from typing import Dict, Mapping, Sequence

WIDE = {"global_in.weight": "global", "encoder.global_in.weight": "global",
        "token_feat.weight": "token", "encoder.token_feat.weight": "token",
        "cand_feat.weight": "candidate"}
GROUPS = ("global", "token", "candidate")


def _columns(old_w, old_names: Sequence[str], new_names: Sequence[str]):
    import torch
    missing = [n for n in old_names if n not in new_names]
    if missing:
        raise ValueError(f"features the new encoder dropped: {missing[:5]}")
    w = torch.zeros(old_w.shape[0], len(new_names), dtype=old_w.dtype)
    at = {n: i for i, n in enumerate(new_names)}
    for i, n in enumerate(old_names):
        w[:, at[n]] = old_w[:, i]
    return w


def widen_state(old: Mapping[str, object], old_features: Mapping[str, Sequence[str]],
                new_features: Mapping[str, Sequence[str]], net) -> Dict[str, object]:
    """The state dict of `net` (a fresh model-4 PlayNet of the new widths) filled from the model-3 state `old`."""
    import torch
    state = net.state_dict()
    out = {}
    for k, v in state.items():
        suffix = k.split(".", 1)[1] if k.startswith("encoder.") else k
        group = WIDE.get(k) or WIDE.get(suffix)
        if group is not None and k in old:
            out[k] = _columns(old[k], old_features[group], new_features[group])
        elif k.endswith("deck_group.weight") and k in old:
            w = torch.zeros_like(v)
            w[:old[k].shape[0]] = old[k]
            out[k] = w
        elif k.endswith("deck_feat.weight"):
            out[k] = torch.zeros_like(v)
        elif ".hand_mix.2." in k or k.startswith("hand_mix.2."):
            out[k] = torch.zeros_like(v)
        elif k in old:
            if tuple(old[k].shape) != tuple(v.shape):
                raise ValueError(f"{k}: shape {tuple(old[k].shape)} vs {tuple(v.shape)}")
            out[k] = old[k]
        elif ".hand_mix." in k or k.startswith("hand_mix."):
            out[k] = v                                    # hand_mix's first layer: fresh (its output is zeroed)
        else:
            raise ValueError(f"{k}: not in the old checkpoint")
    return out


def widen(ck: Mapping[str, object], new_features: Mapping[str, Sequence[str]], deck_width: int, seed: int = 0):
    """(net, config dict) of the widened checkpoint `ck` (a loaded model-3 checkpoint with `features`)."""
    import torch
    from .model import ModelConfig, PlayNet
    old_features = ck["features"]
    cfg = dict(ck["config"])
    cfg.pop("aux_outcome", None)
    cfg.update(global_width=len(new_features["global"]), token_width=len(new_features["token"]),
               candidate_width=len(new_features["candidate"]), deck_width=deck_width,
               aux_outcome=False, aux_life=False, aux_match=False)
    torch.manual_seed(seed)
    net = PlayNet(ModelConfig(**cfg))
    old_state = {k: v for k, v in ck["state"].items() if not k.startswith(("outcome.", "life.", "match."))}
    net.load_state_dict(widen_state(old_state, old_features, new_features, net))
    return net, asdict(net.config)


def main(argv=None) -> None:
    import torch
    from . import shards, versions
    p = argparse.ArgumentParser()
    p.add_argument("--init", required=True, help="encoder-11 / model-3 checkpoint (.pt) with feature names")
    p.add_argument("--shard", required=True, help="an encoder-12 shard: the new feature names")
    p.add_argument("--out", required=True)
    p.add_argument("--seed", type=int, default=0)
    a = p.parse_args(argv)
    ck = torch.load(a.init, map_location="cpu")
    if ck.get("model_version") != 3 or "features" not in ck:
        raise SystemExit(f"{a.init}: expected a model-3 checkpoint with feature names")
    table = shards.read_shard(a.shard)
    new = {g: shards.feature_names(table, g) for g in GROUPS}
    net, cfg = widen(ck, new, len(shards.feature_names(table, "deck")), a.seed)
    torch.save({"config": cfg, "state": net.state_dict(), "epoch": 0, "init": a.init, "widened_from": a.init,
                "model_version": versions.MODEL_VERSION, "encoder_version": versions.ENCODER_VERSION,
                "vocab_version": versions.VOCAB_VERSION, "features": new}, a.out)
    print(f"widened {a.init} -> {a.out}: " + ", ".join(f"{g} {len(ck['features'][g])}->{len(new[g])}" for g in GROUPS))


if __name__ == "__main__":
    main()
