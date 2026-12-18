# Sideboard learning path (match module; built 2026-12-18, off)

User 12-18: random sideboarding often takes lands out and loses games 2 and 3. The user wants the AI to learn "taking lands
out loses", accepts that it is early, and asked for the path to be built: "학습할 수 있는 방법은 만들어둬".

The user's form for it, also 12-18: "이 덱을 상대로 이걸 넣으면 좋다와 이걸 빼는게 좋고 이건 빼면 안된다이지". Against each
opponent deck (later its 75), every card has two values, both learned from results:
- the effect of putting a sideboard card in;
- the effect of taking a main card out, strongly negative for cards that must stay.

An (in, out) pair is worth the sum of the two; interactions can be added later.

Also 12-18: "그러고보니까 사이드는 멀리건표로 하기로 하지 않았던가". The mulligan computation is joined to sideboarding as a
second, off-by-default term (the game-start term, below).

Constraints:
- Random sideboarding itself stays as it is (`RandomSideboard`: k ~ U[0, 15], k cards out uniformly from the whole 60).
  No rule keeps lands in.
- Nothing is classified by hand, and there is no human sideboard guide.

Design basis (design doc, tab 학습·평가):
- "결정 모듈 구조": the match module is a matchup model learned from swap outcomes, rewarded by the match result, with no
  human guide.
- "Bo3 매치 처리와 사이드보딩": random swaps only until play is stable, then the matchup model. Swap evaluation through the
  value network or the mulligan computation comes later, once the game-start calibration is right.

Play training still never uses sideboard rows as targets (`shards.NOT_PLAY_POLICY`, `NOT_PLAY_VALUE`).

## Pieces

| Piece | What it does |
| --- | --- |
| `python -m magicdosa.sideboard_data <out.csv> <shard dirs>` | One row per (game, seat) from self-play shards. Also writes `<out>.mains.json` (registered mains by deck) |
| `python -m magicdosa.sideboard_analysis <table.csv> [--md] [--json] [--cards-md]` | Win rate by lands out per deck and matchup (Wilson 95%), a logistic regression of the game result, and per matchup the card tables (put in / take out / do not take out) |
| `python -m magicdosa.sideboard_model train <table.csv> <out dir>` | Trains the matchup model, validates it on held-out matches, and exports `sideboard-match.onnx` plus `report.json` |
| agent-core `SideboardModel` | Loads and checks the ONNX model and scores candidate 60s |
| agent-core `RandomSideboard` | `Mode.MODEL`: the model plans the swaps, and a share of plans explores at random |
| agent-core `SideboardStart` | The game-start term: each card's marginal effect on the value network's game-start value, the mulligan table's way (off) |
| `SideboardStartCheck` (agent-core test scope) | Offline: the game-start value of the registered 60 against 60s with lands or nonlands out |

### Data (`sideboard_data`)

**Source.** The shards already hold everything; the protocol logs are not read.
- Per seat, the first decision row after sideboarding gives the deck tokens: group 1 (`MY_CURRENT`) is the 60 played.
  A sideboard request still shows the previous game's deck, so its rows are skipped.
- The registered main comes from the opponent's shard of the same game (group 3, `OPP_MAIN`, i.e. `MatchPlayer.main`).
  Self-play writes one shard per seat.
- Shard metadata gives `our_deck`, `opponent_deck`, `game_number`, `agent_seat` and `match_id`.
- The global features give `on_the_play`, from the first row with `start_known`.

**Lands.** A land is what Forge's card rules say: `card-costs.tsv`, built by `runner/forge` `tools.CardCostBuilder`. A card
missing from that table is refused.

**Columns.**
- Game and seats: match_id, game_id, game_number, seat, deck, opp_deck, on_the_play.
- My swaps: swaps, lands_out, lands_in, lands_played, lands_registered, cards_in, cards_out.
- The opponent's swaps: opp_swaps, opp_lands_out, opp_cards_in, opp_cards_out.
- Results: result (1 / 0 / 0.5 for a draw), match_wins, match_losses, match_result.

### Card tables (`sideboard_analysis --cards-md`)

