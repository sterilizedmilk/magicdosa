# Lazy draws: the lazy hand mirrored onto the root seat's own draws (design review, 2026-12-18)

User 12-18:
- "탐색중 공개된 카드는 중첩된 상태로 만들고 싶지만 그게 또 애매하단 말이지"
- "중첩카드란 의미는 20%의 확률로 라볼이라면 라볼을 쓸수 있을때 20%확률인 분기를 만드는걸로 생각했어 / 어렵겠니"
- "이거 상대좌석에서 똑같은 얘기 했을걸"

This is not a new mechanism. It is the lazy hand (`docs/search-lazy-hand.md`, 12-12, merged default off: open decision
D5, "the root seat's library under the same scheme") applied to the cards the root seat draws inside the tree.

The lazy hand already builds the branch the user describes. Its public opponent node is keyed by the action. Only the
cards usable now are decided, with exact hypergeometric probability, so the walk reaches "cast Bolt" in the share of
simulations that hold a Bolt. Lazy draws reuse its ledger, collapse rule and stratified sampling. This note covers only
what differs for the root seat's own cards, the chance-node reading of the idea, and a measurement that says whether
it is worth building now.

Design and measurement only. No change to the decision path.

## What carries over unchanged from the lazy hand

- **Ledger and filler:** `LazyHand.Ledger`. D, the drawn card, is a real card from the current deal, marked as nothing
  having read it. Any read the ledger does not intercept sees a correctly distributed card.
- **Collapse:** swaps with library cards through the session (`swapHiddenCards`), so no zone-move event. The library
  stays exchangeable.
- **Usable-now set S:** one card of each pool name is put in the hand, and the priority window's `playable` check is
  run. S depends only on public state and the pool, never on the filler. That makes the conditioning exact.
- **The draw:** k, the number of S cards held, is hypergeometric. The u is stratified per collapse point, and arms
  share strata under common deals. "No usable card" is also a decided answer: it excludes S's names. A held card whose
  cost reads the hand fixes the whole hand. A request naming an undetermined card fixes the whole hand.
- **The rule that keeps every simulation an exact sample:** never re-decide what something has read.
- **The exit:** the tree exit decides nothing extra. The filler is already conditioned on the walk.

## What differs for the root seat

1. **Keys.** The other seat's lazy nodes are keyed by the root seat's information set, which never held its hand.
   The root seat's own nodes hold its hand.
   - Under lazy draws, a root-seat node after an in-tree draw is keyed with the undetermined cards removed, hand size
     kept (`CanonicalKey.publicNode` with the drawn objects hidden), plus the names already excluded and the cards
     already decided.
   - At a priority, the candidates themselves are the grouping: a usable card D adds "cast D" to the action set.
     Collapse there, by the lazy hand's rule. After the collapse, the node is the one with the decided cards in its
     key. So the root seat's own priority is grouped by how D changes what it can do now, not by D's name (see the
     chance-node section, point 1).
2. **Network input.** This is the main difference.
   - The lazy hand's other-seat nodes never meet the network with the hand. Leaves are valued from the root seat's
     view, and the other seat's hand is only a count there. That is why D2, a uniform prior at public opponent nodes,
     was enough.
   - The root seat's own requests are evaluated with its hand: a node's prior when it is created (`leafPriors`), leaf
     values, and turn-playout moves all read D.
   - If a network read counts as a use, D collapses at the first evaluation after the draw, and lazy draws share
     nothing. The routes are listed under "Network input" below.
3. **Throwing information away, not leaking it.**
   - There is no leak. Only draws after the root are undetermined, and the collapse reads only public state and the
     root seat's knowledge.
   - The reverse problem is real. The real seat sees D at once. A shared node forces one action for every D, so the
     tree plays a seat that has not looked at its draw, at decisions where D is not castable but still matters: which
     creature to sacrifice, whether to keep looping, whether to attack.
   - The other seat's lazy nodes have the same structure, but it is correct there. The root seat really does not know
     the other seat's hand, so sharing over it is the information set. For the root seat's own draw it is an
     approximation.

## The chance-node reading ("20%의 확률로 라볼이라면 … 20%확률인 분기")

Instead of one sampled collapse per simulation, an explicit chance node: at the point where D starts to matter, one
child per outcome, and the parent's value is Σ p_i Q_i.

1. **Grouping outcomes.** Group by how D changes the legal action set now, computed by Forge's rules, not by card
   name and not by a hand-made class. For each pool name, run the usable-now check, and its effect on the candidate
   set (which candidates it adds) is its group key.
   - Example: a Bolt castable now 20%; a land with the land drop open 40%; nothing changes now 40%. Every "changes
     nothing now" name is one child.
   - p_i is the exact share of the pool. Same-effect names, such as two different lands that both add "play a land",
     are one child only if the candidates they add are the same. Two lands of different colours add different mana, so
     with the G5 key they are different children. Merging them would need a coarser candidate name; that is a choice
     for the user.
