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

`league-at.sh` plays the promotion run and the 12 benchmark cells, then runs `bench-summary` and `alarms`. When a
light cell's alarm waits for a recheck, it plays the rechecks (`recheck`) and runs `bench-summary` and `alarms`
again. Then it runs `promote`. Each step also runs alone (`promote`, `bench`, `recheck`, `cycle`).

## Promotion

Decided by the user on 2026-11-29. The new generation (side B) plays the champion (side A), both in Gumbel search 1×.
The run uses Bo3 match units, alternating seats and fresh seeds, played from the shared chunk queue
(`sprt_gate_run`). Matches are read in order up to the first unfinished one. A failed match is retried once and then
excluded.

The run stops by an SPRT on B's match score: H0 p = 0.45 against H1 p = 0.55, α = β = 0.05. In self-play mode `all`
the run plays the matchup mix (user decision 2026-12-07; "Multi-deck self-play", operating decision 2), judged on the
one mixed match score; otherwise the Izzet mirror.

| outcome | what happens |
| --- | --- |
| H1 accepted (LLR ≥ 2.944) | Promote. The old champion becomes `retired`. |
| H0 accepted (LLR ≤ −2.944) | Reject. The generation's data stays in the buffer. |
| Neither by the cap (800 games) | Cap decision: promote if the match score is at least 0.50 (equal strength passes), else reject. `promotion.json` records `decided_by: cap`. |

All of these values are in `league.json` under `promotion` (`p0`, `p1`, `alpha`, `beta`, `cap_games`, `cap_score`),
layered over the `promote` gate kind in `sprt.py`. `plan` writes them to `<root>/promotion-sprt.json`. That file is
the gate kind the run stops by (`sprt_status.py` accepts a `.json` kind) and the one `promote` decides with, so the
stop and the decision always agree.

A promotion is held, not applied, when an alarm is triggered or `alarms.json` is missing.

Waivers (P18, user decision 12-03 "경보 면제"):
- Only the user waives an alarm, one named alarm at a time, in `<root>/alarm-waivers.json`, written ahead of time.
- The file is a list of `{"alarm": <name or fnmatch pattern>, "reason": ..., "from": "<generation>", "to": "<generation>"}`.
  - The range follows registration order and includes both ends; `to` may be left out for no end.
  - A generation name not registered yet is fine: an unregistered `from` covers nothing yet, an unregistered `to` leaves the end open.
  - An entry without an alarm, a reason or `from` is refused.
- **A promotion needs the win-rate and behaviour checks (2026-12-17, user decision "1세대 후속 조치"):** `promote` holds
  when the generation has no `benchmark.json`, the champion has none to compare with, or `alarms.json` says those alarms
  were not checked. Only the user's waiver named `benchmark-missing` for that generation lets it through; the applied
  waiver goes into `promotion.json` like any other.
