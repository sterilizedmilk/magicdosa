"""Policy targets computed in the loader from the per-candidate search statistics the shards store (N, Q, prior
logit, root value), so the constants can change without regenerating data (coordinator 2026-11-28, item 2).

Completed-Q target (Gumbel MuZero style; the Java search, Gumbel v2, implements the same formula and is checked
against tests/data/completed_q_fixtures.json):
    q_hat(a) = Q(a) for a visited candidate (N > 0 and Q recorded), else v_mix
    v_mix    = (v + sum_b N(b) * Q_bar) / (1 + sum_b N(b))
               v = the network's root value (search_root_value), or the visit-weighted mean Q when it is missing;
               Q_bar = the prior-weighted mean Q over the visited candidates (uniform prior: the plain mean)
    q_tilde  = (q_hat - min) / (max(max - min, q_floor) + 1e-8) over the row's candidates   (q_normalize, default on)
    pi'      = softmax(logits + sigma(q_tilde)),  sigma(q) = (c_visit + max_b N(b)) * c_scale * q
    logits   = the prior logits, all 0 without a prior (uniform prior)
Q and the root value are the root seat's win probability in [0, 1].

q_floor (user decision 2026-12-03, audit-data-1203 finding 1): "차이가 거의 차이 안나면 그 수도 둘 경우가 있어야해" --
candidates whose Q are nearly equal must keep near-equal probability. The plain min-max stretch turns any spread,
however small (leaf-value noise at 12 simulations per candidate), into the full sigma range of about 6 logits, so a
spread of a few thousandths gave near one-hot targets. With a floor on the normalizer a spread under q_floor is
stretched only to spread / q_floor of the range; a spread of q_floor or more gives exactly the old target. The floor
is a training-side choice: 0 (the default here) is the Gumbel MuZero / mctx formula the Java search implements and the
shared fixtures check; finetune uses Q_FLOOR (metrics/qspread-a59.txt: 0.03 keeps a Q difference of 0.01 under a 0.9
target for two arms at 12 visits, and leaves every row with spread >= 0.03, 57-67% of the gen0 acceptance rows, as
it was).
"""

from __future__ import annotations

from typing import Optional

import numpy as np

C_VISIT = 50.0
C_SCALE = 0.1
EPSILON = 1e-8
Q_FLOOR = 0.03      # finetune's default q_floor (see the module notes)


def completed_q(n: np.ndarray, q: np.ndarray, root_value: np.ndarray, mask: np.ndarray,
                logits: Optional[np.ndarray] = None, c_visit: float = C_VISIT, c_scale: float = C_SCALE,
                q_normalize: bool = True, q_floor: float = 0.0) -> np.ndarray:
    """[B, C] target distribution over the candidates of each row (0 on masked candidates).
    n: visit counts [B, C]; q: mean value [B, C] (nan where missing); root_value [B] (nan where missing);
    mask [B, C] real candidates; logits: prior logits [B, C] (nan or None where there is no prior: treated as 0);
    q_floor: the normalizer's floor (max(hi - lo, q_floor)), 0 for the plain min-max stretch."""
    n = np.asarray(n, np.float64)
    q = np.asarray(q, np.float64)
    mask = np.asarray(mask, bool)
    root = np.asarray(root_value, np.float64)
    base = np.zeros(n.shape) if logits is None else np.nan_to_num(np.asarray(logits, np.float64), nan=0.0)
    visited = (n > 0) & ~np.isnan(q) & mask
    qv = np.where(visited, q, 0.0)
    nv = np.where(visited, n, 0.0)
    total_n = nv.sum(-1)
    # prior over the row's candidates (softmax of the logits; uniform when there is none)
    z = np.where(mask, base, -np.inf)
    prior = np.exp(z - z.max(-1, keepdims=True))
    prior = np.where(mask, prior, 0.0)
    pw = np.where(visited, prior, 0.0)
    q_bar = np.where(pw.sum(-1) > 0, (pw * qv).sum(-1) / np.maximum(pw.sum(-1), 1e-300), np.nan)
    mean_q = np.where(total_n > 0, (nv * qv).sum(-1) / np.maximum(total_n, 1), np.nan)
    v = np.where(np.isnan(root), mean_q, root)
    v_mix = np.where(total_n > 0, (v + total_n * np.nan_to_num(q_bar)) / (1 + total_n), v)
    v_mix = np.nan_to_num(v_mix, nan=0.5)                                   # no value at all: neutral
    q_hat = np.where(visited, q, v_mix[:, None])
    if q_normalize:
        q_hat = normalized_q(q_hat, mask, q_floor)
    max_n = np.where(mask, n, 0).max(-1, keepdims=True)
    sigma = (c_visit + max_n) * c_scale * q_hat
    s = np.where(mask, base + sigma, -np.inf)
    s = s - s.max(-1, keepdims=True)
    e = np.where(mask, np.exp(s), 0.0)
    return (e / e.sum(-1, keepdims=True)).astype(np.float32)


