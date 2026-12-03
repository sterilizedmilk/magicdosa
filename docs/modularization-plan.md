# Modularization plan (behaviour-preserving split of the three largest classes)

Decision (user, 2026-12-03): **"B+": split into collaborator objects, with every guard in place first.**
Phase 1 survey was read-only on main 917a155; line numbers are of that commit and shift once
`claude/search-failed-cause-6dd24b`, `claude/gumbel-node-key` and `claude/no-delegation-33d5f6` are merged (together
+657 / +227 / +294 lines on the targets). Member lists and the call graph are taken again from fresh main before each
step. Nothing here changes design or behaviour.

| Step | What | Branch | Merge |
| --- | --- | --- | --- |
| 0 | Checkpoint guard test (test code only) | `claude/modularize-guard` | first, before any split |
| 1 | `adapter/forge` `AgentPlayerController` (3,826 lines) | from fresh main after the fix branches | one merge |
| 2 | `agent-core` `shadow.ShadowGame` (3,438) | from fresh main after step 1 | one merge |
| 3 | `adapter/forge` `ForgeGameSession` (2,977) | from fresh main after step 2 | one merge |

## 1. Why the guards come first

`StateCopy.of(target, stopAt)` saves the fields *declared by the target's class and its superclasses*. A field that
refers to another of our objects keeps the reference; that object's state is **not** saved. Today the turn-start
checkpoint (recovery ①) covers exactly:

- `ForgeGameSession.checkpoint()`: the session, `EntityIds`, `GameFacts`, `ObservationBuilder`;
- `ShadowGame.checkpoint()`: each seat's controller, the classes below `PlayerControllerAi`
  (`AgentPlayerController` or `ReplayAiController`, and `ObservedAiController`);
- `ShadowGame`'s own cursors, by hand, in the `TurnPoint` record.

A collaborator that takes mutable state with it leaves the checkpoint unless it is registered. Nothing fails loudly:
the shadow diverges after a restore, and only games that hit recovery ① show it. Hence step 0.

## 2. How a collaborator is built (rules for every step)

1. **Shape.** A collaborator is a `final` package-private class in the owner's package with one constructor taking
   the owner, held by the owner in a `private final` field created at declaration. It owns its family's mutable
   state and the logic that works on it. Its constructor reads nothing from the owner (the owner's own constructor
   has not run yet).
2. **State.** A moved field keeps its name, type, concrete collection class, initializer, `volatile` and finality
   (`StateCopy.restore` assigns non-final fields and refills final collections in place; `copy()` dispatches on the
   concrete class). The field census of step 0 must be equal before and after, ignoring the declaring class.
3. **Registration.** In the same commit that moves state, the collaborator is added to its owner's checkpoint
   (section 3). The guard test fails otherwise.
4. **Bodies.** A moved body keeps its text. What it used from the owner it reaches through the collaborator's back
   reference, by private forwarders of the same name where that keeps the body unchanged (`session`, `forgeAi(..)`,
   `weighing(..)`, `decide(..)`), otherwise by a qualifier (`c.`). No call is added, removed or reordered: Forge builds
   card traits lazily and each takes an ability ID at first use, so even a getter can shift IDs. Each commit message
   lists its forwarders and qualifier edits; `git diff --color-moved=dimmed-zebra` must show the rest as moved.
