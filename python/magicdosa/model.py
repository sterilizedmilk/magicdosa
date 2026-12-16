"""Play-module network skeleton (design 관측·행동 "행동 스키마", 학습·평가 "결정 모듈 구조", "학습 전략과 보상").

What the design fixes and this module follows:
- a shared encoder over the entity tokens ("공통 인코더(엔티티 Transformer)");
- one shared pointer head over the engine-given candidates ("결정 유형 + 후보 목록 → 포인터 선택"), conditioned on a
  decision-type embedding (model version 2, 2026-11-29 planning issue 4: it replaced the 15 per-decision-type heads,
  most of which saw almost no rows); multi-select is one step per pick, so a step is one softmax over its candidates;
- an observation-only value head (win probability; used for search leaves and mulligan / play-draw tables);
- a training-only critic that alone sees the hidden cards, on its own path, and is dropped at inference
  ("critic 격리 규칙");
- card embeddings by vocabulary index (Scryfall oracle_id), shared between object, deck and candidate tokens.

Everything else here (widths, depths, how relations and deck tokens enter, pooling, the critic's inputs) is a
PLACEHOLDER chosen only to make the pipeline run end to end; see docs/python-training.md "Placeholders".
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Mapping, Sequence

import torch
from torch import Tensor, nn

from .shards import MODEL_INPUTS

N_DECISION_TYPES = 15        # DecisionType 0..14 (proto common.proto)
N_TOKEN_KINDS = 8            # 0 padding, 1 player, 2 object, 3 stack item, 4 effect, 5 decision context, 6 potential cast, 7 chosen value
N_REL_KINDS = 7              # 0 padding, 1..6 attached, attacks, blocks, targets, source, affects
N_DECK_GROUPS = 9            # 0 padding, 1..7 (Encoder MY_CURRENT .. OPP_REMAINING), 8 OPP_HAND_PRIOR (encoder 12)
DECK_HAND_PRIOR = 8          # deck group of the opponent's hand prior per card name (encoder 12 item 3, placement B)
DECK_SUM_GROUPS = 7          # deck groups 1..7 each get their own copy-weighted sum (model 6)
DECK_SUM_SCALE = 8.0         # about sqrt(60): a whole deck's sum stays of the size of a few embeddings
HAND_PRIOR_EXP = 2           # deck_feat column e12_prior_exp (expected copies in hand, clipped at 2, /2)
N_CAND_KINDS = 32            # Candidate field numbers; 31 = "done"
NEG = -1.0e9                 # logit of a padded candidate (finite, so ONNX Runtime and softmax stay NaN-free)


@dataclass
class ModelConfig:
    """Sizes. `vocab` comes from agent-core's vocab.tsv (shards.vocab_sizes); widths come from the shard metadata."""
    vocab: Dict[str, int]
    global_width: int
    token_width: int
    candidate_width: int
    # encoder 12 item 3 (placement B, user 12-13): per deck token the e12_prior_* features (shards deck_features)
    deck_width: int = 8
    # 128x3 (user decision 2026-11-29): the size of every trained generation so far (gen0-run2 to gen3-d).
    d_model: int = 128
    n_heads: int = 4
    n_layers: int = 3
    d_ff: int = 256
    vocab_headroom: int = 64          # spare rows so an appended vocabulary entry does not need a resize right away
    # training-only auxiliary head "outcome within a horizon" (magicdosa.outcome, directive 2026-11-30); never exported
    aux_outcome: bool = False
    # training-only auxiliary heads of encoder 12 item 4 (magicdosa.aux_labels, user 12-13); never exported
    aux_life: bool = False             # life /20 of both seats at the next two game turns' starts
    aux_match: bool = False            # the row seat's Bo3 match result
    # training-only opponent heads (user 12-14 "상대헤드는 넣고 지켜보자", shard schema 19); never exported
    aux_opp_next: bool = False         # the opponent's next action: kind, card, ability key
    aux_opp_hand: bool = False         # per name of the hand prior: is a copy in the opponent's hidden hand
    extra: Dict[str, int] = field(default_factory=dict)
    # Input ablations (gen0 comparison runs, 2026-12-02): the network ignores these inputs, in training and in the
    # exported ONNX alike (the masking is part of forward). Feature columns are zeroed; tokens of the dropped kinds
    # are hidden from attention and read as zero by candidate references. `ablate` names what was removed
    # (ablation_config). No weights change shape, so the model version is the same.
    ablate: List[str] = field(default_factory=list)
    zero_global_cols: List[int] = field(default_factory=list)
    zero_token_cols: List[int] = field(default_factory=list)
    zero_candidate_cols: List[int] = field(default_factory=list)
    drop_token_kinds: List[int] = field(default_factory=list)

    def rows(self, kind: str) -> int:
        return self.vocab[kind] + self.vocab_headroom


