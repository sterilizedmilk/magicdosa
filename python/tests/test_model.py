"""Placeholder play network on the sample shard: shapes, masking, critic isolation."""

import numpy as np
import pytest

torch = pytest.importorskip("torch")

from magicdosa import shards  # noqa: E402
from magicdosa.model import NEG, Critic, PlayNet, to_tensors  # noqa: E402


def test_forward_shapes_and_mask(table, config):
    b = shards.training_batch(table)
    net = PlayNet(config).eval()
    with torch.no_grad():
        logits, value, pooled = net(to_tensors(b["inputs"]))
    n, c = b["inputs"]["cand_mask"].shape
    assert logits.shape == (n, c) and value.shape == (n,) and pooled.shape == (n, config.d_model)
    assert (logits[~torch.from_numpy(b["inputs"]["cand_mask"])] == NEG).all()
    assert torch.isfinite(logits).all() and ((value > 0) & (value < 1)).all()
    assert torch.allclose(logits.softmax(-1).sum(-1), torch.ones(n))


def test_padding_does_not_change_outputs(table, config):
    """A row's outputs do not depend on the rest of the batch (padding is masked)."""
    net = PlayNet(config).eval()
    full = shards.training_batch(table)
    one = shards.training_batch(table, [0])
    with torch.no_grad():
        lf, vf, _ = net(to_tensors(full["inputs"]))
        lo, vo, _ = net(to_tensors(one["inputs"]))
    c = lo.shape[1]
    assert torch.allclose(lf[0, :c], lo[0], atol=1e-4)
    assert torch.allclose(vf[0], vo[0], atol=1e-5)


def test_one_policy_head_for_every_decision_type(table, config):
    """Model version 2: a single candidate-scoring head; the decision type is an input, so the same candidates
    score differently under another type, and the head's size does not grow with the number of types."""
    from magicdosa.model import N_DECISION_TYPES, PolicyHead
    net = PlayNet(config).eval()
    heads = [m for m in net.modules() if isinstance(m, PolicyHead)]
    assert len(heads) == 1 and not hasattr(net, "heads")
    d = config.d_model
    assert sum(p.numel() for p in heads[0].parameters()) == (2 * d * d + d) + N_DECISION_TYPES * d + (d + 1)
    b = shards.training_batch(table)
    x = to_tensors(b["inputs"])
    other = dict(x)
    other["decision_type"] = (x["decision_type"] + 1) % N_DECISION_TYPES
    with torch.no_grad():
        a, va, _ = net(x)
        o, vo, _ = net(other)
    mask = torch.from_numpy(b["inputs"]["cand_mask"])
    assert not torch.allclose(a[mask], o[mask])
    assert torch.allclose(va, vo)          # the value head does not read the decision type


def test_critic_gradient_stays_off_the_shared_encoder(table, config):
    b = shards.training_batch(table)
    net, critic = PlayNet(config), Critic(config)
    _, _, pooled = net(to_tensors(b["inputs"]))
    critic(pooled, to_tensors(b["privileged"])).sum().backward()
    assert all(p.grad is None for p in net.parameters())
    assert any(p.grad is not None for p in critic.parameters())


def test_reset_policy_head_keeps_encoder_and_value(config):
    from magicdosa.model import POLICY_HEAD, PlayNet, reset_policy_head
    torch.manual_seed(1)
    net = PlayNet(config)
    before = {k: v.clone() for k, v in net.state_dict().items()}
    reset_policy_head(net, seed=7)
    after = net.state_dict()
    for k, v in after.items():
        top = k.split(".")[0]
        if top in POLICY_HEAD and v.dtype.is_floating_point and v.numel() > 1:
            assert not torch.equal(v, before[k]), k
        elif top not in POLICY_HEAD:
            assert torch.equal(v, before[k]), k
    again = PlayNet(config)
    reset_policy_head(again, seed=7)
    assert all(torch.equal(again.state_dict()[k], v) for k, v in after.items() if k.split(".")[0] in POLICY_HEAD)


def test_attributes_reach_their_token(table, config):
    """Model version 3 (encoder 7): an attribute (keyword, type, counter) is a string embedding times its value added
    to its token; masked attributes change nothing, and a real one changes the outputs."""
    import numpy as np
    net = PlayNet(config).eval()
    b = shards.training_batch(table, [0])["inputs"]
    with torch.no_grad():
        base_l, base_v, _ = net(to_tensors(b))
        masked = dict(b, attr_token=np.array([[0]]), attr_string=np.array([[5]]), attr_value=np.array([[1.0]], np.float32),
                      attr_mask=np.array([[False]]))
        ml, mv, _ = net(to_tensors(masked))
        real = dict(masked, attr_mask=np.array([[True]]))
        rl, rv, _ = net(to_tensors(real))
    assert torch.allclose(ml, base_l) and torch.allclose(mv, base_v)
    assert not torch.allclose(rv, base_v)