5. **Virtual calls go through the owner.** A method that any subclass overrides (`ReplayAiController`,
   `ForgeSearchGame`'s anonymous controller) is never copied into a collaborator and is always called on the owner,
   so the override still applies.
6. **String literals stay**: `engine_decision` method names, `DecisionStats` keys, `Timing` keys, the `"kill: …"`
   count keys (record format, or read by harnesses).
7. **Names used from outside stay**: nested types keep their binary names (`ShadowGame.Result` is `Serializable` and
   crosses ShadowCheck JVMs; `ShadowGame.Live` / `Unwind`, `ForgeGameSession.Asked` / `Bundle` / `ShufflePlan`),
   static switches and helpers keep their place (`ShadowGame.FOLLOW`, `FOLLOW_OWN`, `SEARCH_ONLY`, `OPEN_LOOKS_OUT`,
   `HANG_TEST_AT`, `HANG_TEST_FIRED`, `UNKNOWN_ANSWER`, `stopped`, `departures`, `repairHosts`;
   `AgentPlayerController.manaOnly`, `onlyMana`, `candidateOf`, `withActionFor`, `delveMinimum`, `optionalCostName`;
   `ForgeGameSession.entityOrderSalt`, `requestSeed`, `withoutCardNumbers`, `causeText`).
8. `@Subscribe onEvent` stays on `ForgeGameSession` (Guava finds it by reflection) and forwards.

## 3. Step 0: the checkpoint guard test (lands first)

`agent-core/src/test/java/magicdosa/agent/shadow/CheckpointGuardTest.java` on `claude/modularize-guard` (test code
only; `Scenario` gets two accessors).

- **Walk.** From the checkpoint roots (a real session after two turns of a scenario game, the controllers of its
  seats, a `ReplayAiController`) through instance fields, collections, maps and arrays to every object whose class is
  in `magicdosa.adapter.*` or `magicdosa.agent.*`. Forge objects, protobuf messages, lambdas and JDK types end the walk.
- **Round trip.** It takes the checkpoint as `ShadowGame.checkpoint()` does (`session.checkpoint()` plus
  `StateCopy.of(controller, PlayerControllerAi.class)`), changes every mutable field it can (flips primitives, nulls
  non-final references, clears or adds to collections and maps, changes an element of final arrays), restores, and
  requires every changed field back (same content; for final collections the same instance). A field that is not
  back fails the test with its path (`session.payment.outerPhases (ManaPayment.outerPhases)`). Whatever it could not
  restore it puts back by hand, so a failing run does not poison shared objects.
- **Allow-lists with reasons.** `NOT_STATE`: classes reached but not game state (`CardKeys`, `DecisionStats`,
  `DecisionClient`, `LogSink`, `ReplaySource`, `PriorityCheck`). `NOT_RESTORED`: single fields left on purpose.
- **View census.** Unmodifiable views and synchronized wrappers among the checkpointed fields are collected and
  compared with a pinned list (today `ForgeGameSession.agentSeats`), audit-search guard 1.
- **Self-check, proving the guard fails.** A dummy owner holding a dummy collaborator with an `int`, a `String`, a
  list and a map: with only the owner checkpointed the guard must report exactly the collaborator's four fields;
  with the collaborator registered it must report none.
- When step 1 gives controllers their own checkpoint entry point (section 4, commit 1.0), the test's `turnPoint`
  helper calls that entry point instead of mirroring `ShadowGame`'s line.

Result of the first run (2026-12-03, main 917a155): 127 objects of ours reached (the session, `EntityIds` and its
tracked entries, `GameFacts`, `ObservationBuilder`, the three controller kinds), 92 fields changed. Findings:

- On main the session's restore itself throws: `StateCopy.refill` calls `clear()` on the unmodifiable agent-seat set
  (the bug `search-failed-cause` fixes). The guard test therefore errors on main and lands right after that branch.
- With that fix applied (uncommitted, for the run only) the guard passes 2/2. The one field not restored is
  `ForgeGameSession.gamesWon` (the match score before the game, only read), named in `NOT_RESTORED`.
- The self-check reports exactly the unregistered dummy collaborator's four fields and none once it is registered.

## 4. Step 1: `AgentPlayerController`

The class is Forge's controller: its ~110 overrides stay on it. Most are thin (ask agent-core, else
`forgeAi(() -> super.answerX(..))`) and contain ~100 `super.` calls, which a collaborator cannot make. So the
controller remains the Forge-facing surface (overrides, pre-game decisions, the public statics) and the families'
state and engines move out. Expected size after the step: about 1,300-1,500 lines.

Commit 1.0, no state moves: `ObservedAiController` gets `checkpointParts()` (the objects to copy besides itself;
empty) and `checkpoint()` (itself up to `PlayerControllerAi`, then each part to `Object`); `ShadowGame.checkpoint()` /
`restore()` call it instead of building the `StateCopy` themselves; the guard test switches to it.