- `promote` (and the loop's promote step) applies only the waivers that cover a triggered alarm's name for that
  generation. Each applied waiver goes into `promotion.json` under `alarms_waived`, with its reason. Any other alarm
  still holds, and the held reason lists each alarm with its `[name]`.
- Alarm names (`league.alarm_name`):
  - policy alarms: `policy-flat:<type>`, `policy-fit-share:<type>`, `policy-fit-change:<type>`, `policy-kl`
    (an alarm raised on one holdout part gets `@<label>` appended);
  - benchmark alarms: `health:<cell>`, `bench-score:<cell>`, `behaviour:<cell>:<column>`.
- A missing `alarms.json` and pending benchmark rechecks are never waived.
- `--accept-alarms` (waive all) is removed and refuses.
The old fixed-length kind `promote45` (Wilson lower bound ≥ 45%) is removed.

## Run acceptance

Direction A5, 2026-11-29. A run counts only when every `summary.txt` of its chunks (`c<first>/`), retries
(`r<match>.<try>/`) and units reports all of these (`league.run_health`, `summary_problems`):

- 0 unintended fallbacks;
- 0 constraint refusals;
- 0 engine refusals asked again;
- `RESULT PASS`.

Units moved aside after a crash are not part of the run.

| run | when it does not count |
| --- | --- |
| promotion | `promote` holds the verdict, whichever way it went. `promote --accept-health "<reason>"` uses it anyway, and the reason is logged. `promotion.json` records `health` and `excluded_matches` (matches given up on after a retry). |
| benchmark cell | `bench-summary` records `health` and `excluded_matches` per cell; an unhealthy cell is an alarm, which holds the promotion. |
| phase-4 gate | `league gate-summary <root> <gen>` writes `gates.json`. A gate is PASS or FAIL by its kind's verdict only when its run is accepted, else `held`. |
| self-play, holdout | the loop step stops (held). `loop run --accept-selfplay "<reason>"` accepts it, and the reason goes into the loop state. |

## Fixed benchmark

Opponents and modes are fixed for every generation. Old generations (gen0 etc.) are never benchmark opponents.

| opponent (side A) | properties |
| --- | --- |
| `random` | `agentPolicyA=random` |
| `forge-ai` | `agentPolicyA=forge-ai`: plain Forge AI, no agent-core (before 2026-11-29: the shadow game's Forge AI) |
| `champion` | the champion's model, same mode as side B |

| mode (side B) | properties |
| --- | --- |
| `search` | search, Gumbel, 12 per candidate, 1x |
| `net-argmax` | `agentPolicy=network` (policy argmax) |
| `net-sample` | network, `network.temperature=1` |
| `value-greedy` | search, ucb1, 1 per candidate, widening off, tree reuse off (diag 3) |

Each cell is fixed length on the base kind `bench`, and its verdict is not used. Fresh seeds come from the league
allocator: base 9,000,000, a block of 1000 per run, remembered in `state.json`. Run folders are
`league-runs/league-<gen>-bench-<opponent>-<mode>`.

**Cell length** (2026-11-30 directive "preliminary gen0" item 4, evaluation cost; `league.json` `benchmark`):

| setting | default | meaning |
| --- | --- | --- |
| `light_matches` | 30 | a light cell, every generation: 30 Bo3 matches (counted in matches, not games) |
| `full_games` | 100 | a full cell: 100 games, 34-50 matches (about 40), so never below 30 matches |
| `full_every` | 3 | every 3rd generation in registration order is full, the first one included (gen0, gen3, gen6, ...) |

- `plan` writes the kinds `<root>/bench-light.json` (`bench` with `cap_matches` 30: the run stops after 30 matches,
  `cap_games` unused) and `bench-full.json` (`bench` with `cap_games` 100), and gives every cell its `length` and
  `matches` (light) or `games` (full, recheck). `sprt_status.py --max-matches` reads either cap; under a match cap
  it schedules a tenth more (33 for 30) so that excluded matches are replaced by the next seeds and the cell still
  reaches 30. The promotion SPRT runs every generation as before (cap 800 games).
- **Recheck:** when a light cell's win-rate or behaviour alarm fires, it does not hold the promotion yet.
  `alarms.json` lists the cell under `rechecks`, and `promote` answers "not decided" while any is listed. `plan`
  then adds `league-<gen>-bench-<opponent>-<mode>-recheck`: the same cell, `full_games` games, on a fresh seed
  block (a new sample, not the light cell's games extended). Once it finishes, its numbers stand for the cell
  (`effective_cell`), so its alarms hold the promotion or the alarm is gone. A recheck, once planned, stays in the
  plan. Run-health alarms never wait for a recheck.
- **Win-rate alarm on light cells:** the alarm needs `matchup_min_matches` (30) matches in both cells. A light cell
  has exactly 30 matches (user, 2026-11-30: the light cell is 30 matches, not 30 games), so both its win-rate and its
  behaviour alarms can send it to a recheck; full cells and rechecks have 34+ matches. `bench-summary` writes, for each cell, the match score with
its Wilson interval, the game totals, and the `all` row of BehaviorMetrics for the side-B mode.

## Alarms

User directive 2026-11-29, item 3. `alarms` writes `alarms.json`, and any triggered entry holds the promotion. All
thresholds are in `league.json` under `alarms`.

| alarm | condition (default) |
| --- | --- |
| Flattened policy | Mean policy entropy of a decision type on the holdout is above `entropy_flat_ratio` (0.95) × its uniform entropy. |
| Policy fit to the training target (2026-12-08) | A decision type's excess share is above `excess_share_max` (0.9): the policy's cross-entropy to its own training target is nearly as far above the target's entropy as the uniform policy's is (below). |
| Policy fit against the reference (2026-12-08) | A decision type's excess rose over the reference generation's by more than `excess_change_ratio` (50%) of the reference's excess and by more than `excess_change_min` (0.05 nats). A fall is no alarm. Only when both generations trained on the same kind of policy target. |
| KL | KL(current champion ‖ new) on the holdout (C1, 12-03: always the current champion, never the parent recorded at registration nor the generation training started from), as the unweighted mean over decision types, exceeds `kl_max` (0.5 nats). |
| Behaviour, worse direction only | `① kill not closed`, `② free damage missed` or `③ land not played` rises by `behaviour_worse` (10 points) or more against the champion's same benchmark cell. |
| Behaviour, worse direction, small but large in relative terms (2026-12-17) | `① kill not closed`, `② free damage missed` or `③ land not played` rises by `behaviour_worse_small` (3 points) or more AND is at least `behaviour_worse_ratio_small` (1.5) times the champion's same cell (a champion rate of 0 needs the 3 points only). The same 95% interval and denominator (100) conditions as the 10-point rule. ④ and ⑥-⑧ are unchanged. |
| Behaviour, either direction | `④ pass share` moves by `behaviour_either` (10 points) or more. |
| Mana waste, worse direction only (2026-11-30) | `⑥ mana burned / turn`, `⑦ colour screw` or `⑧ mana left (b)+(c)` is higher than the champion's same benchmark cell by `behaviour_worse_ratio` (10% of the champion's value) or more; a rise from 0 counts. Definitions in `docs/behavior-metrics.md`; observation only. |
| Benchmark win rate | A cell's match score is `matchup_drop_points` (10) or more below the champion's same cell AND significant: the 95% interval of the drop (Wald, two independent proportions) lies wholly above zero. Both cells need at least `matchup_min_matches` (30) matches. |

Decision types with fewer than `min_rows` (50) holdout rows are reported but neither alarmed nor averaged into the KL.

Behaviour alarms (P14, user decision 12-03 "행동 비율 경보"): each behaviour row above fires only if both of these hold:
- its magnitude rule holds: points for ①–④, 10% relative for ⑥–⑧;
- the 95% interval of the difference between the two rates lies wholly on the worse side (either side for ④). The
  interval is Wald for two independent proportions, and Poisson for ⑥'s per-turn rate.

The counts behind the rates come from the BehaviorMetrics cells:
- `k/n` in the share cells;
- ⑧'s "of N turns";
- for ⑥, burned per game × games over games × mean turns.

If either cell's denominator is under `behaviour_min_denominator` (100), or the counts are missing (an older
`benchmark.json`), the row is not judged. It is listed as "표본 부족" (insufficient sample) under
`insufficient_sample` in `alarms.json`.

Only decision types the play policy learns count: mulligan, bottom cards, play/draw and sideboard get no policy loss
(`shards.NOT_PLAY_POLICY`), so their output is left out. Only rows the policy trains on count: model-decided rows
with a completed search (`league.policy_trained_rows`).
Mean turns is reported only and never raises an alarm.

**Policy fit (user decision 2026-12-08, `metrics/diag-1208b` section 1).** The entropy alarm used to compare a
generation's policy entropy with its parent's (±50%). gen1-b raised it on all six decision types only because gen0
was trained by imitation (one Forge AI move per decision) and so was sharp: a change of training target, not a
fault. The policy is now judged against its own training target instead. On the holdout rows the policy trains on
that have a target, `league.holdout_targets` computes the completed-Q target (`finetune.completed_q_target`, the
league's `generation.q_floor`), the same target finetune trains on. Per decision type:

- `target_entropy` = mean H(target), `ce` = mean CE(target, policy), `excess` = `ce` − `target_entropy`;
- `uniform_excess` = mean log n − `target_entropy` (the uniform policy's excess: its CE is log n);
- `excess_share` = `excess` / `uniform_excess`: 0 when the policy is its target, 1 when it is as far from it as
  the uniform policy.

The share is checked only for a generation trained on the completed-Q target (`league.generation_policy_target`:
meta.json `policy_target`, else the checkpoint's: finetune records `policy_target` since 2026-12-08, an older
finetune checkpoint took its default completed-q, anything else is `imitation`). The excess is compared with the
reference only when the reference trained on the same kind of target, so gen0 (imitation) → gen1 is not compared;
`alarms.json` records both kinds in `policy_targets` and says in `notes` what was not checked. The parent's policy
entropy is reported (`entropy_ref`) but no longer alarmed; the flat check (0.95 × uniform entropy) stays.

Thresholds, from the league-e11 holdout (diag-1208b `entropy.json`):

| type | rows | H(target) | uniform excess | gen1-b excess | share | gen1 share |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 PRIORITY | 9,111 | .227 | .759 | .257 | .34 | .36 |
| 2 TARGET | 897 | .225 | .900 | .218 | .24 | .24 |
| 3 DECLARE_ATTACKERS | 997 | .169 | .673 | .155 | .23 | .25 |
| 4 DECLARE_BLOCKERS | 153 | .392 | .660 | .426 | .64 | .65 |
| 5 CHOOSE_OPTION | 465 | .156 | .537 | .277 | .52 | .52 |
| 6 CHOOSE_CARDS | 1,485 | .529 | .553 | .393 | .71 | .78 |

gen1-b's largest share is 0.71 (gen1's 0.78) and a policy as flat as uniform has 1.0 on every type, so
`excess_share_max` 0.9 does not fire on gen1-b and does fire on a uniform policy. Part of every excess is search noise
that no network can fit (diag-1208b: 0.02–0.13 nats by type), so a share near 0 is not expected. gen1-b's parent is gen0
(imitation), so its excess is not compared; against gen1, as the scale of a same-target comparison, gen1-b's excess
differs by under 10% per type (largest rise .003 nats, type 2), far under the 50% and 0.05-nat rise that
`excess_change_ratio` and `excess_change_min` need. The absolute floor keeps a tiny excess that doubles
(say .02 → .06) from firing.

How entropy and KL are computed: the PyTorch checkpoints of the new generation and of the reference (the current
champion, C1) run over the same fixed holdout. This is cheaper than reading logged outputs,
needs no game runs, and lets both models answer the same decisions. Logged search outputs would hold the search's
choices, not the network's, and only for the states each generation reached.

Behaviour metrics and alarms are observation only. They never feed the training signal.

## Holdout

The holdout is defined by the `holdout` entry of `league.json`. `init` freezes it in `holdout.txt` and records the
definition, including its source and seed range, in `state.json`.

- **Phase 4 (pre-gen0 audit B4):** `kind: runs`. After `register --bootstrap` of the new gen0, run
  `python -m magicdosa.loop holdout <root>` once. It plays a dedicated self-play run of the champion (`holdout.games`,
  100 games) on the league seed block reserved for it, 9,000,000-9,000,999 (`holdout-<champion>`, in `state.json`
  `seed_blocks`; see "Seed blocks"), into
  `<selfplay_dir>/holdout-<champion>`. That run never enters the training buffer. Its shards freeze `holdout.txt`
  and its seed range is recorded. `loop run` refuses to start a generation while `holdout.txt` has no shards
  (`loop.require_holdout`).
- **Settings:** a holdout run plays with the self-play search settings, Gumbel noise on. It is loss data from the
  training distribution, not an evaluation of strength (audit 1214 D3); only the exploration mulligans and the budget
  randomization stay off.
- **Refusal:** `init`, `holdout-add` and `loop holdout` refuse a holdout whose first shard `read_shard` cannot read
  (other encoder, vocabulary or protocol). The old default, gen3-d's test split, is encoder 5 and is no longer the
  default.
- **Protocols:** holdout shards are read at `league.holdout_protocols()`, which is `versions.PROTOCOL_VERSION` and
  `versions.COMPATIBLE_PROTOCOLS` and follows `versions.py` with no edit to `league.json`. A `holdout_protocols` list
  that an older `league.json` froze is ignored. `holdout_extra_protocols` may add older ones (default none).
- **Additions:** `holdout-add <root> <runs...> --seed-range ... --reason ... [--label <part>]` appends shards only
  when decks or matchups are added. Shards already in the holdout never change. The multi-deck holdout (2026-12-07)
  is such an addition, labelled `multideck`; the alarms then check each part on its own ("Multi-deck self-play",
  operating decision 1).
- **Training:** finetune `--exclude <root>/holdout.txt` leaves the holdout out of every split.
- **Overlap check:** `register --split` counts how many holdout shards a generation trained on (`holdout_overlap` in
  `meta.json`).

## Generation loop

User directive 2026-11-29, item 4 (planning issue 2). These starting values live in `league.json` under `generation`.

| setting | value | read by |
| --- | --- | --- |
| `games` | 500 self-play games per generation | Nothing yet: the loop runner that plays self-play is not written. chain.sh has its own batch sizes. |
| `buffer_generations` | 4, a sliding window | `league add-selfplay <root> <generation> <runs...>` records which generation played which runs (one entry = one self-play batch = one loop round). `league buffer <root>` prints the runs of the last 4 batches, whoever played them and rejected ones included, to pass as `finetune --runs`. |
| `balance_matchups` | true | finetune `--balance-matchups`. Each epoch draws train rows evenly per matchup (shard metadata `our_deck vs opponent_deck`), without replacement where a matchup has enough rows and with replacement where it has fewer. |
| `passes_per_sample` | 2 (was 4; directive 2026-11-29 "망 크기·과적합") | finetune `epochs = passes_per_sample / buffer_generations` = 0.5, fractional: each generation passes over half of its buffer, so each sample is seen about twice over its 4 generations. The value head overfits after about one pass (gen1-gen3: best epoch 1 every time). finetune evaluates such a run at 4 points and keeps the one with the lowest validation value loss. |
| `value_positions_per_game` | 32 | finetune `--value-positions-per-game`: the value loss on at most N positions per game (about 87 on average), drawn anew each pass; the policy keeps every position. Chosen on 2026-11-29 (docs/python-training.md "Value overfitting"). |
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

## Self-play exploration and cycle check

User directive 2026-11-29, item 6.

- **Exploration:** self-play explores with Gumbel noise only (`-Dmagicdosa.search.gumbelNoise=true`). There is no
  opening randomisation, and every game is pure self-play (the champion against itself). This is recorded in
  `league.json` under `selfplay` for the loop runner.
- **Exploration mulligans** (user decision 2026-12-08, "모험적으로 멀리건 시키긴 해야겠다잉 10%ㄱㄱ";
  docs/mulligan-value.md): `selfplay.explore_mulligan` (default 0.10) becomes
  `-Dmagicdosa.pregame.exploreMulligan=0.1` on self-play runs only, for both seats.
  - The holdout and every evaluation run (promotion, benchmark, gates, acceptance) never get it. `check_full_budget`
    refuses it there.
  - The property is also refused in `search.props` and `selfplay.props`, so it cannot reach the holdout through them.
  - 0 turns it off.
  - Checked on the data (2026-12-13): the self-play runs of 12-09/10 (gen1-2x, gen1-x4b3, gen1-x4b4) were launched
    by hand from a command line copied before 12-08 and played no exploration mulligan. Shards now record the
    agent-core's setting (meta `pregame_explore_mulligan`, `pregame_value_network`). The loop's collect step and
    `finetune --league-config` refuse self-play runs whose shards show another setting, or (older shards of schema
    15+) no explored mulligan in at least 60 value-network MULLIGAN rows (`pregame_metrics.explore_problems`).
    `finetune --allow-no-explore-mulligan` trains on them anyway, with a warning.
- **Playout cut** (2026-12-15, docs/search.md): the turn playout's cap and `-Dmagicdosa.search.turnPlayoutCutQuiet=true`
  go together in `search.props`, so self-play, the holdout, promotion, gates and benchmarks search the same way.
- **Random sideboarding** (audit 1214 D1; design 학습·평가 "Bo3 매치 처리와 사이드보딩": the match module starts from
  random swaps; user decision 12-14: from generation 1, "1세대부터 무작위로 사이드보딩해"): `selfplay.sideboard` (default
  `random`) becomes `-Dmagicdosa.sideboard=random` on self-play runs only, for both seats.
  - Before games 2 and 3 each agent seat draws a plan from its registered 75 (`magicdosa.agent.policy.RandomSideboard`):
    k swaps, uniform in [0, 15] (`-Dmagicdosa.sideboard.maxSwaps`), k sideboard cards and k main-deck cards chosen
    uniformly. Every game draws anew against the registered main. One-for-one swaps of a legal 75 always give a legal
    60. Seeded from the bundle's first request seed (reproducible from the match seed).
  - Recorded as the model's decision with a uniform prior and no search (`SEARCH_SKIP_REASON_NOT_AVAILABLE`), as the
    random policy records its own; no protocol change. Sideboard rows are neither policy nor value targets
    (`shards.NOT_PLAY_POLICY` / `NOT_PLAY_VALUE`).
  - agent-core's default is `none` (the main 60, the pregame rule's pass, an intended delegation as before), so the
    holdout and every evaluation run keep the main 60. `check_full_budget` refuses the property there, and it is
    refused in `search.props` and `selfplay.props`. `none` turns it off.
- **Self-play model (user 12-15):** `selfplay.model_gen` (optional, default the champion) names a registered
  generation whose model plays the self-play games, so round 2 can self-play the interim model without promoting it.
  It applies to the self-play step only: the buffer entry (`add-selfplay`), the step's `player` and the collect
  step's pregame metrics name the generation that played, and the policy-prior refusal applies to it as to a
  champion (it needs its own `prior-health.json`). Training init, holdouts, the promotion opponent and the champion
  stay as they were. An unregistered name stops the step.
- **Cycle check:** every `cycle.every` generations (3, counted in registration order), `plan` adds short matches
  of the new net (B) against the nets `cycle.back` generations earlier (2 and 3, A). Both sides play search, and
  the runs use kind `bench` (100 games).
- **Trend table:** `league cycle-summary <root> <gen>` (`league-at.sh` runs it) writes `generations/<gen>/cycle.json`
  and rebuilds `<root>/cycle-trend.md`, flagging scores at or below 50%. It is recorded only and raises no alarm.
- **Value trend table** (directive 2026-11-30, observation only): `league value-trend <root> <gen>` (the loop runs
  it in `alarms-policy`; `gen0-acceptance --summary` writes the same for gen0) writes `generations/<gen>/value.json`
  (`holdout_value`) and rebuilds `<root>/value-trend.md`: holdout value AUC / ECE / BCE overall and per bucket of
  the deciding seat's **own** turns (1-3, 4-6, 7+; not game turns; rows before its first turn count in 1-3), the
  draw rate, and the auxiliary outcome head's three-class log loss at k = 2, 4, 8 game turns when the checkpoint has
  it (`magicdosa/outcome.py`, docs/python-training.md). No alarm rule reads it yet.
- **Mulligan trend** (user decision 2026-12-07, observation only; the value network decides mulligans, bottom cards and
  play or draw, `-Dmagicdosa.pregame.valueNetwork`, docs/pregame-value.md): `league pregame-metrics <root> <gen>`
  (`magicdosa/pregame_metrics.py`) merges into `generations/<gen>/pregame.json` and rebuilds `<root>/pregame-trend.md`
  (also a "Mulligan" section of progress.md). Parts: `--start-values`, the generation's value head on the holdout's
  start positions against the results (ECE, gap per on the play / draw x hand 7 / 6 / <=5; the loop runs it in
  `alarms-policy`); `--calibration <tsv>`, agent-core `PregameCalibration` with the generation's ONNX on held-out
  Forge AI games (module vs Forge AI mulligan share per hand size, agreement; the loop runs it when league.json
  `pregame.calibration` is `{"games": <shard list>, "logs": [<log roots>], "threads": N}`); `--play <runs>`, the
  generation's own games (mulligan share per hand size and of 7-card hands by lands 0-1 / 2-5 / 6-7, win rate after
  keeping 7 vs after a mulligan; the loop runs it in `collect` on the champion's self-play). A failure of these parts
  is recorded in the generation's loop state (`observation_failures`) and never stops the loop.

## Budget randomization per deck and seat (self-play only)

User decision 2026-12-07, replacing the 11-30 start rule (docs/search.md, "Budget randomization"; protocol 29). It
does not start at gen0, and only the seat playing a deck that is on mixes in reduced budgets.

- **Switch (by hand):** `league.json` `budget_random.on` lists the decks that are on; empty by default, so every
  deck stays on the full budget. Nothing turns a deck on by itself. A first version (same day) turned a deck on
  automatically once its network alone scored >= 50% against plain Forge AI in two consecutive generations; the user
  dropped that rule on 2026-12-07. When to turn a deck on is decided later, by a criterion that is not Forge AI.
  `league.budget_on` reads the list and refuses a deck that is not in `budget_random.decks`. An old `state.json`
  `budget_random` entry is ignored. `league budget-status <root>` lists each deck's state and p / f.
- **Deck cells (reference only):** `plan` adds one run per deck in `budget_random.decks` (Izzet, Azorius, Yawgmoth,
  Rakdos) to every generation's benchmark: `league-<gen>-bench-deck-<deck>-net-argmax`, side A plain Forge AI, side B
  the new generation's network alone, both seats playing that deck (`-Dmagicdosa.mirrorDeck=<deck>`, which
  `sprt-gate.sh` turns into HeadToHead's two deck arguments; without it the Izzet mirror as before). Light size every
  generation (30 Bo3 matches, `bench-light.json`), full budget, a fresh league seed block each (recorded in the seed
  ledger by the runner). They run in the loop's `benchmark-runs` step. `bench-summary` keeps them in `benchmark.json`
  `deck_cells`, apart from `cells`: no win-rate or behaviour alarm, no recheck, no judgement and no state change
  reads them. `progress.md` ("Budget randomization per deck") shows each deck's latest finished cell as a reference
  column next to its state and p / f.
- **Ratio (p / f):** no default. A deck that is on searches on the full budget until `league.json`
  `budget_random.settings.<deck>` = `{"full_budget_p": p, "reduced_budget_fraction": f}` is set by hand after the
  deck's ratio measurement (below).
- **Per seat:** in self-play each side has its own agent-core, so `Loop.play_plan` gives a side
  `-Dmagicdosa.side<X>.magicdosa.search.fullBudgetP=p` and `...reducedBudgetFraction=f` only when that side's deck is
  on with its p / f (`league.seat_budget_props`). A side whose deck is off gets no randomization property, and its
  agent-core never records search_status 4 (`BudgetRandomizationTest.anOffSeatNeverRecordsAReducedBudget`,
  `HeadToHeadSeatsTest.budgetRandomizationReachesOnlyItsOwnSide`). The shared properties in `search.props` or
  `selfplay.props` (both seats whatever their deck) are refused.
- **Self-play is still the Izzet mirror** by default (`loop.selfplay_matchups.mode` `single`): only Izzet can
  actually randomize. Other decks can be turned on, but no self-play seat plays them until the
  multi-deck mode is turned on (below). In that mode each unit's sides get the properties of their own deck, so a
  cross-deck game randomizes only the seat whose deck is on.
- **Never elsewhere:** `plan` (promotion, benchmark and deck cells), `gate-plan` and `gen0_runs` refuse a run whose
  properties carry `search.fullBudgetP` or `search.reducedBudgetFraction` (`league.check_full_budget`: directly, for a
  side, or inside `agentJvmArgs`). The holdout run gets no seat properties: it is an evaluation set, played on the
  full budget like the gates.
- **Training:** reduced-budget rows (shard search_status 4) are value samples only (docs/python-training.md).

### Ratio measurement (once per deck, before its p / f are chosen)

The one exception to "never elsewhere": a run kind of its own that never feeds promotion, the benchmark or training.
`league ratio-plan <root> <deck> [--model <gen>]` lists the runs (tab-separated as `plan`);
`scripts/chain/budget-ratio-at.sh <root> <deck> <build>` plays them (with the coordinator's go and the perf lock
rules) and prints `league ratio-summary`.

- Search vs search in the deck's mirror, one model (the champion by default), the self-play search settings
  (`search.props`, `selfplay.props`), paired seeds, no shards. Side A always on the full budget; side B randomized at
  each candidate of `budget_random.ratio.candidates` (p .25 / f .25 and p .5 / f .25), plus one full-vs-full run.
  `budget_random.ratio.matches` Bo3 matches per run (100, a starting value), fresh seed blocks.
- `ratio-summary` writes `<root>/budget-ratio-<deck>.json` and a table: side B's match score (Wilson 95%), its drop
  from 50% and from the full-vs-full run's side B, games per core-hour (the runner summaries' process CPU, so other load
  does not move it) against the full-vs-full run with one seat randomized, and an estimate for self-play with both
  seats randomized (per-game cost t_both ~ 2 t_one - t_full).
