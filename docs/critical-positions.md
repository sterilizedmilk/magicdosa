# Critical positions: automatic selection and use (design review, 2026-12-19)

Status: design proposal plus offline measurement. Nothing here changes the decision path, the search, or training
defaults. The selector is `python/magicdosa/critical.py` (read-only, tests in `python/tests/test_critical.py`); the
measurement is `metrics/critical-1219/` in the runs folder (`measure.py`, `default.md`, `sweep-a.md`, `sweep-b.md`).

Request (user, 12-19): find a more efficient way to win won positions than "more search and more training": learn
from the important positions of past games, chosen by the program, not by us.

## 1. Selection criteria

All values come from the shards the agent already writes (one shard per seat and game): `search_root_value` (v),
`visit_ratio`, `cand_prior` (prior logits as the search used them, uniform mix included), `cand_q`, `cand_visits`,
`cand_deals_n` / `cand_deals_var` (per-deal statistics), `game_turn`, `result` / `is_draw`. Only the seat's own
searched decisions count (`row_kind` 0, `search_ran`, `acting_seat` = seat). z is the result for that seat
(1 win, 0 loss, .5 draw). Shard `decision_id` equals the log's decision number, so a selection maps directly onto a
log position for re-search or replay.

| name | what it computes | default |
| --- | --- | --- |
| closing | game not won and v reached .7: the last 5 decisions with v >= .7 | `closing_v` .7, `closing_k` 5 |
| drop | v at the next own searched decision in the same game turn is lower by >= .15 | `drop` .15 |
| surprise | KL(visit ratio ‖ softmax(prior logits)) >= .5 nats (KataGo policy surprise) | `surprise_kl` .5 |
| error | \|z − v\| >= .8; the last 5 such decisions of the game | `error_abs` .8, `error_k` 5 |
| close | the two best visited arms by Q differ by <= 1 SE of the difference, and that SE >= .03 | `close_se` 1, `close_se_min` .03 |
| delay | v first reached .9 at turn T and the game went on >= 4 more game turns: the first decision of each own turn from T with v >= .9, at most 5 | `delay_v` .9, `delay_turns` 4, `delay_k` 5 |

"Low and high budget disagree" has no column in the shards (only one budget is searched). `close` is the in-shard
proxy; the real criterion needs a re-search (section 2a), which existing tools can do (`PlayoutCutCompare` and
`ComboDecisions` re-search recorded roots while the shadow follows the log, with belief deals, no hidden cards).

"value prediction vs final result" is `error`; `closing` is its loss-side special case restricted to the end of the
game. `core` below = closing ∪ drop ∪ error ∪ delay.

## 2. Measurement (existing logs, single thread, about one minute per pass)

Corpora: league-e12 self-play gen1a (2,002 seat-games) and gen1b (2,000), h2h-gen1a (438), yaw-gen1 measurement
(150), gen1 promotion (550), drill2 special self-play (373).

### Selection volume (gen1b self-play, default thresholds)

| criterion | per seat-game | share of searched decisions |
| --- | --- | --- |
| closing | 0.8 | 0.9% |
| drop | 0.7 | 0.8% |
| surprise | 3.8 | 4.3% |
| error | 0.8 | 0.9% |
| close | 3.1 | 3.4% |
| delay | 1.5 | 1.7% |
| core | 3.5 | 4.0% |
| any | 9.7 | 10.9% |

gen1a is higher (any 15.9 per seat-game, surprise 6.5): the same thresholds select fewer positions as the net
improves, which is expected for surprise and error. Thresholds move volume a lot (surprise .3 nats: 18.8 per seat-game;
1.0: 0.6), so a production selector should fix a target count per game rather than a threshold.

### Recall against the hand-made sets

Same turn = a selected decision lies in the same game turn as the hand-picked one. Lift = same-turn recall divided
by the share of the seat-games' own turns that the criterion selects (1 = no better than picking turns at random).