| Commit | Collaborator | State that moves (registered in `AgentPlayerController.checkpointParts()`) | Logic that moves |
| --- | --- | --- | --- |
| 1.1 | `CastPlan` | `planned`, `plannedTargets`, `plannedModes`, `plannedX`, `forgeAiIntent`, `intentTurn`, `intentPhase`, `intentStack`, `intentZone` | `rememberPlan`, `plannedTargetsOf`, `rememberIntent`, `intentStillOn`, `keepingX`, `remainingCost`, `comboForIntent` |
| 1.2 | `ManaPayment` | `outerPhases`, `activating`, `paymentUnits`; after the fix branches also `unlessCostDecided`, `activated` | `applyManaToCost` body, `PayOption`, `payOptions`, `paymentColors`, `restPayable`, `later`, `afterUnits`, `spareUnits`, `kindKey`, `payCandidate`, `activateWhilePaying`, `forgeAiPaymentPlan` / `Step`, `payWith`, `noteSource`, `forgePoolPick`, `sameCandidateGroups`, both `combos` |
| 1.3 | `CostOrder` | `realCostAdjust`, `costOrderPlan`, `probeOrder`, `probeSeen` | `planCostOrder`, `probe`, `finalCost`, `toPayLike`, `permutations`, `chooseCostCards`, `costDelegated`, `delveMinimum` body |
| 1.4 | `PriorityWindow` | `pendingPriority`, `pendingChosen`, `priorityRejections`, `forcePass`, `priorityAsks`, `repeatWindow`, `repeats` | `legalActions`, `exceptionStopSkipped`, `withoutRepeats`, `overRepeatCap`, `payableWithMoreMana`, `potentialCast`, `forgeAiPriority`, `priorityFor`, `bestManaAbility`, `scarcity`, `produces`, `pays`, `makesNeeded`, `tapsOwnSource` |
| 1.5 | `CastChoices` (stateless) | — | announce / X (`announceNumber`, `feasible`, `announceList`, `laterAnnouncements`, `costPayable`, `cap`), modes (`asOffered`, `weighedModes`, `fits`), optional costs (`payableWith`) |
| 1.6 | `CardChoices` | `declinedZoneChange` | `chooseGroup`, `arrange`, `inOrderOf`, `order`, `nameFrom`, `numberFrom` |
| 1.7 | `Targeting` (stateless) | — | `chooseTargetsOf`, `targetOptions`, the body of `answerChooseNewTargetsFor` |
| 1.8 | `CombatDeclarations` (stateless) | — | the bodies of `declareAttackers`, `declareBlockers`, `answerAssignCombatDamage`, `rejected`, `kind` |
| 1.9 | `TriggerOrder` (stateless) | — | `orderSimultaneousSa` body, `sameCopies`, `orderAndPlaySimultaneousSa` body |
| 1.10 | `Asking` — plumbing | `checkingCosts` | `chooseCards`, `chooseEntities`, `yesNo`, `NoAnswer`, `option(..)` ×3, `indicesOf` / `one` / `indexOf` / `sameElements` / `between` |

Adapter audit notes (audit-adapter-1203 §11), adapted to B. The audit confirmed on today's code: recording and
delegation paths are intact, nothing reflects on our controllers' fields, no field initialiser depends on order.

- **MOD1, `super` calls.** A collaborator cannot write `super.x()`, so the compiler enforces what was a checklist rule
  under a layer chain. Consequences: (a) an override whose body is "ask, else `super`" stays in the controller;
  (b) logic that needs Forge AI's answer in the middle gets it from a `final` bridge on the controller named
  `forgeAi<Method>` whose whole body is `return super.<method>(args);` (the call site changes from `super.x(` to
  `c.forgeAiX(`; listed in the commit). Known sites: the three cross-method calls (`announceNumber` 1928 and
  `forgeAiAnnounce` 1938 → `answerAnnounceRequirements`; `weighedModes` 2122 → `answerChooseModeForAbility`) and the
  four in the combat bodies (`super.declareAttackers` ×2, `super.declareBlockers` ×2). Check per commit: a script lists
  every `super.<m>(` with its enclosing method before and after; each must still exist once, in the controller, either
  in `<m>`'s override or in `forgeAi<M>`. A bridge must never be called where the original called `this.x()` (that
  would turn the agent's own answer into Forge AI's, or the reverse: the teacher label would flip).
- **MOD2, construction.** No constructor threading is needed under B. `private final Player decider` stays in the
  controller. Collaborators are created by field initialisers, after `ObservedAiController`'s constructor has set
  `session`, and their constructors only store the owner (rule 1).
