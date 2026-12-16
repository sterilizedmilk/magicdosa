"""Fixed leaf model of the speed regression bench under the current vocabulary (measurement only, never for play).

The bench must run the same network weights on every build. A build refuses a model of another vocabulary version, and
the vocabulary is append-only (old indices keep their rows; only the embedding tables grow). So this takes the bench's
frozen checkpoint, grows its card / ability / string tables to the current vocab.tsv (new rows zero: the bench's Izzet
mirror roots never index them) and exports it with the current versions.py. The example batch the export traces
comes from a shard of an older vocabulary: its indices are valid in the newer one (append-only), so only that check
is skipped while reading it.

usage (python/ as the working directory, the training venv):
  python ../scripts/perf/bench_leaf.py <checkpoint.pt> <any encoder-same shard.arrow> <out.onnx> <model name>
"""
import sys
from pathlib import Path

import torch

sys.path.insert(0, str(Path.cwd()))
from magicdosa import export, shards, versions  # noqa: E402
from magicdosa.model import ModelConfig, PlayNet, upgrade_state  # noqa: E402

GROWN = {"encoder.card.weight": "card", "encoder.key.weight": "ability", "encoder.attr.weight": "string"}


def grow(ck: dict, vocab: dict) -> dict:
    cfg = ck["config"]
    headroom = cfg.get("vocab_headroom", 64)
    sd = ck["state"]
    for key, kind in GROWN.items():
        need = vocab[kind] + headroom
        t = sd[key]
        if need > t.shape[0]:
            sd[key] = torch.cat([t, torch.zeros(need - t.shape[0], t.shape[1])])
    t = sd["cand_string.weight"]
    need = max(vocab["string"], vocab["card"]) + headroom
    if need > t.shape[0]:
        sd["cand_string.weight"] = torch.cat([t, torch.zeros(need - t.shape[0], t.shape[1])])
    for kind, n in vocab.items():
        if n < cfg["vocab"].get(kind, 0):
            raise ValueError(f"vocab {kind} shrank: {cfg['vocab'][kind]} -> {n} (the vocabulary is append-only)")
    cfg["vocab"] = dict(vocab)
    cfg.pop("aux_outcome", None)  # training-only head; its weights are not exported
    ck["vocab_version"] = versions.VOCAB_VERSION
    return ck


INPUTS = {"global": ("encoder.global_in.weight", "global_width"), "token": ("encoder.token_feat.weight", "token_width"),
          "candidate": ("cand_feat.weight", "candidate_width")}


def widen(ck: dict, names: dict) -> dict:
    """A newer encoder's feature columns: each group's input layer takes its columns by name, the checkpoint's columns
    keep their weights and new columns get zero weights. The bench needs a fixed network, not a good one, so a column
    whose meaning changed (encoder 9's mana after a cast) keeps its old weights, and a removed column's weights are
    dropped (encoder 10: my_noncombat, my_lethal_with_noncombat). Only this script does this (never for play or
    training)."""
    old = ck.get("features")
    if old is None:
        raise ValueError("the checkpoint has no feature names; it cannot be widened by name")
    for group, (key, width) in INPUTS.items():
        have, want = list(old[group]), list(names[group])
        if have == want:
            continue
        gone = [n for n in have if n not in want]
        if gone:
            print(f"{group}: {len(gone)} columns removed in this encoder, their weights dropped: {gone}")
        w = ck["state"][key]
        grown = torch.zeros(w.shape[0], len(want), dtype=w.dtype)
        for i, n in enumerate(have):
            if n in want:
                grown[:, want.index(n)] = w[:, i]
        ck["state"][key] = grown
        ck["config"][width] = len(want)
        print(f"{group}: {len(want) - len(have)} new columns with zero weights: {[n for n in want if n not in have]}")
    ck["features"] = {g: list(names[g]) for g in INPUTS}
    ck["encoder_version"] = versions.ENCODER_VERSION
    return ck


def read_example(path: str):
    real = versions.VOCAB_VERSION
    meta = shards.metadata(shards.ipc.open_file(shards.pa.BufferReader(open(path, "rb").read())).read_all())
    versions.VOCAB_VERSION = int(meta.get("vocab_version", real))  # only the vocabulary check is relaxed
    try:
        return shards.read_shard(path)
    finally:
        versions.VOCAB_VERSION = real


def main(argv):
    checkpoint, shard, out, name = argv
    vocab = shards.vocab_sizes(Path.cwd().parent / "agent-core/src/main/resources/magicdosa/agent/encoder/vocab.tsv")
    ck = grow(torch.load(checkpoint, map_location="cpu", weights_only=False), vocab)
    table = read_example(shard)
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    ck = widen(ck, names)
    from magicdosa.finetune import check_checkpoint
    if ck.get("model_version") == 3 and versions.MODEL_VERSION >= 4:
        ck["model_version"] = versions.MODEL_VERSION  # model 4 adds only zero-output parts, filled below; 5 no weights
    check_checkpoint(ck, checkpoint, names)
    deck = shards.feature_names(table, "deck") if "deck_features" in shards.metadata(table) else []
    if deck:
        ck["config"]["deck_width"] = len(deck)
        names["deck"] = deck
    net = PlayNet(ModelConfig(**ck["config"]))
    state = {k: v for k, v in ck["state"].items() if not k.startswith("outcome.")}
    if any(k not in state and ".deck_sum_mix." not in k for k in net.state_dict()):
        # a model-3 checkpoint on a model-4 net (encoder 12 placement B): deck group 8 and deck_feat start at zero and
        # hand_mix's output layer is zero, so the network computes what the checkpoint did (magicdosa.widen)
        from magicdosa.widen import widen_state
        same = {g: names[g] for g in ("global", "token", "candidate")}
        state = widen_state(state, same, same, net)
        print("model-4 parts added with zero output weights (magicdosa.widen)")
    net.load_state_dict(upgrade_state(state, net, 5))  # model 6's per-group deck sums at zero output
    example = shards.training_batch(table, range(min(4, table.num_rows)))["inputs"]
    print(export.export_onnx(net, example, out, name, names))
    print(f"vocab {versions.VOCAB_VERSION}: {vocab}")


if __name__ == "__main__":
    main(sys.argv[1:])
