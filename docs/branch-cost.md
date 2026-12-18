# Branch cost and search simplification (2026-12-18, measurement and design draft; no default changed)

User (12-18, via the coordinator): "탐색을 간략화 하거나 분기의 비용을 0에 가깝게 만드는 방법을 고민하자", in the context
"루프를 탐색 안에서 찾아야해 이걸 못찾으면 더 어려운 콤보는 절대 못찾아". The premise was that a Yawgmoth drain lap is
30–40 decisions while the tree is about 3.3 decisions deep.

Branch `claude/branch-cost-1218` (from main ce279414). Everything added is a measurement switch, off by default:
`SimCost` (`-Dmagicdosa.simCost=true`), and the prototypes `-Dmagicdosa.search.forcedThrough` and
`-Dmagicdosa.search.symmetricInTree`. Run directory: `E:/magicdosa-runs/metrics/branch-cost-1218` (scripts
`run.sh`, `simcost.py`, `answers.py`; logs and TSVs per run).

## Summary

1. **A lap is about 7.6 requests, and almost all of them are real choices.** In 598 laps of 191 recorded games, a lap
   (one Cauldron Familiar return to the next, both seats) is 7.6 requests (median 7, max 39). Per lap: 0.17 forced,
   0.08 symmetric, 0.17 partly symmetric, 7.21 real choices. The 30–40 is not what the logs show. Folding forced and
   symmetric decisions can shorten a lap by about 5% at most.
2. **The depth limit is the budget, not the cost of a simulation.** A walk adds one node per simulation. Each lap
   request has about 2.5 options by content. With 12 simulations per candidate, the tree reaches about 3.5 decisions
   per simulation (measured: root 1 + own 2.28 + other seat 0.22 on the combo roots). Making simulations cheaper by
   x% buys x% more simulations, which deepens a tree of this width only logarithmically.
3. **Where a simulation's time goes** (combo roots, machine shared with other runs, so read the shares):

   | part | share | note |
   | --- | ---: | --- |
   | Forge stepping (engine time outside legal actions and observations) | 37% | Forge rules; upstream territory |
   | network inference | 18% | policy-head playout steps, tree priors, leaf values |
   | game copy (+ deal 0.5%) | 15% | one `GameCopier` copy per simulation |
   | legal actions | 12% | `getSpellAbilities` and payability (search-perf lever g) |
   | node key | 6% | canonical information-set key, tree steps only |
   | observation builds | 6% | |
   | derived features (`CombatFeatures.attach`) | 4% | |
   | network input encoding | 3% | |

   By phase: playout 39%, tree requests of the root seat 31%, root 5%, other seat in the tree 4%, after the last
   request 5% (boundary value), copy 15%. So the replayed prefix (root plus tree requests) is about 40% of a
   simulation, and with the copy 55%.
4. **The simplification prototype (forced walk-through + symmetric folding) moves the first Familiar return into the
   tree more often, but does not complete laps there.**
   - Answers changed: 0 on combo 69 (two seeds) and 0 on random 200.
   - Loop-arm simulations whose Familiar comes back inside the tree: 9.2% → 14.6% and 7.9% → 14.0% (two seeds). Every
     root that changed went up (21 and 23 roots, none down).
   - Such a walk takes about one tree decision fewer (7.4 → 6.4–6.6 nodes).
   - A strict lap inside the tree (state back with only life changed) stays at about 1% (0.7 → 0.8–0.9%). Wins and
     returns counting the playout are unchanged.
   - Time outside the network: +4% on combo, −4% on random, both within the noise of a shared machine. (§3)
