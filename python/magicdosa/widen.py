"""Widen an encoder-11 checkpoint (model 3) to encoder 12 (model 4), user decision 2026-12-13 (Q11), or a model-4
checkpoint to a newer vocabulary (`--vocab`, vocabulary 7 -> 8, user 2026-12-14 "사이드 능력키 다 넣어").

    python -m magicdosa.widen --init <gen1 model.pt> --shard <an encoder-12 shard> --out <widened.pt>
    python -m magicdosa.widen --vocab <agent-core vocab.tsv> --init <model-4 .pt> --out <widened.pt>
    python -m magicdosa.widen --features <FeatureNames .json> --init <model-6 .pt> --out <widened.pt>   (encoder 14)

Vocabulary widening: an entry the old vocabulary lacked was encoded as "not in the vocabulary" (index 2), so its new
row in each embedding table starts as a copy of that table's row 2: every old input encodes to the same vectors and
the outputs are exactly the old net's. Tables grow when the counts pass the headroom; other weights are copied.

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
        elif ".deck_sum_mix." in k and k not in old:      # model 6: a fresh net's output layer is zero already
            out[k] = v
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


def widen_columns(ck: Mapping[str, object], new_features: Mapping[str, Sequence[str]]):
    """(net, config dict) of checkpoint `ck` (model 4-6, with `features`) on the input columns `new_features`
    (encoder 13 -> 14, docs/encoder.md "Encoder 14"). The input layers `global_in`, `token_feat`, `cand_feat` gain
    zero columns for the new features (matched by name); every other weight is copied, the auxiliary heads too. The
    widened net's outputs equal the old net's on every input whose old columns and indices are unchanged."""
    from .model import ModelConfig, PlayNet, upgrade_state
    import torch
    cfg = dict(ck["config"])
    cfg.update(global_width=len(new_features["global"]), token_width=len(new_features["token"]),
               candidate_width=len(new_features["candidate"]))
    net = PlayNet(ModelConfig(**cfg))
    old = upgrade_state(ck["state"], net, ck.get("model_version"))
    state = net.state_dict()
    out = {}
    for k, v in state.items():
        suffix = k.split(".", 1)[1] if k.startswith("encoder.") else k
        group = WIDE.get(k) or WIDE.get(suffix)
        if k not in old:
            raise ValueError(f"{k}: not in the old checkpoint")
        if group is not None:
            out[k] = _columns(old[k], ck["features"][group], new_features[group])
        elif tuple(old[k].shape) != tuple(v.shape):
            raise ValueError(f"{k}: shape {tuple(old[k].shape)} vs {tuple(v.shape)}")
        else:
            out[k] = old[k]
    net.load_state_dict(out)
    return net, asdict(net.config)


# embedding tables by vocabulary kind (model.py): the last-but-one name part of the weight
VOCAB_TABLES = {"card": ("card",), "key": ("ability",), "attr": ("string",), "cand_string": ("string", "card")}
OOV = 2


def widen_vocab_state(old: Mapping[str, object], old_vocab: Mapping[str, int], new_vocab: Mapping[str, int],
                      net) -> Dict[str, object]:
    """The state dict of `net` (built with the new vocabulary counts) from `old`: new entries' rows copy row 2."""
    import torch
    state = net.state_dict()
    out = {}
    for k, v in state.items():
        parts = k.split(".")
        kinds = VOCAB_TABLES.get(parts[-2]) if len(parts) >= 2 and parts[-1] == "weight" else None
        if k not in old:
            raise ValueError(f"{k}: not in the old checkpoint")
        if kinds is None:
            if tuple(old[k].shape) != tuple(v.shape):
                raise ValueError(f"{k}: shape {tuple(old[k].shape)} vs {tuple(v.shape)}")
            out[k] = old[k]
            continue
        o = old[k]
        w = v.clone()
        n = min(o.shape[0], w.shape[0])
        w[:n] = o[:n]
        used = max(old_vocab[kd] for kd in kinds)  # rows an old input can index
        for kd in kinds:
            if new_vocab[kd] < old_vocab[kd]:
                raise ValueError(f"vocabulary kind {kd} shrank: {old_vocab[kd]} -> {new_vocab[kd]}")
            if new_vocab[kd] > old_vocab[kd] and old_vocab[kd] < used:
                # a shared table (cand_string): this kind's new rows are another kind's old rows
                raise ValueError(f"{k}: new {kd} entries would reuse rows of another kind (old {old_vocab}, "
                                 f"new {new_vocab}); not an exact widening")
            w[old_vocab[kd]:new_vocab[kd]] = o[OOV]
        out[k] = w
    return out


