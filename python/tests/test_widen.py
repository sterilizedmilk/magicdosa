"""Encoder 12 (Q11): widening an encoder-11 net keeps its outputs exactly; placement B's prior tokens and features."""

import dataclasses

import numpy as np
import pytest

from magicdosa import shards

torch = pytest.importorskip("torch")


def _old_net(config, table):
    """A model-3 equivalent on the encoder-11 columns: the same class with the hand path silenced and the model-3
    state (no deck_feat / hand_mix, 8 deck groups)."""
    from magicdosa.model import PlayNet
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    old = {g: [n for n in v if not n.startswith("e12_")] for g, v in names.items()}
    cfg = dataclasses.replace(config, global_width=len(old["global"]), token_width=len(old["token"]),
                              candidate_width=len(old["candidate"]))
    torch.manual_seed(3)
    net = PlayNet(cfg)
    with torch.no_grad():
        net.encoder.hand_mix[2].weight.zero_()
        net.encoder.hand_mix[2].bias.zero_()
    state = {k: v for k, v in net.state_dict().items() if "deck_feat" not in k and "hand_mix" not in k}
    state["encoder.deck_group.weight"] = state["encoder.deck_group.weight"][:8]
    return net, state, old, names


def _batch(table, rng, names, old):
    b = shards.training_batch(table)["inputs"]
    keep = {g: [i for i, n in enumerate(names[g]) if n in old[g]] for g in names}
    new = {k: v.copy() for k, v in b.items()}
    # encoder-12 values present and non-zero in the new batch
    for key, g in (("global", "global"), ("token_feat", "token"), ("cand_feat", "candidate")):
        e12 = [i for i, n in enumerate(names[g]) if n.startswith("e12_")]
        new[key][..., e12] = rng.uniform(0.1, 1.0, new[key][..., e12].shape).astype(np.float32)
    # three hand-prior deck tokens per row
    B, D = b["deck_card"].shape
    add = 3
    new["deck_card"] = np.concatenate([b["deck_card"], np.full((B, add), 5)], 1)
    new["deck_count"] = np.concatenate([b["deck_count"], np.full((B, add), 2)], 1)
    new["deck_group"] = np.concatenate([b["deck_group"], np.full((B, add), 8)], 1)
    new["deck_mask"] = np.concatenate([b["deck_mask"], np.ones((B, add), bool)], 1)
    new["deck_feat"] = np.concatenate([b["deck_feat"], rng.uniform(0.1, 1, (B, add, b["deck_feat"].shape[2]))
                                       .astype(np.float32)], 1)
    old_b = {k: v for k, v in b.items()}
    old_b["global"] = b["global"][..., keep["global"]]
    old_b["token_feat"] = b["token_feat"][..., keep["token"]]
    old_b["cand_feat"] = b["cand_feat"][..., keep["candidate"]]
    return old_b, new


def test_widened_net_starts_equal(table, config):
    from magicdosa.model import to_tensors
    from magicdosa.widen import widen
    net, state, old, names = _old_net(config, table)
    ck = {"config": dataclasses.asdict(net.config), "state": state, "features": old, "model_version": 3}
    wide, _ = widen(ck, names, net.config.deck_width)
    old_b, new_b = _batch(table, np.random.default_rng(0), names, old)
    net.eval()
    wide.eval()
    with torch.no_grad():
        l0, v0, _ = net(to_tensors(old_b))
        l1, v1, _ = wide(to_tensors(new_b))
    np.testing.assert_allclose(l1.numpy(), l0.numpy(), rtol=1e-5, atol=1e-5)
    np.testing.assert_allclose(v1.numpy(), v0.numpy(), rtol=1e-5, atol=1e-6)


def test_hand_prior_tokens_reach_the_value_once_trained(table, config):
    """A fresh model-4 net reads the prior tokens (they change the value), and only through the hand path: they do not
    enter the deck mean."""
    from magicdosa.model import PlayNet, to_tensors
    torch.manual_seed(0)
    net = PlayNet(config).eval()
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    _, with_prior = _batch(table, np.random.default_rng(1), names, names)
    base = shards.training_batch(table)["inputs"]
    no_prior = {**with_prior, **{k: base[k] for k in ("deck_card", "deck_count", "deck_group", "deck_mask", "deck_feat")}}
    with torch.no_grad():
        _, v_base, _ = net(to_tensors(no_prior))
        _, v_prior, _ = net(to_tensors(with_prior))
        net.encoder.hand_mix[2].weight.zero_()
        net.encoder.hand_mix[2].bias.zero_()
        _, s_base, _ = net(to_tensors(no_prior))
        _, s_prior, _ = net(to_tensors(with_prior))
    assert not np.allclose(v_base.numpy(), v_prior.numpy())
    np.testing.assert_allclose(s_prior.numpy(), s_base.numpy(), rtol=1e-5, atol=1e-6)


def _vocab_old_new(config):
    """An older vocabulary (fewer ability and string entries) and the current one."""
    new = dict(config.vocab)
    old = dict(new, ability=new["ability"] - 9, string=new["string"] - 2)
    return old, new


