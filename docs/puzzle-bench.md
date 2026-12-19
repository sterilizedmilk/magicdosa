# Puzzle benchmark (search test set)

User 12-18: a scoring set for search changes (grouping equal-result choices, proven-result propagation, tree carry-over,
...) so they are not tuned to Yawgmoth alone. Not training data. A search change is to be judged on three together:
puzzles solved, the Yawgmoth combo roots (69) and the random roots (198) not worse.

## What it runs

`magicdosa.agent.shadow.PuzzleBench` (agent-core tests) plays each of Forge's puzzles (`forge/forge-gui/res/puzzle/*.pzl`)
once per budget:

- The real game: a Forge game made by `GameCreation`, the puzzle's `[state]` applied by Forge's own `GameState` loader
  (Forge's `Puzzle` class is not used: its goal effect needs a GUI player). Seat 0 is the puzzle's human, an agent seat
  (`AgentPlayerController`, the adapter's session); seat 1 is Forge AI (`ObservedAiController`), as the puzzle defines it.
  Reproducible mode: Forge AI's time limit off, the game seeded.
- Seat 0's requests go to a live shadow in the same JVM, searching as agent-core does: the leaf model of
  `-Dmagicdosa.search.leafModel` (default e12-gen1), `--budget-per-candidate 12` times the multiplier, the league's search
  properties (`prior=policy`, `qFloor=0.05`, `turnPlayoutMaxRequests=1`, `turnPlayoutCutQuiet=true`), Gumbel noise off.
- The goal is judged by the harness: solved when seat 0 wins (seat 1 lost, seat 0 did not) before the limit. The limit is
  the cleanup step of the puzzle's last turn, Turns counted from the start turn (start turn + Turns - 1; one more when the
  puzzle starts in a cleanup step). Forge counts the goal's turn from game turn 1, so a puzzle set on turn 2 with
  "Turns:1, win this turn" would never lose there; the descriptions mean "this turn". "Win before opponent's next turn":
  lost when seat 1's next turn begins.

### The shadow at a mid-turn start

A turn-start snapshot cannot express a puzzle (it starts in a main phase, often with tapped permanents and an empty
library). The real session sends its start snapshot right after the handshake (`ForgeGameSession.snapshotNow`), and the
shadow's game for it is the same puzzle set up again (`ShadowRecovery.BENCH_BUILD`, null in every other run), its cards
named by the real game's entity IDs, matched by Forge card number (the same in both games: per-game ID counters, the same
setup). Its belief sample is skipped: the shadow's game holds the real hidden cards in their places. The observations and
the search's deals still treat what seat 0 cannot see as hidden. A card whose number or name does not match is a build
gap and makes the puzzle invalid.

### Cards outside our decks

Puzzle cards are outside the vocabulary and their abilities may have no key. In this mode both are allowed and
counted per puzzle (`oov_lookups`, `oov_values`, `unmapped_abilities`); the gates' "unmapped 0" rule is unaffected.
A card with no row in `oracle-ids.tsv` gets an empty oracle_id, which the encoder reads as the hidden-card index (1), not
index 2, so `oov_values` does not count unknown cards. Their share per puzzle comes from the puzzle files instead: the
bench folder's `tools/oov_cards.py` (start hand, battlefield and graveyard of both seats against `oracle-ids.tsv` and
`vocab.tsv`). The
decision path is the usual one: delegations and fallbacks are counted per puzzle, and a puzzle with an unintended fallback,
a shadow error, a build gap, an exception or a hang is `invalid` and counted apart from solved and failed.

## Exclusions

`puzzles.tsv` lists every puzzle with its classification (cards, tokens, hidden information at the start, start turn and
phase, goal, turn limit) and, for the excluded ones, the reason:

- goals other than "Win" and "Win before opponent's next turn" (survive, put a permanent onto the battlefield, gain control,
  destroy creatures),
- `HumanControl` (the human plays the AI seat too),
- turn limits other than 1 to 3 (0, 20, 100, 9999),
- cards Forge or our card table does not know (a misspelt card in PC_121515, a name in PS_SPM4).

The length of the needed line of play is not known from the files (the descriptions rarely give it); it is not classified.

## Running it

Build: compile the branch in a worktree (no install) and freeze the classes; then run from the frozen folder. The scripts
are in `E:/magicdosa-runs/metrics/puzzle-bench-1218/tools/`:

```powershell
.\compile.ps1 -Worktree <worktree> -Build <build dir>            # mvn test-compile -pl agent-core -am, then freeze.ps1
.\bench.ps1 <build dir> <out dir> --classify-only                # puzzles.tsv only
.\run-registered.ps1 <name> <build dir> <out dir> --multiplier 1 # registered in perf/running while it runs
```

```powershell
.\lane.ps1 a 0 378 10     # gen1 1x, model-free 1x, gen1 4x, gen1 16x over every puzzle, 10 puzzles per JVM
.\lane16.ps1             # gen1 16x on subset-90.txt only (what the 12-19 baseline ran)
```

Memory: one bench JVM takes a 3 GB heap. Start one only when the machine's free commit is at least heap + 2 GB + 6 GB
(coordinator 12-18, after a commit-limit crash took down several JVMs at once); the lane scripts wait for that, and for a
free timed lock, before each JVM.

A long JVM grew to 7-12 GB private memory on 12-18 (a puzzle past the safeguard kept its game thread searching beside the
next ones). So: `--per-jvm N` runs N puzzles and exits with code 3 (the lane starts the next JVM, which resumes from the
results file); a puzzle past the safeguard (30 min, `magicdosa.puzzleBench.safetyMs`) or past the private-memory guard
(5 GB, `magicdosa.puzzleBench.privateLimitMb`) is written as invalid and the JVM exits right after it. Each puzzle's log
line gives the process's private memory at its start and its peak. With 10 puzzles per JVM it stayed at 1.0-1.6 GB.

Diagnosis: `-Dmagicdosa.puzzleBench.captureRejects=true` (through `PUZZLE_PROPS`) prints every answer the engine refused
and every fallback of a puzzle (request type, constraints, the chosen candidates, the engine method). A failed puzzle's
stack trace is always printed. A puzzle whose Forge setup (`GameState`) throws is `setup-error`, not invalid.

`bench.ps1` takes `PUZZLE_MODEL` (another leaf model; `none`: the model-free baseline, uniform prior and Forge's static leaf score) and `PUZZLE_PROPS` (extra JVM properties, space separated: a search
switch under test) from the environment. Arguments: `--multiplier M`, `--per-candidate N` (12), `--seed-base` (9840000),
`--only a.pzl,b.pzl`, `--from I --to J` (puzzle indices, to split a run over two JVMs). Each puzzle uses seed
`9840000 + its index` at every budget (paired comparison; the range 9840000-9840378 is in the seed ledger).

Output: `results-<M>x.tsv`, one row per puzzle as it finishes (a stopped run resumes and skips the puzzles already there):
status (`solved`, `failed`, `invalid`, `setup-error`) and why, seat 0's requests, searched roots, simulations, tree nodes, skipped searches,
single-candidate roots, intended delegations, unintended fallbacks, shadow errors, recoveries, gaps, out-of-vocabulary
lookups and values, newly unmapped abilities, the turn and step it ended in, process CPU time and wall time, and (from
35e1bdef) tree depth `depth_mean` / `depth_max` (tree steps per simulation, root's included; the mean weighted by
simulations) and `actions` (seat 0's chosen land plays, spells, activations and attackers: the solution's length when
solved). Recording only; the decision path is unchanged.
From 89c3f5c3, failure classes: the bench sets the measurement hook `IsMcts.ROOT_WINS` (null in production), which
counts per search and root arm the simulations that ended in a seat-0 win inside the tree or only after the walk left
it (turn playout, rollout). Columns `win_tree` / `win_after` count the searches with such a win, `missed_tree` /
`missed_after` those whose chosen first move had none (each printed as a `win-missed` log line with the winning arms).
A missed win is not a mistake by itself: passing can keep the same win for later (PS_XLN4 is solved with two). The
bench folder's `tools/report.py` classes failed puzzles: A (a tree win, first move not chosen), A2 (tree wins chosen,
lost later), B (wins only after the tree), C (no win reached), D (invalid or setup error). With hidden information a
win is a win in that deal only.

To compare a search change: run the same budgets with the switch in `PUZZLE_PROPS` into another folder and compare the
`status` columns puzzle by puzzle (solved counts, and which puzzles moved), leaving out puzzles invalid in either run.
For budgets above 4x use `subset-90.txt` (90 puzzles drawn with a fixed seed from the 341 valid in both 1x baselines,
coordinator 12-19); `report.py <bench root>` merges the lanes (a `redo` folder, puzzles rerun with a later build after a
bench fix, replaces the lanes' rows) and prints the tables, the subset's included.

## Baseline (12-18/19)

The baseline results, what they found and the run log are in
`E:/magicdosa-runs/metrics/puzzle-bench-1218/REPORT.md`.
