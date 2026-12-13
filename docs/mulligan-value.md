# Mulligan by per-match mean values (2026-12-07 user decision, protocol 43)

## The user's decision

The user's words:
- "멀리건 탐색 없애고 정책망 2000회로 하자, 그정도면 평균값 잘 나오겠지"
- "참고로 매판 하는거다?"
- "6장손을 멀리건할 일은 10판에 한판은 생겨..."
- "ㄱㄱ", choosing "매치 안에서 재사용".

The search at the mulligan (protocol 42, `magicdosa.pregame.search`) is removed. `SearchHorizon.SEARCH_HORIZON_PREGAME`
stays reserved so older logs read as they were.

## What decides a MULLIGAN

The MULLIGAN decision belongs to the value-network pregame module, `PregameValue` (switch
`-Dmagicdosa.pregame.valueNetwork`). It compares two values:

- **Keep:** the value head on the hand as it is. Cards still owed go to the bottom the best way over every combination.
  Forge bottoms right after each mulligan, so normally nothing is owed.
- **Mulligan:** the next level's mean value from `MulliganTable`.

The module keeps when keep ≥ mulligan, and keeps at four cards in any case.

## The table (`magicdosa.agent.shadow.MulliganTable`)

The method was changed the same day. User: "그냥 2멀도 7장으로 평가하면 안되나". The first version took the best bottom
cards over every combination and a max over further mulligans, with 42,000 evaluations; it was not kept. Until
2026-12-13 each level was the mean value of the BOTTOM_CARDS state right after the mulligan (seven cards, before the
bottom cards; `PregameValue.bottomState`), one evaluation per hand, 6,000 per table.

**2026-12-13 (mulligan calibration review, fix A, on branch `claude/mulligan-fixes-1213`, not merged; the user
decides):** the review (`E:/magicdosa-runs/metrics/mulligan-calibration-1213.md`) found that the value head rates the
BOTTOM_CARDS state about 0.07 below the MULLIGAN state that follows it on the same hands (gen1 0.282 vs 0.356 on 265
real self-play hands). Because the keep value is a MULLIGAN-state value, the table never mulliganed, even landless
sevens (gen1 0.281 vs V(6) 0.247). Each level now values the same state as the keep value:
- seven cards dealt from the seat's own current 60 after m mulligans,
- the best m of them on the bottom (every combination, as the BOTTOM_CARDS decision picks them),
- the MULLIGAN request on the hand that is left (`PregameValue.header`).

