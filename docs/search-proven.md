# Proven results and root selection beyond one mean Q (draft, 2026-12-18)

User, 12-18: "탐색 간략화를 하던 뭘 하던 루프를 탐색 안에서 찾아야해 이걸 못찾으면 더 어려운 콤보는 절대 못찾아 / 탐색에서
한개의 q만 보고 결정하는게 문제일지도 모른다는 생각이 드네 반대로 무콤이 확정되어서 q가 1이면 뭘해도 이기니까 상대가 내 무콤
치우려 할때까지 아무렇게나 한다는 얘기 아닌가?"

Status: design and offline measurement only. Nothing in the decision path changes. The 12-07 decision stands: no rule-732
shortcut and no loop detection. The search may only use terminal states it reaches by itself. No deck or card rules.

## Summary

| Question | Measured | Answer |
| --- | --- | --- |
| Does the search reach a terminal state on the combo positions? | 69 Yawgmoth positions (loop-find, e12-gen1, 1x): today's cut, a won simulation in 3 of 42 searches; no cap, 6 of 40 | Rarely. A proven-result rule has almost nothing to act on there |
| Would "proven win first" change the root pick? | combo: loop arm picked 12 → 13 (today's cut), 23 → 24 (no cap); random: section 3.3 | One position in 42 on the combo set |
| Does Q ≈ 1 make the play careless? | 52,525 searched rows of gen1b self-play | Not visible in self-play: from the first root value ≥ .99 the game is won 99.7% of the time, median 1 turn later. The choice among near-equal arms falls back on the prior |
| Does a distribution rule (lower bound, win share) help? | same positions | No: the lower bound picks the loop arm less often (12 → 11) |

So the root rule is not what holds the combo back. **The walk does not reach the end of the loop.** One lap is 30-40
decisions by the coordinator's count (branch-cost-1218 measured 7.6 requests of the agent per lap, median 7, over
598 laps of real games), the mean tree depth is 3.3, and the cap plays one request. Until a simulation reaches the opponent at 0 life,
no root rule can see that the loop wins. The proven-result machinery below is cheap and still worth having where the end
is reached, but the gain is small; the depth question belongs to loop-find, the stop net and the budget allocator.

## 1. What "proven" can mean with hidden information