# What each named ablation removes: global, token and candidate feature columns (by name or name prefix ending in
# "*"), token kinds. An ablation must match at least one column or kind; a group it names may match none (enc10:
# the e10_* columns of whichever groups encoder 10 adds them to).
ABLATIONS: Dict[str, Dict[str, List]] = {
    "rest": {"candidate": ["rest_*"]},                       # the cost a payment step leaves (encoder 8)
    "potential_cast": {"token": ["potential_cast"], "kinds": [6]},  # latent casting: flag + potential-cast tokens
    "enc10": {"global": ["e10_*"], "token": ["e10_*"], "candidate": ["e10_*"]},  # encoder 10's rule-computed values
}


def ablation_config(names: Sequence[str], features: Mapping[str, Sequence[str]]) -> Dict[str, List]:
    """ModelConfig fields for the named ablations, given the shard's feature names (global/token/candidate)."""
    def cols(group: str, patterns: Sequence[str]) -> List[int]:
        return [i for i, n in enumerate(features[group])
                if any(n.startswith(p[:-1]) if p.endswith("*") else n == p for p in patterns)]
    cfg = {"ablate": [], "zero_global_cols": [], "zero_token_cols": [], "zero_candidate_cols": [],
           "drop_token_kinds": []}
    for n in names:
        if n not in ABLATIONS:
            raise ValueError(f"unknown ablation {n} (known: {', '.join(ABLATIONS)})")
        a = ABLATIONS[n]
        found = {g: cols(g, a.get(g, [])) for g in ("global", "token", "candidate")}
        if not any(found.values()) and not a.get("kinds"):
            raise ValueError(f"ablation {n}: no feature matches "
                             + "; ".join(f"{g} {a[g]}" for g in found if a.get(g)))
        cfg["ablate"].append(n)
        for g, c in found.items():
            cfg[f"zero_{g}_cols"] += c
        cfg["drop_token_kinds"] += a.get("kinds", [])
    return {k: sorted(set(v)) if k != "ablate" else v for k, v in cfg.items()}


def _keep(width: int, zero: Sequence[int]) -> Tensor:
    k = torch.ones(width)
    k[list(zero)] = 0.0
    return k


class Block(nn.Module):
    """Pre-norm self-attention block with an additive per-head attention bias (relations) and a key padding mask."""

    def __init__(self, c: ModelConfig):
        super().__init__()
        self.h = c.n_heads
        self.dk = c.d_model // c.n_heads
        self.norm1 = nn.LayerNorm(c.d_model)
        self.qkv = nn.Linear(c.d_model, 3 * c.d_model)
        self.out = nn.Linear(c.d_model, c.d_model)
        self.norm2 = nn.LayerNorm(c.d_model)
        self.ff = nn.Sequential(nn.Linear(c.d_model, c.d_ff), nn.GELU(), nn.Linear(c.d_ff, c.d_model))

    def forward(self, x: Tensor, bias: Tensor, key_mask: Tensor) -> Tensor:
        b, n, d = x.shape
        q, k, v = self.qkv(self.norm1(x)).reshape(b, n, 3, self.h, self.dk).permute(2, 0, 3, 1, 4).unbind(0)
        mask = bias.masked_fill(~key_mask[:, None, None, :], NEG)               # additive: relations + padding
        if torch.compiler.is_exporting():
            # the ONNX exporter cannot decompose the fused kernel with dynamic shapes; same math, written out
            att = ((q @ k.transpose(-1, -2)) / (self.dk ** 0.5) + mask).softmax(-1) @ v
        else:
            att = torch.nn.functional.scaled_dot_product_attention(q, k, v, attn_mask=mask)
        x = x + self.out(att.transpose(1, 2).contiguous().reshape(b, n, d))
        return x + self.ff(self.norm2(x))


