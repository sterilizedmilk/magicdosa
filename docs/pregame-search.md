# Search at the mulligan (2026-12-07 user decision, protocol 42)

User: "멀리건 탐색은 만들자 매직 실력의 절반은 멀리건이라고 생각해, 개인적으로 2턴 시뮬돌릴 가치가 있어".
Switch `-Dmagicdosa.pregame.search=true`, default off until verified. The runner forwards `magicdosa.pregame.*` to
agent-core. It needs the search policy and a leaf model. Code: `ForgeSearchGame.pregameRoot` / `pregameStart`, the
recording in `ShadowSearchBridge.pregameRecord`, and the wiring in `ShadowGame` and `PregameValue.applies`.

## What is searched

- **The root:** the seat's MULLIGAN request (keep or mulligan) is a search root without an anchor
  (`ForgeSearchGame.rootWithoutAnchor`). The budget is a simulation count, as for every search:
  `--budget-per-candidate` × 2 arms.
- **One simulation:**
  1. Copy the shadow at the mulligan (no phase state yet).
  2. Deal what the seat cannot see, as for any search: the other seat's hand and library together, and the seat's own
     library order.
  3. Ask the seat keep or mulligan through its controller in the copy. That request is the root, so the tree chooses the arm.
  4. A mulligan is the London mulligan as Forge takes it: the hand goes into the library, the library is shuffled, 7 are
     drawn, and as many cards as mulligans taken go on the bottom. Forge's own `AbstractMulligan.mulligan` is not called
     because it pauses 100 ms.
  5. Ask the next MULLIGAN in the same way. Inside the tree it is a tree node with a uniform prior. Outside the tree the
     hand is kept, because the policy head has never learned MULLIGAN.
  6. Finish Forge's game start as `ShadowGame.pregame` does: opening-hand actions, the NewGame triggers, the starting
     player, the first turn.
  7. Play on with the tree. Every tree exit is played on by the turn playout (the policy head), not valued at once, so each
     simulation sees the land drops that happen or don't. Play stops at the end of the seat's own turn 2
     (`-Dmagicdosa.pregame.searchTurns`, default 2). The value network values the next turn's boundary request for the
     seat (the same boundary header as the normal horizon).
- **The other seat** keeps the hand it was dealt in the copy. Its own mulligans are not played out.
- **Bottom cards** are chosen by the value head, in the copy and in the real game alike: the best of every combination
  (`PregameValue`). They are not searched, for these reasons:
  - 7, 21 and 35 combinations would be as many arms, too many for a budget of 12 per candidate.
  - The choice is among cards the seat sees, where a static value is a reasonable judge.
  - It is the smaller decision. Keep or mulligan is what the user's "2턴 시뮬" is about.
- **PLAY_OR_DRAW** stays with the value head too, as do the bottom cards of the real game after a mulligan (the search
  switch turns `PregameValue` on for those). `-Dmagicdosa.pregame.valueNetwork` alone keeps the value-only module for
  comparison.
- **The root prior is uniform**, whatever `magicdosa.search.prior` says (`ForgeSearchGame.rootPriors`), because the policy
  head has never been trained on MULLIGAN. Further MULLIGAN tree nodes get no prior either.

## Records (protocol 42)

- The steps carry the search's visits and candidate statistics like any searched decision.
- They are recorded with `SearchHorizon.SEARCH_HORIZON_PREGAME` and `Prior.PRIOR_UNIFORM`.
- Python: `shards.policy_target_rows` takes MULLIGAN rows that have visits as ExIt policy targets (`NOT_SEARCH_POLICY`).
  The value network's pregame rows have no visits and stay out, as before.
- No shard column changes. Imitation (Forge AI teacher) still leaves MULLIGAN out of the policy (`NOT_PLAY_POLICY`).

## Planned option: the mulligan arm from a table (not built)

User note (2026-12-07): "충분히 똑똑해지면 멀리건 평균 기대값을 따로 뽑는 것도 괜찮을지도".

The mulligan's value does not depend on the hand thrown away. It depends only on:
- the deck,
- the matchup,
- play or draw,
- the mulligans taken.

So a per-generation table (the mean over many dealt hands) could give it, and only the keep arm would need simulations.
`ForgeSearchGame.MulliganArmValue` is the hook. Today the default `SIMULATED` simulates the arm. A table lookup can replace
it (`ForgeSearchGame.MULLIGAN_ARM`) without touching the keep arm's search: the root's mulligan arm then returns the
table's value at once.

Status (2026-12-07, user):
- "다만 멀리건 탐색 말고 킵 했을 경우 진행하는 1~2턴은 남기자": the mulligan arm is not searched, while the keep arm's
  turn-2 simulation stays.
- "장기적으로는 평균표지만 지금은 일단 멀리건 개선은 여기까지 하는걸로": the table is the chosen long-term way to value
  the mulligan arm, but nothing more is built on mulligans for now. `magicdosa.pregame.search` stays off and the network
  decides mulligans.
- "평균표는 나중에 만들거니까 적어둬 매치업 별로 만들어야해 / 사이드 보드 때문에 좀 어렵겠는걸": the table will be built
  later, **one per matchup** (our deck, the opponent's deck, play or draw, the mulligans taken, per generation).

Open problem, to settle when the table is built: sideboarding. In games 2 and 3 of a Bo3, both decks change with the
sideboard plan, so the matchup key is no longer just the two deck names. Candidate keys:
- game 1 (main decks) vs games 2–3 per sideboard plan;
- the actual 60-card lists, as a hash, computed lazily and cached when a new list first appears;
- a key over the cards swapped in and out.

Each choice trades table count and build cost against how well the mean fits the deck actually being played.

## Verification (2026-12-07, `E:/magicdosa-runs/metrics/pregame-search-1207/README.md`)

- **Tests:** `runner` `PregameSearchTest` plays a real match with a land-light deck and a stand-in value network.
  - Every MULLIGAN is searched and recorded with horizon PREGAME, a uniform prior and visits.
  - Landless 7-card hands are mulliganed.
  - The shadow follows every decision with 0 recoveries.
- **Fixed hands, gen0 leaf model:** 7-card, no-mulligan hands from the gen0 holdout, replayed with SearchReplay:

  | Hand | Budget | Search mulligans | Value-only module |
  | --- | --- | ---: | ---: |
  | 0 lands | 12/candidate | 51% | 26% |
  | 1 land | 12/candidate | 28% | 13% |
  | 2-3 lands | 12/candidate | 26-45% | 5-10% |
  | 0 lands | 48/candidate | 59% | 26% |
  | 3 lands | 48/candidate | 30% | 10% |

  At 12 per candidate the search mulligans land-light hands about twice as often as the module, but also throws good
  hands. At 4× the budget the gap narrows. The likely biases:
  - the mulligan arm's bottom cards are the value head's best of every combination, while the keep arm has no such max;
  - the gen0 networks' view of the second-turn boundary.

  The switch stays off.
- **Cost under the perf lock:** 2.9 s mean per MULLIGAN decision at 12 per candidate (median 2.6 s), 7.0 s at 48.
