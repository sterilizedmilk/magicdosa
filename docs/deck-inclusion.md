# Deck inclusion probabilities (expected copies) of the opponent's 60 (2026-12-18)

User 12-18: if the opponent will surely keep a card in, it is 1.0 copies in the 60; if it will probably side it out,
say 0.3; while sideboarding is unknown (as now), every card of the 75 is in with probability 60/75. And search should
not fix one 60 either.

## Before

- **Shadow:** in games 2 and 3 `BeliefSampler.drawSixty` draws the opponent's 60 once at the game start (every copy
  seen kept, the rest uniform from the 75) and keeps it. A card the record shows later that the sample left out comes in
  from the sideboard for a sampled card (`ShadowIdentity`, `sixtyChanges`).
- **Search:** every determinization copies the shadow (or the anchor) and deals the unseen cards anew, but only within
  that one 60. Per card name the inclusion in a search was 1.0 or 0, the same in every simulation of the game.
- **Encoder:** `HandPrior` (encoder 12, 12-13 decision) already reads games 2 and 3 on the full 75: the hidden hand
  drawn uniformly from the unseen cards of the 75, the same marginals as a uniform 60/75. So the network and the search
  disagreed about the opponent's deck.

## Inclusion probability (expected copies)

`magicdosa.agent.search.DeckInclusion` holds the opponent's 60 as inclusion probabilities, per card name the
expected copies in the 60 (0 to the copies owned):

- A copy the observation has shown in this game (battlefield, graveyard, exile, stack, known in the hand, placed by the
  record) is in for certain: 1.0 per copy.
- The unseen copies share the remaining places (60 minus the shown copies). Without a source they are all equally
  likely: `(60 − shown) / (75 − shown)` per copy, exactly the encoder's 75-card assumption.
- `DeckInclusion.Source` (per-name expected copies for a seat's 75, summing to 60) is the hook for a sideboarding
  model (docs/sideboard-learning.md, `SideboardModel`). Not connected (`DeckInclusion.SOURCE = null`). With a source,
  each unseen copy of a name gets `(e − shown) / unseen` (clamped to 0..1) and all are scaled together until they fill
  the remaining places (`DeckInclusion.fill`; a copy at 1 stays at 1; if the positive values cannot fill the places, the
  zero-valued copies share the rest).

## Search: a fresh 60 per deal

`-Dmagicdosa.search.deckResample=true` (default false). Games 2 and 3, the other seat only (game 1 and the root seat
unchanged):

1. The copy keeps the sideboards (`GameCopier.withSideboards(true)`, otherwise skipped when nothing reaches them).
2. In `ForgeSearchGame.deal`, after the cards the record shows since the anchor are taken from the sideboard (as
   before), `redrawSixty` collects the candidates: the unseen cards of the copy's 60 (the dealt pool: the other seat's
   hidden hand and library) and its sideboard cards. Cards the record places stay in the 60 and are not candidates:
   played, fetched or seen in a library since the anchor, seen in the hand now, seen by the root seat. A sideboard card
   that is in the game in the shadow now is no candidate either.