**Fit.** A logistic regression of each game 2–3 (seat 0's result):
- terms: matchup, play/draw, plus f(seat 0's swaps) − f(seat 1's swaps);
- f sums each copy's in or out effect for its deck against its opponent;
- an effect is a deck part plus a matchup part, both with a ridge prior (`--ridge`, default 1). A matchup with few games
  leans on the deck's part.
- "v any" rows come from a separate fit with one effect per (deck, card).
- Lands are listed card by card. A second fit replaces every land's out effect with one "lands out" coefficient per deck
  and matchup, which gives the total row.

**What is identified.** Every game swaps one for one, so only an (in, out) pair's sum is identified: shifting every in
effect up and every out effect down by the same amount fits the data equally well. The tables therefore report contrasts:
- out(c): taking c out against taking out an average main card (copy-weighted). > 0 means good to take out; < 0 means do
  not take out.
- in(c): putting c in for an average main card.

A pair is worth in + out. Intervals are the posterior's (Laplace); n is the number of seat-games that swapped the card.

### Matchup model (`sideboard_model`, structure `versions.SIDEBOARD_MODEL_VERSION` = `SideboardModel.VERSION` = 2)

**Inputs.** All are counts that agent-core reads from `MatchPlayer` and `MatchContext`, indexed by the vocabulary card table,
so Python computes no features.

| Input | Shape | Content |
| --- | --- | --- |
| `my_in` | [batch, V] | copies put in (the 60 to play minus the registered main, positive part) |
| `my_out` | [batch, V] | copies taken out (the negative part, as positive counts) |
| `my_main` | [batch, V] | my registered main |
| `opp_main` | [batch, V] | the opponent's registered main |
| `context` | [batch, 5] | game 2, game 3, my games won, the opponent's games won, on the play |

- On the play is always 0.5. It is not known while sideboarding, and training uses 0.5 too. The slot is kept for a protocol
  that sideboards after the play/draw choice.
- The opponent's own swaps are not an input, because they are unknown when the decision is made.

**Outputs.** `game_value` and `match_value`, each [batch]: P(win this game) and P(win the match).

**Structure.** The data is a few thousand games, so the model is small on purpose.
- Each deck is embedded as registered main / 60 → d = 8.
- A swap plan enters linearly: logit change = Σ my_in · in + Σ my_out · out. Each of the two effects of card c (in, out;
  version 2, separate parameters) is:
  - u_c, its effect against any deck;
  - plus (E h_opp)_c, its effect against the opponent's deck;
  - plus (F h_my)_c, its effect in my deck;
  - plus a term on Forge card attributes (land, mana value / 10), each attribute weighted per (my deck, opponent's deck).
    The attribute table is a constant in the ONNX graph, built from `card-costs.tsv`, so "a land" is learned once and not
    per land card.
- `train` also refits on matches resampled with replacement (`--bootstrap`, default 20). It writes `card-effects.md`,
  the model's card tables with the bootstrap mean and 95% interval, using the same contrasts as the analysis.
- The game and match logits share the card effects.
- L2 = 0.1. Validation holds out 20% of the matches; the exported model is refit on every match with the epoch count
  validation chose.

**Metadata** (agent-core refuses a mismatch): model_kind `sideboard-match`, sideboard_model_version, vocab_version,
card_count, inputs, context, outputs, model_name.

### Policy (agent-core)

`-Dmagicdosa.sideboard=model -Dmagicdosa.sideboard.model=<file.onnx>`, optionally `-Dmagicdosa.sideboard.explore=0.2` and
`-Dmagicdosa.sideboard.maxSwaps=15`.

**Planning.**
- Start from the registered main.
- Take the single (in, out) swap with the highest predicted `match_value`, and repeat while it raises the value, up to k_max
  swaps. Ties go to oracle-ID order. With the model's additive form, the best pair is the best in plus the best out.
- Steps toward the target are made exactly as random sideboarding makes them, from the deck played last.

**Exploration.**
- With probability `explore`, drawn from the same request seed, the plan is a random one instead, so the model keeps seeing
  plans it would not choose.
- The record:
  - a model plan has decider MODEL with prior LEARNED_HEAD;
  - an exploring or random plan has prior UNIFORM.
- Shadow stats count `model sideboard: swap/done` and `model sideboard (exploring): swap/done`.

**The game-start term** (`-Dmagicdosa.sideboard.pregame`, off; `SideboardStart`; design "Bo3 매치 처리와 사이드보딩",
the mulligan computation joined to sideboarding).

How a 60 is valued:
- The value of a 60 at the game start is measured the way `MulliganTable` measures a mulligan level (docs/mulligan-value.md).
- Seven cards are dealt from that 60 with their own characteristics, and the library summary is recomputed.
- The value network values the MULLIGAN request (keep / mulligan) of each deal; the 60's value is the mean over the hands.
- Play and draw are not known while sideboarding, so both are measured and averaged.

Cost and per-card effects:
- A k-swap plan would need its own hands, so each card's marginal effect is measured first: one copy more of each sideboard
  card (61 cards) and one copy less of each main card (59).
- Every variant is dealt from the same hand seeds as the registered main, so the effects are paired differences.
- A plan's term is the sum of its cards' effects times `-Dmagicdosa.sideboard.pregameWeight` (default 1), added to the
  model's match value.
- Hands per variant and side: `-Dmagicdosa.sideboard.pregameHands` (default 200). About 35 variants × 2 sides × 200
  hands, which is 14,000 value evaluations, once per seat and game.

Where the position comes from:
- A sideboarding request shows none of the seat's own objects, so the position dealt from is the seat's last game-start
  MULLIGAN request of the match. `LiveShadow` passes every request of its seat to `SideboardStart.remember`.
- That position gets the sideboarding request's match context and the variant as the seat's current deck.
- Characteristics come from the seat's own cards seen in the match. For a card not seen yet, the library summary takes
  Forge's land flag (`card-costs.tsv`).

Gaps and checks:
- When no game start of the match was seen, the term is left out and the stats say so: "model sideboard" without
  "+ game start".
- agent-core refuses to start with the switch on unless the model mode and a leaf model are set.
- The design uses this for decisions only once the game-start calibration is right. It is built and measured (below), not
  used.

**Refusal.**
- Model mode without `magicdosa.sideboard.model`, or with a model whose kind, structure version, vocabulary version or card
  table size differs, refuses at agent-core start (`SideboardModel.get()`). It never falls back to random or none silently.
- A card outside the vocabulary is refused when scored.

**Defaults are unchanged:**
- agent-core default `none`;
- the league's self-play uses `random`;
- the league refuses any `magicdosa.sideboard*` property on gates and evaluation, `model` included (`league.sideboard_props`).

No protocol, shard schema, encoder or vocabulary version changed. The match module has its own model version.

## Turning it on (not now)

Conditions, following the design doc:
1. **Play is stable** (design: "플레이가 안정되기 전엔 무작위만"). Until then, keep collecting random-sideboarding data, which
   is the exploration data the model needs anyway.
2. **The model beats the matchup-only baseline on held-out matches** for games 2 and 3 (`report.json`: `with_swaps` against
   `matchup_only`), by more than run-to-run noise (several seeds).
3. **A gate, as for any new decision module:** model sideboarding against random sideboarding, same play network, by
   matches with SPRT. That needs a league rule to allow `sideboard=model` for that gate, which is a user decision.
4. **The game-start term** (`magicdosa.sideboard.pregame`) only once the game-start calibration is right (design).
   Its weight against the matchup model is open; a calibrated value net would make 1 the natural choice.

How to run it:
- Training: `python -m magicdosa.sideboard_data` on the generation's shard folders, then
  `python -m magicdosa.sideboard_model train`.
- In use: self-play with `-Dmagicdosa.sideboard=model` and the exported file. The exploration share keeps random plans in the
  data.

## First data (e12 gen1, gen1a, gen1b, 2026-12-18)

Run folder: `E:/magicdosa-runs/metrics/sideboard-learn-1218`. It holds:
- `sideboard-table.csv`;
- `analysis.md` / `.json` and `card-effects.md` (the analysis's card tables);
- `model-v2/` (`report.json`, `card-effects.md`, ONNX);
- `start-check/` (the game-start check, `summary.md`).

- **Volume.** 4,430 seat rows. Games 2 and 3: 1,248 games. Mean swaps 7.34, mean lands out 2.48.
- **Lands out → game win rate (logistic, one row per game, matchup fixed effects).**
  - Pooled: −0.059 log-odds per land out (se 0.041, z −1.45). Not significant.
  - Per deck, only Rakdos (17 lands, the leanest) shows it: −0.217 (z −2.72), about −5 points per land. The other side
    agrees: when the opponent is Rakdos and takes lands out, my win rate rises by +0.161 (z +1.90).
  - Azorius, Izzet and Yawgmoth: |z| < 1.
  - Rakdos win rate by lands out: 0 → 72%, 2 → 61%, 4 → 57%, 5+ → 51%.
- **Other terms.** Opponent's non-land swaps: +0.057 per swap (z +2.3). Random sideboard cards are on average worse than the
  main cards they replace, for the opponent.
- **Model (validation on held-out matches, log loss).**

  | Prediction | Constant | Matchup only | With swaps |
  | --- | --- | --- | --- |
  | Game result, games 2–3 | – | 0.550 | 0.543 |
  | Game result, all games | 0.693 | 0.520 | 0.514 |
  | Match result | – | 0.407 | 0.417 (worse) |

  - The same holds for version 2 (in/out): games 2–3 0.542 against 0.550, match 0.417 against 0.408.
  - The learned land effects per matchup are still noisy: they do not reproduce Rakdos's land effect consistently.
  - The data shows the effect only for the leanest deck, and is not yet enough for card-level effects. Condition 2 is not met.
- **Card tables (analysis, contrasts).** A land out against an average main card out:
  - Rakdos v any −0.099 [−0.23, +0.03]; Rakdos v Rakdos −0.199 [−0.40, +0.00].
  - Azorius v any −0.005, Izzet v any +0.048, Yawgmoth v any −0.035.
  - Per matchup, most intervals span ±0.3–0.9. The data gives the direction for Rakdos only.
- **Does the value network already see it? (game-start check, e12-gen1 champion, 16 game-1 starts, 300 paired hands, k =
  1–3 lands or nonlands out for the same sideboard cards.)** Taking lands out always lowers the start value.
  - Azorius, Izzet and Rakdos: worse than taking nonlands out, by 0.15–0.3 points at k = 1 and 0.7–1.0 points at k = 3.
  - Yawgmoth: the reverse, nonlands out (combo pieces) cost more, +0.4 points at k = 2–3.
  - The size is about a tenth of what the results show for Rakdos (−0.35 against about −5 points per land), consistent
    with keeping the term off until the game-start calibration is right.
