# Pregame decisions by the value network (2026-11-29 user directive item 4, protocol 24)

Switch `-Dmagicdosa.pregame.valueNetwork=true` (default off: until the gen0 self-play the shadow's Forge AI keeps these
decisions; from generation 1 on). Needs a leaf model (`-Dmagicdosa.search.leafModel`); the runner forwards
`magicdosa.pregame.*` to agent-core. Code: `agent-core` `magicdosa.agent.shadow.PregameValue`; design 학습·평가
"멀리건 계산". Sideboarding is not covered.

- **One valuation for every start position:** the leaf network's value head (P(win) of the deciding seat) on a MULLIGAN
  request (keep / mulligan) built on the request's own observation, edited: the seat's hand, cards put on the bottom
  (known library cards at the bottom, in the chosen order), hand and library sizes, mulligans taken, the starting seat.
  The policy head is not read and no search runs.
- **Bottom cards:** every combination of the size asked (7, 21, 35 for 1, 2, 3); the best.
- **Mulligan:** keep is the hand as it is (Forge asks for the bottom cards right after each mulligan, before asking keep
  again; cards still owed when keeping would be bottomed the best way). Mulligan is the mean over
  `-Dmagicdosa.pregame.samples` (16) hands of 7 dealt from the seat's current 60, each after its best bottom cards for
  one more mulligan. Keep when keep >= mulligan. One level only: the design's recursive max(keep, mulligan) and the
  precomputed per-pairing table are not done.
- **Play or draw:** the mean over 16 dealt hands (both seats 7, the other seat's hidden) with each seat starting.
- **Records:** decider MODEL, prior uniform, search skipped with the new cause `SEARCH_SKIP_REASON_VALUE_NETWORK`, the
  chosen option's value in `Diagnostics.value`, one step per card for bottom cards. No visits and a uniform prior, so
  these rows are never policy targets (`policy_target_rows`, `policy_rows`); their value targets are kept as for any
  model decision. Samples come from the request's seed: the same request, the same answer.

## Smoke run (2026-11-29, gen3-d on a scratch build of c0dd52f + the horizon change + this, encoder 5)

HeadToHead, Izzet mirror, 2 matches (6 games), Gumbel 1x both sides, reproducible, seeds 97,000+, switch on for both:
RESULT PASS, unintended fallbacks 0, refusals 0, unmapped 0, shards 12 / 0 errors.

- The keep value first bottomed again after a mulligan (Forge had already asked for the bottom cards): fixed before the
  commit, with a test.
- **gen3-d mulligans much more than Forge AI:** 7 of 12 seven-card hands were mulliganed, and some seats went down to 4;
  draw was chosen 5 of 6 times. Two likely causes: the mulligan side takes the best of 7 or 21 noisy bottom-card values
  against keep's single value (an upward bias), and gen3-d never saw synthetic start positions or Forge AI mulligans
  in training. This needs a calibration check (design: 보정 검증) before the switch goes on.
- **The shadow fell out of step after a pregame answer (fixed 2026-11-29, `claude/pregame-shadow-fix`):** at sm0-g1 D10
  (the third mulligan) and decision 10 of two x4 games the real bottom-card answer named cards the shadow did not have,
  the shadow could not recover before turn 1 and that seat played the rest of the game without search (x1: 70
  decisions "no snapshot for turn 1"). The cause was this change, not the shadow's tracking: after the value network
  answered a MULLIGAN or BOTTOM_CARDS request, `ShadowGame` went on into the search code, which refuses such a root
  (`not a search root: DECISION_TYPE_MULLIGAN`); the adapter took the exception as a communication error and let the
  shadow's own Forge AI answer, so the shadow bottomed other cards than the real game (sm0-g1 D3: index 0 for the real
  6) and was rebuilt at each mulligan, until the third. Found with `SearchReplay -Dfollow=true` on the smoke log (the
  follow hook now also feeds recorded mulligans and bottom cards to the shadow); after the fix the replay follows the
  first 20 decisions through four mulligans with 0 recoveries. Test: runner `PregameShadowTest` (a real match in one
  JVM, the agent seat's value network taking three mulligans; the shadow matches every decision, recoveries 0/0/0),
  which fails on the code before the fix.

## Before the switch goes on: calibration

The switch stays off until the value network's start-position values are checked (design: 보정 검증), on real start
positions (game-start requests of a run with the module off):

- compare keep values with the mulligan values the module computes for the same hands: how often mulligan wins, by
  hand (lands, curve) and by mulligans taken, against what the hands' actual results say;
- check the best-of-combinations bias: the mulligan side takes the best of 7 / 21 / 35 bottom-card values against keep's
  single value, so noise alone pushes towards mulligan; compare with the mean (or a held-out sample) over combinations;
- the value head is also biased by the many short (5-card) training games of the earlier generations (the Forge AI
  double-mulligan bug, audit-pre-gen0 logs #1): recheck on gen0 trained with the new data before turning it on.

## gen0 check (2026-12-07, gen0-2ce3ebc main, 1,211 held-out imitation games, 5,695 pregame requests)

Criteria written before the run (gen0-2ce3ebc PLAN.md, step 5c): K1 calibration (ECE <= .05 and every 100+ row cell on
the play / draw x hand 7 / 6 / <=5 within .05), K2 mulligan share on 7 and 6 cards <= Forge AI's + 10 pp, K3 play >= 50%.

- **First run FAIL, a measuring error:** `PregameCalibration` valued the logged request. The combat summary, available
  mana and derived inputs agent-core attaches live (`ShadowGame` calls `CombatFeatures.attach` before PregameValue
  answers) are recorded on the answer, not on the logged request, so the tool's values missed inputs the network was
  trained with (the shards read them back with `CombatFeatures.asEncoded`). Found by dumping the exact network inputs
  (`PregameInputDump`, agent-core test scope) next to the shard rows: 14 global inputs (combat_known, mana_known,
  opp_mana_known, e10_lib_*, reach known, e11 margins) set in the shards and 0 in the tool, token inputs equal; the
  ONNX and the checkpoint agree on the shard inputs (max 2e-7). The live module reads the attached request. Fixed: the
  tool reads `asEncoded(request, response)`.
- **Rerun PASS:** ECE 0.014 (the first run 0.055); cell gaps play 7 / 6 / <=5 -.021 / +.024 / -.020, draw -.002 /
  +.012 / +.039; module mulligan share 12.6% (7 cards) and 16.1% (6) against Forge AI's 31.7% and 31.0%, agreement
  64.6% / 59.6%; play 100%. AUC 0.608. The Python check on the shards (`pregame_metrics.start_values`) gives the same
  cells.
- **Land-light hands are kept:** 7-card hands with 0 lands are mulliganed 22% of the time and with 1 land 11%
  (Forge AI: 100% of both); the module's mulligan share barely depends on the land count (10-29% for 0-5 lands). A
  likely cause is the valuation, not the calibration: the value of a request is learned as the outcome under the
  teacher's next answer, and Forge AI mulliganed every 0-1 land hand of the training data, so the "keep" value of such
  a hand is in effect the value after a mulligan and ties with the module's mulligan estimate. Reported 2026-12-07
  (not changed here: a valuation change is a design question). The league tracks the mulligan share of 7-card hands by
  lands in its own games (docs/league.md, "Mulligan trend").
- Also noted: the edited observations (bottomed or dealt hands) keep the attached derived inputs of the request's own
  hand (e10_lib_* library summary of the hand before the edit).
