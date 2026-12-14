# Speed regression bench (2026-12-01)

A standing measurement of search speed per build (decision record 12-01, "처리 성능 개선 방향" ③). It searches the
same frozen root set with the same fixed leaf model on every build and records the time per decision and per
simulation, CPU, copy and observation cost in `E:/magicdosa-runs/perf/speed-regress.tsv`. A build 10% or more slower
than the baseline row on any headline number is reported, and the cause is found at that step. Measurement only:
nothing goes to training or the league.

## Pieces

| Piece | Where |
| --- | --- |
| Root set `roots-v1` (until 12-02; protocol 29, does not replay on 31) | `E:/magicdosa-runs/perf/roots-v1/`: two logs of the 12-01 throughput correctness run (`rp-1-g1`, `rp-2-g1`: Izzet mirror, gen0 self-play settings, reproducible mode, e89ecbf, protocol 29); seat 0's 153 decisions. `SHA256SUMS` is checked before each run |
| Root set `roots-v2` (12-02; protocol 31, does not replay on 32) | `E:/magicdosa-runs/perf/roots-v2/`: the first games of two Izzet mirror matches recorded by `record-roots.sh` on b80bb11 (protocol 31, encoder 9, reproducible, gen0 search settings, leaf `g1k-off-e9-v7`, seeds 6461000..); seat 0's 76 decisions, 68 searched (2436 simulations, about 30 s). Baseline: the b80bb11 row of 12-02 18:55. A first recording on cee4ffb is kept as `roots-v2-cee4ffb` |
| Root set `roots-v3` (default since 12-03) | `E:/magicdosa-runs/perf/roots-v3/`: the first games of two Izzet mirror matches recorded by `record-roots.sh` on 0a59126 (protocol 32, encoder 10, reproducible, gen0 search settings, leaf `g1k-off-e10-v7`, seeds 6470000..); seat 0's 106 decisions, 90 searched (3684 simulations, about 50 s). Baseline: the 0a59126 row of 12-03 01:27; a second run gave the same search digest (eb66b2aef409) |
| Leaf model | g1k-off (pre-gen0 imitation, encoder 8, 128x3), fixed. `perf/leaf/g1k-off-e<encoder>-v<vocab>.onnx` per encoder and vocabulary version (the build's `AgentCore.ENCODER_VERSION` read with javap), all the same weights. From model 5 (protocol 51, `docs/match-value.md`) the build refuses a model-4 file, so a model-5 build picks `g1k-off-e<encoder>-v<vocab>-m<model>.onnx` (`AgentCore.MODEL_VERSION` read with javap; the same weights with model-5 metadata, outputs bit-identical to the model-4 file on `encoder13-start/sample-e13.arrow`) |
| Bench | `scripts/perf/speed-regress.sh [--wait] [--quiet <hours>] [--baseline] [--note t] <classes root> <label>` |
| Row and comparison | `scripts/perf/speed_regress.py` (any python 3; `--compare <tsv>` repeats the last comparison) |
| Leaf for a new vocabulary | `scripts/perf/bench_leaf.py` (training venv) |
| Hook | `scripts/chain/freeze-build.sh` queues the bench on each frozen build (`SPEED_REGRESS=0` skips) |

## What a run does

`SearchReplay 12 1 0 roots-v1/*.pb.gz` (agent-core test sources) with `-Dfollow=true`: the shadow follows each root
log, searches seat 0's every decision, then plays the recorded answer, so every build searches the same 153 roots
whatever it answers. Fixed settings:
- Gumbel x1, 12 per candidate.
- Gumbel noise off, no budget randomization.
- Reproducible mode, the bench leaf, `-Xmx2g`, 2 GC threads, one JVM.

The 12-01 directive asked for the gen0 setup; noise and budget randomization are left out on purpose. Both are random
per search, and the bench compares the same searches across builds. The budget randomization's effect on cost is a
mix of full and quarter budgets, already measured in `metrics/selfplay-throughput-1201.md`.

The run takes the machine lock (`E:/magicdosa-runs/perf/lock`, `perf/LOCK-RULES.md`) itself, also when the
freeze-build hook starts it: it loops on the atomic `mkdir` (never "check, then start"), writes `owner.txt` ("timed:
speed-regress <label>", who started it, the expected end) and removes the lock at the end. With `--wait` it waits for a
held lock; without it, it exits 3. A run takes about 1.5 minutes with the JVM start (67 s of search, measured on the first rows; see the
first rows).

## Columns (lower is better for the times)

| Column | What |
| --- | --- |
| `ms_per_decision` | `search.decision` wall time per search (headline) |
| `ms_per_sim` | the same divided by simulations: copy, play and evaluation, all in (headline) |
| `play_ms_per_sim` | `search.simulation` (the walk and the rollout) per simulation |
| `thread_cpu_ms_per_sim`, `process_cpu_ms_per_sim` | CPU from the search debug lines, summed over searches, per simulation. Process CPU adds Forge AI's evaluation threads, GC and JIT (headline, both) |
| `copy_ms_per_sim` | `search.copy` (the determinized copy) per simulation (headline) |
| `leaf_ms_per_sim` | network leaf and boundary values per simulation |
| `observation_ms`, `observations_per_sim` | time per observation build (`ForgeGameSession.observation`, all sessions, `-Dmagicdosa.timing=true`) and builds per simulation (headline). Builds before this bench have no counter: blank |
| `search_digest` | hash of every search's printed result (visits, root value, answer) without times and seeds. Equal digests: the build computes the same searches. A different digest means the build changed what is searched, so its times measure other work. Look at the change before calling it slower |
| `failure_rate` | search health (2026-12-03 decision B): simulations not backed up (no sample, root mismatch, failure) / simulations started |
| `node_per_sim_share` | search health: share of searches where every backed-up simulation made a new node (nodes − 1 ≥ backed up), a tree that never grows (audit G5: 81% with the raw key, 37% canonical on roots-v3) |
| `depth1_share`, `depth_mean`, `visits_per_depth` | search health: share of searches whose deepest walk was one tree step; mean tree steps per walk; mean walks per search reaching tree step 1/2/3/.... From the debug line's `depthHist` (builds after 3de224a on claude/gumbel-node-key); empty for older builds. These columns come after `note`, so older rows read them empty. The digest leaves `depth` and `depthHist` out |
| `forge_jar` | first 10 hex of the Forge `forge-game` jar's SHA-256 from the shared Maven repository: Forge changes show here |
| `other_jobs` | other java/python processes when the run started (the lock does not stop runs already going). Any other job makes the row loaded (section "Load"): wall times suffer first, but thread CPU per simulation has doubled too |
| `vocab`, `roots`, `log`, `note` | the leaf's vocabulary, the root set, the run output, free text |

## Baseline and comparisons

- `--baseline` marks a row as the baseline; each later row is compared with the newest baseline row of the same root
  set.
- A new baseline is set when a slowdown is accepted on purpose (for example, a feature that costs time and was
  decided), or when the root set changes. Say why in `--note`.
- The comparison prints each headline number with its change, whether the searches are the same (digest), and whether
  the Forge jar differs. It ends with `REGRESSION: ...` when any headline number is 10% or more slower.
- **Current baseline for `roots-v3` (12-05):** main 2ce3ebc (protocol 40, encoder 11, leaf `g1k-off-e11-v7`), the row
  of 12-05 15:11: 1418.6 ms per decision, 34.66 ms per simulation, 33.65 ms thread CPU per simulation, search digest
  5e447dab2d0a (90 searches, 3684 simulations). It replaces the 0a59126 baseline (digest eb66b2aef409): the searches
  differ since then (encoder 11, canonical node key), and the turn playout (protocol 39, on by default) about doubles
  the time per simulation on this root set (ca6a878 on 12-04: 16.6 ms). A second run of 2ce3ebc right after gave the
  same digest and 34.05 ms per simulation, so read differences under about 2% as noise.
- **Current baseline for `roots-v3` (12-14):** main 9ab62eaf (protocol 49, encoder 12, leaf `g1k-off-e12-v7`: the same
  g1k-off weights widened to encoder 12 by `bench_leaf.py`, the new columns zero), the row of 12-14 04:08: 1161.0 ms per
  decision, 29.92 ms per simulation, 29.17 ms thread CPU per simulation, copy 3.70, observation 0.190 ms, search digest
  9ae6c70cac3a (90 searches, 3492 simulations; the same digest as 4d60a9c5 with the encoder-11 leaf, as the zero columns
  promise). It replaces 2ce3ebc after a quiet chain bench (2ce3ebc, c50d2e1, 67e8d21, 8e1594c, 91a7970, f831e876,
  4d60a9c5, 9ab62eaf back to back): every build since 2ce3ebc measured 28.4–33.6 ms per simulation, copy 3.6–4.2 and
  observation 0.18–0.21 ms, so the flags on f831e876 (+241%) and 4d60a9c5 (+71%) were load, not code (next section).

## Load

Other jobs on the machine slow every number at once, thread CPU too (hyperthread siblings and clock limits): on
unchanged code (same digest) 76d7288 measured 57.8 ms per simulation with five other jobs and 29.7 quiet, and
f831e876 118.2 beside a 6-thread match run and 29.5 quiet; copy and observation time rose by the same factor. So:
- `--quiet <hours>` (the freeze-build hook passes 4) waits before taking the lock until no `perf/running` entry has a
  live PID and no other java/python process runs, up to the cap. Heavy jobs may still start while it waits (it holds
  no `timed-wanted` file: a bench must not stop the machine for hours).
- A row measured with other java/python processes running (at the cap, or by hand without `--quiet`) is **loaded**:
  `[loaded]` starts its note and `other_jobs` says how many. A loaded row is judged on thread CPU per simulation only,
  30% or more slower (`POSSIBLE REGRESSION (loaded)`), and that only says: measure again on a quiet machine. The other
  numbers print with `(not judged: loaded)`.

## When it runs

- **Every frozen build:** `freeze-build.sh` queues it in the background with `--wait --quiet 4` (output
  `perf/runs/<commit>-bench.out`). Encoder and protocol version changes come with a merge, so they are covered.
- **By hand, for a branch:** compile it (no `mvn install`: compile only, see CLAUDE.md), then
  `scripts/perf/speed-regress.sh --wait <checkout root> <label>`. The checkout root works as a classes root.

## A new vocabulary or encoder version

The build refuses a model of another vocabulary version. The vocabulary is append-only, so
`scripts/perf/bench_leaf.py` grows the frozen checkpoint's embedding tables to the current `vocab.tsv`, with new rows
zero; the roots never index them. It then exports with the current versions. The bench script says so when the leaf
for a build's vocabulary is missing:

```
cd python
.venv-train/Scripts/python ../scripts/perf/bench_leaf.py E:/magicdosa-runs/perf/leaf/g1k-off-best.pt <any shard of the same encoder> E:/magicdosa-runs/perf/leaf/g1k-off-e<E>-v<N>.onnx g1k-off-bench-e<E>-v<N>
```

Check (done for v6 to v7): the old and new ONNX give the same outputs on a shard batch (max abs difference 0).

A new **encoder** version changes the inputs. `bench_leaf.py` maps each input layer's columns by name (shard 
feature names against the checkpoint's `features`): old columns keep their weights, new ones get zero weights, and a
removed column stops it. Encoder 9 (12-02) added 4 token columns (`paid_*`) and 12 candidate columns (`rest_*`,
`life_cost`, `spends_mana`); its leaf is `g1k-off-e9-v7.onnx`, made from `python/tests/data/sample-shard.arrow`. A column
whose meaning changed keeps its old weights: the bench needs a fixed network, not a good one. Rows of different
encoders search with different inputs, so start a new baseline.

## Limits

- One JVM, one search at a time. Thread-mode contention and agent-core's gRPC are not in it
  (`metrics/selfplay-throughput-1201.md` measures those).
- The roots are Izzet mirror only. Other decks' costs differ (`metrics/deck-decisions-1201.md`).
- A root log of an older protocol may stop replaying on a newer build (below).

## A new root set

A build whose protocol changes what the shadow sees or asks stops replaying the old roots: the shadow's observation
or candidates differ from the log, it recovers, and then skips the searches. This happened to `roots-v1` (protocol 29)
on protocol 31 (mana payment A′ and potential casts, 12-02): 1 search of 36 simulations instead of 132 of 5352, so
its rows for c2e692f and 954921c measured other work.

`speed_regress.py` therefore writes no row (exit 2) unless every root log replays as recorded: answers different from
the log 0, the shadow matching every decision, no search skipped. The run output says which log failed.

Then record a new root set on the current build (reproducible HeadToHead, gen0 self-play settings, fresh seeds in the
ledger), take the first game of two matches, write `SHA256SUMS`, point `ROOTS` at it, and run the first build on it
with `--baseline`. Rows on different root sets are not compared.