5. **Near-zero branch cost needs a design change, and it is the user's call.** The only large saving is not
   replaying the prefix (up to about 40% of a simulation, plus part of the copy). Today no simulation could resume
   from a stored node: every simulation of one arm has its own deal, and arms that share a deal (common deals) part at
   the root. Resuming needs simulations that share a deal *and* a path, which means drawing fewer deals (§4.1). Depth
   for loops comes from expansion policy instead (search-measure's `treeDepth` prototype, §4.6), whose extra cost per
   added node is mainly the node key.

## 1. Lap structure (`LapChoices`)

Tool: `agent-core/src/test/java/magicdosa/agent/tools/LapChoices.java` (measurement; card names only find the laps).
Data: e12-gen1a, e12-gen1b self-play and measure-1216, 2,993 logs.

- A lap is the requests between two Familiar returns of one seat in one turn, both seats included.
- Each request is classified as follows:
  - **forced:** one way to answer (`ForgeSearchGame.forced`);
  - **symmetric:** every candidate has the same `CanonicalKey.contentName`, the name root arms merge by;
  - **partly symmetric:** fewer content names than candidates;
  - **choice:** otherwise.

| per lap | mean | median | max |
| --- | ---: | ---: | ---: |
| requests | 7.63 | 7 | 39 |
| own requests | 6.58 | 6 | 25 |
| forced | 0.17 | 0 | 4 |
| symmetric | 0.08 | 0 | 1 |
| partly symmetric | 0.17 | 0 | 10 |
| choice | 7.21 | 6 | 36 |

By type, per lap (forced / symmetric / partly / choice; mean content classes):

| seat and type | forced | symmetric | partly | choice | classes |
| --- | ---: | ---: | ---: | ---: | ---: |
| own PRIORITY | 0 | 0 | 0.03 | 3.81 | 2.5 |
| own CHOOSE_CARDS | 0.12 | 0.08 | 0.11 | 0.94 | 3.2 |
| own TRIGGER_ORDER | 0 | 0 | 0 | 0.83 | 2.0 |
| own TARGET | 0.01 | 0 | 0.02 | 0.22 | 6.3 |
| own CHOOSE_OPTION | 0 | 0 | 0 | 0.22 | 2.6 |
| opp PRIORITY | 0 | 0 | 0 | 0.80 | 2.3 |

A lap holds about 10 bits of choice (log2 of the content classes, summed).

- The **content name** compares the public object state with the IDs taken out. An engine-state comparison (Forge
  card state, timestamps, remembered objects, effects) can only find *fewer* candidates equal. So these counts are an
  upper bound for engine-judged symmetry.
- **Trigger orders** (0.83 per lap, two triggers each) are the one place where "the order does not change the result"
  could apply. Judging that needs both orders resolved and compared. The 12-17 order-merge review found that Forge
  states never come out equal (timestamps, entity IDs, triggers that see the board). Even if every trigger order were
  free, a lap would shrink by about 11%.

## 2. Cost of a simulation (`SimCost`)

`-Dmagicdosa.simCost=true` puts every copy request in a bucket "variant | phase | decision type":
- **engine time before the request** (since the last answer), split into legal actions, candidate protos and
  observation builds (adapter `PhaseTimes`);
- **answer time**, split into network input encoding, inference (`NetworkCache`), node key and derived features.

The copy, the deal and the set-up are timed per simulation. Tree decisions are counted by kind (the classification's own
time is a column of its own and left out of the totals).

- **Rule ①:** the switch only reads clocks.
  - On combo u0 (23 roots), main's frozen build bc937dc7 and this build with SimCost on give byte-identical
    per-candidate lines (visits, Q, prior, chosen).
  - On all 69 combo roots, the first and second instrumented builds agree too.
- **Runs:** budget 12 per candidate, 1×, e12-gen1 leaf model, Gumbel, policy prior, qFloor .05, turn playout cap 1
  quiet (today's default), carry off, one search thread, `PlayoutCutCompare`.
- **Machine:** shared with 3–4 other runs. Absolute times run about 3× the quiet 12-18 bench (33 ms per simulation,
  copy about 4.4 ms), so read the shares.

Combo 69 (C = today's default, 2,760 simulations, 110 ms per simulation here):

| phase | requests / sim | share | engine (legal / obs / rest) ms | answer (encode / infer / key / features) ms |
| --- | ---: | ---: | --- | --- |
| playout | 2.58 | 39% | 5.9 / 2.6 / 19.5 | 1.8 / 11.3 / 0 / 1.6 |
| tree, root seat | 2.44 | 31% | 3.4 / 2.6 / 14.2 | 0.8 / 5.0 / 5.9 / 1.5 |
| root | 1.00 | 5% | 2.5 / 1.0 / 1.9 | 0 |
| after the last request | 1.00 | 5% | 0.7 / 0.3 / 4.8 | 0.3 / 1.4 / 0 / 1.1 |
| tree, other seat | 0.22 | 4% | 0.5 / 0.2 / 0.5 | 0.3 / 2.0 / 0.5 / 0.5 |
| copy + deal | | 15% | 15.9 + 0.5 | |

- By type, PRIORITY dominates everywhere: 1.24 of the 2.44 tree requests (25 of 34 ms) and 1.95 of the 2.58 playout
  requests.
- Tree decisions by kind:
  - root seat (2.28 per simulation): forced 3.9%, symmetric 1.2%, partly 5.1%, choice 89.9%;
  - other seat: choice 94.6%.

Random roots, depth3 rnd.0 + rnd.1 (200 roots, 7,848 simulations, C, 102 ms per simulation here):

| part | combo 69 | random 200 |
| --- | ---: | ---: |
| Forge stepping (rest of engine) | 37% | 39% |
| legal actions | 12% | 17% |
| network inference | 18% | 14% |
| copy + deal | 15% | 13% |
| observation builds | 6% | 7% |
| node key | 6% | 4% |
| derived features | 4% | 3% |
| network input encoding | 3% | 2% |
| replayed prefix (before root, root, tree requests) | 40% | 45% |

On random roots, 1.74 own tree decisions per simulation: forced 2.7%, symmetric 0.0%, partly 7.8%; the other seat's
0.42: choice 94%.

## 3. Simplification prototypes (a)

- **F, `IsMcts.FORCED_THROUGH`:** a tree decision with one distinct action makes no node. The walk goes on under the
  same edge and keeps its one expansion for a real choice. (LazyHand already does this for the other seat's pass-only
  priorities.)
- **S, `ForgeSearchGame.SYMMETRIC_IN_TREE`:** below the root, a tree step offers one action per content name, the first
  in canonical order standing for the class, as root arms do at the root. A class folded to one action is then forced.
- Variant FS has both. It ran in the same JVM as C, from the same shadow state with the same seed.

| set | roots | answers changed | in-tree decisions / sim | Q changed | time outside the network |
| --- | ---: | ---: | --- | ---: | --- |
| combo 69 | 69 | 0 | 3.50 → 3.58 (+2%; root seat 2.28 → 2.36) | 29 roots, by ≤ .01 | +4% |
| random 200 | 200 | 0 | root seat 1.74 → 1.75 | 31 roots | −4% |

- FS ran right after C in the same JVM, so the network cache carried over within the turn; its inference time is not
  comparable (C 19.8 ms, FS 1.7 ms per simulation). The comparison above leaves the network out.
- Folded in the tree on combo 69: 248 CHOOSE_CARDS, 179 PRIORITY and 11 DECLARE_BLOCKERS steps.

### 3.1 Loops in the tree with and without folding (loop trace, combo 69, two seeds)

- **Method:** the loop-find trace (`LoopTrace`, `LoopScript`), ported from claude/playout-variants-1215 (measurement
  only), with one `@sim` row per simulation. C and FS ran in the same JVM from the same shadow state; seed 0 used salt 0
  and seed 1 used salt 1. The loop arm is the root candidate that goes on with the loop.
- **Files:** `lap.s0.tsv`, `lap.s1.tsv`, `lapcmp.py`.
- **Checks:** with the trace on, the C and FS answers are byte-identical to the runs without it (69/69 roots each).
- **Comparison with loop-find:** C here reproduces its C row. Back in the tree: 9.2% / 7.9% here, loop-find 9–10% and
  13.6% (`g1`); its seeds varied as much.

| loop arm (718 / 694 simulations) | C s0 | FS s0 | C s1 | FS s1 |
| --- | ---: | ---: | ---: | ---: |
| Familiar back inside the tree | 9.2% | 14.6% | 7.9% | 14.0% |
| roots with a return inside the tree | 16 | 21 | 17 | 24 |
| strict lap inside the tree | 0.7% | 0.8% | 0.7% | 0.9% |
| back, playout included | 51.0% | 51.0% | 53.7% | 53.5% |
| strict lap, playout included | 12.0% | 11.3% | 11.4% | 10.5% |
| won (opponent at 0) | 6.7% | 6.7% | 6.9% | 6.9% |
| tree nodes (walk path incl. root), all sims | 3.45 | 3.47 | 3.41 | 3.44 |
| tree requests, all sims | 2.42 | 2.64 | 2.33 | 2.54 |
| tree nodes, sims back in the tree | 7.35 | 6.40 | 7.40 | 6.57 |
| tree requests, sims back in the tree | 5.38 | 5.59 | 5.44 | 5.76 |

- **Root-seat decisions before the first return,** on loop-arm walks that returned in the tree:
  - C: 2.9–3.0 real choices + 0.06–0.11 symmetric;
  - FS: 2.9–3.0 choices + 0.17–0.27 symmetric (counted by the trace's own face comparison, which also sees the
    folded steps).

  So a lap has about three real choices, PRIORITY 1.8, CHOOSE_CARDS 0.8 and TARGET 0.2–0.3. Folding takes off about
  one tree node per lap (the symmetric sacrifice or Food choice and equivalent priority actions). The walk keeps its
  one expansion for a real choice, so the first return lands inside the tree 1.6–1.8× as often.
- **Folded steps** (FS, seed 1): CHOOSE_CARDS 294, PRIORITY 210, DECLARE_BLOCKERS 12.

Verdict:
- Folding is exact in the measured sets: no answer changed on 69 combo roots (two seeds) or 200 random roots.
- It shortens a lap in the tree by about one decision (≈12%) and moves the first return inside the tree 1.6–1.8× as
  often.
- It does not complete laps in the tree (strict lap ≈1%) and does not change what the search picks.
- The loop-find bottlenecks remain: the sacrifice choice, the cut, and the loop−pass Q gap under qFloor.
- If depth is pursued (`treeDepth`, §4.6), folding is a cheap, exact companion: about one node fewer per lap. It is
  not proposed on its own as a default.
- Not measured: the puzzle set (not ready yet).
6. **Node snapshots (§4.1a, 12-19): exact after fixes, no time gain at today's depth.** Grouping deals 3 at a time and
   resuming from kept copies gives the same search as grouping alone (69/69 combo roots, distance 0.000). Per-root time
   is within noise (G3P/G3 0.97 at 1× and 4×), because each kept copy costs about what a resume saves (a 2.6–4.0-step
   prefix). Fewer deals move visit shares 1.5–2× the seed noise, with no loss in answers. Found on the way: search
   copies lost effects' ability and duration (fixed, 55324263); puzzle set (363): 13 solved by the baseline, 17 by
   G3P, no loss.

## 4. Ways to cut the cost of a branch (b) with expected gain and risk (c)

### 4.1 Resume from a node snapshot (path prefix sharing, "copy once, go forward")
- **What it would save:** the replayed prefix, about 40% of a simulation (root + tree requests), as the walk would start
  at its deepest stored node.
- **Why it does not apply today:**
  - A snapshot holds one deal.
  - Deals are new for every halving round, and within a round the i-th simulation of each arm shares deal i
    (common deals). So two simulations with the same deal part at the root, and no (node, deal) pair is ever visited
    twice below the root.
- **What it needs:** deal reuse, for example k walks per deal, or each round reusing the previous round's deals for the
  surviving arms. Then a walk could resume from the node where the same deal's previous walk expanded.
- **Costs:**
  - Each stored snapshot is one more copy (15% of a simulation).
  - Memory: a copy per stored node.
  - Fewer distinct deals per arm means more variance from hidden information.
  - The value of a resumed walk would depend on the earlier walk's path.
- **Expected gain:** at most about 25–35% of simulation time when walks resume (prefix saved minus snapshot copies).
  At a fixed time that is 1.3–1.5× the simulations, which adds roughly one level of depth at this width.
- **Risks:**
  - Reproducibility: fine; it is all seeded and deterministic.
  - Shadow match: not involved.
  - Hidden information: the snapshot carries its deal, so it must never serve another deal.
- **This is a design change** (how deals are drawn): user decision.

### 4.1a Prototype: grouped deals with node snapshots (12-18/19, user "2번은 가능하면 안할이유가 없지")

Switches (off by default): `-Dmagicdosa.search.snapshotGroup=k` (with common deals, an arm's simulations share a deal,
and the deal's play randomness, k at a time: `dealInRound = indexInRound / k`), `-Dmagicdosa.search.snapshots=true`
(resume from kept copies), `-Dmagicdosa.search.snapshotsPerDeal` (cap, 64), `-Dmagicdosa.search.snapshotConsume`
(default true: the group's last simulation plays on the kept copy instead of a copy of it). `PlayoutCutCompare` flags
`g<k>`, `p`. Variants: C (today), G3 (k = 3, no snapshots), G3P (k = 3 with snapshots).

**How it works.** A trie per deal holds the decisions its simulations met. A new simulation first walks the trie with the
search's own chooser (no game), then resumes from the deepest kept copy on that path and replays the known answers below
it; at each new priority request inside the tree it keeps a copy (game, a session that took over the seats' knowledge,
ID order of objects, stack abilities and effects, the walk's state, Forge's random). The last simulation of a group keeps
none. G3 and G3P run the same search: `SnapshotResumeTest` checks equal simulations and answers, and on combo 69 G3P
gave G3's answers on every root with visit-share distance 0.000.

**Exactness work it took (copy of a copy must equal the first copy):**
- Entity IDs: a copy of a copy issues its objects' IDs, its stack abilities' IDs and its effects' IDs in the first copy's
  order (adapter `inheritIdOrder`; the stack: two triggers got IDs as they triggered in the first copy but top-first in the
  copy of it, so sources looked swapped).
- Forge's random state is kept with each copy (the resumed play draws what the first one would).
- **Copy fidelity bug, also in ordinary search copies (commit 55324263):** `GameCopier` does not carry an effect card's
  creating ability (`Card.effectSourceAbility`). The rules run on without it, but our observation of every search copy
  described an effect made in the game copied from without its ability key and with an end-of-turn duration (for
  example an "until your next turn" effect read as ending this turn). Now a copy's effect keeps the description the
  session it was copied from gave it. This changes copies' observations in normal search too (more correct); it needs
  the usual merge check.
- Still open, rare (3 of about 2,700 simulations on 11 random roots): a spell cast after a resume shows no paid mana in
  a later target request's context (`context.paid`). Such a simulation is counted ("problem: snapshot: a replayed decision
  differs") and dropped, not silently merged.

**Results** (12 per candidate, one search thread, machine shared with other runs; snap4–snap8 builds):

| set | comparison | same answer | visit-share distance | note |
| --- | --- | ---: | ---: | --- |
| combo 69, 1× | C vs C (seed salt 1), seed noise | 65/69 (94%) | 0.008 | §3.1 runs |
| combo 69, 1× | C vs G3 (fewer deals) | 64/69 (93%) | 0.016 | |
| combo 69, 4× | C vs G3 | 62/69 (90%) | 0.025 | no 4× noise run |
| combo 69, 1× | G3 vs G3P | 69/69 | 0.000 | exact after the stack fix |
| random 198, 1× | C vs C2, seed noise | 186/200 (93%) | 0.018 | |
| random 198, 1× | C vs G3P / C2 vs G3P | 183 (92%) / 185 (92%) | 0.027 / 0.025 | 11 roots lost some sims to the effect bug (since fixed) |

- **Time: no gain.** Per root (same JVM, variants interleaved, median of ratios): G3P/G3 0.973 at 1× and 0.974 at 4×,
  G3/C 0.95 at 1× and 1.01 at 4×; two runs of the same variant differ by about 10% (C2/C 0.90 on random), so all of these
  are within noise. Totals over the 69 combo roots at 4×: C 1,297 s, G3 960 s, G3P 939 s, carried by a few long roots.
- **Why no gain:** a resume saves the replayed prefix (2.6 tree steps on average at 1×, 4.0 at 4×), but every kept copy
  costs about one copy plus a session sync (SimCost "answer other" 11–16 ms per simulation), and only about half the kept
  copies are ever resumed from (1× rerun: 1,757 kept, 1,086 resumes of 2,760 simulations; 4×: 9,966 kept, 5,257 resumes,
  2,650 consumed by the last of a group). With a tree this shallow the prefix is about the price of a copy.
- **Depth and loops:** grouping does not change depth (tree nodes per simulation 2.73 → 2.92 at 1×) or the loop reach
  (loop arm, Familiar back in the tree 9.2% → 10.8%, strict lap in the tree 0.7% → 0.7%). G3P's loop-trace figures
  (19.5% back in the tree) are a measurement artifact of the resumed trace prefix; its search equals G3's.
- **Cost of fewer deals:** visible but small. Visit shares move about twice the seed noise on combo (0.016 vs 0.008) and
  1.5 times on random (0.027 vs 0.018); answer agreement is within noise. No loss in the sets measured.
- **Puzzles (all 363, 1×, against the puzzle bench's gen1 1× baseline):** of the 345 valid in both, the baseline
  solved 13 and G3P 17 (3 only by the baseline, 7 only by G3P), within the noise of single runs; simulations 138,783
  vs 136,401, unintended fallbacks and shadow errors 0 in both, no replayed decision differed. Invalid only under G3P:
  three shadow build gaps (sideboard cards; the bench fixed that after G3P's lanes a and b ran) and one safeguard
  (PS_RNA1); invalid only in the baseline: one safeguard, one unintended fallback. The baseline build lacks the
  effect-description fix, so a difference is not only grouping. The puzzle run found a memory leak in the prototype
  (an arm's copies, including those of a trailing partial group, lived until the halving round ended; PP00 ran a 3 GB
  heap out); fixed, PP00 then ran to the end (11,838 simulations).

**Reading.** Snapshots work and are exact, but at today's budgets and tree depth they buy no time: the saved prefix
costs as much as the copies kept for it. They would pay off only with deeper trees per deal (a depth policy such as
§4.6, or much larger budgets), or with copies that cost far less than a full `GameCopier` copy. Grouping deals alone
neither speeds up nor deepens the search. Not proposed as a default.

### 4.2 Reusing decision stretches within one deal
Same condition as 4.1: today the same deal never walks the same path twice. Without deal reuse there is nothing to
reuse.

### 4.3 Network result cache
- The per-search cache, carried within the turn, already exists (`docs/search-perf.md`, 12-12/13).
- Inference is 18% of a simulation. Tree priors are evaluated once per node already.
- The remaining calls are playout steps and leaf values, whose inputs differ per deal (the hidden cards differ), so an
  exact cache misses them.
- A cache keyed on the public part only would answer with another deal's input: not exact, and it changes values.
  Not proposed.

### 4.4 Transposition (merging nodes by public state)
The 12-17 order-merge review stands: Forge states of two move orders are never equal (timestamps, IDs, who saw what
when), and the reachable gain was under 1% of simulations (4.3% at 16× with different moves, not orders). Nothing here
changes that. The difference from the coordinator's framing is that a transposition must merge *states*, while
symmetric folding (§3) merges *candidates of one state*, which is safe but rare.

### 4.5 Cheaper per-simulation work (linear gains)
- **Legal actions (12%):** `getSpellAbilities` per priority stop. Search-perf lever (g): cache per card and state, or
  reuse between requests on an unchanged permanent. Exact if the cache is invalidated on any change of the card's
  state; upstream candidate (`ComputerUtilAbility.getAllPossibleAbilities`).
- **Copy (15%):** already the subject of the copy studies. The remaining cost is `CardFactory.getCard` per card.
  A copy-on-write copy needs Forge changes (upstream).
- **Node key (6%):** the canonical key is rebuilt from the observation at every tree step. It could be built once per
  node and deal only if steps were resumed (4.1); otherwise an incremental key is the only route (larger change).
- **Forge stepping (37%):** Forge rules, spread thin (`docs/search-perf.md`): upstream.

These are linear: together perhaps 15–20% of a simulation, which adds depth only logarithmically.

### 4.6 Where depth comes from: expansion policy
- The marginal cost of keeping a playout step in the tree, beyond what the playout pays anyway (engine step and policy
  head), is the node key (about 2.5 ms per request here, roughly 1 ms on a quiet machine) plus the node's memory. The
  priors are the policy evaluation the playout makes anyway.
- So "a branch at near-zero cost" is closest to adding the walk's own playout steps as nodes.
- search-measure's prototype `-Dmagicdosa.search.treeDepth` (0ce68335, branch playout-variants-1215) does that kind of
  multi-node expansion: depth 10.3 at a depth target of 14, for 1.8× the time (depth3-1217).
- The time there comes from deeper walks taking more engine steps in the tree, not from branching overhead.
- Combining it with a cheaper node key and the turn playout's own policy evaluation as the node prior is the line we
  would pursue to put a full lap (7–8 requests, about 10 bits of choice) inside the tree.

## 5. Next steps (proposal; nothing is switched on)
1. If loops must be found inside the tree: continue from `treeDepth` (search-measure).
   - Measure the lap reach on the 69 combo roots with a depth target of 8–10.
   - Reuse the playout's policy evaluation as the node prior.
2. If time per simulation is the target:
   - legal-action caching (4.5), exactness checked by rule ①;
   - deal reuse with node snapshots (4.1) was prototyped (§4.1a): exact, but no time gain at today's depth; not proposed.
3. FS stays a measurement switch; it can be removed later.

## Code (measurement only)
- adapter: `PhaseTimes` (legal actions, candidate protos, observation timers).
- agent-core:
  - `search/SimCost`: buckets, per-simulation totals, tree decision kinds;
  - `ForgeSearchGame`: copy/deal/set-up timers, the request wrapper, `decisionKind`, the `SYMMETRIC_IN_TREE` switch;
  - `IsMcts.FORCED_THROUGH`;
  - `NetworkCache`: encode and infer timers;
  - `CombatFeatures.attach`: timer;
  - `CanonicalKey.contentNames`: one collection per request.
- test: `tools/LapChoices`; `PlayoutCutCompare` variant flags (5th field: `f`, `s`) and SimCost output.
