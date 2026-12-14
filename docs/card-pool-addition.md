# Adding cards or decks: the check sequence

The order we follow when new cards enter the pool (a new deck, new sideboard cards, a list change). Each step names its
tool and what passes. A step that fails goes back to the earlier step that owns the fix. The user set this as the
standard sequence on 2026-12-14 ("그래 만약 카드풀 추가될때의 시퀀스로").

Two rules from the 12-14 review:
- **Finish steps 1–4 before step 5.** The coverage run is the expensive one. Run before the cheaper checks, it surfaces
  many defects at once and has to be repeated after the fixes.
- **Run steps 4 and 5 when commit memory is free,** not alongside other heavy runs (gates, cover runs, SPRTs). Follow
  `perf/LOCK-RULES.md`, and gate each JVM start on free commit. On 12-14 the workout ran beside the coverage-era runs
  and the gen1 cover3 run. One workout agent-core died at the commit limit ("insufficient memory for the Java Runtime
  Environment") and its matches were lost, and the workout and cover3 had to queue behind each other.

| # | Step | Tool | Pass |
| --- | --- | --- | --- |
| 1 | Vocabulary | `agent-core` `encoder.VocabCoverage <decks>` over every new 75 (main and sideboard); then `runner/forge` `tools.VocabBuilder` over the step-5 smoke logs | no miss in VocabCoverage; VocabBuilder adds the keys made only in play (copies, tokens, granted abilities). Keyword parameters stay in the key (`k:protection:<colour>`, not one `k:protection`) |
| 2 | Encoder gaps | read the new cards' scripts for static, lock and replacement kinds; check `adapter.CastLocks` and the castable / input columns (`docs/encoder.md`) | every outright lock the new cards make (Teeg, Voice of Victory, Teferi) shows in "castable" for the locked seat. Timing restrictions stay out by design |
| 3 | Scenario tests per new mechanic | `ShadowScenarioTest`, `SideboardLockScenarioTest` (agent-core, state-built) | a test per new mechanic, passing in `mvn install` |
| 4 | Card workout | `CardWorkout` (`-Dmagicdosa.workout=<scenario>` in `HeadToHead` and `LogReplay`), scenarios in `scripts/card-workout/` | per card, in a few constructed games: cast, its effect resolved as the oracle says, 0 unintended fallbacks, 0 refusals, 0 unmapped, shadow clean, LogReplay identical |
| 5 | Coverage run | all matchups, both seats agent-core, `-Dmagicdosa.sideboard=random`; `agent-core` `tools.SideboardCoverage <decks> <log dirs>` | every new card cast at least once with 0 fallbacks and 0 refusals; a card cast only a handful of times goes back to step 4 |
| 6 | Shadow and replay | `ShadowCheck` on the fresh logs; `LogReplay`; determinism harness (`mvn -pl agent-core exec:exec`) | ShadowCheck 100% or every miss explained; LogReplay identical; determinism `different=0` (known cause 23 counted apart) |
| 7 | Training path | a short `magicdosa.finetune` on a mix of old and new shards (`docs/opponent-heads.md`) | every head's loss runs on rows (label counts above 0), no NaN, old shards read |

## Card workout (step 4)

A workout game is a real game, played and logged as production plays it. Only its start is arranged: the card is in a
seat's opening hand, and the lands and the targets its effect needs are already on the battlefield or in the graveyard.
A scenario file names the cards per seat (seat 0 is deck0):

```
card Murktide Regent
0 hand Murktide Regent; Lightning Bolt
0 battlefield Steam Vents; Steam Vents; Mountain
0 graveyard Preordain; Preordain; Expressive Iteration; Lava Dart; Mishra's Bauble; Mishra's Bauble
1 battlefield Blood Crypt; Swamp; Mountain
```

Every named card is one of the seat's dealt cards. A sideboard card is swapped in for a library card no line names,
so the seat keeps its 75 and plays a sideboarded 60. The arrangement happens at `GameEventGameStarted`, before the
adapter's game-start snapshot, so the log's first snapshot, the privileged records and the shadow all start from it.
Hand cards go on top of the library and the opening seven draws them. After a mulligan's shuffle they are on top again
(the adapter records that order as the shuffle's result), so every new seven has them; what a London mulligan puts back
stays the seat's choice. In the first 12-14 run, without this, the agent mulliganed the card away in most games.
Each arranged game prints a `WORKOUT` line.

Run one scenario with agent-core search in seat 0 against Forge AI (add the search settings of the run you check):

```
HeadToHead <decks> <deck0> <deck1> 2 <log dir> w0-  -Dmagicdosa.workout=<scenario> -Dmagicdosa.h2hFixedSeats=true
  -Dmagicdosa.agentPolicyB=forge-ai -Dmagicdosa.agentPolicyA=search -Dmagicdosa.sideboard=random -Dmagicdosa.reproducible=true
LogReplay <decks> <deck0> <deck1> 1 <empty dir> local  -Dmagicdosa.workout=<scenario> -Dmagicdosa.reproducible=true
ShadowCheck <log dir>
```

Then read the games with `LogText --privileged` (`docs/log-text.md`) and check the card's own behaviour:
- costs: reductions, delve, pitch, Phyrexian;
- triggers and replacement effects;
- adventure and exile casting;
- locks;
- library searches.

`SideboardCoverage` over the workout logs gives the counts of cast, resolved, fallback and refused.

## Worked example: 2026-12-14

The random-sideboarding run (four decks, 75-card sideboards) went through the steps in this order:
- **Step 1.** VocabCoverage found missing sideboard keys, and the protection keyword had lost its colour. Fixed in vocab 8: `k:protection:<colour>`.
- **Step 2.** Teeg, Voice of Victory and Teferi locks were not in "castable". Fixed in encoder 13: `CastLocks`.
- **Step 3.** `SideboardLockScenarioTest`.
- **Step 5.** The coverage run: 157 games in `metrics/random-sideboard-1214` under the runs root, with a coverage table. Ten cards were cast only 1 to 4 times.
- **Step 4.** Those ten cards went to the card workout: `scripts/card-workout/*.txt`, games in `metrics/card-workout-1214`.
  This order (5 before 4) is what the rules above now forbid. The first coverage run found the defects of steps 1–2
  all at once, and the workout then competed with other runs for memory.
