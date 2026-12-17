# Stop net (2026-12-17, default off)

"Looking further" is three different things, judged apart. They are never added into one score.

| Question | What it costs | Who judges it | Answer it is trained or measured on |
| --- | --- | --- | --- |
| **Depth**: where in the line is the position valued? | requests of the turn playout | the stop net (`model/StopNet`, `search/StopFeatures`) | value at the end of the turn − value here, of the same simulation |
| **Breadth**: how many moves are compared, at the root and inside the line? | simulations on moves not tried yet | not built | does the best move lie outside the moves tried? |
| **Repetition**: over how many deals is the same move averaged? | simulations on moves tried before | not built | would more deals of the same moves change the choice? |

The stop net only answers the depth question. Its inputs, its answers and its threshold hold nothing about the number of
candidates or of deals, so a breadth or repetition rule can be added without training it again.

## After a root round (not built)

The decision after a halving round is a choice of three, not a yes or no: `END` the search, `WIDEN` (bring in moves that
were not compared), or `REPEAT` (more deals for the moves left). Each has its own estimate of what it would change; `END`
is the answer when neither is worth its cost.

Depth alone does not find the combo (search-measure, 12-17, 36 Yawgmoth positions, choices that continue the loop):

| Setting | Mean depth | Loop continued |
| --- | --- | --- |
| 1x | 3.0 | 7 |
| 4x | 5.0 | 10 |
| 16x | 8.1 | 18 |
| depth setting | 10.3 | 6 |

The deepest setting finds the fewest, and 4x and 16x add breadth and repetition as well as depth. So the stop net is for
land drops and the quality and cost of the valuation, not for the combo, and the choice after a round must not count a
deeper line as a reason to end. Before building it, the traced combo positions have to say which of the two is missing:

- breadth inside the line: the loop's next step is offered at a tree node and never tried;
- repetition: it is tried, and its value's spread over deals is wider than its lead.

`WIDEN` therefore has to reach moves inside the line as well as root moves.

## Switches

- `-Dmagicdosa.search.stopNet=<onnx>`: the net. Empty (default): nothing changes.
- `-Dmagicdosa.search.stopNetThreshold`: a simulation is valued where the predicted change is below it (default: the file's).
- `-Dmagicdosa.search.stopNetMaxRequests`: request guard (200), counted apart from the net's own stops.
- It needs the policy turn playout without a request cap; agent-core refuses to start otherwise.
- It reads only its own 54 inputs. The play network's summary of the state was tried as 128 more (12-17) and did not help
  (held-out AUC .771 without, .762 with), so the play model file is unchanged.

Recorded in `SearchRun` (protocol 55): the model and its hash, threshold, guard, and how many playouts ended at the net's
word, at the guard and by themselves. Counts by kind of position are under `stop net:` in the search statistics.

## Measuring

`shadow/StopProbe` searches recorded roots. A traced variant writes one `T` row per playout request (depth) and one `P` row
per simulation with its tree path (move, number of moves offered and node at every step), from which breadth and
repetition are read. For a position whose choice is wrong, the three are reported side by side:

- depth: the choice with every simulation valued at the end of the turn against the choice with it valued where it stopped;
- breadth: root moves and moves inside the line that were offered but never tried, and whether the reference move or its
  next step is one of them;
- repetition: the spread of each move's value over deals, and the choice with other deal seeds.

A position can lack more than one of them.

## First results (2026-12-17, model e12-gen1, 1x, 12 per candidate)

Net `stop30`: 54 inputs, five members trained on 300 gen1b self-play games (1,894 random positions), answers "change to
the end of the turn" with the stack written into them (a stack is a change of at least .30); threshold .040 (half of
the quiet requests of the validation folds). Data and scripts: `metrics/stop-net-1217` of the run folder.

- **Never stops with a stack (first criterion), by the net alone.** 0 of 19,165 stack requests in 184 unseen matches;
  smallest prediction there .21 against the threshold .04. In live searches: 0 of about 40,000 stack requests asked,
  no guard stops. A net trained on the change alone stops at 23 to 39% of stack requests and fails.
- The play network's state as more inputs did not help (held-out AUC .762 against .771).

Live searches (CPU against today's cap 1 with the quiet cut):

| Positions | today | net 25% | net 50% | net 75% | full playout |
| --- | --- | --- | --- | --- | --- |
| random 200, CPU | 1.00 | 1.32 | 1.14 | 1.02 | 1.62 |
| combo 85, CPU | 1.00 | 1.08 | 1.05 | 0.96 | 1.74 |
| missed land 55, CPU | 1.00 | 1.18 | 1.14 | 1.02 | 1.28 |
| missed land 55, land played | 3 | 18 | 14 | 11 | 19 |
| combo 85, loop continued | 25 | 27 | 24 | 25 | 29 |

On the random positions the loss depends on the referee: against 16x with full playouts the net at 25% loses .0035
(today .0083, full .0032); against 16x with today's cut today loses least (.0030, net 25% .0051). Each referee favours
its own valuation, so strength needs equal-time games. Depth does not continue the combo (see above).
