"""ONNX export: the contract (names, dtypes, dynamic axes, metadata, no privileged input) and a round trip through
ONNX Runtime compared with PyTorch on the sample shard."""

import numpy as np
import pytest

torch = pytest.importorskip("torch")
onnx = pytest.importorskip("onnx")
ort = pytest.importorskip("onnxruntime")

from magicdosa import shards, versions  # noqa: E402
from magicdosa.export import OUTPUTS, export_onnx  # noqa: E402
from magicdosa.model import PlayNet, to_tensors  # noqa: E402


@pytest.fixture(scope="module")
def exported(table, config, tmp_path_factory):
    net = PlayNet(config).eval()
    example = shards.training_batch(table, [0, 1])["inputs"]
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    path = export_onnx(net, example, tmp_path_factory.mktemp("onnx") / "play.onnx", "test-0", names)
    return net, path


def test_contract(exported):
    _, path = exported
    model = onnx.load(str(path))
    inputs = [i.name for i in model.graph.input]
    assert inputs == list(shards.MODEL_INPUTS)
    assert not any(n.startswith("priv_") for n in inputs)
    assert [o.name for o in model.graph.output] == list(OUTPUTS)
    meta = {p.key: p.value for p in model.metadata_props}
    assert meta["encoder_version"] == str(versions.ENCODER_VERSION)
    assert meta["protocol_version"] == str(versions.PROTOCOL_VERSION)
    assert meta["vocab_version"] == str(versions.VOCAB_VERSION)
    assert meta["model_version"] == str(versions.MODEL_VERSION)
    assert meta["model_name"] == "test-0"
    assert meta["match_head"] == "false"
    dims = {i.name: [d.dim_param or d.dim_value for d in i.type.tensor_type.shape.dim] for i in model.graph.input}
    assert dims["token_feat"][:2] == ["batch", "tokens"]
    assert dims["cand_mask"] == ["batch", "candidates"]
    assert dims["rel_kind"] == ["batch", "relations"] and dims["deck_card"] == ["batch", "deck"]
    assert dims["global"][0] == "batch" and isinstance(dims["global"][1], int)
    out = {o.name: [d.dim_param or d.dim_value for d in o.type.tensor_type.shape.dim] for o in model.graph.output}
    assert out == {"policy_logits": ["batch", "candidates"], "value": ["batch"]}
    types = {i.name: i.type.tensor_type.elem_type for i in model.graph.input}
    assert types["token_card"] == onnx.TensorProto.INT64 and types["token_feat"] == onnx.TensorProto.FLOAT
    assert types["cand_mask"] == onnx.TensorProto.BOOL


def test_round_trip_matches_pytorch(exported, table):
    net, path = exported
    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    # all rows: another batch size and other padded widths than the export example
    x = shards.training_batch(table)["inputs"]
    # SYNTHETIC relation (the sample has none): token 0 targets token 1, so the relation bias path is compared too
    x["rel_src"][0, 0], x["rel_dst"][0, 0], x["rel_kind"][0, 0], x["rel_mask"][0, 0] = 0, 1, 4, True
    logits, value = sess.run(list(OUTPUTS), {k: x[k] for k in shards.MODEL_INPUTS})
    with torch.no_grad():
        tl, tv, _ = net(to_tensors(x))
    mask = x["cand_mask"]
    np.testing.assert_allclose(logits[mask], tl.numpy()[mask], rtol=1e-4, atol=1e-4)
    np.testing.assert_allclose(value, tv.numpy(), rtol=1e-4, atol=1e-5)
    assert logits.dtype == np.float32 and value.dtype == np.float32


def test_match_head_exports_match_value(table, config, tmp_path):
    """Model 5 (docs/match-value.md): a network with the match-result head exports `match_value` = sigmoid of the head,
    equal to PyTorch; the other outputs are as without the head."""
    from magicdosa.model import add_aux_heads
    torch.manual_seed(3)
    net = PlayNet(config)
    add_aux_heads(net, life=True, match=True)
    net.eval()
    example = shards.training_batch(table, [0, 1])["inputs"]
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    path = export_onnx(net, example, tmp_path / "m.onnx", "test-m", names)
    model = onnx.load(str(path))
    assert [o.name for o in model.graph.output] == list(OUTPUTS) + ["match_value"]
    assert {p.key: p.value for p in model.metadata_props}["match_head"] == "true"
    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    x = shards.training_batch(table)["inputs"]
    logits, value, match = sess.run(None, {k: x[k] for k in shards.MODEL_INPUTS})
    with torch.no_grad():
        tl, tv, pooled = net(to_tensors(x))
        tm = torch.sigmoid(net.match_logit(pooled))
    np.testing.assert_allclose(value, tv.numpy(), rtol=1e-4, atol=1e-5)
    np.testing.assert_allclose(match, tm.numpy(), rtol=1e-4, atol=1e-5)
    assert match.shape == value.shape and match.dtype == np.float32


def test_single_row(exported, table):
    """agent-core runs one decision at a time: batch 1, one relation slot."""
    net, path = exported
    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    x = shards.training_batch(table, [3])["inputs"]
    logits, value = sess.run(list(OUTPUTS), {k: x[k] for k in shards.MODEL_INPUTS})
    with torch.no_grad():
        tl, tv, _ = net(to_tensors(x))
    np.testing.assert_allclose(logits, tl.numpy(), rtol=1e-4, atol=1e-4)
    np.testing.assert_allclose(value, tv.numpy(), rtol=1e-4, atol=1e-5)


