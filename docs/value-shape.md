# Value shape across deals (recording only)

2026-12-14 user decision "측정에는 넣자" (via the coordinator): every searched root records how the per-deal simulation
values of the root seat are spread, so a decisive position ("if this resolves I win, if it is stopped I lose") can be
told apart from an even grind with the same mean, and hidden-information uncertainty can later be separated from model
uncertainty. **No search decision reads it**: it is collected after each simulation's backup, draws no random numbers,
and only goes to the log and the shards. Same protocol bump as match value (protocol 51), same shard bump as the
opponent heads (shard schema 19).

## What is counted

One value per simulation of *this* search that was backed up: the value `v` the simulation returned, in the root seat's
view and in the search's leaf units (P(win the game), or the match value with `magicdosa.search.leafValue=match`,
`docs/match-value.md`). Each simulation plays in its own deal (determinization of the hidden cards; with common deals the
i-th simulation of every arm in a halving round shares one). Failed, mismatched and undeterminized simulations are not
counted. Visits carried or inherited from an earlier tree are not counted (their per-deal values are gone), so
`count` can be below the root's visits.

Statistics (`DealValues`):

| field | meaning |
| --- | --- |
| `count` | simulations counted |
| `mean` | mean of `v` |
| `variance` | population variance of `v` (divided by `count`; 0 for one value) |
| `below_half` | share of values `< 0.5` |
| `above_half` | share of values `> 0.5` (exactly 0.5 is in neither) |
| `extreme` | share of values `<= 0.15` or `>= 0.85` |

`extreme` is the bimodality measure. Sarle's coefficient was not taken: it needs skewness and kurtosis, which are noisy at
12 simulations per candidate and undefined at zero variance; the share near 0 or 1 is defined for any count and reads
directly ("in 70% of the deals the position is decided"). A decisive position shows a high `extreme` with both
`below_half` and `above_half` well above 0; a grind shows a low `extreme` and a small `variance` at the same `mean`.

The same statistics are kept per root arm, over the simulations whose root step went to that arm (a member of an
identical-candidate arm reports its arm's). The tree below the root also varies between simulations, so an arm's
variance is the spread over deals *and* continuations, as the search saw it.

## Where it is recorded

- `SearchRun.deal_values` (protocol 51): the root's statistics over all counted simulations.
- `CandidateStats.deal_values` (protocol 51): per candidate of the decision's first (root) step; unset on later steps of
  a multi-select and where the arm counted nothing.
- Shards (schema 19): `search_deals_n` (int), `search_deals_mean`, `search_deals_var`, `search_deals_below`,
  `search_deals_above`, `search_deals_extreme` (float; 0 / NaN without search), and per candidate, parallel to
  `cand_visits`: `cand_deals_n` (int list), `cand_deals_mean`, `cand_deals_var` (float lists; 0 / NaN where not recorded).
  Older shards read 0 and NaN.

## Checks

- `ValueShapeTest`: a toy search (Gumbel and UCB1) with known per-deal values gives the expected root and per-arm
  statistics (a decisive arm all extreme, a grind arm at zero variance).
- Determinism harness and rule-① SearchReplay: identical answers (the recording does not touch the search).
