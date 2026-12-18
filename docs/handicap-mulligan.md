# Handicap mulligan (measurement, 2026-12-17)

A seat can be made to take N mulligans (0..6) before it decides freely, to find how large a handicap evens out a
lopsided matchup. A measurement only: never training, promotion, benchmark, holdout or gate data.

- **Schedule:** `-Dmagicdosa.h2hSchedule` lines are `<match> <deck0> <deck1>` or, with a handicap,
  `<match> <deck0> <deck1> <n0> <n1>` (forced mulligans of seat 0 and seat 1, each 0..6; a missing pair means 0).
  The decks belong to the seats; side A sits in seat 0 in even matches, so the handicap follows the deck.
- **Transport:** protocol 53, `Hello.forced_mulligans` (per seat) and `LogHeader.forced_mulligans`.
- **Decision:** `PregameValue` answers a MULLIGAN with a mulligan while the seat has taken fewer than N (also at four
  cards, where the table keeps), then decides as usual; bottom cards are chosen by the value head as always. It needs
  `-Dmagicdosa.pregame.valueNetwork=true`. The row is recorded as `MulliganValues.explored` (the exploration mulligan's
  mark), so its value and policy targets are left out of training.
- **Switch:** agent-core refuses a Hello with forced mulligans unless started with `-Dmagicdosa.handicapMulligan=true`.
  The league never sets it, and `league.check_full_budget` refuses the property on promotion, benchmark, gates and
  acceptance runs. The run's agent JVMs get it with `-Dmagicdosa.agentJvmArgs=-Dmagicdosa.handicapMulligan=true`.
- **Shards:** meta `forced_mulligans` ("n0,n1", empty without a handicap); `shards.read_shard` raises `HandicapShard`
  for a nonzero handicap unless `handicap_ok=True` (training and gate readers never pass it).

## Guards (2026-12-17)

- `finetune.split_runs` and `imitation.split_games` (the files behind split.json) skip every handicap shard
  (`shards.is_handicap_shard`, read from the shard's schema): no handicap game is ever train, val, test or held out.
- `league.write_schedule` refuses a schedule with a larger share of handicap matches than `selfplay.handicap_share_max`
  of league.json (default 0.0; the coordinator proposes 15% to the user). Schedule entries `(deck0, deck1, n0, n1)`
  carry the handicap; the hand-written measurement schedules pass their own cap.

## Training on handicap games (2026-12-17, 특훈 round)

`finetune --handicap-train` lets the handicap games into the TRAIN split only (every one of them; none in val, test or
the holdout); without it they stay out of every split. Their forced mulligan rows keep their `mull_explored` mark, so no
value or policy target is learned from them; the rest of such a game trains. The `start` event of the training log carries
`handicap`: games, rows, share of the train rows, and the mulligan rows left out. The share cap of a schedule is the setting
`selfplay.handicap_share_max` (0.50 for the 특훈 round, 0.15 for a second generation: set in that run's league.json).

Direction (user, 2026-12-17): the curse is on the OPPONENT of Azorius, never on Azorius. Azorius sits at N=0 and the other
deck's seat gets N (for example `0 Yawgmoth.dck AzoriousControl.dck 4 0`: seat 0, Yawgmoth, takes four mulligans). The
special round's schedule generator refuses any Azorius match whose Azorius seat has N above 0 or whose opponent has 0.

## Curse curriculum (2026-12-18)

The user's decision: "이렇게 학습시키면서 승률 올라가면 상대한테 한장씩 더 주자" (criterion confirmed: "ㄱㄱ").
Implemented in `magicdosa.curse` and run by the generation loop (`docs/league.md`, "Curse curriculum"). It is off
until a run's league.json sets `selfplay.curse.on` (from the second generation, as decided on 12-17).

- **Which matches:** in each self-play unit, `share` (0.5) of Azorius's cross matches against each opponent deck are
  cursed. The opponent's seat takes N forced mulligans; Azorius's seat always takes 0. The draw is seeded and per
  unit: round(share × count) per opponent. Mirrors and the other cross matchups are never cursed.
- **N per opponent deck:** it starts at `start` (6), recorded with a `curse-start` event.
- **Step down:**
  - The rule looks only at cursed games, counted per game, at the current N.
  - Once there are at least `window` (30) of them, take the most recent 30. If Azorius won `rate` (60%, so 18) or
    more, N goes down by one: the opponent keeps one more card. This is a `curse-step` event.
  - A draw counts as a game but not as a win.
  - Games played at the old N do not count toward the new N.
  - N never goes back up, even if Azorius's win rate falls at the new N.
  - At N = 0 that matchup's curse is over: its matches are played without one.
- **Where the results come from:** the shards of the Azorius seat (`agent_seat`) in the matches the unit's schedule
  cursed. Each game is recorded with its opponent, match key (the seed: the run's seed base + the match), game
  number, N, result (win / loss / draw) and generation, once only.
- **Defaults:** `{"on": false, "deck": "AzoriousControl.dck", "share": 0.5, "start": 6, "window": 30, "rate": 0.6}`
  (`curse.DEFAULT`). league.json `selfplay.curse` overrides them.
- **Guards:** all the guards above still hold. Cursed games train only with `--handicap-train` (which the loop
  passes when the curriculum is on), and only in the train split. Their forced mulligan rows are never targets.
  Promotion, the benchmark, the gates, acceptance and the holdout never carry a curse. The share cap
  `selfplay.handicap_share_max` still applies to every unit's schedule.
- Tests: `tests/test_curse.py` covers the step rule, staying put, fewer than 30 games, draws, N = 0 and reading the
  shards. `tests/test_loop.py` (`test_curse_*`) covers N going down between units, the training flag, and keeping
  the curse out of the holdout and promotion.