def _one_hot(ref: Tensor, n: int) -> Tensor:
    """[..., n] float one-hot of positions; -1 (none) and padding give an all-zero row (no gather with -1)."""
    return (ref.unsqueeze(-1) == torch.arange(n, device=ref.device)).float()


class Encoder(nn.Module):
    """Shared observation encoder: [global token] + entity tokens -> contextual embeddings. Deck tokens (about 100 per
    row, nearly constant within a game) are pooled into the global token instead of attended over (PLACEHOLDER,
    chosen for CPU cost: attending over them made the sequence 3-4 times longer)."""

    def __init__(self, c: ModelConfig):
        super().__init__()
        d = c.d_model
        self.card = nn.Embedding(c.rows("card"), d, padding_idx=0)     # shared with deck and candidate tokens
        self.key = nn.Embedding(c.rows("ability"), d, padding_idx=0)   # ability keys / cast methods
        self.token_kind = nn.Embedding(N_TOKEN_KINDS, d)
        self.token_feat = nn.Linear(c.token_width, d)
        self.attr = nn.Embedding(c.rows("string"), d, padding_idx=0)    # token attributes: keywords, types, counters
        self.global_in = nn.Linear(c.global_width, d)
        self.deck_group = nn.Embedding(N_DECK_GROUPS, d)
        self.deck_count = nn.Linear(1, d)                              # PLACEHOLDER: raw count as one input
        self.segment = nn.Embedding(2, d)                              # global / entity
        self.deck_mix = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, d))
        # model 6 (2026-12-16): the mean above adds the group and the count to the card and then averages every group
        # together, so whose card it is (my deck, my sideboard, the opponent's) and how many copies cannot be read from
        # it: permuting the groups or counts over the cards leaves it unchanged. Here each group is summed on its own,
        # weighted by the copies. The output layer starts at zero, so an upgraded net computes what it did before.
        self.deck_sum_mix = nn.Sequential(nn.Linear(DECK_SUM_GROUPS * d, d), nn.GELU(), nn.Linear(d, d))
        nn.init.zeros_(self.deck_sum_mix[2].weight)
        nn.init.zeros_(self.deck_sum_mix[2].bias)
        # encoder 12 item 3, placement B: the hand prior's features enter its deck tokens (no bias: tokens of the other
        # groups carry zeros and stay as they were), and the prior tokens weighted by the expected copies in hand make
        # an "expected opponent hand" vector into the global slot. The prior tokens stay out of the deck mean.
        self.deck_feat = nn.Linear(c.deck_width, d, bias=False)
        self.hand_mix = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, d))
        self.rel_bias = nn.Embedding(N_REL_KINDS, c.n_heads)           # PLACEHOLDER: relations as attention bias
        self.blocks = nn.ModuleList(Block(c) for _ in range(c.n_layers))
        self.norm = nn.LayerNorm(d)
        # ablations (not persistent: state dicts stay the same as an unablated net's). Registered only when used, so an
        # unablated net, its training and its ONNX graph are exactly what they were before ablations existed.
        self.ablate_cols = bool(c.zero_token_cols)
        if self.ablate_cols:
            self.register_buffer("token_keep", _keep(c.token_width, c.zero_token_cols), persistent=False)
        self.ablate_global = bool(c.zero_global_cols)
        if self.ablate_global:
            self.register_buffer("global_keep", _keep(c.global_width, c.zero_global_cols), persistent=False)
        self.drop_kinds = list(c.drop_token_kinds)

    def deck_sums(self, x: Mapping[str, Tensor]) -> Tensor:
        """[B, DECK_SUM_GROUPS * D]: per deck group 1..7 the sum of copies * card embedding, / DECK_SUM_SCALE."""
        g = torch.arange(1, DECK_SUM_GROUPS + 1, device=x["deck_group"].device)
        w = ((x["deck_group"].unsqueeze(1) == g.view(1, -1, 1)) & x["deck_mask"].unsqueeze(1)).float()
        w = w * x["deck_count"].float().unsqueeze(1) / DECK_SUM_SCALE
        return torch.matmul(w, self.card(x["deck_card"])).flatten(1)

    def visible(self, x: Mapping[str, Tensor]) -> Tensor:
        """The token mask with the ablated token kinds hidden."""
        m = x["token_mask"]
        for k in self.drop_kinds:
            m = m & (x["token_kind"] != k)
        return m

    def forward(self, x: Mapping[str, Tensor]):
        feat = x["token_feat"] * self.token_keep if self.ablate_cols else x["token_feat"]
        tok = (self.card(x["token_card"]) + self.key(x["token_key"]) + self.token_kind(x["token_kind"])
               + self.token_feat(feat) + self.segment.weight[1])
        # attributes (encoder 7): sum of value * embedding(string) into the attribute's token
        av = (x["attr_value"] * x["attr_mask"].float()).unsqueeze(-1) * self.attr(x["attr_string"])
        tok = tok + torch.einsum("bat,bad->btd", _one_hot(x["attr_token"], tok.shape[1]), av)
        deck = (self.card(x["deck_card"]) + self.deck_group(x["deck_group"])
                + self.deck_count(x["deck_count"].float().unsqueeze(-1)) + self.deck_feat(x["deck_feat"]))
        prior = x["deck_group"] == DECK_HAND_PRIOR
        dm = (x["deck_mask"] & ~prior).unsqueeze(-1).float()
        pooled_deck = self.deck_mix((deck * dm).sum(1) / dm.sum(1).clamp(min=1.0))
        pooled_deck = pooled_deck + self.deck_sum_mix(self.deck_sums(x))
        # expected copies in hand per name (e12_prior_exp * 2), summed over names / 7: the expected hand
        w = (x["deck_feat"][..., HAND_PRIOR_EXP] * 2.0 * (x["deck_mask"] & prior).float()).unsqueeze(-1)
        hand = self.hand_mix((deck * w).sum(1) / 7.0)
        g = x["global"] * self.global_keep if self.ablate_global else x["global"]
        glob = (self.global_in(g) + pooled_deck + hand + self.segment.weight[0]).unsqueeze(1)
        h = torch.cat([glob, tok], dim=1)
        n_tok = tok.shape[1]
        n = h.shape[1]
        visible = self.visible(x) if self.drop_kinds else x["token_mask"]
        ones = torch.ones_like(visible[:, :1])
        key_mask = torch.cat([ones, visible], dim=1)
        # relation bias between entity tokens: sum over relations of w[kind] at (src, dst); token i is position i+1
        src = _one_hot(x["rel_src"] + 1, n) * x["rel_mask"].unsqueeze(-1).float()
        dst = _one_hot(torch.where(x["rel_dst"] >= 0, x["rel_dst"] + 1, x["rel_dst"]), n)
        w = self.rel_bias(x["rel_kind"].clamp(min=0)) * x["rel_mask"].unsqueeze(-1).float()
        bias = torch.einsum("bri,brj,brh->bhij", src, dst, w)
        for blk in self.blocks:
            h = blk(h, bias, key_mask)
        h = self.norm(h)
        if self.drop_kinds:                                            # hidden tokens read as zero by references
            return h[:, 0], h[:, 1:1 + n_tok] * visible.unsqueeze(-1).to(h.dtype)
        return h[:, 0], h[:, 1:1 + n_tok]                              # pooled (global slot), entity tokens