- The user then chooses p / f and sets `budget_random.settings.<deck>`.

## Gen0 acceptance

User decision 2026-11-29, direction A3. Gen0 becomes the first champion only after it passes.

**Order**

1. `pretrain`, then export `best.pt`.
2. `league register <root> gen0 --checkpoint .../best.pt --onnx ... --bootstrap`.
3. `python -m magicdosa.loop holdout <root>`.
4. `python -m magicdosa.league gen0-acceptance <root> gen0` lists the runs, one per line in the `plan` format: dir,
   seed base, kind, prefix, label, notes, props. Play each with `sprt_gate_run`, the same way as gate-plan runs.
   - Every run is Bo3 (the counting unit is the match), with seats alternating as HeadToHead does.
   - Every run uses paired seeds (`-Dmagicdosa.pairedSeeds=true`).
   - Every run gets a fresh league seed block (`accept-<key>` in `state.json`), never used for training.
5. `python -m magicdosa.league gen0-acceptance <root> gen0 --summary` decides and writes
   `generations/gen0/gen0-acceptance.json`.

**Runs**

| run | B (gen0) | A | kind | pass |
| --- | --- | --- | --- | --- |
| `sample-vs-random` | network, T = 1 | random | `gen0-sample80`: fixed 200 games | match score >= 0.80. **Proposed** reading of "about 80% or more". |
| `search-vs-random` | search 1×, gen0 leaf | random | `gen0-above50`: fixed 100 games | Wilson 95% lower end of the match score > 0.50 ("significantly above 50%") |
| `argmax-vs-random` | network argmax | random | `bench` | reported only |
| `search-vs-forge-ai` | search 1× | plain Forge AI | `bench` | reported only (the required gen0-vs-plain-Forge-AI measurement) |
| `argmax-vs-forge-ai` | network argmax | plain Forge AI | `bench` | reported only |

