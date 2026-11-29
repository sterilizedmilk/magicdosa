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
- **Shadow limitation exposed:** at a third mulligan (sm0-g1 D10, and x4's decision 10 in two games) the real
  bottom-card answer named cards the shadow did not have (the shadow's new hand differs), the shadow could not recover
  before turn 1 and that seat played the rest of the game without search (x1: 70 decisions "no snapshot for turn 1").
  Forge AI rarely mulligans twice, so the gates never hit it. Separate fix, not in this change.