The dealt cards carry their own characteristics (from the shadow game's cards, `PregameValue.cardsOf`). The library
summary (`derived_inputs.my_library`) of a dealt or bottomed position is computed for that position
(`PregameValue.library`). Before, a dealt card kept the characteristics of the real hand card in its slot, and every
dealt position kept the real hand's library summary. The levels go backwards, with a further mulligan taken where it is
worth more:

| Level | Meaning | Hands | Evaluations |
| --- | --- | --- | --- |
| V(4) | mean keep value after three mulligans (the seat must keep at four) | 250 (`magicdosa.pregame.hands4`, hands/8) | 35 each |
| V(5) | mean of max(keep, V(4)) after two mulligans | 500 (`magicdosa.pregame.hands5`, hands/4) | 21 each |
| V(6) | mean of max(keep, V(5)) after one mulligan | 2,000 (`magicdosa.pregame.hands`) | 7 each |

- **Cost:** 33,250 evaluations per table (6,000 before), one hand's combinations per batch on 4 threads
  (`magicdosa.pregame.threads`).
- A MULLIGAN with m mulligans taken compares the hand's keep value with V(6 − m). At four cards the seat keeps.
- **Cache:** a table is computed once per seat and key, and reused by the match's later games.
  - The key holds the match ID, the seat, the own 60, play or draw, and the model file with its sha256.
  - The opponent's deck is not in it: what the seat learns of it in earlier games would make every game compute again.
  - Sideboarding or the other starting seat makes another key, so a seat computes at most once for play and once for
    draw, plus a sideboarded 60.
  - The cache keeps the last 256 tables per JVM.
- **Determinism:**
  - The hands' seeds are drawn in a fixed order from the first deciding request's seed.
  - The threads work on fixed slices, and each level's mean is summed in hand order.
  - So the same seed gives the same values, whatever the threads do.
  - `cached` is told by the request (the first request of a key records "computed"), so a same-seed rerun in a JVM that
    still holds the table records the same flags (`MulliganValueMatchTest`).
- **Training data for these states (until 2026-12-13; the table now values MULLIGAN requests after the bottom cards):** the states valued were the BOTTOM_CARDS requests of the self-play data. They are
  value rows like every decision row, never policy targets. gen1's self-play (league-e11-selfplay/gen1, 534 games)
  holds:

  | Mulligans taken | BOTTOM_CARDS (7 cards) | MULLIGAN requests |
  | --- | ---: | ---: |
  | 0 | – | 1,068 (7 cards) |
  | 1 | 146 | 146 (6 cards) |
  | 2 | 12 | 12 (5 cards) |
  | 3 | 3 | 3 (4 cards) |

  The deeper levels rest on very few rows.

## Exploration mulligans (2026-12-08 user decision, protocol 44)

User: "모험적으로 멀리건 시키긴 해야겠다잉 10%ㄱㄱ". The table alone almost never mulligans, so self-play would never see
the states after a mulligan.

- **Switch:** `-Dmagicdosa.pregame.exploreMulligan=<p>`, default 0. The league sets 0.10 on self-play runs only
  (`selfplay.explore_mulligan`, docs/league.md). It is never set on the holdout, gates, promotion, benchmark or
  acceptance.
- **The draw:** at each MULLIGAN independently, with probability p, the seat takes the mulligan whatever the values.
  - The draw comes from the decision seed (`PregameValue.explore`), so the same seed gives the same choice.
  - Not at four cards.
  - Both seats in self-play.
  - The bottom cards after it are chosen by the value head as always.
- **Record:** `MulliganValues.explored` and shard schema 15 column `mull_explored` (1 on the explored decision's row).
- **Training:**
  - The explored row is not a value target (`shards.value_target_rows`, `explored_rows`): its result follows a forced
    action.
  - It is not a policy target either; MULLIGAN rows never are.
  - The rows after it (BOTTOM_CARDS, the next MULLIGAN, the game) are value rows as usual.
- **Metrics:** `pregame_metrics.play` counts explored mulligans apart (`explored_mulligans`) and leaves them out of the
  module's mulligan share.
- **Expected rows per 1,000 self-play games (2,000 seat-games), with the table itself never mulliganing:**

  | Mulligans taken | Seat-games | BOTTOM_CARDS rows (one per bottomed card) | Explored MULLIGAN rows (no value target) |
  | --- | ---: | ---: | ---: |
  | 1 | 200 | 200 | 200 (at 7 cards) |
  | 2 | 20 | 40 | 20 (at 6 cards) |
  | 3 | 2 | 6 | 2 (at 5 cards) |

  - With the table's own mulligan share q, the one-mulligan count is 2,000 × (q + 0.1 (1 − q)).
  - gen1 (the old module, 534 games) had 146 such decisions, about 273 per 1,000 games.

## Records

- Protocol 43 adds `Diagnostics.mulligan` (`MulliganValues`) on the MULLIGAN's steps: keep, v6, v5, v4, hands6, hands5,
  hands4, cached, evaluations.
- Shard schema 14 adds the columns `mull_keep`, `mull_v6`, `mull_v5`, `mull_v4`, `mull_hands6/5/4` and `mull_cached`
  (0 no table, 1 computed, 2 reused).
- The decider stays MODEL with the search skipped as VALUE_NETWORK, so these rows are never policy targets, as before.

## Tests

- `MulliganTableTest`: the levels (each the state after m mulligans), the cache and its keys, seed determinism, and a
  landless 7 against a good 7.
- `PregameValueTest`.
- `OnnxBatchTest`: a batch against single calls, with a model from `MAGICDOSA_TEST_MODEL`.
- `MulliganValueMatchTest` (runner): a real match with the switch on, the same seed played twice.
- `PregameShadowTest`.

## Verification (2026-12-08)

Fixed hands: the pregame-search-1207 roots (113 with their logs), one fresh table per root, `MulliganTableCheck`
under perf/lock. Details: `E:/magicdosa-runs/metrics/mulligan-table-1207/REPORT.md`.

Mulligan rate of 7-card hands, by lands:

| Lands | Hands | Table, gen0-2ce3ebc | Table, gen1 (league-e11) | Value-only module (gen0) | Search 12/cand. (gen0) | Forge AI |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 | 38 | 0% | 0% | 26% | 51% | 100% |
| 1 | 38 | 0% | 0% | 13% | 28% | 100% |
| 2 | 19 | 0% | 0% | 5% | 26% | 0% |
| 3 | 18 | 0% | 0% | 10% | 45% | 0% |

- The table never takes a mulligan: every 7-card hand's keep value is above V(6). With gen0, keep ranges over
  0.28–0.71 and its mean is 0.42 for landless hands. V(6) has a mean of 0.33 and a maximum of 0.48. With gen1, the
  landless keep mean is 0.31 and the V(6) mean is 0.25.
- V(6) ≥ V(5) ≥ V(4) held at every root for both models. Means: gen0 0.331 / 0.302 / 0.266, gen1 0.247 / 0.198 /
  0.154.
- In gen1 self-play the seat won 52.2% after keeping 7 (922 seats) and 39.6% after one mulligan (134 seats). Both
  models' V(6) (0.33 and 0.25) is below that 39.6%. With 146 BOTTOM_CARDS rows at one mulligan, the network
  undervalues the after-mulligan state and does not tell a landless 7 from a good one by much.
- Time: 0.71–1.3 s per table, mean 0.80 s (gen0) and 0.83 s (gen1), 6,000 evaluations on 4 threads. A seat computes
  one or two tables per match (play, draw), plus one per sideboarded 60, so about 1–3 s per seat per match.
