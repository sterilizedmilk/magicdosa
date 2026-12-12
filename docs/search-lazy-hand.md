# Lazy determinization of the other seat's hand (design note and prototype, 2026-12-12)

User request 2026-12-12 ("그래 1번 시작해"): the design and a prototype of "쓸 때만 확정되는 손패" (search-improvement doc,
https://claude.ai/artifact/ExgD1N1n3nTH4wwjjwocxH, sections "무작위로 상상한 손패가 판단을 흐리는가", "사용자 안: 쓸 때만
확정되는 손패", "덱 전체를 든 것으로 보고 합법 행동 가리기", "확정마다 분기하나"). This note records how the prototype does
it, what it changes and what it does not, and which points are left to the user. Switch: `-Dmagicdosa.search.lazyHand=true`
(default off: main's search, move for move).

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
5. **Ledger after the collapse.**
   - k = 0: the names of S_new are excluded. Later collapses in this simulation draw the undetermined slots only from
     cards outside every excluded name ("없다는 답도 확정").
   - k > 0: the whole hand is fixed for the rest of the simulation. A held card it could use may need another hand card
     to pay (a pitch), and the seat's choice (cast or pass) then depends on more than S; fixing everything is exact and
     costs nothing in the common case (the seat holds nothing usable).
6. **Other fixing events** (each fixes the whole hand; conservative, always exact):
   - the hand gains a card the ledger did not have at the last collapse (a draw inside the tree): its constraint would
     differ from the other slots';
   - a request of the other seat whose candidates name one of its hidden hand cards outside a collapse (a discard, a
     pitch choice) or a priority whose candidates name a hand card the collapse did not choose (S missed it);
   - a hand card the root seat can now see (a reveal).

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

## Prototype status and checks

See the end of this file (filled in as the checks run).