class PolicyHead(nn.Module):
    """The shared candidate-scoring head: score(candidate, observation, decision type). The decision type enters twice:
    in the context (pooled observation + type embedding, as before) and as a per-type bias of the hidden layer, so one
    set of weights can still score differently per type (PLACEHOLDER form)."""

    def __init__(self, d: int):
        super().__init__()
        self.hidden = nn.Linear(2 * d, d)
        self.type_bias = nn.Embedding(N_DECISION_TYPES, d)
        self.out = nn.Linear(d, 1)

    def forward(self, cand: Tensor, ctx: Tensor, decision_type: Tensor) -> Tensor:
        h = self.hidden(torch.cat([cand, ctx], dim=-1)) + self.type_bias(decision_type).unsqueeze(1)
        return self.out(torch.nn.functional.gelu(h)).squeeze(-1)          # [B, C]


OPP_KINDS = 7                # shard schema 19 lbl_opp_next_kind: 0 unknown, 1 cast, 2 activate, 3 land, 4 attack,
                             # 5 block, 6 none


def add_aux_heads(net, life: bool, match: bool, opp_next: bool = False, opp_hand: bool = False) -> None:
    """Adds the training-only heads a network does not have yet (life and match: encoder 12 item 4; the opponent's next
    action and hand: user 12-14), and records them in its config. Not called by forward(); the ONNX export carries the
    match head as the `match_value` output (model 5, docs/match-value.md), never the others."""
    import dataclasses
    d = net.config.d_model
    # a new config object: the caller's (a checkpoint's, a test fixture's) is not changed
    net.config = dataclasses.replace(net.config, aux_life=net.config.aux_life or life,
                                     aux_match=net.config.aux_match or match,
                                     aux_opp_next=net.config.aux_opp_next or opp_next,
                                     aux_opp_hand=net.config.aux_opp_hand or opp_hand)
    if net.config.aux_life and not hasattr(net, "life"):
        net.life = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, 4))
    if net.config.aux_match and not hasattr(net, "match"):
        net.match = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, 1))
    if net.config.aux_opp_next and not hasattr(net, "opp_kind"):
        # card and key scored against the shared embedding tables (a query per row, dot product per vocabulary row)
        net.opp_kind = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, OPP_KINDS))
        net.opp_card = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, d))
        net.opp_key = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, d))
    if net.config.aux_opp_hand and not hasattr(net, "opp_hand"):
        net.opp_hand = nn.Sequential(nn.Linear(2 * d, d), nn.GELU(), nn.Linear(d, 1))


