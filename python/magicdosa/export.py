"""ONNX export of the play module for agent-core's ONNX Runtime (design 학습·평가 "추론 위치", "학습 데이터 경로").

Contract (also in docs/python-training.md):
- inputs: shards.MODEL_INPUTS, in that order; integer tensors int64, feature tensors float32, masks bool.
  Dynamic axes: batch, tokens, relations, deck, candidates. No privileged input exists in the graph.
- outputs: `policy_logits` float32 [batch, candidates] (padded candidates = -1e9; softmax over a row gives the policy
  over that step's candidates), `value` float32 [batch] (P(win) of the deciding seat, observation only), and, only
  for a network trained with the match-result head (model 5, docs/match-value.md), `match_value` float32 [batch]
  (P(the deciding seat wins the Bo3 match), draws as 0.5). A network without the head has no such output; agent-core
  refuses it for `-Dmagicdosa.search.leafValue=match`.
- metadata_props: protocol_version, encoder_version, vocab_version, model_version (versions.py; model_version is the
  network structure), match_head ("true" when `match_value` is there), model_name (the trained instance, given by the caller, e.g. "gen0-run1"), feature names of
  the shard the model was built for, input order.
The training-only critic is never exported.

The opponent-hand head goes to a file of its own (`export_opp_hand`, docs/hand-belief.md): inputs HAND_INPUTS (the play
inputs without the decision type and the candidates), output `opp_hand_logits` float32 [batch, deck] (the logit of "a
copy of this deck token's card is in the opponent's hidden hand", meaningful on deck group 8), metadata kind=opp_hand.
The play contract above is unchanged.
"""

from __future__ import annotations

import warnings
from pathlib import Path
from typing import Dict, Mapping, Sequence

import numpy as np
import torch

from . import versions
from .model import ExportWrapper, OppHandWrapper, PlayNet, upgrade_state
from .shards import MODEL_INPUTS

OUTPUTS = ("policy_logits", "value")

# Variable-length axis of each input (axis 0 is always the batch). Every axis has minimum size 1.
DYNAMIC: Dict[str, Dict[int, str]] = {}
for _name in MODEL_INPUTS:
    _axes = {0: "batch"}
    if _name.startswith("token_"):
        _axes[1] = "tokens"
    elif _name.startswith("attr_"):
        _axes[1] = "attrs"
    elif _name.startswith("rel_"):
        _axes[1] = "relations"
    elif _name.startswith("deck_"):
        _axes[1] = "deck"
    elif _name.startswith("cand_"):
        _axes[1] = "candidates"
    DYNAMIC[_name] = _axes
OUTPUT_AXES = {"policy_logits": {0: "batch", 1: "candidates"}, "value": {0: "batch"}, "match_value": {0: "batch"}}
MATCH_OUTPUT = "match_value"
HAND_INPUTS = tuple(k for k in MODEL_INPUTS if not k.startswith("cand_") and k != "decision_type")
HAND_OUTPUT = "opp_hand_logits"


def export_onnx(net: PlayNet, example: Mapping[str, np.ndarray], path: Path | str, model_name: str,
                feature_names: Mapping[str, Sequence[str]] | None = None, opset: int = 18,
                value_target: str = "mc") -> Path:
    """Writes `net` as ONNX to `path`, traced on `example` (a shards.training_batch(...)['inputs'])."""
    match = bool(getattr(net.config, "aux_match", False))
    outputs = list(OUTPUTS) + ([MATCH_OUTPUT] if match else [])
    wrapper = ExportWrapper(net, match).eval()
    return _export(wrapper, MODEL_INPUTS, outputs, example, path, opset, feature_names, {
        "model_name": model_name, "match_head": str(match).lower(),
        # F4 (2026-12-04): what the value head learned (magicdosa.value_target); the league compares and
        # promotes only within one value_target
        "value_target": value_target})


def export_opp_hand(net: PlayNet, example: Mapping[str, np.ndarray], path: Path | str, model_name: str,
                    feature_names: Mapping[str, Sequence[str]] | None = None, opset: int = 18) -> Path:
    """Writes `net`'s observation encoder and opponent-hand head as their own ONNX file (docs/hand-belief.md)."""
    if not getattr(net.config, "aux_opp_hand", False):
        raise ValueError("the network has no opponent-hand head (aux_opp_hand)")
    names = {g: v for g, v in (feature_names or {}).items() if g != "candidate"}
    return _export(OppHandWrapper(net, HAND_INPUTS).eval(), HAND_INPUTS, [HAND_OUTPUT], example, path, opset, names,
                   {"kind": "opp_hand", "model_name": model_name})


