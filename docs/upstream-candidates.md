# Forge upstream PR candidates

Problems in Forge that we work around in our code. `forge/` is never modified (CLAUDE.md). Each entry: what, where,
evidence, our workaround, the fix we would propose upstream. Newest first.

## 1. Global ability ID counters are not thread-safe (2026-11-11)

- **Where:** `SpellAbility.maxId` / `nextId()` is `++maxId` on a plain `static int`. `Trigger`, `StaticAbility`,
  `ReplacementEffect` and `SpellAbilityStackInstance` work the same way. `Game.maxId` too; we already route game
  creation through `magicdosa.adapter.forge.GameCreation` for that one.
- **Why it matters:** `SpellAbility.equals` / `hashCode` compare only `id`, and `Trigger.hashCode` uses only `id` too.
  Two threads that run `++maxId` at the same time can lose an increment, so later IDs are handed out twice. When both
  abilities end up in one game, two different abilities are "equal". Lists and maps that hold abilities then drop one
  or swap them.
- **Evidence:**
  - Of the 160 matches of an AllPairings 16 x 10 run on 8 threads in one JVM, 47 do not replay identically on one
    thread with the same seeds (`runner/forge` harness `ReplayCheck`).
  - Taking Forge AI's wall-clock limit out (AI_TIMEOUT 600 on every game) does not make the run reproducible.
  - Symptoms in the logged real games:
    - AzoriousControl mirror m7 game 2: an evoked Solitude entered with neither its evoke sacrifice trigger nor its
      ETB trigger, and stayed on the battlefield.
    - Broodscale vs AzoriousControl m2 game 2: Ugin's Labyrinth entered without its imprint trigger.
  - The single-thread replay of the same match does trigger them, and so does the shadow game.
  - The agent-core sequential determinism harness also shows this. Its informational 8-thread line reports 29 of 40
    matches different from the sequential run.
- **Our side (decision 2026-11-11):** run parallel Forge games as separate JVM processes, one game at a time per JVM.
  This applies to the runner, the gates, agent-core and ShadowCheck. We go back to threads once the fix below is in
  the Forge commit we pin.
