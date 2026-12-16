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