- **MOD3, overrides from another package.** `ForgeSearchGame.controller` creates an anonymous `AgentPlayerController`
  overriding `cheatShuffle` and, on `search-failed-cause`, `protected sourceInKind`. Both stay methods of the
  controller, `protected`, with `@Override` in the anonymous class; `ManaPayment` calls `c.sourceInKind(..)` (rule 5).
  The same holds for what `ReplayAiController` overrides (`colourInPayment`, `stacksInListOrder`, …). Check: grep
  every subclass of the three targets and every override of a controller method; agent-core compiles in the same step.
- **MOD4, record-format literals:** rule 6; the method-name strings stay at the call sites they are in.
- **MOD5, members arriving with the fix branches.** `unlessCostDecided` (no-delegation) is written by the unless-cost
  answer in the controller and read by `applyManaToCost`: it lives in `ManaPayment` (registered), and the controller
  writes it through the collaborator. `activated` (search-failed-cause) is `ManaPayment` state; `sourceInKind` stays on
  the controller (MOD3).

## 5. Step 2: `ShadowGame`

`ShadowGame` is `final` with two non-static inner classes (`Client`, 2470-2976, the session's `DelegatingClient`;
`Replay`, 3299-3430, the opponent seat's `ReplaySource`). Its state is not `StateCopy`'d: `checkpoint()` /
`restore(TurnPoint)` save and put back chosen fields by hand, in a fixed order, and reset others.

Commit 2.0, the guard for this class (test only): a pinned table of every instance field of `ShadowGame` (and later
of its collaborators) with what a recovery ① does to it (saved in `TurnPoint` / reset to a constant / kept), checked
against a reflection census, so a new or moved field without a row fails; and a recovery run with
`-Dmagicdosa.shadowFaultAt=N` on the fixed logs whose counts (recoveries ①/②/③, decisions matched after recovery)
are part of this step's proof set.

| Commit | Collaborator | State that moves | Where it is saved for recovery ① |
| --- | --- | --- | --- |
| 2.1 | `ShadowSearchBridge` | `anchorGame`, `anchorAt`, `anchorRecoveries`, `anchorSeq`, `reusePrev`, `reusePrevTurn`, `reusePrevRecoveries`, `justSearched`, `justSearchedGame` | kept (invalidated by the recovery counters they compare, as today) |
| 2.2 | `ShadowLibrary` | `shuffles`, `realShuffles`, `plannedShuffle`, `libraryCorrections` | `shuffles` in `TurnPoint`; `plannedShuffle` cleared; others kept |
| 2.3 | `ShadowIdentity` | `shownIds`, `pendingReveals`, `heldByEffect`, `revealedThrough`, `revealsAheadAfterRebuild` | `shownIds` in `TurnPoint`; `revealedThrough` reset to -1; others kept |
| 2.4 | `ShadowRecovery` | `recorder`, `candidate`, `turnStart`, `stage`, `stageCause`, `stageTurn`, `lastComparedTurn`, `rebuiltTurn`, `startSnapshot`, `lastRebuildGaps`, `skipCause`, `reapplyKind`, `reapplyStart`, `controllers`, `pregame` | owns `TurnPoint`, `checkpoint()`, `restore()`: the statements and their order unchanged, reading the other collaborators' fields |
| 2.5 | `ShadowCompare` (stateless) | — | `candidateIds`, `poolCandidatesInPoolOrder`, `sortedCandidates`, `sameBody`, `kind`, `eventCounts`, `replayVerdict` |
| stays | `ShadowGame` | record cursors (`decisionIdx`, `opponentRecord`, `opponentIdx`, `opponentUsed`, `ingestedSeq`, `startDecisionIdx`, `lastShadowSeq`, `shadowEvents`), `result`, `firstTry`, `lastTry`, `game`, `session` | as today; driver (`run*`, `body`, `loop`, `pregame`), `Client`, `Replay` |

`Client.decide` (≈270 lines), `Client.event` and `Client.snapshot` interleave library sync, identity swap, fingerprint
comparison, search and escalation. Cutting them is extract-method work; this step moves nothing out of them and
only re-points their calls. Cutting them is a later planning item.

## 6. Step 3: `ForgeGameSession`

`EntityIds`, `ObservationBuilder`, `GameFacts` and `SnapshotBuilder` are already separate. Every collaborator below is
added to the list in `ForgeGameSession.checkpoint()` in its own commit.

| Commit | Collaborator | State that moves (registered in `checkpoint()`) | Logic that moves |
| --- | --- | --- | --- |
| 3.1 | `SeatKnowledge` — what each seat has seen | `seers`, `visibleIds`, `shownForChoice`, `staleLook`, `seenOpponentCards`, `seenInEarlierGames`, `pendingSeen`, `pendingTurns`, `entered`, `controlSince`, `mulligans` | `saw`, `seen`, `markSeen`, `visible`, `knownToAgents`, `whileShown`, `knowsNow`, `identityKnown`, `trackControl`, the knowledge part of `inheritKnowledge` and `resume` |
| 3.2 | `LibraryIdentity` — shuffle re-issue and identity swap | `shuffleRound`, `recordedShuffle` | `swapIdentity` ×4, `reidentifyLibrary`, `planned`, `listed` |
| 3.3 | `ZoneSync` | `movedInLastSync`, `withinLibrary`, `idsAtActionStart`, `arrangedBy`, `arrangedPositions`, `reportedTapped`, `poolsCleared`, `snapshotTurn` | `syncZones`, `movedWithinLibraries`, `revealFacts`, `syncFacts`, `tapsWithoutEvent`, `tapBaseline`, `arranged`, `libraryArranged`, `revealReason`, `seeing`, `seats`, `seatsSeeing`, `showTo`, `snapshot` |
| 3.4 | `EventTranslator` | `waitingTriggers`, `triggerSources`, `beingStacked`, `stackModes`, `optionalCostsAsked`, `recordedTriggerTargets` | `translate`, `castOrActivate`, `costIds`, `payment`, `counters`, `playerCounters`, `optionalCosts`, modes, `pollTriggers`, `announceTrigger`, `beginStacking` / `endStacking`, `triggerId`, `manaAbilityActivated`, `playedWithoutStack` (`@Subscribe onEvent` stays and forwards) |
| 3.5 | `EventStream` | `seq`, `deferred`, `actionDepth`, `actionEventSeen`, `ended`, `quiet`, `deaf`, `reading` | `emit`, `publish`, `emitAction`, `emitNow`, `flushDeferred`, `emitAll`, `send`, `beginAction` / `endAction` |
| 3.6 | `DecisionExchange` | `decisions`, `privileged`, `substitution`, `delegationDetail`, `forgeAiDepth` | `ask` ×4, `valid`, `resolveDelegation`, `record*`, `safetyCap`, pool order save / restore, `recordPrivileged`, `endBundle` |
| stays | `ForgeGameSession` | constructor fields, `copyOnly`, `firstPlayer`, `targeting`, `priorityCheck`, `stats` | life cycle (`start`, `attachToCopy`, `resume`, `checkpoint`, `finish`, `abort`, `outcome`), accessors, observation glue (`observe`, `reask`, `potentialCasts`, `abilityOf`), the static hashes |

Seams: `inheritKnowledge(from)` and `ForgeSearchGame` read another session's state (`from.entered`, `from.visibleIds`,
`from.staleLook`, `from.facts`, `from.ids`); these become `from.knowledge.x`. Search copies never checkpoint, but
their sessions are the same class: the guard test also runs on an `attachToCopy` session so that its reachable
field set equals the real one's. `stackModes` is a `WeakHashMap` (final: refilled in place by `StateCopy`, as today).

