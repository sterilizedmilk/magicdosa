# forge-adapter implementation notes

Implementation notes for the Forge side: `adapter/forge` (library, `magicdosa.adapter.forge`) and `runner/forge`
(runner, `magicdosa.runner.forge`). Design decisions live in the design doc and in
"1단계 프로토콜 설계 질문" (https://claude.ai/artifact/REeQ22B7Pbths95ensfD8D, Q1-Q16); this file only records how
the adapter implements them and what is still approximate.

## Modules (2026-11-10 split)

`adapter/forge` is the Forge <-> protocol translation library; it does not depend on agent-core. agent-core depends on
it (shadow game, search copies), and so does `runner/forge`, which plays the real games and also depends on agent-core
(`GameCopier` for the copy checks, the in-process agent-core of the harnesses). The split changed no behaviour: the
same seeds give byte-identical game logs.

## Pieces

| Class | Module | Role |
| --- | --- | --- |
| `ForgeGameSession` | adapter | One game as protocol: subscribes to Forge's event bus, per-seat event streams, turn-start snapshots, decision requests, the game log (through a `LogSink`) |
| `SeatKnowledge`, `LibraryIdentity`, `ZoneSync`, `EventTranslator`, `EventStream`, `DecisionExchange` | adapter | The session's collaborators (12-06 / 12-07 split, behaviour unchanged): what each seat has seen and each object's entry and control turns; shuffle re-issue of library IDs and identity trades; the ID sync with its reveals, library moves and the turn-start snapshot; Forge events to protocol events (casts, payments, triggers); the per-seat streams and the events held during an action; asking agent-core and recording the answer or the delegation. Each reaches the session through `session`; the session keeps the life cycle (`start`, `attachToCopy`, `inheritKnowledge`, `resume`, `checkpoint`, `finish`), the accessors, the `@Subscribe onEvent` and a one-line forwarder for every moved method other classes call. `ForgeGameSession.checkpoint()` lists the collaborators (`CheckpointGuardTest` fails for one that is not listed, also on a search copy's session) |
| `EntityIds` | adapter | Per-game uint64 IDs. A new ID on every zone entry, found by comparing each card's zone with the last one seen (also catches moves Forge makes without an event); moves found together are issued by ascending previous ID (Q4) |
| `CardKeys` | adapter | Card -> oracle_id (`oracle-ids.tsv`), face numbers, spell keys, ability keys. Printed abilities are matched to oracle-text paragraphs by word overlap; misses go to `ability-overrides.tsv` |
| `ObservationBuilder` | adapter | `Observation` for one seat, `Privileged` for the log |
| `ObservedAiController` | adapter | Forge AI that reports what it does: the opponent's actions for the agent seats' streams, and for agent seats the few methods left as intended delegations. Overrides every `PlayerController` decision method; unclassified ones are counted |
| `AgentPlayerController` | adapter | The agent seats' decision layer (the design's `RlPlayerController`): played the way a human plays (Forge's `PlaySpellAbility`), every Forge question turned into a request through the session's `DecisionClient`, or answered without asking when it has one outcome: see "Decisions" below and `docs/player-controller-methods.md` |
| `CastPlan`, `PaymentSteps`, `CostOrder`, `PriorityWindow`, `CastChoices`, `CardChoices`, `TargetRequests`, `TriggerOrder`, `CombatDeclarations`, `Asking` | adapter | The decision layer's collaborators (12-04 / 12-05 split, behaviour unchanged): each holds the state and logic of one family of decisions and reaches the controller through `owner`. The controller keeps the Forge overrides (a moved body's own `super` call goes through a `forgeAi<Method>` bridge on the controller) and lists the collaborators in `checkpointParts()`, so the shadow's turn-start checkpoint copies their state (`CheckpointGuardTest` fails for one that is not listed) |
| `AgentCostDecision` | adapter | The cards non-mana costs use (sacrifice, discard, exile, tap, return), asked of agent-core |
| `ManaPayments` | adapter | Pool-only castability and payment checks (no auto-tap); they never change the pool |
| `AgentLobbyPlayer` | adapter | Lobby player of every seat: when one player controls another (Emrakul), gives the controller that decides through agent-core |
| `DecisionClient` | adapter | Who answers the requests (interface) |
| `LogSink` | adapter | Where log records go (interface; `DISCARD` drops them) |
| `PriorityCheck` | adapter | Hook run on every agent-seat priority candidate list (the runner's checks; none by default) |
| `GameCreation` | adapter | Every Forge game in a JVM is created under one lock (Game ID counter), and its AI players are put on our Forge AI profile |
| `ForgeAiProfile` | adapter | Our Forge AI profile `magicdosa`, the one place our runs set Forge AI properties: only `FLAT_MC_MULLIGAN=false` (smart mulligan off, user decision 2026-11-29; `upstream-candidates.md` 21), every other property its default. Loaded once per JVM with Forge's public `AiProfileUtil.loadAllProfiles` from a temporary copy of Forge's profiles, and again if `FModel` reloaded them. Recorded in the log header's engine version (`forge@... ai:mulligan=classic`) and the run summaries. `-Dmagicdosa.forgeAi.smartMulligan=true` turns the smart mulligan back on (comparisons only; forwarded to spawned agent-cores) |
| `ForgeRandom` | adapter | Per-thread seeded `MyRandom` (inheritable: Forge AI spawns a thread per decision) |
| `ForgeMatchRunner` | runner | Bo3 match: creates each game through `GameCreation`, installs the controllers, runs the game, logs then sends `GameOver`; a game that throws ends its log with `GameAborted` (protocol 20) and the match with `MatchFailed`, whose games the harnesses leave out of the totals and count as failed |
| `GrpcDecisionClient` | runner | The `DecisionClient` to agent-core: Hello + one bidirectional stream per game; a failed stream fails every later call of that game, recorded as an unintended fallback |
| `DelegatingClient` failures | adapter | An in-process client (the shadow, a search copy) that throws or answers outside the request's constraints makes `DecisionExchange.ask` throw (counted `inProcessFailures`), never Forge AI's answer: the shadow ends with an error (agent-core `shadowErrors`, HeadToHead "shadow errors seen by agent-core", RESULT FAIL), a search copy fails its simulation (`SearchRun.failed`). Only a client over a stream falls back, recorded as an unintended fallback (2026-11-29) |
| `GameLogWriter` | runner | The `LogSink` that writes a gzipped log file and its digest |
| `CandidateCheck` | runner | `PriorityCheck`: sampled check of the priority candidates against Forge's own pool payment on a game copy (`-Dmagicdosa.candidateCheck=N`), and the copy check (`-Dmagicdosa.copyCheck=N`) |

## Tables

- `adapter/forge/src/main/resources/magicdosa/adapter/forge/oracle-ids.tsv` is generated: run (adapter/forge test sources)
  `magicdosa.adapter.forge.tools.OracleTableBuilder <oracle-cards.jsonl.gz> <decks dir> forge/forge-gui/res <out>`
  with Scryfall's "Oracle Cards" bulk file. Tokens are resolved through Forge's edition `[tokens]` sections and one
  Scryfall API call per token print. Rebuild when decks change.
- `ability-overrides.tsv` is hand-written: card, start of Forge's description, `keyword:<Name>`,
  `printed:<face>:<index>`, or `rule:<name>`: a rule key (Q17, a keyword key with the rule's name and no parameters)
  for a permission a game rule grants (adventure; prepared would be keyed the same way, not built).
- A delayed trigger without text of its own (Emrakul's extra turn) is keyed by the ability that created it.
- An ability a copy effect brought (Shifting Woodland as a copy of Urza's Saga) is matched against the copied card's
  text, also after the copy effect ended.
- When the printed match's paragraph lacks a symbol of the ability's text ({C} against Shifting Woodland's
  "{T}: Add {G}"), the match against the state that defined the ability wins if its symbols agree: Urza's Saga
  chapter I's gained "{T}: Add {C}" on Shifting Woodland is keyed as Urza's Saga's chapter I (as on the Saga itself),
  no longer as Woodland's own mana ability (two candidates under one key before, phase-2 issue 14). No new
  vocabulary entry.

## Harnesses (runner/forge test sources, `magicdosa.runner.forge.harness`; not run by mvn install; working directory forge/forge-gui)

Each harness takes an optional last argument for reaching agent-core: `spawn` (default: a separate agent-core JVM on
a free localhost port, over gRPC), `host:port` (a running agent-core) or `local` (agent-core's game handling
in-process, no gRPC; `LocalDecisionClient`).

- `harness.RandomGames` (default exec main): random policy in seat 0 vs Forge AI. PASS needs zero unintended
  fallbacks, protocol errors, unmapped names and (with a log dir) malformed logs.
- `harness.AdapterDeterminism`: the same matches twice in one JVM with the same seeds; every game log must be
  byte-identical.
- `harness.LogReplay`: plays matches with logs, then replays each from its logs alone (`ReplayDecisionClient`
  answers with agent-core's logged responses, same seed); every request and every game log must match.
- `harness.ControlTurnCheck` (deck item 4): the opponent's third turn of every game is handed to the agent seat with
  `Player.addController`, as Emrakul's effect does; the requests for it must carry `acting_seat`, and the games must
  finish without fallbacks or log problems. It hands the turn over directly instead of building a `GameState` right
  before Emrakul is cast, so it does not depend on the random policy managing to cast Emrakul.
- `harness.DamageAssignmentCheck` (deck item 3): at the start of the agent seat's third turn the agent deck's
  tramplers (Emrakul, Sire of Seven Deaths) are put onto its battlefield from library, hand or graveyard, ready to
  attack; there must be DAMAGE_ASSIGNMENT requests and no fallbacks or log problems. The random policy alone did not
  reach one in the 16 x 60 all-pairings run.
- `harness.CopyCheck <decks dir> <n>`: every pairing, n matches, copies the whole game with agent-core's
  `GameCopier` at every priority decision of the agent seat (`-Dmagicdosa.copyCheck=1`) and maps every card of every
  zone back; PASS needs 0 copy failures. RandomGames and AllPairings count the copies the candidate checks make and
  fail on a copy failure.
- `harness.LogDump <log> [seat] [from] [to] [decisions]` prints a log as text; with `decisions`, decision records too.
- The random policy is agent-core's `RandomPolicy` (uniform, multi-selects step by step, honours the Q15 combination
  rules); agent-core's `GameSession` checks sequence numbers, snapshots and `applied_seq` and closes the game's
  stream on a protocol error.
- RandomGames prints unclassified decisions, refusals by kind (an ignored constraint fails the run: deck item 1) and
  the sampled candidate check (on by default, every 20th priority decision). Its summary (2026-11-06 plan, section 4)
  also has match and game wins, end reasons and average turns; the Q14 priority stops (requests per game, auto
  passes, share of requests with an action other than pass and mana abilities); decisions, intended delegations and
  refusals per decision type; throughput (seconds per game, time waiting for agent-core per decision, one match on
  one thread, heap); safety caps. Every run also writes it to `runs/<date>-RandomGames-<n>/summary.txt` beside the
  decks directory (`runs/` is ignored by git). With `-Djvm.args="... -Dmagicdosa.shards=<dir>"` the spawned
  agent-core writes training shards there, and the run fails on any shard error or vocabulary miss.
- `harness.AllPairings <decks dir> <n> <log dir>`: RandomGames for every (agent deck, Forge AI deck) pairing,
  mirrors included, in `runs/<date>-AllPairings-<n>/summary.txt`. First a gate table over all pairings (the phase-1
  final gate): fallbacks, protocol errors, unmapped names, unclassified decisions, ignored-constraint refusals, other
  refusals by cause, every protocol decision type with its counts and the types never seen, the watched intended
  delegations (`chooseNewTargetsFor`, `cost:*`, `chooseTargetsFor(divided)`, `orderCosts`), priority stops and
  throughput; then one line per pairing and every pairing's report. `--threads N` (2026-11-10) runs N pairings at once against one agent-core
  (each game on its own stream; every match seeds its own thread's Forge random; results are read back in pairing
  order); with threads a pairing's own unmapped list may name what another pairing met first, the gate line counts the
  whole run. `-Dmagicdosa.agentXmx=6g` gives the spawned agent-core more heap (it keeps each open game's decisions
  for its shard). Determinism checks and LogReplay stay sequential.
- `harness.RevealCheck`: self-play (both seats agent seats); a hand card shown to the opponent (Thoughtseize) must
  reach the owner's stream as "the opponent saw it" (Q10), with no reveal leaks.
- Runaway-repeat safety cap: the same priority action chosen more than 200 times in one turn and phase is not played;
  the seat passes and the decision log records `safety_cap:chooseSpellAbilityToPlay`. A "you may" trigger accepted
  more than 200 times there is declined. A test guard only; loop shortcuts (CR 732) are not modelled.

## Seeds (leak audit L3, 2026-11-30)

User decision: seeds may be guessable, but no two games ever share one, across matches, pairings and runs. Before,
AllPairings gave all 16 pairings the same range (base + m), so games of different pairings shared their session seed and
the entity order salt (B2), and the leak audit matched entity IDs to cards at 18% instead of chance.

- **Scheme** (`harness/Seeds`, `ForgeMatchRunner.playMatch(..., seed, sessionKey, ...)`): match m of a run on base B has
  the session key B + m; game g (1-3) has the session seed key * 31 + g (entity order salt, request seeds), distinct for
  distinct keys. The deal (Forge's random, log header `game_seed`) is B + m, or B + m / 2 with paired seeds (the two
  matches of a pair keep their own session keys). Unpaired runs play exactly the games they played before.
- **AllPairings:** pairing k (decks sorted by file name, deck 0 outer, k 0-15) has base B + 1000 k and at most 1000
  matches; the worker JVM gets its own `-Dmagicdosa.seedBase`. The gate summary lists each pairing's key range.
  `ReplayCheck` and `CopyCheck` use the same blocks.
- **HeadToHead lanes, SPRT chunks, self-play units:** one base and disjoint `firstMatch` ranges, as before.
- **Checks:** in one JVM a session key belongs to one match ID (a collision fails the run before the match; a match
  played again after an agent-core restart keeps its key). Across runs, `-Dmagicdosa.seedLedger=<file>` records the
  run's key range with its identity `<match prefix>@<base>` and fails a run that overlaps another identity's range;
  the same identity is the same matches again (a resumed chunk, a retry, a reproduced run) and is allowed.
  `-Dmagicdosa.seedReuse=true` reuses seeds on purpose (recorded as REUSE). The chain scripts, `imitation-regen.sh` and
  `magicdosa.loop` pass `E:/magicdosa-runs/seed-ledger.tsv` (override with `SEED_LEDGER`), which starts with the
  ranges used before the ledger. Run summaries have a `seeds:` line with the base, key range and deal rule.

## Event order and trigger IDs

- Triggered abilities get their ID when they trigger (`AbilityTriggered`), in Q4 order (APNAP, source ID, ability
  key). Forge fires no event for this: triggers wait in `MagicStack`'s private simultaneous-entry list, which the
  session reads (reflection, read-only) at every look, and in the entries a controller is handed for ordering (Forge
  takes them out of the list first). Put on the stack: `TriggeredAbilityStacked` with the same ID; never put on it:
  `TriggeredAbilityRemoved`. Static triggers (resolved at once, no stack) get no ID.
- Actions come before the changes they cause: while a controller plays something (`playChosenSpellAbility`,
  `playSaFromPlayEffect`, `orderAndPlaySimultaneousSa`), and while an action event is translated, events are built
  at once but numbered and sent only after the action event. A decision asked in the middle (targets) has
  `applied_seq` before the held-back events; its observation already shows the card on the stack (601.2a).
- `TriggerOrder` lists the triggers in the order they go on the stack (first = put on first). Forge AI's own
  controller stacks its ordered list first to last; the decision layer (`AgentPlayerController`) stacks it last to
  first, so it reports every order it stacks itself, reversed (`ObservedAiController.stacksInListOrder`). Before
  2026-12-02 an agent seat whose trigger order Forge AI gave (the `forge-ai` policy's supplier, a fallback, or the
  intended delegation for lists with an entry without a trigger ID) also got Forge AI's list reported first, in the
  wrong order: from 0f37ebf (2026-11-26, the reversed event) to this fix, logs with agent seats on the `forge-ai`
  policy (imitation sets among them) carry a wrong `TriggerOrder` before the right one, and a shadow replaying them
  takes the wrong one ("priority asked; next recorded: TRIGGER_ORDER (skipped)"). Do not use those logs for shadow
  replay; regenerate them. The replay reader stays strict (no skipping of duplicates).
- Copies of spells and abilities are `ObjectCreated` (`SPELL_COPY`, `ABILITY_COPY`), not `CastSpell`.
- A card found in no zone is between zones (Forge fires events in the middle of a move) and keeps its ID; only tokens
  cease to exist. Before this, such a move showed up as the card leaving to `ZONE_NONE` and a new object appearing,
  so `card_id` of `CastSpell` / `PlayLand` was often 0.
- `LogCheck` checks per seat: `CastSpell` before the spell's move to the stack, `PlayLand` before the land's move, and
  every stacked or removed triggered ability announced by `AbilityTriggered` first, once. Per log it checks step
  bundles (Q18): steps numbered from 1 without gaps, the first step's decision ID as the bundle ID, and a `BundleEnd`
  with the step count before the game ends (bundles may nest). `LogDump` prints a log as
  text for debugging.

## Decisions (2026-11-06 plan, section 2)

Every choice of an agent seat goes to agent-core except a few recorded intended delegations; the full list of
Forge's decision methods and their handling is `docs/player-controller-methods.md`.

- Casting and activating go through Forge's human play path (`PlaySpellAbility`, 601.2): modes, X and optional or
  alternative costs, targets, then costs. A choice with one possible outcome is made without asking.
- Mana (2026-11-06): no auto-tap. Mana abilities are priority actions (they count for the Q14 stop rule); a spell or
  ability is a priority candidate only when the pool and its non-mana costs can pay it (`ManaPayments`, X at its
  smallest, cost reductions at their largest). Payment is one MANA_PAYMENT request per step (Q18: a step bundle, below): which pool mana (grouped
  by color, source and restriction), or 2 life for a Phyrexian shard; a step with one possible outcome is paid without
  asking. A cost paid while something resolves (605.3a: Spell Pierce, ward) may also activate mana abilities and may
  stop unpaid. The request context carries the spell being cast (targets, X) and the mana paid so far. Spells the pool
  cannot pay but the seat's sources could are listed as `Observation.potential_casts` (approximate).
- Forge may put the same `Mana` object into the pool twice ({C}{C} from Eldrazi Temple); the checks remove one
  occurrence per use.
- Triggers: the order (TRIGGER_ORDER over the IDs issued when they triggered, first picked resolves first), "you may"
  triggers (yes/no when they resolve), and their targets and costs (like a cast). Copies keep Forge's order.
- Choices while resolving (cards, entities, yes/no, numbers, modes, counters, replacement effects, opening-hand
  actions): CHOOSE_CARDS / CHOOSE_OPTION. Cards the chooser cannot see yet (a search, the top of the library) are first
  shown to it in its own stream (`CardRevealed`, LOOKED_AT). Scry and surveil: which cards leave the top, then the order
  of each pile (top to bottom).
- Sideboarding: one (in, out) swap per SIDEBOARD request, "done" being `PassCandidate`, at most 15; each request lists
  what the changed deck allows (Q18). Forge AI opponents keep their main deck. Each match plays copies of the decks,
  since Forge changes the registered deck in place. The match context lists the opponents' cards seen in earlier games.
- The order cost reductions apply in (601.2f; Forge `chooseSingleStaticAbility`, called by `CostAdjustment.adjust`
  once per reduction with the ones left; 2026-11-10 decision). A call is on a real payment only between
  `AgentPlayerController.payManaCost` (outside the adapter's own checks, `checkingCosts` false) and the start of
  `applyManaToCost`: that is where Forge's `PlaySpellAbility.payManaCost` adjusts the cost it then pays. Every other
  call (the castability and look-ahead checks, Forge's test payments, Forge AI estimates on the agent seat's behalf)
  only computes a cost: it gets Forge AI's pick (the first), is counted, and is neither a decision nor a delegation.
  Before a real payment the adapter runs Forge's cost adjustment in test mode once per order of the reductions, with
  the order scripted through the same method: one reduction, or the same final cost for every order, needs no choice;
  different final costs are a CHOOSE_OPTION over the distinct final costs (orders with the same result are one
  candidate), and Forge is then answered with an order that gives the chosen cost. No proto change.
- Step bundles (Q18, 2026-11-07): a multi-choice whose candidates change with earlier picks (mana payment,
  sideboarding) is one request per step, each with `DecisionRequest.bundle` (ID = the first step's decision ID, step
  from 1); the log closes it with `BundleEnd` (step count, `completed`: false only when it was cut short, by an
  unintended fallback, or a cast payment with no way on). A cost paid during resolution that nothing left can finish is
  completed (the cost is not paid). A multi-choice with a fixed candidate list stays one request with `steps[]` (Q9).
  Shards carry `bundle_id` and `bundle_step`.
- Naming (deck item 6): NAME requests; card names from both players' 75, creature types from the seat's 75.
- Combat damage among several recipients (deck item 3): DAMAGE_ASSIGNMENT, one request per recipient in entity ID
  order, 0 .. min(lethal, left), the rest automatic; the context carries lethal damage and Forge AI's own division.
- Control of another player (deck item 4): `acting_seat` on the requests made for the controlled player;
  `PlayerState.controlled_by_seat`. An opponent controlling an agent seat plays it with Forge AI and nothing is asked.
- Refusals (deck item 1) are recorded with the engine's reason and a kind: ignored constraint (fails RandomGames),
  missing constraint (a pair rule the request could not state, or a priority candidate that turned out not
  playable), engine bug. A refused priority action is asked again with the refusal (Q15, a safety net); after three refusals, an
  unintended fallback and a pass. Since 2026-11-10 every refusal counts as an adapter defect (target 0); the
  2026-11-08 workaround that left a refused action out of the re-ask was removed (candidates must not depend on
  history: fingerprint L3).
- Unless costs (2026-12-03, protocol 34): a cost paid while something resolves ("unless", 605.3a; Forge's
  `payCostToPreventEffect`: every `UnlessCost$`, ward, Echo and "pay or sacrifice") that has a part other than mana is
  CHOOSE_OPTION `payUnlessCost` (do not pay / pay), asked before any part is paid and only when every part can be paid.
  Before, `answerPayCostToPreventEffect` paid it outright: a shock land always entered untapped, also at 2 life
  (forge-ai-weakness 12-03). A cost of mana alone stays `payOrNot` (mana payment A′), a zero cost `confirmPayment`.
  Forge AI's answer (the imitation teacher's label) is `willPayUnlessCost` and `canPayCost`. The request names the
  replacement or ability by its paragraph key (a replacement effect's own ability is keyed by the replacement's
  paragraph), the mana part in `mana_cost` and the other parts in `DecisionContext.unless_cost` (kind, amount).
  Encoder 10 does not read `unless_cost` (kept in the logs for a later encoder): the key fixes the amount for every
  unless cost of the four decks (shock lands 2 life, Sink into Stupor's land 3 life, Ob Nixilis' discard 1, Theorist's
  Sanctum's behold 1). **Known limit:** Wrath of the Skies' `PayEnergy<Y>` has a variable amount the key does not carry;
  the network sees the key and the energy counter only. Imitation sets recorded before this fix have no such
  decision (the teacher always paid); they were not regenerated (coordinator, 12-03).

## Not done / approximate

- Intended delegations kept in phase 1 (2026-11-07, counted by AllPairings, not moved): the order cost parts are paid
  in (`orderCosts`), the uncommon forms of non-mana costs (`cost:*`), dividing damage among targets as a spell is cast
  (`chooseTargetsFor(divided)`).
- Collect evidence (12-02, Detective's Phoenix): the evidence cards are chosen by a total mana value, which card
  choices cannot state yet, so Forge AI picks them as a recorded intended delegation (`cost:CostCollectEvidence`).
  Before 12-02 this choice was answered silently. A "total MV >= N" constraint is a stage-2 design change, with convoke.
- New targets for a copy or a redirect (`chooseNewTargetsFor`) is a TARGET decision since protocol 11
  (`DecisionContext.new_targets`, the current targets in `DecisionContext.targets`): min = max = the number of
  current targets (707.10c), the candidates are the targets legal now, and choosing the current ones keeps them.
  Delegated, Forge AI keeps them when they are all still legal, else picks new ones as its own copy logic does
  (`chooseNewTargetsForCopy`). Not asked when fewer legal targets than the count exist (the targets are kept). A
  divided spell keeps its targets and division (`chooseNewTargetsFor(divided)`, an intended delegation). The
  `ResolutionChoice` reports the targets the ability has afterwards, kept ones included (before protocol 11: an
  empty list for kept targets).
- Mana-only priority stops (3단계 기획 쟁점 3, 2026-11-16): when the potential-cast list is empty (nothing more mana
  could pay for), mana abilities that only make mana are left out of the priority candidates; a stop left with pass
  alone is an auto pass. "Only make mana": the only cost is {T} (a filter land's mana cost keeps it), no sub-ability, and the source has no Taps /
  TapsForMana / ManaAdded trigger (`AgentPlayerController.manaOnly`; painlands, sacrifice, life, tapping another
  permanent stay candidates; `MANA_WITH_SIDE_EFFECTS` lists exceptions by name, empty for the target decks). Shared
  code, so the shadow's L3 fingerprint sees the same list. Counted per game (`DecisionStats.manaOnlyFiltered`,
  `manaOnlyStopsSkipped`, AllPairings line); the runner's candidate check skips these abilities.
- **Mana payment A′ (protocol 30, 2026-12-01)**: mana-only abilities are no priority candidates; castability counts the
  mana sources a payment may activate; `applyManaToCost` asks which kind of source pays next. `docs/mana-payment.md`.
- Moving mana-source choice into cost payment (user directive 2026-11-30, implemented 2026-12-01 as A′ above): survey report
  `E:/magicdosa-runs/metrics/mana-payment-survey-1130.md` (exception list for the three decks; Broodscale, retired to `decks/retired/`, in an appendix; the places in
  `legalActions` / `manaOnly` / `applyManaToCost` / `ManaPayments` / decision-layer mapping / search features that
  change, payment candidate counts). No Forge change is needed; gaps are upstream candidate 24. Measuring tool:
  agent-core test tools `ManaPaymentSurvey`.
- Castability is a greedy check of the pool and does not run the payment on a copy; the sampled check found no
  omission so far. X and the other values announced while casting (601.2b; March of Otherworldly
  Light: the number of white cards to exile, then X) are offered only where the whole cost can still be paid with
  the values announced so far and some value of each announcement still to come (non-mana costs payable, the pool
  pays the adjusted mana cost), whichever order Forge asks in. The cards an exile-from-hand cost uses, also in the
  "other than this card" form (Card.White+Other: March, Solitude's evoke; Card.Blue+Other: Force of Negation), are a
  CHOOSE_CARDS request with the announced count (2026-11-10).
- Reveals come from Forge's card visibility (`CardView.canBeShownTo`) and from what a seat is shown (its controller's
  `reveal`, or a choice among hidden cards); a card Forge shows only in a dialog without changing its visibility is
  covered only through those two paths.
- Effect durations are mapped from the creating ability's `Duration` parameter (default: until end of turn); a shield
  is an effect card with a replacement effect. An effect a game rule makes (the adventure exile) has no ability key.
- Library knowledge: a card put into a library is located from the end it went to (upper half: top); several put on
  the bottom in an order the seat did not choose are a group. Positions are counted from the real library at each
  observation, so cards put above or below a known card shift it as the seat would expect.
- Log replay (Q19, decided 2026-11-07): in phase 1 replay means the agent seats are scripted from the log and the
  Forge AI opponent reruns on the same seed; the Forge AI baseline keeps its own play path. Replaying the opponent
  comes in phase 2 as event-log replay, reusing the shadow game's re-apply of the turn's event stream.

- **Rebuilt exile permissions (2026-12-03, audit-adapter P3/A1):** a rebuild (recovery 2) re-marks plotted cards from the
  record (`ShadowRecovery.plotted`) and an effect resolved again remembers the objects the snapshot shows it affecting. An
  adventure's exile is still a gap: its effect comes from a replacement effect that `SnapshotBuilder.resolveEffect` does
  not find by the effect's ability key (Brazen Borrower, Izzet sideboard). After a rebuild in such a turn the recorded
  cast of the creature from exile is "not found", which ends in recovery 3.
- **Identity swaps (2026-12-03, audit-adapter P1/T1):** a swap moves with the object what remembered it, what exiled it
  (exiledWith and the exiler's list, exiledBy, exiledSA), foretold, plotted and the turn it entered its zone.

## Protocol 9 and the shadow game (phase 2, 2026-11-10)

`ShadowGame` (agent-core) is split by concern since 12-05, behaviour unchanged. The driver, the record cursors and the two
inner classes that answer the seats (`Client`, `Replay`) stay in `ShadowGame`. `ShadowSearchBridge` (anchor copy, tree
reuse, the search of a request), `ShadowLibrary` (library tops, shuffles, library searches), `ShadowIdentity` (shown
identities, reveals, identity trades), `ShadowRecovery` (turn-start checkpoint, recovery ① restore, rebuild, recovery
stage) and `ShadowCompare` (comparisons, no state) hold the rest and reach it through `shadowGame`. This state is not
copied by `StateCopy`: `ShadowRecovery.restore` puts chosen fields back by hand, and `ShadowStateCensusTest` pins what
it does to every field (a new field fails until it has a row).

- `ResolutionChoice.values` (`ChoiceValue`: flag / number / text) carries the public part of a choice made while
  something resolves: chosen objects, modes (oracle order), numbers, colors, counter kinds, yes/no; scry = how many
  on top; surveil = the cards put in the graveyard + count on top; order into a library = count only; damage
  division = recipients + amounts. Every public choice is reported once, from a `final` wrapper per method in
  `ObservedAiController` that calls `answerX(...)` (overridden by `AgentPlayerController` and `ReplayAiController`).
  Not reported: choices with one possible answer, choices Forge AI asks while it weighs its own action (`weighing`),
  and choices asked while another choice is being answered (`answering > 0`).
- Fixes found by the shadow, in the real adapter: `ActivateAbility.source_id` is the source's ID when the activation
  began (a fetchland sacrificed as a cost); special actions (a companion put into hand) emit `ActivateAbility` with
  `ability_id` 0; `cost_ids` is filled (the cards a cost used, by their ID before the cost moved them);
  `MatchContext.starting_seat` comes from the game start; a privileged record is written at every turn-start snapshot.
- `SnapshotBuilder` (adapter): a Forge game from a turn-start snapshot (+ the privileged record for hidden cards).
  All cards of a seat are created in the order of their first entity ID (Forge breaks ties between equal cards by its
  card ID), then placed and put in the real zone order; the companion effect is rebuilt. Other effects (lasting
  effects, delayed triggers, exile links) are gaps, counted per kind.
- `ReplayAiController` (adapter): the other seat in a shadow game. Recorded actions, attackers, blockers, trigger
  order, mulligans and public choices come from the stream (`ReplaySource`). For a recorded cast or activation Forge
  AI chooses first (same state, same action its own way); otherwise the action is played the human way with the
  recorded targets, modes, X and cost cards (`RecordedCost`), and the recorded mana sources are activated inside the
  payment. Library arrangements take the real order where the source knows it (verification 1).
- `StateCopy` (adapter): reflective copy of a plain object's fields (our session, the controllers) for the shadow's
  turn-start checkpoint, next to Forge's `GameMemento`.
- The shadow game itself is agent-core `magicdosa.agent.shadow.ShadowGame`; harness `ShadowCheck` (agent-core test
  sources) runs it over a folder of gate logs (verification 1: hidden information from the privileged records) and
  reports by pairing (first try, after recovery).
- When Forge AI of the other seat, weighing its own action, test-pays from an agent seat's pool
  (`chooseManaFromPool` on the agent's controller, refunded at once), the agent is not asked: intended delegation
  `chooseManaFromPool(estimate)` (2026-11-11). It is not a choice in the game, and a shadow (whose replayed seat does
  not weigh) could never ask it.
- Several Forge games running at the same time in one JVM affect each other (Forge's global SpellAbility / Trigger /
  StaticAbility / ReplacementEffect ID counters are not thread-safe, and abilities compare by that ID): a parallel
  gate run on threads is not reproducible on one thread, and real games of it lost triggers. Measurements of the
  shadow use one JVM per pairing: `AllPairings ... --workers N` starts one `PairingWorker` JVM per pairing, N at a
  time (each with its own agent-core connection by the agent spec), and `ShadowCheck <dir> --workers N` one JVM per
  folder of logs; results come back by file and are reported together. `--threads` remains for comparison only and is
  marked not valid for a verdict. Sizing (16 x 10, 8 workers): runner worker peak heap ~1.0 GB, ShadowCheck worker
  ~1.1 GB (both -Xmx2g), agent-core -Xmx1g.
  Harness `ReplayCheck` replays a gate run's logs on one thread and lists the matches that differ. Open question for
  the runner and agent-core (see the phase-2 report).

## Fields and events (2026-11-06 plan, section 3)

- Chosen modes (0-based, oracle order) in `CastSpell`, `ActivateAbility`, `TriggeredAbilityStacked` and stack items.
- Mana (Q6): the pool in the observation (color, source, restriction in the card's words, persistent);
  `ManaAdded` / `ManaSpent` / `ManaPoolEmptied` from a diff of each pool at every look (Forge's pool event does not
  say which mana); `ActivateManaAbility` for mana made as a priority action or while paying during resolution.
- Effects (Q5, `GameFacts`): Forge's effect cards (lasting effects, shields) and registered delayed triggers (read from
  `TriggerHandler`'s private list) get IDs; `EffectCreated` / `EffectEnded`; `effects_provided = true`, so turn-start
  snapshots carry the effects that outlive the turn; a delayed trigger that fires carries `effect_id`.
- `GameEndReason` from the loser's loss reason (life, poison, decked, card effect, concede) or a card that wins.
- Designations (Q13): monarch, initiative, city's blessing, Ring tempted, dungeons completed; `DesignationsChanged`.
  Energy and the like are player counters.
- Library positions (E3): `GameObject.library_position` (from top, from bottom, bottom group) for cards a seat knows,
  with the card named; `LibraryArranged` for scry and surveil (counts for every stream, where each card went for the
  seat that arranged them); a shuffle ends the knowledge.
- Reveal targets (Q10): when a seat sees a hidden card, every stream hears of it; the card is named only in streams
  of seats that saw it. `LogCheck` fails a stream that names a card its seat did not see, and checks every stated
  library position against the real order recorded with the request. `harness.RevealCheck` (self-play) requires the
  fact "the opponent saw this card of yours" to appear.
  Looks at library cards (Q10 changed 2026-11-14, user decision: every look, not once per object): each time a seat
  looks at cards in a library (a dig, Narset's top four), every stream gets a LOOKED_AT reveal naming the objects, also
  for objects that seat looked at before; the identity still goes only to streams of seats that saw the card. Which
  objects a dig took is public, and a look repeated at a card seen before shows where it is now. Outside libraries a
  look is still told once per object.
- Tokens (Q3): every token the four decks of the 11-29 lineup (Esper Blink and Broodscale now in `decks/retired/`) make maps to a Scryfall token oracle_id (the table builder now also knows
  Empower's Jace token). A token that does not gets `token_fallback` (the ability that made it + its place in that
  ability's token list) and is listed by RandomGames instead of counting as unmapped.
- Hello carries match_id and game number (checked).

## Pre-gen0 audit fixes (protocol 26, 2026-11-29)

From the adapter audit (`E:/magicdosa-runs/metrics/audit-pre-gen0/adapter.md`):

- B1: `Observation.objects` lists each library in entity ID order, never in its real order (before: top first, so the
  repeated-field order exposed both libraries, also after shuffles). A known place is only in `position` /
  `library_position`; the real order is `Privileged.libraries`, which is also where `SnapshotBuilder` takes it from.
  `LogCheck` fails an observation whose libraries are not in ID order; `ObservationLibraryOrderTest` (agent-core tests).
- S1: a card cast from exile under a may-play permission (Quantum Riddler after warp, Brazen Borrower on an adventure,
  a card Expressive Iteration exiled) was offered twice with the same candidate and cost; the repeat is left out
  (`PriorityWindow.withoutRepeats`; two actions with one candidate but different costs are kept and noted).
  Pool mana groups are merged by what the seat sees (two gone sources both showed as source 0). `LogCheck` fails a
  request with two identical candidates.
- S3: simultaneous entries that are copies nothing tells apart (replicate: Consign to Memory's copies get new targets
  only after they are stacked) go on in Forge's order without a choice. Other lists with an entry that has no trigger
  ID stay an intended delegation (`orderSimultaneousSa`), now on AllPairings' watched list (target 0).
- S4: when the shadow Forge AI's priority action is not among the candidates and pass stands in for it, the answer's
  step has `DecisionStep.substituted` (shard column `not_teacher_choice`, read by `magicdosa.imitation`); the session counts it as the
  delegation `chooseSpellAbilityToPlay(shadow Forge AI, substituted)`, and imitation data leaves such steps out of the
  policy target.

- B2 (user approval 2026-11-29): entity IDs carry no information about hidden cards.
  - The cards a game starts with get their first IDs in an order keyed by a secret salt (SHA-256 of the session
    seed, never sent; `EntityIds.orderKey`), not the decklist: the same seed gives the same IDs.
  - At a shuffle every card of the library gets a new ID in the same kind of order, and no stream is told a card's
    previous ID (`LibraryShuffled.ids`, no ZoneMove).
  - A library card Forge still lets a seat look at from before the shuffle is hidden from that seat again
    (`SeatKnowledge.staleLook`).
  - Tokens and spell copies keep Forge's creation order; other moves found together keep ascending previous ID (their
    previous IDs are given, so the order says nothing more).
  - The shadow takes the real re-issue from the stream (`LibraryIdentity.recordedShuffle`, identities from the
    privileged record in verification 1).
  - `SnapshotBuilder` creates cards in the engine's creation order recorded in `Privileged.creation_order`; a belief
    sample without it falls back to the first entity ID.
  - Choices among a set of cards (search, effect, cost, sacrifice, discard, delve) list their candidates by entity ID
    (`AgentPlayerController.byEntityId`): Forge lists them by its card IDs (the decklist), which the shadow cannot
    know for cards it has not seen created (verification 2). Lists whose order means something (the top of a library,
    a hand, an order to put cards in) keep the engine's order.
  - The shadow's re-issue pairs its library cards (by Forge card ID) with the real new IDs in the real creation order
    where the privileged record gives it (verification 1), so the same card gets the same ID.
  - Verification 2 (live): cards the shadow puts on top for a later look (a surveil, a dig) take the identities the
    real stream names for them right away (`ShadowLibrary.shownOnTop`): after a re-issue the shadow no longer knows which
    new ID is a card it saw go in, and the reveal's identity swap would come after the effect already holds its cards.
  - `EntityIdOrderTest`.

## Results (2026-11-02, IzzetProwess random vs EsperBlink Forge AI)

In-process stand-in for agent-core (before the gRPC server):

- RandomGames 1000 matches / 2198 games, 53 min: unintended fallbacks 0, refusals 0, protocol errors 0, unmapped 0.
- AdapterDeterminism 20 matches: identical 20, different 0.
- LogReplay 10 matches: identical 10, 967 decisions replayed.

Over gRPC with a spawned agent-core JVM (protocol 4):

- RandomGames 1000 matches / 2203 games, 53 min: unintended fallbacks 0, refusals 0, protocol errors seen by agent-core 0,
  unmapped 0; agent-core answered 112021 decisions.
- AdapterDeterminism 20 matches (a fresh agent-core per run): identical 20, different 0.
- LogReplay 10 matches: identical 10, 967 decisions replayed.

Protocol 5 (trigger IDs at trigger time, actions before their state changes, LogCheck order rules), 2026-11-06:

- RandomGames 100 matches / 220 games with logs, 6 min: unintended fallbacks 0, protocol errors 0, unmapped 0, log
  problems 0.
- AdapterDeterminism 20 matches: identical 20, different 0.
- LogReplay 10 matches: identical 10, 967 decisions replayed.

Protocol 6 (section 2: every choice to agent-core, pool-only mana, sideboarding, naming, damage division, control of
another player), 2026-11-06:

- RandomGames 100 matches / 202 games with logs, 4 min: unclassified decisions 0, unintended fallbacks 0, refusals 0,
  protocol errors 0, candidate omissions 0 in 48 sampled checks, unmapped 0, log problems 0. agent-core decided 15734
  times (priority 10399, choose cards 1315, sideboard 1509, mana payment 260, ...).
- AdapterDeterminism 20 matches: identical 20. LogReplay 10 matches: identical 10, 1669 decisions replayed.
- ControlTurnCheck 10 matches (Broodscale vs EsperBlink): 173 decisions with acting_seat, fallbacks 0, log problems 0.
- All 16 deck pairings x 5 matches: PASS except the Azorius pairings that make the Jace planeswalker token (unmapped
  token, section 3).

Protocol 7 (section 3: modes, mana pool events, effects, end reasons, designations, library positions, reveal targets,
token fallback), 2026-11-07:

- RandomGames 100 matches / 202 games with logs (incl. the reveal and library-position log checks): unclassified 0,
  fallbacks 0, refusals 0, protocol errors 0, candidate omissions 0 in 48 checks, token fallbacks none, unmapped 0, log
  problems 0. Also PASS: IzzetProwess vs EsperBlink 20, AzoriousControl vs EsperBlink 20, AzoriousControl vs Broodscale 10.
- RevealCheck (EsperBlink self-play) 20 matches: 726 own hand cards reported as seen by the opponent, log problems 0.
- AdapterDeterminism 20 matches: identical 20. LogReplay 10 matches: identical 10, 1669 decisions replayed.

Sections 4 and 5 (summaries and runs/, safety cap, all pairings, encoder 2 and shards), 2026-11-07:

- AllPairings 16 pairings x 5 matches with logs: all PASS (runs/2026-11-07-AllPairings-5/summary.txt).
- RandomGames 100 matches / 202 games with logs and shards: PASS; 51.5 priority requests per game (51% with an action
  other than pass and mana abilities), 1.44 s/game, 0.37 ms/decision waiting for agent-core, safety caps 0; 202 shards,
  16003 rows, vocabulary misses 0; every shard reads and batches in Python.
- AdapterDeterminism 20/20 identical, LogReplay 10/10 (1669 decisions). agent-core tests 9, Python tests 5: pass.

Phase-1 final gate, protocol 8 / encoder 3 / vocabulary 2 (Q17 rule keys, Q18 step bundles), 2026-11-08:

- AllPairings 16 pairings x 60 matches with logs and shards (runs/2026-11-08-AllPairings-60/summary.txt): PASS.
  960 matches / 2007 games, 0 match errors. Unintended fallbacks 0, protocol errors 0, unmapped names 0, unclassified
  decisions 0, ignored-constraint refusals 0, adapter errors 0, log problems 0 (incl. the bundle rule), safety caps 0.
  Other refusals: 77, all `chooseSpellAbilityToPlay` MISSING_CONSTRAINT for March of Otherworldly Light (asked again).
  Shards: 2007 files for 2007 games, 0 errors, vocabulary misses 0.
- agent-core decided 194299 times: priority 140863, sideboard 15305, choose cards 13151, mana payment 5862, choose
  option 4984, target 4951, mulligan 4026, bottom cards 2019, play/draw 1394, trigger order 1038, declare attackers
  508, declare blockers 108, name 90. DAMAGE_ASSIGNMENT never came up with the random policy; DamageAssignmentCheck
  (Broodscale vs EsperBlink, 20 matches) made 19, PASS.
- Watched intended delegations: `chooseNewTargetsFor` 8, `cost:*` 1090 (CostExile white 954, blue 136),
  `chooseTargetsFor(divided)` 0, `orderCosts` 6466; also `chooseSingleStaticAbility` (order cost changes apply in)
  37427. The run also counted 8 `chooseModeForAbility` delegations that were mode choices with one possible outcome
  (Kozilek's Command, Warping Wail); since fixed (made without asking), Broodscale vs IzzetProwess 60 rerun PASS.
- Priority stops: 140940 requests (70.2 per game), 373490 auto passes, 44% with an action other than pass and mana
  abilities. Throughput: 1.70 s/game, 0.29 ms per decision waiting for agent-core, one match at a time.
- Sampled candidate checks: 1290 run, 0 omissions; 1098 more could not copy the game (agent-core `GameCopier`
  "Couldn't map", e.g. Thief of Existence, Basking Broodscale) and were skipped.
- AdapterDeterminism 20/20 identical, LogReplay 10/10 (1669 decisions), DamageAssignmentCheck PASS. mvn install with
  tests and Python tests (5) pass.
- Fixed on the way (first two gate runs failed): a refused priority action is left out of the re-ask (a refused March
  was chosen again three times: 10 fallbacks); Emrakul's delayed trigger keyed by its creating ability; vocabulary 2;
  match IDs prefixed with the pairing so shard files no longer overwrite each other, and ShardWriter refuses to
  overwrite.

GameCopier copy failures (final-gate finding), fixed 2026-11-10:

- Causes: (1) devoid is a static ability that works in every zone, so devoid cards in the sideboard (Thief of
  Existence, Sowing Mycospawn, Basking Broodscale) register static effects whose source GameCopier did not copy: the
  copier now copies the sideboard zone too. (2) a planeswalker token attacked and then gone (Jace token) stays among
  Combat's attackable defenders, which Forge's Combat copy maps: GameCopier's combat map now gives such a card the
  same id -1 stand-in Forge uses for the attacked-by entries. Both gaps are in Forge's own GameCopier / Combat too
  (upstream PR candidates).
- CopyCheck 16 pairings x 3 matches: 24345 game copies, 0 failed (before: 14683 of 14701 failed in Broodscale vs
  AzoriousControl alone). AllPairings 16 x 5: 235 copies, 0 failed; candidate omissions 0 in 113 checks; PASS.
  agent-core sequential determinism 40/40, AdapterDeterminism 20/20.

No refusals, exile costs and cost-change order (2026-11-10 decisions), AllPairings 16 x 60 on 8 threads with logs
and shards (runs/2026-11-10-AllPairings-60/summary.txt): PASS.

- 960 matches / 2008 games. Refusals 0 (before: 77, all March of Otherworldly Light), unintended fallbacks 0,
  unmapped 0, unclassified 0, log problems 0, protocol errors 0, game copies 0 failed of 2761, candidate omissions 0
  in 1275 checks; shards 2008 files for 2008 games, 0 errors, vocabulary misses 0 (vocabulary 3).
- Intended delegations left: `orderCosts` 6444, `chooseNewTargetsFor` 6; `cost:*` 0 (before: CostExile white 954,
  blue 136); `chooseSingleStaticAbility` no longer a delegation.
- chooseSingleStaticAbility: 32775 cost-computation calls (not decisions), 33 calls in real payments (each with one
  reduction), 0 real payments with two or more reductions, so no order changed a final cost: the decks' reductions
  (March, Emrakul, Boseiju) only reduce their own spell. The planned-order path is in place but did not run.
- Throughput: wall 919 s, 131.2 games/min with 8 threads (sequential: about 38), 3.07 s per game per thread.
- AdapterDeterminism 20/20, LogReplay 10/10, agent-core sequential determinism 40/40, DamageAssignmentCheck PASS
  (DAMAGE_ASSIGNMENT did not come up in this gate run; it did in the previous parallel run).
- Fixed on the way: Thief of Existence's granted "leaves the battlefield" trigger keyed by the paragraph that grants it
  (override); the Eldrazi Scion token ability added to the vocabulary (version 3).
