"""Completed-Q policy targets, and the fixture file shared with the Java search (Gumbel v2)."""

import json
from pathlib import Path

import numpy as np

from magicdosa import targets

FIXTURES = Path(__file__).parent / "data" / "completed_q_fixtures.json"


def test_visit_tie_with_value_difference_favours_higher_q():
    pi = targets.completed_q(n=[[6, 6]], q=[[0.4, 0.6]], root_value=[0.5], mask=[[True, True]])
    assert pi[0, 1] > pi[0, 0] and abs(pi.sum() - 1) < 1e-6


def test_uniform_prior_and_equal_q_gives_uniform():
    for norm in (True, False):
        pi = targets.completed_q(n=[[3, 9, 1, 0]], q=[[0.5, 0.5, 0.5, np.nan]], root_value=[0.5],
                                 mask=[[True, True, True, False]], q_normalize=norm)
        assert np.allclose(pi[0, :3], 1 / 3) and pi[0, 3] == 0


def test_normalization():
    m = [[True, True, True]]
    assert np.allclose(targets.normalized_q([[0.50, 0.51, 0.52]], m), [[0, 0.5, 1]], atol=1e-6)
    assert np.allclose(targets.normalized_q([[0.4, 0.4, 0.4]], m), 0)


def test_q_floor_keeps_nearly_equal_q_nearly_equal():
    """User decision 2026-12-03: a spread far under q_floor gives a near-uniform target, not the full sigma range."""
    n, m = [[12, 12, 12]], [[True] * 3]
    q = [[0.990, 0.991, 0.992]]                                   # a decided position, noise-level differences
    plain = targets.completed_q(n, q, [0.99], m)
    floored = targets.completed_q(n, q, [0.99], m, q_floor=0.03)
    assert plain.max() > 0.9                                      # the old stretch: near one-hot
    assert floored.max() < 0.45 and floored.min() > 0.25          # near uniform over the three
    assert np.argmax(floored[0]) == 2                             # still ordered by Q
    # the logit gap is the spread's share of the floor: (50 + 12) * 0.1 * (0.002 / 0.03)
    assert np.isclose(np.log(floored[0, 2] / floored[0, 0]), 6.2 * 0.002 / 0.03, rtol=1e-4)
    assert np.allclose(targets.normalized_q(q, m, 0.03), [[0, 0.001 / 0.03, 0.002 / 0.03]], atol=1e-6)
    # a Q difference of 0.01 between two arms keeps the other arm above 10 % (0.3 % without the floor)
    two = targets.completed_q([[12, 12]], [[0.60, 0.61]], [0.6], [[True, True]], q_floor=0.03)
    assert 0.1 < two[0, 0] < 0.2


def test_q_floor_leaves_large_spreads_unchanged():
    """A spread of q_floor or more gives exactly the old target."""
    rng = np.random.default_rng(3)
    n = rng.integers(1, 40, (200, 5)).astype(float)
    q = rng.uniform(0, 1, (200, 5))
    q[:, 1] = q[:, 0] + rng.choice([-1, 1], 200) * rng.uniform(0.03, 0.5, 200)   # every row spans at least 0.03
    q = np.clip(q, 0, 1)
    mask = np.ones((200, 5), bool)
    mask[::3, 4] = False
    spread = np.where(mask, q, -np.inf).max(-1) - np.where(mask, q, np.inf).min(-1)
    assert spread.min() >= 0.03
    for root in (np.full(200, 0.5), np.full(200, np.nan)):
        a = targets.completed_q(n, q, root, mask)
        b = targets.completed_q(n, q, root, mask, q_floor=0.03)
        assert np.array_equal(a, b)
    assert np.array_equal(targets.normalized_q(q, mask), targets.normalized_q(q, mask, 0.03))


