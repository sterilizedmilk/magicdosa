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

To be filled: 200 roots of the gen1 promotion games, today's cut and full playout, e12-gen1, 1x.

## 4. Cost

Per simulation one flag (the value came from a finished game) and one count (decisions to the end); per arm two counters.
That is a few operations against about 60 ms per simulation. Level D needs a legal-action check of the other seat's whole
unseen pool at each of its decisions on a won line; it runs only on lines already won, so it is rare.

## 5. Proposal

- Build the switch for levels A-C and the lexicographic root order (measurement only, default off) once the loop search
  reaches the end; today it changes one combo position in 42.
- Put the effort into reaching terminal states: the loop-find diagnosis, the stop net (depth), the budget allocator
  (breadth and repetition).
- For Q saturation, test against an opponent that answers the combo before changing anything.