def _export(wrapper: torch.nn.Module, inputs: Sequence[str], outputs: Sequence[str], example: Mapping[str, np.ndarray],
            path: Path | str, opset: int, feature_names: Mapping[str, Sequence[str]] | None,
            extra: Mapping[str, str]) -> Path:
    import onnx

    path = Path(path)
    example = _widen(example)
    args = tuple(torch.from_numpy(example[k]) for k in inputs)
    dims = {name: torch.export.Dim(name, min=1) for name in ("batch", "tokens", "attrs", "relations", "deck",
                                                              "candidates")}
    shapes = tuple({axis: dims[name] for axis, name in DYNAMIC[k].items()} for k in inputs)
    with warnings.catch_warnings():
        # the exporter notes that each shared axis name is already taken by the same axis; harmless
        warnings.filterwarnings("ignore", message=".*will not be used, since it shares the same shape constraints")
        program = torch.onnx.export(wrapper, args, input_names=list(inputs), output_names=list(outputs),
                                    dynamic_shapes=(shapes,), opset_version=opset, dynamo=True, verbose=False)
    model = program.model_proto
    meta = {"protocol_version": str(versions.PROTOCOL_VERSION), "encoder_version": str(versions.ENCODER_VERSION),
            "vocab_version": str(versions.VOCAB_VERSION), "model_version": str(versions.MODEL_VERSION),
            **extra, "inputs": ",".join(inputs)}
    for group, names in (feature_names or {}).items():
        meta[group + "_features"] = ",".join(names)
    for k, v in meta.items():
        p = model.metadata_props.add()
        p.key, p.value = k, v
    onnx.checker.check_model(model)
    onnx.save(model, str(path))
    return path


def _widen(example: Mapping[str, np.ndarray]) -> Dict[str, np.ndarray]:
    """The export example with every variable axis at least 2 wide (and 2 rows), filled with masked padding.
    torch.export fixes an axis whose example size is 0 or 1, and the sample shard has a single (padded) relation
    slot. Padding values follow shards.make_batch: references -1, masks False, everything else 0."""
    out: Dict[str, np.ndarray] = {}
    for k in MODEL_INPUTS:
        v = example[k]
        if v.shape[0] < 2:
            v = np.concatenate([v, v[:1]], axis=0)
        if 1 in DYNAMIC[k] and v.shape[1] < 2:
            fill = -1 if k in ("rel_src", "rel_dst", "cand_ref0", "cand_ref1", "attr_token") else 0
            pad = np.full((v.shape[0], 2 - v.shape[1]) + v.shape[2:], fill, dtype=v.dtype)
            v = np.concatenate([v, pad], axis=1)
        out[k] = v
    return out


def main(argv=None) -> None:
    """python -m magicdosa.export --checkpoint <checkpoint.pt> --shard <any shard of the same encoder> --out <x.onnx>
    --name <model name> [--opp-hand: the opponent-hand head's file instead]"""
    import argparse
    from . import shards
    from .model import ModelConfig
    p = argparse.ArgumentParser()
    p.add_argument("--checkpoint", required=True)
    p.add_argument("--shard", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--name", required=True)
    p.add_argument("--opp-hand", action="store_true")
    a = p.parse_args(argv)
    from .finetune import check_checkpoint
    ck = torch.load(a.checkpoint, map_location="cpu")
    table = shards.read_shard(a.shard)
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate", "deck")}
    # the ONNX metadata names the shard's features: the checkpoint must have been trained on the same ones (S4)
    check_checkpoint(ck, a.checkpoint, {g: names[g] for g in ("global", "token", "candidate")})
    net = PlayNet(ModelConfig(**ck["config"]))
    net.load_state_dict(upgrade_state(ck["state"], net, ck["model_version"]))
    example = shards.training_batch(table, range(min(4, table.num_rows)))["inputs"]
    if a.opp_hand:
        print(export_opp_hand(net, example, a.out, a.name, names))
        return
    from .value_target import from_checkpoint
    print(export_onnx(net, example, a.out, a.name, names, value_target=from_checkpoint(ck)))


if __name__ == "__main__":
    main()