def test_finetune_target_uses_the_floor_by_default():
    from magicdosa import finetune
    assert finetune.completed_q_target()["q_floor"] == targets.Q_FLOOR == 0.03
    assert finetune.completed_q_target(q_floor=0.0)["q_floor"] == 0.0


def test_unvisited_candidate_takes_v_mix():
    # v = 0.3, visited Q = 0.7 with N = 10: v_mix = (0.3 + 10 * 0.7) / 11
    v_mix = (0.3 + 10 * 0.7) / 11
    pi = targets.completed_q(n=[[10, 0]], q=[[0.7, np.nan]], root_value=[0.3], mask=[[True, True]],
                             q_normalize=False)
    assert np.isclose(np.log(pi[0, 0] / pi[0, 1]), (50 + 10) * 0.1 * (0.7 - v_mix), rtol=1e-5)
    # missing root value: v = the visit-weighted mean Q, so v_mix equals it here
    pi = targets.completed_q(n=[[10, 0]], q=[[0.7, np.nan]], root_value=[np.nan], mask=[[True, True]])
    assert np.allclose(pi[0], 0.5)


def test_q_bar_is_prior_weighted():
    # visited 0.2 (prior 3/4) and 0.6 (prior 1/4): Q_bar = 0.3; N = 1 each; v = 0.5 -> v_mix = (0.5 + 2*0.3) / 3
    logits = [[np.log(3.0), 0.0, 0.0]]
    v_mix = (0.5 + 2 * 0.3) / 3
    pi = targets.completed_q(n=[[1, 1, 0]], q=[[0.2, 0.6, np.nan]], root_value=[0.5], mask=[[True] * 3],
                             logits=logits, q_normalize=False)
    # unvisited candidate (logit 0) vs visited 0.6 (logit 0): ratio = exp(51 * 0.1 * (v_mix - 0.6))
    assert np.isclose(np.log(pi[0, 2] / pi[0, 1]), 5.1 * (v_mix - 0.6), rtol=1e-5)


def test_scale_and_prior_logits():
    pi = targets.completed_q(n=[[0, 0]], q=[[np.nan, np.nan]], root_value=[0.5], mask=[[True, True]],
                             logits=[[np.log(3.0), 0.0]])
    assert np.allclose(pi[0], [0.75, 0.25])
    pi = targets.completed_q(n=[[0, 50]], q=[[0.0, 1.0]], root_value=[0.0], mask=[[True, True]])
    assert np.isclose(pi[0, 1] / pi[0, 0], np.exp(10.0), rtol=1e-4)     # (50 + 50) * 0.1 * (1 - 0)


def test_shared_fixtures():
    """The cases in completed_q_fixtures.json (also read by the Java search's tests) give the stored numbers."""
    cases = json.loads(FIXTURES.read_text())["cases"]
    for c in cases:
        nan = lambda v: [np.nan if x is None else x for x in v]
        pi = targets.completed_q([c["n"]], [nan(c["q"])], [np.nan if c["root_value"] is None else c["root_value"]],
                                 [[True] * len(c["n"])], logits=None if c["prior_logits"] is None
                                 else [nan(c["prior_logits"])], c_visit=c["c_visit"], c_scale=c["c_scale"],
                                 q_normalize=c["q_normalize"])
        assert np.allclose(pi[0], c["target"], atol=1e-6), c["name"]


def _inputs(cards, refs_card, feats=None):
    """One row of candidates: cand_card per candidate, the card of the token each refers to (None = no ref)."""
    C = len(cards)
    T = len(refs_card)
    return {"cand_mask": np.ones((1, C), bool), "cand_kind": np.full((1, C), 1), "cand_card": np.array([cards]),
            "cand_key": np.zeros((1, C), int), "cand_string": np.zeros((1, C), int),
            "cand_feat": np.zeros((1, C, 3)) if feats is None else np.array([feats]),
            "cand_ref0": np.array([list(range(C))]), "cand_ref1": np.full((1, C), -1),
            "token_kind": np.full((1, T), 2), "token_card": np.array([refs_card]), "token_key": np.zeros((1, T), int),
            "token_feat": np.zeros((1, T, 2))}


