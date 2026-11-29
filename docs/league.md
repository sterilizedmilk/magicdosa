# League (phase 4 anti-degeneration skeleton)

Coordinator directive 2026-11-28, item 4. Code: `python/magicdosa/league.py` (registry, plan, promotion, benchmark
summary, alarms, rollback), `scripts/chain/league-at.sh` (plays one generation's runs with `sprt_gate_run`),
fixed-length kinds `promote45` and `bench` in `python/magicdosa/sprt.py`. Tests: `python/tests/test_league.py`.

## Layout

`<root>` (e.g. `E:/magicdosa-runs/league`):

| file | content |
| --- | --- |
| `league.json` | settings; anything left out takes `DEFAULT_CONFIG` |
| `state.json` | champion, generations and their status, event log, seed blocks per run |
| `holdout.txt` | fixed decision set (shard paths) for policy entropy and KL |
| `generations/<name>/` | `model.pt`, `model.onnx`, `meta.json` (sha256, source paths, build, training data and seeds, parent, holdout overlap), `split.json`, `benchmark.json`, `alarms.json`, `promotion.json` |

Nothing is ever deleted. Status: `candidate`, `champion`, `retired` (beaten), `rejected`, `held` (alarm),
`rolled back`. Rejected generations stay registered; their self-play data stays in the training buffer (the league
never touches the buffer).

## Loop for one generation

```
python -m magicdosa.league init <root> --holdout-from E:/magicdosa-runs/gen3/d/split.json   # once
python -m magicdosa.league register <root> gen3-d --checkpoint .../best.pt --onnx .../gen3-d.onnx --build <hash> --bootstrap
python -m magicdosa.league register <root> gen4 --checkpoint ... --onnx ... --build <hash> --data <runs.txt> --seeds "2,041,000-..." --split .../split.json
bash scripts/chain/league-at.sh <root> gen4 <frozen build hash>     # game runs: coordinator's go only
python -m magicdosa.league status <root>
python -m magicdosa.league rollback <root> [--to gen3-d] --reason "..."
```

`league-at.sh` plays the promotion run and the 12 benchmark cells, then runs `bench-summary`, `alarms` and `promote`.
Each step also runs alone.

## Promotion

New generation (side B) against the champion (side A), both in Gumbel search 1x. The run is a Bo3 match unit run
with seat alternation and fresh seeds, played from the shared chunk queue (`sprt_gate_run`, kind `promote45`).
It has a fixed length: the cap is 1000 games, about 400 matches, and there is no early SPRT stop.

- **Promote** if the Wilson 95% lower end of the match score is at least `promotion.lower_bound` (0.45) and no alarm is
  triggered. The old champion becomes `retired`.
- **Reject** if that lower end is below 0.45.
- **Held** if an alarm is triggered, or if `alarms.json` is missing. A person checks the report, then either runs
  `promote --accept-alarms "<reason>"` (the reason is logged) or leaves the generation held.

Power note: if the true match score is 50%, the lower end at about 400 matches sits near 45%. So a generation equal
in strength to the champion passes only about half the time. A clearly stronger one (55%+) almost always passes.
Raise the cap to make an equal generation pass more often.

## Fixed benchmark

Opponents and modes are fixed for every generation. Old generations (gen0 etc.) are never benchmark opponents.

| opponent (side A) | properties |
| --- | --- |
| `random` | `agentPolicyA=random` |
| `forge-ai` | `agentPolicyA=shadow-forge-ai`: plain Forge AI deciding through the shadow game (intended delegation) |
| `champion` | the champion's model, same mode as side B |

| mode (side B) | properties |
| --- | --- |
| `search` | search, Gumbel, 12 per candidate, 1x |
| `net-argmax` | `agentPolicy=network` (policy argmax) |
| `net-sample` | network, `network.temperature=1` |
| `value-greedy` | search, ucb1, 1 per candidate, widening off, tree reuse off (diag 3) |

Each cell is kind `bench`: fixed length, about 40 matches (100 games), and its verdict is not used. Fresh seeds
come from the league allocator: base 9,000,000, a block of 1000 per run, remembered in `state.json`. Run folders
are `league-runs/league-<gen>-bench-<opponent>-<mode>`. `bench-summary` writes, for each cell, the match score with
its Wilson interval, the game totals, and the `all` row of BehaviorMetrics for the side-B mode.

## Alarms

`alarms` writes `alarms.json`. Any triggered entry holds the promotion. All thresholds are in `league.json`
under `alarms`.

| alarm | default |
| --- | --- |
| Policy entropy per decision type on the holdout falls below `entropy_min_ratio` × the reference's entropy | 0.5 |
| Mean KL(reference ‖ new) per decision type on the holdout exceeds `kl_max` | 0.5 nats |
| Types with fewer holdout rows than `min_rows` are reported but never raise an alarm | 50 |
| A benchmark cell's match score is more than `matchup_drop_points` below the champion's same cell (both cells need ≥ `matchup_min_matches`) | 10 points, 30 matches |
| A BehaviorMetrics column (①–⑤) differs from the champion's same cell by more than its limit | 10 points; 3 turns for mean turns |

How entropy and KL are computed: the PyTorch checkpoints of the new generation and of the reference (its parent,
the champion when it was registered) run over the same fixed holdout. This is cheaper than reading logged outputs,
needs no game runs, and lets both models answer the same decisions. Logged search outputs would hold the search's
choices, not the network's, and only for the states each generation reached.

The holdout defaults to the first 40 shards of gen3-d's test split, frozen in `holdout.txt` at `init`.
`register --split` counts how many holdout shards a generation trained on (`holdout_overlap` in `meta.json`).
Training must leave the holdout out.

Behaviour metrics and alarms are observation only. They never feed the training signal.

## Not decided here (defaults chosen, configurable)

- Thresholds: entropy ratio 0.5, KL 0.5, behaviour 10 points / 3 turns, win-rate drop 10 points.
- Holdout: 40 shards of gen3-d's test split.
- Promotion length: 1000 games. Benchmark cell length: 100 games.
- Seed block: 9,000,000+.
- Champion-cell behaviour mixes both sides when they share a mode, because BehaviorMetrics rows are per mode, not
  per side.
