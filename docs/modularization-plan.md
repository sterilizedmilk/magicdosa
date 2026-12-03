# Modularization plan (behaviour-preserving split of the three largest classes)

Phase 1 output (2026-12-03, read-only survey on main 917a155). Nothing here changes design or behaviour.
Line numbers are those of 917a155; they shift once `claude/search-failed-cause-6dd24b`, `claude/gumbel-node-key` and
`claude/no-delegation-33d5f6` are merged (together they touch all three targets, +657 / +227 / +294 lines). The
member lists must be taken again from fresh main before each step.

Targets, in order:

| # | Class | Lines | Module |
| --- | --- | --- | --- |
| 1 | `adapter/forge` `AgentPlayerController` | 3,826 | decision layer (extends `ObservedAiController` extends Forge `PlayerControllerAi`) |
| 2 | `agent-core` `shadow.ShadowGame` | 3,438 | shadow tracking, recovery, search bridge |
| 3 | `adapter/forge` `ForgeGameSession` | 2,977 | IDs, streams, observations, decision exchange |

## 1. One decision to make first: how to split

Two facts constrain every split.

- **Checkpoints copy fields by reflection, per object.** `StateCopy.of(target, stopAt)` walks the *declared fields of
  the target's class and its superclasses*; a field that holds another of our objects is kept as a reference and that
  object's state is **not** saved. Today the checkpoint covers exactly:
  - `ForgeGameSession.checkpoint()`: the session itself, `EntityIds`, `GameFacts`, `ObservationBuilder`;
  - `ShadowGame.checkpoint()`: each seat's controller, every class below `PlayerControllerAi`
    (`AgentPlayerController` or `ReplayAiController`, and `ObservedAiController`).
  So mutable state moved into a new collaborator object silently leaves recovery ① unless the object is added to
  those lists. Nothing fails loudly; the shadow just diverges after a restore.
- **`AgentPlayerController` is Forge's controller.** Its ~110 overrides must stay on the object Forge calls, and their
  bodies call inherited `protected final` plumbing (`forgeAi(..)`, `weighing(..)`, `session`).

Options:

- **A. Layer chain (recommended for phase 2).** Each family becomes an abstract package-private class and the classes
  form one inheritance chain ending in the existing class name. Method and field declarations move verbatim; `this`
  is the same object; `StateCopy` still sees every field (it walks superclasses); `new`, `instanceof` and
  `AgentPlayerController.manaOnly(..)`-style static uses compile unchanged. The only edits besides moves are
  `private` → package-private on members used across layers, an `abstract` declaration of the callee where a lower
  layer calls upward, and the constructor threading of section 6.3 (MOD2): strictly move-only is not possible. A move-only diff proves the step (`git diff --color-moved`), and the harnesses confirm it.
  Cost: a 6-9 deep chain is a mechanical seam, not a final architecture.
- **B. Collaborators.** Helper objects holding a back-reference. Cleaner, but every moved body needs qualifier edits
  (`session.` → `c.session.`), state either stays behind or must be registered with both checkpoints, and the diff is
  no longer move-only. Provable only by the harnesses.

Recommendation: A now. B is a later planning item per family, once A has made the families visible and the
checkpoint registration is designed. **The coordinator should confirm A or B before the GO.**

Rules that hold under A (and are the review checklist of each step):

1. A field keeps its name, type, concrete collection class, initializer and finality (`StateCopy.restore` assigns
   non-final fields and refills final collections in place; `copy()` dispatches on the concrete class).
2. No body is edited or reformatted. No call is added, removed or reordered. Even a getter can matter: Forge builds
   card traits lazily and each takes an ability ID at first use (copy-cost study, 12-02).
3. String literals stay as they are: `engine_decision` method names, `DecisionStats` keys, `Timing` keys and the
   `"kill: …"` count keys are part of the record format or are read by harnesses.
4. Nested types keep their binary names in phase 2 (`ShadowGame.Result` is `Serializable` and is passed between
   ShadowCheck JVMs; `ForgeGameSession.Asked` / `Bundle` / `ShufflePlan`, `ShadowGame.Live` / `Unwind` are used outside).
   A lower layer may refer to them by qualified name.
