# Match clock (protocol 46, user decision 2026-12-09)

## Rule

- One virtual clock per Bo3 match, shared by both seats; the limit is 50 minutes.
- Every decision event costs 1.5 s, priority passes included; there is no per-turn cost. Counted events
  (`MatchClock.counts`): pass priority, land played, spell cast, non-mana ability activated, attackers declared (at
  least one), blockers declared (at least one), resolution choice, trigger order, mulligan, bottom cards, play or draw.
  Mana abilities are part of casting and are not counted.
- One turn charges at most 3 minutes, so a loop or a long combo turn is not punished.
- When the clock passes the limit during turn t, the game plays on to the end of turn t + 5. A game still undecided
  then is a draw (`GameEndReason` TIME = 8, `GameOver.turns` = t + 5). No later game of the match is played; the match
  goes to whoever won more games (1-0 is a win, 0-0 and 1-1 are drawn matches).
- The clock counts events, never the wall clock: a game plays the same with the same seed (determinism unchanged).

## Implementation

- `adapter/forge` `MatchClock`: the arithmetic; `EventStream.publish` charges each published event once (the lowest
  agent seat's stream: every seat's public actions are in every stream, so both seats are charged). A game with no
  agent seat has no stream; `EventStream.emit` then builds seat 0's event only to charge the clock, so Forge AI vs
  Forge AI matches run on the same clock.
- `EventTranslator` (turn began): `ForgeGameSession.endOnTime` ends the game as a draw when turn t + 6 begins.
- `ForgeMatchRunner`: one clock per match (`MatchClock.standard()`), no game after it ran out.
  `-Dmagicdosa.matchClock=false` turns it off; `-Dmagicdosa.matchClock.limitMinutes=N` changes the limit.
- Learning: a time draw is a draw like any other (`is_draw`, value target 0.5 `shards.DRAW_VALUE`, the outcome head's
  draw class; SPRT scores a drawn match 1/2).
- Encoder 12 (protocol 49): every request carries the clock as counted up to its `applied_seq`
  (`MatchContext.clock`, `MatchClock.state`); search copies take the root request's, frozen (a copy charges no clock).
  The encoder reads it with the score (`e12_clock_*`, `e12_time_draw_value`, `e12_match_point_*`, `e12_last_game`;
  docs/encoder.md "Encoder 12").
- Tests: `MatchClockTest` (arithmetic), `MatchClockScenarioTest` (the clock runs out in game 1: +5 turns and a draw,
  match 0-0; in game 2: the match goes 1-0 to game 1's winner; the runner's clock equals the offline count of its own
  logs; a Forge AI vs Forge AI match is clocked).

## Offline tool and calibration

- `runner/forge` `magicdosa.runner.forge.tools.MatchClockScan out.tsv folder...` writes per game the counted events
  per turn; `match_clock.py` (E:\magicdosa-runs\metrics\tools\clock) computes the clock for any costs and re-scores
  runs (`--costs name=turn,action,pass[,cap] --rescore RUN`).
- Calibration on the logs of 12-09 (2,400 matches): Izzet, Rakdos and Yawgmoth mirrors no time draw (Yawgmoth 3% of
  matches reach the limit and finish within the 5 turns); the Azorius mirror 22.5% drawn matches (accepted by the
  user: "아조컨은 현실에서도 무승부 많이나오긴할겨 22%면 적은편이지"). 25 of 80,461 turns hit the 3-minute cap, all
  Yawgmoth combo turns. Report: E:\magicdosa-runs\metrics\match-clock-calibration-1209.md.

## Which runs had the clock

- No clock: every run before protocol 46, i.e. every frozen build up to and including 8e6604f (all gen0 / gen1 /
  gen1-b / gen1-2x / gen1-4x self-play, benches, the gen1-b promote SPRT, the gen1 vs gen1-b h2h, the four-deck
  rejudge cells, imitation data). Games there ran to a natural end.
- With the clock: runs on a build with protocol 46 or later, unless started with `-Dmagicdosa.matchClock=false`.
- Comparability: Izzet, Rakdos and Yawgmoth results are unaffected in practice (no time draw in the calibration).
  Azorius mirror results from protocol 46 on are not comparable with older ones (about a fifth of the matches become
  draws; the 12-09 b5c056f rejudge cell would score gen1 17 wins and 6 draws of 23 instead of 23 wins).