@pytest.mark.parametrize("headroom", [64, 0])
def test_vocab_widening_keeps_old_inputs_bit_identical(table, config, headroom):
    """Vocabulary 7 -> 8 (user 12-14): an entry the old vocabulary lacked was read as "not in the vocabulary" (2); its
    new row copies that table's row 2, so old inputs give the same outputs, bit for bit (headroom 0: the tables grow)."""
    from magicdosa.model import PlayNet, to_tensors
    from magicdosa.widen import widen_vocab
    old_vocab, new_vocab = _vocab_old_new(config)
    cfg = dataclasses.replace(config, vocab=old_vocab, vocab_headroom=headroom)
    torch.manual_seed(5)
    net = PlayNet(cfg).eval()
    ck = {"config": dataclasses.asdict(cfg), "state": net.state_dict()}
    wide, wide_cfg = widen_vocab(ck, new_vocab)
    wide.eval()
    assert wide_cfg["vocab"] == new_vocab
    b = shards.training_batch(table)["inputs"]
    # old inputs: indices the old vocabulary knows, with OOV (2) where an entry is new
    old_b = {k: v.copy() for k, v in b.items()}
    for key, kind in (("token_key", "ability"), ("attr_string", "string")):
        v = old_b[key]
        v[v >= old_vocab[kind]] = 2
        v.flat[:: 7] = 2  # some explicit misses
    old_b["cand_string"] = np.minimum(old_b["cand_string"], max(old_vocab["string"], old_vocab["card"]) - 1)
    # the same rows read with the new vocabulary: what was a miss now names a new entry
    new_b = {k: v.copy() for k, v in old_b.items()}
    for key, kind in (("token_key", "ability"), ("attr_string", "string")):
        v = new_b[key]
        miss = v == 2
        v[miss] = np.random.default_rng(0).integers(old_vocab[kind], new_vocab[kind], miss.sum())
    with torch.no_grad():
        l0, v0, _ = net(to_tensors(old_b))
        l1, v1, _ = wide(to_tensors(old_b))
        l2, v2, _ = wide(to_tensors(new_b))
    for a, c in ((l0, l1), (v0, v1), (l0, l2), (v0, v2)):
        assert torch.equal(a, c)
    # and the new rows can then be trained apart from the miss row
    assert wide.encoder.key.weight.shape[0] == new_vocab["ability"] + headroom


def test_vocab_widening_refuses_a_shared_table_overlap(config):
    """cand_string holds string and card indices: new card entries inside the string range are not exact."""
    from magicdosa.model import PlayNet
    from magicdosa.widen import widen_vocab
    new = dict(config.vocab)
    if new["card"] >= new["string"]:
        pytest.skip("the sample vocabulary has more cards than strings")
    old = dict(new, card=new["card"] - 1)
    cfg = dataclasses.replace(config, vocab=old)
    net = PlayNet(cfg)
    with pytest.raises(ValueError, match="reuse rows"):
        widen_vocab({"config": dataclasses.asdict(cfg), "state": net.state_dict()}, new)


def test_column_widening_keeps_a_model6_net(table, config):
    """Encoder 14: new input columns (pass detail) start at zero weight; every other weight is the old net's."""
    from magicdosa.model import PlayNet, to_tensors
    from magicdosa.widen import widen_columns
    names = {g: shards.feature_names(table, g) for g in ("global", "token", "candidate")}
    old = {g: [n for n in v if not n.startswith("e12_")] for g, v in names.items()}
    cfg = dataclasses.replace(config, global_width=len(old["global"]), token_width=len(old["token"]),
                              candidate_width=len(old["candidate"]))
    torch.manual_seed(5)
    net = PlayNet(cfg)
    ck = {"config": dataclasses.asdict(cfg), "state": net.state_dict(), "features": old, "model_version": 6}
    wide, _ = widen_columns(ck, names)
    b = shards.training_batch(table)["inputs"]
    keep = {g: [i for i, n in enumerate(names[g]) if n in old[g]] for g in names}
    new = {k: v.copy() for k, v in b.items()}
    rng = np.random.default_rng(1)
    for key, g in (("global", "global"), ("token_feat", "token"), ("cand_feat", "candidate")):
        added = [i for i, n in enumerate(names[g]) if n not in old[g]]
        new[key][..., added] = rng.uniform(0.1, 1.0, new[key][..., added].shape).astype(np.float32)
    old_b = dict(b)
    old_b["global"] = b["global"][..., keep["global"]]
    old_b["token_feat"] = b["token_feat"][..., keep["token"]]
    old_b["cand_feat"] = b["cand_feat"][..., keep["candidate"]]
    net.eval()
    wide.eval()
    with torch.no_grad():
        l0, v0, _ = net(to_tensors(old_b))
        l1, v1, _ = wide(to_tensors(new))
    np.testing.assert_allclose(l1.numpy(), l0.numpy(), rtol=1e-5, atol=1e-5)
    np.testing.assert_allclose(v1.numpy(), v0.numpy(), rtol=1e-5, atol=1e-6)