class PlayNet(nn.Module):
    """Policy (one shared pointer head over candidates, given the decision type) + observation-only value head. This
    is what is exported to ONNX; it takes no privileged input."""

    def __init__(self, c: ModelConfig):
        super().__init__()
        d = c.d_model
        self.config = c
        self.encoder = Encoder(c)
        self.cand_kind = nn.Embedding(N_CAND_KINDS, d)
        # cand_string holds STRING indices, and card indices for a sideboard swap's card taken out, so its table
        # covers both index spaces (PLACEHOLDER)
        self.cand_string = nn.Embedding(max(c.rows("string"), c.rows("card")), d, padding_idx=0)
        self.cand_feat = nn.Linear(c.candidate_width, d)
        self.ablate_cand = bool(c.zero_candidate_cols)
        if self.ablate_cand:
            self.register_buffer("cand_keep", _keep(c.candidate_width, c.zero_candidate_cols), persistent=False)
        self.ref0 = nn.Linear(d, d)
        self.ref1 = nn.Linear(d, d)
        self.type_emb = nn.Embedding(N_DECISION_TYPES, d)
        self.head = PolicyHead(d)
        self.value = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, 1))
        # Created last, so the other modules' initialization does not depend on whether it exists. Training only:
        # forward() does not call it, so the ONNX export (ExportWrapper) has neither its output nor its weights.
        if c.aux_outcome:
            from .outcome import N_CLASSES
            self.outcome = nn.Sequential(nn.Linear(d, d), nn.GELU(), nn.Linear(d, N_CLASSES))
        add_aux_heads(self, c.aux_life, c.aux_match, c.aux_opp_next, c.aux_opp_hand)

    def life_out(self, pooled: Tensor) -> Tensor:
        """[B, 4] life /20 (aux_labels.LIFE_COLUMNS order) of the auxiliary life head (aux_life only)."""
        return self.life(pooled)

    def match_logit(self, pooled: Tensor) -> Tensor:
        """[B] logit of P(the row seat wins the match), draws as 0.5 (aux_match only)."""
        return self.match(pooled).squeeze(-1)

    def opp_next_logits(self, pooled: Tensor):
        """(kind [B, OPP_KINDS], card [B, card rows], key [B, ability rows]) logits of the opponent next-action head
        (aux_opp_next only); the card and key scores are dot products with the shared embeddings."""
        e = self.encoder
        return (self.opp_kind(pooled), self.opp_card(pooled) @ e.card.weight.t(),
                self.opp_key(pooled) @ e.key.weight.t())

    def opp_hand_logits(self, x: Mapping[str, Tensor], pooled: Tensor) -> Tensor:
        """[B, D] logit of "a copy of this deck token's card is in the opponent's hidden hand" for every deck token
        (aux_opp_hand only; meaningful on the hand prior's tokens, deck group DECK_HAND_PRIOR)."""
        e = self.encoder
        tok = e.card(x["deck_card"]) + e.deck_feat(x["deck_feat"])
        ctx = pooled.unsqueeze(1).expand(-1, tok.shape[1], -1)
        return self.opp_hand(torch.cat([ctx, tok], dim=-1)).squeeze(-1)

    def outcome_logits(self, pooled: Tensor) -> Tensor:
        """[B, outcome.N_CLASSES] logits of the auxiliary outcome head (aux_outcome only)."""
        return self.outcome(pooled)

    def candidates(self, x: Mapping[str, Tensor], tokens: Tensor) -> Tensor:
        e = self.encoder
        n_tok = tokens.shape[1]
        c = (self.cand_kind(x["cand_kind"]) + e.card(x["cand_card"]) + e.key(x["cand_key"])
             + self.cand_string(x["cand_string"])
             + self.cand_feat(x["cand_feat"] * self.cand_keep if self.ablate_cand else x["cand_feat"])
             + self.ref0(_one_hot(x["cand_ref0"], n_tok) @ tokens)
             + self.ref1(_one_hot(x["cand_ref1"], n_tok) @ tokens))
        return c

    def forward(self, x: Mapping[str, Tensor]):
        pooled, tokens = self.encoder(x)
        cand = self.candidates(x, tokens)
        ctx = (pooled + self.type_emb(x["decision_type"])).unsqueeze(1).expand_as(cand)
        logits = self.head(cand, ctx, x["decision_type"]).masked_fill(~x["cand_mask"], NEG)
        value = torch.sigmoid(self.value(pooled)).squeeze(-1)          # P(win) of the deciding seat
        return logits, value, pooled