| set | closing | drop | surprise | error | close | delay | core | any |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| combo 69 (unfinished Yawgmoth combo) | 0 | 7 | 55 (lift 2.0) | 6 | 29 (2.2) | 33 (2.1) | 42 (1.8) | 63 (1.5) |
| land missed 55 (gen1 promotion) | 4 | 4 | 19 (1.1) | 3 | 13 (2.1) | 8 | 15 (1.6) | 37 (1.4) |
| land played 25 (contrast, not a mistake) | 1 | 1 | 13 (1.8) | 1 | 3 (2.0) | 1 | 3 (1.1) | 15 (1.5) |

Exact-decision recall is low everywhere (any: combo 3/69, land 11/55).

Game-level sets (drill2, Azorius seat):

| set | closing | drop | surprise | error | close | delay | any |
| --- | --- | --- | --- | --- | --- | --- | --- |
| lost with v >= .7 at some point (72) | 62 | 53 | 68 | 55 | 67 | 44 | 71 |
| "closing failures", last v > .9 (3) | 0 | 2 | 3 | 0 | 2 | 0 | 3 |

The three "closing failures" are not closing failures: in all three the Azorius seat's own last root values are
about 0 and its peak was .57–.65; the final 1.0 in `azorius-loss-1218/games2.json` comes from log rows that are not
Azorius's own searched decisions. Likewise 10 of the 72 "v >= .7" games reach .7 only in such rows. The shard-based
criterion is the more reliable definition.

### Conversion after reaching a won value (the user's question)

| corpus | seat-games reaching v >= .95 | lost after | drawn after | won: game turns from first .95 to the end, median / >= 8 |
| --- | --- | --- | --- | --- |
| self-play gen1a | 1,068 | 105 (9.8%) | 29 | 4 / 184 |
| self-play gen1b | 975 | 56 (5.7%) | 7 | 4 / 190 |
| drill2 | 201 | 34 (17%) | 15 | 4 / 39 |

### What the numbers say

- The criteria that use the outcome or a value swing (closing, drop, error, delay) are cheap and precise for what they
  define: about 3.5 positions per seat-game in gen1b, concentrated in games that were thrown or dragged.
- The hand-made mistake sets (combo continuation, land drops) are small-margin mistakes: the Q difference between the
  right and the chosen move is inside 1 point and the game is usually won anyway (63 of the 69 combo positions are in
  won games). No in-shard signal singles them out: the best lift is about 2 (surprise and close in the same turn),
  and the land-played control set is selected about as often as the land-missed set. KataGo surprise cannot see
  them by construction: in the combo positions the prior and the visits agree on the wrong move (multi-step-1216:
  the prior logit for continuing is about 1.0 lower).
- Those mistakes are found by the real budget-disagreement criterion. Existing re-search runs on the same sets:
  combo 69 played to the end of the turn, 1× 5 wins against 50–55 with no playout cap and root floor 0
  (depth3-1217 §1); land missed 55, land chosen 3 at 1× against 19–20 with no cap (depth3-1217 §4), with 4–5 of the
  25 land-played positions flipping the other way. Random roots: 1× agrees with 4× on 89% (search-depth-1215).

## 3. Using the selected positions

### (a) Re-search at a high budget (reanalyse) and train on the better target

- How: re-search the selected roots with the recorded shadow (existing harness), larger budget and/or no playout
  cap, the training net as leaf model; write a new row with the completed-Q target of the high-budget search; keep
  the game result as value target. Weight these rows w (for example 2) and cap their share of the training rows.
- Selection for small-margin mistakes: a two-stage filter. Stage 1 = core ∪ surprise ∪ close (cheap, ~10 per
  seat-game); stage 2 = the high-budget search; keep the positions where the high-budget answer differs from the
  recorded choice (true budget disagreement), plus a random sample of agreeing positions so the target does not only
  ever move away from the old choice.
- Hidden information: the re-search uses belief deals exactly as the live search did (the shadow does not see hidden
  cards), so the policy target carries no privileged information. Do not seed deals from `priv_*`.
- Cost (gen1b numbers: 1.55 s thread time per 1× search, ×1.2 without carry): core alone 3.5 per seat-game, 7,000 roots
  per 1,000 games, at 4× about 14 thread-hours (≈ 20% of a self-play round); stage 1 (~10 per seat-game) at 4×
  ≈ 55% of a round (one gen1b round of 1,000 games is about 77 thread-hours); at 16× multiply by 4. Search-depth-1215 put a full reanalyse at two thirds of a round at 1×.
