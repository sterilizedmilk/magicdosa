# Behaviour metrics (monitoring)

User directive 2026-11-28 (①–⑤), 2026-11-30 (⑥–⑧, mana waste), 2026-12-05 (⑨), 2026-12-08 (⑩–⑬, per deck) and 2026-12-14 (⑭). **Observation only: these numbers never feed a
training signal, reward, target or network input.** They watch how the agent plays across generations. The code and
these definitions are the one source: `agent-core/src/test/java/magicdosa/agent/tools/BehaviorMetrics.java`,
`ManaWaste.java`, `DeckMetrics.java` (⑪–⑬) and `FetchColour.java` (⑭) (tests: `BehaviorMetricsTest`, `ManaWasteTest`,
`FetchColourTest`).
`-Dmagicdosa.deckMetricsCases=true` prints each counted ⑪ turn and ⑫ cast to stderr, to look them up in the logs;
`-Dmagicdosa.fetchColourCases=true` prints each judged ⑭ fetch.

```powershell
mvn -pl agent-core exec:exec "-Djvm.args=-Xmx1g" "-Dexec.mainClass=magicdosa.agent.tools.BehaviorMetrics" "-Dexec.args=--label <run> --out <absolute table.md> [--cases <absolute burns.md> --top 10] <absolute log dir>..."
```

`--cases` writes the largest mana burns (⑥) per seat mode: game, seat, decision, turn, step, mana lost, the sources
that made it, the cast candidates plus potential casts offered at that decision, and the hand it showed.

`--cards DIR` names Forge's `res/cardsfolder` (default: relative to the working directory, which is `forge/forge-gui`
under exec). It reads only logs and card scripts as text, so no Forge game is started.

## Definitions

Each metric is counted per agent seat and game, then grouped by matchup (own deck vs opponent deck) and seat mode. Every
judgement uses only what the deciding seat knew from its own request: the public state plus its own hand. Privileged
records are never read.

- **Seat mode:** `value-greedy` if the seat searched and every searched step was the one-step value-greedy policy
  (league mode `value-greedy`: not Gumbel, a budget equal to the step's candidate count, so one simulation per
  candidate; told apart since 2026-11-30, before which it counted as `search`); else `search` if any of the seat's
  decision steps ran search; else `network` if a step's prior was the
  learned policy head (the network alone); else `random` if the steps were decided without search on the uniform
  prior (the random policy); else `delegated`. The log header does not name the policy, so the mode comes from the
  steps (`Method.prior`). Before 2026-11-28 a random seat was counted as `network`.
- **① Confirmed kill not closed:** this covers the seat's turns in which an attack declaration got the kill checker's
  KILL verdict (`DecisionResponse.kill_check = 2`, on public information). The metric is the share of those turns in
  which the seat did not win that same turn. `approx N` counts the turns whose verdict was approximate
  (`kill_check_approximate`). This needs protocol 17. Older logs (protocol 15 and 16) show `n/a`. The offline kill-verify
  replay (`-Dmagicdosa.killVerify`) needs a live shadow game for each decision, so it is not used here.