## 7. Cross-module contracts (what a split must not disturb)

- **ID rules.** Entity IDs come from `EntityIds.issue()` in call order; the first IDs are ordered by a salt of the
  session seed (`entityOrderSalt`), a shuffle re-issues the whole library (`reidentifyLibrary`, protocol 26), stack
  abilities and triggers take IDs when they appear (`triggerId`, `pollTriggers`, `ids.setSource`), a search copy issues
  its own IDs and matches cards by Forge card number (`inheritKnowledge`, "gone" source IDs). Forge's own per-game
  counters (`IdCounters`, `AbilityIdCounters`) advance when a lazily built trait is first read. Candidate order, the
  per-request seed (`requestSeed(seed, decisionId)`) and so every later answer follow from the order of these calls.
- **Record format.** Decision IDs count `ask` calls; events carry a per-seat `seq`; `ResolutionChoice.engine_decision`
  is the controller method's name as a literal, and replay finds choices by it (`ReplaySource.takeChoice(seat, method)`);
  `BundleEnd`, `PrivilegedRecord` and turn-start snapshots are written at fixed points of `ask` / `snapshot`.
  Candidate labels go through `withoutCardNumbers`.
- **Node keys.** `ForgeSearchGame.infoKey` / `infoMessage` / `rootKey`, `CanonicalKey` and `TreeReuse.Names` are built
  from the request messages the session and the controller produce (candidate order, labels, entity ID → Forge card
  number). They are not split targets but they are the most sensitive consumers: an identical request stream is the
  proof. (`gumbel-node-key` is changing these rules now.)
