# Match value at search leaves (design, 2026-12-14)

User decision 2026-12-14 ("매치가치도 미리 넣자"): put match value into the search now, behind a switch that stays off
until the match-result head is trained on four-deck data and calibrated. This file is the design; it is implemented
behind the switch `magicdosa.search.leafValue` (default `game`). It changes one line of the design doc (학습·평가 tab, "보상 분리": the in-game policy is rewarded by the
game result): with the switch on, the in-game search maximizes the match result instead. The value target stays the game
result either way.

User decision 2026-12-14 on that conflict ("최선의 플레이가 무승부인 경우가 있다면 알려줘야 하긴 하지 뭐..."): with the
switch on, the search may aim at the match result, a clock draw included, when that is the best play for the match. The
design doc's "보상 분리" line is updated in the planning conversation.

## 1. What match value adds: an affine map changes nothing

Bo3, first to two. At the search root the match state is known: games won `a` (root seat), `b` (opponent), the game
number, and the match clock (protocol 46/49: `MatchContext.clock`). Let `M(a, b)` be the root seat's chance to win the
match from the start of a fresh game at score `a`–`b`. Then a leaf whose game ends in a win, loss or draw is worth

    win  -> M(a+1, b)
    loss -> M(a, b+1)
    draw -> D(a, b)

where `D` depends on the kind of draw. A clock draw (`GameEndReason` TIME, protocol 46) ends the match: the match goes to
whoever won more games (`a > b`: 1, `a < b`: 0, equal: 0.5, a drawn match). A rules draw (rare) replays the game:
`M(a, b)`.

The value network gives `v`, trained on the game result with draws as 0.5. If draws are ignored (`p_win = v`), the match
value of a leaf is

    ME(v) = M(a, b+1) + L * v,    L = M(a+1, b) - M(a, b+1) > 0      (the "leverage" of this game)

This is a positive affine map of `v`, and it is the same for every leaf of one search: all leaves lie inside the current
game (the horizon is the next turn start). The Gumbel search is invariant under it:
- the min-max normalization of completed-Q removes the shift and the scale;
- the halving and the final pick compare normalized scores;
- the completed-Q policy targets in the shards are normalized the same way.

The one exception is the `qFloor` normalizer floor (0.05). It is in value units, so in match units it acts as a floor of
`0.05 / L` in game units: twice as flat in game 1, where `L` = 0.5.

**So a formula built from the game value alone is a no-op for play** (apart from that floor). Match value changes
decisions only where it is not an affine map of `v`:
- **the clock:** near the end of the clock a draw is a match win at 1–0 and a match loss at 0–1. The search should hurry
  in one case and stall in the other;
- **the score:** the clock's effect depends on the score (above), and also, e.g., in game 3 at 1–1, where a draw is 0.5.

Both need `P(draw | clock, score, board)`, which the game value network does not give. The match-result head (encoder 12
item 4) sees the clock (encoder 12 item 1) and the score, and predicts the match result directly. So the plumbing has the
**head** value the leaves, and the formula supplies the exact values of terminal leaves and the leverage.

How often it matters: clock draws are rare overall. Of about 2,900 runner summaries that list end reasons (league runs,
gen0, checks, 12-14), 9 include a `time` end reason, all in Azorius Control and Yawgmoth runs (the four-deck baseline
1212, the Azorius shadow-fix search run). The Izzet mirror (gen1's buffer) has none.

## 2. Design

### Network (model 5; model 6 keeps it)

- `PlayNet.forward` gains a third output only in export: `match_value = sigmoid(match_logit)` from the existing
  `match_logit` head (`add_aux_heads`; today it is training-only and not exported).
- `export.py` adds the ONNX output `match_value` when the checkpoint has the head. A model without the head has no such
  output.
- An extra ONNX output changes the model interface, so `MODEL_VERSION` goes 4 → 5 (Java `AgentCore` and
  `python/magicdosa/versions.py`). The inputs do not change: encoder 12 stays; widening is not needed. A model-4
  checkpoint has model 5's weights (`versions.SAME_WEIGHTS_MODELS`): it exports as model 5 as is, with `match_value`
  only when it was trained with the head (`aux_match`; ONNX metadata `match_head` true/false). No zero head is added: a
  head that answers 0.5 everywhere would let a match-value run start and search on nothing.
- `OnnxEvaluator` reads `match_value` when present (single and batch); `Evaluator.Evaluation` gets `matchValue` (NaN when
  absent). `NetworkCache` stores it with the rest.

### Search switch

`-Dmagicdosa.search.leafValue=game|match` (default `game`). With `match`:

| leaf | value (root seat) |
| --- | --- |
| network leaf (tree exit, horizon, turn playout end, combat leaf) | the head's `match_value`, for the root seat (the head is per seat: `1 - m` when the network evaluated the opponent's request) |
| game over inside the tree | exact: `M(a+1, b)`, `M(a, b+1)`, or `D(a, b)` by end reason |
| Forge static / combat score (no model) | refused: `match` needs a model with the head |