5. Static switches read from outside stay reachable under the old name (`ShadowGame.FOLLOW`, `FOLLOW_OWN`,
   `SEARCH_ONLY`, `OPEN_LOOKS_OUT`, `HANG_TEST_AT`, `HANG_TEST_FIRED`, `UNKNOWN_ANSWER`, `stopped`, `departures`,
   `repairHosts`).
6. `@Subscribe onEvent` stays in the final public `ForgeGameSession` (Guava finds it by reflection).
7. A body that calls `super.x(..)` from a method other than `x` sits in the layer that overrides `x` or below it
   (section 6.3, MOD1).
8. A member that is `protected` today stays `protected`, and every override keeps `@Override` (section 6.3, MOD3).

## 2. Target 1: `AgentPlayerController`

Package `magicdosa.adapter.forge` (unchanged; the members are package-private and `AgentCostDecision`,
`ForgeGameSession`, `ObservationBuilder` call them). Proposed chain, bottom to top, with today's members:

| Layer (abstract, package-private) | Members (lines at 917a155) | Mutable state it owns |
| --- | --- | --- |
| `AgentDecisionBase` — asking, recording, delegation plumbing | `ONE`, `MAX_REJECTIONS`, `checkingCosts(..)`, `decider`, `pass()`, `indicesOf`/`one`/`indexOf`/`sameElements`/`between`, `option(..)` ×3, `optionalCostName`, `chooseCards`/`chooseEntities`/`yesNo`/`NoAnswer`/`numberFrom`/`nameFrom`/`order`, `rejected`, `kind`, `observations()`, `game()`, `byEntityId`, `toList`, `otherSeatWeighing` | `checkingCosts` |
| `AgentCastPlan` — what Forge AI planned for the action being played | `planned*`, `rememberPlan`, `plannedTargetsOf`, `forgeAiIntent` + `intent*`, `rememberIntent`, `intentStillOn`, `keepingX`, `HELD_MANA`, `remainingCost` | `planned`, `plannedTargets`, `plannedModes`, `plannedX`, `forgeAiIntent`, `intentTurn/Phase/Stack/Zone` |
| `AgentCostDecisions` — non-mana costs and cost order | `chooseCostCards`, `costDelegated` (1036-1103), `getCostDecisionMaker`, `chooseSingleStaticAbility`, `planCostOrder`/`probe`/`finalCost`/`toPayLike`/`permutations`, `answerChooseCardsForCost`, delve (`answerChooseCardsToDelve`, `delveMinimum`), `answerChooseNumberForKeywordCost`, `answerChooseNumberForCostReduction` | `realCostAdjust`, `costOrderPlan`, `probeOrder`, `probeSeen` |
| `AgentManaPayment` — mana payment A′ | `payManaCost`, `PayOption`, `applyManaToCost`, `noteSource`, `later`, `restPayable`, `payOptions`, `paymentColors`, `concat`, `combos` (int), `afterUnits`, `spareUnits`, `kindKey`, `payCandidate`, `colourInPayment`, `activateWhilePaying`, `forgeAiPaymentPlan`/`Step`, `payWith`, `forgePoolPick`, `sameCandidateGroups`, `chooseManaFromPool`, `answerChooseColor`, `specifyManaCombo`, `comboForIntent`, `combos` (byte) | `outerPhases`, `activating`, `paymentUnits` |
| `AgentCastChoices` — options and unless-cost | announce / X (1881-2056), modes (2058-2166), optional costs (2169-2208), `getAbilityToPlay`, `answerPayCostToPreventEffect`, `answerConfirmPayment`, `answerConfirmAction`, `answerConfirmReplacementEffect`, `answerChooseBinary`, `answerChooseNumber`, `answerChooseCounterType`, card name / type (3598-3686) | — |
| `AgentCardChoices` — cards and entities for effects | 2630-2783 (effect, zone change, sacrifice / destroy, discard), spells for effect (2854-2890), `answerChooseSingleReplacementEffect`, opening-hand actions, scry / surveil / `arrange` / `inOrderOf`, `answerWillPutCardOnTop`, `answerOrderMoveToZoneList` | `declinedZoneChange` |
| `AgentTargets` | `chooseTargetsOf`, `chooseTargetsFor`, `targetOptions`, `answerChooseNewTargetsFor` | — |
| `AgentTriggers` — trigger order and playing without the stack | `orderSimultaneousSa`, `sameCopies`, `stacksInListOrder`, `orderAndPlaySimultaneousSa`, `playTrigger`, `playSpellAbilityNoStack`, `answerConfirmTrigger`, `playSaFromPlayEffect` | — |
| `AgentCombat` | `declareAttackers`, `declareBlockers`, `answerAssignCombatDamage` | — |
| `AgentPlayerController` (public, concrete) — priority and pre-game | constructor, priority window state and repeat cap, `legalActions` … `playChosenSpellAbility` (169-911), `manaOnly`/`onlyMana`/`candidateOf`/`withActionFor` (public statics used by agent-core), mana-ability choice for Forge AI's intent (`bestManaAbility`, `scarcity`, `produces`, `pays`, `makesNeeded`, `tapsOwnSource`), `sideboard`, mulligan, tuck, `chooseStartingPlayer` | `pendingPriority`, `pendingChosen`, `priorityRejections`, `forcePass`, `priorityAsks`, `repeatWindow`, `repeats` |

