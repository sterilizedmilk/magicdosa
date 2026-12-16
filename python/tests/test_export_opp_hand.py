"""The opponent-hand head's own ONNX file (docs/hand-belief.md): the same numbers as PyTorch, observation inputs only."""

import dataclasses

import numpy as np
import pytest

torch = pytest.importorskip("torch")
onnx = pytest.importorskip("onnx")
ort = pytest.importorskip("onnxruntime")

from magicdosa import shards, versions  # noqa: E402
from magicdosa.export import HAND_INPUTS, HAND_OUTPUT, export_opp_hand  # noqa: E402
from magicdosa.model import PlayNet, to_tensors  # noqa: E402


def test_round_trip_and_inputs(table, config, tmp_path):
    net = PlayNet(dataclasses.replace(config, aux_opp_hand=True)).eval()
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate", "deck")}
    path = export_opp_hand(net, shards.training_batch(table, [0, 1])["inputs"], tmp_path / "hand.onnx", "h", names)
    model = onnx.load(str(path))
    inputs = [i.name for i in model.graph.input]
    assert inputs == list(HAND_INPUTS)
    assert not any(n.startswith(("priv_", "lbl_", "cand_")) for n in inputs)  # no hidden card, no candidate
    meta = {p.key: p.value for p in model.metadata_props}
    assert meta["kind"] == "opp_hand" and meta["model_version"] == str(versions.MODEL_VERSION)
    assert meta["inputs"] == ",".join(HAND_INPUTS)
    x = shards.training_batch(table)["inputs"]
    out, = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"]).run([HAND_OUTPUT],
                                                                                   {k: x[k] for k in HAND_INPUTS})
    with torch.no_grad():
        t = to_tensors(x)
        want = net.opp_hand_logits(t, net.encoder(t)[0]).numpy()
    np.testing.assert_allclose(out, want, atol=1e-4)


def test_a_network_without_the_head_is_refused(table, config, tmp_path):
    with pytest.raises(ValueError, match="opponent-hand"):
        export_opp_hand(PlayNet(config), shards.training_batch(table, [0, 1])["inputs"], tmp_path / "h.onnx", "h")