A run counts only when it is accepted (see "Run acceptance"). An unhealthy run leaves the decision open.

**Holdout value floors (proposed)**

Gen0's value head on the holdout (`holdout_value`: BCE, Brier, ECE, AUC over `value_target_rows`) must have:

- AUC >= 0.74;
- ECE <= 0.10.

These floors mean "not worse than the old gen0". The summary shows the references beside the new value:

| model | AUC | ECE | BCE |
| --- | ---: | ---: | ---: |
| old gen0 (gen0-run2) | 0.741 | 0.106 | 0.615 |
| gen3-d | 0.842 | 0.042 | 0.482 |

- Sources: AUC from the gen-3 test split, ECE and BCE from `measure/gen3-holdout.json` (30,099 rows).
- Those models are encoder 5 and cannot be re-run on the new holdout, so the rows differ.
- The floors are in `league.json` `gen0_acceptance.value`.

**Decision:** `passed` is true only when both decided runs pass and the value is within the floors. It is false
when any of them fails. It stays open while a run is unfinished or unhealthy, or there is no holdout.

**Prior health** (2026-11-30 directive "preliminary gen0" item 4). The search's policy prior
(`-Dmagicdosa.search.prior=policy`, docs/search.md "Policy prior switch") is off by default. Before it is turned on
for a generation, that generation needs a passing prior-health verdict. `gen0-acceptance --summary` writes it beside
the acceptance, into `gen0-acceptance.json` (`prior_health`) and `generations/<name>/prior-health.json`. It does not
change gen0's own `passed`.