def test_identical_candidates_with_the_arms_statistics_are_one_class():
    # two copies of a land (same card, tokens of identical content) report the arm's N and Q; a third move differs
    x = _inputs([7, 7, 9], [7, 7, 9])
    n, q = np.array([[10, 10, 5]]), np.array([[0.6, 0.6, 0.6]])
    cls = targets.candidate_classes(x, n, q)
    assert cls.tolist() == [[0, 0, 2]]
    # visit ratios as the search writes them for an arm: each member shows the arm's share
    p = targets.split_classes(np.array([[10 / 15, 10 / 15, 5 / 15]]), cls, x["cand_mask"])
    assert np.allclose(p, [[1 / 3, 1 / 3, 1 / 3]])                  # arm 2/3 split in two, other move 1/3
    # the same copies searched separately (different N) stay apart
    assert targets.candidate_classes(x, np.array([[4, 6, 5]]), q).tolist() == [[0, 1, 2]]


def test_completed_q_counts_an_arm_once():
    x = _inputs([7, 7, 9], [7, 7, 9])
    n, q = np.array([[6, 6, 6]]), np.array([[0.4, 0.4, 0.6]])
    cls = targets.candidate_classes(x, n, q)
    rep = targets.representatives(cls, x["cand_mask"])
    arm = targets.completed_q(n, q, [0.5], rep)
    p = targets.split_classes(arm, cls, x["cand_mask"])
    two_arms = targets.completed_q([[6, 6]], [[0.4, 0.6]], [0.5], [[True, True]])[0]
    assert np.allclose(p[0], [two_arms[0] / 2, two_arms[0] / 2, two_arms[1]], atol=1e-6)
    assert np.isclose(p.sum(), 1)


def test_match_value_rows_scale_the_floor_by_their_leverage():
    """Shard schema 18 (docs/match-value.md): a match-value row's Q is 0.5 L v + c; with the floor scaled by L it gives
    the target its game-value twin gives with the plain floor (a number, or one floor per row)."""
    n = np.array([[10, 10, 10]] * 2, np.float64)
    q_game = np.array([[0.50, 0.51, 0.49]] * 2)
    lev = np.array([1.0, 0.5])
    q = 0.25 + lev[:, None] * q_game
    mask = np.ones((2, 3), bool)
    root = np.full(2, np.nan)
    game = targets.completed_q(n, q_game, root, mask, q_floor=0.05)
    match = targets.completed_q(n, q, root, mask, q_floor=0.05 * lev)
    assert np.allclose(game, match, atol=1e-6)
    unscaled = targets.completed_q(n, q, root, mask, q_floor=0.05)
    assert not np.allclose(game[1], unscaled[1], atol=1e-3)


def test_unmix_logits_recovers_the_policy_distribution_under_the_root_mix():
    rng = np.random.default_rng(0)
    pi = rng.dirichlet(np.ones(4), size=3)
    mask = np.array([[1, 1, 1, 1], [1, 1, 1, 0], [1, 1, 0, 0]], bool)
    pi = np.where(mask, pi, 0.0)
    pi = pi / pi.sum(-1, keepdims=True)
    k = mask.sum(-1, keepdims=True)
    mixed = np.where(mask, np.log((1 - 0.2) * np.where(mask, pi, 1.0) + 0.2 / k), np.nan)
    back = targets.unmix_logits(mixed, mask, 0.2)
    sm = np.where(mask, np.exp(back), 0.0)
    assert np.allclose(sm / sm.sum(-1, keepdims=True), pi, atol=1e-6)
    same = targets.unmix_logits(mixed, mask, np.array([0.0, np.nan, 0.0]))     # nothing to undo: untouched
    assert np.array_equal(np.nan_to_num(same), np.nan_to_num(mixed))