Seams and open points:

- The chain order above is a first cut by expected call direction (payment and targets read the cast plan; costs and
  card choices use the base's `chooseCards`). The real call graph is computed from fresh main at the start of the
  step; a call from a lower layer to a higher one gets an `abstract` declaration in the lower layer, and the order is
  the one with the fewest such declarations.
- `ObservedAiController` has private helpers with names the layers also use (`one`, `delegated`, `list`, `indices`).
  They stay private there, so nothing collides. Inside the chain, widening `private` could turn two same-signature
  private methods into an override: a signature-collision check runs before each commit (see section 6).
- `no-delegation` is adding answers for today's delegations in this class; the split waits for its merge and takes
  the new members into the family tables.

## 3. Target 2: `ShadowGame`

`ShadowGame` is `final` with two non-static inner classes (`Client`, 2470-2976: the session's `DelegatingClient`;
`Replay`, 3299-3430: the opponent seat's `ReplaySource`). Its own state is not `StateCopy`'d: the turn-start
checkpoint is the explicit `TurnPoint` record (memento, `MementoGaps`, session checkpoint, controller copies, record
cursors, `shownIds`). Package `magicdosa.agent.shadow` (unchanged). Proposed chain:

| Layer | Members | Notes |
| --- | --- | --- |
| `ShadowState` — fields and small accessors | `live`, `rec`, `keys`, `result`, `viewer`, `opponent`, `game`, `session`, cursors (`decisionIdx`, `opponentIdx`, `opponentRecord`, `opponentUsed`, `shuffles`, `realShuffles`), `shownIds`, `stage*`, `firstTry`/`lastTry`, `sample`, `text`, `lastSeq`, static switches | every other layer reads these |
| `ShadowLibrary` — hidden-card bookkeeping | `departuresOnTop`, `shownOnTop`, `noQualifyingDigs`, `departures`, `knownPositions`, `inLibraryOf`, `placeOnTop`, `libraryTop` (1203-1631), `checkLibraries`, `syncLibraries`, `chooseRealShuffle`, `recordedShuffle`, `reorderLibrary` (3154-3297) | uses `session.swapIdentity`, `ShufflePlan` |
| `ShadowIdentity` — identity swap (verification ②) | `costIdentities`, `identity` ×3, `searchIdentities`, `lookedAtIdentities`, `notQualifying`, `libraryCandidates`, `guessedIdentity`, `reconcile` (1689-1937), reveals (`revealsAhead`, `revealsBetween`, `applyPendingReveals`, 2977-3066) | |
| `ShadowFingerprints` — request normalisation around `Fingerprint` | `candidateIds`, `poolCandidatesInPoolOrder`, `sortedCandidates` (1632-1688), `eventCounts`, `sameBody`, `replayVerdict`, `kind`, `compared` | the comparisons themselves are inside `Client.decide/event/snapshot` (see below) |
| `ShadowRecovery` — memento, rebuild, unwind | `Unwind` use, `TurnPoint`, `checkpoint`, `repairHosts`, `restore`, `recover`, `unwind`, `rebuild`, `rebuildTimed` (2171-2360), `plotted`, `seenIds`, `maxId`, `snapshotAfter`/`OfTurn`, `skipDecisions`, `skipped`, `rebuildGaps`, `escalate` | `rebuildTimed` constructs `new Client()`, `new Replay()` and both controllers: see open point |
| `ShadowSearchBridge` — the search at a real request | `derivedParity`, `judgeCombat`, `attackKillPossible`, `verifyKillCheck`, anchor (`anchorGame` …, `anchorTops`), tree reuse (`reusePrev` …), `searched`, `searchedOnce`, `unsearchable`, `policyWhereUnsearchable`, `stackBlocks` (228-830) | 600 lines; not in the original five but a family of its own |
| `ShadowGame` (public final) — loop driver and the two record endpoints | constructors, `run`/`runLive`/`run0`/`body`/`loop`/`pregame`, `dump`, `tally`, `stop`, nested `Unwind`/`Result`/`Live`, inner `Client`, inner `Replay` with `extendRecord`, `afterAnswer`, `recordedTriggerTargets`, `answerBearing` | |

Open points:

- **`Client.decide` (≈270 lines), `Client.event`, `Client.snapshot` are monoliths** that interleave library sync,
  identity swap, fingerprint comparison, search and escalation. Splitting them is extract-method work, not a move;
  phase 2 moves `Client` whole. Cutting them is a later item.
- `rebuildTimed` instantiates the inner classes. Either `rebuildTimed` stays in the top class next to them, or the
  recovery layer gets two abstract factory methods (that is one edited expression each, so the first is preferred).
- `search-failed-cause` and `no-delegation` each add >110 lines here; `gumbel-node-key` changes what the bridge passes
  to the search. The step starts only after all three.

## 4. Target 3: `ForgeGameSession`

`EntityIds` (297), `ObservationBuilder` (614), `GameFacts` (514) and `SnapshotBuilder` (699) are already separate; what
is left in the session is the glue. `checkpoint()` uses `StateCopy.of(this, Object.class)`, so a chain keeps every
field in the checkpoint. Proposed chain (package unchanged):

| Layer | Members | Mutable state |
| --- | --- | --- |
| `SessionCore` — streams and plumbing | constructor fields, `quiet`/`deaf`, `emit`, `publish`, `emitAction`, `emitNow`, `flushDeferred`, `emitAll`, `send`, `beginAction`/`endAction`/`inAction`, `reportAction`, `reading`, accessors (787-872), hashes (`entityOrderSalt`, `requestSeed`, `keyedHash`, `withoutCardNumbers`) | `seq`, `deferred`, `actionDepth`, `actionEventSeen`, `ended`, `reading` |
| `SessionEntities` — entity-ID management and what each seat has seen | `seers`, `visibleIds`, `saw`, `seen`, `markSeen`, `visible`, `knownToAgents`, `shownForChoice`/`whileShown`, `staleLook`, `knowsNow`, `identityKnown`, `ref` ×2, `targets`, `cardOf`/`cardOfFormer`/`idOf`, `swapIdentity` ×4 (557-664), shuffle re-issue (`shuffleRound`, `ShufflePlan` use, `recordedShuffle`, `reidentifyLibrary`, `planned`), `entered`/`controlSince`/`trackControl`, `seenOpponentCards`, `seenInEarlierGames`, `inheritKnowledge`, `resume`, `pendingSeen`, `pendingTurns` | all of those maps |
| `SessionZoneSync` — zone sync and reveals | `syncZones` (1577-1741), `movedWithinLibraries`, `revealFacts`, `syncFacts`, `tapsWithoutEvent`, `tapBaseline`, `arranged`, `libraryArranged`, `revealReason`, `seeing`, `seats`, `seenByAnotherSeat`, `seatsSeeing`, `showTo`, `lookedAtLibrary`, `orderPool`, `snapshot` | `movedInLastSync`, `withinLibrary`, `idsAtActionStart`, `arrangedBy`, `arrangedPositions`, `reportedTapped`, `poolsCleared`, `snapshotTurn` |
| `SessionEvents` — Forge event translation | `translate` (2156-2272), `counters`, `playerCounters`, `optionalCosts`, `castOrActivate`, `costIds`, `payment`, `manaAbilityActivated`, `playedWithoutStack`, modes (`stackModes`, `modes`, `modeIndices`), triggers (`waitingTriggers`, `triggerSources`, `beingStacked`, `simultaneousEntries`, `pollTriggers`, `triggerSource`, `announceTrigger`, `beginStacking`/`endStacking`, `triggerId`, `recordedTriggerTargets`), `resolvingId` | trigger maps, `stackModes`, `optionalCostsAsked` |
| `SessionObservations` — observation building glue | `observation`, `observe`, `reask`, timing counters, `potentialCasts`, `castableZones`, `castsOf`, `targeting`, `targetingAbility`, `abilityOf`, `mulligans`/`tookMulligan` | `targeting`, `mulligans` |
| `ForgeGameSession` (public final) — decision exchange and life cycle | `Bundle`, `Asked`, `ShufflePlan`, `start`, `attachToCopy`, `checkpoint`, `@Subscribe onEvent`, `ask` ×4 (2556-2653), `valid`, `action`, `choice`, `delegated`, `unclassified`, `resolveDelegation`, `record*`, `safetyCap`, pools save / restore, `substituted`, `delegationDetail`, `recordPrivileged`, `finish`, `abort`, `outcome`, `causeText`, `endReason` | `decisions`, `privileged`, `stats`, `substitution`, `delegationDetail`, `forgeAiDepth`, `copyOnly`, `firstPlayer` |

Seams: `inheritKnowledge(from)` and `ForgeSearchGame` read another session's fields (`from.entered`, `from.visibleIds`,
`from.facts`, `from.ids`); under A they become package-private fields of a superclass in the same package and the
expressions compile unchanged. `SIMULTANEOUS_ENTRIES` (reflection on `MagicStack`) moves with the trigger code.

## 5. Cross-module contracts (what a split must not disturb)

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

## 6. Risk points and how each step is proved

| Risk | Guard |
| --- | --- |
| A field drops out of a checkpoint or changes finality / collection class | A test prints the `StateCopy` field census (declaring class, name, type, final, runtime class of the value) for a session and for both controller kinds; the set, ignoring the declaring class, must equal the pre-step census |
| A widened private method becomes an accidental override | Script: no two methods in one chain share name and erased parameter types unless they did before |
| A body changed during the move | `git diff --color-moved=dimmed-zebra`: everything except class headers, visibility keywords and `abstract` declarations shows as moved; a script checks the multiset of body lines |
| Call or initialisation order changed | Field initialisers have no cross-field dependence today (check again per step); constructors keep their statements |
| Hidden behaviour change | Before / after on the same seeds and logs: determinism harness `different=0` (and identical game digests before vs after), `AdapterDeterminism`, `LogReplay` and `ShadowCheck` on a fixed log set at 100% with the same counts, `SearchReplay` with `-Dmagicdosa.search.debug=true -Dmagicdosa.search.checkRootObservation=true` giving the same digests and counts, search-health metrics (depth-1 share, reuse) unchanged, self-play shards equal seat by seat on a short same-seed run |
| Conflicts with running fix branches | One class per merge; each step branches from fresh main after the three fix branches are in; a family is one commit so a conflict stays small |

Heavy runs take the perf lock; builds are worktree classes or a frozen copy, never `mvn install`.

### 6.1 Additional guards (audit-search review, 2026-12-03)

These join the per-step proof set of every step, under A or B.

1. **Census of unmodifiable views over live collections.** `StateCopy.refill` skips `java.util.ImmutableCollections`
   and, once `search-failed-cause` is merged, `java.util.Collections$Unmodifiable*` (the agent seats' set: its
   `clear()` threw and ended every live recovery ①). A skipped view is only safe when nothing changes the collection
   behind it. The field census therefore also lists, per checkpointed object, every field whose value is an
   unmodifiable view or a synchronized wrapper, with the backing collection's class and whether another field or any
   code path still holds the backing collection. Before and after must be equal, and a view over a collection that
   is mutated after construction fails the step (today: `ForgeGameSession.agentSeats`, a view over a private
   `TreeSet` nobody else holds; `IdCounters`' synchronized `WeakHashMap` is static and outside the checkpoints).
2. **`inheritKnowledge` coverage.** `SearchReplay` with `-Dmagicdosa.search.checkRootObservation=true` on the fixed
   log set must report `root observations … different=0` before and after, with the same `checked` count. The set
   includes the gen1 library-look logs 6-g1, 77-g3 and 108-g1 of `league-selfplay/gen1-depth1`
   (`E:/magicdosa-runs`), which exercise the knowledge a copy inherits about looked-at library cards (known
   positions, stale looks after a shuffle, cards shown for a choice).
3. **Copy-varying node keys and iteration order.** The node-key unit test coming on `claude/gumbel-node-key` (the key
   of the same information set must not vary between copies) runs in every step. In addition, each step reviews every
   identity-hash or hash-ordered iteration in the moved code whose order can reach events, IDs or candidates:
   `IdentityHashMap`, `Collections.newSetFromMap(new IdentityHashMap<>())`, `WeakHashMap`, `HashMap` / `HashSet`
   keyed by Forge objects without `equals` (cards, spell abilities) and `System.identityHashCode`. The three targets
   hold 63 such constructions today (`plannedTargets`, `pendingTurns`, `arrangedPositions`, `stackModes`,
   `activating`, the per-seat `HashMap`s of the session, …). A move keeps each one's class and insertion order; the
   review confirms that none is iterated into an ordered output, or that the order was already fixed by a sort, and
   lists the ones that are for the node-key work. Findings are reported, not fixed, in the modularization steps.
4. **Speed-regress before and after each class** (`docs/speed-regress.md`: the frozen root set and fixed leaf model,
   rows in `E:/magicdosa-runs/perf/speed-regress.tsv`), under the perf lock. A headline number 10% or more slower
   than the before row blocks the merge of that class until the cause is found. Under A the extra virtual dispatch
   is expected to be invisible; under B the added indirection is measured here.
5. **`rootMismatch=0` on the fixed log set**, as its own line of the proof set (the search's count of roots whose
   copy did not reproduce the root request: `IsMcts` / `SearchResult`), before and after, next to the root
   observation count of guard 2.

### 6.2 Guard test for option B: checkpoint registration

If the split is by collaborators (B), this test is written first, before any collaborator exists, and must fail
when a collaborator that holds mutable state is not registered for checkpointing.

- **What it walks.** From each checkpoint root (a `ForgeGameSession`; an `AgentPlayerController` and a
  `ReplayAiController`, classes below `PlayerControllerAi`), the object graph through instance fields whose value's
  class is in a `magicdosa.` package, transitively. Forge objects, protobuf messages, records of immutable values
  and JDK types end the walk.
- **What it requires.** Every object reached that declares at least one mutable instance field (a non-final field,
  or a final field holding a mutable collection, map, deque, builder or array) must be in the checkpoint's
  registered set: the list `ForgeGameSession.checkpoint()` builds, and for controllers a list the controller exposes
  for `ShadowGame.checkpoint()`. An explicit allow-list names the objects that are reached but deliberately not
  restored (the session from a controller, `CardKeys`, `LogSink`, `DecisionClient`, `DecisionStats`), each with its
  reason; anything else unregistered fails the test with the path to it (`session.payment.outerPhases`).
- **Round trip.** For every registered object the test changes each mutable field (replace a non-final value, add an
  element to a collection), restores the checkpoint, and asserts the original value and, for final collections, the
  original contents in the same instance. This catches a collaborator registered with the wrong `stopAt` and a
  field hidden behind an unmodifiable view (guard 1).
- **Self-check.** The test file carries a fixture collaborator with mutable state that is not registered and asserts
  that the walk reports it, so the guard cannot pass by walking nothing.
- The test runs on a real session and real controllers built by `Scenario` (agent-core tests) so that lazily created
  state exists, and again on a search copy's session (`attachToCopy`), whose checkpoints are not used but whose
  field set must stay the same as the real one's.

Under A the same test is still worth having with an empty registered-collaborator list: it then asserts that no
field of ours reachable from a checkpoint root holds unregistered mutable state beyond the allow-list, which is
today's situation for `EntityIds`, `GameFacts` and `ObservationBuilder`.

### 6.3 Adapter audit notes (audit-adapter-1203 §11, on plan ab588d3)

The audit read today's code and confirmed: the recording and delegation paths (`decide` → `session.ask` /
`resolveDelegation` / `record`, `forgeAi(..)`, `ObservedAiController`'s reporters and final wrappers) stay intact under
a chain because `this` is the same object; no code reflects on our controllers' fields by name; no instance field
initialiser depends on another's order. Its findings, now rules of the controller step:

- **MOD1: `super.x()` changes meaning with the layer it sits in.** `AgentPlayerController` has ~100 `super.` calls.
  Almost all are inside the override of the same method, so they move with it and still reach `ObservedAiController`
  (Forge AI, reported). A `super.x(..)` in a *different* method is the danger: placed in a layer above the one that
  overrides `x`, it would call our own override instead of Forge AI (the teacher label becomes the agent's own
  answer, or the call recurses), with no compile error. Today there are three, all in the announce / modes family:
  `announceNumber` (1928) and `forgeAiAnnounce` (1938) → `super.answerAnnounceRequirements`, and `weighedModes`
  (2122) → `super.answerChooseModeForAbility`. Rule 7: such a body stays in the layer of `x`'s override or below
  it; with the table of section 2 all three are in `AgentCastChoices` together with both overrides. Check per commit:
  a script lists every `super.<m>(` whose enclosing method is not `<m>` (lambdas count as their enclosing method)
  and, for each, the layer of the call and the layer of the chain's override of `<m>`; the list is taken again
  after the fix branches merge.
- **MOD2: constructors and `decider`.** `ObservedAiController` has no no-arg constructor
  (`super(game, player, lobbyPlayer, session, true)`), so every abstract layer needs a constructor that passes the
  same arguments up: one added constructor per layer, no other statement. `private final Player decider` (157) is
  assigned in `AgentPlayerController`'s constructor; a final field can only be assigned in its declaring class, so
  either `decider` stays in the concrete class with an abstract accessor below (edits its readers: rejected), or it
  moves to `AgentDecisionBase` and that layer's constructor takes over the assignment statement unchanged (chosen;
  the statement moves, the field keeps name, type and finality, so the `StateCopy` census is unchanged). These are
  the only non-move edits and are listed in each commit message.
- **MOD3: overrides from another package.** `ForgeSearchGame.controller` (agent-core) creates an anonymous
  `AgentPlayerController` that overrides `cheatShuffle`, and on `search-failed-cause` also `protected sourceInKind`.
  The collision script of section 6 only looks inside the chain. Rule 8: both stay `protected` (never narrowed to
  package-private, which would silently turn the override into a new method) and the anonymous class keeps
  `@Override` on both; the check greps every subclass of the three targets outside `adapter/forge`
  (today only this one) and compiles agent-core in the same step.
- **MOD4 (information):** record-format string literals are covered by rule 3; confirmed by the audit.
- **MOD5: members arriving with the fix branches.** `unlessCostDecided` (no-delegation) is written by the
  unless-cost answer (`answerPayCostToPreventEffect`, cast choices) and read by `applyManaToCost` (mana payment), so
  it goes in the lower of the two layers or in `AgentDecisionBase`; with the order of section 2 that is
  `AgentManaPayment` (below `AgentCastChoices`). `activated` and `sourceInKind` (search-failed-cause) belong to
  `AgentManaPayment`.

Under B the same points apply in another form: a collaborator cannot write `super.x()` at all, so the three
cross-method calls need a controller-side bridge that calls `super` from the controller class (an edit to list),
and `cheatShuffle` / `sourceInKind` must stay methods of the controller itself.

## 7. Duplicated "replay what was recorded" logic (listed only; merging is a separate planning item)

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

## 8. Step order for phase 2 (after GO)

1. `AgentPlayerController`: one commit per family, bottom layer first; full proof set after the last commit, the
   census and diff checks after each.
2. `ShadowGame`: same, `Client` moved whole.
3. `ForgeGameSession`: same.

Each class is one branch from fresh main and one merge by the coordinator.