| part | what | counts |
| --- | --- | --- |
| sampling | the `sample-vs-random` run above (`gen0-sample80`, match score >= 0.80 over 200 games) | PASS on an accepted run |
| entropy | policy entropy per decision type on the generation's own search decisions in `search-vs-random` and `search-vs-forge-ai` (1x; its `shards-<name>` folders, rows with `search_status` COMPLETED; `prior_health.entropy_runs`). Not the holdout: an imitation holdout has no search rows (12-03) | flat if above `alarms.entropy_flat_ratio` (0.95) x the uniform entropy; types with `alarms.min_rows` (50)+ rows |
| argmax | the `argmax-vs-random` run | reported only |

- Gen0 has no reference generation, so only the flat check applies (no entropy-change or KL check).
- `passed` is true when the sampling run passed and at least one decision type was checked with none flat; false when
  the sampling run failed or a type is flat; otherwise open (run unfinished or unhealthy, no holdout, no type with
  enough rows).
- `loop` refuses a self-play or holdout plan whose properties turn the policy prior on (plain, a side's
  `-Dmagicdosa.side<X>.magicdosa.search.prior=policy`, or inside `agentJvmArgs`) for a champion without a passing
  verdict (`league.check_prior_props`). Turn it on through `league.json` `selfplay.props`, or for every search-mode
  side through `search.props` (below).
- **`search.props`** (2026-12-05, user decision: gen0 ships the policy prior with the 20% uniform mix): league.json
  `"search": {"props": ["-Dmagicdosa.search.prior=policy"]}` puts each property on every search-mode side as that
  side's own `-Dmagicdosa.side<X>.magicdosa.<key>` (gen0 acceptance, promotion, benchmark, cycle, gates, holdout,
  self-play); value-greedy, network, random and Forge AI sides never get them. Default none. Acceptance, promotion
  and benchmarks are not refused for it; self-play and the holdout still need the champion's prior-health verdict.
- The verdict belongs to one generation. A later champion has none until the same runs and the summary are made for
  it (`gen0-acceptance <root> <name>` lists them for any generation), except by inheritance:
- **Inheritance** (2026-12-05, user decision option a): when `promote` makes a generation champion, it inherits the
  previous champion's passing verdict only if its own alarms-policy check passed (`policy_healthy`: alarms.json has
  the policy check and no policy alarm triggered; accepted policy alarms do not count). It is written to
  `generations/<name>/prior-health.json` (`inherited_from`, the source verdict, the alarms result), to
  promotion.json (`prior_health`) and to the event log (`prior-health-inherited`, or `prior-health-not-inherited`
  with the reason). Without it, self-play with the policy prior is refused for that champion.

## Phase-4 gates

User directive 2026-11-29, item 7. `league gate-plan <root> <gen>` lists these runs. It refuses until the policy
health check has passed: an `alarms.json` that ran the holdout policy check with no entropy or KL alarm. Other
alarms do not block the attempt.

| gate | B (the generation) | A (opponent) | kind | pass |
| --- | --- | --- | --- | --- |
| (a) | net alone, policy argmax | plain Forge AI | `net45`: fixed 600 games | Wilson 95% lower end of the match score above 45% |
| (a), reported only | net sampled (T = 1), value greedy | plain Forge AI | `bench` | none |
| (b) | search 1× | Forge AI with FlatMC at Forge defaults | `win55`: SPRT H0 .50 / H1 .60, α = β = .05, cap 800 | SPRT, or the cap rule |

All gates are Bo3 with seats alternating and paired seeds. The run notes record the FlatMC settings: Forge AiProps
defaults of 5 candidates, 4 rollouts per candidate, 6 / 14 playout plays, a 450 ms decision budget and a 2000 ms
turn budget. These are wall-clock budgets, so FlatMC games are not reproducible even in reproducible mode, and the
notes should also record the worker count and machine load.

Runner support (2026-11-29, closing the three gaps found earlier):

- **Plain Forge AI side:** `-Dmagicdosa.agentPolicyA=forge-ai` (or B) makes that HeadToHead side plain Forge AI
  with no agent-core. Its seat is not an agent seat, and Forge's own AI (`ObservedAiController`) plays it, as in
  RandomGames' Forge AI seat. The benchmark's `forge-ai` opponent and gate (a) use it. The shadow game's Forge AI
  stays available as mode `shadow-forge-ai`.
- **FlatMC:** `-Dmagicdosa.flatMonteCarloA=true` (or B, for a plain side) calls
  `AiController.setFlatMonteCarloOverride(true)` on that seat's Forge AI. Our games come from `GameCreation`, which
  leaves `Game.AI_FLAT_MONTE_CARLO` false (Forge's `HostedMatch` would set it from the `MATCH_AI_FLAT_MONTE_CARLO`
  preference, default true). So until now every Forge AI in our runs played without FlatMC.
  - The settings are Forge's `FLAT_MC_*` AiProps defaults, because our lobby players carry no AI profile.
  - The runner summary records every setting (`Flat Monte Carlo Forge AI settings: ...`) and the JVM's
    `FlatMonteCarloStats`.
  - RandomGames has `-Dmagicdosa.flatMonteCarlo=true` for its seat 1.
  - The change is in `ForgeMatchRunner`. `GameCreation` is untouched.
- **Paired seeds:** `-Dmagicdosa.pairedSeeds=true` gives match m the seed base + m / 2. With HeadToHead's seat
  alternation, matches 2k and 2k+1 are the same deal from both seats. The default is unchanged (base + m). The
  summary has a `seeds:` line. Under paired seeds, `seeds.txt` from `sprt_gate_run` still says "seed base + j";
  the run notes say "paired seeds". Since 2026-11-30 (leak audit L3) only the deal is shared: each match keeps its own
  session key base + m, so the two games of a pair have different entity order salts and request seeds
  (docs/forge-adapter.md, "Seeds").
- **Seed blocks:** match m of a run has the session key `seeds.base`-block start + m, so a run must stay below
  `seeds.block` (1000) matches; `loop` refuses a self-play or holdout plan that would not. Every unit passes
  `-Dmagicdosa.seedLedger` (league.json `loop.seed_ledger`), so a run that reaches another run's seeds fails.
  League runs played by `league-at.sh` register too: `sprt_gate_run` passes the same ledger
  (`SEED_LEDGER`, default `E:/magicdosa-runs/seed-ledger.tsv`) to every chunk.
- **Reserved blocks** (2026-11-30 directive "preliminary gen0" item 4): `seeds.reserved` names blocks the allocator
  never hands out, recorded in `state.json` `reserved_seed_blocks` (and a `seeds-reserved` event) when the league is
  created. The default reserves **9,000,000-9,000,999 for the holdout run**; only `loop holdout` gets it
  (`seeds_for(run, reserved="holdout")`), and a second run asking for it is refused. Ordinary runs start at
  9,001,000 and skip any block overlapping a reserved one. A state whose holdout already had a block keeps that one
  as the reserved holdout block. The seed ledger has no row for the reservation: a ledger row of another identity
  would make the holdout run itself fail; the holdout run adds its own row when it plays.

## Progress table

User directive 2026-11-29, item 8. `python -m magicdosa.league_report <root> [--runs ...]` writes
`<root>/progress.md` and `<root>/progress.html`. Each row is one generation:

- match score against plain Forge AI (the benchmark cell `forge-ai/search`);
- net alone against plain Forge AI (gate a);
- search against FlatMC (gate b);
- Elo against each opponent, 400 log10(p / (1 − p));
- cumulative compute hours (self-play / training / evaluation);
- promoted or not.

The HTML page draws cumulative compute hours against Elo as an inline SVG.

`progress.md` also has a "Value calibration" section (audit-1214 L6, `magicdosa.value_calibration`). It covers each
generation's own rows in its evaluation runs (`league-<generation>-*`, leaf model SHA-256 prefix equal to its
`model.onnx`'s), per matchup. For each it gives:

- the ECE of the network's root value (shard `search_root_value` = `SearchRun.root_estimate`) against the game result,
  over 10 value bins weighted by rows;
- the games in which that value reached 0.9, and how many were won.