def upgrade_state(state: Mapping[str, Tensor], net: PlayNet, model_version) -> Dict[str, Tensor]:
    """A checkpoint's state for `net`: a checkpoint before model 6 gets the per-group deck sums (deck_sum_mix) with the
    fresh net's first layer and a zero output layer, so the net computes exactly what the checkpoint did. Any other
    missing weight stays missing (load_state_dict refuses it), and so does a model-6 checkpoint's."""
    out = dict(state)
    if model_version is not None and model_version < 6:
        # the fresh first layer depends on the caller's random state; a fixed seed makes every load the same net
        gen = torch.Generator().manual_seed(6)
        for k, v in net.state_dict().items():
            if ".deck_sum_mix." in k and k not in out:
                out[k] = (torch.randn(v.shape, generator=gen) / v.shape[-1] ** 0.5 if k.endswith("0.weight")
                          else torch.zeros_like(v))
    return out


# The policy head: everything that turns (pooled observation, tokens) into candidate scores. The encoder (which also
# owns the card and ability-key embeddings the candidates share) and the value head are not part of it.
POLICY_HEAD = ("cand_kind", "cand_string", "cand_feat", "ref0", "ref1", "type_emb", "head")


def reset_policy_head(net: PlayNet, seed: int = 0) -> PlayNet:
    """Re-initializes the policy head in place (fresh initialization of the same structure, from `seed`); the
    encoder and the value head keep their weights. The model version does not change (same structure)."""
    torch.manual_seed(seed)
    fresh = PlayNet(net.config)
    for name in POLICY_HEAD:
        getattr(net, name).load_state_dict(getattr(fresh, name).state_dict())
    return net