def widen_vocab(ck: Mapping[str, object], new_vocab: Mapping[str, int]):
    """(net, config dict) of checkpoint `ck` (model 4) on the vocabulary counts `new_vocab` (shards.vocab_sizes)."""
    from .model import ModelConfig, PlayNet, upgrade_state
    cfg = dict(ck["config"])
    old_vocab = dict(cfg["vocab"])
    cfg["vocab"] = dict(new_vocab)
    net = PlayNet(ModelConfig(**cfg))
    old = upgrade_state(ck["state"], net, ck.get("model_version"))
    net.load_state_dict(widen_vocab_state(old, old_vocab, new_vocab, net))
    return net, asdict(net.config)


def main(argv=None) -> None:
    import torch
    from . import shards, versions
    p = argparse.ArgumentParser()
    p.add_argument("--init", required=True, help="encoder-11 / model-3 checkpoint (.pt) with feature names")
    p.add_argument("--shard", help="an encoder-12 shard: the new feature names")
    p.add_argument("--vocab", help="agent-core's vocab.tsv: widen a model-4 checkpoint to this vocabulary")
    p.add_argument("--features", help="agent-core FeatureNames JSON: widen a model-4..6 checkpoint to these input "
                   "columns (encoder 13 -> 14)")
    p.add_argument("--out", required=True)
    p.add_argument("--seed", type=int, default=0)
    a = p.parse_args(argv)
    if a.vocab:
        ck = torch.load(a.init, map_location="cpu")
        if ck.get("model_version") not in versions.SAME_WEIGHTS_MODELS:
            raise SystemExit(f"{a.init}: model_version {ck.get('model_version')}, expected {versions.MODEL_VERSION}")
        new_vocab = shards.vocab_sizes(a.vocab)  # checks the file's version is versions.VOCAB_VERSION
        state = {k: v for k, v in ck["state"].items()}
        net, cfg = widen_vocab({**ck, "state": state}, new_vocab)
        out = {k: v for k, v in ck.items() if k not in ("config", "state", "vocab_version")}
        out.update(config=cfg, state=net.state_dict(), vocab_version=versions.VOCAB_VERSION,
                   model_version=versions.MODEL_VERSION, vocab_widened_from=a.init)
        torch.save(out, a.out)
        print(f"widened {a.init} -> {a.out}: vocabulary " + ", ".join(
            f"{k} {ck['config']['vocab'][k]}->{new_vocab[k]}" for k in new_vocab))
        return
    if a.features:
        import json
        ck = torch.load(a.init, map_location="cpu")
        if ck.get("model_version") not in versions.SAME_WEIGHTS_MODELS or "features" not in ck:
            raise SystemExit(f"{a.init}: expected a model {versions.SAME_WEIGHTS_MODELS} checkpoint with feature names")
        spec = json.loads(Path(a.features).read_text(encoding="utf-8"))
        if spec.get("encoder_version") != versions.ENCODER_VERSION:
            raise SystemExit(f"{a.features}: encoder {spec.get('encoder_version')}, expected {versions.ENCODER_VERSION}")
        new = {g: list(spec[g]) for g in GROUPS}
        net, cfg = widen_columns(ck, new)
        out = {k: v for k, v in ck.items() if k not in ("config", "state", "features")}
        out.update(config=cfg, state=net.state_dict(), features=new, model_version=versions.MODEL_VERSION,
                   encoder_version=versions.ENCODER_VERSION, encoder_widened_from=a.init)
        torch.save(out, a.out)
        print(f"widened {a.init} -> {a.out}: " + ", ".join(f"{g} {len(ck['features'][g])}->{len(new[g])}" for g in GROUPS))
        return
    if not a.shard:
        raise SystemExit("--shard or --features is required without --vocab")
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