It is cached in `generations/<name>/value-calibration.json` and recomputed when the shard count changes. It is an
observation only. The behaviour metric ⑤ reads a different value, the search's `root_value`
(docs/behavior-metrics.md).

Compute time is counted from logs, not from OS accounting:

- **Self-play and evaluation (direction A8):** core-seconds per `summary.txt` (`league_report.summary_seconds`).
  - A `process cpu: <s> s` line (runner JVM and its agent-cores) is taken as it is, when the runner writes one.
  - Otherwise the `throughput: <s> s` wall time is multiplied by the games played at once. That is the concurrency the
    throughput line states (`<n> matches at a time`), or, when it says one at a time but the league's
    `loop.parallel.mode` is `threads`, the smaller of `loop.parallel.threads` and the matches in that summary.
  - In processes mode a runner plays one game at a time and its agent-cores decide in turn: about one busy core.
  - Self-play runs come from
  `add-selfplay` and count toward the next generation registered. Evaluation runs are the generation's promotion,
  benchmark, cycle and gate runs.
- **Training:** the finetune log given to `register --train-log`, taken as the last `elapsed_s` × torch threads,
  an upper bound.

## Imitation data for the new gen0

User directive 2026-11-29, item 2. The existing data, measured 2026-11-29:

- **imitation-p14:** `E:/magicdosa-runs/imitation-p14/{fin3-layer,fin4-layer}`, protocol 14, encoder 5. Encoder 5 is
  refused on main (encoder 6).
- **Each set:** 2,273 games and about 706k decisions over 16 pairings (60 Bo3 matches each, AllPairings seeds 1000+).
- **Izzet mirror:** 150 games and 24,459 rows per set. The fin3 and fin4 mirror games have identical row counts,
  so they are very likely the same deals (same seeds), not 300 different games.
- **imitation/:** `E:/magicdosa-runs/imitation` holds an older conversion of the same logs (4,546 shards).

`scripts/chain/imitation-regen.sh` is prepared but not started. It waits for the blocks-gen0 fixes (the mulligan)
and the new Forge build. It plays the real game's Forge AI, answering through our decision layer, in both seats of
the Izzet mirror (`-Dmagicdosa.agentSeats=both`, user decision 2026-11-29): 5 units × 84 matches (about 1,000
games), reproducible mode, fresh seeds 8,000,000+, one JVM per unit. `ImitationShards` then converts the logs,
with no pass-weight correction.

- **Both seats are recorded.** One shard per game holds both seats' rows. Each row carries its `seat`, and its
  value target is that seat's game result (`result` = winner == row seat), so a game gives one win and one loss
  label, never a duplicate.
- **Audit S4 rows leave the policy target.** These are records where the shadow Forge AI's chosen action was not a
  candidate, so the layer answered pass. Once the log marks them, the converter sets the shard column
  `not_teacher_choice`, and `magicdosa.imitation.imitation_targets` drops those rows from the policy target and keeps
  their value target. Shards without the column drop nothing.
- **The thread-parallel mode** waits for the patched Forge and a runner entry point that runs RandomGames units on
  threads.

## Multi-deck self-play

User decision 2026-12-07: all four decks enter self-play together, not one at a time ("그냥 네 덱 모두 한꺼번에
시작하자 다만 forge ai 상대로 우위 점하는건 확인하고"). The vs-Forge-AI check runs apart (test-runner); this section
is the loop's part. One shared network plays every deck; matchups are tracked apart and sampled in balance (design,
학습·평가 tab).

- **Switch:** `league.json` `loop.selfplay_matchups.mode`. `single` (the default) is today's behaviour: the mirror
  of `loop.deck` (Izzet), units as before. `all` plays every matchup of `selfplay_matchups.decks` (4 mirrors + 6
  cross pairs = 10). The coordinator sets `all` after the vs-Forge-AI check passes and gen0 is accepted.
- **Weights:** `selfplay_matchups.weights`, keyed `"<deck>|<deck>"` with the two decks in name order (e.g.
  `"AzoriousControl.dck|Yawgmoth.dck"`); a missing key weighs 1, so the default is equal over the 10; 0 leaves a
  matchup out of self-play, the promotion mix and the champion-cell mix (the multi-deck holdout and the 4x4 cycle
  check still play it). Keys in another order, naming a deck outside `decks`, or below 0 are refused
  (`league.matchup_config`, which promotion and the benchmark read too; defaults in `league.MATCHUPS_DEFAULT`).
- **Generation size:** `selfplay_matchups.games`, 1,000 self-play games per generation in mode `all` (417 matches,
  about 100 games per matchup); `generation.games` (500) stays the single-mode size.
- **Layout (reproducible):** `league.matchup_layout` gives each matchup its weight's share of the generation's
  ceil(games / `games_per_match`) matches, rounded by largest remainder with ties drawn from the seed. It splits a cross
  pair between its two seatings (each deck in seat 0 for half; an odd match goes to a seeded coin) and shuffles the
  groups by the seed block. Every match key of the block is used once; the same seed block gives the same layout. A
  per-match independent draw would leave counts to chance, so the allocation is a seeded quota. An extra unit for a
  short run (games below the target) draws its seated matchup by weight from the seed and its first match key
  (`league.draw_matchup`).