- **State the shadow and its search copies share.** A copy reads the live shadow `Game` and its `ForgeGameSession`
  (`inheritKnowledge`, `knowsNow`, `identityKnown`, `ids`, `facts`, match context); the anchor is a `GameCopier` copy
  kept by `ShadowGame` with the `DecisionRecord`s to replay and the library tops; `TreeReuse.Previous` and
  `justSearched*` live on `ShadowGame`; copies get fresh controllers (`ForgeSearchGame.controller`) and share lobby
  players. Static switches cross the boundary (`ShadowGame.FOLLOW`, `SEARCH_ONLY`, `OPEN_LOOKS_OUT`,
  `ForgeSearchGame.CHECK_ROOT_OBSERVATION`, `INHERIT_KNOWLEDGE`).
- **Reflection.** `StateCopy` (our objects: field set, finality, concrete collection type); `GameCopier`,
  `MementoGaps`, `IdCounters`, `AbilityIdCounters`, `SnapshotBuilder`, `ObservationBuilder`, `GameFacts`,
  `DelayedTriggers`, `ForgeSearchGame` reflect on **Forge** fields by name (unaffected by our moves, affected by a
  Forge bump); `GameCopier.remapCommand` rebuilds Forge `GameCommand`s from their declared fields (our code creates
  none); `RebuiltDelayedTriggerTest` calls `DelayedTriggers.rebuild` by name. No code looks up our three target
  classes' members by name.

## 8. Guards and the proof set

### 8.1 Checks at every commit (seconds to minutes, no lock beyond one unit-test JVM)