- **② Free damage missed:** this covers the seat's attack declarations (DECLARE_ATTACKERS requests) that had at least
  one attack candidate (the engine's legal attacks) while the opponent controlled no untapped creature on the
  battlefield. The metric is the share in which the seat declared no attacker. Creature types come from token
  characteristics, or else from the Forge card script of the card's oracle id. Face-down objects and cards of unknown
  type count as possible blockers. Effects such as "can't block" and creature lands that are not yet animated are not
  modelled. Since 2026-12-13 declarations in a lost or crack-back position are counted apart and printed after the
  share as `lost or crack-back k/n`. Lost means the seat's search root value was at most 0.05. Crack-back means the
  opponent's creatures on the battlefield had at least the seat's life in power. Holding back there is not free damage
  missed (humanlike-1213: 6 of the Izzet baseline's 16).
- **③ Land not played:** this covers the seat's own turns in which a PRIORITY request offered a land play (so a land
  was in hand and no land had been played yet). The metric is the share in which the seat played no land that turn.
  The game's last turn is left out, because it did not end. Since 2026-12-13 a turn counts only if a land's front face
  was offered and not every such land was used from the hand by an ability of its own that turn (channel, cycling).
  A modal double-faced spell whose back face is a land (Sink into Stupor) is not a land drop to miss, and neither is
  Otawara channelled (humanlike-1213: 15 of the Azorius baseline's 45).
- **④ Pass share:** this covers PRIORITY requests with a real alternative, meaning at least one candidate other than
  pass and mana abilities. The metric is the share answered with pass.
- **⑤ Game length:** the mean of `GameOver.turns` (both seats' turns counted).
- **⑤ Turns from value ≥ 0.9 to end:** for games in which the seat's value reached 0.9, the mean number of turns from
  the first such decision to the game's end, with the game count and the win rate of those games. The value is the
  search root value for search steps, or the value head (`Diagnostics.value`) for network-alone steps when it is
  logged (it is not logged in gate-1 logs, so network rows show `-` there).
  - Which value: for search steps ⑤ reads `SearchRun.root_value` from the log, the visit-weighted mean reward of the
    root after the search. It does not read `SearchRun.root_estimate`, the leaf network's value of the root position
    before the search. The shard column `search_root_value` holds the latter, despite its name (`ShardWriter`), and
    the completed-Q value target uses it too. The two can differ a lot: q005 `fqyawgmoth-5-g1` D24 had root_value
    0.551 and root_estimate 0.939. On gen1's Yawgmoth games against Forge AI (q005, 67 games), ⑤ counts 40 games
    reaching 0.9, of which 25% were won. By the network's estimate, 37 games reached 0.9 and 11 were won.
  - How well the network's estimate predicts results, per matchup (ECE, and games reaching 0.9 with their wins), is
    the value calibration in the league's progress.md (`python -m magicdosa.value_calibration`, audit-1214 L6).

- **⑥ Mana burned:** mana that sat in the seat's pool and vanished when a step ended, unused. Persisting mana never
  counts. The cell prints the mean per game turn (both seats' turns, the number the alarm reads), then the mean per
  game and per game by colour (W U B R G C). The adapter logs the step-end clear as a `ManaSpent` (it has a
  `ManaPoolEmptied` event but does not emit it in practice), so a `ManaSpent` of the seat counts as burned when the
  event before it (mana events skipped) is a priority pass and the event after it is in a later step or turn. In 100
  checked logs (protocols 15–19) every `ManaSpent` fell either in that pattern (the burns) or right after a cast,
  activation, tap or payment in the same step. A `ManaPoolEmptied`, should one appear, burns what the tracked pool held.
  Only the seat's own stream is read. The case list (`--cases`) records each burn with the seat's last decision before
  it and the mana's sources.
- **⑥ breakdown (`--harm FILE`, 2026-11-30 follow-up, not in the table and not alarmed):** per seat mode.
  - *Burn rate:* burned mana ÷ mana produced, where produced is every `ManaAdded` into the seat's pool. It normalises for
    how many lands the seat has.
  - *By lands / by turn:* per game turn, the seat's lands on the battlefield at that turn's start snapshot (0–1, 2–3,
    4–5, 6+), with produced, burned and harmful mana per turn and the burn rate; and burned mana by turn number.
  - *Harmful:* a burn is harmful when the seat's last decision before the loss offered a castable spell (a cast
    candidate, or a potential cast payable with its untapped sources) and the seat cast no spell later that turn.
    *Strict* counts only a cast candidate, meaning a spell payable from the pool that still held the lost mana.
    Otherwise the burn is harmless: nothing was castable, or the turn went on to a cast.
  - *Search view:* the decisions earlier in the same turn and step that chose a mana ability of a source of the lost
    mana. At each, Q(chosen) − Q(pass) and the root visits come from `candidate_stats` (protocol 17+). The report gives
    the gap quantiles, the share within 0.01 / 0.02 / 0.05, the share below 0 and the visit split, for harmful and
    harmless burns.
- **⑦ Colour screw:** this covers the seat's PRIORITY requests whose response recorded `available_mana` (protocol 25).
  The metric is the share in which some spell in the seat's hand was not a cast candidate though the timing allowed it
  (an instant or flash spell, or any spell in the seat's own main phase with an empty stack), its mana value was at most
  `available_mana.total`, and its coloured pips failed Hall's condition against the 31 colour-set amounts. Mana costs
  come from the Forge card scripts (`ManaCost:`, X = 0). Hybrid, Phyrexian, snow and `{C}` costs and colourless costs
  are not judged. Older logs show `n/a (protocol < 25)`. Alternative and additional costs are not modelled.
- **⑧ Mana left:** this covers the seat's own turns in which some request offered a castable spell (a cast candidate,
  or a potential cast: castable once mana is made from its sources). The turn's end state is the seat's next
  turn-start snapshot (the opponent's turn, taken before its untap step, so the seat's lands are as they ended). Turns
  with untapped lands then split into (a) an instant-speed spell (instant, or a flash card) in hand and the seat cast a
  spell during the opponent's turn that followed (a legitimate hold); (b) one in hand but nothing cast then; (c) no
  instant-speed spell in hand. The cell prints (b)+(c) as a share of the counted turns (the number the alarm reads),
  then each part, the turn count and the mean untapped lands per counted turn. Any land counts (a fetch land too), and
  the cast in the opponent's turn need not be the held spell. The game's last turn is left out.

- **⑨ Library search found nothing (2026-12-05, search noise):** this covers the seat's CHOOSE_CARDS requests that
  search its own library (the engine prompt names "from your library": a fetch land, a tutor) with at least one card
  offered and a minimum of 0. The metric is the share answered with no card.
- **⑩ Last win condition pitched (2026-12-08):** user: "카히라가 소진된 상태에서 마지막 solitude를 피치스펠로 쓰면
  실수겠네?". Each deck may have a win-condition list (`BehaviorMetrics.WIN_CONDITIONS`, keyed by the deck name the
  log header carries, e.g. "Azorius Control (Kaheera)"): Azorius Control wins only with Solitude and Kaheera, the
  Orphanguard (or by the opponent decking). Decks without a list show `n/a (no win-condition list)`. A *pitch* is a
  PRIORITY answer of the seat that casts a win-condition card by an alternative cost (`SpellKey.cast_method` set:
  Solitude's evoke, "exile a white card from your hand"; a hard cast is not a pitch). It is a *last* pitch when no
  other win condition remains available to the seat at that request: no other copy in hand, on the battlefield or in
  its library, and no companion in the command zone. The library holds the seat's current deck
  (`MatchPlayer.current_deck`, its own 60, which it knows) plus its companions (copies seen in its command zone during
  the game, since a companion put into hand can be shuffled into the library by Day's Undoing) minus the copies it
  owns in every other zone (hand, battlefield, graveyard, exile, stack, command); privileged records are not read.
  The cell prints last pitches as a share of pitches, then, when there are any, the outcome of the game after each:
  won, lost by decking, lost otherwise, draw. Approximations: a copy the seat owns whose identity it cannot see is
  not subtracted (none seen in practice); other ways to win (Teferi, Narset, opponent decking) are not win
  conditions here; whether the pitch stopped lethal damage that turn is omitted (it needs the kill checker on the
  opponent's attack, not logged for the pitching seat). First numbers (2026-12-08, existing logs):
  `league-gen1-bench-deck-AzoriousControl-net-argmax` (network alone vs Forge AI, Azorius mirror, 82 games) 0.0%
  (0/93) and `rejudge-gen1-deck-AzoriousControl-search` (search, 27 games) 0.0% (0/29); the closest case was one
  evoke with exactly one other Solitude left in the library. Observation only, no alarm.

- **⑪ Combo assembled, not finished (Yawgmoth only, 2026-12-08; widened the same day to any outlet):** the Samwise
  loop, from the cards' oracle text. Samwise Gamgee: "Whenever another nontoken creature you control enters, create a
  Food token." Cauldron Familiar: "When Cauldron Familiar enters, each opponent loses 1 life and you gain 1 life.
  Sacrifice a Food: Return Cauldron Familiar from your graveyard to the battlefield." With a sacrifice outlet, one Food
  starts a loop that needs no mana: sacrifice the Familiar to the outlet, sacrifice a Food to return it (the opponent
  loses 1, the seat gains 1), and its return makes Samwise create a new Food. Outlets (`DeckMetrics.FREE_OUTLETS`):
  Goblin Bombardment ("Sacrifice a creature: ... deals 1 damage to any target", so 2 per iteration), Viscera Seer
  ("Sacrifice a creature: Scry 1"), Carrion Feeder ("Sacrifice a creature: Put a +1/+1 counter"), and Yawgmoth, Thran
  Physician ("Pay 1 life, Sacrifice another creature: ...") at 2 life or more (the drain gives the life back). The
  first version required Goblin Bombardment and missed the drain-only loop Forge AI wins with (coordinator, 81
  re-judge games: 23 Forge AI wins by 10–19 drains in a turn with Viscera Seer, Carrion Feeder or Yawgmoth).
  *Assembled* at one of the seat's PRIORITY requests: it controls Samwise Gamgee and an outlet on the battlefield, owns
  a Cauldron Familiar on the battlefield or in its graveyard, and controls a Food (token name or subtype); also any
  turn in which the seat returned the Familiar twice or more (it sacrificed it again after a return, so the loop ran).
  The metric covers those turns and is the share in which the seat did not win that same turn; *with Bombardment*
  counts the assembled turns seen with Bombardment among the outlets. Then: *started* turns (a Familiar return, its
  graveyard ability, activated by the seat that turn) with the mean returns per started turn and how many had 5 or
  more (`LONG_LOOP`), how many started turns did not end in a win that turn (*stopped*), and the most returns in one
  turn. *Tutor chances*: turns with a PRIORITY request where exactly one creature piece was missing (Samwise, or the
  Familiar neither on the battlefield nor in the graveyard), an outlet and the other creature were there, the missing
  one was still in the library (current deck minus the copies seen elsewhere) and the seat held Chord of Calling or
  controlled Birthing Ritual; *piece fetched* when the missing piece was on the seat's battlefield at a later request
  that turn or the next. Mana for Chord and Ritual's mana-value limit are not checked (a chance is an upper bound).
  Opponent interaction (removal in response, graveyard hate) is not modelled. Measurement only: no combo shortcut and
  no loop detection in play (12-07 decision).

  `DeckMetrics` has its own `main` (same classpath as `BehaviorMetrics`, run from `forge/forge-gui`) that prints ⑪ for
  every Yawgmoth seat, agent or engine, with the turns by Familiar returns (1, 2–4, 5–9, 10+). An engine seat has no
  decision records: its pieces are read from every recorded decision's view of the public zones and its returns from
  the lowest viewer's public events; the opponent often gets no recorded decision during the loop (only-pass priority
  is not recorded), so the 2-returns rule finds most of its loop turns, and *with Bombardment* undercounts there.
  Reference only, never compared with the agent's rows as a metric.
- **⑫ Blood Moon self-harm (Rakdos Midrange only, 2026-12-08):** a PRIORITY answer of the seat that casts Blood Moon
  ("Nonbasic lands are Mountains"). It is self-harm when a nonland card in the seat's hand (Street Wraith left out:
  it is cycled for life, not cast) needs more {B} pips than the basic Swamps the seat controls (tapped or not): after
  the Moon its nonbasic lands (Blood Crypt, Blackcleave Cliffs, fetches) make no black. Pips are plain `B` in the
  Forge mana cost (hybrid and Phyrexian not counted). The cell is the share of Blood Moon casts, then the outcome of
  the game after each self-harm cast (won, lost, draw).
- **⑬ Life paid when low (Rakdos Midrange only, 2026-12-08):** life the seat lost by its own cards' costs or effects
  — Thoughtseize, Street Wraith cycling, fetch lands, shock lands entering untapped (`DeckMetrics.LIFE_PAYMENT`) —
  when its life before the loss was at most 8 (`DeckMetrics.LOW_LIFE`). Each loss of life in the seat's own stream
  goes to the latest cause before it: a spell cast or an ability activated or triggered (its card), a land played, or
  damage dealt to the seat (never a payment). A shock land fetched by a fetch land is counted under the fetch land.
  The cell prints the payments and the life paid at low life, the games with any, and the share of those games the
  seat lost by damage (`GameOver` reason life). The rows are per matchup, so per opponent deck. The 11-30 self-harm
  study (`metrics/self-burn-life-1130.md`, `SelfTarget.java`) counted targets, not life payments; no code was shared.

- **⑭ Fetch colour miss (2026-12-14, user: "페치 색 지표 추가해"):** the lazy-hand study found the search fetching a
  Mountain over Steam Vents or Thundering Falls while holding blue spells with no blue source. This covers the seat's
  CHOOSE_CARDS requests that search its own library (prompt "from your library", as ⑨) and offer at least two lands
  that make different colours, answered with a land. A land's colours are its basic land types plus the `Produced$`
  values of its `A:AB$ Mana` script lines ("Any" is all five). A colour is *needed* when it is a plain pip (`W U B R G`;
  hybrid and Phyrexian not counted) of a nonland card in the seat's hand and no permanent the seat controls makes it
  (tapped or not: tapped ones untap). The fetch is a *miss* when another offered land makes more of the needed colours
  than the chosen one (so with two colours needed and only single-colour lands offered, nothing is a miss). The cell
  prints misses / judged fetches, then games with a miss / games with a judged fetch, then *⑦ turns after a miss*: the
  seat's ⑦ colour-screw turns (turns with a screwed PRIORITY decision) that came after its first miss in that game, as
  a share of all its ⑦ turns (protocol 25+, else `-`). No exclusion for a shock land's life cost (the fetched land
  enters tapped or the seat pays 2; both are play choices left to learning). Observation only: the user decided no
  hand rule for fetching (12-13, "let learning fix mistakes"); this tracks the mistake per generation. `--sides` splits
  it by HeadToHead side like every column.

First numbers (2026-12-08, existing logs, read only; `E:/magicdosa-runs/checks/last-wincon-1208/`):

| run | seat mode, games | ⑪ | ⑫ | ⑬ |
| --- | --- | --- | --- | --- |
| league-gen1-bench-deck-Yawgmoth-net-argmax (vs Forge AI, Yawgmoth mirror) | network, 67 | first version (Bombardment only): 100.0% (13/13); started 4 turns (1.8 returns/turn), stopped 4; tutor chances 39, fetched 1 | n/a | n/a |
| league-gen1-bench-deck-RakdosMidrange-net-argmax (vs Forge AI, Rakdos mirror) | network, 79 | n/a | 0.0% (0/1) | 14 payments (21 life) in 13 games; lost by damage 92.3% (12/13) |
| rakdos-init-1205 A (Gumbel 1x vs Forge AI, Rakdos mirror; crashed chunks left out) | search, 250 | n/a | 30.8% (4/13); won 1, lost 3 | 91 payments (141 life) in 70 games; lost by damage 47.1% (33/70) |
| rakdos-init-1205 B (network alone vs Forge AI) | network, 252 | n/a | 18.2% (2/11); lost 2 | 147 payments (253 life) in 103 games; lost by damage 77.7% (80/103) |

⑪ with any outlet (2026-12-08, `E:/magicdosa-runs/checks/combo-drain-1208/`), both seats (engine = Forge AI,
reference):

| run | seat, games (wins) | ⑪ | turns with 1 / 2–4 / 5–9 / 10+ returns |
| --- | --- | --- | --- |
| rejudge-gen1-deck-Yawgmoth-search (Gumbel 1x vs Forge AI, mirror) | agent, 81 (23) | 89.7% (35/39), Bombardment 5; started 31 (1.9 returns/turn, 0 with >= 5), stopped 29; most 3; tutor chances 76, fetched 14 | 75 / 23 / 0 / 0 |
| same | engine, 81 (58) | 54.8% (34/62); started 60 (6.0 returns/turn, 24 with >= 5), stopped 32; most 27 | 92 / 28 / 6 / 18 |
| league-gen1-bench-deck-Yawgmoth-net-argmax (network alone vs Forge AI) | agent, 67 (1) | 100.0% (31/31), Bombardment 13; started 10 (2.2 returns/turn, 0 with >= 5), stopped 10; most 4; tutor chances 69, fetched 6 | 19 / 6 / 0 / 0 |
| same | engine, 67 (66) | 55.0% (22/40); started 35 (4.4 returns/turn, 10 with >= 5), stopped 20; most 20 | 65 / 20 / 6 / 4 |

Shares print as `percent (count/denominator)`, and `-` means the denominator is 0.

## Alarms

`league.py` reads the `all` row of each benchmark cell's mode. ①–③ alarm when worse by 10 points, ④ when it moves 10
points either way (`behaviour_worse`, `behaviour_either`). ⑥, ⑦ and ⑧ alarm when worse (higher) than the champion's
same cell by 10% of the champion's value or more, a rise from 0 included (`behaviour_worse_ratio`, 2026-11-30).
⑨–⑭ are reported in each cell's `behaviour` (bench-summary reads every column's leading number), not alarmed.

## Trend by generation

Phase-3 baseline for ⑥–⑧ (computed 2026-11-30 from existing logs only): the last three rows. Report, cases and
validation: `E:/magicdosa-runs/metrics/mana-waste-baseline-1130.md`. No network-alone seat exists in those logs;
the gate's one-step value-greedy side is the closest to it and has its own row.

Protocol-30 rows (2026-12-02, mana payment A′): the last four. Since protocol 30 mana abilities are no longer
PRIORITY candidates, so ④'s denominator is almost every priority request with a castable alternative (59.8% → 98.7% of
them); ④ values from protocol 29 or earlier use another denominator and are not comparable with these. The search
rows are small check runs (±3 points on ④; pooled 71.3%, 4295/6025). Report: `E:/magicdosa-runs/metrics/mana-payment-a-prime-1201.md`.