class Critic(nn.Module):
    """Training-only asymmetric value (PerfectDou PTIE). Reads the hidden cards on its own path; never exported.
    PLACEHOLDER inputs: the shared pooled observation, detached so no hidden-information gradient reaches the shared
    encoder, plus mean-pooled card embeddings of the opponent's hand and both libraries. Library order and the
    observation history the design mentions are not used yet (open questions)."""

    def __init__(self, c: ModelConfig):
        super().__init__()
        d = c.d_model
        self.card = nn.Embedding(c.rows("card"), d, padding_idx=0)     # its own table, not the shared one
        self.mix = nn.Sequential(nn.Linear(4 * d, d), nn.GELU(), nn.Linear(d, 1))

    def _bag(self, cards: Tensor, mask: Tensor) -> Tensor:
        m = mask.unsqueeze(-1).float()
        return (self.card(cards) * m).sum(1) / m.sum(1).clamp(min=1.0)

    def forward(self, pooled: Tensor, priv: Mapping[str, Tensor]) -> Tensor:
        z = torch.cat([pooled.detach(),
                       self._bag(priv["priv_opp_hand"], priv["priv_opp_hand_mask"]),
                       self._bag(priv["priv_my_library"], priv["priv_my_library_mask"]),
                       self._bag(priv["priv_opp_library"], priv["priv_opp_library_mask"])], dim=-1)
        return torch.sigmoid(self.mix(z)).squeeze(-1)


class ExportWrapper(nn.Module):
    """Positional-argument view of PlayNet for ONNX export (input order = shards.MODEL_INPUTS). With `match` (model 5,
    docs/match-value.md) a third output: P(the deciding seat wins the match) of the match-result head."""

    def __init__(self, net: PlayNet, match: bool = False):
        super().__init__()
        self.net = net
        self.match = match

    def forward(self, *args: Tensor):
        logits, value, pooled = self.net(dict(zip(MODEL_INPUTS, args)))
        if self.match:
            return logits, value, torch.sigmoid(self.net.match_logit(pooled))
        return logits, value


class OppHandWrapper(nn.Module):
    """Positional-argument view of PlayNet's observation encoder and opponent-hand head for export (aux_opp_hand only)."""

    def __init__(self, net: PlayNet, inputs: Sequence[str]):
        super().__init__()
        self.net = net
        self.inputs = tuple(inputs)

    def forward(self, *args: Tensor):
        x = dict(zip(self.inputs, args))
        pooled, _ = self.net.encoder(x)
        return self.net.opp_hand_logits(x, pooled)


def to_tensors(arrays: Mapping[str, "object"]) -> Dict[str, Tensor]:
    return {k: torch.from_numpy(v) for k, v in arrays.items()}
