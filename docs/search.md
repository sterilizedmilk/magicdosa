# Search (phase 3) implementation notes

Design: shadow/search tab of the design doc; the decisions are in the phase-3 planning issues doc (items 1, 2, 4, 5).
This file records how the code does it and what is not done yet. It changes no design.

## Pieces (agent-core `magicdosa.agent.search`)

| Class | What |
| --- | --- |
| `IsMcts` | SO-ISMCTS: one tree per decision, a new determinization per simulation, UCB1 with availability counts, uniform prior (Gumbel: the policy head with `-Dmagicdosa.search.prior=policy`), one new node per simulation, progressive widening |
| `SearchConfig` | budget (simulations), UCB constant, `opponentInTree` switch, widening; `-Dmagicdosa.search.*` overrides |
| `SearchGame` | what is searched: root seat, root candidate keys, `determinize(rng)` -> a simulation that asks a `Chooser` at every decision |
| `SearchResult` | visits per root candidate, visit ratios, chosen (most visited, first of equals), `SearchRun` for the decision step |
| `ForgeSearchGame` | the Forge binding on the live shadow game |

## How a decision is searched

- `--policy search --budget N` on agent-core (no default budget; item 5 measures it). The live shadow answers the
  agent seat's tracked requests by search where the request is a search root (`ForgeSearchGame.ROOTS`,
  `INNER_ROOTS`); other requests are answered by the shadow's Forge AI (an intended delegation). One priority
  candidate: no search (`SEARCH_SKIP_REASON_SINGLE_CANDIDATE`). Every simulation failed: the network alone (uniform
  random), `SEARCH_SKIP_REASON_SEARCH_FAILED`. Recovery ③: `SHADOW_RECOVERY_FAILED`; a stopped shadow (the hang
  safeguard): `SHADOW_STOPPED` (protocol 13), both counted as "search skipped: <cause>".