def test_ablated_net_exports_its_masking(table, config, tmp_path):
    """An ablated net (pretrain --ablate) carries its input masking into the ONNX graph."""
    import dataclasses
    from magicdosa.model import ablation_config
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    net = PlayNet(dataclasses.replace(config, **ablation_config(["rest", "potential_cast", "enc10"], names))).eval()
    path = export_onnx(net, shards.training_batch(table, [0, 1])["inputs"], tmp_path / "abl.onnx", "abl", names)
    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    x = shards.training_batch(table)["inputs"]
    tok = int(x["token_mask"][0].sum()) - 1
    x["token_kind"][0, tok], x["cand_ref0"][0, 0] = 6, tok
    logits, value = sess.run(list(OUTPUTS), {k: x[k] for k in shards.MODEL_INPUTS})
    x["token_feat"][0, tok] += 5.0
    x["cand_feat"][..., net.config.zero_candidate_cols] = 1.0
    x["global"][..., net.config.zero_global_cols] = 1.0  # enc10: e10_* global columns
    x["token_feat"][..., net.config.zero_token_cols] = 1.0
    logits2, value2 = sess.run(list(OUTPUTS), {k: x[k] for k in shards.MODEL_INPUTS})
    with torch.no_grad():
        tl, tv, _ = net(to_tensors(x))
    mask = x["cand_mask"]
    np.testing.assert_allclose(logits2[mask], logits[mask], atol=1e-5)
    np.testing.assert_allclose(logits2[mask], tl.numpy()[mask], rtol=1e-4, atol=1e-4)
    np.testing.assert_allclose(value2, tv.numpy(), rtol=1e-4, atol=1e-5)


# Golden values of an unablated net, made with the training venv's torch 2.15.0+cpu / onnx 1.23.2: the SHA-256 of the
# state dict after three AdamW steps from seed 0 on the sample shard (one thread), and of the exported ONNX graph with
# the exporter's source-location metadata (file paths, line numbers) stripped. First anchored on the code before input
# ablations existed (59213da, encoder-9 shard: b80603d6.../de24d1cf...); re-anchored on main cbef55e for the encoder-10
# sample shard (wider inputs). The current code on the encoder-9 shard still gives the first values exactly.
# Re-anchored again for the encoder-11 sample shard (2026-12-04, 6 global and 13 token columns more); the encoder-10
# shard still gives the encoder-10 values (780d637a.../67df92f7...) with this code.
# Re-anchored for the encoder-12 sample shard (2026-12-13, 14 global, 2 token and 6 candidate columns more, zero);
# encoder 11 gave 4e74d5ca.../f9bd788d...; model 4 (placement B: deck_feat, hand_mix) re-anchored with the deck_feat column.
# Vocabulary 8 (2026-12-14, 10 ability entries more: larger key table, so a different init): vocabulary 7 gave
# db912f63.../edad99f0... with this code. Vocabulary 8 final (protection keys with what they are from, and the
# keyword:protection:<from> strings: 1 ability and 3 strings more): the first vocabulary 8 gave bbbaa082.../469f7bd6....
# Model 6 (2026-12-16, per-group deck sums: more weights, so a different init order): model 5 gave 83128483./b9516fcd.
# Encoder 14 (2026-12-18, 21 candidate columns more, e14_pass_*, zero in the sample shard): encoder 13 gave 78f8ae39.../3418d650....
GOLDEN_TORCH = "2.15.0+cpu"
GOLDEN_STATE = "5b5337591ebd0a32e419e313d1ad3d19939c2d7ab29a092094990f03299d75a7"
GOLDEN_GRAPH = "0575f8f6e5cbd04de20f1adbdee7f4d6d0b096de61c18b386b3f29e25df79db1"


@pytest.mark.skipif(torch.__version__ != GOLDEN_TORCH, reason=f"golden values made with torch {GOLDEN_TORCH}")
def test_no_ablation_is_bit_identical_to_before(table, config, tmp_path):
    """Without --ablate the training and the exported ONNX are exactly the unablated net's (golden values above)."""
    import dataclasses
    import hashlib
    from magicdosa.pretrain import losses
    threads = torch.get_num_threads()
    torch.set_num_threads(1)
    try:
        torch.manual_seed(0)
        net = PlayNet(dataclasses.replace(config, aux_outcome=False))
        opt = torch.optim.AdamW(net.parameters(), lr=1e-3)
        b = shards.training_batch(table)
        for _ in range(3):
            net.train()
            terms = losses(net, b)
            loss = terms["policy"] + terms["value"]
            opt.zero_grad()
            loss.backward()
            opt.step()
    finally:
        torch.set_num_threads(threads)
    h = hashlib.sha256()
    for k, v in net.state_dict().items():
        h.update(k.encode())
        h.update(v.detach().numpy().tobytes())
    assert h.hexdigest() == GOLDEN_STATE
    net.eval()
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    path = export_onnx(net, shards.training_batch(table, [0, 1])["inputs"], tmp_path / "m.onnx", "golden", names)
    g = onnx.load(str(path)).graph
    for n in g.node:
        del n.metadata_props[:]
        n.doc_string = ""
    assert hashlib.sha256(g.SerializeToString()).hexdigest() == GOLDEN_GRAPH
