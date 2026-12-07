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

The value of taking a mulligan depends on:
- the seat's own current 60,
- the opponent's deck as the seat knows it,
- play or draw,
- the mulligans taken.

It does not depend on the hand thrown away. So the table is computed backwards. Every hand is dealt from the seat's own 60
(no hidden information), and every start position is valued by the value head after its best bottom cards:

| Level | Meaning | Hands | Bottom combinations | Per-hand value |
| --- | --- | --- | --- | --- |
| V(4) | a mulligan to four | 500 (`magicdosa.pregame.hands4`) | 35 | the best combination; the seat must keep at four |
| V(5) | to five | 500 (`hands5`) | 21 | max(best keep, V(4)) |
| V(6) | to six | 2,000 (`hands6`) | 7 | max(best keep, V(5)) |

- Each level's value is the mean over its hands.
- A MULLIGAN with m mulligans taken compares the hand's keep value with V(6 − m). At four cards the seat keeps.
- **Going below four is not valued:** the seat must keep at four. It would be cheap to add, but four is already a rare,
  almost always lost start, and the user asked for three levels.
- **Cost:** 500 × 35 + 500 × 21 + 2,000 × 7 = 42,000 value-head evaluations per table.
- **Batching:** the start positions are valued in batches of 32 (`magicdosa.pregame.batch`, `Evaluator.evaluateBatch`:
  one padded ONNX batch) on 4 threads (`magicdosa.pregame.threads`).
- **Cache:** a table is computed once per seat and key, and reused by the match's later games.
  - The key holds the match ID, the seat, the own 60, the opponent's registered deck with its known current 60 and the
    cards seen in earlier games, play or draw, and the model file with its sha256.
  - Sideboarding or the other starting seat makes another key, so the table is computed again: at most once for play and
    once for draw per seat and match, plus a sideboarded 60.
  - The cache keeps the last 256 tables per JVM.
- **Determinism:**
  - The hands' seeds are drawn in a fixed order from the first deciding request's seed.
  - The threads work on fixed slices, and each level's mean is summed in hand order.
  - So the same seed gives the same values, whatever the threads do.
  - `cached` is told by the request (the first request of a key records "computed"), so a same-seed rerun in a JVM that
    still holds the table records the same flags (`MulliganValueMatchTest`).
- **Not modeled:** the other seat's mulligans. Its hand stays hidden and the start positions keep its state as the
  request shows it.

## Records

- Protocol 43 adds `Diagnostics.mulligan` (`MulliganValues`) on the MULLIGAN's steps: keep, v6, v5, v4, hands6, hands5,
  hands4, cached, evaluations.
- Shard schema 14 adds the columns `mull_keep`, `mull_v6`, `mull_v5`, `mull_v4`, `mull_hands6/5/4` and `mull_cached`
  (0 no table, 1 computed, 2 reused).
- The decider stays MODEL with the search skipped as VALUE_NETWORK, so these rows are never policy targets, as before.

## Tests

- `MulliganTableTest`: the recursion, the cache and its keys, seed determinism, and a landless 7 against a good 7.
- `PregameValueTest`.
- `OnnxBatchTest`: a batch against single calls, with a model from `MAGICDOSA_TEST_MODEL`.
- `MulliganValueMatchTest` (runner): a real match with the switch on, the same seed played twice.
- `PregameShadowTest`.

## Verification

See `E:/magicdosa-runs/metrics/mulligan-table-1207/REPORT.md`.