- **`M(a, b)` for the terminal values:** future games at win probability `q_play` / `q_draw` for the root seat. The
  loser of a game chooses (Forge: the loser plays first). Defaults: 0.5 / 0.5. They can be overridden per matchup and
  seat from measured game win rates (`-Dmagicdosa.search.matchQ=<file>`, later). With 0.5:
  - `M(1,1)` = 0.5;
  - `M(1,0)` = 0.5 + 0.5 × 0.5 = 0.75;
  - `M(0,1)` = 0.25;
  - `M(0,0)` = 0.5.
  The clock is not in `M`: a game that ends inside the tree leaves the next game's clock to the head at that game's
  root.
- **`qFloor` in match units:** the floor is multiplied by the root's leverage `L` (from `M` above), so 0.05 keeps its
  meaning ("a gap under 5 points of game value is nearly equal"). Without this, turning the switch on would also flatten
  every policy target in game 1 and 2.
- **Root value and recorded values:**
  - The `SearchRun` root value, which completed-Q mixes in for unvisited candidates, must be in the same units as Q. With
    `match` it is the head's value at the root.
  - The shard's boundary rows and the value targets stay game value (`boundary-lambda` bootstraps on the game value
    network); nothing in training changes units.
- **Pregame** (mulligan values, play/draw): unchanged, game value. Both compare values within one match state, which is
  the affine case.
- **No fallback:** with `match` and a model without `match_value`, agent-core refuses at startup (like a model mismatch).
  It never silently uses game value.
- **Record (protocol 51, shard schema 18):** `SearchRun.leaf_value` (GAME / MATCH) and `match_leverage` (the root's `L`,
  0 with GAME); shard columns `search_leaf_value`, `search_match_leverage`. The completed-Q target multiplies its floor
  by `search_match_leverage` on match-value rows, as the search did (older rows: 0, the plain floor). `root_estimate` is
  in the leaves' units too.
- **Check:** `MatchValueTest` runs the Gumbel search on leaves `c + L·v` with the floors scaled by `L` and finds the same
  visits as on `v`, with and without noise, for several `(c, L)`; Python `test_targets` checks the same for the target.

### Protocol and shards (protocol 51, shard schema 18)

- `SearchRun.leaf_value` (enum `LEAF_VALUE_GAME` / `LEAF_VALUE_MATCH`) and `SearchRun.match_leverage` (L, 0 when game).
- Shard columns `search_leaf_value`, `search_match_leverage`. The training code does not use them; they record which
  objective produced each policy target.

### Training of the head (before the switch is turned on)

- **Labels:** `aux_labels.match_results` (already there). The head learns at weight 0.25 (Q9 proposal). In the Izzet
  run it barely learned: BCE 0.654 → 0.629 over 0.5 epoch, 209 matches, one label per match, no clock data in protocol-41
  logs.
- **Data it needs:** four-deck self-play with protocol ≥ 46 logs (clock), including Azorius and Yawgmoth, where clock
  draws happen.
- **Calibration check before turning it on:** ECE and BCE of `match_value` on the league holdout:
  - by score state (0–0, 1–0, 0–1, 1–1);
  - by clock left (buckets);
  - against the formula baseline `ME(v)` with `q` = 0.5.
  The head must beat the baseline, or it adds noise and nothing else.
- **Turning it on:** an SPRT h2h, `leafValue=match` against `game`, same model, scored by **match** wins (the gate
  already counts matches). Not a generation gate; it needs the user's approval like other engineering SPRTs (12-06
  rule).

## 3. Default

Off (`game`). Turning it on before the head is calibrated would replace a well-trained game value (holdout BCE about
0.43) with an untrained one at every leaf. The formula alone cannot be the default either: it changes nothing but the
floor (section 1).

## 4. Open questions

1. **Head vs formula when the head is weak:** a blend `ME(v) + w × (m − ME(v))` could let a partly trained head move the
   search only where it disagrees with the formula, at weight `w`. Proposal: no blend; keep the switch binary and turn it
   on only after the calibration check.
2. **`q` per matchup:** 0.5 for now; a per-matchup, per-seat table from the league's measured game win rates is a later
   refinement (it moves only terminal leaves inside the tree, which are rare before the last turns).
3. **Design doc update:** decided 12-14 (above: the search may aim at the match result, a clock draw included, with the
   switch on); the planning conversation updates the "보상 분리" line of the 학습·평가 tab.