def test_input_ablations_ignore_their_inputs(table, config):
    """--ablate rest / potential_cast: the masked inputs change nothing, with the same weights shape and state dict."""
    import dataclasses
    from magicdosa.model import ablation_config
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    abl = dataclasses.replace(config, **ablation_config(["rest", "potential_cast"], names))
    assert abl.ablate == ["rest", "potential_cast"] and len(abl.zero_candidate_cols) == 10
    assert abl.zero_token_cols == [names["token"].index("potential_cast")] and abl.drop_token_kinds == [6]
    torch.manual_seed(0)
    plain = PlayNet(config).eval()
    net = PlayNet(abl).eval()
    assert net.state_dict().keys() == plain.state_dict().keys()
    net.load_state_dict(plain.state_dict())
    b = shards.training_batch(table)
    x = {k: v.copy() for k, v in b["inputs"].items()}
    # one real token becomes a potential cast, referenced by a candidate
    row, tok = 0, int(x["token_mask"][0].sum()) - 1
    x["token_kind"][row, tok] = 6
    x["cand_ref0"][row, 0] = tok
    y = {k: v.copy() for k, v in x.items()}
    rng = np.random.default_rng(1)
    y["token_feat"][row, tok] = rng.normal(size=y["token_feat"].shape[-1])
    y["token_card"][row, tok] = 3
    y["token_feat"][..., abl.zero_token_cols] = 1.0
    y["cand_feat"][..., abl.zero_candidate_cols] = rng.normal(size=(*y["cand_feat"].shape[:-1], 10))
    with torch.no_grad():
        la, va, _ = net(to_tensors(x))
        lb, vb, _ = net(to_tensors(y))
        pa, _, _ = plain(to_tensors(x))
        pb, _, _ = plain(to_tensors(y))
    assert torch.allclose(la, lb, atol=1e-5) and torch.allclose(va, vb, atol=1e-6)
    assert not torch.allclose(pa, pb, atol=1e-3)  # the same change does reach an unablated net
    with pytest.raises(ValueError, match="unknown ablation"):
        ablation_config(["nothing"], names)


def test_enc10_ablation_masks_global_token_and_candidate_columns(table, config):
    """--ablate enc10 zeroes every e10_* column of the encoder-10 sample shard in the global, token and candidate
    groups (and only those), and is refused on a schema without e10_* columns."""
    import dataclasses
    from magicdosa.model import ablation_config
    names = {g: list(shards.feature_names(table, g)) for g in ("global", "token", "candidate")}
    e10 = {g: [i for i, n in enumerate(names[g]) if n.startswith("e10_")] for g in names}
    assert all(e10.values())  # encoder 10 adds e10_* columns to all three groups
    with pytest.raises(ValueError, match="ablation enc10: no feature matches"):
        ablation_config(["enc10"], {g: [n for n in names[g] if not n.startswith("e10_")] for g in names})
    abl = dataclasses.replace(config, **ablation_config(["enc10"], names))
    assert abl.ablate == ["enc10"] and abl.drop_token_kinds == []
    for g in names:
        assert getattr(abl, f"zero_{g}_cols") == e10[g]
    torch.manual_seed(0)
    plain = PlayNet(config).eval()
    net = PlayNet(abl).eval()
    assert net.state_dict().keys() == plain.state_dict().keys()
    net.load_state_dict(plain.state_dict())
    x = dict(shards.training_batch(table)["inputs"])
    rng = np.random.default_rng(2)
    for key, g in (("global", "global"), ("token_feat", "token"), ("cand_feat", "candidate")):
        y = {k: v.copy() for k, v in x.items()}
        cols = getattr(abl, f"zero_{g}_cols")
        y[key][..., cols] = rng.normal(size=(*y[key].shape[:-1], len(cols)))
        with torch.no_grad():
            la, va, _ = net(to_tensors(x))
            lb, vb, _ = net(to_tensors(y))
            pa, qa, _ = plain(to_tensors(x))
            pb, qb, _ = plain(to_tensors(y))
        assert torch.allclose(la, lb, atol=1e-5) and torch.allclose(va, vb, atol=1e-6), g
        assert not (torch.allclose(pa, pb, atol=1e-4) and torch.allclose(qa, qb, atol=1e-5)), g