- **Fix upstream:** `AtomicInteger` counters, or per-game counters.
- **Pinned with our patch (2026-11-29, user decision: a one-time exception to "never modify forge/"):** `forge/` now
  points at a local-only commit, upstream master `6c75e33` plus `forge-patches/0001-*.patch` (per-game ability ID
  counters, per-game `AiCache` kept on the `Game`). No remote has it; `scripts/install-forge.ps1` recreates the same
  hash from `forge-patches/` (see its README). Forge version 2.0.17-SNAPSHOT. Engine label `forge@bb13cb2`.
  - Upstream changes we had to follow: `MagicStack.setResolving` is gone; `chooseCardsToDiscardFrom` takes a
    `DelayedReveal` and DiscardEffect no longer reveals to the chooser (the adapter reveals); `GameCopier` carries
    upstream's copy changes since 87cb532; `MyRandom` is now one random per thread, so `ForgeRandom` points it at the
    seeded stream on every seeded thread (without that, 140 of 160 threaded matches did not replay).
  - A first version kept the per-game `AiCache` stores in a `WeakHashMap<Game, ...>`. The cached values hold the
    game's players, so no game was ever freed and agent-core ran out of a 2 GB heap within a game or two of a real
    search run. The store now lives on the `Game`; `CopyReleaseTest` checks that search copies are freed.
  - Results on this build (seeds 82,000-82,009 and 83,000-83,009 AllPairings, 80,000-80,003 and 80,010-80,011
    HeadToHead):
    - Sequential determinism harness `different=0`; its 8-thread pass equals the sequential run (40 of 40).
      Rebased onto main (protocol 22), six more runs: 3 single-match differences (1 sequential, 2 in the 8-thread
      pass), all the forced-attacker order of section 23, which the old pin has too.
    - AdapterDeterminism 20/20, LogReplay 10/10.
    - AllPairings 16 x 10 on 8 threads of one JVM: every pairing passes, 0 unintended fallbacks, 0 copy failures,
      and `ReplayCheck` replays all 160 matches identically one at a time (73 games/min on 8 threads).
    - Real configuration (HeadToHead, search 1x both sides, gen3-d leaf, live shadow, reproducible mode, Izzet
      mirror, 2 matches = 5 games): two lanes on threads of one runner JVM, each agent-core serving both games,
      against the same matches one per JVM. Every record of all 5 games is the same; only the order of records
      (and of the seat blocks inside `game_over`) differs, because `Set.of` iterates in a per-JVM order. 0 fallbacks,
      refusals, shadow errors, OOM. Wall 862 s threads vs 919 s processes; peak java working set 11.3 vs 11.6 GB
      (other sessions' JVMs included).
  - Entry points that run several games on threads of one JVM today: `ParallelDeterminismHarness`, AllPairings
    `--threads` (still reports FAIL by the 11-11 rule), ShadowCheck `--threads`, HeadToHead
    `-Dmagicdosa.h2hThreads=N`. agent-core serves concurrent games. RandomGames alone and the chain run one game per
    JVM; the chain needs `h2hThreads`, memory settings and a 2.0.17 classpath template to use threads.
  - The 11-11 rule (one game per JVM) stays in CLAUDE.md until the user decides otherwise.

## 2. Two private steps of the game start (2026-11-11)

- **Where:** `GameAction.runPreOpeningHandActions(Player)` and `GameAction.runOpeningHandActions(Player)` are
  private.
- **Our use:** the shadow game rebuilt at the game-start snapshot plays the rest of `GameAction.startGame` itself. It
  calls these two methods by reflection, read-only.
- **Fix upstream:** make them public, or expose a "continue the game start from here" entry point.

## 3. GameMemento cost (2026-11-11)

- **Measured:**
  - Capture takes 25-40 ms per turn start, because of the reflective walk over the game.
  - Restore takes about 12 ms.
  - 16 pairings x 10: 12,901 captures, 38.4 ms each on 8 threads.
- **Our use:** the shadow game takes one capture per turn start.
- **Fix upstream:** a cheaper capture, such as dirty tracking or a cached per-class plan.

## 4. GameMemento restore leaves a stale ability host (2026-11-11, minimal repro still to write)

- **What:** after `GameMemento.restore()`, Solitude's lazily rebuilt evoke `SpellAbility` was hosted by a battlefield
  copy of the card. `Spell.canPlayFromHost` then refused to cast it from hand.
- **Not caused by item 1:** it is also seen in a single-thread run.
- **Our workaround:** `ShadowRecovery.repairHosts()` gives every ability, trigger and static ability of every card its
  own card back as host. It made 4 repairs in 336 games.

## 5. GameCopier / Combat copy gaps (2026-11-10)

- **Sideboard statics:** devoid is a static ability that works in every zone. Devoid cards in the sideboard register
  static effects whose source card the copier does not copy.
- **Combat:** a planeswalker token that attacked and then left (the Jace token) stays among Combat's attackable
  defenders, and the copier fails to map it.
- **Our workaround:** our `GameCopier` copies the sideboard zone, and it gives such a card the same id -1 stand-in
  Forge uses. Details are in `docs/forge-adapter.md`.

## 6. `AiController.orderPlaySa` changes the list it is given (2026-11-11)

- **What:** `orderPlaySa(activePlayerSAs)` sorts by moving entries out of its input. `filterList` calls
  `input.removeAll(...)` on the caller's list, so after the call that list is missing the abilities that were moved.
- **How we hit it:** our decision layer asks Forge AI for its trigger order (`orderSimultaneousSa`), then maps the
  answer back to the list it passed in. The mapping failed (72 unmapped answers in one 16x10 gate run), and the
  caller's list was corrupted on top of that.
- **Our workaround:** Forge AI gets a copy of the list (`AgentPlayerController.orderSimultaneousSa`).
- **Fix upstream:** work on a copy inside `orderPlaySa`.

## 7. `ComputerUtilMana.getManaSourcesToPayCost` pays the cost it is given (2026-11-11)

- **What:** the method plans which sources pay a cost by paying the `ManaCostBeingPaid` passed in. After the call that
  object reads as paid.
- **How we hit it:** our decision layer kept using the same cost object to choose which colour of mana to make next.
  It then saw nothing left to pay and tapped arbitrary lands. Forge AI through our layer won 32.6% of games against
  51.7% for plain Forge AI (16x10); with a copy, 46.0%.
- **Our workaround:** the planner gets a copy (`PriorityWindow.priorityFor`).
- **Fix upstream:** plan on a copy, or document the side effect.

## 8. A Forge AI cast that fails partway keeps the costs it paid (2026-11-13)

- **What:** `ComputerUtil.playStack` checks `ComputerUtilCost.canPayCost`, moves the spell to the stack, and then
  pays with `payComputerCosts`. When the payment fails partway, it calls `GameActionUtil.rollbackAbility`. That puts
  the card back and refunds the mana, but costs that are not mana stay paid. Unless the game-state snapshot
  (`restoreGameState`) is on, sacrificed permanents stay gone and the triggers they caused still fire. The mana they
  made floats. Rule 732.2 asks for a full rewind.
- **How we hit it:** in the Broodscale mirror, Forge AI starts Kozilek's Command or Emrakul, the Promised End and
  sacrifices Eldrazi Spawn tokens for mana. The cast then fails and the card returns to hand with no cast event. The
  shadow game cannot replay a cast that did not happen, so it diverges: the tokens are still there and the mana pool
  differs. In the 16x60 logs, 2 of 147 mirror games had it, 8 decisions in verification ①.
- **Also abilities (2026-11-14):** an activated ability whose payment fails partway leaves no move at all (it was
  never on the stack): an Eldrazi Spawn sacrificed for its mana and the mana floating, no event of an action
  (IzzetProwess-vs-Broodscale, the Spawn targeted by a spell, then sacrificed while Forge AI paid for an ability it
  did not activate; the stack trace of the sacrifice runs through PlayerControllerAi.playChosenSpellAbility and
  ComputerUtilMana.payManaCost).
- **Our handling (2026-11-14):** the Forge AI seat takes Forge's undo mark (`UndoManager.markForRollback`) and a
  session checkpoint before an action that can leave a paid cost behind, and takes the action back when it was
  abandoned (`ObservedAiController.playChosenSpellAbility`, commit 7398386): the game keeps what it paid, nothing of
  the attempt reaches the event stream, and Forge AI does not retry it this turn. 2026-12-12: a mana source whose
  tapping triggers (City of Brass) or whose mana ability has a sub-ability (a painland's damage) counts as such a cost
  too: Forge marks its mana ability not undoable, so a failed payment kept City of Brass tapped and its damage
  (Yawgmoth mirror, Forge AI's Chord of Calling sized X counting a creature it then did not convoke). Several cases first filed here were
  not abandoned actions but a mana ability Forge AI played as its action without a reported event (fixed in
  37a2235).
- **Fix upstream:** check the whole cost, mana included, before paying anything that cannot be undone, or rewind
  fully (snapshot) when the payment fails.

Root-cause analysis of every entry (Forge file:line, minimal repro, scope, fix options, upstream status): `docs/upstream-analysis.md`.

## 9. Undoing a mana ability untaps its source without a tap event (2026-11-14)

- **What:** when a payment is not made, `ManaRefundService.refundManaPaid` undoes the mana abilities that paid
  (`SpellAbility.undo`), and `CostTap.refund` untaps the source with `Card.setTapped(false)`. That fires no
  `GameEventCardTapped`; Forge then fires only a battlefield `GameEventZone` ComplexUpdate. A listener that follows
  tap events misses the untap.
- **How we hit it:** a player declines (or cannot finish) paying No More Lies' {3}; the lands it tapped untap again
  with no event, and the shadow game kept them tapped.
- **Our workaround:** the session keeps each permanent's last reported tapped state and, on a battlefield
  ComplexUpdate, reports the changes that came without a tap event (`ZoneSync.tapsWithoutEvent`).
- **Fix upstream:** untap through the path that fires `GameEventCardTapped` (or fire it in `setTapped`).

## 10. Refunding an unpaid "unless" cost undoes the spell's casting mana (2026-11-14)

- **What:** a spell keeps the mana abilities that paid for casting it in `getPayingManaAbilities()`: Forge clears the
  list before a payment (PlaySpellAbility, "reset is also done early here"), not after. When the spell asks its
  target's controller to pay a cost while it resolves (No More Lies: "unless its controller pays {3}"),
  `payCostDuringAbilityResolve` pays against the same spell ability and, when the payment is not made, refunds with
  `ManaRefundService(sourceAbility)`. That undoes every listed mana ability, the caster's own casting mana included:
  the caster's lands untap (the payer's opponent's), and the mana they made is taken back.
- **How we hit it:** EsperBlink cast No More Lies with Watery Grave; the AzoriousControl player could not pay {3};
  Watery Grave untapped (shown by our report of untaps without a tap event, candidate 9). The shadow game, which made
  the caster's mana before paying, did not list it and kept it tapped.
- **Our workaround:** before a payment while something resolves, our controllers clear the stale list
  (`ObservedAiController.forgetCastPayment`), so a refund undoes only that payment's own sources.
- **Fix upstream:** clear `getPayingManaAbilities()` in `payCostDuringAbilityResolve` before paying (as
  `clearManaPaid()` does for the mana), or refund only the abilities this payment added.


## 11. Forge AI leaves the X it weighed on the ability, and a Charm reuses it (2026-11-16)

- **What:** while Forge AI weighs a spell or ability with X, `ComputerUtilCost.setMaxXValue` sets
  `root.setXManaCostPaid(x)` on the card's own ability object, and nothing clears it if the spell is not cast. For a
  Charm, a later call returns that value ("another mode already decided": `root.getXManaCostPaid() != null`), so an X
  weighed in an earlier priority window, with more or less mana, comes back. Forge AI's target and mode logic run
  during a cast (`doTrigger`, `CharmAi.canPlayWithSubs`) also rewrite the X the cast already announced.
  `ComputerUtilCost.canPayCost` counts whatever X is there.
- **How we hit it:** Kozilek's Command ({X}{C}{C}, Charm). The ability carried X=2 from an earlier weighing, so the
  cost check said it could not be paid while the same check on a fresh ability said it could. During a cast that
  announced X=0, Forge AI's target logic set X=5 and the payment failed ("could not be played", 104 refusals in one
  pairing of the layer gate, and casts the live shadow refused).
- **Our workaround:** the potential-cast check runs with no X (`PriorityWindow.payableWithMoreMana`); target
  and mode delegations during a cast put the announced X back (`keepingX`).
- **Fix upstream:** weigh X on a copy of the ability, or clear it when the AI decides not to play the spell; never
  overwrite the X of a cast in progress.

## 12. Forge AI decisions have no work budget, only a wall-clock limit on some (2026-11-24)

- **What:** `Game.AI_TIMEOUT` bounds only `AiController.chooseSpellAbilityToPlay` (a `FutureTask` waited on by wall
  clock). Attack and block declarations (`AiAttackController`, `AiBlockController`) and the other answers have no
  limit at all, and a wall-clock limit makes a decision depend on machine load (not reproducible).
- **How we hit it:** phase-2 gate fin4, Broodscale mirror m9-g2: the shadow's Forge AI did not answer an attack
  declaration with about 18 possible attackers within 10 minutes under the gate's load. Not reproduced: CombatProbe
  (agent-core bench) measured at most about 1.9 s for 18 attackers and 0.9 s for blocks on copies, growing about
  quadratically, and LiveReplay of the log answered at once.
- **Our workaround:** agent-core's hang safeguard (`magicdosa.shadowHangMs`, never a decision input) ends the stuck
  threads and restarts the shadow; the decision is search skipped and the game marked outside the reproducibility
  guarantee. A budget inside Forge AI needs a Forge change, deferred (2026-11-24 directive).
- **Fix upstream:** a deterministic work budget (nodes or steps) for Forge AI's searches and combat weighing, with
  the wall-clock timeout as an outer safeguard only.

## 13. GameCopier puts the original Mana objects into the copy's pool (2026-11-25)

- **What:** `forge.ai.simulation.GameCopier` copies each player's mana pool with
  `newPlayer.getManaPool().addManaNoEvent(m)` for the original `Mana` objects. Their player and source card stay the
  original game's. Spending that mana in the copy counts it on the original player: `MagicStack.add` ->
  `Player.addExpentThisTurn` runs a `ManaExpend` trigger on the original game's `TriggerHandler`, so the original game
  holds the copy (and the copy's spending changes the original's state).
- **How we hit it:** agent-core's search (thousands of copies of the shadow game) ran out of heap: copies stayed
  reachable from the shadow's waiting triggers until it ran them.
- **Our workaround:** our `GameCopier` copies the pools after the cards, as new `Mana` of the copied player with the
  copied source card and mana ability; search counts any simulation that still changes the source's waiting triggers.
- **Fix upstream:** the same in Forge's `GameCopier` (copy the pool once the cards are mapped).

## 14. GameCopier drops a card's plotted state and the turn it entered its zone (2026-11-25)

- **What:** `forge.ai.simulation.GameCopier` builds each card anew and adds it to its zone; adding stamps the copy's
  current turn as the card's turn in zone, and the plotted flag is not copied. A plotted card in exile is therefore
  neither plotted nor "entered before this turn" in the copy, so the copy never offers casting it by plot
  (`GameActionUtil`: `isPlotted() && !enteredThisTurn()`). Any other "entered this turn" check reads the copy's turn.
- **How we hit it:** search roots where the real game offered `cast_method plot` (Slickshot Show-Off) failed every
  simulation: the copy's priority candidates lacked the plot cast.
- **Our workaround:** our `GameCopier` copies `turnInZone` for every card and sets the `plotted` field directly
  (`setPlotted(true)` runs a BecomesPlotted trigger).
- **Fix upstream:** copy `turnInZone` and the plotted flag (without the trigger) in Forge's `GameCopier`, as
  `CardCopyService` does for LKI copies.

## 15. Where a search simulation's time goes inside Forge (2026-11-25, measurement only)

- **What:** after our own overhead was removed (`docs/search-perf.md`), most of an agent-core search simulation (a
  copy of the shadow game played to the start of the next own turn) is Forge's work. JFR shares of the search
  thread (R30 root set, 5857 samples):
  - `Card.getAllPossibleAbilities` calls `SpellAbility.canPlay` for every ability on every priority check, from both
    `ComputerUtilAbility.getSpellAbilities` callers (our candidate building and `AiController.getSpellAbilityToPlay`):
    8.1%; the whole of `getSpellAbilities` 15.5%.
  - `GameAction.checkStaticAbilities` on every state-based check: 8.9%; within it `Card.getHiddenStaticAbilities`
    builds a new `FCollection` for every card on every pass (samples land on the inlined `isSuspected`): 4.3%.
  - `forge.ai.simulation.GameCopier` / our `GameCopier`: `CardFactory.getCard` rebuilds each card from its script
    (`readCard`, `buildAbilities`) for every card of every copy, libraries included: 9.3%.
  - `GameStateEvaluator.getScoreForGameState` copies the game and plays the coming combat on every call (one call per
    seat per leaf): 3.9%.
- **How we hit it:** search costs about 50 simulations per decision at the 1x budget; each simulation's time is the
  sum above.
- **Our workaround:** none (no Forge patches); the parts on our side are done.
- **Fix upstream:** cache the abilities a card can play between state changes; avoid the per-card allocation in
  `getHiddenStaticAbilities` (return an empty view when there is nothing); a card copy that clones the built
  abilities instead of reading the script again.

## 16. GameCopier's stack copy casts the spells again (2026-11-26)

- **What:** `forge.ai.simulation.GameCopier.copyStack` puts each spell on the copy's stack with `MagicStack.add`, which
  treats it as a new cast: it runs SpellCast / SpellAbilityCast triggers (prowess triggers a second time), adds the
  spell to the turn's cast list and counts it for its caster. The copy's cast list is otherwise left empty
  (`// TODO update thisTurnCast`), so "spells cast this turn" in a copy counts only the spells on its stack.
- **How we hit it:** search priority roots with only a spell on the stack (its prowess triggers already resolved)
  failed every simulation: the copy first asked to order two new prowess triggers.
- **Our workaround:** our `GameCopier` suppresses all triggers while it puts the stack back. The cast list is not
  rebuilt yet (spells cast earlier in the turn are missing in a copy).
- **Fix upstream:** add the copied stack entries without the cast bookkeeping (or suppress triggers around it), and
  copy the turn's cast list.

## 17. Where a search simulation's time goes, late-game boards (2026-11-26, measurement only)

- **What:** the gate-1 step-1 run (Izzet mirror, plain Forge AI rollout, 1x budget) measured 111 ms per simulation
  under load: copy 9.8, leaf value 15.9, and about 83 ms of Forge game loop to the horizon. A JFR profile of one of
  its games replayed in full (`SearchReplay`, `w21-g1`, 62 searches, 1896 simulations, 10447 samples of the search
  thread plus Forge AI's evaluation threads) puts that time in Forge:

  | Part (share of the simulation samples) | Share |
  | --- | --- |
  | Forge AI's own play in the rollout | 42.5% |
  | of which on `Game AI Eval` threads (`AiController.chooseSpellAbilitiesToPlayFromList` starts a new thread for every priority decision and waits on it) | 22.6% |
  | Game rules (stack resolution, state-based checks, phase begin) | 34.2% |
  | Our decision layer (the tree part of a simulation: candidates, events, IDs) | 8.6% |
  | Copy (our `GameCopier`; `CardFactory.getCard` per card 6.9%) | 7.4% |
  | Leaf value (`GameStateEvaluator`: a copy and a combat simulation per seat) | 7.2% |

  Hot spots across those parts (a sample counts for every frame in its stack):
  - `Game.copyLastState`: an LKI copy of every card on the battlefield and in the graveyards (`CardCopyService.getLKICopy`
    with `CardView` updates) on every stack resolution and loop step: 11.8%.
  - `GameAction.checkStaticAbilities` on every state-based check: 13.3%; `Card.getHiddenStaticAbilities` (a new
    collection per card per pass) 5.1%.
  - `ComputerUtilAbility.getSpellAbilities` / `Card.getAllPossibleAbilities` (every ability's `canPlay` on every
    priority check): 11.8%.
  - View upkeep in a headless copy: `CardView.updateState` 6.5%, `Player.updateZoneForView` (re-collects the whole zone
    and the flashback view after every card added or removed) 2.2%.
  - Forge AI: `ComputerUtil.aiLifeInDanger` 6.5%, `AiBlockController.assignBlockersForCombat` 6.2%.
- **How we hit it:** a 1x search costs about 36 simulations per decision; 4x four times that.
- **Our workaround:** our `GameCopier` fills each library in one call instead of a `Zone.add` per card (identical
  searches, -3% thread CPU per simulation). Nothing else on our side is large (the decision layer's share is the
  tree part, which the walk needs). Options that change what a search evaluates (horizon, leaf value) are measured
  in `docs/search-perf.md` for the user to decide.
- **Fix upstream:** a pooled or same-thread evaluation for Forge AI's priority decision when no time limit applies;
  LKI copies made only for the cards an effect reads (or copy-on-write); a way to turn off view upkeep for simulation
  copies (`markAsSimulationCopy` games have no UI); the items of 15.
- **Copy cost note (2026-12-01, copy-cost study, `E:/magicdosa-runs/metrics/copy-cost-study-1201.md`):** with the
  network leaf a copy is about 21 ms and 5.9 MB, 80-88% of it `CardFactory.getCard` re-reading every card's script
  (library 44-49%, sideboard 18-22% of the copy). Our side now leaves unreachable sideboards out (`SideboardReach`,
  copy -19%). Cloning cards from per-thread prototypes (tried, then removed) gave the same searches but made a copy
  22% slower: it has to work around Forge's copy path, and `copyFrom` costs about what the script read does. Upstream
  could offer a cheap **card clone API** (a fresh, game-bound copy of a card as
  `getCard` would build it, without reading the script):
  - `CardState.copyFrom(source, lki=false)` leaves traits pointing to the source's card state (`copyHelper` sets
    `cardState`), resets `mapParams` to `originalMapParams` (parameters added after parsing, e.g. a keyword
    ability's, are lost), shares the final `SpellAbility.pipsToReduce` list with the source, shares lazy static and
    replacement effect views, and skips abilities built while the card was made (a land's `landAbility` and
    `landManaAbilities`, `permanentAbility`, saga/adventure rules effects).
  - ability IDs come out in another order than `getCard`'s (copy order instead of parse order), and the four per-game
    ability counters have no public read or advance.
  A public clone (or read/advance for the counters) would let Forge's own `GameCopier`/`GameSimulator` copy without
  re-parsing too. Note only; no patch.

## 18. No public way to score a board without GameStateEvaluator's combat simulation (2026-11-26)

- **What:** `GameStateEvaluator.getScoreForGameState` always copies the game and plays the coming combat
  (`simulateUpcomingCombatThisTurn`) when the active player has creatures; the board score alone
  (`getScoreForGameStateImpl`) is private.
- **How we hit it:** the search's leaf value is Forge's score of the board as it stands since 2026-11-26 (the combat
  simulation cost 2-49 ms per leaf, item 17); agent-core calls the private method by reflection, so a Forge change
  there breaks agent-core at class load.
- **Our workaround:** reflection (`ForgeSearchGame.SCORE_IMPL`), checked when the class loads.
- **Fix upstream:** a public overload or flag that skips the combat simulation.


## 19. Forge AI's attack declaration takes minutes on large boards (2026-11-27, measurement)

- **What:** `AiAttackController.declareAttackers` on boards with dozens of creatures runs for minutes:
  `notNeededAsBlockers` predicts the next combats (`ComputerUtil.predictNextCombatsRemainingLife`), each running the full
  `AiBlockController.assignBlockers` (trade blocks, `canDestroyAttacker`, per-blocker trigger scans) over every pair.
- **How we hit it:** the phase-2 fin4 shadow stop (Broodscale mirror m9-g2, decision 786, turn 23): the shadow's Forge AI
  did not answer within the 10-minute safeguard. `AttackTiming` (agent-core test tools) rebuilds that game's turn-start
  states from the log and times the attack declaration, one JVM, no other load:

  | Turn | Attacking creatures | Possible blockers | Time | Attackers declared |
  | --- | --- | --- | --- | --- |
  | 21 | 46 | 80 | 141 s | 0 |
  | 22 | 80 | 46 | 223 s | 0 |
  | 23 | 45 | 83 | 502 s | 0 |
  | 24 | 172 | 2 | 922 s | 0 |

  Turn 23 took 8.4 minutes alone; with five workers on the machine it passed 10. Not a fault of the shadow.
- **Our workaround:** the hang safeguard (search skipped, thread dump, the shadow started again; agent-core restarted
  when a thread cannot be ended). Forge AI answers inside the shadow only where the search delegates (and in rollouts
  under the plain-Forge-AI rollout; the network leaf does not roll out).
- **Fix upstream:** a cheaper `notNeededAsBlockers` on large boards (cap the predicted combats, or reuse one block
  assignment), or a step budget for the AI's combat prediction.

## 20. A dev phase set with no phase fires a turn-phase event with a null phase (2026-11-29)

- **What:** `PhaseHandler.devModeSet(null, player, turn)` (what `GameState.applyToGame` calls for `activephase=NONE`)
  fires `GameEventTurnPhase(playerTurn, null, "dev")`. `GameLogFormatter.visit(GameEventTurnPhase)` reads
  `ev.phase().nameForUi` and throws; Guava's EventBus logging handler then calls the event's `toString()`, which reads
  `phase.nameForUi` too and throws again, and EventBus logs that at SEVERE (about 30 lines with stacks).
- **How we hit it:** every rebuild of a game-start snapshot in a shadow game (`SnapshotBuilder`, turn 0 before the
  mulligans, no phase yet): 200-400 lines per worker log. Harmless: EventBus isolates subscribers, so only Forge's
  game-log line for the pregame state is lost.
- **Our workaround:** `ForgeLogNoise` filters exactly that record (an NPE thrown from `GameEventTurnPhase.toString` on
  the `com.google.common.eventbus.EventBus` logger); every other EventBus record is logged.
- **Fix upstream:** fire the event only when there is a phase (or make `GameLogFormatter` and `toString` accept a null
  phase).

## 21. The AI's smart mulligan keeps almost no 7-card hand of a low-curve fetchland deck (2026-11-29)

- **What:** with `FLAT_MC_MULLIGAN` on (its default), `PlayerControllerAi.mulliganKeepHand` asks
  `forge.ai.simulation.OpeningHand.keep`. In headless AI-vs-AI games on 87cb532, Izzet Prowess (Modern) went
  mulligan, mulligan, keep in 1,540 of 1,554 seat-games, and 70% of seat-games across four Modern decks did the same.
  Plain Forge AI shows the same pattern, so the cause is Forge AI, not our controller. Three causes:
  - **(a) Tucked cards counted twice.** London tucks right after each mulligan (`LondonMulligan.mulliganDraw`), but
    `MulliganService.runPlayerMulligans` then passes `tuckCardsDuringMulligan()` again as `cardsToReturn`. `keep`
    judges `hand.size() - cardsToReturn` and bottoms that many more, so the 6-card hand after one mulligan is judged
    as 5. After two mulligans the size is below `MULLIGAN_THRESHOLD`, so the hand is kept unjudged.
    *Fixed on master:* `MulliganService` passes `cardsToBottomIfKept()`, which is 0 for London.
  - **(b) Fetchlands are not lands.** `playable`, `score` and `Library` count `CardPredicates.LANDS_PRODUCING_MANA`,
    and fetchlands have no mana ability. *Fixed on master:* `OpeningHand.isManaLand` counts `fetchesLand`.
  - **(c) Still on master: a prowess/tempo deck is judged as control.** `DeckPlan.classify` returns CONTROL when 30%
    of the spells are instants (Izzet Prowess: Lightning Bolt, Lava Dart, Mutagenic Growth, Spell Snare, Unholy
    Heat = 14 of 42), before it checks for AGGRO. CONTROL wants 4 lands by turn 5 with keep bar 55, and the score
    counts the land chance twice (`0.55*hit` and `sqrt(hit)`).
    - On 87cb532, only 9 of the deck's 18 lands count, so only 4+ of them keep: 0.7% of 7-card hands. The logs show
      exactly that (11 keeps in 1,554).
    - With (a) and (b) fixed, a 2-land 7-card hand still scores at most about 38, so the expected 7-card keep rate is
      about 35%.
- **Our workaround:** the smart mulligan is off for all our Forge AI players. They use our AI profile `magicdosa`,
  which sets only `FLAT_MC_MULLIGAN=false` (`adapter/forge/ForgeAiProfile`, loaded with the public
  `AiProfileUtil.loadAllProfiles`). The classic `ComputerUtil.wantMulligan` decides instead: it counts fetchlands as
  lands and mulligans 7-card hands with fewer than 2 or more than 5 "lands".
- **Measured** (plain Forge AI in both seats, reproducible, fresh seeds 9,100,000+):

  | Forge | rule | Izzet mirror, 30 matches: K / M-K / M-M-K | Azorius vs Esper | Broodscale vs Izzet |
  | --- | --- | --- | --- | --- |
  | 87cb532 | classic | 86.0% / 8.7% / 5.3% (150 seat-games) | 82.6% K (46) | 75.0% K (52) |
  | bb13cb2 (new master + our patch) | classic | 67.7% / 24.1% / 5.1%, 4+ asks 3.2% (158) | 87.0% K (46) | 76.9% K (52) |
  | bb13cb2 | smart | 36.2% K, M-M-K 25.0%, 4+ asks 19.1% (152) | | |

  - On 87cb532 the classic rule also counts 0-cost artifacts (Mishra's Bauble) as lands.
  - Master counts only free mana sources (`OpeningHand.isFreeManaSource`), so the Izzet 7-card keep rate falls to
    P(2-5 of 18 lands) = 68%. Master's smart rule still keeps only about a third (cause c).
- **Fix upstream:**
  - Classify by curve before counting instants, and count only counters, removal and draw toward CONTROL.
  - Count `hit` once.
  - Add a regression test: an 18-land deck with an average CMC of 1.5 keeps most 2-4-land 7-card hands.

## 22. GameCopier drops a player's draw counts this turn (2026-11-30)

- **What:** `forge.ai.simulation.GameCopier` copies the player's per-turn counters it has setters for (life lost and
  gained, lands played, spells cast) but not `numDrawnThisTurn`, `numExtraDrawnThisTurn`, `numDrawnThisDrawStep`
  (private, no setter), nor `numDrawnLastTurn`, `numCardsInHandStartedThisTurnWith` and `numExploredThisTurn`. A copy
  therefore counts the next draw as the turn's first ("second card each turn" triggers, the draw-step replacement
  effects' extra-draw count) and its `getNumDrawnThisTurn()` reads 0.
- **How we hit it:** the search's root-observation check (pre-gen0 audit B1): every copy's `cards_drawn_this_turn`
  (encoder 7) was 0 where the real request's was 1.
- **Our workaround:** our `GameCopier` sets the three draw fields by reflection and the others through their public
  methods.
- **Fix upstream:** a setter for the draw counts (or copy them in `GameCopier` from inside the package).

## 23. Forced attackers are added in thread completion order (2026-11-29)

- **Where:** `AiAttackController.declareAttackers` checks each attacker's attack requirement on a fixed thread pool
  (`newFixedThreadPool(availableProcessors())`, then `invokeAll`), and each task calls `combat.addAttacker` itself when
  the attacker must attack. The order of the attackers in combat is the order the tasks finished in. Same code at our
  old pin 87cb532 and at master 6c75e33.
- **Evidence:** the agent-core sequential determinism harness (Forge AI vs Forge AI, `AI_TIMEOUT` 600) on the
  bb13cb2 build: seed 5030 (Izzet Prowess vs Esper Blink, turn 10) played its two Dragon's Rage Channelers, which must
  attack under delirium, as "(14), (13)" in one run and "(13), (14)" in another. Seen 3 times in 6 harness runs
  (once between the two sequential passes, twice in the 8-thread pass); the rest of the game, winner included, was the
  same. Logs: `E:/magicdosa-runs/exp-forge-ids/rb-dump-6/par-5030-{a,b}.log`.
- **Why it matters:** combat order shows up in logs, damage and trigger order, so seeded games are not reproducible
  whenever Forge AI has two or more forced attackers, one game per JVM included. It answers the open question in
  `upstream-analysis.md` ("Should we confirm the in-game race through the AiAttackController thread pool?").
- **Also seen:** seed 5008 (Izzet Prowess vs Esper Blink) on the build rebased onto main bfa0a42: two Dragon's Rage
  Channelers, "(12), (11)" against "(11), (12)", in both the sequential and the 8-thread pass
  (`E:/magicdosa-runs/exp-forge-ids/rb2-dump/`).
- **Status: PR candidate for the user** (user decision 2026-11-30). We keep no second local Forge patch for it and
  accept it as known nondeterminism. Nothing is posted upstream; the user decides whether to open the PR.
- **Our side (2026-11-30):** the reproducibility checks classify a difference whose first change is this one and report
  it as `knownCause`, apart from differences of unknown cause. The gate rule is that differences of unknown cause must
  be 0 (`different=0`); `knownCause` may be above 0.
  - agent-core `ParallelDeterminismHarness` (Forge game log): the first differing line is an "assigned ... to attack"
    line with the same player, defender and attacker IDs in another order.
  - `runner/forge` `AdapterDeterminism` and `LogReplay` (protocol log, `harness.KnownCause`): from the first differing
    record to the next `declare_attackers` event there are only the attackers' tap events, the same ones in another
    order, and the declaration names the same attacks (two or more) in another order.
  - `RESULT ... different=<unknown cause> ... knownCause=<n>` (last, so `grep "different=0 errors=0"` in the chain
    scripts still works); each known-cause match is printed with
    "known cause (candidate 23)". `-DdumpDir` on the determinism harness still writes both logs.
- **Fix upstream:** let the tasks only decide the defender, then add the forced attackers on the calling thread in
  the order of `this.attackers`.

## 24. Paying with a mana source mid-payment is GUI code; no exact "can pay from available sources" check (2026-11-30)

- **What:** two gaps met in the survey for moving mana-source choice into cost payment (user directive 11-30; report
  `E:/magicdosa-runs/metrics/mana-payment-survey-1130.md`). Neither blocks the change.
  - Activating a mana ability while a cost is being paid (601.2g) and applying its mana straight to the cost lives in
    forge-gui `InputPayMana.activateManaAbility`: pick the ability, set its express colour choice
    (`SpellAbility.setManaExpressChoice`), `PlaySpellAbility.playSpellAbility`, check
    `AbilityManaPart.meetsManaRestrictions(saPaidFor)`, then `ManaPool.payManaFromAbility`. A non-GUI controller
    (ours, a network client) must copy that sequence.
  - forge-game has no rules-exact "can this player pay this cost with its pool and untapped sources" check. The one
    used today is Forge AI's `ComputerUtilCost.canPayCost` / `ComputerUtilMana.canPayManaCost`, which also weighs AI
    state (sources held back in `AiCardMemory`, AI preferences); our `payableWithMoreMana` clears that memory around
    the call and still treats the answer as approximate (potential casts).
- **Our side:** none yet. When the change is implemented the adapter copies the `InputPayMana` sequence (public
  forge-game methods only) and checks castability itself (a matching of cost symbols to source options, as
  `ManaPaymentSurvey` does in agent-core test tools).
- **Fix upstream:** move the source-payment sequence from `InputPayMana` into forge-game (e.g. a `ManaPool` or
  `PlaySpellAbility` helper the GUI input calls), and offer an exact `canPay(cost, player, sources)` that does not
  read AI state.

## 25. Headless card views still compute the keyword view properties (2026-12-02, local perf patch 0002)

- **What:** Forge's "skip GUI updates when simulating" design (#11780) gives a game with `setNoGUIUser()` a
  `DummyCardView`, which skips only the ability text. `CardStateView.updateKeywords` still fills the keyword view,
  `HasAnnihilator`, `HasWard`, `HasDivideDamage` (each scanning keywords and triggers) and the mana colour background
  (scanning mana abilities) for every state of every card it creates or changes. Nothing in forge-game or forge-ai
  reads those properties; only the GUI does. In our search copies (`GameCopier` sets `setNoGUIUser` before it creates
  cards) this was about 6.5% of a simulation's CPU and 7% of its allocation (SearchReplay JFR, 2026-12-01).
- **Our side:** local patch `forge-patches/0002-Skip-keyword-view-properties-in-DummyCardView.patch`:
  `DummyCardStateView.updateKeywords` calls only `c.updateKeywordsCache(state)` (game state) and sets no view property.
  Same games before and after (self-play shards, SearchReplay searches, determinism harnesses);
  measurement in `E:/magicdosa-runs/metrics/search-copy-perf-1201.md`.
- **Fix upstream:** the same override in `DummyCardView` (about ten lines), as an extension of #11780.

## 26. Collect evidence's canPay counts the spell's own card (2026-12-02)

- **What:** `CostCollectEvidence.canPay` sums the mana values of every graveyard card the ability may exile. A spell
  cast from the graveyard with a collect-evidence cost (Detective's Phoenix's bestow, "collect evidence 6") counts its
  own card, but the card is on the stack while its costs are paid. With exactly enough evidence counting itself the
  cast looks castable; `ComputerUtil.chooseCollectEvidence` then finds too little and the cast fails. Forge AI tries
  the cast itself and fails the same way (1448ff8, Yawgmoth vs Rakdos, Forge AI policy: 9 refusals in 20 games).
- **Our side:** `ManaPayments.evidenceWithoutItself` leaves the spell's own card out when it is cast from the
  graveyard (18c01f3, `FourDeckCastTest`).
- **Fix upstream:** in `canPay`, leave the ability's host out of the graveyard list when the ability is a spell cast
  from the graveyard.

## 27. Forge AI never casts Mishra's Bauble without Flat Monte Carlo (2026-12-03, measurement)

- **What:** in 10,137 Forge AI vs Forge AI imitation games (Izzet Prowess mirror, build c305d36, decision layer, Flat
  MC off) Mishra's Bauble was a legal cast in 182,464 priority decisions across 10,787 seat-games and was cast 0
  times; from Expressive Iteration's exile 0 of 1,955. Slickshot Show-Off's plot ability was likewise never activated
  (0 of 28,326 offers). Measured with `python/magicdosa/playaudit.py`; report
  `E:/magicdosa-runs/metrics/forge-ai-weakness-1203.md` section 5.
- **Why (Bauble):** the card script carries `AI:RemoveDeck:All`. The heuristics never approve a play of such a card;
  only Flat MC may offer it as a discovered play (`AiController.isFlatMcOnlyPlay`, `AiCardLists.FLAT_MC_PLAYS`).
  With Flat MC off the four Baubles stay in hand all game (no delirium, prowess or Cori-Steel Cutter triggers from
  them). Plot: not traced.
- **Our side:** nothing to work around (it is the teacher's play, not a rule problem). Imitation cannot teach these
  plays, so self-play is their only source; the play audit tracks their use per generation.
- **Fix upstream:** a heuristic for free cantrip artifacts (cast when a spell-cast trigger, delirium or the draw
  matters, crack at the opponent's end step or in response), or let `FLAT_MC_PLAYS` cards through the heuristics
  when they cost 0.

## 28. DestroyAllAi.willPayUnlessCost ignores UnlessSwitched (Wrath of the Skies) (2026-12-03, audit-adapter W1)

- **What:** Wrath of the Skies destroys only if its caster pays the energy:
  `DestroyAll | ValidCards$ ...cmcLEY | UnlessCost$ PayEnergy<Y> | UnlessPayer$ You | UnlessSwitched$ True`, and
  `AbilityUtils.handleUnlessCost` resolves when `alreadyPaid == isSwitched`. `DestroyAllAi.willPayUnlessCost` uses the
  ordinary unless logic ("pay to save my permanents"). If none of the payer's own permanents match `ValidCards` it
  returns false; otherwise it runs the life and damage checks and returns `super` (usually true). It never reads
  `UnlessSwitched`. Other AI classes do read it: `ControlGainAi`, `CopySpellAbilityAi`, `TapAi`, `DiscardAi`,
  `StoreSVarAi`.
- **Effect:** the decision is inverted. Forge AI pays when only its own permanents would die, so it destroys them, and
  does not pay when only the opponent's would, so nothing is destroyed. It plays Azorius Control's Wrath backwards
  (gate opponent, league Forge AI baseline). The payUnlessCost teacher label (`willPayUnlessCost && canPayCost`) is
  inverted with it.
- **Our side:** not fixed. Azorius is not in gen0 or gen1 training. Before imitation data with Azorius, either leave
  out the payUnlessCost rows whose cost is switched, or invert the label when `UnlessSwitched` is set (for example,
  pay when the opponent's matching permanents are worth more than the payer's).
- **Fix upstream:** in `DestroyAllAi.willPayUnlessCost`, when the ability's `UnlessSwitched` is true, judge the
  payment as the caster's choice to destroy (weigh the opponent's matching permanents against the payer's), as the
  other AI classes do.

## 29. TokenDb loads tokens lazily into an unsynchronized map; preloadTokens stops at a broken entry (2026-12-07)

- **What:** `TokenDb.loadTokenFromSet` fills `allTokenByName` (a `HashMultimap`) the first time a token of an edition
  is asked for, with no synchronization. `getToken` calls it on every token creation. `extraTokensByName` (a
  `TreeMap`) is filled the same way for tokens without an edition. `TokenDb.preloadTokens` would fill the map up
  front, but it throws on the first edition entry that has no token script (`wrong token name:
  w_3_3_angel_flying_vigilance`). Only the deck editor's token viewer calls it.
- **Effect:** two games in one JVM that make a token at the same time can corrupt the map. The league gen1 benchmark
  (2026-12-07, threads mode, 12 games per JVM) hit an NPE in `CompactHashMap.requireEntries` under
  `TokenDb.loadTokenFromSet`. It happened in a shadow game making a token, gave one shadow error, and failed the
  cell's health check.
- **Our side:** `GameCreation` loads every (edition, token) pair through `loadTokenFromSet` once, before the first
  game, under its lock. It skips the broken entries, which fail the same way without the load. After that, token
  lookups only read the map. The load draws no random numbers. Test: `TokenPreloadTest`, 16 threads of lookups
  leave the map's size unchanged. Still open: `extraTokensByName` for tokens that are in no edition. None of our
  decks makes one.
- **Fix upstream:** make the token maps concurrent, or load under a lock. Make `preloadTokens` skip, or report,
  entries without a script.

## 30. "N or more card types among them" exile costs: canPay ignores the amount, Forge AI cannot pay (2026-12-07)

- **What:** Nethergoyf's escape is `ExileFromGrave<X/Card.Other+withTypesGE4>`.
  - `CostExile.canPay` strips `+withTypesGE4` and counts card types over *all* the cards that could be exiled, not
    over X of them. So any X, 0 included, passes the check.
  - Forge AI's payment (`AiCostDecision.visit(CostExile)` → `ComputerUtil.chooseExileFrom`) passes the type with
    `+withTypesGE4` still in it to `CardLists.getValidCards`. There `withTypesGE4` reads as a "with keyword" property
    that no card has, so the list is empty and the cost is never paid for X ≥ 1. Forge AI never casts the escape
    (deck-intro-1201: offered 16 times, cast 0).
  - With X = 0, the AI path returns an empty choice. Whether the payment then checks the types was not checked.
- **Effect:** in the league gen1 Rakdos deck cell (2026-12-07), the agent's escape candidates offered X from 0 to the
  graveyard's size. The exile choice was delegated to Forge AI. Forge refused the cast every time: 28 unintended
  fallbacks and 56 re-requests in 33 matches.
- **Our side:** `ExileWithTypes`.
  - The X check (`CastChoices.costPayable`) offers only X from the fewest cards that reach N types up to the number
    of cards.
  - The delegated exile choice (`AgentCostDecision`, still recorded as `cost:CostExile(...)`) takes the cards in Forge
    AI's order of preference and keeps those that leave N types reachable.
  - Test: `FourDeckCastTest.nethergoyfEscapeOffersOnlyXThatReachFourTypesAndIsCast`.
  - The shadow's replay of the other seat's escape (`ReplayAiController.RecordedCost`) read the type the same way,
    took none of the recorded cards and fell back on Forge AI, so the recorded cast was not played (random-sideboard
    coverage, 2026-12-14). It strips the set conditions too (`ReplayAiController.perCard`). Test:
    `ShadowScenarioTest.theOtherSeatsNethergoyfEscapesWithTheRecordedCards`.
  - Moving the choice itself to agent-core is audit-adapter D2.
- **Fix upstream:** in `ComputerUtil.chooseExileFrom`, strip `+withTypesGE` as `CostExile.canPay` does, and choose a
  set that reaches the types. In `canPay`, or at payment, check the types over the cards actually chosen (X of them).

## 31. Copying a trigger or replacement effect overwrites the original's overriding ability card state (2026-12-13)

- **What:** `Trigger.copy` and `ReplacementEffect.copy` start with a shallow `clone()` and then call `copyHelper`,
  which calls `setCardState` on the clone. `TriggerReplacementBase.setCardState` passes the state on to
  `overridingAbility`, which on the clone is still the original's. So every copy sets the *original's* overriding
  ability card state to the trait's own (often null for a delayed trigger made by `DelayedTriggerEffect`).
- **Effect:** Mishra's Bauble's queued "next turn" draw (a `NextTurn$ True` delayed trigger held in a cleanup command)
  lost its overriding ability's card state the first time a game holding it was copied. Every later copy of the same
  state then differed from the first copy (`cleanup.until[0].delTrig.overridingAbility.cardState`). Found by the card
  prototype copy check (2026-12-12), reproduced by `CopierDeterminismCheck` on roots-v3 (1 of 31 sources in
  rv-1). The draw (`Defined$ You`) does not read the card state, so no play changed. `getOriginalHost`,
  `isCopiedTrait`, and adventure/omen checks do read it.
- **Our side:** `GameCopier.keepOverridingState` puts the original's value back after every trigger or replacement
  copy the copier makes. Test: `GameCopierAlikeTest`.
- **Fix upstream:** in `Trigger.copy` and `ReplacementEffect.copy`, clear or replace `overridingAbility` on the clone
  before `copyHelper`, or set the clone's card state without passing it on.
- **Also (same check):** Forge's `ai.simulation.GameCopier` copies `Player.descended` before it fills the graveyards,
  and `Zone.add` counts every nontoken permanent card put there again, so each copy overcounts. Ours now sets it
  again afterwards.

## 32. Copied abilities keep the original game's card state, targets and players; token keyword traits keep the prototype (2026-12-13)

- **What:** `SpellAbility.copy`, `Trigger.copy`, `ReplacementEffect.copy`, `StaticAbility.copy` and
  `KeywordInstance.copy` keep the original trait's `cardState` (and an ability copy keeps its targets, targeting
  player, granting ability and sub-ability parent). A copy made for another game (Forge's `ai.simulation.GameCopier`,
  last-known copies of cast history, delayed trigger spawning abilities, token and effect copies, `Card.copyFrom`
  granted traits) therefore points into the game it was copied from: `getOriginalHost` returns a card of that game,
  and `Defined$ OriginalHost`, exiled-with, `isCopiedTrait` and copied-X checks read it.
- **Also:** `TokenEffectBase` makes each token from a prototype card that is never in the game and then calls
  `CardState.resetOriginalHost(prototype)`, which re-points the token's own traits but not its keyword traits: a
  Monk token's prowess trigger keeps the prototype's card state in the real game.
- **Effect here:** `CopierDeterminismCheck` on roots-v3 and six four-deck logs (2026-12-13): copies held source-game
  card states, targets and players in `thisTurnCast` / `thisTurnActivated`, delayed triggers (Mishra's Bauble),
  effect cards, token keyword traits, `leftBattlefieldThisTurn` and the stack. None of the four decks' cards read
  them in a way that changed play (search replay identical).
- **Our side:** `GameCopier` binds every copied ability, trigger, replacement and static to the copy's card states,
  cards and players (`rebind`, `rebindTrait`, `rebindCardTraits`, `copySpawning`). The token prototype is left as
  it is (it is no object of either game and never changes; the original points at it too). Test:
  `GameCopierAlikeTest`.
- **Fix upstream:** a copy for another game should map card states through the target game's cards (as
  `IEntityMap` does for entities), and `resetOriginalHost` should cover keyword traits.

## 33. Forge AI drops a mandatory "up to one target" trigger when it wants no target (2026-12-14)

- **What:** Solitude's "When Solitude enters, exile up to one other target creature" (`TargetMin$ 0`). With no
  creature it wants to exile, `ChangeZoneAi.doTrigger(mandatory = true)` returns false, and
  `PlayerControllerAi.orderAndPlaySimultaneousSa` stacks only what `prepareSingleSa` accepts: the trigger disappears
  instead of going on the stack with no target (rule 603.3d: a trigger with no legal targets is removed only when it
  needs one).
- **Effect here:** none in Forge AI's own play (the trigger would do nothing). An agent seat stacks it with no target,
  and the shadow's replay of that seat (Forge AI) dropped it: one stack item and its passes fewer, so the other
  seat's next land play fell into combat (random-sideboard coverage, evoked Solitude on turn 1, 2026-12-14).
- **Our side:** `ReplayAiController.keepsRecordedTriggers` stacks such a trigger with no target when the record shows
  it stacked. Test: `ShadowScenarioTest.theOtherSeatsSolitudeTriggerWithNoTargetIsStacked`.
- **Fix upstream:** `prepareSingleSa` (or `doTrigger` for a mandatory trigger) should accept zero targets when every
  targeting part allows it.

## 34. Cost adjustment asks the player to choose (emerge, offering): a castability query becomes a decision (2026-12-19)

- **What:** `CostAdjustment.adjust` is both the cost calculation and part of paying it. For emerge
  (`adjustCostByEmerge`) and offering it calls `p.getController().choosePermanentsToSacrifice(...)` to pick the
  creature whose mana value reduces the cost. Any code that only wants to know what a spell would cost (a "can this
  be cast now" check) therefore makes the player choose.
- **Effect here:** the puzzle bench (`docs/puzzle-bench.md`, 12-18) found it on three Forge puzzles with an emerge card
  in hand (PS_AKH1, PS_AKH3: Elder Deep-Fiend / Mockery of Nature; PS_HOU7: Elder Deep-Fiend). Building an
  observation computes the potential casts (`ForgeGameSession.potentialCasts` -> `ManaPayments.payableNow` ->
  `CostAdjustment.adjust`); emerge asks `AgentPlayerController.answerChoosePermanentsToSacrifice`, which asks agent-core,
  whose request needs an observation, which computes the potential casts again: a StackOverflowError. None of the
  four training decks has emerge or offering, so no training or gate game has hit it.
- **Our side (not fixed yet; the fix belongs to the adapter session):** inside `checkingCosts` the delve callbacks
  already answer without asking (largest reduction); the emerge / offering sacrifice choice should do the same
  (assume the largest reduction among `validTargets`, report nothing).
- **Fix upstream:** separate the cost query from the payment: a `CostAdjustment.adjust` variant (or a flag) that
  assumes the best sacrifice without asking, used by `canPlay` / cost previews, with the choice made only while paying.
