# Search cost records (protocol 56, shard schema 21)

Both numbers are provisional: 54 and 55 are taken by unmerged branches, and the coordinator renumbers by merge order.

2026-12-17 user request: "예산은 실제로 얼마나 썼는지 측정 및 통계가 필요하겠다 / 시간 측정은 불완전하잖아".

Before protocol 56 a search recorded what it was asked to spend (`SearchRun.budget`) and the simulations it started,
nodes, mean tree depth and deals, but not what the simulations did after leaving the tree, nor time. Time per game was
process CPU over finished games, which mixes in games still running.

## What is recorded

Each searched decision's first step carries `Diagnostics.search_cost` (`SearchCost`). It is recording only: no
decision, target or training signal reads it. It lives outside `SearchRun` because `SearchRun` is reproducible from the
seed and the CPU time is not.

| field | shard column | meaning |
| --- | --- | --- |
| `tree_decisions` | `search_tree_decisions` | tree steps over the backed-up simulations, the root's steps included (sum of the walks' depths: `simulations x depth_mean`) |
| `playout_decisions` | `search_playout_decisions` | requests a fast policy answered after a simulation left the tree: turn playout, combat playout and leaf playout, whether the policy head, random or Forge AI answered |
| `leaf_evaluations` | `search_leaf_evaluations` | simulations whose end the leaf network valued |
| `network_runs` | `search_network_runs` | network evaluations computed (cache misses) for every caller: root and tree priors, leaves, the playout policy, replay before the root. 0 with `magicdosa.search.netCache=off` |
| `network_calls` | `search_network_calls` | network evaluations asked for, cache hits included |
| `cpu_ms` | `search_cpu_ms` | CPU time of the search thread over the search (`ThreadMXBean.getCurrentThreadCpuTime`). The copies' Forge loops run on that thread. Forge AI decisions that Forge runs on its own threads are not included |

Shard columns are int64 (`search_cpu_ms` float32). Rows other than a search's first step, and older shards, hold -1
(NaN for the CPU time). `magicdosa.shards.read_shard` fills the columns for older shards.

A search that failed (`search failed: ...`) records no cost.

## Statistics

`python -m magicdosa.budget_stats label=<shard dir>[@<h2h schedule>] ... [--by run,side,matchup] [--json out.json]`

It groups by run, side (`shards-x1-A` / `-B`, HeadToHead's sides) and matchup (from the schedule: `match deck0 deck1`,
deck0 in seat 0, the row's seat picks its own deck). It reports per seat-game (one side's searches in one game) and
per search (p50/p90/max). Older shards report tree decisions as backed-up simulations x `search_depth_mean`, and
"n/a" for what they did not record.

Compare the same matchup across settings: game length and the number of searched decisions differ by deck. In the
12-17 capcheck, the uncapped side searched more decisions per game than the capped side in the same games.