2. **Choosing the child in the tree.**
   - Proportional to p_i: the stratified u already does this exactly. Over a collapse point's visits, each outcome comes
     in its share. Σ p_i Q_i is then the mean of the walks, as it is today.
   - Proportional to p_i × uncertainty (p_i σ_i, as in stratified sampling with Neyman allocation): fewer visits wasted
     on a stable "nothing changes" child. The parent value must then be Σ p_i Q_i over child means, not the walk mean.
     That is a change to how IsMcts backs up values through these nodes, so they would become real chance nodes. Gumbel
     halving at the root is unaffected, because chance nodes are never at the root: the root's hand is known.
3. **Network input needs a concrete card.** A child is a group, and the network needs one card. Evaluate with a
   representative sampled from the group's names by their pool share, once per child, and keep it for that child's
   later visits. Within a group, D's identity does not change the actions now. It still changes the value (a Bolt and a
   Lightning Helix are both "cast an instant", but in different groups only if their candidates differ). Where the
   group holds several names, the representative's value stands for the group's mean: one sample, the noise of route 1
   below.
4. **A card that does not matter now but matters later** (a land drawn mid-turn, playable next turn; the next draw
   step).
   - It sits in the "nothing changes now" child, still undetermined. It is decided at its first use: the next priority
     where it is usable, a hand read, the exit.
   - Under the next-turn horizon, "next turn" is outside the tree, so it is decided at the exit, by sampling. The
     playout and the leaf value read a concrete card, and the chance-node weights no longer apply.
   - When the horizon is lifted, its later use becomes a second chance node below the first, weighted by the pool at
     that point, with the earlier exclusions. That is exact and grows the tree by the number of groups at each use.