3. Exactly as many candidates as the pool has free places are drawn by systematic sampling over a random order of the
   candidates (each copy's inclusion probability kept exactly, the size exact). A sideboard card drawn in trades places
   with a pool card drawn out; the deal then puts the pool into the hand and library slots as before.
4. The 60 stays exactly 60 and the sideboard keeps its size (trades are one for one). Copies of a name never exceed the
   copies owned (every candidate is a real card of the 75). A companion in the command zone is not in the sideboard and
   is not a candidate.
5. Common deals: the draw uses the deal's random stream, so the arms of a halving round that share a deal seed share
   the 60 as well.

Counts in the search counts: `deal: deck redraw` (deals redrawn) and `deal: deck redraw, sideboard cards drawn in`
(trades); `problem: deck redraw drew …` if the in and out counts ever differ (never expected).

## Tests

- `DeckInclusionTest`: every redraw keeps exactly the free places, sideboard cards come in (a sideboard card in
  >99% of redraws with 15 of 60 candidates), uniform marginals 45/60 per copy over 20,000 draws, shown copies certain
  and expected copies summing to 60, a source's zero name never drawn and the size exact, `fill` clamping, the same seed
  drawing the same 60 (common deals).
- Real game states: the replay measurement below runs with `-Dmagicdosa.search.checkRootObservation=true`, which
  compares every search copy's root observation with the real request; a redraw that moved a shown card or changed a
  zone count would show there.

## Encoder (review only, not changed)

The encoder's `HandPrior` and the search now agree for the uniform case: the hand prior's expected copies in hand,
`h · r / M` (r unseen copies of the name in the 75, M unseen cards of the 75), equals the hand marginal of a uniform
60/75 redraw. Nothing needs to change while the source is uniform.

When a sideboarding model gives per-name values, the encoder should read the same `DeckInclusion.expected` values:
expected copies in hand `h · (e − shown) / (60 − shown total)` instead of `h · r / M`, and the "remaining" column
`e − shown` instead of `r`. That changes input values the model was trained on, so it needs an encoder version bump
(13 → 14; vocab and model structure unchanged, protocol unchanged) and retraining or a compatibility decision like
the encoder 12 shards (12-14). Not done: implementation waits for approval.

## Measurement (12-18, existing logs only, non-timed)

`scripts/deck-inclusion/replay-onoff.sh` re-searches every recorded seat-0 root of eight gen1b self-play logs
(games 2 and 3; each of the four decks in seat 0, varied opponents) with `SearchReplay -Dfollow=true`, the gen1b
search settings (Gumbel, policy prior, qFloor 0.05, playout cap 1 with cutQuiet, budget 12 per candidate) and the
gen1 leaf model, three times: redraw off, redraw on (same seeds), and off with another seed
(`-Dmagicdosa.search.seedSalt=1`) as the noise baseline. `compare_onoff.py` compares the answers.
Output: `E:/magicdosa-runs/metrics/deck-inclusion-1218/` (`r1/`, `r1-compare.txt`).

| | roots | answers differ from off |
| --- | --- | --- |
| redraw on, same seeds | 597 | 40 (6.7%) |
| off, other seed (noise) | 597 | 44 (7.4%) |

- **Root choices:** the redraw changes no more answers than a different seed does. At this budget (12 per
  candidate) the search's own deal noise covers the difference between one fixed 60 and a fresh 60 per deal; no
  detectable change in root selection.
- **Redraws:** 13,747 deals redrawn, 158,570 sideboard cards drawn in (11.5 per deal: about 15 sideboard
  candidates against about 40 free places, each in with probability about 0.73, as uniform 60/75 says).
  `problem: deck redraw …` 0.
- **Root observation check:** every search copy compared with the real request: 0 differences caused by the redraw.
  One log (se12-gen1b-165-g2, turn 20) has 84 differences in all three runs (off, on, other seed), so they come
  from elsewhere: an adventure effect's ability and duration in the copies (`effects#1.ability` real
  `keyword adventure`, copy unset; duration indefinite vs until end of turn). A copier follow-up, not this change.
- **Cost:** `search.copy` (copy + deal) 13.84 → 15.16 ms per determinization (+1.3 ms, +9.5%; the copy now keeps the
  sideboards and redraws), `search.simulation` 72.3 → 69.2 ms (no change beyond noise). About +1.5% of copy plus
  simulation. The machine was shared with other runs (two processors per JVM, not under the timing lock), so these
  are relative numbers only.
- Runs lost to a full C: drive (12-18 ~20:35, leaked `onnxruntime-java*` temp folders) or a native out-of-memory
  were rerun; the failed logs are kept in `r1-failed/`.

## Not done

- Connecting `SideboardModel` (or any per-name source): interface only.
- The encoder using the same probabilities (above): needs encoder 14 and approval.
- The shadow's own sample (`BeliefSampler.drawSixty`) is unchanged: the shadow still tracks one 60 and swaps a shown
  card in (`sixtyChanges`); only search deals redraw.