In IS-MCTS every simulation draws a deal (the other seat's hand and both libraries; common deals per halving round). A
classic MCTS-solver marks a node won when one of its own moves is won (max node) or every reply of the other seat is won
(min node). With deals the other seat's replies depend on its hidden hand, so "every reply" is never fully seen.

| Level | Definition | What it shows | Cost |
| --- | --- | --- | --- |
| A. per deal | In this simulation the game ended in a win | Nothing beyond this deal | free (value exactly 1 from `value()` with `isGameOver`) |
| B. sampled | Every simulation of an arm (n ≥ k, distinct deals) ended in a win | A statistical claim: held cards in unseen deals may answer | free |
| C. public | B, and on every walk the other seat was never asked anything but a lone pass | Stronger, still statistical: its candidates come from the dealt hand | a flag per walk |
| D. proof | C, with the other seat's candidates checked against every card it could hold (its whole unseen pool, as the lazy-hand "deck-wide legal" check) at each of its decisions on the line | A proof for that line, for any hand | a legal-action check per opponent decision on a won line; needs the lazy-hand ledger |

Only D is risk free. A to C may rank arms (below); they must never stop the search early, mark the value target, or be
propagated through a node of the other seat.

## 2. Lexicographic root order (search only)

Proposed order at the final pick, behind a measurement switch, default off:
1. arms proven won (level C or D) first;
2. among them, the fewest decisions from the root to the win (like mate distance in chess engines);
3. otherwise the current Gumbel pick.

This is a rank inside one search. It is **not** a training target: the value target stays 1 for every win, as the user
decided on 12-18 (no "the sooner the better" discount in value learning). The policy target (completed-Q / visit ratio)
is unchanged too: two proven wins both have Q = 1, so the target does not prefer the shorter one. Only the move played
changes. Whether to also put the distance into the policy target is a separate user decision and is not proposed here.

The same order works at a tree node of the root seat (max node). At the other seat's node only level D may call the node
won.

## 3. Measurements

### 3.1 Q saturation (gen1b self-play shards, every third shard: 667 shards, 52,525 searched rows, draws left out)

| Root value | Rows | Won | Turns to the end (median) | Arm Q spread (median) | Top two within .001 | Picked the prior's top |
| --- | --- | --- | --- | --- | --- | --- |
| .80-.95 | 8,451 | 82.1% | 6 | .0504 | 8% | 74% |
| .95-.99 | 4,539 | 94.3% | 4 | .0148 | 18% | 72% |
| .99-.999 | 2,368 | 99.5% | 2 | .0028 | 51% | 67% |
| ≥ .999 | 1,825 | 100% | 0 | .0002 | 84% | 65% |

From the first time a seat's root value reached the threshold (per game and seat):

| Threshold | Games | Won | Turns to the end: median / 90% / max | Root value fell below .8 later |
| --- | --- | --- | --- | --- |
| .95 | 336 | 95.2% | 4 / 10 / 40 | 24% |
| .99 | 306 | 99.7% | 1 / 5 / 18 | 8% |
| .999 | 250 | 100% | 0 / 2 / 5 | 4% |

- Near 1 the arms tie (84% within .001 at ≥ .999) and the pick follows the prior. In self-play this costs nothing visible:
  the games end within a turn or two.
- Self-play is a weak test of "plays carelessly until the opponent breaks it": the opponent is the same network. Against
  an opponent that removes the combo (Azorius's answers) it may differ; only 14 Azorius games reached .99 here.
- The number to watch is lower: from .95 the root value later fell below .8 in 24% of games, and 4.5% were lost.

### 3.2 Terminal states and root rules on the combo positions (loop-find 12-18, 69 roots, 40-42 done per setting)

| Setting | Searches | A won simulation | Loop arm picked: mean / proven first / win share / lower bound |
| --- | --- | --- | --- |
| today's cut (C) | 42 | 3 | 12 / 13 / 12 / 11 |
| today's cut, seed 2 (C2) | 42 | 3 | 12 / 13 / 12 / 11 |
| no cap (B) | 40 | 6 | 23 / 24 / 23 / 21 |
| no cap, seed 2 (B2) | 40 | 6 | 19 / 20 / 19 / 17 |

"mean" emulates the pick from the recorded simulations (mean value among arms with at least half the top visits), a
stand-in for the Gumbel pick; read the columns against each other.

### 3.3 Random positions

The loop-find random set (200 roots of the gen1 promotion games; loop-find kept 198), e12-gen1, 1x, one seed:

| Setting | Simulations | Ended in a win / loss | Searches with a won simulation | With an arm won in every simulation (2+) | Pick differs from mean: proven first / win share / lower bound |
| --- | --- | --- | --- | --- | --- |
| today's cut (C) | 7,848 | 3.5% / 0.5% | 6 | 2 | 1 / 1 / 6 |
| full playout (F) | 7,848 | 12.4% / 0.8% | 14 | 13 | 8 / 0 / 3 |

The 8 changes under full playout are the Q ~ 1 case the user asked about: the mean pick has Q 1.000 (pass in 3 of them, or
a longer line), and another arm won in every one of its simulations in fewer decisions (median 1.8 against 2.8-4.0). But
those proven arms have 3-6 simulations each, so they are level B on few deals; the mean pick is also won in practice in
most of them. With today's cut such positions barely show (1 change): the cut ends simulations before the game does.

## 4. Cost

Per simulation one flag (the value came from a finished game) and one count (decisions to the end); per arm two counters.
That is a few operations against about 60 ms per simulation. Level D needs a legal-action check of the other seat's whole
unseen pool at each of its decisions on a won line; it runs only on lines already won, so it is rare.

## 6. Carrying the tree between decisions (12-18 addition)

Coordinator, 12-18 (user "가잣"): design a Gumbel-compatible way for the next decision to inherit the subtree of the move
played, measure what consecutive decisions recompute, and add a prototype switch with no default change.

### 6.1 What exists

The premise "tree reuse is off under Gumbel" holds only for the old `treeReuse` (UCB1). Since 12-06 Gumbel has its own
carry-over, `SubtreeCarry` (`-Dmagicdosa.search.carry`, **on by default**, docs/search.md "Subtree carry-over"). It is
the first design the coordinator sketched: the inherited visits enter the root's statistics and the top-k score,
sequential halving runs again but splits only the fresh simulations (fresh = budget - inherited). It starts afresh
when public information changed (user rule 12-06), the other seat acted off the tree, the node is not in the tree, the
root is a multi-pick, or a shadow recovery came. The loop-find runs set `carry=false` because they search single roots.

### 6.2 Measured (shards, no new games)

gen1b self-play, every third shard (56,002 searches):

| Deck | Carried | Inherited / budget when carried (median) | No fresh simulation | Budget saved |
| --- | --- | --- | --- | --- |
| Azorius | 45% | .46 | 5% | 18.1% |
| Izzet | 50% | .46 | 4% | 22.1% |
| Rakdos | 46% | .46 | 4% | 18.9% |
| Yawgmoth | 48% | .46 | 6% | 18.8% |
| all | 47% | .46 | 5% | 19.2% |

Starts afresh, all searches: no previous 15.8%, public info 20.4%, not in tree 8.2%, multi pick 5.8%, opponent action
2.3%, fingerprint 0.02%.

The combo turns (gen1a games of the 69 combo positions, from each position to the end of its turn, 304 searches): carried
66%, budget saved 28.3%; afresh because of public info 12.8%, not in tree 12.2%, multi pick 4.3%, no previous 3.3%.

So consecutive decisions already reuse about half of what they could; what is still thrown away is mainly (a) trees
dropped because something was drawn or revealed, and (b) states the previous tree never reached.

### 6.3 Design options

| Option | What changes | Risk | Needs |
| --- | --- | --- | --- |
| A. keep own draws | After the seat's own draw, carry the nodes whose key matches the new root. The key holds the drawn card, so only simulations whose deal drew that card match: they are consistent with what happened | Low: the matched simulations saw the same card; the other seat's hand is still a sample, as in any carry | **User decision**: relaxes the 12-06 rule "공개정보가 변동되었거나 ... 없애버리고" for own draws |
| B. prior only | On any restart, use the dropped subtree's per-arm Q only as the starting Q of unvisited arms (completed-Q), not as visits; halving schedule fully fresh | Low for the budget; the Q may come from deals that are now impossible | User decision (same rule) |
| C. proven lines | Carry only arms proven won (section 1): the line is replayed and checked first; any other statistics follow today's rule | Level C: a hidden answer can break it; level D: none | Section 1 machinery; acts only where the end is reached (rare today) |
| D. deeper reach | Fewer "not in tree": more budget along the played line (the budget allocator, stop net) | none for correctness | the allocator work |

A combined with C is the version that fits the loop: Yawgmoth draws a card on each activation, so a draw is the usual
public-information change inside the loop, and a proven line survives one's own draw (an extra card only adds options).

### 6.4 Prototype switch

`-Dmagicdosa.search.carryLost` (default off, measurement only, commit af111872): on a restart for public information it
counts how many searches were own-draw-only and the root visits the previous tree held for the new root
("carry lost: ..."). It reads the tree and changes nothing. It runs in live games only (the carry lives in the shadow
bridge), so it needs a game run; the next step is a small run with it on (no default change), then option A behind its
own switch if the counts are worth it.

## 7. After the loop-find diagnosis (metrics/loop-find-1218/REPORT.md, 12-18)

What it changes here:
- The loop runs mostly in the playout, not in the tree: the Familiar returns in 5-10% of loop-arm simulations inside
  the tree, 51% (today's cut) / 75% (no cap) with the playout; the opponent reaches 0 in 7% / 11%. Those wins already
  enter the mean as value 1. A rule that only re-ranks arms by "every simulation won" (sections 2, 3.2) cannot use them:
  no arm is won in every deal.
- What could use them is a **solver backup at the seat's own tree nodes**: today a node's value is the mean over all its
  children, so a loop arm is pulled down by the simulations that sacrificed the wrong creature (Viscera Seer, Carrion
  Feeder: about 240 exits in C). A won child at a node of the root seat, in the same deal, means that node is won in that
  deal. Backing up "won in this deal" instead of the mean needs per-deal statistics, which common deals give at the root
  only (the i-th simulation of every arm shares a deal). This is the one proven-result variant worth building first;
  it is a search change, not a training target.
- The gap to beat is small: loop Q - pass Q median +.0002 to +.0015, seed SD .009-.012, one lap worth +.014 to +.019,
  below the root floor qFloor .05. Changing qFloor alone would be tuned to one deck (coordinator's concern), so it is
  not proposed on its own.
- Tree depth median 3 decisions against 3-4 real choices per lap: without carry the next decision cannot continue a lap
  the previous one read. The carry is on (section 6), but a draw by Yawgmoth's ability restarts it (option A).

### 7.1 How any change here is judged (three sets together)

Every candidate (solver backup, carry option A, floor changes, root rules) is judged on the same three sets with the same
settings, no deck-specific parameter, two seeds each:

| Set | Measure | Better means | Must not |
| --- | --- | --- | --- |
| puzzles (claude/puzzle-bench-1218) | share solved (the known winning line picked) | higher by more than the seed spread | - |
| combo 69 (loop-find) | loop arm picked; opponent at 0 reached in simulations | higher, both seeds | - |
| random 198 (loop-find set) | pick agreement with a 16x reference; value loss against a 16x referee (as for the stop net) | - | worse than the non-inferiority margin (loss +.002 or agreement -2 points) |
| all | CPU per decision | - | above +10% at equal budget, else compare at equal time |

A change that helps combo 69 but not the puzzles is read as fitted to Yawgmoth and dropped. Defaults change only with the
user's approval and, after that, the usual non-inferiority games.

## 5. Proposal

- Build the switch for levels A-C and the lexicographic root order (measurement only, default off) once the loop search
  reaches the end; today it changes one combo position in 42.
- Put the effort into reaching terminal states: the loop-find diagnosis, the stop net (depth), the budget allocator
  (breadth and repetition).
- For Q saturation, test against an opponent that answers the combo before changing anything.