One row for each run and seat mode, over all matchups. ⑨–⑭ are not in this table (they came later; the
per-run tables carry them). The per-matchup tables are in `E:/magicdosa-runs/metrics/<run>.md`.

| run (generation, date) | mode | games | win % | ① kill not closed | ② free damage missed | ③ land not played | ④ pass share | ⑤ mean turns | ⑤ turns from value ≥ 0.9 to end (games, won %) | ⑥ mana burned / turn | ⑦ colour screw | ⑧ mana left (b)+(c) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| gate1-search-vs-net (gen2-c, 2026-11-28, protocol 15, Izzet mirror, 1× search vs network alone) | search | 388 | 92.0 | n/a (protocol < 17) | 25.1% (678/2701) | 48.4% (1695/3504) | 58.2% (12938/22223) | 25.7 | 13.2 (358, 98%) | not run | n/a | not run |
| gate1-search-vs-net (same games) | network | 388 | 8.0 | n/a (protocol < 17) | 2.9% (4/136) | 84.6% (3736/4415) | 89.8% (26279/29278) | 25.7 | - | not run | n/a | not run |
| gate1-gumbel-vs-greedy (phase-3 gate 1, gen3-d leaf, protocol 19, Izzet mirror, Gumbel 1× vs value-greedy) | search | 478 | 73.4 | 10.7% (29/272) (approx 1) | 20.9% (352/1683) | 33.9% (967/2850) | 51.3% (10091/19660) | 17.5 | 8.2 (359, 91%) | 0.275 (4.82/game; U 1.74 R 3.07) | n/a (protocol < 25) | 29.9% (b 12.7%, c 17.3%, a 2.7% of 3313 turns; 0.48 lands) |
| gate1-gumbel-vs-greedy (phase-3 gate 1, gen3-d leaf, protocol 19, Izzet mirror, Gumbel 1× vs value-greedy) | value-greedy | 478 | 26.6 | 52.3% (103/197) | 26.0% (336/1294) | 31.8% (877/2761) | 39.1% (5733/14680) | 17.5 | 10.4 (197, 59%) | 0.285 (4.99/game; U 2.43 R 2.56) | n/a (protocol < 25) | 33.0% (b 14.2%, c 18.9%, a 2.6% of 3438 turns; 0.60 lands) |
| gen2-c self-play b0021-b0040 (1016 logs, 5 without game over, protocol 15-16, UCB1 search both seats) | search | 2022 | 50.0 | n/a (protocol < 17) | 20.0% (1244/6225) | 41.6% (5660/13615) | 55.0% (45750/83173) | 19.6 | 10.0 (1165, 82%) | 0.302 (5.91/game; U 2.93 R 2.98) | n/a (protocol < 25) | 34.0% (b 19.3%, c 14.8%, a 3.0% of 15984 turns; 0.66 lands) |
| gen3-d self-play b0041 (48 logs, protocol 17, UCB1 search both seats) | search | 96 | 50.0 | 17.1% (7/41) (approx 1) | 17.0% (45/264) | 28.9% (151/522) | 48.6% (1777/3653) | 16.9 | 8.3 (48, 88%) | 0.292 (4.95/game; U 2.06 R 2.89) | n/a (protocol < 25) | 29.6% (b 13.3%, c 16.3%, a 2.3% of 649 turns; 0.46 lands) |
| imitation-gen0-10k-ap (fb1ff3b, 2026-12-02, protocol 30, Izzet mirror, Forge AI both seats) | delegated | 20232 | 50.0 | - | 2.5% (1283/50356) | 0.0% (0/76528) | 82.4% (1221075/1481538) | 10.4 | - | 0.000 (0.00/game) | - | 30.6% (b 21.7%, c 8.9%, a 13.0% of 99378 turns; 0.90 lands) |
| check 548ea3d (2026-12-01, protocol 30, Izzet mirror, Gumbel 1× both seats, no leaf model, shadow on) | search | 46 | 50.0 | 0.0% (0/20) | 4.3% (4/94) | 1.2% (2/169) | 72.3% (1875/2592) | 9.8 | 0.8 (23, 96%) | 0.082 (0.80/game; U 0.43 R 0.37) | 1.4% (36/2619) | 21.1% (b 9.8%, c 11.3%, a 7.4% of 204 turns; 0.41 lands) |
| check 89e966a (2026-12-02, protocol 30, same settings) | search | 46 | 50.0 | 0.0% (0/18) | 6.4% (7/109) | 0.0% (0/165) | 72.1% (1833/2542) | 9.6 | 1.6 (22, 91%) | 0.059 (0.57/game; U 0.30 R 0.26) | 3.1% (80/2577) | 21.2% (b 5.9%, c 15.3%, a 6.9% of 203 turns; 0.46 lands) |
| check fb1ff3b (2026-12-02, protocol 30, same settings) | search | 18 | 50.0 | 0.0% (0/7) | 2.4% (1/42) | 0.0% (0/73) | 65.9% (587/891) | 9.7 | 0.0 (7, 100%) | 0.086 (0.83/game; U 0.44 R 0.39) | 3.2% (29/910) | 21.1% (b 7.9%, c 13.2%, a 6.6% of 76 turns; 0.50 lands) |