- **Seats and budget:** decks belong to seats in HeadToHead (deck0 is seat 0's), and side A normally alternates
  seats. Self-play adds `-Dmagicdosa.h2hFixedSeats=true`: side A sits in seat 0 in every match, so side A always
  plays deck0 and side B deck1. Each side's own budget-randomization properties then follow its deck
  (`Loop.side_budget`, `league.seat_budget_props`). Seat alternation comes from the two seatings of each cross pair.
  Tests: `HeadToHeadSeatsTest.fixedSeatsKeepEachSideOnItsDeck` and
  `test_cross_deck_units_randomize_only_the_side_whose_deck_is_on`.
- **Several matchups in one JVM:** `-Dmagicdosa.h2hSchedule=<file>` gives HeadToHead the decks of each match, one
  line `<match> <deck0> <deck1>` per absolute match number (`league.write_schedule`); every match the run plays must
  have a line. The per-match summary lines name the decks (`match <id>: <label> in seat 0 (<deck0> vs <deck1>); games
  won ...`), and there is one `matches= games=` line per seated matchup. `HeadToHeadSeatsTest.scheduleGivesEachMatchItsDecks`.
- **Parallelism:** processes mode: one unit per seated matchup (16), `parallel.workers` at a time. Threads mode
  (`selfplay_matchups.one_jvm`, on): one unit per budget setting (`u<k>-mix`, one unit while every deck is off, at most
  four) that plays its matchups through a schedule file on `threads` lanes, so lanes stay busy until the end instead
  of idling at each of 16 small units' ends. The layout is the processes-mode one, grouped by budget setting with the
  seeded order kept. `one_jvm: false` runs the 16 units one at a time as before. Throughput:
  `metrics/fourdeck-threads-<date>.md`.
- **Records:**
  - Shards already carry the matchup in their schema metadata (`our_deck`, `opponent_deck`). finetune balances
    training rows by it (`generation.balance_matchups`, on) and reports `train_rows_by_matchup`.
  - The `selfplay` step records per matchup the matches, games, the seat-0 game win rate and, in a cross pair, the
    first deck's (name order) game win rate over both seatings (`league.selfplay_matchups`, from the per-match lines;
    a draw counts in neither side's games there).
  - `progress.md` has the same per recorded self-play entry ("Self-play by matchup").
  - Holdout value metrics get `by_matchup` in `value.json` (from the deciding seat's side). `value-trend.md` shows
    a per-matchup table once a holdout has more than one matchup.

### Operating decisions (user, 2026-12-07)

These settle the six open questions the first version listed.

1. **Holdout:** when self-play switches to mode `all`, the champion of that moment plays a fixed multi-deck holdout:
   all 10 matchups (whatever their weights) × `selfplay_matchups.holdout_games` (20) games, i.e. ceil(20 / 2.4) = 9
   Bo3 matches each, cross pairs half with either deck in seat 0, on the full budget, on a seed block of its own
   (`holdout-multideck-<champion>`), into `<selfplay_dir>/holdout-multideck-<champion>`. `league holdout-add
   --label multideck` appends it to `holdout.txt` (never in the buffer: finetune excludes `holdout.txt`). The first
   `selfplay` step in mode `all` plays it by itself when it is missing (`Loop.make_multideck_holdout`; or
   `python -m magicdosa.loop holdout-decks <root>`). The Izzet holdout stays.
   Both are read: `league.holdout_parts` splits `holdout.txt` into the first holdout (`holdout`) and each labelled
   addition; once there are two parts, the policy alarms (flattened entropy, fit to the training target, KL) run on each part on
   its own and fire per part (`holdout <part>: ...`, `alarms.json` `policy_by_holdout`), and `value.json` /
   `value-trend.md` report the value head per part (`by_holdout`, "By holdout part").
2. **Promotion:** a matchup mix weighted like `selfplay_matchups.weights` (equal now). `plan` gives the promotion run a
   schedule (`<root>/schedules/<run>.txt`, written once per run, a seed block's worth of matches;
   `league.mix_schedule`): matches come in pairs on the same decks (sides alternate seats by match, so in a pair each
   side plays each deck of a cross matchup once); pair slots are a mirror at its weight and each seating of a cross
   matchup at half its weight (cross matchups half with either deck in seat 0); slots are picked by smooth weighted
   round robin with a seeded tie order, so every prefix of the run follows the weights (the SPRT may stop early;
   with equal weights each round of 20 pairs = 40 matches covers every seated matchup). SPRT 45/55, α = β = 0.05,
   cap 800 games, unchanged, on the one mixed match score. `promotion.json` adds `by_deck` (side B's score per
   "<B deck> vs <A deck>", `league.run_by_deck`), reported only.
3. **Benchmark:** the champion cells play the promotion's mix under their own cell name, `champion-mix/<mode>` (so
   they are compared only with mixed champion cells; `by_deck` per cell, reported only). No cross-deck cells are
   added. The per-deck "network alone vs Forge AI" cells stay (reference). The other cells (random, Forge AI, ...)
   stay the Izzet mirror, which keeps the existing win-rate and behaviour alarms as the Izzet-forgetting alarm. The
   full 4x4 plays only at checkpoints: in mode `all` the cycle check (every `cycle.every` generations) plays every
   deck of B against every deck of A in equal shares (cross seatings at full weight) and `cycle.json` reports each
   pair (`by_deck`).
4. **Weights:** equal. Changed only by hand in `league.json`; nothing adjusts them. A weight of 0 removes a matchup
   from self-play, the promotion mix and the champion-cell mix (e.g. Yawgmoth's, after its search re-judge, if the
   user sets it so).
5. **Generation size:** mode `all` starts at 1,000 games per generation (`selfplay_matchups.games`). The rule that
   grows it (toward 2,000) is unchanged.
6. **Threads-mode idle lanes:** one HeadToHead JVM per budget setting takes every matchup through a schedule (above);
   measured against the 16-unit layout at equal time in `metrics/fourdeck-threads-<date>.md`.

The gates' composition is unchanged. Mode `all` is not on in the live league yet; the coordinator turns it on after
the gen1 re-judge.

### Curse curriculum (self-play only, 2026-12-18)

User decisions: 2026-12-17, half of Azorius's cross matches are cursed from the second generation; 2026-12-18,
"이렇게 학습시키면서 승률 올라가면 상대한테 한장씩 더 주자". `magicdosa.curse`, switch `selfplay.curse.on` in
league.json (off by default). The full rule and the guards are in `docs/handicap-mulligan.md` ("Curse curriculum").
For the loop:

- It needs threads mode with `one_jvm`, because the curses go into the schedule files. It also needs
  `selfplay.handicap_share_max` at or above the cursed share. That share is about 15% of the matches with equal
  weights: 3 Azorius cross pairs of 10 matchups, half of them cursed. When a unit's schedule would go over the cap,
  the round stops (`StepFailed`).
- **Timing:** with the curriculum on, a unit's schedule file is written just before the unit plays, using the curse
  levels at that moment (`Loop.prepare_unit`). After each unit finishes, the cursed games are recorded and the step
  rule runs (`Loop.curse_after`), so N can go down between the units of a round (`selfplay_matchups.units`; 4 in e12).
  A replayed unit keeps its schedule file, so the same seeds get the same curses. A resumed loop first records the
  units that had already finished.
- Self-play agent JVMs get `-Dmagicdosa.handicapMulligan=true` only in such a run (`unit_job`). Training gets
  `finetune --handicap-train`, which puts the cursed games in the train split only. The export step's example shard
  is one without a handicap.
- **Records:**
  - Levels, games and steps are kept in state.json `curse`.
  - League events `curse-start` (an opponent's first level) and `curse-step`.
  - `<root>/curse.md` is rewritten after every unit.
  - The same table appears in `progress.md` ("Curse curriculum").
  - The selfplay step's `curse` holds the levels at its end.
- **Never in evaluation:** the multi-deck holdout (`multi_deck(holdout=True)` refuses the curriculum), the promotion
  and champion-cell mixes (`league.mix_props`) and the gates never call it. `league.check_full_budget` still refuses
  the agent switch there.

## Generation loop runner

`python -m magicdosa.loop run <root> [--gen NAME] [--dry-run] [--until STEP]` runs one generation end to end.
`python -m magicdosa.loop status <root>` lists each generation and its next step.

A long run reads frozen code, not the moving checkout: the Java classes from `freeze-build.sh`, the Python package,
chain scripts and encoder resources from `scripts/chain/freeze-code.sh <commit> <dest>`. The latter refuses an
archive that lacks a file the run reads (`sprt_status.py` among them, which `league.py` loads through `chain_dir`).

The steps run in this order:

Before any step (and before `loop holdout`) the loop checks that this Python package and the frozen build speak the same protocol: `versions.PROTOCOL_VERSION` against the build's `Versions.PROTOCOL`, read from `<chain_dir>/builds/<build>/protocol/target/classes/magicdosa/protocol/Versions.class` without a JVM. It refuses on a mismatch or a missing build (audit-python N1).

1. `selfplay`: the champion against itself in HeadToHead, search 1× on both sides with the champion's model
   (the mirror of `loop.deck`, or every matchup with `selfplay_matchups.mode` `all`: "Multi-deck self-play").
   It uses `selfplay.props` (Gumbel noise on). The search horizon and the combat leaf are agent-core defaults
   (direction A1), not self-play properties: self-play, promotion, benchmark and gates must search alike. The run is
   `generation.games` games, sized as ceil(games / `loop.games_per_match`) matches, on a fresh league seed block.
   If the games fall short of the target, one more unit is added.
1a. `search-health` (user decision 12-03 item 5): `magicdosa/search_health.py` reads the self-play shards.
   - Metrics, over the model's decisions:
     - depth-1 share and mean depth, from the shard schema 9 columns `search_depth_max` and `search_depth_mean`;
       before schema 9 (the depth columns come with the gumbel-node-key fix) they are reported as "not measured"
       in the table, the loop log and the loop state (`not_measured`), never a silent pass;
     - nodes per searched decision, and nodes per depth level;
     - the rates of search failed, shadow stopped and recovery failed, over search attempts;
     - skips by reason, over the model's decisions.
   - Each generation's measurement goes into league state `search_health`, and the progress report has a "Search
     health" table.
   - The first measurement, on the fixed build, becomes `search_health_baseline`.
   - Baseline alarms (`league.json` `search_health`): the depth-1 share is more than 10 points above the baseline,
     or the search-failed or recovery-failed rate is above 2× its baseline value and above `rate_floor` (0.1%). The
     `rate_floor` keeps a baseline of 0 from turning one occurrence into an alarm.
   - Shadow stops (user decision 12-04; this rule overrides C6's 2× baseline rule for shadow stops and errors):
     - Every stop is listed one by one in the report ("Shadow stops" under "Search health") and in league state:
       game, seat, first decision, decisions skipped, and the shard's `shadow_error` line from agent-core's full
       shadow-error logging. The full stack is in the unit's agent-core log (`shadow error game=<game>`).
     - Each stop stays an open defect until its cause is on the known-cause list, `<league root>/shadow-stop-causes.tsv`.
       - The list sits next to the league state and the shadow fix session keeps it.
       - Format: one `match<TAB>cause` per line, with `#` for comments.
       - `league shadow-cause <root> --match <part of the error line> --cause <text>` appends a line.
       - A stop whose line contains a listed `match` counts as known from the next measurement on. Any other stop
         is unknown.
     - The report also counts the games stopped per cause.
     - The loop stops only if the open (unknown-cause) stops exceed `shadow_unknown_share` (1%) of the generation's
       games, or if one cause repeats in `shadow_same_cause_games` (3) or more games, known or not. A cause is the
       error line with numbers blanked; stops without a line (older builds) share no cause.
     - This rule needs no baseline, so it applies to the baseline generation too.
     - The rows after a stop stay skipped searches (SHADOW_STOPPED) and are left out of the policy targets, as
       before.
   - An alarm stops the loop until a person reruns it with `--accept-search-health <cause>`; the cause is recorded
     in the loop state.
   - These alarms are the phase-4 per-stage limit on skipped searches (the 폴백 검증 rule), measured against the
     first fixed-build measurement. They are not league alarms that hold a promotion: they stop the loop (C6,
     12-03). Skipped searches are still not a reason to void an evaluation.
   - The stopped generation's self-play stays out of the buffer until the cause is known (C6). It is not collected
     and is listed in league state `held_selfplay`. `--accept-search-health <cause>` moves it to
     `released_selfplay` with the cause, and the loop collects it.
   - The baseline is measured again only after a user-approved merge that changes the search, the shadow, entity
     IDs or the protocol (C6). `league search-health-rebaseline <root> --reason "<merge>"` moves the current
     baseline to `search_health_baselines` (history), and the first self-play measurement after it becomes the
     baseline.
2. `collect`: `add-selfplay` under the champion.
2a. `input-coverage` (since 2026-11-29): agent-core's `InputCoverage` on the self-play logs, written to
   `<train dir>/input-coverage.txt`; the state records how many request fields reach no network input without an
   expected reason (`unread_unexpected`, a review item, not a stop; docs/encoder.md "Input coverage").
3. `train`: finetune `--league-config` (it reads the `generation` keys, e.g. `passes_per_sample`) with
   `--exclude holdout.txt`, over `league buffer` (the last 4 self-play batches), starting from `league.train_start`
   (user decision 12-03 item 4, carry-on training).
   - Training starts from the latest candidate rejected by its promotion SPRT (H0 accepted or the cap decision),
     so a rejected candidate's training is carried on. Otherwise it starts from the champion's `model.pt`.
   - After 3 rejections in a row (3, 6, ...) training resets to the champion (C2, 12-03).
     - Only promotion SPRT rejections count, read from the league events.
     - A `held` generation (an alarm or an unhealthy run, waiting for a person) neither counts nor becomes a
       start.
     - A promotion or a rollback resets the count to 0 and the start to the new champion.
   - Self-play uses the champion (or `selfplay.model_gen` when set).
   - The start is fixed in the loop state at `train` and passed to `register --train-start`. It is recorded in
     `meta.json` and in the generation's state entry, and `promotion.json` records it as `train_start`
     (`{"generation", "model"}`).
4. `export`: ONNX of `best.pt`.
5. `register`.
6. `alarms-policy`: entropy, fit to the training target and KL on the holdout.
7. `promotion-run`: `league-at.sh promote` with `NO_DECIDE=1`. `league-at.sh` runs under Git Bash: `loop.bash` when set (a path, or a name on PATH), else Git for Windows' `bash.exe` (its usual install paths, then next to `git`). WSL's System32 bash is refused because it cannot read the Windows paths (12-03 gen1: exit 127; audit-python P17). With no usable bash the step stops with an error that names what was tried.
8. `benchmark-runs`: `league-at.sh bench`.
9. `bench-summary`.
10. `alarms`: now with behaviour and win rate against the champion's benchmark.
10a. `bench-recheck`: when `alarms.json` lists `rechecks` (light cells with alarms), `league-at.sh recheck`, then
   `bench-summary` and `alarms` again; skipped otherwise.
11. `promote`: the SPRT verdict and alarms give promoted, rejected or held.
12. `cycle`: when due, `league-at.sh cycle` and `cycle-summary`.
13. `report`: `league_report`.

The behaviour alarms need the new generation's benchmark. So the alarms run twice, once before any game and once
after the benchmark, and the promotion decision comes after the benchmark, though its SPRT run comes first.

How it resumes and stops:

- **State:** each step is recorded in `<root>/loop/<gen>/state.json`. A rerun with `--gen <gen>` resumes it at its
  first unfinished step. Without `--gen` an unfinished generation is refused, not picked up: it may have been stopped
  with `--until` on purpose.
- **Inside a step:** self-play units with a `summary.txt` and league runs with `GATE-DONE` are kept. A unit without
  a summary is moved out of the run to `<gen>.crashed/<unit>.<n>` (the first free n) and played again, up to 3
  tries. Training never reads `*.crashed*`, `*.unfinished*` or `repro` folders (`finetune.not_training_data`):
  their complete games are replayed on the same seeds.
- **Failure:** a failed step stops the loop with exit 1 and its log under `<root>/loop/<gen>/logs/`. Fix the cause
  and rerun.
- **Stop:** `<root>/STOP` halts the loop at the next step boundary. `league-at.sh` also stops starting chunks.
- **Dry run:** `--dry-run` prints every command and writes nothing.

Settings live in `league.json` under `loop` (`magicdosa.loop.DEFAULT_LOOP`): the frozen `build` hash, paths, Java,
heaps and training threads. `parallel` picks the mode:

- `processes` (today): `workers` runner JVMs for self-play, and `SPRT_WORKERS` chunk JVMs for league runs.
- `threads`: one runner JVM with `-Dmagicdosa.h2hThreads=<threads>` for self-play, and `LEAGUE_THREADS` for
  `league-at.sh`, which plays chunks of that many matches on threads. This needs the Forge 2.0.17 branch.

Still manual:

- Freeze a build and set `loop.build`.
- Bootstrap the first champion (the new gen0, from imitation data, `pretrain` at the default 128x3: d_model 128,
  3 layers, FF 256; user decision 2026-11-29), with `register --bootstrap`.
- Play the holdout once after the bootstrap: `python -m magicdosa.loop holdout <root>`.
- Review held generations (the user's per-alarm waivers in `alarm-waivers.json`, then `promote` again) and roll back (`rollback`).
- Run the phase-4 gates (`gate-plan`, played by hand or by a script).
- Repeat the loop for each generation: one `run` call is one generation, so a scheduler or the chain calls it again.

## Not decided here (defaults chosen, configurable)

- Promotion cap: 800 games. Benchmark cell length: 30 matches (light), 100 games (about 40 matches) every 3rd generation and for
  rechecks.
- Seed block: 9,000,000+ (9,000,000-9,000,999 reserved for the holdout run).
- Win-rate significance test: a Wald interval of the difference. Mean turns carries no alarm.
- Champion-cell behaviour mixes both sides when they share a mode, because BehaviorMetrics rows are per mode, not
  per side.
- BehaviorMetrics reports a `value-greedy` seat as its own mode since 2026-11-30 (before, it counted as `search`), so
  a `value-greedy` cell reads the `all|value-greedy` row (`MODE_ROW`) and no longer mixes with a search side.

## Comparing training arms (gen1 comparison, 2026-12-16)

`python -m magicdosa.arm_compare` scores trained arms on one test split by a rule fixed before any result
(`league-e12-train/gen1-compare/PLAN.md`):

- Number: per matchup (our deck vs opponent deck) the mean policy cross-entropy against the completed-Q search target
  plus the mean value BCE against the real results, then the equal-weight mean over matchups. Lower is better.
- Noise: bootstrap over matches (2,000 draws, paired between arms). An arm replaces the reference only if the 95%
  interval of its difference from the reference is wholly below zero; of several, the lowest; none: the reference.
  Arms outside `--choose` (like A5) are scored, never chosen.
- Guard: if the chosen arm has a deck whose own average is worse than the reference's with the interval wholly above
  zero, the verdict is "ask the user".
- Output: `arm-compare.md` and `.json` (per arm and per deck differences with intervals). Run it with 2 threads.
