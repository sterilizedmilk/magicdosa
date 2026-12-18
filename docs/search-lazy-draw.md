# Lazy draws: my own cards drawn in the tree held undetermined (design review, 2026-12-18, no code)

User 12-18: "탐색중 공개된 카드는 중첩된 상태로 만들고 싶지만 그게 또 애매하단 말이지". The idea: a card the root seat
draws inside a simulation (or sees by a scry or surveil) is not decided at the draw. It stays a superposition of the
possible cards and is decided only when something uses it. This extends the lazy hand (`docs/search-lazy-hand.md`,
the other seat's hand decided when used, merged default off) to the root seat's own library. This note is design only:
no code, no measurement, nothing changed.

## What the search does today

- **The deal:** each simulation deals the root seat's unseen library anew (`ForgeSearchGame.deal`). A card drawn
  inside the tree is whatever the deal put there, so it is decided at the deal, before the draw.
- **Keys:** the root seat's tree nodes are keyed by its own request (G5 canonical key). Its hand is part of that
  request, so after an in-tree draw the next node of the root seat differs between deals that drew different cards.
  The tree splits at every own draw into one branch per drawn name, each visited by that name's share of the deals.
- **Priors and values:** a node's prior comes from the policy head on the request that created it (`leafPriors`, one
  deal's hand). Leaf values come from the value network on the root seat's request, which reads every hand card.
  Turn playouts are run by the policy head, which also reads the hand.
- **Horizon:** the horizon is the next turn's start (a temporary speed setting). The root seat's draw step is outside
  the tree, so in-tree own draws come from effects:
  - Yawgmoth's activation: pay 1 life, sacrifice, draw a card. This is once per loop step.
  - cantrips (Consider, Preordain), Expressive Iteration, Bowmasters, Fable's loot.
  - scries and surveils that show the top card.
- **The Yawgmoth case:** the loop draws on every activation, so with today's keys every activation splits the tree by
  the card drawn. loop-find-1218 found the tree depth median at 3 decisions, with a loop step of 3–4 real choices
  (report section 1). These draws are one cause of the shallow trees; how large a cause is not measured.

## (a) When the drawn card must be decided

The drawn card D is held as filler: a real card, so Forge works, plus a ledger saying nothing has read it. This is the
lazy hand's `LazyHand.Ledger` and swap mechanism, unchanged. The pool is the root seat's unseen library: cards whose
place the root seat does not know, and that no earlier collapse excluded.

**Decisions that may share D's node.** D is not decided at:
- a choice that does not name hand cards and whose candidates do not depend on them: a sacrifice, a target, a
  creature returning, the order of triggers, attackers and blockers;
- a priority where no name of the pool is usable now. "Usable" is the lazy hand's check: put one card of each pool name
  in the hand and run the priority window's `playable` check. Then D's identity does not change the candidates. "Pass"
  and the other actions are the same for every D.

For such a decision, the root seat's node key uses a hand with D replaced by an "undetermined card" placeholder,
together with the names already excluded. All deals reach the same node.

**The first use decides D.** D is decided at the first of:
1. **A root-seat priority where some pool name is usable now.** The candidate set then depends on D (cast D or not).
   This is the lazy hand's collapse with the same exact rule. S is the set of usable names in the pool. The number of
   undetermined cards that hold an S name is hypergeometric. The stratified u is per collapse point. Holding no
   usable card excludes the S names from the undetermined slots, and "no card of S" is itself a decided answer. After
   a collapse the node key holds the decided cards.
2. **A request that names hand cards:** discard, a cleanup discard, a pitch or reveal cost (Force of Negation,
   Solitude's evoke), "put a card from your hand on top". The whole hand is decided, as the lazy hand does.
3. **A Forge rule that reads hand contents:** a colour in hand, a count of a type in hand. Hand size alone does not
   decide D. The lazy hand's `costReadsHand` is conservative and would be extended to static abilities and triggers
   that read the root seat's hand.
4. **The network:** every network evaluation of a root-seat request. That is a node's prior (`leafPriors`), a leaf
   value, and every turn-playout step. The encoder gives each hand card a token with its card and characteristics, so
   it needs D's identity. This is the hard point (d).
5. **A look:** a scry or surveil that shows D, or a reveal. The request then names it, so D is decided where it is
   seen. A scry in the tree therefore always decides the cards it looks at. Superposition only covers cards nothing has
   looked at yet. The scry-top prototype (`docs/scry-top.md`) is the other half: it gives the next draw's distribution
   after a scry without deciding it.
6. **The tree exit:** D is decided once, conditioned on what the walk did, as at the lazy hand's exit.

## (b) Information leaks

- **No leak by construction:**
  - Only draws after the root are undetermined. A card the root seat drew before the root is known in the real game
    and stays known; the shadow game's knowledge (`seenNow`, known library places) is unchanged.
  - The pool and the usable-now check read only public state and the root seat's own knowledge. A collapse is
    conditioned on nothing the root seat could not know. It is exact for the same reason as the lazy hand: S never
    depends on which card the filler holds.
  - The other seat cannot see D anyway. With lazy-hand keys its nodes are keyed by the root seat's information set,
    which then holds "an undetermined card" until D is decided.
- **The opposite problem, information thrown away.** In the real game the root seat sees D at once and can use it in
  every later choice. A shared node forces one action for every D, so the tree plays as a seat that has not looked at
  its draw.
  - Most shared decisions are fine: a sacrifice cost in the Yawgmoth loop is one choice whatever was drawn.
  - Some are not. Whether to keep looping, which creature to sacrifice when one of them must be kept, and whether to
    attack can depend on D even when D is not castable now. For example, with a removal spell drawn for next turn, the
    best sacrifice can differ.
  - So sharing under-uses information and biases the value of lines where the draw matters toward its average. Today's
    eager deal has the opposite trade: correct conditioning, fewer visits per node.
  - A middle rule: decide D at any decision of the root seat whose node has visits split widely between actions, or
    whose actions differ in their consequence for the hand. That is heuristic and not exact; not proposed.

## (c) Compared with carry-over plan A ("after my draw, carry only the nodes whose key matches")

The two act on different searches:
- **Lazy draws:** within one search, more visits per node after an in-tree draw, until D is used.
- **Plan A:** across searches. Today, after the real game's own draw (the draw step or a cantrip), carry-over starts
  afresh (`public info`: a card left a library). Plan A instead keeps the subtree below the chance outcome that really
  happened: the previous tree's nodes whose key matches the new root, which holds the drawn card.

How they interact:
- **Plan A with eager deals:** the previous tree split at the draw, so the matching subtree is the share of
  simulations that dealt the card actually drawn, about its copies in the unseen library divided by the library size.
  These statistics are exact for the new root: they were gathered with that card in hand.
- **Plan A with lazy draws:** a shared node above D's collapse holds statistics averaged over every D. The new root
  knows D, so carrying them would put other draws' results into a D-known root. That is a bias, not a reuse. Only
  subtrees below a collapse that decided the real D can be carried. Lazy draws put the collapse later, so less of the
  tree can be carried.
- **Where each helps:** plan A saves time at the real game's own draws, which happen each turn in the draw step and
  in cantrip turns. Lazy draws deepen a search that draws inside the tree: the Yawgmoth loop, cantrips. With the
  next-turn horizon, the in-tree draws are only the effect draws above. Once the horizon is lifted, the draw step falls
  inside the tree too, and both matter more.
- **Using both:** plan A carries only collapse-decided subtrees whose D matches. Lazy draws then decide D at the
  latest point. Combined, carry-over gives less than plan A alone and the search gives more per simulation. Which is
  worth more is a measurement.

## (d) The awkward part

- **The networks need identities.** Every node of the root seat after the draw is evaluated by the network when it is
  created (prior), at a leaf (value) and in playouts. All of them read D. Taking "the network read it" as a use
  (rule 4) makes D decided at the first evaluation after the draw, which is almost always the next node. Lazy draws
  would then share nothing. To keep D undetermined through network evaluations, the input needs one of these:
  1. **Evaluate with the filler and do not count it as a use.** The prior and value of a shared node then come from
     one sample of D, the deal that created the node. They are unbiased over deals but noisy per node, and the first
     visitor's D sets the prior for all. This is the current noise at an opponent node under eager deals, moved to
     my own nodes. It breaks the "never re-decide what something read" rule, so the per-simulation sample is no longer
     exact. The ledger would have to treat network reads as soft.
  2. **An "unknown card" hand token** (the encoder already shows the other seat's hidden hand only as a count). The
     value net has never been trained with an unknown own card, so this is off the training distribution until shards
     carry it. That means an encoder bump and training rows with own cards masked, for example masking at random a
     card drawn after the decision being trained. It is the clean route, and a model change.
  3. **Average over D:** evaluate the node with each usable name (or k samples) and weight by p. That costs one
     evaluation per name, like scry-top's 40 evaluations, at every shared node. It is too expensive for the tree,
     possible only at the collapse point.
  4. **Uniform prior at shared nodes** (the lazy hand's D2 for the other seat's public nodes), with values from (1) or
     (2).
- **Bias by collapse time.** Where D is decided shapes what is learned:
  - an early collapse (at the first network evaluation) is today's eager deal;
  - a late collapse (at the first usable priority) shares more but values shared nodes as a seat that ignores its
    draw;
  - with stratified collapse, the decided D's mix per point is exact. The bias is in the decisions taken before the
    collapse, not in the deal.
  - Search targets (visit shares at the root) are root-only and the root's hand is known, so the root's own action set
    never has an undetermined card. The bias reaches training only through the values the subtree reports.
- **Policy targets from the tree** stay correct: the training row is the root, whose hand is fully known.

## Recommendation (for the user to decide)

1. Do not build lazy draws before a measurement says own in-tree draws cost depth or strength. The cheap measurement
   uses the loop-find-1218 roots: count root-seat nodes created right after an own draw, and the share of a loop
   step's simulations that reach a second activation with the same key versus a different drawn card. It needs no new
   search code, only a count in the existing per-simulation rows plus the drawn card.
2. If it does, the smallest version is: Yawgmoth-loop-shaped decisions (choices that name no hand card) share D, D is
   decided at the first usable priority, and the networks read the filler (route 1, soft reads). It is behind a
   default-off switch like the lazy hand. No protocol, encoder or shard change; the same D3 recording question as the
   lazy hand if it ever becomes a default.
3. Route 2 (an unknown own card token, trained) is the principled version. It belongs to an encoder bundle and would
   need its own training data; list it as a later encoder item, not for encoder 14.
4. Plan A carry-over is independent and cheaper. If both are wanted, carry only below collapses that decided the real
   draw.
