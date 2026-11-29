# League (phase 4 anti-degeneration skeleton)

Coordinator directive 2026-11-28, item 4. Code: `python/magicdosa/league.py` (registry, plan, promotion, benchmark
summary, alarms, rollback), `scripts/chain/league-at.sh` (plays one generation's runs with `sprt_gate_run`),
gate kinds `promote` (SPRT) and `bench` (fixed length) in `python/magicdosa/sprt.py`. Tests: `python/tests/test_league.py`.

## Layout

`<root>` (e.g. `E:/magicdosa-runs/league`):

| file | content |
| --- | --- |
| `league.json` | settings; anything left out takes `DEFAULT_CONFIG` |
| `state.json` | champion, generations and their status, event log, seed blocks per run |
| `holdout.txt` | fixed decision set (shard paths) for policy entropy and KL |
| `generations/<name>/` | `model.pt`, `model.onnx`, `meta.json` (sha256, source paths, build, training data and seeds, parent, holdout overlap), `split.json`, `benchmark.json`, `alarms.json`, `promotion.json` |

Nothing is ever deleted. Status: `candidate`, `champion`, `retired` (beaten), `rejected`, `held` (alarm),
`rolled back`. Rejected generations stay registered; their self-play data stays in the training buffer
(`add-selfplay` records which generation played which runs, `buffer` lists the window; see "Generation loop").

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

Decided by the user on 2026-11-29. The new generation (side B) plays the champion (side A), both in Gumbel search 1×.
The run uses Bo3 match units, alternating seats and fresh seeds, played from the shared chunk queue
(`sprt_gate_run`). Matches are read in order up to the first unfinished one. A failed match is retried once and then
excluded.

The run stops by an SPRT on B's match score: H0 p = 0.45 against H1 p = 0.55, α = β = 0.05.

| outcome | what happens |
| --- | --- |
| H1 accepted (LLR ≥ 2.944) | Promote. The old champion becomes `retired`. |
| H0 accepted (LLR ≤ −2.944) | Reject. The generation's data stays in the buffer. |
| Neither by the cap (800 games) | Cap decision: promote if the match score is at least 0.50 (equal strength passes), else reject. `promotion.json` records `decided_by: cap`. |

All of these values are in `league.json` under `promotion` (`p0`, `p1`, `alpha`, `beta`, `cap_games`, `cap_score`),
layered over the `promote` gate kind in `sprt.py`. `plan` writes them to `<root>/promotion-sprt.json`. That file is
the gate kind the run stops by (`sprt_status.py` accepts a `.json` kind) and the one `promote` decides with, so the
stop and the decision always agree.

A promotion is held, not applied, when an alarm is triggered or `alarms.json` is missing. A person checks the report
and then either runs `promote --accept-alarms "<reason>"` (the reason is logged) or leaves the generation held.
The old fixed-length kind `promote45` (Wilson lower bound ≥ 45%) is removed.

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

User directive 2026-11-29, item 3. `alarms` writes `alarms.json`, and any triggered entry holds the promotion. All
thresholds are in `league.json` under `alarms`.

| alarm | condition (default) |
| --- | --- |
| Flattened policy | Mean policy entropy of a decision type on the holdout is above `entropy_flat_ratio` (0.95) × its uniform entropy. |
| Entropy change | Mean entropy of a decision type differs from the reference generation's by more than `entropy_change_ratio` (±50%), in either direction. |
| KL | KL(reference ‖ new) on the holdout, as the unweighted mean over decision types, exceeds `kl_max` (0.5 nats). |
| Behaviour, worse direction only | `① kill not closed`, `② free damage missed` or `③ land not played` rises by `behaviour_worse` (10 points) or more against the champion's same benchmark cell. |
| Behaviour, either direction | `④ pass share` moves by `behaviour_either` (10 points) or more. |
| Benchmark win rate | A cell's match score is `matchup_drop_points` (10) or more below the champion's same cell AND significant: the 95% interval of the drop (Wald, two independent proportions) lies wholly above zero. Both cells need at least `matchup_min_matches` (30) matches. |

Decision types with fewer than `min_rows` (50) holdout rows are reported but neither alarmed nor averaged into the KL.
Mean turns is reported only and never raises an alarm.

How entropy and KL are computed: the PyTorch checkpoints of the new generation and of the reference (its parent,
the champion when it was registered) run over the same fixed holdout. This is cheaper than reading logged outputs,
needs no game runs, and lets both models answer the same decisions. Logged search outputs would hold the search's
choices, not the network's, and only for the states each generation reached.

Behaviour metrics and alarms are observation only. They never feed the training signal.

## Holdout

The holdout is defined by the `holdout` entry of `league.json`. `init` freezes it in `holdout.txt` and records the
definition, including its source and seed range, in `state.json`.

- **Now:** `kind: split-test`, the first 40 shards of gen3-d's test split. This holds until the new gen0 exists.
- **Later:** `kind: runs` with `seed_range`. These are self-play runs carved from the new gen0's first self-play on
  a seed range that training never uses, fixed for the whole run.
- **Additions:** `holdout-add <root> <runs...> --seed-range ... --reason ...` appends shards only when decks or
  matchups are added. Shards already in the holdout never change.
- **Training:** finetune `--exclude <root>/holdout.txt` leaves the holdout out of every split.
- **Overlap check:** `register --split` counts how many holdout shards a generation trained on (`holdout_overlap` in
  `meta.json`).

## Generation loop

User directive 2026-11-29, item 4 (planning issue 2). These starting values live in `league.json` under `generation`.

| setting | value | read by |
| --- | --- | --- |
| `games` | 500 self-play games per generation | Nothing yet: the loop runner that plays self-play is not written. chain.sh has its own batch sizes. |
| `buffer_generations` | 4, a sliding window | `league add-selfplay <root> <generation> <runs...>` records which generation played which runs. `league buffer <root>` prints the runs of the last 4 generations that played, rejected ones included, to pass as `finetune --runs`. |
| `balance_matchups` | true | finetune `--balance-matchups`. Each epoch draws train rows evenly per matchup (shard metadata `our_deck vs opponent_deck`), without replacement where a matchup has enough rows and with replacement where it has fewer. |
| `passes_per_sample` | 4 | finetune `epochs = passes_per_sample / buffer_generations` = 1. Each sample stays in the buffer for 4 generations and is passed over once per generation, so about 4 passes in all. |
| `optimizer`, `lr`, `weight_decay` | AdamW, 1e-3, 1e-4 | finetune `--lr`, `--weight-decay`. finetune only has AdamW and refuses any other optimizer. Its OneCycle schedule uses `lr` as the peak. |
| `policy_weight`, `value_weight` | 1 : 1 | finetune `--policy-weight`, `--value-weight` |
| `promote_every_generation` | true | `league-at.sh`. Each new net plays the champion in an SPRT promotion run. |

To train with these values, run
`python -m magicdosa.finetune --league-config <root>/league.json --exclude <root>/holdout.txt --runs $(python -m magicdosa.league buffer <root>) --init <champion model.pt> --out ...`.
Options given on the command line override `league.json`.

Missing pieces:

- No loop runner yet. Nothing chains self-play (500 games by the champion), `add-selfplay`, finetune,
  ONNX export, `register` and `league-at.sh`.
- "Passes per sample" is reached through the buffer window, not counted per sample. A sample that leaves the buffer
  early, or a generation trained twice, changes the count.

## Not decided here (defaults chosen, configurable)

- Promotion cap: 800 games. Benchmark cell length: 100 games.
- Seed block: 9,000,000+.
- Win-rate significance test: a Wald interval of the difference. Mean turns carries no alarm.
- Champion-cell behaviour mixes both sides when they share a mode, because BehaviorMetrics rows are per mode, not
  per side.