- Risk: the targets are only as good as the larger search; at qFloor 0 the completed-Q target turns 1-point
  differences into near-certain answers (depth3-1217 §3), so compute the target with the training floor (.05).
  Over-weighting skews the policy (below).

### (b) Restart the game from the position and self-play several branches (Go-Exploit style)

- How: replay the log to the decision (self-play shards are written in reproducible mode, `reproducible=true`
  metadata; LogReplay / LiveReplay already reach any decision), then continue K times with different search seeds.
  For diversity re-randomise what nobody knows: the order of both libraries (keeping cards whose position is known to
  a player, for example after scry or a revealed top card). Re-dealing a hand would need a belief sample consistent
  with both players' knowledge; keeping the true hands is simpler and still legal as training data.
  `GameState` could also rebuild a position from the privileged blocks, but it loses state the text format does not
  carry (effects, counters on abilities, turn-scoped flags); replaying the log is safer.
- What it gives: K full outcomes from one position (a lower-variance value target for exactly the positions where
  the value was wrong) and new self-play from difficult states, which ordinary self-play rarely reaches.
- Hidden information: each agent still sees only its own view; the true hidden state lives only in the engine, as in
  any game. The branch value is conditioned on the true hidden cards, which is allowed for a value label (the game
  result already is).
- Cost: the rest of a game is about 45 searched decisions per seat, about 140 s thread time per branch; 8 branches per
  position ≈ 19 thread-minutes. One position per game for every game is about four self-play rounds; restricted to
  games lost after v >= .95 (56 per 1,000 gen1b games) it is about 17 thread-hours. Cheaper: branch only to the end
  of the turn (depth3-1217: 70–250 s per position).
- Risk: the replayed prefix must reproduce exactly (reproducible mode, frozen build of the original run); new
  library orders change later draws, so these games are a different distribution from ordinary self-play and need
  their own share cap; the restart code is new and touches the engine state (Forge is not modified, but our harness
  shuffles libraries).

### (c) Only raise the sample weight of selected rows

- How: training reads a per-row weight from a selection list (decision ids per shard); policy and value loss are
  weighted, no new search.
- Cost: none at run time.
- Risk: the targets are the old 1× targets, which are wrong exactly at the small-margin mistakes; weighting them
  teaches the mistake harder. Value rows at closing / error positions are confidently wrong values with result labels:
  weighting them helps calibration there but can pull down the value of similar positions in won games. Check with
  the value calibration table per value bin.

### Skew (all three)

drill3 put the cursed games at 45% of the rows and general positions got worse (random-198 comparison). Keep any
selected or generated rows a bounded share (for example <= 10–15%, a share cap like `selfplay.handicap_share_max`),
always next to the ordinary self-play rows, and judge every trained model on the three sets together (Forge puzzles,
Yawgmoth 69, random 198; 12-18 decision), with random 198 as the alarm.

## 4. Recommendation

1. Use the selector to report, per round, the positions in core (closing, drop, error, delay) and the conversion
   table above (lost or drawn after v >= .95, turns to convert). Cheap, and it is the direct measure of "winning won
   positions".
2. First training use: (a) on core ∪ surprise ∪ close with a 4× / no-cap re-search, keep disagreements plus an equal
   random sample of agreements, weight 2, share cap 10%. Expected size: a few thousand rows per 1,000 games.
3. (b) only for the games lost after v >= .95 at first, to the end of the game with 8 branches; mainly for value
   targets and to see whether the losses were bad luck (all branches lose) or bad play (branches win).
4. (c) alone is not recommended.

Open for the user / coordinator (not decided here): the share cap, the budget of the re-search, whether branch games
(b) go into training at all, and whether the per-round report becomes a tracked metric.

## 5. How to reproduce

```
cd python
.venv-train/Scripts/python.exe <runs>/metrics/critical-1219/measure.py <worktree>/python [param=value ...]
```

The first run reads every shard and caches the per-seat summaries as `cache-<corpus>.pkl` next to the script.
