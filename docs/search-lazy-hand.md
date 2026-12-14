# Lazy determinization of the other seat's hand (design note and prototype, 2026-12-12)

User request 2026-12-12 ("그래 1번 시작해"): the design and a prototype of "쓸 때만 확정되는 손패" (search-improvement doc,
https://claude.ai/artifact/ExgD1N1n3nTH4wwjjwocxH, sections "무작위로 상상한 손패가 판단을 흐리는가", "사용자 안: 쓸 때만
확정되는 손패", "덱 전체를 든 것으로 보고 합법 행동 가리기", "확정마다 분기하나"). This note records how the prototype does
it, what it changes and what it does not, and which points are left to the user. Switch: `-Dmagicdosa.search.lazyHand=true`
(default off: main's search, move for move).

## Status (2026-12-14)

**Merged default off; re-test at generation 2–3 on four decks.** User decision 12-14 ("ㄱㄱ"): merge with
`-Dmagicdosa.search.lazyHand` default false, then re-measure 2–3 generations into four-deck training, on four-deck
matchups with the larger cap1 budget.
- Switch off: main's search move for move (rule ①, SearchReplay main vs branch with identical digests). Nothing in the
  protocol, encoder, shards or Python changes, so no version bump.
- Evidence so far (gen1, Izzet mirror, 12 per candidate):
  - Equal-time h2h: 47.0% at the 200-game cap, so no strength shown either way.
  - Offline: answers differ from off no more than seed noise, apart from about 1.5% of roots. Arm values move more
    (see "Where play differs").
- **What to look at next: the other seat's node bias at low visit counts.** With public keys, the other seat's
  decisions are tree nodes visited a few times each. Its exploratory moves (a wasted Mutagenic Growth) are averaged into
  our arm values and push up arms where it has many poor options. Walks also spend simulations adding its pass-only
  nodes. Candidates, for the user to decide:
  - more simulations per other-seat node;
  - valuing other-seat nodes by their best or most-visited action instead of the mean;
  - collapsing pass-only chains into the next real decision.
  Measure the bias first: compare other-seat node means with their max-action values on the traced roots.

## What the search does today (the parts this touches)

- **Deal.** Each simulation copies the shadow (or the anchor) and `ForgeSearchGame.deal` permutes the cards the root seat
  cannot see among their places: the other seat's hand and library together, the root seat's library. Known cards stay
  (`seenNow`, positions the shadow session knows, cards played since the anchor). Nothing is created; a permutation of
  the unseen cards is a uniform sample of the unseen pool.
- **Where the other seat decides.**
  - Before the root: the record (anchored copies), else the policy head.
  - In the tree (`opponentInTree`, default true): its requests are tree decisions keyed `seat|G5 canonical key`. The key is
    built from **its own** request, so it holds the cards dealt to its hand. Two simulations with different deals reach
    different nodes: an opponent node is almost always new, the walk expands it and leaves the tree there.
  - After a tree exit inside the root seat's turn: the turn playout (policy head, each seat on its own request, which
    reads its dealt hand) to the turn boundary. Otherwise the horizon or the combat leaf.
- **Leaves** are valued from the root seat's view (leafView=root): the network never reads the other seat's hand, only
  its size. Hidden cards reach a value only through what the other seat does with them.

So today the dealt hand matters through (a) which opponent node the walk reaches (it ends the walk) and (b) what the
policy head does with it in the turn playout.

## The idea, restated for this code

- The other seat's hand is held **undetermined** in the simulation: the copy holds real cards (Forge needs them), but a
  ledger marks them as filler that nothing has read yet.
- At each in-tree priority of the other seat the cards it could use **now** are decided (collapsed) with exact
  (hypergeometric) probability; the rest of the hand stays undetermined.
- The tree branches on the other seat's **action** (cast X / cast Y / pass), not on its hand: the node is keyed by what
  the root seat can see. "No card" and "has it but passes" are one node.
- At the tree exit the hand is determined once, conditioned on what the walk did, and the playout runs as now.

## How the copy holds an undetermined hand

- **Real cards, current deal.** `deal` runs unchanged. The hand slots that hold dealt cards are the undetermined slots
  (`LazyHand.Ledger`). The filler is always a sample of the correct conditional distribution, so any read the prototype
  does not intercept (a Forge rule counting colours in hand, a hand-size effect) sees a correctly distributed card. This
  is the hybrid the design doc suggests under "와일드카드로 채우기".
- **Collapse = swaps with library cards**, as `deal` and the shadow's identity swap do: no card is created or moved by
  Forge, so no trigger fires. Inside a running simulation the copy's session is listening, so a plain `Zone.setCards`
  would look like a hand→library move (a new entity ID, a public zone-move event, the other seat "knowing" a library
  place). The swap therefore goes through the session (`ForgeGameSession.swapHiddenCards`, the same code path as
  `LibraryIdentity.swapIdentity`): each place keeps its entity ID and what each seat knew of that place, the two cards
  trade places, remembered-card links follow. The session sees no move.
- **Library order.** The unseen library places hold an exchangeable arrangement (dealt at random). A card chosen for the
  hand by its name (never by its position) leaves a uniformly random place, and the filler takes that place: the library
  stays exchangeable, so no reshuffle is needed. Library cards whose place the root seat knows never take part.

## The collapse at an in-tree priority of the other seat

Where: the copy's controller for the other seat, `chooseSpellAbilityToPlay`, before the legal actions are built, when
the walk is still in the tree (asked the root, not out of the tree, no turn or combat playout) and the ledger is not
fixed.

1. **Pool.** U = the undetermined hand cards H (h of them) plus the unseen library cards whose place the root seat does
   not know and whose name the ledger has not excluded (below). Known hand cards (seen by the root seat, or fixed) stay.
2. **Usable-now names S ("덱 전체를 든 것으로 보고").** One representative card per distinct name in U is put into the
   hand list for the query (the zone list and the card's zone pointer, directly, without events), the priority window's
   own `playable` check runs on them (restrictions, timing, targets, costs payable now with the mana sources, alternative
   costs), and the lists are put back. With the whole pool in hand, a pitch cost (Solitude's white card, Force of
   Negation's blue card) is always payable, so S is a superset: what the seat could use with **some** hand. S depends
   only on public state and the pool, never on which cards the filler holds. That is what makes the conditioning exact.
3. **Hypergeometric draw.** S_new = S minus names already excluded. Among U: s cards with a name in S_new. The number k
   of S_new cards in the hand is hypergeometric: P(k) = C(s, k) C(|U| − s, h − k) / C(|U|, h). The prototype draws k by
   inverting this CDF at u, chooses which k S_new cards uniformly, fills h − k slots uniformly from the other cards of U,
   and swaps the chosen library cards with filler cards that leave (paired at random).
4. **Stratified u.** u is not a fresh random number: each collapse point (the walk's path from the root plus the collapse
   count in the simulation) keeps a counter j, and u = frac(offset + j · 0.618...) with offset hashed from the point.
   Over the visits of one collapse point the strata "k = 0", "k = 1", ... come in their exact proportions (the design
   doc's 층화 표본: "경우를 빠뜨리지 않게 나눠 주고"), instead of 12 independent draws that may all miss the one answer
   card. The marginal is still the exact hypergeometric.
   **On common deals (12-13):** the point used for u (and for the choice of cards) is the path **below the root arm**,
   and j counts the visits of that arm to it. With common deals the i-th simulation of every arm shares the deal, so the
   j-th visit of every arm to the corresponding point also shares the stratum (common random numbers for the collapse).
   S stays cached by the full path, since its public state may differ between arms.
5. **Ledger after the collapse** (12-13, after the review: "fix only what the action needs").
   - The names of S_new are excluded for the undetermined slots in every case.
   - k = 0: nothing else changes ("없다는 답도 확정").
   - k > 0: the k usable cards held are **decided** (their names' counts are now known); the other slots stay
     undetermined, drawn from the pool without the S_new names, which is their exact conditional law (given exactly
     those k usable cards, the rest of the hand is uniform over the non-S part of the pool). Before this change k > 0
     fixed the whole hand; at the other seat's main phase with a land drop left every land name is in S, so k > 0
     was almost certain and the hand got fixed exactly where the seat uses it most.
   - Exception: a held usable card whose cost reads other hand cards (discard, reveal, exile from hand other than
     itself, put a hand card on the library: Force of Negation, evoke Solitude) fixes the whole hand, because paying it
     would read the undetermined slots. `costReadsHand` is conservative.
6. **Other events:**
   - the hand gains a card (a draw inside the tree): the new card is decided as dealt (uniform from the library as it
     was), the other slots stay undetermined (before 12-13 this fixed the whole hand);
   - a request of the other seat whose candidates name an **undetermined** hidden hand card outside a collapse (a
     discard, a pitch choice), or a priority whose candidates name one the collapse did not choose (S missed it): the
     whole hand is fixed. Decided cards can be named freely;
   - a hand card the root seat can now see (a reveal).
7. **The usable-now query** puts the hand's known and decided cards plus up to two cards of each pool name in the hand
   for the check, whatever the undetermined slots hold now, so S does not depend on the deal (review finding 4). The
   ID counters are kept (finding 5). Lazy hand runs only with canonical node keys and tree reuse off (finding 6).

What is never done: re-deciding a card that something already read. That is the one rule that keeps every simulation a
sample from the right distribution.

## Branching on the other seat's action (information-set keys)

- With the switch on, a request of the other seat inside the tree is keyed by the **root seat's** information set: the
  G5 canonical key of the request with the other seat's hand and library objects removed, except those the root seat
  sees (known at the root, or shown since). Its candidates keep G5's names: a hand card a candidate names is described by
  its content (`CanonicalKey` names objects outside the key by content), so "cast Lightning Bolt" has one name in every
  simulation. "pass" is one action. The node is the same in every deal: the tree grows below the other seat's decisions
  instead of ending there.
- **Pass-only priorities are nodes too.** The adapter does not ask a priority whose only action is passing (Q14), so
  "holds no answer" used to skip the other seat's node while "holds one but passes" went through it, and the root seat's
  next node sat under two different tree paths: the two cases were not one information set. With the switch on, the
  copy's controller asks the other seat's in-tree priority even with pass alone (`askWhenOnlyPass`, adapter hook,
  default off), and IS-MCTS walks through a single-action node of the other seat without expanding there (it is not a
  choice). Measured on the scenario test: seat 1 met 339 tree decisions under 103 keys with the switch on, 44 under 27
  eager (eager meets only the priorities where its dealt hand holds a Bolt, and almost every one is new).
- Which actions a simulation offers depends on the collapse; IS-MCTS's availability counts handle that, as for any
  determinization-dependent action set. The frequency with which the walk takes "cast X" at such a node is
  P(X usable in this sample) × P(the node's selection picks X | usable): the product the design doc names. The first
  factor comes from the exact collapse, the second from the selection rule at the node.
- **Selection rule at the other seat's node (open decision D1).** The prototype keeps today's rule for opponent nodes:
  Gumbel completed-Q selection over the actions available in the sample, maximizing the other seat's value (1 − v). That
  is "the opponent plays its best answer when it holds one". The alternative is a chance node: P(choose X | holds X) from
  the policy head, sampled.
- **Priors at those nodes (open decision D2).** With the policy prior, a node's prior was the network's policy on the
  deciding seat's own request (which reads its hand). A public node shared by every deal cannot take its prior from one
  deal's hand. The prototype gives public opponent nodes the uniform prior (no policy evaluation there, no leaf priors
  from an exit at such a node). A hand-free prior (the root seat's view of the other seat's policy) would need a new
  network output.
- The root seat's nodes are unchanged (their key already holds only what the root seat sees). Subtree carry-over reads
  only root-seat nodes, so it is untouched; the carried subtree now also holds the opponent's public nodes under it.

## At the tree exit

Nothing to do: the filler already is a sample conditioned on the walk (excluded names, fixed cards). The playout (policy
head to the turn boundary, or Forge AI) reads the hand as it is. This is "the hand is determined once at the exit".

## What lazy determinization does not change (to be measured, not assumed)

- **The sampling distribution.** With exact conditional sampling, the hands a simulation plays with have the same law as
  today's uniform deal. The gains, if any, come from:
  1. the tree no longer ending at the other seat's first decision (public keys): its answers are searched, and the root
     seat's later decisions under "opponent passed" share nodes across deals;
  2. stratification at collapse points (less variance between arms from unlucky draws);
  3. later: a node may keep a game state for reuse (breakthrough 2 of the doc), because an undetermined hand can be
     re-collapsed on reuse instead of needing a state per deal.
- Point 1 alone could be had with eager deals and public keys (plain SO-ISMCTS). The collapse is what makes the public
  node honest about "no card" versus "has it": with eager deals the filler decides availability, with lazy deals the
  pool does, and the per-node strata are balanced.
- Tree shape changes with the switch on: more in-tree decisions per walk (opponent passes no longer end the walk), so
  deeper trees and more requests built per simulation. Cost per simulation goes up; the equal-wall-clock test decides.

## The root seat's own library

Unchanged: dealt eagerly as today. With the next-turn horizon the root seat rarely draws inside the tree. When the
horizon is lifted the same ledger applies to draws (collapse at the draw), not done in the prototype.

## Protocol, encoder, shards, keys

- Protocol: none. Encoder: none (leaf inputs unchanged; the root seat's observation never shows the other seat's hand).
  Shards: none.
- **Recording (open decision D3).** A setting that changes search targets has been recorded in `SearchRun` and a shard
  column (protocol 27 rule). The prototype is a default-off switch for offline checks and the coordinator's
  equal-time run, so it adds nothing; if it is to become a default, it needs `SearchRun.lazy_hand` and a shard column
  (protocol and shard-schema bump). Stopped here, as asked: no bump made.
- Tree keys: only the other seat's in-tree nodes change, and only with the switch on.

## Open decisions for the user (reported to the coordinator)

- **D1** selection rule at the other seat's public nodes: best answer (prototype: Gumbel completed-Q on its value) or
  chance node from the policy head.
- **D2** prior at those nodes under the policy prior: uniform (prototype) or a new hand-free policy output.
- **D3** recording and default: protocol/shard bump if it becomes a default.
- **D4** whether the in-tree public opponent nodes (point 1 above) should also be tried without the collapse (plain
  SO-ISMCTS keys with eager deals), to tell which part carries any gain. The prototype has it as a measurement switch
  (`-Dmagicdosa.search.lazyHand.collapse=false`).
- **D5** the root seat's library under the same scheme (after the horizon is lifted).

## What the search-efficiency study (12-12/13) says about this design

Source: `metrics/search-efficiency-1212.md` (120 gen1 roots, 30 per deck, loaded machine), sections 1–3.

- **How often the dealt hand matters.** The opponent uses a dealt hand card in 11.2% of simulations: 3.8% on the root
  seat's turn, 46% on its own turn (67% with 3+ open mana), most for Azorius. 51% of the root arms' value spread comes
  from elsewhere (the root seat's library deal, Forge AI's out-of-tree choices, the turn playout). Lazy determinization
  can only touch the other part, and mostly at roots in the opponent's turn or with open mana.
- **Forge AI reads the whole hand at every out-of-tree priority** (99.3% of simulations hold opponent priority before
  the leaf, about 8 times). The prototype does not collapse there: out of the tree the hand is the filler, which is already
  a sample of the right conditional law (excluded names, fixed hands), so Forge AI reading it is exact. Collapses happen
  only at the opponent's in-tree priorities, where the tree branches on its action.
- **Cost of "castable now".** A scan of the whole unseen pool costs 2.3–31 ms per priority (0.1–1.5 ms per card), a swap
  13–40 µs. Doing the scan at every in-tree opponent priority would cost more than the simulation. Since 3865e8c the
  prototype computes S **once per collapse point per search** (the walk's path plus the collapse count; later
  simulations at the same point reuse it), and outside the seat's own sorcery windows it queries only cards with an
  instant-speed use (`withFlash`, which includes flash granted by statics, or an ability activated from the hand). This
  is exact: the conditioning needs only that S does not depend on the hidden hand, and a cached or filtered S does not;
  a wrong S only splits the strata less well. On the scenario test the query ran 106 times for 319 collapse calls, with
  the same collapses as before.
- **Common deals (option A) and lazy hand.** Option A (the i-th simulation of every root arm in a halving round shares
  the deal) raised agreement with 4x from 80.0% to 84.8%, a gain about as large as 0.25x→1x budget, and it covers the
  root seat's library and Forge AI's random numbers too. Lazy hand addresses a smaller share of the noise (the opponent's
  hand, about 11% of simulations). **Recommendation: build lazy hand on top of common deals, not instead.** The two fit:
  the filler is dealt from the common deal, and the stratified u at a collapse point should be keyed by the path
  **without the root arm** (and the arm's own visit count), so that the j-th visit of every arm to the corresponding
  point draws the same stratum (common random numbers for the collapse as well). That change is small and is not in the
  prototype yet; it should wait until option A's equal-time result is in.

## Prototype status and checks

Commits on `claude/lazy-hand-1212-116796`: e3de386 (this note), f71e6b4 (adapter: silent hidden-card swap, playability
query), 0b61c48 (prototype), 4ecc0b0 (adapter: pass-only priority hook), 1ba36d0 (pass-only nodes, ledger after swaps,
tests), 00b8fb2 (arm value trace, measurement only), 3865e8c (S once per collapse point, instant-speed prefilter).

**Unit and scenario tests** (`LazyHandTest`, `LazyHandScenarioTest`): hypergeometric values, stratum balance, collapse
exactness over 60k draws, and a Bolt scenario (78 collapses, k = 0 share 0.63 matching the mean exact P(no Bolt); no swap
refused; seat 1 meets 339 tree decisions under 103 keys, against 44 under 27 eager). Full agent-core suite with the
switch off: 389 tests, 0 failures.

**Rule ① (switch off = main).** The 120 roots of `search-efficiency-1212/list-a.tsv` replayed (SearchReplay follow,
reproducible, gen1 leaf model, prior=policy, Gumbel noise off) on the frozen main build b9d42d4 and on this branch with
the switch off: 120 / 120 searches, digest (moves, visits, Q, nodes, depth) different 0.

**Switch on vs off, same 120 roots and seeds** (`metrics/lazy-hand-1212/`, before 3865e8c):

| | off | on |
| --- | ---: | ---: |
| same answer as off | | 112 / 120 |
| same pick as the 4x reference of search-efficiency run a (rep 0) | 97 / 118 | 95 / 118 |
| root arms with 2+ simulations | 371 | 371 |
| mean SD of an arm's simulation values | 0.0416 | 0.0433 |
| median SD | 0.0147 | 0.0197 |
| arms whose simulations all back up one value | 20.8% | 15.6% |
| median gap between the two best arm means | 0.0222 | 0.0293 |
| tree decisions per simulation (mean of searches) | 2.96 | 4.31 |

- No "problem: lazy hand" count; collapses 2,850 (k = 0: 1,801, 1: 710, 2: 197, 3+: 142); hand fixed because it gained
  a card in the tree 19 times, because a request named a hidden hand card (CHOOSE_CARDS) 14 times.
- **Reading:** with the switch on the tree goes deeper (the opponent's passes no longer end the walk), the arms' values
  spread slightly more, not less (more of the walk is now searched with the opponent's best answer instead of Forge AI's
  playout), and the picks agree with 4x about as often (one seed, 118 roots: no measurable difference either way). This
  offline check does not show the variance reduction the stratification aims at; whether the deeper opponent search is
  worth its time is for the equal-wall-clock run.
- Milliseconds here are from a loaded machine and from runs at different loads; they are not compared.
- **Cost of the collapse with 3865e8c** (replay `on2`, same roots and seeds, `-Dmagicdosa.timing`, loaded machine, shares
  only): the collapse code took 9.2 s of 1,339 s of search time (**0.69%**), 1.2 ms per call over 7,438 calls; the
  usable-now query ran 1,318 times (about one call in six; the rest reused a cached S, were outside a sorcery window with
  no instant-speed card, or had nothing undetermined). Answers equal the uncached `on` run in 120 / 120 searches, the
  value spreads are the same (median SD 0.0199 against 0.0197), and the 4x agreement is the same (95 / 118).

### On main 8e1594c with common deals (12-13)

User decision 12-13 ("레이지핸드ㄱㄱ", via the coordinator): D1 best answer, D2 uniform prior, D3 and D4 only if it wins,
D5 after the horizon lift. Lazy hand now sits on common deals (option A, main default): the filler comes from the common
deal, and the collapse strata are keyed below the root arm (7b30f64).

Same 120 roots and settings as above, replayed from a frozen class snapshot (`metrics/lazy-hand-1213/`):

- **Rule ①:** main 8e1594c (frozen build) vs this branch with the switch off: 120 / 120 searches, different 0.
  Full agent-core suite: 406 tests, 0 failures, 2 skipped.
- **Switch on vs off (both with common deals):**

  | | off | on |
  | --- | ---: | ---: |
  | same answer as off | | 115 / 120 |
  | same pick as the 4x reference (run a, rep 0) | 96 / 118 | 97 / 118 |
  | mean / median SD of an arm's simulation values | 0.0414 / 0.0138 | 0.0443 / 0.0184 |
  | arms whose simulations all back up one value | 21.0% | 15.9% |
  | median gap between the two best arm means | 0.0195 | 0.0230 |
  | tree decisions per simulation | 3.01 | 4.29 |
  | search-thread CPU, on / off (sum; median paired; geometric mean) | | 1.004; 1.015; 1.031 |
  | process CPU, on / off (same) | | 1.020; 1.049; 1.037 |

  The two ran side by side on a loaded machine, so the CPU ratios compare like with like; wall-clock ms are not used.
- **Reading:** as before common deals, the picks agree with 4x about as often, the arms' values spread a little more and
  the tree is deeper. The cost is about 2–5% more CPU per decision at the same simulation count.
- **Equal-time h2h budget:** A (main default) 3 per candidate x4 = 12 per candidate; B (lazy hand) 1 per candidate x11 =
  11 per candidate (-8.3%, against a measured +2–5% cost: the conservative side of the match).


## Correctness review and fixes (12-13)

Before any game the user asked for a correctness check (distribution test, toy exact-value test, an account of the arm
value SD). Two bugs were found by the toy test and also by an independent review; a third change came from the user:

1. **The public node key held the hidden hand** (72a7ba8). `CanonicalKey.publicNode` removed hidden objects but kept
   observation fields derived from them (`potential_casts`, available mana, combat summary, derived inputs). "Holds
   Spell Pierce" and "holds none" were then two nodes (strategy fusion). Test:
   `CanonicalKeyTest.thePublicNodeLeavesOutWhatTheDecidingSeatDerivesFromItsHiddenHand`; the toy now has one key per
   search for the other seat's node.
2. **The strata ignored the search** (aa708d1). The offset hashed only the point string, so every search drew the same
   u sequence and the same rounding error (toy: counter offered 0.515–0.543 instead of 0.6). The offset and the pick
   are now salted with the root request's seed. Test: `LazyHandTest.stratifiedDrawsAreExactInExpectationOverSearches`.
3. **Lands decided the whole hand** (21fe854; see "Ledger after the collapse"). Test: `LazyHandLandsTest`.

Toy exact-value test (`LazyHandToyTest`, after 1 and 2; 12 searches, 693 sims of the Bolt arm at seat 1's node): counter
offered 0.5916 (exact 0.6; per-search sd 0.0058 lazy vs 0.0505 without collapse), the arm's Q equals the exact value
given the node's counter share (0.7049), no wrong leaf value, one node key per search. A sim whose collapse finds no
counter never offers it: the collapse runs before the candidates are built, so the value goes to the "pass" edge of the
same public node; no edge is credited for a card the hand does not hold.

Later fixes (12-13, the user's "fix all defects"): a walk adds at most one node, a pass-only node of the other seat
included (d5444d6, review finding 7; the toy had a simulation adding 6); identical hidden cards are one action at the
public node (b536e1e: two Spell Pierce were two edges, named by hand position and entered turn); usable-now names are
cached per name (17e2d7f: a card drawn inside the tree left the pool of a point's first simulation, so later simulations
were offered it outside S; Yawgmoth, Endurance by evoke).

### Offline checks on the final code (17e2d7f, 120 list-a roots, gen1, common deals, x1)

- Rule ①: switch off vs main 8e1594c, 120/120 searches, different 0.
- Distribution test (`metrics/lazy-hand-1213/dist.py`, hand logs of 21fe854, whose sampling is the final one): k by
  probability integral transform, per-name marginals and pair co-occurrence of the lazy hand after a collapse, of the
  undetermined slots before later collapses and at tree exits (decided cards apart) against the exact conditional law;
  z cluster-robust by search (one search's records share deals, so the naive test flags even the eager deal). All pass
  (smallest p .061 for the eager filler's k, .082 for later collapses; pair Bonferroni p ≥ .55).
- Arm value SD and its causes (paired per root arm; "no collapse" is lazy hand on with
  `-Dmagicdosa.search.lazyHand.collapse=false`, b536e1e):

  | mode | arm SD mean | one-value arms | tree decisions / sim | nodes / search | agrees with 4x |
  | --- | ---: | ---: | ---: | ---: | ---: |
  | off | 0.0414 | 21.0% | 2.02 | 25 | 96/118 |
  | no collapse | 0.0530 | 9.7% | 3.83 | 25 | 93/118 |
  | on | 0.0515 | 9.2% | 3.80 | 25 | 91/118 |

  no collapse − off: +0.0116 (95% +0.0073..+0.0164); on − no collapse: −0.0015 (95% −0.0038..+0.0007). The SD rise is
  the public node keys: the other seat's node is one node in every deal, so walks go on through it (and through its
  pass-only nodes) and end farther from the root, where simulations differ more; off ends most walks at the first
  other-seat decision (a new node per deal), many arms then have a single value. The collapse itself does not add
  spread. The SD rise is larger in searches whose depth rose more.
- The 4x reference is the eager search's 4x pick; lazy hand changes what the search estimates (no strategy fusion), so
  agreement with it measures closeness to the eager answer, not strength.
- Process CPU on/off over the 120 searches (run side by side): 1.05.

### Equal-time head-to-head (17e2d7f, 12-13/14): FAIL at the cap

- Setup: gen1 Izzet mirror, lazy hand on (side B) vs off (side A), same frozen build 17e2d7f, qFloor 0.05, combat leaf,
  turn playout, common deals, no Gumbel noise. Seeds 9,390,000+, 3 games per match, 1 worker.
- Equal time: on ran 3 per candidate x4, off 13 per candidate x1. That gives off about 2.4% more simulations than an exact
  match, which errs against lazy hand. Measured ms per searched decision over the run: on 2420, off 2385.
- Rule ② (game SPRT H0 .42 / H1 .50, α=β=.05, cap 200): lazy on 94 – off 106 of 200 games, 47.0%, Wilson 95%
  .402–.539, LLR +0.66. No verdict by the cap and the Wilson lower bound is below .42, so the rule says FAIL. The result
  does not show lazy hand weaker (the point estimate is within noise of 50%). It does not show it non-inferior either.
- Behaviour, on vs off (205 finished games each, `BehaviorMetrics --sides`):
  - ① kill not closed: 0/77 vs 0/87.
  - ② free damage missed: 6.2% vs 4.7%.
  - ③ land not played: 1.2% vs 0.8%.
  - ④ pass share: 69.0% vs 68.9%.
  - ⑤ mean turns: 9.5 both. Turns from value ≥0.9 to the end: 2.1 both.
  - ⑥ mana burned per turn: 0.011 vs 0.004.
  - ⑦ colour screw: 8.7% vs 6.6%.
  - ⑧ mana left: 14.7% vs 14.4%.
- Health: 0 protocol errors, refusals, shadow errors and skipped searches; no lazy-hand problem counters. The one
  "replay differs at step 4" chunk (c15, 10 sims) is a pre-existing anchored-replay issue also seen in runs without
  lazy hand.
- ⑦ at 101 games (12.2% vs 7.3%), checked from the logs: every screwed turn on both sides is "no blue source". 82% of
  them follow an earlier fetch of Mountain while Steam Vents or Thundering Falls was offered. The first such fetch
  picks Mountain in 69% of games on both sides, and every one is a search answer. The fetch choice does not differ
  between the sides, and the per-game gap (bootstrap 95% 0.000..0.099) is about as wide as the seat swing within the off
  side. Shared search weakness: within the next-turn horizon a basic and a blue dual look nearly the same.

### Where play differs, on vs off at the same budget (12-14, offline)

- Roots: 297 searched decisions of 36 h2h logs (both seats, 8–10 per log). Over-represented: priority with the other
  seat's spell on the stack ("respond"), own main phase with the other seat's mana open ("cast-open"), holding up on the
  other seat's turn, and attacks into open mana. Each root was searched with lazy hand on and off at 12 per candidate ×1,
  in reproducible mode with Gumbel noise off and qFloor 0.05, under 3 seed salts (`-Dmagicdosa.search.seedSalt`).
  261 roots finished all 6 runs. The scripts are in `E:/magicdosa-runs/metrics/lazy-hand-diff-1214`.
- With `-Dfollow=true`, SearchReplay's `answer` lines print the followed (log) answer. The comparison uses the search's
  own `answer=[..]` from the debug line, with multi-picks compared as sets.
- Answers:
  - Seed-paired on/off disagreement is 9.1% (71/783). Seed-to-seed disagreement within a mode is 7.8%.
  - The modal answer differs in 19 roots. Shuffling the on/off labels within each root gives 16.9 on average (p .23).
  - Every mode-stable answer flip (all 3 seeds agree within each mode, the modes disagree) is a real difference: 4 roots,
    0.8 expected by chance (p .005). Two are decided positions (root value .99 and .006). One is an attack with value
    .97 (on attacks with one creature, off with two). One is an attack with value .60 (on does not attack, off attacks).
  - No decision type or situation stands out. Respond and holdup roots are as stable as the rest.
- Arm values move more than answers. 23 arms in 20 roots shift by ≥ .05 and ≥ 3 seed SDs (14 up, 9 down). The traced
  roots show two mechanisms:
  1. **The other seat answers in the tree.** With public keys, the other seat's priority, block and target decisions are
     tree nodes, so its responses are tried in-tree. Off ends most walks at the other seat's first decision and leaves the
     rest to the rollout's Forge AI.
     - Example, an attack with two creatures into 5 hidden cards. Off: every simulation 1.0, because the rollout
       opponent never answers. On: the other seat holds an instant in 70% of collapses (pNone .30) and its Unholy Heat on
       an attacker drops simulations to .08. The arm Q falls to .90/.78, but the attack stays the answer.
     - Example, the value-.60 attack. On found a block worth −.15 to us, so attacking lost to not attacking.
  2. **Exploration inside the other seat's nodes, and walks through pass-only nodes.**
     - At 12 per candidate, each of the other seat's nodes is visited a few times, so its exploratory moves are averaged
       into our arm's Q. In the value-.60 root, the other seat's in-tree Mutagenic Growth casts were wasted and scored .75
       for us, which raised the no-attack arm. That flip mixes a real gain (the block) with an upward bias (the opponent's
       exploratory blunders).
     - Walks also spend simulations adding the other seat's pass-only nodes one per walk. That delays reaching our own
       later decisions. Example: a root where both arms fell by .27–.37, because their first simulations ended at pass
       nodes and lost the block that saves the game. There, nothing was hidden: "nothing undetermined" throughout.
- Collapses: 23.9k over the on runs. In 37% of them the hand held at least one usable card (held 1: 6.4k, 2: 1.9k, 3+:
  0.6k). The collapse is not the source of the shifts: the arm SD study (no-collapse switch) found the same.
- Reading: at this budget, lazy hand changes what the search believes about the other seat's answers, mostly through
  the public keys, more than what it picks. Answer changes beyond seed noise are rare (about 1.5% of roots). The one
  clear case in a live position mixes a better-modelled block with a bias from the opponent's exploration. This fits the
  h2h result (47.0%, no strength shown).