| Guard | What fails it |
| --- | --- |
| `CheckpointGuardTest` (step 0) | a collaborator with mutable state that the checkpoint does not restore; a changed view census |
| Field census | a moved field whose name, type, runtime collection class or finality differs from before |
| Unmodifiable-view census (audit-search 1) | `StateCopy.refill` skips `ImmutableCollections` and, after `search-failed-cause`, `Collections$Unmodifiable*` (the agent seats' set: its `clear()` threw and ended every live recovery ①). A view is safe only while nothing changes the collection behind it: each view is listed with its backing collection and who else holds it; a view over a collection mutated after construction fails the step. Today: `ForgeGameSession.agentSeats` (a private `TreeSet` nobody else holds) |
| `super`-call list (MOD1) | a `super.<m>(` that is no longer in `<m>`'s override or its `forgeAi<M>` bridge |
| Override list (MOD3, rule 5) | a method overridden by a subclass that is copied into, or called inside, a collaborator instead of through the owner |
| Move diff | body lines that are neither moved nor in the commit's list of forwarders and qualifier edits |
| Copy-varying node-key unit test (audit-search 3; arrives with `claude/gumbel-node-key`) | the key of one information set differs between copies |
| Iteration-order review (audit-search 3) | for the code the commit moves: every `IdentityHashMap`, identity `Set`, `WeakHashMap`, and `HashMap` / `HashSet` keyed by Forge objects, and `System.identityHashCode` (63 constructions in the three targets today). The review confirms none is iterated into events, IDs or candidates without a sort, keeps class and insertion order, and lists what it finds for the node-key work. Findings are reported, not fixed here |

### 8.2 Proof set of every step (before on the step's base commit, after on its last commit; perf lock; worktree classes or a frozen copy, never `mvn install`)

| Proof | Pass condition |
| --- | --- |
| Determinism harness (`mvn -pl agent-core exec:exec`) | `different=0`; the game digests before and after are the same |
| `AdapterDeterminism`, `LogReplay` on the fixed log set | identical, 100% as before |
| `ShadowCheck` on the fixed log set (verification ① and ②), plus the `shadowFaultAt` recovery run | 100% as before; same recovery counts |
| `SearchReplay` with `-Dmagicdosa.search.debug=true -Dmagicdosa.search.checkRootObservation=true` | same search digests; `root observations checked` equal and `different=0` (audit-search 2: this is the coverage of `inheritKnowledge`). The fixed set includes the gen1 library-look logs 6-g1, 77-g3 and 108-g1 of `E:/magicdosa-runs/league-selfplay/gen1-depth1` (known positions, stale looks after a shuffle, cards shown for a choice) |
| `rootMismatch=0` on the same logs (audit-search 5) | 0 before and after, reported as its own line |
| Search-health metrics (depth-1 share, reuse) | unchanged |
| Short same-seed self-play | shards equal seat by seat |
| Speed-regress (`docs/speed-regress.md`; audit-search 4), before and after each class | within noise; a headline number 10% or more slower than the before row blocks the merge until the cause is found (B adds one indirection per moved call; this is where it is measured) |

### 8.3 Risk summary

| Risk | Guard |
| --- | --- |
| State leaves the checkpoint | step 0 test, field census, `TurnPoint` table (2.0), recovery run |
| A `super` call or an overridden method changes target | MOD1 and MOD3 lists |
| A body changes while moving | move diff with listed edits; all proofs of 8.2 |
| Call or ID order changes | rule 4; determinism digests, root observations, shards |
| Hash-order dependence surfaces | iteration review; node-key test |
| Slower search | speed-regress per class |
| Conflicts with fix branches | steps start only after the three merges; one collaborator per commit, one class per merge |

## 9. Duplicated "replay what was recorded" logic (listed only; merging is a separate planning item)

1. **Opponent seat of the shadow:** `ReplayAiController` (adapter, 1,582 lines) replays a seat from its events through
   `ReplaySource`: recorded action → spell ability (`action`, `sameAction`), targets (`setTargets`, `targetOf`),
   cost cards (`RecordedCost`), mana (`settlePayment`, `makeMana`, `mergedUses`), every `ResolutionChoice` by method.
2. **Viewer seat of the shadow:** `ShadowGame.Client.decide` answers the shadow's request with the recorded response
   by candidate index after normalising (`sortedCandidates`, `poolCandidatesInPoolOrder`, `notQualifying`, identity
   swaps); `ShadowGame.Replay` implements `ReplaySource` over the record (`peek`, `takeChoice`, `libraryAfter`).
3. **Anchor replay in a search copy:** `ForgeSearchGame.Client.replay` re-answers the root seat's recorded
   `DecisionRecord`s from the anchor to the root, the other seat passing; `sameCards`, `sameSource`, `formerCard`,
   `forgeCard` map a recorded candidate to the copy's by Forge card number. Same job as 2 with another matching key.
4. **Follow mode:** `ShadowGame.FOLLOW` / `FOLLOW_OWN` make the shadow play the recorded answer after its own search
   (SearchReplay), a third way to feed a recorded answer.
5. **Re-applying recorded hidden facts:** `ForgeGameSession.recordedShuffle` / `recordedTriggerTargets` hooks fed by
   `ShadowGame.recordedShuffle` / `recordedTriggerTargets`; `ShadowGame.plotted`, `seenIds`, `syncLibraries` rebuild
   what a snapshot does not hold; `ForgeSearchGame.deal` / `arrangeShuffled` do the copy-side equivalent.
6. **Stream ordering of a log:** `LiveReplay`, `SearchReplay` (the same sort, copied), `LiveShadow`'s ingestion and
   `GameRecord` each order events, snapshots and decisions of one seat.
7. **Recorded mana payment:** `ReplayAiController.settlePayment` (from `ManaPayment` events), the search's
   `sameSource` (from payment-step requests) and `AgentPlayerController`'s Forge-AI payment plan mapping
   (`forgeAiPaymentStep`) each map "the source that paid" onto current candidates.