5. **Compared with the sampled collapse** (the lazy hand today).
   - Expectation: the same. Both give the hypergeometric weights.
   - The difference: the chance node keeps per-outcome statistics (Q of "Bolt castable" apart from "nothing changes").
     The weights are exact rather than sampled, and stratification already makes the sampled shares nearly exact.
     Under p × uncertainty, the visits go where the variance is.
   - Cost: one child per group per collapse point, each needing its first visits and its own network evaluation. With
     a 12-per-candidate budget (about 50–150 simulations per search), a few groups at each of a few points would
     leave each child 1–3 visits. That is the opponent-node problem of the lazy hand 12-14 ("its nodes are visited a
     few times each"), moved to our own draws.
6. **Implementation difficulty.**
   - Sampled collapse: medium. Reuse the lazy hand's ledger. Add the root seat's keys with hidden drawn objects, the
     own-seat usable-now check at its priority, and the network-read route.
   - Chance nodes: high. IsMcts has no chance node type. Selection, backup (Σ p Q), Gumbel's completed-Q at non-root
     nodes, subtree carry-over and the tree's canonical keys would all need to know about them. The lazy hand's
     opponent nodes would want the same change, under D1's alternative "chance node from the policy head".
   - Do it for both seats at once if at all.

## Network input (the hard part)

1. **The network reads the filler, and that does not count as a use** ("soft reads"). The prior and value of a shared
   node come from one sample of D. They are unbiased over deals but noisy per node, and the first visitor's D sets the
   prior. This breaks the "never re-decide what was read" rule for the network only. No version change.
2. **An "undetermined card" hand token.** The encoder shows the card as its pool (the library composition, as for the
   next draw) instead of an identity.
   - This is clean, but off the training distribution until shards carry it: training rows with own cards masked at
     random.
   - It is an encoder change, listed as an encoder 14 bundle candidate (`docs/encoder.md`, on `claude/encoder14-1218`;
     user 12-18: encoder 14's merge is on hold).
3. **Average over groups:** one evaluation per group at the collapse point only. With chance nodes this is natural:
   each child has its own evaluation.
4. **Uniform prior at shared nodes** (the lazy hand's D2), with values from 1 or 2.

## The lazy hand's open points, on the draw side

- **D1, the selection rule:**
  - For the other seat it is "best answer vs chance node from the policy".
  - For our draw, the chance part is the draw itself (by p). Our own action below it is chosen as now (Gumbel
    completed-Q, our value).
  - If chance nodes are built (point 6), D1's chance variant comes with them.
- **D2, the prior:**
  - Opponent public nodes use the uniform prior.
  - Our shared nodes need a prior too. Uniform is the same answer and loses the policy head's knowledge at our own
    nodes, which today carry the policy prior.
  - Route 2 above is the real fix.
- **D3, recording:** the same. A default would need `SearchRun.lazy_draw` and a shard column (protocol and shard
  bump). Not before it wins.
- **D4, which part helps:**
  - Shared keys alone (eager deal, D's identity dropped from the key, a "plain SO-ISMCTS" on our draws) vs keys plus
    the collapse.
  - For our own seat, dropping D from the key with an eager deal is wrong in a way it is not for the opponent: our node
    then mixes simulations where we held a usable Bolt with ones where we did not, under one action set.
  - So for the root seat the collapse is required, not optional.
- **D5:** this note.
- **The lazy hand's other-seat node bias** (12-14: low-visit opponent nodes average exploratory blunders into our
  arms):
  - The draw side has the mirror risk. Rare outcome groups ("Bolt castable", p .2) get few visits, and their means are
    noisy.
  - Under the sampled collapse they are visited in their share. That is unbiased, but a 1-visit outcome's Q is one walk.
  - Chance nodes with p × uncertainty allocation are the one design here that addresses it directly.

## Measurement (12-18): are own in-tree draws there to share?

Code: branch `claude/lazy-draw-measure-1218`, on the loop-find measurement branch; `DrawTrace`, `PlayoutCutCompare
-DdrawTrace=true`. Measurement only.

For every root-seat tree node in every simulation, it records:
- whether an own in-tree draw came before it, from `cards_drawn_this_turn`;
- its key as the tree keys it;
- its key with the drawn cards hidden.

Per search: hits of either key, and how many full keys one drawn-card-free key splits into. Tree depth is compared for
simulations with and without an in-tree draw.

Settings:
- gen1;
- 12 per candidate;
- qFloor .05;
- carry off;
- the loop-find roots (combo 69) under C (cap 1 quiet, the default) and B (no cap);
- the random 198 roots under C.

Results (`E:/magicdosa-runs/metrics/lazy-draw-1218/`, `combo.tsv` and `rnd.tsv`, `@drawsum` rows):

| Set | Simulations | With an own in-tree draw | Roots with any | Root-seat tree nodes | After a draw | Drawn card named by a candidate | Hits, full key | Hits, drawn card hidden | Hidden-card keys → full keys | Depth: all / with a draw | Draws, playouts included |
|---|---|---|---|---|---|---|---|---|---|---|---|
| combo 69, C | 2,760 | 3 (0.1%) | 1 | 5,216 | 3 | 1 | 0 | 2 | 1 → 3 | 2.73 / 2.00 | 34 |
| combo 69, B | 2,760 | 3 (0.1%) | 1 | 5,116 | 3 | 1 | 0 | 2 | 1 → 3 | 2.73 / 2.00 | 96 |
| random 198, C | 7,848 | 182 (2.3%) | 22 of 200 | 15,512 | 304 (2.0%) | 53 | 172 | 208 | 96 → 132 | 2.37 / 2.65 | 949 |

Every request carried `cards_drawn_this_turn`: 15,312, 26,183 and 37,832 of them. `DrawTraceTest` checks the counting
on a synthetic walk.

- **Combo roots: there are no in-tree own draws to share.** The loops that loop-find studies (Familiar and Samwise,
  Viscera Seer's scry, Carrion Feeder) do not draw inside the tree. Yawgmoth's draw is not what splits them: 3
  simulations in 2,760 drew, all in one root. Draws happen in playouts (34 under C, 96 under B), where the playout reads
  a concrete card anyway.
  - **"The second activation meets the same key":** not measurable, because the loop's tree has no own draw.
  - **The shallow loop tree:** the median of 3 is not caused by draws.
- **Random roots:**
  - 2% of root-seat tree nodes come after an own in-tree draw, in 22 of 200 searches.
  - 17% of those nodes (53 of 304) have a candidate naming the drawn card. There D is used, and a lazy draw would
    collapse anyway.
  - Hiding the drawn cards raises the node hits from 172 to 208. That is 36 more shared visits in 200 searches, 0.23%
    of the root seat's tree nodes.
  - In most of these roots the drawn card is the same in every simulation: one hidden-card key, one full key. The deal
    or a known top decides it.
  - Splitting appears in a few roots: 2 keys → 10 and 2 → 8.
  - Simulations with a draw are not shallower (2.65 vs 2.37).

**Verdict for the minimal version** (shared D at loop-shaped decisions, collapse at the first usable priority, the
networks reading the filler, default off): not worth building now. Under the next-turn horizon, own in-tree draws are
rare: 0.1% of combo simulations and 2% of random-root nodes. Hiding them would add 0.2% shared visits. The combo loops
do not draw in the tree at all. The chance-node version has even less to work on.

Re-measure when the horizon is lifted: the next draw step then falls inside the tree on every walk that crosses a turn,
and the same `DrawTrace` run answers the question again.

### Planned next measurement (after the horizon lift, or if draws become common): the expected child count

At each in-tree own draw, the number of groups of point 1: the pool's names grouped by the candidates the usable-now
check adds. Reported as the distribution of the group count, and p of the "nothing changes" group, on combo 69 and
random 198. It needs the lazy hand's usable-now query on the root seat's priority; the lazy hand has it, merged on main.