- Roots (2026-11-25):
  - **Priority:** the copy resumes at the priority point (priority state copied from the shadow).
  - **Attack and block declarations:** the shadow waits inside the step's turn-based action, which a copy cannot
    resume; the copy goes back to the step before with first priority on the other seat and none given, and Forge's
    loop starts the declaration step again (`PhaseState.rewindToDeclaration`; the combat is copied).
  - **Discard to hand size (2026-12-01 directive, delegation removal P2):** a turn-based action at the start of the
    cleanup step with no priority decision before it in that step, so no anchor; it was handed to the shadow's Forge
    AI (3.7 per game in the 12-01 Izzet self-play). `ForgeSearchGame.cleanupDiscard` tells it from the request (a card
    choice in the cleanup step, no source, empty stack, the active seat); the copy goes back to the end of the end
    step with priority passed and none given (`PhaseState.rewindToCleanup`), and Forge's loop starts the cleanup step
    again, whose first action is the discard (before damage wears off and "until end of turn" effects end).
  - **Inside an action** (targets, modes / X / costs, card choices such as scry, surveil, top X): at each viewer
    priority decision the shadow is copied once (the anchor, `search.anchorCopy` in the timing). A simulation copies
    the anchor and replays the viewer's recorded answers since then by candidate index; the other seat may only pass
    (anything else fails that simulation, counted). Then the engine asks the root again and the tree takes over. The
    anchor is dropped after any recovery and holds only in the turn and step it was taken in (the viewer may not
    have been asked since: auto passes, mana-only stops; an older anchor replays into another step and never meets
    the root); without an anchor the request is delegated, counted as "delegated: no anchor in this step: TYPE".
    P4′ (2026-12-02, protocol 31, switch `-Dmagicdosa.search.policyWhereUnsearchable=true`, default off; needs a
    model): such a root, and any root met while the stack holds what a copy cannot (a triggered ability, a copy), is
    answered by the policy head instead of the shadow's Forge AI, its steps marked search skipped with cause
    `NO_ANCHOR` or `STACK_NOT_COPYABLE` (value target only), counted as "policy head: CAUSE: TYPE". Other decision
    types (trigger order, damage assignment, mana payment, ...) are unchanged. Under `networkAlone` it does nothing.
    Full P4 (2026-12-02, gen0 waits for it): the copier copies triggered abilities on the stack (rebuilt on the
    copied source: the wrapped ability for the copy's player, its trigger, the optional-trigger decider, triggering
    objects, targets down the sub-ability chain and paid lists mapped to the copy; the stack instance keeps its id, so
    the copy's session shows it under the same entity ID; switch `-Dmagicdosa.copy.stackTriggers`, default on). A
    triggered ability whose source, triggering object, target or paid card left the game, a kind of triggering object
    not mapped, triggers waiting to be put on the stack and copies of spells or abilities still make the stack not
    copyable, counted as "stack not copyable: CAUSE". Inner roots are copied from their anchor, which was copied whole
    at the priority decision, so the stack at the inner root no longer keeps them from being searched
    (`-Dmagicdosa.search.innerRootsFromAnchor`, default on). "stack not in the way with a triggered ability on it"
    counts the requests searched (or handled as before) with a triggered ability on the stack.
    Cards the viewer sees at the root (a scry's) keep their identity when the copy is dealt. The root's candidates
    are matched by name in the searched order: cards from a hidden zone (a library search) come in that zone's
    order, which differs between the shadow and a copy.
  - A multi-select root is read back as the most visited path through its steps: one protocol step per pick with
    that node's visit ratios; a selection the tree did not finish is completed with the first fitting candidates
    (steps without visit ratios).
- Budget = simulations; `SearchRun.nodes` = tree nodes (the root plus at most one per simulation). The seed is the
  request's seed, so the same game seed and budget give the same search (`SearchScenarioTest.sameSeedSameSearches`).
- Each simulation: `GameCopier` copy of the shadow (stack included); the phase handler's priority state is copied
  too (`devModeSet` resets it to the active player); the cards the root seat cannot see (by Forge's view of the
  shadow card) are dealt anew among themselves: the other seat's hand and library together, the root seat's
  library. The copy gets a fresh `ForgeGameSession` (`attachToCopy`, both seats agent seats) whose client is the
  tree-lookup controller; both players get `AgentPlayerController`, so candidates are built exactly as in the real
  game. Forge's random stream is seeded per simulation and the shadow thread's stream is put back afterwards.
- In the tree, a request becomes one tree decision per step (remaining candidates plus "done"); pair limits and
  required attackers are kept (`fitting`, `complete`). The information-set key of a decision is the hash of the
  normalised request without candidates (the deciding seat's observation: public state plus its own cards) plus the
  steps chosen so far in sorted order (order-free multi-selects share nodes). Candidate keys are the candidates'
  text with the copy's entity IDs; the root's are named by Forge card numbers, which a copy keeps, an ability on the
  stack by its place there, and a card made since the anchor (a token) by its place among the cards made since (a
  copy's card counter can fall behind the shadow's: Forge AI weighing the other seat's token trigger in the shadow
  makes a card the copy does not, cover3 12-14).
- Out of the tree (`ROLLOUT`) the rollout policy plays (`SearchConfig.rollout`, `-Dmagicdosa.search.rollout`,
  recorded in `SearchRun.rollout` and the shards' `search_rollout` column, protocol 14):
  - **`plain-forge-ai` (default; a temporary early-stage choice, 2026-11-26 user decision):** at the first loop step
    after the walk leaves the tree, both seats get plain Forge `PlayerControllerAi` controllers and the copy's
    session stops listening to the game. Forge plays the rest of the simulation its own way (auto-tapping, its own
    candidates), much cheaper, but not as the real game's decision layer plays. Allowed for phase 3 and early phase 4
    only: once the network evaluates leaves, the rollout goes and this choice is reviewed. Data from the two
    policies is told apart by `search_rollout`.
  - **`layer`:** the decision layer stays and delegates each request: Forge AI answers inside the copy and its
    choice is mapped onto the layer's candidates (mana made as priority actions). A multi-select that leaves the
    tree after its first step is finished at random.
  - In both, the decisions of the loop step in which the walk left the tree still go through the layer (delegated);
    always delegated in the tree (item 2): mana payment and pre-game decisions. Damage assignment and trigger order
    are tree decisions since 2026-12-01 (delegation removal P3; `-Dmagicdosa.search.treeOrderAndDamage=false` delegates
    them as before; counted "asked TRIGGER_ORDER" / "asked DAMAGE_ASSIGNMENT"). An ordered selection's step key keeps
    the chosen order (it was sorted, so every order of the same cards shared one node).
- Optional leaf network (`-Dmagicdosa.search.leafModel`, off by default; docs/inference.md): a simulation stops at the
  expanded node and the network values it instead of the rollout and Forge's evaluator. Since protocol 16
  (2026-11-28 user decision, one evaluator for every leaf) the network also values a walk that reaches the horizon
  inside the tree, at the first request asked there, and the run records `LEAF_EVALUATION_NETWORK`; Forge's static
  and combat scores remain only for runs without a model (protocol 15 runs with a model recorded `FORGE_STATIC`, and
  their horizon leaves had that score).
- Network alone (`--policy network`, `SearchConfig.networkAlone`, 2026-11-27, gate 1 "does search beat the net"):
  everything as with `--policy search` (the live shadow, what goes to the shadow's Forge AI: mulligans, mana payment,
  roots a copy cannot hold), except that a decision the search would take is answered by `NetworkPolicy`: the policy
  head's most probable candidate of the leaf model (`-Dmagicdosa.search.leafModel`) at each step, no simulation;
  recorded as the model with the learned prior and search not available. Pair limits and "done" as the search walks a
  selection; ties to the earlier candidate. In `HeadToHead` its side is labelled `network`. A first version without
  the shadow answered every request with the head and kept taking mulligans (39,623 in one game, smoke 11-27).
- Horizon (`SearchConfig.horizon`, `-Dmagicdosa.search.horizon`, recorded in `SearchRun.horizon` and the shards'
  `search_horizon` column, protocol 15): **`next-turn` (temporary default since 2026-11-26, a speed setting the user
  will switch off later: it weakens play):** the start of the next turn, whoever's it is; `own-turn` (item 4, the
  policy setting): the start of the root seat's next turn. Either
  way the game end stops a simulation too.
- Value: 1 / 0 / 0.5 for a result, else `1 / (1 + exp(-(score(me) - score(them)) / 400))` with Forge's
  `GameStateEvaluator` score (`-Dmagicdosa.search.evalScale`). Which score (`SearchConfig.leafEvaluation`,
  `-Dmagicdosa.search.leafEval`, recorded in `SearchRun.leaf_evaluation` and `search_leaf_evaluation`, protocol 15):
  **`forge-static` (temporary default since 2026-11-26, a speed setting the user will switch off later):** the board
  as it stands (Forge's private
  `getScoreForGameStateImpl`, called by reflection: no public method, docs/upstream-candidates.md 18);
  `forge-combat` (the policy setting): `getScoreForGameState`, which first copies the game and plays the coming
  combat, once per seat. The 400 scale was set with the combat score and was not re-tuned for the static one.
- Why these temporary defaults: speed only (2026-11-26 user decision; they cost playing strength and nothing should
  be built on them). At the gate's step 1 the two together cut a simulation's search-thread CPU by 49% (116.7 ->
  59.1 ms), and changed 34 of 149 answers, fewer than reseeding the default search changes (40); docs/search-perf.md.

## Not done yet

- Root mismatches (2026-11-25, IzzetProwess mirror, 12 per candidate x1, reproducible, seed base 3000): backed-up
  simulations 89.8% (5832 / 6492) before the root-order, plotted-copy and anchor-step fixes, 99.1% (6660 / 6720)
  after. A scry root after a surveil trigger milled the top card (60 simulations in that run) failed because the
  anchor (taken at the cast) still had the milled card on top and the copy put the scry's cards there; since
  2026-11-26 the cards that left a library between the anchor and the root (drawn, milled) and that the viewer knows
  now go back on top of the copy's library in the anchor's order, and the cards seen now sit below them
  (`SearchReplay` of that game: 36 / 36 backed up, was 0).
  Two more (2026-11-26): a card choice naming its cards as targets (cards dealt at random in a copy) and a
  priority root with a spell on the stack (the copier's stack copy ran the cast triggers again, upstream candidate
  15). Eight 1x Izzet-mirror matches (seed bases 3000 and 4100, 16 games) backed up 97.6-98.5% live before these
  fixes; `SearchReplay` after them: the 8 games of seed base 3000 20,496 / 20,496 backed up, the 3 games of seed
  base 4100 that had mismatches 8,712 / 8,712 (its other 5 games had none already). In the same run the shadow lost step once (a triggered-ability
  answer that was not a shadow candidate: two decisions "search skipped"); the same command with logs did not
  repeat it (games identical up to that decision), so it depends on timing and is not diagnosed yet.
  Diagnosed 2026-11-26 (gate 1 step 1, w1 `w14-g2`, two Mishra's Bauble activations in one turn): Bauble's "next
  turn" delayed trigger is queued as a cleanup "until" command and registered at the cleanup, so both triggers
  appear in the same effect sync. `GameFacts.syncEffects` issued their effect IDs in `IdentityHashMap` order
  (identity hash codes: a different order each run, in the real game as in the shadow), so the shadow's turn-3 start
  sometimes swapped the two IDs, the fingerprint differed (L2), recovery 2 rebuilt from the snapshot, and the rebuild
  has no delayed triggers: the trigger-order request found no shadow candidate. Replaying that log 28 times: 15
  failed; each failure inspected (3 with the diff printed, 4 more by their recovery counts) rebuilt at the turn-3
  start. Fixed by issuing IDs in Forge's own order (seats' command zones, then
  delayed triggers as registered).
- Search copies (2026-11-26): `GameCopier` now carries delayed triggers, which Forge's own copier leaves out: the
  registered ones (this turn's, later turns', a player's next turn) and the ones queued as a cleanup command
  (Mishra's Bauble's "next turn": a lambda whose captured trigger is read by reflection), each bound to the copy's
  source card and players. Before, a Bauble activated before the root never drew in a simulation. Other cleanup
  commands are still left out. Test: `GameCopierDelayedTriggerTest`.
- A shadow rebuilt from a turn-start snapshot does not recreate delayed triggers (registered, or still queued as a
  phase "until" command): a rebuild in a turn where one is pending loses it. Not fixed.
- Inner roots whose replay crosses an action of the other seat (it cast or activated something since the anchor)
  fail every simulation and are answered at random (search failed); the rate is to be measured.
- Fixed 2026-11-30 (thread-mode run tr-5-g3, "replay differs at step 3", search failed 2 of 2 there): a fetch land
  cracked with Preordain on the stack, then Preordain's scry. The anchor (the fetch's activation) replays the fetch in
  each copy. (1) The land choice was replayed by index (the chosen land has a new ID since, protocol 26 reissues the
  library at the shuffle too), so the copy, whose library is in another order, fetched another land; now a chosen
  card that moved is followed to the card it became (`ForgeGameSession.cardOfFormer`). (2) The fetch's shuffle in the
  copy undid where `deal` put the cards the scry shows; now a library shuffle before the root (the copy's
  `cheatShuffle`) puts the known cards that leave the library later on top and the cards seen at the root where the
  shadow has them (counted "replay: library shuffled before the root"). `SearchReplay` of tr-5-g3: decisions 117 and
  118 backed up 36 / 36 and 24 / 24 (were 0 / 36, 0 / 24). Test: `SearchScenarioTest.aScryAfterAFetchShuffleIsSearchedWithTheCardsItShows`.
- Scry, surveil and "top X" choices are tree steps like other multi-selects; the >24-combination rule (one card at a
  time) holds because every multi-select is stepped one card at a time; trigger order is stepped the same way (P3).
- The root seat's library is dealt anew apart from cards Forge shows it; positions the shadow session knows (after
  a scry) are not used yet.
- A copy shares the shadow's lobby players (mind control inside a simulation would bind to the shadow session).
- Confirmed-kill checker (item 7, `KillCheck`): verifying approximate cases on a copy, and recording differences as
  regression tests, are not done.
- A stuck Forge thread that cannot be ended marks agent-core for a restart: it refuses further games, and the
  harness (RandomGames, AllPairings workers) then starts a new agent-core and plays that match again (once; counted
  in the report). Rebuilding the game under way in a new agent-core from the turn-start snapshot is not done (its
  remaining decisions are search skipped, cause shadow stop). The restart path has not been run end to end.

## Hang safeguard (2026-11-24 directive)

`magicdosa.shadowHangMs` stays a wall-clock safeguard that never picks a decision. It measures time without progress:
each simulation a search finishes restarts the limit (`SearchProgress`, 2026-12-15), so a long search that keeps
moving is never cut, while a simulation or a Forge loop that stops moving still is (fourdeck-q005-1213
fqyawgmoth-16-g2 turn 28: a 132-simulation search on a Yawgmoth board, about a minute alone, ran past 10 minutes with
four games in one agent-core and was stopped as hung). When it fires: the decision is
search skipped (`SHADOW_STOPPED`, uniform random), every thread running Forge code is dumped (stderr, shadowStats
`hangDump=`), the threads are ended (`Thread.stop`, JDK 17) and, when all are gone, a new shadow replays the record
from the game start at the next decision. The game is marked outside the reproducibility guarantee (shadowStats
`reproducible=false`, shard metadata `reproducible`). `HangScenarioTest` forces a hang (`magicdosa.shadowHangTestAt`).

## Measurement (`-Dmagicdosa.timing`, never read by a decision)

`search.decision` and `search.simulation` (histograms), `search.copy`, `search.anchorCopy`, `search.leafValue`, and
`search.forgeAi.<TYPE>` (histogram with max: each Forge AI answer inside a simulation, the rollout decision-time
distribution the directive asks for). `CombatProbe` (agent-core bench) times Forge AI's combat declarations by
board size: at most about 1.9 s for 18 attackers, no blowup.

## First wiring run (2026-11-24, `SearchScenarioTest`, budget 6, two turns of a small burn scenario)

21 searches, 126 simulations, 126 backed up, 145 tree nodes, every simulation reached the horizon, every shadow
decision matched. No games or gates were run (the phase-2 final gate held the machine).

## Tree reuse (2026-11-28 directive, `-Dmagicdosa.search.treeReuse`, on by default since protocol 17)

The next search of a seat can start from the subtree of its previous tree that holds the next real decision, instead
of a fresh tree.

- **Modes:** `false` (fresh trees, nothing computed for reuse; searches identical to before), `measure` (fresh
  trees keyed as before, the canonical keys kept beside them to count hits; searches identical to `false`), `true`
  (reuse, the default since 2026-11-28 user decision).
- **Finding the node:** the tree's information keys are hashes of a copy session's request, whose entity IDs a copy
  numbers from 1 at the search root; the real session numbers them over the whole game. `CanonicalKey` replaces every
  entity ID (fields `id`, `ids`, `*_id`, `*_ids`) by the object's place in an order of the objects' contents (game
  objects, stack items, effects, their IDs cleared; ties by ID) and leaves out what only the real session knows: the
  mulligans taken and the library cards the seat knows (a mulligan's bottom cards, a scry's; the library's size
  stays). The node is the most visited node of the seat, below the action the seat played (with a multi-select
  answered by one candidate: through its "done" steps), whose canonical key equals the real request's. With reuse on,
  the whole tree is keyed canonically (keys and in-tree action names), so the inherited subtree's own children match
  the next copies' decisions too; the root's actions keep their names (Forge card numbers) and inherited edges are
  matched to them by canonical candidate name.
- **Fresh tree instead** (counted as `tree reuse: <why>` in the search counts): no previous search of the seat, another
  turn (the turn-start memento and any rebuild happen there), a shadow recovery since the previous search, an answer
  of more than one candidate, no matching node. Continuation nodes (a multi-select's later steps, keyed by the old
  request's candidate indices) are not taken over.
- **Budget:** inherited root visits count toward the budget: a search plays budget - inherited visits new simulations,
  at least one per root action. `SearchResult.inheritedVisits` / `inheritedNodes` and the debug line
  (`inherited=visits/nodes`, `reuse=found(...)`) report it.
- **Policy target:** with reuse the root visit counts (the ExIt target in the shards) include the inherited visits,
  which were grown under the previous root. Protocol 17 records it: `SearchRun.tree_reuse` and
  `SearchRun.inherited_visits` (shard columns `search_tree_reuse`, `search_inherited_visits`; the Python reader fills
  both with 0 for protocol 15 and 16 shards).

**Measurement** (same root set as docs/search-perf.md "Copy cost": `gate3-step3-gen2` `n00-g1` + `n10-g1`, first 30
agent decisions each, 52 searches, gen2-c network leaf, `-Dfollow=true` so every setting searches the same roots and
the next root follows the recorded answer). The machine ran a 15-JVM chain at the same time.

| | 1x | 4x |
| --- | --- | --- |
| Next decision found in the previous tree (`measure`) | 44 of 52 (the other 8: 3 first searches of a game or seat, 5 the first in a new turn) | 44 of 52 |
| Depth below the played action | 1 in every case | 1 |
| Visits of the found node / the next search's budget | 0.35 | 0.37 |
| Simulations per decision, off -> on | 31.6 -> 22.5 (-28.8%) | 126.5 -> 88.2 (-30.3%) |
| ms per decision (search), off -> on | 893 -> 684 (-23%; two alternating runs each) | 2908 -> 2338 (-20%; one run each) |
| Answers that differ from reuse off | 9 of 52 (17%) | 9 of 52 (17%) |

For scale: at 1x a reseed alone changes 27% of the answers (docs/search-perf.md, 2026-11-26), so 17% is within what
1x answers move by anyway; this does not say whether reuse plays better or worse. The answer changes include the
change of tree key (canonical instead of the copy session's), not only the inherited visits.

Determinism: sequential harness (20 matches, seed 5000) `different=0`; with reuse off the 52 searches equal the baseline (two runs) and `measure` equals off (1x and 4x); two
runs with reuse on print the same 52 searches. Tests: `CanonicalKeyTest` (another session's numbering gives the same key
and names; another state another key; mulligans and known library cards left out), `TreeReuseTest` (toy games: the
node found past the other seat's node, inherited visits count toward the budget with one simulation per action at
least, the same inputs give the same search).

## Search records (protocol 17, shard schema 2; 2026-11-28 user directive)

- **Per candidate, every searched step** (each step of a multi-step search too): `DecisionStep.candidate_stats`, parallel
  to the step's candidates: visits N, mean value Q (the root seat's win probability in [0, 1], unset when N = 0) and
  the prior logit (unset: the search's prior is uniform). Steps the tree did not reach (finished after the search, no
  visit ratios) have none.
- **Root estimate:** `SearchRun.root_estimate`, the leaf network's value of the root request when a leaf model is
  loaded (one evaluation per search, recorded only), else the root mean (`root_value`).
- **Shards** (`ShardWriter.SHARD_SCHEMA_VERSION` 2, schema metadata `shard_schema_version`): `cand_visits`, `cand_q`,
  `cand_prior` (lists parallel to `visit_ratio`, NaN where missing), `search_root_value` (NaN without search),
  `search_status` (0 no search decision, 1 completed: search ran, every step of it; 2 skipped: `search_skip_reason`
  says why; 3 aborted: the wall-clock safety net stopped the shadow, `SEARCH_SKIP_REASON_SHADOW_STOPPED`). `chosen` is
  unchanged.
- **Kill check per decision:** `DecisionResponse.kill_check` (`KillCheckOutcome`, from the deciding seat's view: 0 not
  checked, 1 none, 2 confirmed kill: attacking with everything is lethal against the best blocks, 3 confirmed death:
  the attack is lethal whatever is blocked) and `kill_check_approximate`, wherever the checker runs (attack and block
  declarations, after the answer; measurement only). Shard columns `kill_check`, `kill_check_approximate`, the same on
  every step of the decision.
- Python reads protocol 15 and 16 shards (schema 1) with `search_status` derived from `search_ran` and
  `search_skip_reason`, `search_root_value` NaN, empty per-candidate lists, no tree reuse and `kill_check` 0.

## Gumbel search (2026-11-28 user directive "Gumbel v2", protocols 18 and 19)

Danihelka et al., "Policy improvement by planning with Gumbel" (ICLR 2022). The default algorithm; UCB1 stays as the
comparison switch `-Dmagicdosa.search.algorithm=ucb1`.

- **Shared formula** (`GumbelMath`, the same as python/magicdosa/targets.py `completed_q`; both sides check the
  fixtures python/tests/data/completed_q_fixtures.json: GumbelMathTest and tests/test_targets.py). q_hat = Q where
  visited, else v_mix = (v + sum_b N(b) * Q_bar) / (1 + sum_b N(b)), v = the network's value of the node (the root
  request's value at the root; at a tree node the leaf value of the walk that added it), or the visit-weighted mean Q
  without a network; Q_bar the prior-weighted mean Q of the visited children (uniform prior: the plain mean). Gumbel v2
  (2026-11-28): q_tilde = (q_hat - min) / (max - min + 1e-8) over the node's children, on by default
  (`-Dmagicdosa.search.gumbelNormalize`); sigma(q) = (c_visit + max_b N(b)) * c_scale * q of q_tilde
  (`-Dmagicdosa.search.cVisit` 50, `.cScale` 0.1); logits all 0 (uniform; no policy head anywhere in the search) unless
  the policy prior is on (below, "Policy prior switch").
  The training target differs on one point (2026-12-03, user decision, audit-data-1203 finding 1): finetune floors the
  normalizer, q_tilde = (q_hat - min) / (max(max - min, q_floor) + 1e-8) with q_floor 0.03 (`--q-floor`, league.json
  `generation.q_floor`; targets.py notes), so nearly equal Q keep nearly equal target probability. The search takes the
  same floor behind a switch (protocol 33, shard schema 8; below, "Normalizer floor in the search"); by default it still
  stretches any spread to the full range. The fixtures stay the unfloored formula.
- **Root:** k = min(16, actions) (`.gumbelK`) candidates by g + logits, g ~ Gumbel(0, 1) from the seed with
  `-Dmagicdosa.search.gumbelNoise=true` (self-play), else 0 (the default: evaluation and gates; ties by a per-action
  rank drawn from the seed). Budget n = actions x 12 x multiplier, as before. ceil(log2 k) rounds of
  floor(n / (rounds * remaining)) simulations per remaining candidate (at least 1), the last round the rest; after a
  round the better half by g + logits + sigma(q_hat) stays (the root's mean completes unvisited ones). Every started
  simulation counts, so at most n run. The answer: the best remaining candidate by the same score, ties by the seed.
  The arms of a round are compared on shared deals by default (below, "Common deals").
- **Below the root** (the other seat's nodes too): argmax over the actions available in the simulation's sample of
  pi'(a) - N(a) / (1 + sum_b N(b)), pi' = softmax(logits + sigma(q_tilde)), v_mix completing unvisited
  actions; availability counted as before; no progressive widening; ties by the simulation's seeded random. Later
  steps of a multi-step root decision are answered by logits + sigma(q_tilde) among their visited actions.
- **Tree reuse** is off in Gumbel mode: an inherited root would carry visits the halving schedule did not give, so the
  rounds would no longer split the budget as defined. `SearchRun.tree_reuse` records false. Reuse stays with UCB1.
- **Recorded** (protocol 18): `SearchRun.algorithm` (UCB1 / Gumbel), `gumbel_noise`, `gumbel_k`, `c_visit`,
  `c_scale`; protocol 19 adds `q_normalize` and marks v_mix completion (protocol 18 runs completed with the root value
  and had no stretch); shard schema 3 columns `search_algorithm`, `search_gumbel_noise` (older shards: UCB1 where search ran).

**Measurement** (2026-11-28, before Gumbel v2's v_mix and normalization; the 117-root set of docs/search-quality-2026-11.md: the first game of each
`gate3-step3-gen2` unit, 30 decisions each, gen2-c leaf, `SearchReplay -Dfollow=true`, reproducible; 114 roots are
searched now, the 3 others have one candidate and are skipped). Gumbel without noise (the gate setting); UCB1 with
tree reuse off, so both start from a fresh tree. One run each; the machine ran other sessions' JVMs.

| | UCB1 1x | Gumbel 1x | UCB1 4x | Gumbel 4x |
| --- | --- | --- | --- | --- |
| Answers 1x vs 4x differ | 36 / 114 (31.6%) | 39 / 114 (34.2%) | | |
| Root top-visit share (mean) | 0.437 | 0.449 | 0.464 | 0.448 |
| Pass share of priority answers (93) | 31.2% | 22.6% | 26.9% | 31.2% |
| ms per searched decision | 961 | 970 | 4,272 | 3,683 |
| ms per simulation | 19.7 | 19.9 | 22.0 | 19.0 |

Gumbel against UCB1 at the same budget: 38 of 114 answers differ at 1x, 27 at 4x. 65 of the 114 roots have two
actions: Gumbel's k = 2 is one round that splits the budget evenly (top-visit share 0.5 by construction), and the
answer is the higher mean value; so the top-visit share is mostly structural here and not a measure of confidence.
The pass share is per answer; with Gumbel the answer no longer follows the visit counts. The earlier UCB1 figure (27 of
117 differ, 1x vs 4x) was measured before the network-at-the-horizon, boundary-value and single-candidate changes.

**Gumbel v2 re-measure** (v_mix completion and normalized Q on, noise off; same 114 searched roots and settings as the
table above; one run each, after the chain's 02:00 runs had started, so the machine was busier than for the first
table):

| | UCB1 1x | Gumbel 1x | Gumbel v2 1x | UCB1 4x | Gumbel 4x | Gumbel v2 4x |
| --- | --- | --- | --- | --- | --- | --- |
| Answers 1x vs 4x differ | 36 (31.6%) | 39 (34.2%) | 35 (30.7%) | | | |
| Root top-visit share | 0.437 | 0.449 | 0.449 | 0.464 | 0.448 | 0.448 |
| Pass share of priority answers (93) | 31.2% | 22.6% | 24.7% | 26.9% | 31.2% | 31.2% |
| ms per searched decision (wall) | 961 | 970 | 1,323 | 4,272 | 3,683 | 4,508 |
| Search-thread CPU ms per decision | 881 | 897 | 1,140 | 3,976 | 3,453 | 4,243 |

Gumbel v2 against Gumbel without normalization: 23 of 114 answers differ at 1x, 24 at 4x; against UCB1: 44 at 1x, 38
at 4x. The root top-visit share does not move: the halving schedule sets the visits, and the stretch changes only
which half stays and the order below the root. The v2 runs cost 27% (1x) and 23% (4x) more search-thread CPU; part
of that may be the busier machine, and part the extra network evaluation of the root (v for v_mix, once per search)
and the per-comparison recomputation of the root's sigma in the halving sort. Not separated yet.

## Identical root candidates are one arm (2026-11-29 log review, finding 5)

Two root candidates are one arm when they are the same action on objects of identical content
(`CanonicalKey.contentName`: the candidate with its entity IDs cleared, then every field but IDs of each object it
refers to; an ID that names no object of the observation never merges). Typical: two copies of a land or spell in
hand, two identical untapped lands' mana abilities, identical library cards shown by a search, two identical tokens
as targets. `ForgeSearchGame.rootArms()` maps each later member to the first candidate of its class (its
representative); `-Dmagicdosa.search.rootArms=false` turns it off.

- **Budget and search:** the budget counts arms (arms x 12 x multiplier); Gumbel's halving and UCB1's root selection
  use representatives only; the answer is a representative (the first of its class), so it never splits visits between
  identical moves.
- **Records:** every member reports its arm's N and Q (`visits`, the first step's visits and mean, so
  `candidate_stats` and the visit ratios), so identical candidates get identical targets. The visit ratios are
  normalised over the reported visits, members included, so an arm of m members holds m times its share there; a
  target that wants one share per arm can divide by the class size (members have identical encodings).
- Only the root's first step is merged; later steps of a multi-step root and nodes below the root are unchanged.

Measured on the 117-root set (1x, Gumbel v2, gen2-c leaf, follow, reproducible, one run each, merge on and off on the
same build). The current build (after the library-identity fix 90734c4) no longer follows these older logs exactly
(10 recoveries, 18 searches skipped), so 100 roots are searched in both runs:

| | merge off | merge on |
| --- | --- | --- |
| Roots with identical candidates | | 24 of 100 (30 members merged) |
| Simulations | 3,456 | 3,096 (-10.4%) |
| ms per searched decision | 1,115 | 1,039 |
| Answers that differ | | 14 of 100, all in merged roots: 7 another member of the same arm, 7 another move |

The merged roots were nearly all priority decisions with two or three copies of a land or spell in hand. The Arid Mesa
library search of the log review is not among these roots (no library search root in their first 30 decisions).

## Combat leaf (2026-11-29 user directive item 1, `-Dmagicdosa.search.combatLeaf`, on by default)

Default `forge-ai` since the user's 2026-11-29 decision after the measurement below; `off` and `random` are switches.

With a leaf network, a simulation that leaves the tree between declare attackers and combat damage is not valued
where it leaves. The copy plays on with a fast policy (`forge-ai`: Forge AI on the decision layer, `random`: the
uniform random policy; `policy`, a measurement switch since 2026-12-01: the leaf network's policy head) until combat
damage is over. The network then values the first request
after combat; a game that ends meanwhile gets its exact result. Mana payment stays with Forge AI (damage assignment and
trigger order are answered by the fast policy since P3), and the rest of an attack declaration the walk left part-way is
finished at random, as in a rollout. The plain Forge AI rollout swap and `session.quiet()` are skipped while the
combat playout runs. Protocol 21 records the setting in effect as `SearchRun.combat_leaf` (OFF without a leaf model).

**Measurement** (build a0174e6 + this change, gen3-d leaf, Gumbel 1x, 12 per candidate, reproducible,
`SearchReplay -Dfollow=true`, logs of `gate1-gumbel-vs-greedy` from build 9b2b3a1; the Gumbel side's seat only):

- Set A: every attack declaration of the Gumbel side whose recorded kill-check verdict was KILL (272 roots in 478
  games; `-Dmagicdosa.replayKillRoots=true` searches only those and follows the log elsewhere; the kill checker judges
  the search's own answer). All 272 were searched and judged on the current build.

  | | off | forge-ai |
  | --- | ---: | ---: |
  | kill missed (no or partial attack) | 33 / 272 = 12.1% | 5 / 272 = 1.8% |
  | per root: missed -> taken / taken -> missed / missed both | | 30 / 2 / 3 |

  The log itself had 29 / 272 (10.7%). Arms ran in parallel, so set A's times are not compared.
- Set B: the first game of each unit (5 games, 362 searched decisions, 12,564 simulations), every decision searched,
  arms run one after the other (another session's JVM was running throughout):

  | | off | forge-ai |
  | --- | ---: | ---: |
  | tree exits inside combat | 2,098 of 9,958 network tree exits (21.1%; 16.7% of all simulations) | 2,111 played on: 1,803 valued after combat, 308 game over |
  | ms per searched decision | 1,052 | 1,129 (+7%) |
  | ms per simulation | 23.0 | 25.8 (+12%) |
  | simulations ending in game over | 111 | 408 |

- The 5 roots still missed with forge-ai have root values 0.98-0.9996 or exact visit ties between attacking and not
  (for example gg0-10-g3 D128: visits 12 / 12, value 0.835, answered "no attack"): no preference for winning sooner
  (log review 2026-11-29 finding 2), not combat valuation. Renderings: `E:/magicdosa-runs/log-samples/combat-leaf/`.

## Horizon lifted (2026-11-29 user directive item 3, `-Dmagicdosa.search.horizon=none`, protocol 23)

`SEARCH_HORIZON_NONE` cuts no simulation at a turn boundary. With a leaf network the leaf is where the walk leaves the
tree; inside combat the combat leaf plays on through combat damage (default `forge-ai`, as under every horizon). Without a network a simulation plays to the game's end.
`SearchRun.horizon` and `SearchRun.combat_leaf` record the settings in effect. It is a switch until the gen0
regeneration; then `SearchConfig.DEFAULT_HORIZON` becomes `NONE` (one build, one setting) and `next-turn` stays a switch.
For the later SPRT (same net, horizon on vs off, 1x): `-Dmagicdosa.sideB.magicdosa.search.horizon=none` with
`sprt-gate.sh` (the runner forwards `magicdosa.search.*` to each side's agent-core).

**Measurement output** (always on, never read by a decision): agent-core's summary line and `SearchReplay` end with
`depth sims=N decisions=mean/max turns=mean/max pastTurn=% heapMaxMb= liveMaxMb=` (`SearchDepth`): each simulation's
tree decisions (root steps included) and turns from the root to its end, and the heap after each search (used, and the
heap pools' live set after their last collection). ms per searched decision stays in the timing line
(`search.decision`).

**Measurement** (gen3-d on a build of c0dd52f + this change, since encoder-5 models are refused on main; Gumbel 1x,
combat leaf forge-ai in both arms, reproducible, `SearchReplay -Dfollow=true`, the first game of each
`gate1-gumbel-vs-greedy` unit, the Gumbel seat; 362 searched decisions, 12,564 simulations, one run after the other):

| | next-turn | none |
| --- | ---: | ---: |
| tree decisions per simulation, mean / max | 3.08 / 10 | 3.31 / 11 |
| turns from the root to the end, mean / max | 0.238 / 1 | 0.239 / 2 |
| simulations past a turn boundary | 23.8% (cut there, boundary value) | 23.8% (played on to the tree exit) |
| ms per searched decision | 1,047 | 1,164 (+11%) |
| ms per simulation | 23.8 | 27.0 |
| heap max / live set after GC (MB) | 846 / 588 | 873 / 595 |

The walk rarely goes deeper than the next turn: at 12 simulations per candidate the tree leaves within a turn in 3 of
4 simulations either way, so lifting the horizon mostly turns the 2,995 boundary values into tree-exit values a few
decisions later.

## Copies know what the shadow session knows (2026-11-29 pre-gen0 audit B1, `-Dmagicdosa.search.inheritKnowledge`)

Before, each simulation's copy got a fresh `ForgeGameSession` that knew only Forge's own view. The leaf network
therefore valued copy requests whose observation knew less than the real game's of the same state: no mulligans, the
opponent's hand cards the seat had seen were hidden, library cards whose place it knew were hidden, and the match
context was rebuilt from the shadow's registered decks. In games 2 and 3 those decks are belief samples, so the
opponent's main deck and `seen_in_earlier_games` were wrong. `deal()` also dealt those known cards anew.

- `ForgeGameSession.inheritKnowledge(shadowSession)` (after `attachToCopy`, cards matched by Forge card number) carries
  over:
  - the objects each seat has seen (taken at the copy's first ID sync, for a card still in the zone it is in now in
    the shadow; an anchored copy is older);
  - the library places it knows;
  - the mulligans and the opponents' cards seen in this game;
  - `seenInEarlierGames`, the first player, and the shadow seat's match context (the real game's);
  - protocol 25-26 session state: each object's entry turn and step and its control turn (the copy's first sync would
    date every object to the root's turn), and the library looks a shuffle made stale.
  - Nothing is matched by entity ID: the copy issues its own IDs (protocol 26's salted first order and shuffle re-issue
    included), and only the root observation renumbered by content is compared.
- `deal()` keeps fixed every hidden card the shadow session knows now (`knowsNow`: what its observation shows, so not a
  library look a shuffle made stale, plus `identityKnown`: a hand card seen as that object, a library card whose place
  is known or that is shown for the choice under way). Without inheritance it keeps what Forge shows, as before.
- **Check** (`-Dmagicdosa.search.checkRootObservation=true`, measurement only): every simulation compares the copy's root
  request with the real one (`CanonicalKey.observation`: IDs renumbered by content, identical objects sharing a number;
  candidates, constraints, the combat summary and the available mana left out: agent-core derives the last two from the
  copy's game at its leaves). It is counted in the search counts.
  - Test: `SearchScenarioTest.copiesObserveTheRootAsTheRealGameDoes` (mulligans and a seen opponent hand card): 40 of 40
    copy roots differed without the knowledge, 0 of 36 with it.
  - Replay of 6 gate1-gumbel-vs-greedy games (`gg1-0-g1..g3`, `gg2-11-g1..g3`, 30 decisions each, `SearchReplay 1 1 30`,
    follow, reproducible): 384 of 384 copy roots differed before (mulligans, game 2 and 3 match context, seen hand and
    library cards), 10 of 384 after.
  - The 10 are copier differences, not knowledge: a stack copy counting a spell cast once more
    (`spells_cast_this_turn`, 2; fixed with S2 below), a stack item's `source_id` (2, not fixed), and a two-colour mana
    pool copied in another order (6, not fixed).
  - After the rebase onto protocol 26 (encoder 7 reads `cards_drawn_this_turn`), every copy read 0 draws this turn: the
    copier left the player's draw counters out. `GameCopier` copies them now (draws this turn, extra draws, the draw
    step's, last turn's, cards in hand at turn start, explores; `docs/upstream-candidates.md` 22).
- `-Dmagicdosa.search.inheritKnowledge=false` gives the old copies, for comparison only. Protocol 27 records the setting
  as `SearchRun.copy_knowledge` (shard column `search_copy_knowledge`).
- No encoder or shard change: the real requests the shards encode are unchanged. Searches and their targets change,
  because the leaf values do.
- `CanonicalKey.of` (tree reuse, UCB1 only) still leaves mulligans and library objects out of its key. The copies now
  match the real session there too, so these exclusions could go, but tree reuse is off under Gumbel and changing the
  key was not measured; it is left as it was.

## Settings that change the targets, in the shards (protocol 27, shard schema 5; 2026-11-29 pre-gen0 audit S3)

Shards could not tell apart searches whose targets differ by settings `SearchRun` recorded only in the protocol log
(the combat leaf, the completed-Q constants), or did not record at all (root arms, copy knowledge). Protocol 27 adds
`SearchRun.root_arms` and `SearchRun.copy_knowledge` (false in older runs, whatever they did).

Shard schema 5 adds these columns per row, set where search ran and 0, NaN or empty otherwise. Python's reader fills
the same "not recorded" values for older shards:

- `search_gumbel_k`;
- `search_c_visit`, `search_c_scale`;
- `search_q_normalize`;
- `search_combat_leaf` (the protocol's `CombatLeaf` value);
- `search_root_arms`, `search_copy_knowledge`;
- `search_leaf_model`, `search_leaf_model_sha256`.

## A stack copy no longer changes the shadow (2026-11-29 pre-gen0 audit S2)

`GameCopier.copyStack` puts each spell on the copy's stack with `MagicStack.add`, which also records a cast.

**What went wrong.** The spell's paying mana was the original players' mana, so the add counted it as spent by the
original player (`Player.addExpentThisTurn`). That queued a `ManaExpend` trigger in the original game, which is the live
shadow or the anchor, and raised its `expentThisTurn`. The guard in `determinize` only counted this: 72 times in
229,968 copies on gate1's Gumbel side, and 1 in 16 replayed games, where it now names the trigger (`ManaExpend`). The
add also counted the spell once more in the copy's cast lists, giving one extra `spells_cast_this_turn`.

**The fix.**

- The add sees no paying mana.
- The copy's spell then gets the original's paying mana as mana of the copy's players.
- The copy's cast lists and spells cast this game are put back as they were before the stack copy. `copyCastLists`
  rebuilds them from the original.

Test: `GameCopierStackTest.copyingAPaidSpellLeavesTheOriginalAlone`, plus the flashback test. Without the fix the
original's waiting triggers go from 0 to 1, and the copy shows 2 spells cast instead of 1.

## Policy prior switch (2026-11-30 directive "preliminary gen0" item 4, `-Dmagicdosa.search.prior`)

`uniform` (the default) keeps every logit 0: the search is the same as before the switch, visit for visit
(`GumbelPriorTest.uniformSearchesAsBeforeTheSwitch` checks visit counts recorded on main 84d47bb; the sequential
determinism harness was run again). `policy` gives the Gumbel search the leaf network's policy head as its prior, as
Gumbel MuZero does; UCB1 refuses it, and a search with no leaf model refuses it (no silent uniform).

- **Logits:** log of the policy head's softmax over the decision step's candidates (`Evaluator.Evaluation.priors`; a
  constant shift does not change any score). A softmax underflow (p = 0) is kept finite at log(Float.MIN_NORMAL).
- **Root:** from the same evaluation that gives the root value (`ForgeSearchGame.rootPriors`, once per search). They
  enter the top-k pick (g + logits), every halving cut and the answer (g + logits + sigma(q_tilde)), and Q_bar in v_mix
  (prior-weighted).
- **Root arms:** an arm's logit is the log-sum-exp of its members' logits: the arm is one move offered several times,
  so its prior is the members' summed probability (taking the representative's own logit would penalise a move for
  being offered twice). Every member is recorded with its arm's logit, matching the arm's statistics.
- **Tree nodes** (the other seat's too, and later steps of a multi-step root decision): pi' = softmax(logits +
  sigma(q_tilde)) and the steps' answer logits + sigma(q_tilde). A node gets its logits from the leaf evaluation of the
  walk that created it (the network values that decision anyway, `Chooser.leafPriors`); a node created where no such
  evaluation happened (the combat leaf playing on, the horizon) asks the network once when it is first selected
  (`Decision.priors`, lazy). A later sample offering an action the node has no logit for asks again and adds only the
  new actions, shifted by the mean difference over the shared actions so both softmaxes share a scale (rare: the
  actions are visible to the deciding seat, so one information set nearly always offers the same set).
- **Records:** the steps' `Method.prior` is `PRIOR_LEARNED_HEAD` (shard column `prior`) and `CandidateStats.prior`
  (shard column `cand_prior`) holds the logit the search used; with `uniform` both stay as before (`PRIOR_UNIFORM`,
  unset / NaN). No proto or shard schema change: both fields existed. Python's completed-Q target
  (`finetune.batch`) already reads `cand_prior` as its logits, so the target matches the search that made it.
- **Cost:** one extra network evaluation per tree node at most (usually none: the creating walk's leaf evaluation is
  reused); nothing time-dependent.
- **When to turn it on:** only for a champion with a passing prior-health verdict (docs/league.md, "Prior health");
  the league loop refuses `-Dmagicdosa.search.prior=policy` otherwise.

### Uniform share in the root prior (2026-12-05 user decision "탐색 보장", protocol 40, shard schema 11)

gen0's search prior is the policy head. The head learns from Forge AI, which never plays some moves (Mishra's Bauble,
Slickshot plot), so it gives them almost no prior, and the search would almost never look at them. With the policy
prior, the root's prior is

  prior(arm) = (1 - mix) x p(arm) / sum p + mix / arms

over the root's arms (an arm's p is its members' summed policy, as above), and its logit is the log of that
(`IsMcts.rootLogits(..., mix)`). `-Dmagicdosa.search.priorMix`, **0.2 by default with `prior=policy`** (the user's
starting value), 0 turns it off; the uniform prior has nothing to mix (refused above 0). The root only: tree nodes and
the later steps of a multi-step root decision keep the plain head.

- **Why a mix, not a minimum probability per candidate** (the user left the choice to the simpler one): the mix is one
  affine step that stays a distribution, so nothing is renormalized and nothing interacts with the arms' log-sum-exp; a
  floor has to clip and renormalize, which moves every other candidate's prior by an amount that depends on how many
  were clipped. Both give a never-played move at least a fixed share (mix: mix / arms; a 20% mix over 10 arms is a 2%
  floor), so the floor would buy nothing extra.
- **What it does with noise off (gates, evaluation):** the mix is monotone in p, so the order of the arms is unchanged:
  the top-k that enters sequential halving is the same set. What changes is the logit gap that a completed-Q bonus has
  to beat at each halving cut and at the answer: a move at p = 1e-7 sits about 16 logits below the head's choice, out of
  reach of sigma(q) (at most (c_visit + max N) x c_scale, about 5-12 at 1x); mixed at 20% over 6 arms it sits about 3.4
  logits below and wins on value (`GumbelPriorTest.theMixLetsAMoveTheHeadNeverPlaysWinOnItsValue`). With more arms than
  gumbelK (16) a never-played move outside the top 16 is still not entered with noise off; Gumbel noise (self-play)
  enters it.
- **Records:** `SearchRun.prior_mix` (shard `search_prior_mix`; 0 without the policy prior and in protocol 38 and older
  runs, NaN without search) and the search's describe line ("policy prior mix 0.2"). `CandidateStats.prior` /
  `cand_prior` hold the mixed root logits, the prior the search used, so the completed-Q target
  softmax(logits + sigma(q_tilde)) is the search's own improved policy, mix included.

## Budget randomization (2026-11-30 directive "처리량" item 3, protocol 29, shard schema 6; self-play only)

KataGo-style playout cap randomization, the first step of the planning doc "탐색 예산 배분과 속도": search games are
slow because of the simulation count, and most self-play decisions only need to give the value head a position and
the game a reasonable move. `BudgetRandomization` (agent-core `magicdosa.agent.search`).

- **Settings:** `-Dmagicdosa.search.fullBudgetP=p` turns it on; `-Dmagicdosa.search.reducedBudgetFraction=f`
  (default 0.25 once p is set; f alone is refused). Starting values p 0.25, f 0.25; another session measures the right
  ones. **Off by default:** without p every decision gets the full budget and the search is the same as before
  (`BudgetRandomizationTest.offByDefault`; the sequential determinism harness, randomization off, unchanged).
  The league loop refuses both properties on promotion, benchmark, gate and acceptance runs and the holdout run.
  Since 2026-12-07 it turns on per deck and seat (docs/league.md, "Budget randomization per deck and seat"): a deck
  is turned on by hand (league.json `budget_random.on`, empty by default; no automatic rule), and only the
  side playing it gets the properties (`-Dmagicdosa.side<X>.magicdosa.search.*`, its own agent-core).
- **Assignment:** per searched decision, full with probability p, else reduced. The draw is
  `SplittableRandom(seed ^ salt).nextDouble() < p`, with `seed` the decision's search seed (request seed ^
  `magicdosa.search.seedSalt`), its own salted stream, so the simulations' draws do not move. No clock, no shared
  generator: the same seed gives the same assignment, in reproducible mode the same game.
- **Full budget:** `SearchConfig.budgetFor(arms)` as before, arms x 12 x multiplier (arms after root-arm grouping).
- **Reduced budget:** `min(full, max(floor, ceil(f x full)))`. The floor is what Gumbel sequential halving needs:
  k = min(gumbelK, arms) candidates enter, R = ceil(log2 k) phases, phase r keeps m_r = ceil(k / 2^r) candidates, and
  each gets at least one simulation per phase, so

  `floor = sum_{r=0}^{R-1} ceil(k / 2^r)` (k = 1: 1; k = 16: 16 + 8 + 4 + 2 = 30; UCB1: one per arm).

  `floorGivesEveryPhaseOneSimulationPerCandidate` runs `Halving` at exactly the floor for 1..40 arms and checks every
  phase runs and simulates every remaining candidate. At 1x with f = 0.25 the floor never binds (3 x arms > floor for
  any k); it binds for some arm counts once f is below about 0.18 (k = 9: floor 19 of a full 108).
- **Floor rule (kill):** at the viewer's attack declaration, when the confirmed-kill checker finds that attacking with
  everything the candidates allow kills the weakest opponent (the verdict recorded as `kill_check` KILL), the decision
  always gets the full budget (`ShadowSearchBridge.attackKillPossible`, computed before the search; a checker failure counts
  as a kill). No floor rule by decision type. The DEATH verdict (blocks that cannot prevent lethal) does not force it.
- **Records:** `SearchRun.reduced_budget` (budget < full_budget), `full_budget`, `full_budget_p`,
  `reduced_budget_fraction` (0 when off); `budget` is the budget used. Shard: `search_status` 4 (reduced budget) and
  `search_full_budget`; `search_budget` the budget used. Live stats count `budget: full`, `budget: reduced`,
  `budget: full (kill)`.
- **Training:** a reduced-budget decision is a value target only: Python's `shards.policy_target_rows` (and
  `policy_rows`) leave out search_status 4, so neither the visit-ratio nor the completed-Q target uses it
  (docs/python-training.md).

Expected simulations per searched decision, relative to full, with the floor not binding and ignoring forced kills:
`p + (1 - p) f` = 0.25 + 0.75 x 0.25 = **0.4375** (2.3x fewer simulations). Forced-full kill decisions raise it a
little (they are a small share of attack declarations). Wall time falls less than the simulation count: per-decision
costs that do not scale with the budget (anchor copy, root evaluation, decisions that are not searched, Forge AI's
moves) stay; measured by the session measuring p and f.

Offline bench (2026-11-30, `SearchReplay 12 1 40` with `-Dfollow=true`, reproducible, no leaf model, one recorded game
`exp-encoder8/brood-branch/.../Broodscale-vs-Broodscale-m0-g1`, 37 searched roots; the determinism harness ran
alongside, so wall times are noisy): off 1596 simulations, search thread CPU 165.8 s; p = f = 0.25: 534 simulations
(0.335 of full; 5 of 37 roots drew full, fewer than the expected quarter), CPU 57.9 s (0.35), replay total 301 s ->
112 s. The search's CPU scales with the simulations; self-play throughput was not measured (self-play is on hold).

## Normalizer floor in the search (2026-12-03 user decision, protocol 33, shard schema 8)

"차이가 거의 차이 안나면 그 수도 둘 경우가 있어야해": moves whose completed Q are nearly equal must sometimes be played.
`GumbelMath.normalized` takes the floor of the training target, q_tilde = (q_hat - min) / (max(max - min, floor) + 1e-8):
- `-Dmagicdosa.search.qFloor` (default 0 until 2026-12-05, now 0.05: "Normalizer floor at the root" below): where the
  root's answer is picked, i.e. sequential halving and the final answer (g + logits + sigma), and the answers of a
  multi-step decision's later steps. Self-play sets 0.03, the training target's floor.
- `-Dmagicdosa.search.qFloorTree` (default 0): the completed-Q selection below the root.
- 0 computes the plain stretch exactly as before (bit for bit, `GumbelMathTest`), so gates and evaluation are unchanged.
  With the noise off and a uniform prior the root floor changes nothing either: it scales every sigma by the same
  factor, and the halving order and the answer are argmaxes. It matters with the Gumbel noise (self-play) or the policy
  prior.
- Recorded per search: `SearchRun.q_floor`, `q_floor_tree`; shard columns `search_q_floor`, `search_q_floor_tree`
  (protocol 32 and older shards read 0 where a search ran).

Toy search (`Values`, 12 per candidate, noise on, 2000 seeds): two arms 0.002 apart are played 0.997 / 0.003 without
the floor and 0.62 / 0.38 with 0.03; 0.005 apart 0.75, 0.01 apart 0.89, 0.03 apart unchanged (0.997); three arms 0.001
apart 0.96 / 0.04 / 0.00 against 0.41 / 0.34 / 0.25.

Below the root the floor is off by default. A node's value is the mean of the samples backed up through it, so
spreading visits over nearly equal children leaves it nearly where it was: a toy tree with a sure 0.50 at the root
against a node of four equal children (true value 0.495, 0.50 or 0.505, reward noise 0.01) gave the same root answer
for all 600 seeds with qFloorTree 0, 0.03 and 10. What the floor below the root does change is where the visits go
(broader, less deep on the noise-best line), which can change search strength in gates as well; switch it on only
after an SPRT gate against 0.

## Canonical node keys (2026-12-03 audit G5, protocol 35, shard schema 9; `-Dmagicdosa.search.nodeKey`)

**The defect.** Gumbel search does not reuse trees, so below the root a node was keyed by the copy session's raw
information key (`infoKey`). A copy session numbers its objects in an order of its own (protocol 26: secret start
order, a library reissued at each shuffle), so one information set got a different key in nearly every simulation (an
Island was ID 8 in one copy and 99 in the next). Every simulation made a new node, and each walk left the tree at the
first request after the root. In gen1 u0 (20 shard files), 602 of 817 searches had `search_nodes - 1 >= budget`.
- Seen as audit G5. Izzet cast Mutagenic Growth at 2 life ({G/P}, paid with its last 2 life; 13 of 497 games).
  Fiery Islet's "{T}, Pay 1 life" at 1 life did the same (131-g2, 133-g2).
- The copies pay the life. The walk stopped at the spell's target request, before the payment, and the leaf network
  valued that request. Q(cast) was above Q(pass).

**The fix.** By default (`canonical`) a node below the root is keyed by `CanonicalKey.node`: the information key with
its entity IDs renumbered by the order of the objects' contents.
- Its actions are named the same way.
- A later step of a multi-step selection is keyed by the chosen candidates' canonical names, sorted unless the order is
  the answer. Before, it was keyed by candidate index, and a copy may list the candidates in another order. The root's
  own later steps are keyed by the root's names as well (audit-search remark a).
- `-Dmagicdosa.search.nodeKey=raw` restores the old key, for comparison and to reproduce older runs.
- `SearchRun.node_key` and the shard column `search_node_key` record it: 1 raw, 2 canonical, 0 not recorded. Protocol 34
  and older read 0, meaning raw.
- With UCB1 and tree reuse on, nodes were already keyed by `CanonicalKey.of`, and that path is unchanged; it is recorded
  as `node_key` 3 (reuse). With reuse measured (`treeReuse=measure`), nodes use the raw key and record 1.
  Tree reuse's key leaves the library out. A candidate naming a library card used to become `card_id: 0`, and all such
  candidates collapsed into one action (audit-search remark b). Such candidates are now named by the card's content as
  the observation shows it. A card the observation does not show keeps its place among candidates of the same name.
  `CanonicalKeyTest.libraryCandidatesKeepApartUnderTheReuseKey` covers this.
- `SearchRun.depth_mean` / `depth_max` (shard `search_depth_mean`, `search_depth_max`) record the tree steps per backed-up
  simulation (the walk's path, the root's steps included), because the node count alone cannot show that the tree grows.
  The MG scenario: raw 1.0 / 1, canonical 1.875 / 3.

**What the key keeps apart (checked).**
- **Hidden information.** The key is built from `infoMessage`: the request without candidates and constraints, and
  without hand and library objects whose identity the seat does not know.
  - Unlike `CanonicalKey.of` (reuse across sessions), it keeps the library cards the seat knows (a scry's, a
    mulligan's bottom) and the mulligan counts. Every copy of one search starts from the same shadow and knows the
    same (`copy_knowledge`).
  - Two states that differ only in hidden cards share a node, as an information set should.
  - A reference to a hidden object becomes 0, so it exposes no per-copy identity. A candidate that names such an object
    gets an occurrence suffix (`~1`, `~2`), so no candidate is lost to "a key offered twice is one action". The seat
    cannot tell those objects apart, so their order carries no information.
  - Counted as "node key: candidates naming objects outside the key". `-Dmagicdosa.search.nodeKeyStats` also counts the
    tree's requests by type, marking those whose candidates share a name.
- **Per-copy identities.** Objects are numbered by their content with IDs blanked; ties fall back to the copy's IDs.
  - Objects of identical content are interchangeable for the seat.
  - A tie broken differently can only split one information set into two keys (less sharing), never merge two
    different ones: every field but the IDs stays in the key.
- **Decision context and step.** The request's type, context (prompt, source, ability, costs paid so far), game step,
  seat, and the chosen-so-far suffix are all in the key.

**Measured (cheap only; gen1 held the lock, the machine was busy).** SearchReplay of the first 60 decisions of gen1
`sgen1-96-g1` (50 searches, 12 per candidate, leaf model gen0 713e2826), raw vs canonical:
- **Depth:** tree decisions per simulation 1.94 → 2.75 (max 3 → 7); simulations reaching the next turn 22.5% → 35.1%.
- **Key cost:** 0.12 ms raw vs 1.74 ms canonical per non-root request (`search.nodeKey`; 4.4 s of 72.8 s of search).
- **Search time:** first run 28.5 s → 39.5 s (+38%). A second run measured 72.8 s canonical, with copy time doubled as
  well, which is noise from the shared machine.
- The deeper simulations cost more than the key. The roots-v3 speed regression and a strength check against the raw
  key are still to be run under the lock.

Tests: `LifePaymentSearchTest`.
- Mutagenic Growth at 2 life: Q 0.042 vs pass 0.458 (raw: 0.5 = 0.5).
- Fiery Islet + Lightning Bolt at 1 life: Q 0.125 vs pass 0.5 (raw: 0.5 = 0.5).
- The tree grows past one step: 13 nodes for 24 simulations (raw: 25).
- audit-search T1: Bloodstained Mire and Preordain (scry 2, a multi-step pick of cards re-dealt in every copy) inside
  the tree. 140 in-tree CHOOSE_CARDS requests, none with candidates sharing a name. With `CanonicalKey.of`'s
  library-free key, all 152 had merged names.
- UCB1 with tree reuse on still keys by `CanonicalKey.of`, so its library candidates collapse as T1 describes. UCB1 is a
  comparison switch only, and that path is unchanged here.

### Search-health check: copy-invariant keys (2026-12-03 user decision B)

`NodeKeyInvarianceTest` runs the same searches twice. The second time every copy session gets another seed
(`ForgeSearchGame.COPY_SEED_TWEAK`, tests only), which changes only how the copies number their objects. Every tree key
and action list (`KEY_TRACE`, tests only) must come out the same.
- **Coverage:** two Preordains in hand (root arms and multi-step root steps), the scry 2 below the root (multi-step card
  picks), and Bloodstained Mire's library search.
- **Raw key:** the same test with the raw key shows different keys below the root, so the check can fail.
- **Two leaks it found, now fixed:**
  - A step's candidates were listed in the copy's order, which decides selection ties and rollout picks. Canonical
    nodes now list them in canonical-name order.
  - The canonical message kept sets listed in entity-ID order (`PotentialCast`, `OpponentCastable`, `Attack`,
    `Block`). They are now sorted by content.
- **Not a key leak, left as it is:** when two sources of one payment kind differ only in observation fields the kind
  ignores (an Island played this turn beside an old one), the adapter picks the first by entity ID. So copies with
  different salts can tap different ones. The scenario avoids that case.

## Anchored copies replay to the root (2026-12-03, audit G8)

A root inside an action is searched from an anchor (the root seat's last priority decision); the copy replays what
happened since, and every copy root must equal the real request (`-Dmagicdosa.search.checkRootObservation`;
`-Dmagicdosa.search.checkRootObservationEach` prints each differing root once; `AnchoredRootObservationTest` on seven
gen1 logs).

- The root seat's recorded answers are replayed by candidate (cards by Forge card number); a recorded mana payment taps
  the land the real game tapped (`AgentPlayerController.sourceInKind`, decided once per step).
- The other seat's recorded actions since the anchor (passes, casts, activations, land plays with their targets,
  mana payment and the cards paid as a cost, `cost_ids`) are replayed too (`Anchor.others`); the cards it cast or played stay in its hand in the deal.
  A payment step neither game asks (one option) taps the source the recorded payment names (12-05: the land tapped
  for one spell and sacrificed for the next is not among the cards the root shows tapped).
- A stack item whose source has left its zone keeps an ID no object has (matched from the bottom of the stacks).
- **The other seat's choices before the root (C1, audit-adapter; closed 12-06 for what the record shows):** a request
  of the other seat that is no part of a recorded cast or activation is answered from its public choices since the
  anchor (`Anchor.record`, `Client.recordedChoice`): the request's engine method (`ForgeGameSession.askingMethod`)
  names the `ResolutionChoice` (a surveil's graveyard cards and their order, a fetched or chosen card, a yes / no, an
  unless cost paid or not); a trigger order comes from `TriggerOrderChoice` and a triggered ability's targets from
  `TriggeredAbilityStacked`. A card-choice cost comes from the recorded action's `cost_ids` (mod-0-g3 decision 119: the
  copy's Forge AI sacrificed the other Mountain in all 24 copies). Cards that left its hand since the anchor and are
  shown now are dealt into its hand, so the replayed choice finds them.
  Three things the recorded answers needed (12-06, gen0-c305 mixed-prior logs):
  - A recorded target that has ceased to exist by the root (a token) is found by its Forge card number
    (`EntityIds.cardNumberOfFormer`; mxs-24-g3: a Lightning Bolt at a Monk token went to the player in every copy).
  - Games 2 and 3: a card the record shows after the anchor may be one the shadow's sampled 60 did not have (the
    reveal brings it in from the sideboard). Anchor copies keep the sideboards (`GameCopier.withSideboards`), a search
    copy keeps them only when such a card is needed, and the deal trades it for the sampled card that went out
    (mxs-7-g2: a surveil's Expressive Iteration no copy had).
  - The other seat's recorded priorities are every priority it had, also those it was not asked at (an
    engine-handled pass: nothing to do). With the copy's dealt hand it is asked at other priorities than in the real
    game; an engine-handled pass in the copy takes one recorded priority too. Counting only the asked ones made its
    next spell come a priority late or not at all (mxs-7-g2 decision 213).
- **What the record does not show** follows the copy's deal and is counted ("replay: the other seat's recorded scry
  count, its cards by the copy's deal", "... hidden order, left as the copy has it"): which cards a scry put on the
  bottom, an order inside a library. A request the record does not answer at all is answered by the policy head
  (12-06 user decision; the leaf model's, as in the turn playout), never by the copy's Forge AI. It is counted with its
  cause ("before the root, not answered from the record: <method> (<why>)", then "before the root, answered by the
  policy head: <type>"). The same holds for the other seat's requests before an unanchored root. Without a model the
  simulation fails ("before the root, no model to answer: <type>", a search failure). A request with no candidates is
  the engine's own step, as in the real game. 0 cases in the gen0-c305 mixed-prior logs.
- Floating mana the other seat made outside a payment (`ACTIVATE_MANA_ABILITY`) is not replayed (≤0.27% of roots).

### Real gen1 roots (audit-skew recheck, 2026-12-03)

`RealRootLifePaymentTest` replays two gen1 logs into the deciding seat's shadow and searches only the root (flat leaf
network, 12 per candidate).
- **The roots:** sgen1-96-g1 D139 (Mutagenic Growth at 2 life) and sgen1-131-g2 D108 (Unholy Heat paid with Fiery
  Islet's 1 life at 1 life).
- **Results:**

  | Root | Raw: pass / cast | Canonical: pass / cast |
  | --- | --- | --- |
  | 96-g1 D139 | 0.5 / 0.5 | 0.417 / 0.083 |
  | 131-g2 D108 | 0.5 / 0.5 | 0.5 / 0.25 |

  With the gen0 leaf (SearchReplay, `magicdosa.replayRoots`):

  | Root | Raw: pass / cast | Canonical: pass / cast | Canonical answer |
  | --- | --- | --- | --- |
  | 96-g1 D139 | 0.940 / 1.000 | 0.878 / 0.083 | pass |
  | 131-g2 D108 | 0.400 / 0.608 | 0.232 / 0.041 | pass |

- **Why the recheck saw no change:** with `-Dfollow=true`, `ShadowGame.decide` returns the recorded response, so
  statistics read from it are gen1's own depth-1 search. The search's own response is `FOLLOW_OWN`. The search debug
  line prints it, `q=[...]` included. The bench digest leaves `q` out.
- **A different case, not fixed here:** sgen1-149-g2 D113, Lava Dart cast by flashback with the seat at 1 life.
  - Targeting itself gets Q 0.944 against 0.9998 for the other targets.
  - The damage comes on resolution, after the opponent's priority. The tree hands that priority to the rollout, so the
    leaf network values the position with the spell still on the stack.
  - Fixing it would need the leaf to play the stack out first, as the combat leaf plays out combat. That is a design
    decision.

## Leaves valued as the root seat (2026-12-04 audit-search F1, protocol 37, shard schema 10; `-Dmagicdosa.search.leafView`)

**The defect.** With a leaf network a simulation ends in one of three places. Each leaf was valued in the information
set of the seat asked there, which was mostly the opponent:
- the first request after a tree exit;
- the first request after a combat leaf's playout;
- the horizon's boundary request, built for the active seat of the new turn.

The flips (1 − v) and the backup were right. The opponent's observation values the root seat's hidden hand at its
belief average, so the choices that deploy or reveal the root seat's resources were valued too low: playing a land,
discarding a weak card, attacking.

**The fix (default `root`).**
- A leaf the root seat is asked keeps its own request, with its candidates.
- A leaf the other seat is asked is valued as the root seat's request at that state (`seatValue`): the root seat's own
  observation, priority shown with the seat really asked, and a single pass candidate whose policy output is not read.
  The other seat's candidates would name its hidden cards, so they are never used.
- The horizon's boundary request is the root seat's (`boundaryView` defaults to the leaf view).
- `-Dmagicdosa.search.leafView=asked` restores the old view.
- `SearchRun.leaf_view` and the shard column `search_leaf_view` record it: 1 asked, 2 root, 0 not recorded or no leaf
  network.

**Real roots** (gen0-c305 postfix main-search-vs-argmax, gen0 leaf widened to encoder 11 by `bench_leaf.py`, 12 per
candidate; the old view reproduces the logged Q exactly):

| root | old view (asked) | root view |
| --- | --- | --- |
| pfm-15-g1 D7, turn 2, no land in play, 2 Mountains in hand | pass 0.570 / land 0.548: **pass** | pass 0.660 / land 0.697: **Mountain** |
| pfm-15-g1 D8, main 2 | pass 0.586 / land 0.520: pass | pass 0.633 / land 0.655: **Mountain** |
| pfm-15-g1 D9, cleanup discard, 8 cards, no land in play | **Mountain** 0.528 | Mountains 0.631, best 0.642: **not a Mountain** |
| pfm-21-g1 D37, DRC attack into an empty board | attack 0.500 / no attack 0.510 | attack 0.5645 / no attack 0.5663 |

- **D37 stays a near tie:** 0.002 is within this budget's noise (audit F2), and the root seat's own view barely tells
  the two apart.
- **Not the cause there:** valuing every leaf through the same pass-only root-seat request gives the same numbers.
- **What the audit measured differently:** with the old exit view and only the horizon at the root view (the audit's
  `boundaryView=root`), the result was attack 0.556 / no attack 0.497. The no-attack arm's leaves were then valued
  from the opponent's view.

Tests (`LeafViewTest`):
- every tree-exit, combat-leaf and horizon leaf of a scenario is valued as the root seat, and with the old view some
  are not;
- pfm-15-g1 D7 plays the land and D9 keeps the Mountains, and the old view still passes at D7. It needs the widened
  gen0 leaf (`-Dmagicdosa.test.gen0Leaf`) and is skipped without it.

## Turn playout: every arm valued at the turn boundary (2026-12-05 audit-search F4, option 가, protocol 39)

**The defect (F4).** A simulation stops at its first request out of the tree. A "pass" arm therefore stopped at the root
seat's next decision in the same turn, while an arm that walks on through existing nodes was valued at the horizon (the
next turn's upkeep). The value net compared two moments on one scale. With F1's root view, that gap alone decided many
arms, and the search skipped lands (16.6%) and free damage. A time-consistent value target alone did not fix it (12-04,
branch `claude/value-time-consistent`, `E:/magicdosa-runs/metrics/f4-value-target-1204.md`).

**The fix (user decision 12-05).** With a leaf network, a walk that leaves the tree inside the root seat's turn is not
valued there.
- The leaf network's policy head plays on (argmax, each seat on its own request, never Forge AI) until the turn
  boundary.
- The boundary is then valued as the horizon is (`boundaryValue`, the root seat's information set).
- A game that ends on the way is valued exactly. Mana payment stays delegated, as everywhere in a copy.
- In-turn exits no longer reach the combat leaf. Without a horizon, the playout still ends at the turn boundary.

**Switches**, recorded as `SearchRun.turn_playout` and `turn_playout_max_requests` (in the shards from schema 20):
- `-Dmagicdosa.search.turnPlayout=policy` (the default) or `off` (protocol 38's way).
- `-Dmagicdosa.search.turnPlayoutMaxRequests=N` sets the playout's length: after N requests the network values the
  request asked. 0, the default, means no cap.
- `-Dmagicdosa.search.turnPlayoutCutQuiet=true` (2026-12-15, default off): with a cap, the cut waits for a priority or
  combat declaration with an empty stack, the policy head answering until then, so the network never values a spell or
  an evoke sacrifice that has not resolved. What ends the wait: the turn boundary, the game's end, or
  `turnPlayoutQuietWaitMax` requests (50, then cut in place, counted "turn playout: quiet wait over"). Recorded as
  `SearchRun.turn_playout_cut_quiet` (protocol 52) and in the shards (schema 20: `search_playout_max_requests`,
  `search_playout_cut_quiet`; older shards read -1, not recorded, and 0).

**Measured** (12-05) on the 50 F1 roots: 48 with a land offered, 2 attack roots. The search used 12 per candidate, 1×,
Gumbel, noise off, reproducible mode, leaf gen0-c305. The F1 logs predate protocol 36, and main's shadow matches none of
their decisions, so these runs used the encoder-10 build they were played on (6c3e075) with this commit
cherry-picked onto it.

| | off (protocol 38) | turn playout |
| --- | --- | --- |
| land played at the root | 0/48 (main1 0/28, main2 0/20) | 15/48 (main1 11/28, main2 4/20) |
| attack roots attacked | 0/2 | 1/2 |
| leaves valued inside the turn | 3,444 of 3,444 | 0. The leaves are 3,130 turn boundaries and 314 game ends |
| thread CPU per simulation | 36.0 ms | 111.1 ms (×3.1); about 14 policy-head requests per simulation |
| nodes / mean depth / depth-1 share | 65.2 / 1.82 / 0.52 | 65.9 / 1.73 / 0.54 |
| failures / search errors | 0 / 0 | 0 / 0 |

- **In main1,** the two arms now end at the same moment and are often near ties. The policy head can still play the land
  later in the turn along the pass arm.
- **In main2,** the last chance, the pass arm is still preferred at most roots. Both arms are now valued at the same
  boundary, so this is the value net's own judgment of a land in hand against a land in play, not a timing artefact.

Tests:
- `SearchScenarioTest.anInTurnTreeExitIsPlayedOnByThePolicyHeadToTheTurnBoundary` checks that there is no combat
  leaf, no Forge AI rollout and no tree exit valued in place. It also covers the cap and the case without a horizon.
- `LeafViewTest.bothArmsAreValuedAtTheTurnBoundaryOnARealRoot`: pfm-15-g1 D7, pass 0.674 against Mountain 0.662.

## Horizon leaves and in-turn leaves on one scale (2026-12-04 audit-search F4, shard schema 11)

**The defect.** A simulation stops at its first request out of the tree, so arms are valued at different moments. A
"pass" arm ends at the root seat's next decision this turn, while a "play the land" arm walks through existing nodes
to the horizon (the next turn's upkeep). The gen0 value net rated the same line +0.081 higher mid-own-turn than at
the next turn start, higher in 20 of 21 searches (f1u-10-g2). With F1's root view, that gap alone decided the arms, and
the search skipped lands (16.6%) and free damage.

**Two causes**, measured on gen0-c305 held-out games (decision rows against the same seat's first row next turn):
- a turn-phase bias inside the data: own-turn main-phase rows drop by 0.02–0.03 at the next turn, and opponent-turn
  rows rise by about as much;
- the horizon request is out of the training distribution. Priority requests come only when there is something
  besides passing (Q14), so a pass-only request at the opponent's upkeep never appears in the data.

**The fix is in the value target**, not in the search (user decision 12-04, instead of playing out to a boundary).
- **Turn-boundary rows:** `BoundaryHeader` builds the search's horizon request. The shadow game builds the same
  request for its viewer at every turn start, and the shard writer appends these as value-only rows (`row_kind` 1).
  `ImitationShards --boundary` adds them to logged games.
- **Target:** `magicdosa.value_target` (docs/python-training.md) makes a decision row learn the value its seat
  expects at the next turn start.

The search is unchanged: it values the horizon exactly as before, and the network learns that request.

**Offline measurement (12-04, gen0-c305 10k games + boundary rows, 2 epochs each; report
`E:/magicdosa-runs/metrics/f4-value-target-1204.md`).** A = gen0 (`mc`), B = `mc+boundary`, C3/C6 = `boundary-lambda`
0.3 / 0.6.
- Held-out time gap (decision row − its seat's boundary row next turn), own turn / opponent turn: A +0.031 / −0.013,
  B +0.020 / −0.012, C3 +0.011 / −0.003, C6 +0.019 / −0.008. Value BCE: A 0.450, B 0.449, C3 0.436, C6 0.438; ECE
  0.017 / 0.012 / 0.013 / 0.011. No calibration loss.
- **The search-leaf gap does not close.** f1u-10-g2 replay, in-turn leaves minus horizon leaves per search (30
  searches): gen0 +0.067, B +0.075, C3 +0.061, C6 +0.107. These leaves are different states, not the same state asked
  at two moments: a pass arm's leaf is a later decision of the root seat in the same turn, with the land still
  playable. The value of that state assumes the land gets played later, so passing looks free.
- 50 F1 roots replayed (land offered 48, attack 2): land played gen0 0, B 9, C3 9, C6 4; attack gen0 0, B/C3/C6 1.

## Normalizer floor at the root, on by default (2026-12-05, user "고쳐"; metrics/search-noise-1205.md)

`SearchConfig.Gumbel.Q_FLOOR` = 0.05 is now the default of `-Dmagicdosa.search.qFloor`; `-Dmagicdosa.search.qFloor=0`
is the old search (the plain min-max stretch). Below the root nothing changes (`qFloorTree` stays 0). No protocol or
shard change: `SearchRun.q_floor` and the shard column `search_q_floor` already record the value per search.

Why (runs M and F of the mixed-prior re-confirmation, config B: policy prior + 0.2 mix, turn playout, noise off):
- With the plain stretch, sigma's whole range ((50 + max N) x 0.1, about 6.5 logits at 12-18 visits) goes to whatever Q
  spread the root's arms have, however small. About 20% of the final picks went against the prior's top survivor,
  overriding a median prior margin of 2.2 logits on a median Q gap of 0.026-0.04; 31 picks in run F were decided by a
  gap below the log's 3-decimal precision.
- The gaps are mostly not noise: 44% of root arms back up the same value in every simulation. Per-simulation traces
  (`-Dmagicdosa.search.simTrace`) show why: the deals differ, but with leafView=root the leaf is the root seat's own
  observation at the turn boundary, and the opponent, answered by the policy head, acted in under 1% of those
  playouts, so the sampled hidden cards never reach the network's input (one input digest per arm). No reused
  determinization and no cache: the 24 arms with two digests and one value are token-order permutations.
- So a Q edge of a few thousandths is the leaf network's own judgement of two nearly equal positions, below its
  resolution, and the stretch made it decisive. The visible case: a fetch land finding nothing (9% of the search
  seat's fetches, 0% for Forge AI and the network alone). The policy prior puts about 90% on a land, the mix floor
  puts "done" and a basic Mountain at the same logit, the first halving round drops the prior's land on a small Q
  deficit, and the final Mountain-vs-"done" tie goes to "done" by 0.002-0.02.
- With the floor, a spread under 0.05 is stretched to spread / 0.05 of the range: the prior decides near-ties, a
  spread of 0.05 or more is as before. Replayed with the floor (423 run F roots, same seeds): fetch "done" 22 -> 13 of
  237, land played at land roots 52 -> 54 of 62, 26 answers of 423 changed, the search's own regret (best surviving Q
  minus the answer's) 0.0059 -> 0.0062 mean (0.10: 63 changed, 7 fetch "done", regret 0.0079). f4-roots set: land
  played 42 -> 44 of 48. Tree shape unchanged (nodes 31.4 -> 31.5, depth 2.60 -> 2.61, depth-1 share .356 -> .353).
- With the noise off and a uniform prior (the speed bench) the floor changes nothing (all logits 0). The bench's
  search digest still changes, because the settings text on the debug line now reads `qFloor 0.05`; without it the
  90 searches are identical.
- Proof (2026-12-06, metrics/search-noise-1205.md "Proof"): SearchReplay roots-v3, config B: the floor build twice
  different 0, with `qFloor=0` against main different 0. Search health unchanged (failure rate 0, depth-1 share .078,
  depth 2.45 -> 2.46). SPRT floor against no floor (Gumbel 1x, config B, C6-e11 leaf, Izzet mirror, seeds 3,560,000+):
  PASS at 243 matches, match score 58.0% (Wilson 51.7-64.1%), games 55.5%. Behaviour, no floor -> floor: free damage
  missed 9.1% -> 4.1%, land not played 1.0% -> 0.2%, library search found nothing 6.0% -> 5.5%.
- The rest of the fetch "done" picks are positions the leaf network itself values above the best land (14% of fetch
  roots, paired probes): a value-network question, not the search's.


## Subtree carry-over between a seat's searches (2026-12-06, user decision on item E; protocol 41, shard schema 13)

User rule: "공개정보가 변동되었거나 상대가 탐색과 다른 행동을 하면 기존탐색 시뮬레이션을 없애버리고, 그 외에는 들고가는거지".
A Gumbel search no longer always starts a fresh tree. The seat's next search starts from the previous tree's subtree at
the public state the real game reached (`SubtreeCarry`, `-Dmagicdosa.search.carry`, default true):
- Below the root action the seat played (a multi-pick answered with one card goes on through "done"), every node of the
  seat whose G5 key equals the new root's is taken and merged into one root. The other seat's nodes are keyed by the
  hand each sample dealt it, so one public state of ours sits below several of them; merging sums their statistics and
  subtrees.
- The root's key is computed without agent-core's derived inputs (combat summary, available mana, derived inputs,
  candidate outlooks). The real request carries them and a tree request never does, so a key over them never matched
  (2026-12-06 measurement, metrics/search-reuse-1206.md).
- Budget: fresh simulations = max(0, budget - carried root visits). With no fresh simulation left, the answer is the
  carried statistics' (g + logits + sigma(q_tilde) over the best k). A top-up's sequential halving enters the best k by
  that score and splits only the fresh simulations. `-Dmagicdosa.search.carryFirstMultiplier` (default 1) scales the
  budget of a search that starts afresh while carry-over is on.
- Starts afresh, counted per reason ("carry: ..." and SearchRun.carry):
  - no previous search of the seat this turn, or its answer took several candidates (`no previous`);
  - a shadow recovery since (`recovery`);
  - the new root is a multi-pick (`multi pick`): its later steps are keyed by the previous request;
  - public information changed since (`public info`): a card revealed (except a card played from a hand), a card
    leaving a library or the other seat's hand, a library shuffled or arranged;
  - no node with this public state (`not in tree`), counted as `opponent action` when the other seat did anything but
    pass priority since;
  - a node with this public state that offers other candidates (`fingerprint`, the L3 check).
- A decision answered without a search (one candidate) keeps the previous search as the next one's previous; a
  failed search clears it.
- Recorded: SearchRun.carry, carry_first_multiplier, tree_reuse (true when carried), inherited_visits (carried root
  visits), simulations (fresh). Shard column `search_carry` (0 not recorded, 1 carried, 2-8 the reason).
- `-Dmagicdosa.search.carry=false` is the search before: every Gumbel root fresh, nothing else changes.
- Proof (`metrics/carry-1206.md`): 0 different for carry off against main and for carry twice on the replayed roots,
  -18% ms per decision on roots-p40, and an SPRT against main (carry off), stopped at 240 matches by user decision
  (speed changes are gated on non-inferiority): 55.8% (Wilson 49.5-62.0%), LLR +0.78; refusals, unintended fallbacks
  and shadow errors 0 on both sides; search ms per search 1351 vs 1715 in the same games.

## Common deals: the arms of a halving round share their deals (2026-12-13 user decision, protocol 48, shard schema 16)

User: "기본값으로 가자 성능저하 없으면 안할이유가 없지" (after metrics/search-efficiency-1212.md, option A, and the
50-game check metrics/commondeals-h2h-1213/report.md). Within one sequential-halving round the i-th simulation of every
arm draws its deal, and the copy's own random numbers, from one seed (search seed, round, i); the tree walk keeps the
simulation's own random. Every arm of a round is then valued on the same hidden cards (common random numbers), so the
round's comparison carries less deal noise. Nothing else changes: the same simulations, the same budget, the same cost.

- `-Dmagicdosa.search.commonDeals` (`IsMcts.COMMON_DEALS`), **on by default**; `false` restores independent deals, the
  search before visit for visit (the deal's random is split off the simulation's random in the same order). UCB1 has no
  rounds: it always deals independently.
- Recorded: SearchRun.common_deals (true when the Gumbel search used it), shard column `search_common_deals`
  (0 older shards, UCB1, no search).
- Measured (search-efficiency-1212, 120 roots x 4 seeds, gen1, 1x): the 1x pick equal to the 4x pick 80.0% off vs 84.8%
  on (roots better 22 vs 8, p 0.016); the spread of the top-two Q gap across seeds 0.62x. Izzet mirror h2h, 1x each
  (commondeals-h2h-1213, 52 games): on won 59.6% (Wilson 46-72%), ms per decision equal.

## Delegations moved to the search (2026-12-14 user decision, from generation 2; switches, all off on main)

The user's order (12-14): Azorius discard, then Rakdos targets and costs, then Yawgmoth sacrifice/confirm/targets,
then ordering (network alone), then mana payment (network or Forge AI, whichever is faster). Generation 1 runs with
every switch off; generation 2 turns them on. Measured cost per kind: `metrics/delegations-1214.md` (run folder).

Two new anchors serve decisions whose step had no asked priority decision of the viewer:

- **Unasked priority.** The decision layer tells the session when an agent seat passes a priority with nothing to do
  (`ForgeGameSession.onAutoPass`); with something on the stack and no asked anchor in the step, the shadow takes its
  anchor there (counted "anchor: unasked priority"). The opponent's Geier Reach Sanitarium under its Teferi (the
  viewer discards), Birthing Ritual's end-step trigger, the opponent's Ajani resolving.
- **Combat declaration.** A searched declaration of the viewer leaves an anchor rewound to the start of the
  declaration ("anchor: combat declaration"); a copy asks the declaration again (answered from the record) and goes
  on to an attack trigger's target or optional-trigger confirmation (Fear of Missing Out).

Both serve only the Forge methods whose switch is on, `-Dmagicdosa.search.unaskedAnchor.<method>=true`:

| Kind | Methods |
| --- | --- |
| 1 Azorius discard | `chooseCardsToDiscardFrom` |
| 2 Rakdos targets | `chooseTargetsFor` |
| 3 Yawgmoth | `confirmAction`, `confirmTrigger`, `choosePermanentsToSacrifice`, `chooseSingleEntityForEffect`, `chooseEntitiesForEffect` |

Kind 2's costs are the decision layer's, not the search's: `-Dmagicdosa.delegation.cost.CostCollectEvidence` and
`-Dmagicdosa.delegation.cost.ExileWithTypes` ask the agent one card at a time (evidence until the mana value total
reaches N; escape cards among those that keep the types reachable). The runner forwards `magicdosa.delegation.*` to
agent-core so the shadow asks alike.

Kind 3 needed no code beyond the two anchors: SearchReplay (e12 gen0 leaf model) on fqyawgmoth-2-g1 (decisions
27, 70, 87, 88, 89) and fqyawgmoth-0-g1 (138) with its five switches searched every root (24-48 simulations each, all
backed up, no failures; shadow 0 recoveries, answers as logged).