def unmix_logits(logits: np.ndarray, mask: np.ndarray, mix) -> np.ndarray:
    """Undoes the root's uniform prior mix (agent-core IsMcts.rootLogits, priorMix): the recorded arm logit is
    log((1 - mix) x pi_arm + mix / k) with pi the policy head's distribution over the row's k root arms, so
    pi = (p - mix / k) / (1 - mix) for p the softmax of the recorded logits over `mask` (one candidate per arm). Returns
    log(pi) on the masked candidates (a tiny floor where rounding makes pi <= 0), the logits themselves where mix is 0 or
    nan (older shards, no search) and on unmasked candidates. mix: a number or one per row."""
    z = np.asarray(logits, np.float64)
    m = np.asarray(mask, bool)
    mix = np.broadcast_to(np.asarray(mix, np.float64), z.shape[:1]).copy()
    mix = np.where(np.isnan(mix), 0.0, mix)
    zz = np.where(m, np.nan_to_num(z, nan=0.0), -np.inf)
    p = np.exp(zz - zz.max(-1, keepdims=True))
    p = np.where(m, p, 0.0)
    p = p / p.sum(-1, keepdims=True)
    k = np.maximum(m.sum(-1, keepdims=True), 1)
    mx = mix[:, None]
    pi = np.maximum((p - mx / k) / (1.0 - mx), 1e-6)
    pi = np.where(m, pi, 0.0)
    pi = pi / pi.sum(-1, keepdims=True)
    out = np.where(m & (mx > 0), np.log(np.where(pi > 0, pi, 1.0)), z)
    return out


def normalized_q(q_hat: np.ndarray, mask: np.ndarray, q_floor=0.0) -> np.ndarray:
    """The min-max stretch over each row's candidates, the normalizer floored at q_floor (a number, or one per row:
    match-value rows scale it by their leverage, docs/match-value.md)."""
    q_hat = np.asarray(q_hat, np.float64)
    q_floor = np.asarray(q_floor, np.float64)
    if q_floor.ndim == 1:
        q_floor = q_floor[:, None]
    lo = np.where(mask, q_hat, np.inf).min(-1, keepdims=True)
    hi = np.where(mask, q_hat, -np.inf).max(-1, keepdims=True)
    return (q_hat - lo) / (np.maximum(hi - lo, q_floor) + EPSILON)


# Root arms (agent-core 3ec6a92): the search merges candidates that are the same action on objects of identical content
# into one arm; every member then reports the arm's N and Q. A target must give such a class the arm's probability
# once, split evenly among its members, not once per member.

def candidate_classes(inputs, *stats: np.ndarray) -> np.ndarray:
    """[B, C] class id per candidate (the index of its class's first member; -1 on padding). Candidates are one class
    when their encodings are identical (kind, card, key, string, features, and the content of the tokens they refer
    to, not the token index) and they report the same search statistics (`stats`: [B, C] arrays such as N, Q and the
    visit ratio; members of one arm report the same values, while in older shards identical copies were searched
    separately and are only merged when their statistics happen to be equal, where splitting changes nothing)."""
    mask = inputs["cand_mask"]
    B, C = mask.shape
    tok = np.concatenate([inputs["token_kind"][..., None], inputs["token_card"][..., None],
                          inputs["token_key"][..., None], inputs["token_feat"]], -1).astype(np.float64)

    def ref(r, b):
        out = np.full((C, tok.shape[-1]), np.nan)
        ok = r[b] >= 0
        out[ok] = tok[b, r[b][ok]]
        return out

    cls = np.full((B, C), -1, np.int64)
    for b in range(B):
        sig = np.concatenate([np.stack([inputs[k][b] for k in ("cand_kind", "cand_card", "cand_key", "cand_string")],
                                       -1).astype(np.float64), inputs["cand_feat"][b].astype(np.float64),
                              ref(inputs["cand_ref0"], b), ref(inputs["cand_ref1"], b),
                              *[np.asarray(a[b], np.float64)[:, None] for a in stats]], -1)
        seen = {}
        for i in np.where(mask[b])[0]:
            key = np.nan_to_num(sig[i], nan=-1e30).tobytes()
            cls[b, i] = seen.setdefault(key, i)
    return cls


def representatives(cls: np.ndarray, mask: np.ndarray) -> np.ndarray:
    """[B, C] mask of each class's first member."""
    return mask & (cls == np.arange(cls.shape[1])[None, :])


def split_classes(p: np.ndarray, cls: np.ndarray, mask: np.ndarray) -> np.ndarray:
    """A distribution in which each class gets its representative's probability once (renormalized over the
    representatives), split evenly among its members."""
    p = np.asarray(p, np.float64)
    rep = representatives(cls, mask)
    size = np.zeros(cls.shape)
    for b in range(cls.shape[0]):
        ids, counts = np.unique(cls[b][mask[b]], return_counts=True)
        for i, k in zip(ids, counts):
            size[b][cls[b] == i] = k
    arm = np.where(rep, p, 0.0)
    total = arm.sum(-1, keepdims=True)
    arm = np.where(total > 0, arm / np.where(total > 0, total, 1), 0.0)
    rep_prob = np.take_along_axis(arm, np.where(mask, cls, 0), -1)
    return np.where(mask, rep_prob / np.maximum(size, 1), 0.0).astype(np.float32)
