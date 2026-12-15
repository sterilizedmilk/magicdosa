"""Model 6: the network can tell whose deck a card is in (main, sideboard, opponent's) and how many copies."""

import dataclasses

import numpy as np
import pytest

from magicdosa import shards, versions

torch = pytest.importorskip("torch")

from magicdosa.model import DECK_HAND_PRIOR, PlayNet, to_tensors, upgrade_state  # noqa: E402


def _live(net):
    """The net with a non-zero output layer on the deck sums, as after training."""
    with torch.no_grad():
        torch.nn.init.normal_(net.encoder.deck_sum_mix[2].weight, std=0.1)
    return net.eval()


def _run(net, x):
    with torch.no_grad():
        logits, value, _ = net(to_tensors(x))
    return logits.numpy(), value.numpy()


def _permuted(x, name):
    """`name` (deck_group or deck_count) permuted over each row's own deck tokens, the hand prior's left alone."""
    out = {**x, name: x[name].copy()}
    for i in range(len(x["deck_card"])):
        j = np.where(x["deck_mask"][i] & (x["deck_group"][i] != DECK_HAND_PRIOR))[0]
        out[name][i, j] = x[name][i, np.roll(j, len(j) // 3)]
    return out


@pytest.mark.parametrize("name", ["deck_group", "deck_count"])
def test_group_and_copies_reach_the_outputs(table, config, name):
    torch.manual_seed(0)
    net = PlayNet(config).eval()
    x = shards.training_batch(table)["inputs"]
    moved = _permuted(x, name)
    assert (moved[name] != x[name]).any()
    # without the per-group sums (zero output layer, as in model 5) the permutation is invisible: the defect
    np.testing.assert_allclose(_run(net, moved)[1], _run(net, x)[1], atol=1e-5)
    _live(net)
    assert np.abs(_run(net, moved)[1] - _run(net, x)[1]).max() > 1e-3


def test_a_main_sideboard_swap_is_visible_and_the_prior_is_not_summed(table, config):
    torch.manual_seed(1)
    net = _live(PlayNet(config))
    x = shards.training_batch(table)["inputs"]
    sums = net.encoder.deck_sums(to_tensors(x)).detach().numpy()
    prior = {**x, "deck_group": np.where(x["deck_mask"] & (x["deck_group"] == 2), DECK_HAND_PRIOR, x["deck_group"])}
    d = config.d_model
    got = net.encoder.deck_sums(to_tensors(prior)).detach().numpy()
    assert np.abs(sums[:, d:2 * d]).max() > 0 and np.abs(got[:, d:2 * d]).max() == 0   # group 2 left, group 8 no sum
    np.testing.assert_array_equal(np.delete(got, np.s_[d:2 * d], 1), np.delete(sums, np.s_[d:2 * d], 1))
    # token order and padding do not matter
    order = np.random.default_rng(0).permutation(x["deck_card"].shape[1])
    shuffled = {**x, **{k: x[k][:, order] for k in ("deck_card", "deck_count", "deck_group", "deck_mask", "deck_feat")}}
    np.testing.assert_allclose(net.encoder.deck_sums(to_tensors(shuffled)).detach().numpy(), sums, atol=1e-4)


def test_older_checkpoint_loads_with_the_same_outputs(table, config, tmp_path):
    from magicdosa import finetune
    torch.manual_seed(2)
    net = PlayNet(config).eval()
    x = shards.training_batch(table)["inputs"]
    old = {k: v for k, v in net.state_dict().items() if "deck_sum_mix" not in k}
    ck = {"config": dataclasses.asdict(config), "state": old, "model_version": 5,
          "encoder_version": versions.ENCODER_VERSION, "vocab_version": versions.VOCAB_VERSION}
    torch.save(ck, tmp_path / "m5.pt")
    up, _ = finetune.load_net(tmp_path / "m5.pt")
    again, _ = finetune.load_net(tmp_path / "m5.pt")
    for a, b in zip(_run(net, x), _run(up.eval(), x)):
        np.testing.assert_array_equal(a, b)
    assert all(torch.equal(v, again.state_dict()[k]) for k, v in up.state_dict().items())
    # the new part can learn: its output layer gets a gradient from the first step
    up.train()
    up(to_tensors(x))[1].sum().backward()
    assert up.encoder.deck_sum_mix[2].weight.grad.abs().max() > 0
    # a model-6 checkpoint without the part is broken, not old
    torch.save({**ck, "model_version": 6}, tmp_path / "bad.pt")
    with pytest.raises(RuntimeError, match="deck_sum_mix"):
        finetune.load_net(tmp_path / "bad.pt")
    assert set(upgrade_state(old, net, 6)) == set(old)
