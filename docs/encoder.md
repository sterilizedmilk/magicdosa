# Encoder and training shards

Implementation notes for agent-core's observation encoder (encoder version 7) and its Arrow shards, following
"관측 인코더 텐서 구성안" (https://claude.ai/artifact/WPT2PSq7RihqH7K3egDptU, E1-E7, decided 2026-11-06). The encoder is
only in agent-core; Python reads the shards and batches them without computing features.

## Pieces

| Where | Role |
| --- | --- |
| `agent-core/.../encoder/Vocab` | Vocabulary (E1): `vocab.tsv` in agent-core's resources, `kind<TAB>value`, indices in file order per kind from 3; 0 padding, 1 hidden card, 2 not in the vocabulary (counted). `#version` header = vocabulary version, separate from the encoder version (3 since 2026-11-10: ward and the adventure rule key from the 2026-11-08 run, the Eldrazi Scion token ability from the 2026-11-10 run; 4 since 2026-11-29: `keyword:`, `counter:` and `type:` strings for every Forge keyword, counter kind and type word, for encoder 7's attributes; 5 since 2026-11-30: `keyword:` strings for Forge's internal keywords too, i.e. every name the card scripts can give (`adapter/.../KeywordNames`: a non-enum keyword is named by its text before the first colon, e.g. `chapter`, `etbcounter`, `etbreplacement`, `mayeffectfromopeninghand`, rule sentences; taken from every script's `K:` lines and keyword-granting parameters; `KeywordVocabTest` fails on any such name, or any keyword of the decks' cards, missing from the vocabulary; 6 since 2026-11-30: the names Forge 2.0.17 (pin bb13cb2) adds, `keyword:prismatic` and 21 creature type words; 7 since 2026-12-01: the four-deck lineup's cards (Yawgmoth, Rakdos Midrange), their ability keys, tokens and strings, from the decks and the logs of AllPairings 16x5 random (`E:/magicdosa-runs/deck-intro-1201/ap-random`) and test-runner's `checks/deck-decisions-1201`, appended: earlier indices unchanged, but the embedding tables grow, so a vocabulary 6 model or shard is refused by the version check; 8 since 2026-12-14 (user "사이드 능력키 다 넣어", random sideboarding): the four 75s' keys `VocabCoverage` and the random-sideboarding coverage run's logs found missing (Ob Nixilis's casualty, the Devil token's ability, Voice of Victory's mobilize, Murktide's and Moonshadow's etbcounter, keyword statics; with encoder 13 the protection keys with what they are from, `k:protection:black` / `red`, and the `keyword:protection:<from>` strings; the first, unmerged vocabulary 8 had `k:protection:` where `black` is now, so the coverage runs' shards of 12-14 are not training data), appended; shards of vocabulary 7 still read (`versions.COMPATIBLE_VOCABS`), and a vocabulary 7 model is widened with `magicdosa.widen --vocab`: each new row copies its table's "not in the vocabulary" row 2, so the outputs stay bit-identical) |
| `agent-core/.../encoder/Encoder` | One decision request as tensors: global vector, tokens (players, objects, stack items, effects, the decision context), token attributes, relations, deck tokens, candidates |
| `agent-core/.../encoder/InputCoverage` (test sources) | Which request fields reach the encoder; run once per generation (section "Input coverage") |
| `agent-core/.../encoder/ShardWriter` | One Arrow IPC file per game (`<game_id>.arrow`), one row per decision step, written when GameOver arrives |
| `adapter/.../tools/VocabBuilder` | Builds or extends `vocab.tsv` (append-only) from the decks, the oracle table and game logs |
| `python/magicdosa/shards.py` | `read_shard` (version check), `make_batch` (padding and masks), `policy_rows` |

agent-core writes shards when started with `--shards <dir>` (the JVM needs `--add-opens=java.base/java.nio=ALL-UNNAMED`
for Arrow; the harnesses' spawned agent-core has it). Its summary line reports shards written, shard errors and
vocabulary misses.

## Tensors

- Every value is from the deciding seat's point of view; entity IDs are never inputs, only token positions.
- Feature names, in order, are in the shard metadata (`global_features`, `token_features`, `candidate_features`), so
  the widths travel with the data. The names are the constants `Encoder.GLOBAL`, `Encoder.TOKEN`, `Encoder.CANDIDATE`.
- Tokens: kind (1 player, 2 object, 3 stack item, 4 effect, 5 decision context, 6 potential cast), card index, key index (ability key
  of a stack item or effect; a spell's cast method; the maker's ability of a token without a Scryfall card), features.
  A spell on the stack is its stack item's token only; a spell being cast (its card on the stack, not a stack item
  yet) is the decision-context token.
- Attributes (encoder 7): a list of (token, vocabulary string, value) the network sums as string embeddings into the
  token: `keyword:<name>` (current keywords, 1 each), `type:<word>` (current types, 1 each), `counter:<kind>`
  (count/10, objects and players).
- E3: a library card whose identity the seat does not know is not a token. Known library cards are object tokens with
  their position (from top, from bottom, or the size of a bottom group). Deck tokens (card, count, group): my current
  60, my sideboard, the opponent's registered main and sideboard, the opponent's cards seen in earlier games, my
  remaining composition (my 60 minus my cards whose identity I see), and, in game 1 only, the opponent's remaining
  composition (its main minus its cards seen).
- Relations (E2): attached, attacks, blocks, targets, source of a stack item, affected by an effect; encoder 7 adds
  the context token's source and chosen targets, an effect's source and a delayed trigger's effect (kind "source").
- Candidates: kind (Candidate field number; 31 = done), references to tokens (-1 none), card / key / string indices,
  features (X, option index, mana ability, keep, play, pay life, pool mana colour and amount, done, card face, source
  count). A mana source candidate's pool columns are the mana it makes and `source_count` how many identical sources
  it stands for (encoder 7); a trigger-order candidate points at its source's token with the trigger's ability key
  (protocol 25 `Candidate.trigger_source`: the trigger is not on the stack yet).
- E7: optional fields have a "known" column (`power_known`, `can_attack_known`, `spells_cast_known`, `start_known`);
  hiding them for training is done in Python.
- Derived features: the combat summary (encoder 6), the available mana (encoder 7) and encoder 8's opponent mana and
  candidate outlooks, below. Not in this version
  (deferred 2026-11-29): event history (E4), granted abilities, choice constraints beyond min/max (required objects,
  pair limits), pool mana restrictions and persistence, designation kinds, belief, strategy labels, refusal counts;
  Forge AI evaluation values are out (design 관측·행동 "망 입력 목록").

## Encoder 14 (provisional, 2026-12-18; the bundle waits for the user's approval)

Branch `claude/encoder14-1218` (on `claude/scry-top-1218`). Protocol unchanged (53), model structure unchanged (6),
vocabulary unchanged (8). The tensors change: 21 candidate columns more.

### Item 1: pass detail

The request: user 12-18, "넘기기는 세분화할까 단 넘어가는건 의미가 완전 다른데", then "ㄱㄱ".

Background, from `metrics/loop-find-1218/REPORT.md` (e12-gen1, Yawgmoth combo positions):
- The policy prior of pass is .66–.68 on a full stack (resolving, part of the loop) and .64–.68 on an empty stack
  (the step ends, the loop stops).
- Without the playout cap, 88% of broken loops end on an empty-stack pass.

The pass candidate had no reference, card, key or column. Its only context was the global `pass_*` outcome. For the
non-active seat's first pass that outcome is "opponent priority" both on a stack and on an empty stack.

The engine's actions are unchanged. Encoder 14 describes what the pass does, from the observation alone, so any
engine that fills the observation gets the same input:

- **Stack not empty:** the top stack object resolves once everyone passes.
  - The pass candidate's reference is the top stack object's token (`cand_ref0`).
  - Its card is the spell's card, and its key is the spell's cast method or the ability's key (`cand_card`,
    `cand_key`, as a cast or an activation candidate gives them).
  - Columns: `e14_pass_stack`, `e14_pass_top_mine` (the controller is the deciding seat), the top's kind
    (`e14_pass_top_spell`, `e14_pass_top_triggered`, `e14_pass_top_activated`), and `e14_pass_stack_size` (/10, at
    most 2).
- **Empty stack:** the step ends once everyone passes.
  - `e14_pass_next_<step>` is a one-hot of the step that begins next (`Encoder.nextStep`): untap through cleanup.
  - `e14_pass_turn_ends` is set when the current step is the end step or cleanup.
- **Either way:** `e14_pass_opp_first` is set when the opponent gets priority before anything happens
  (`pass_outcome` OPPONENT_PRIORITY).

These go on the PRIORITY request's pass only. A "done" or "pass" in other decision types keeps its encoder-13 inputs.

**The next step** (`Encoder.nextStep`) is computed from the observation, engine-neutral:
- the turn order of CR 500;
- the first turn has no draw step (CR 103.8a, two players);
- declare attackers with no attack goes to end of combat (CR 508.8; Forge's `skipDamageSteps`);
- end of combat with `extra_combats_pending` > 0 goes to beginning of combat;
- cleanup goes to the next turn's untap step.

Approximations:
- Where an engine places an added combat (Forge `addExtraPhase`) can differ.
- A replacement that skips a step (CR 805.8 team skip, "skip your next combat phase") is not seen.
- A first strike damage step is named whether or not anything has first strike. Forge enters the step as well.

It is a rule computation, not a hand-made card classification.

**Why no protocol field:** everything it needs is in the observation already: the stack top first, the step, the
turn, the combat, `extra_combats_pending` and `pass_outcome`. An optional adapter-filled `PassCandidate.next_step` would
be exact for engine skips and extra phases. It can be added later if a measurement shows the approximation matters.

**Widening** (`python -m magicdosa.widen --features <FeatureNames json> --init <model-6 .pt> --out <.pt>`; the JSON
comes from `magicdosa.agent.tools.FeatureNames`):
- The 21 new columns start at zero weight and every other weight is copied, the auxiliary heads too
  (`test_column_widening_keeps_a_model6_net`).
- A widened net gives exactly the old outputs everywhere except on a pass with a non-empty stack. There the
  candidate now refers to the top object (reference, card and key embeddings), which the old net never saw on a pass.
- That change is the purpose of the item. Its size before training is not measured.
- Widened files, made with the commands above (`E:/magicdosa-runs/encoder14-1218/`):
  - `e12-gen1-e14.pt` / `.onnx`: the current generation, widened.
  - `aux-last-e14-m6.onnx`: the match-head test model (encoder-12 aux checkpoint, then `--vocab`, then `--features`).
  - `gen0-c305-e14-v8-m6.onnx`: the gen0 leaf test model (`scripts/perf/bench_leaf.py` on the encoder-14 sample shard).
  - `MatchHeadTest` and `LeafViewTest` default to these.

**Shards:**
- Encoder 12 and 13 shards are not read under encoder 14 (`versions.COMPATIBLE_ENCODERS = ()`). They lack the columns
  and the pass references.
- Training on gen1's encoder-13 data needs either re-encoding from the protocol logs (the original record), or an
  explicit decision to read them with the new columns at zero and the pass references unset. The second is an
  approximation of the same kind as encoder 12 under 13. **Open point for the user.**
- The test sample shard is the encoder-13 one with the new columns added at zero (metadata relabelled to 14).

Test: `EncoderTest.passDetail`. It covers MAIN1 → beginning of combat, the end step → cleanup with the turn ending,
declare attackers with no attack → end of combat, and the opponent's spell on top of a trigger (reference, card,
kind, size).

### Other candidates for the same bundle (list only, not built)

| Item | What | Where it is | Needs |
|---|---|---|---|
| Scry next draw (`docs/scry-top.md` step 2a) | candidate column "next draw is a land after this action" for a candidate that scries or surveils, from `ScryTop` | prototype on this branch, off | the candidates that scry and N from Forge's rules (`Scry`/`Surveil` effects); about 40 network evaluations (93 ms offline) per such decision; the keep chances come from the net itself (biased against a land on top, step 0) |
| Action history (belief gaps ★3) | last two turns: mana available vs spent, missed land drops, turns a hidden hand card stayed, attacks or blocks possible but not made | not built | protocol fields or event-log derivation in agent-core (entered-hand turn of hidden cards is not in the observation) |
| Outs (belief gaps ★4) | per card name, chance of at least one within k draws (k = 1, 2, 3) | library composition is in `DerivedFeatures.library` | encoder-only (deck tokens or globals); exact hypergeometric |
| Known to opponent (belief gaps 6) | flag on my cards the opponent has seen | events have it | protocol or agent-core flag |
| Play/draw choice as a signal (13) | global | not built | small |
| Superposed own card (`docs/search-lazy-draw.md`, route 2; user 12-18 "탐색중 공개된 카드는 중첩된 상태로") | an "undetermined card" hand token: a card the root seat drew inside the search and nothing has read yet, shown as its pool (library composition as for the next draw) instead of an identity | design only; lazy draws not built | training rows with own cards masked at random (a card drawn after the trained decision); only worth it if the loop-find measurement shows own in-tree draws cost depth |

Bundling these into one encoder version means one break in the training data. The rest of the bundle is for the
user to choose.

## Encoder 13 (protocol 49, 2026-12-14)

Same tensors as encoder 12; two inputs mean more (user 12-14 "그렇게해", after the random-sideboarding coverage run).

- **Castable under cast locks**: `e10_castable` (the opponent's known hand cards and its graveyard / exile ways) and
  the own potential casts are false while a static ability forbids the cast now. The check is Forge's own
  (`SpellAbility.checkRestrictions`: the `CantBeCast` / `CantBeActivated` statics), through `adapter.CastLocks`: Gaddock
  Teeg, Voice of Victory (on its controller's turn), High Noon's one spell a turn, Silence and Orim's Chant, and any
  other such static. Timing is still left out. Before, a known Supreme Verdict under Teeg read castable
  (`OpponentCastableScenarioTest.gaddockTeegMakesAKnownSupremeVerdictUncastable`). The engine's own candidates were
  already right (`SideboardLockScenarioTest`).
  Statics that only limit timing are not locks (user 12-14, option 가): Teferi, Time Raveler's "only any time they
  could cast a sorcery" (`OnlySorcerySpeed`) is skipped for spells, so an opponent's instant under Teferi stays
  castable in the other player's turn, as castable ignores timing. The first encoder 13 build used Forge's check as
  is and read it uncastable there; no encoder 13 model had trained, so the version stays 13 (`CastLocksTest`).
- **Protection from what**: Forge writes printed colour protection without a colon ("Protection from black"), so its
  key lost the colour (`k:protection:`). `CardKeys.keywordKey` keeps it (`k:protection:black`, `k:protection:red`;
  "from everything" and "from each color" the same way), and the encoder adds the attribute
  `keyword:protection:<from>` next to `keyword:protection` (Sanctifier en-Vec's black and red, Yawgmoth's Humans).
  No other keyword loses its parameter this way: every other one in the card scripts writes it after a colon
  (`Hexproof:Black`, `Landwalk:Swamp`, `Ward:PayLife<7>`).
- **Models**: encoder 12 models load as encoder 13 without retraining (same layout): the checkpoint's
  `encoder_version` is relabelled (`encoder_relabelled_from` 12) and the model re-exported. The start models
  `encoder13-start/start-noaux-e13-v8` and `gen1-widened-e13-v8` (widened from the vocabulary 7 checkpoints to the
  final vocabulary 8) and the leaves `perf/leaf/gen0-c305-e13-v8.onnx` and `g1k-off-e13-v8.onnx` give outputs equal to
  the encoder 12 / vocabulary 7 exports on 122 coverage shards (19,633 rows); exporting a relabelled checkpoint gives
  the same graph as relabelling the export. The sample shard's metadata says encoder 13 (data unchanged).
- **Encoder 12 shards** read for training (`versions.COMPATIBLE_ENCODERS = (12,)`, read only; user 12-14 "허용해"):
  their tensors are the same and differ only in the castable inputs under a static cast lock (an encoder 12 shard
  may say castable where a lock forbade the cast) and in lacking the `keyword:protection:<from>` attribute. Models,
  checkpoints and exports stay encoder 13 exactly.

## Encoder 12 (protocol 49, 2026-12-13)

User request 12-13 ("4번까지해버리자"), plan `metrics/encoder12-plan-1213.md` with the user's answers (Q1-Q5, Q11).
Rule facts only. New columns are named `e12_*`. Vocabulary 7 is unchanged; model 4 (item 3, placement B: the ONNX
input `deck_feat` and deck group 8).

- **Item 1, the match clock**: `MatchContext.clock` (`MatchClockState`: limit, used, this turn's charge, turn cap,
  extra turns, the turn the limit was passed in this game) on every request, as counted up to its `applied_seq`
  (`MatchClock.state`; docs/match-clock.md). Search copies take the root request's clock, frozen. Globals
  `e12_clock_known`, `e12_clock_used`, `e12_clock_turn_used`, `e12_clock_expired`, `e12_clock_turns_left`, and from
  the score with the clock: `e12_time_draw_value` (what a draw on time is worth to the viewer in this score),
  `e12_match_point_me` / `_opp`, `e12_last_game` (game 3, or the clock ran out in this game). Known 0 without a clock.
- **Item 2a, abilities removed or granted**: `GameObject.abilities_removed` (an effect removed some of the permanent's
  own abilities: `hasRemoveIntrinsic` or a layer-6 trait change that removes; Blood Moon) and `granted_by_ids` (the
  battlefield permanents whose static ability adds an ability, trigger, replacement or static to it now). Token
  columns `e12_abilities_removed`, `e12_granted` (/3) and a SOURCE relation from each granter.
- **Item 2b, choice bounds** (`CandidateOutlook.bound`, `agent.search.ChoiceBounds`): Forge asks X (CHOOSE_OPTION,
  choice kind "x") before the targets and the payment last, so an X candidate carries what that X can hit and a target
  candidate the X it needs and whether the payment can reach it. Prismatic Ending (colours by Hall's condition over the
  available sources, capped at X+1), March of Otherworldly Light, Chord of Calling, Mystical Dispute (cost with this
  target), Birthing Ritual (the sacrifice step comes after the look at the top seven: hits count the seen creatures).
  Candidate columns `e12_bound_known`, `e12_bound_need` (/5), `e12_bound_reachable`, `e12_cost_after_target` (/5),
  `e12_x_hits` (/10), `e12_x_hits_known`. The mana payment itself stays an intended delegation (`applyManaToCost`),
  which does not maximize colours.
- **Item 3, the opponent's hand prior** (`encoder.HandPrior`, observation only): per card name of the opponent's pool
  (main 60 in game 1, exact; main + sideboard 75 in games 2 and 3, approximate until belief; switch
  `-Dmagicdosa.encoder.handPool75Game1`) the copies not yet seen, the hypergeometric chance of at least one in the
  hidden hand and the expected count, whether it is payable now from `opponent_available_mana` (costs from the resource
  `card-costs.tsv`, built by `runner/forge` `tools.CardCostBuilder <decks> <out>`), land, sideboard only
  (`HandPrior.COLUMNS` = `Encoder.DECK`), plus the globals `e12_hand_known`, `e12_hand_hidden`, `e12_hand_pool`,
  `e12_hand_pool75`, `e12_hand_approx`. Placement B (user 12-13, "Bㄱㄱ 추정이 약하니깐"): one deck token per name in
  group 8 (`OPP_HAND_PRIOR`; card = the name, count = copies not yet seen), its columns in the new list `deck_feat`
  (zero for the other groups; shard metadata `deck_features`, `hand_pool_rule`). The network adds `deck_feat` through
  a bias-free linear, keeps group 8 out of the deck mean, and sums group 8 weighted by the expected copies in hand
  (/7) through `hand_mix` into the global slot: the expected opponent hand. Placement A (attended tokens) is to be
  revisited when belief sharpens the values; its leaf cost was not measured.
- **Widening (Q11)**: `python -m magicdosa.widen --init <model-3 .pt> --shard <encoder-12 shard> --out` loads an
  encoder-11 checkpoint into model 4 with every new input weight, `deck_feat` and `hand_mix`'s output layer at zero:
  the widened net computes the old outputs exactly (`tests/test_widen.py`). `scripts/perf/bench_leaf.py` does the
  same for the bench and test leaf (`gen0-c305-e12-v8.onnx`; vocabulary 8 re-exports with the same weights, `g1k-off-e12-v8.onnx` too; encoder 13: `-e13-v8`).
- **Item 4, training-only labels** (shard schema 17): `lbl_life_my_1` / `_opp_1` / `_my_2` / `_opp_2` (life /20 at the
  start of game turn +1 and +2; the last observed life when the game ended first, 0 for a loser on life; NaN unknown),
  `lbl_life_ended_1` / `_2`. The match result is derived in Python by match (`magicdosa.aux_labels`). Heads:
  `finetune --aux-life-weight` / `--aux-match-weight` (default 0, off until a with/without comparison); neither is in
  forward or the ONNX export. The opponent next-action label and opponent hand head are not implemented (held, 12-09).
- **Re-encoding** (`agent-core` test tool `tools.ImitationShards`): logs are converted per match so the clock of
  protocol 46-48 logs (ran, not observed) is rebuilt into each request (`MatchClockRebuild`; shard metadata `clock`:
  logged, rebuilt, none before protocol 46, gap when a game of the match is missing); `--clock check` compares the
  rebuilt clock with protocol 49 logs; `--source TAG` for self-play and bench logs. Items 2a and 2b come from the live
  game: old logs re-encode with them known 0 (exact only with the shadow replay path, Q10).

## Encoder 11 (protocol 36, 2026-12-04)

User decision 12-04 on the survey `metrics/encoder11-survey-1204.md` (every game state of the four decks' 111 cards
missing from the observation). Rule facts only, no judgements; the opponent side from public information only. New
columns are named `e11_*`. Shard tensors are unchanged (schema 9: the widths are in the shard metadata); vocabulary 7
and model 3 are unchanged (no new relation kind, no new string).

- **E0, chosen pairs (audit-data finding 5)**: `Encoder.step` takes the request's candidates chosen in earlier steps of
  the decision (before: their first references as tokens). Their first reference is flagged `selected` as before and,
  new, their second reference `e11_selected_partner`: a later DECLARE_BLOCKERS step sees which attackers already have a
  blocker, a later DECLARE_ATTACKERS step which player or planeswalker is already attacked. Shards (`ShardWriter`) and
  inference (`OnnxEvaluator`) build their rows through it, so both sides change together. No protocol field.
- **E1, plotted**: `GameObject.plotted` on a face-up exiled card (plot is a public action); token `e11_plotted` and
  `e11_plot_ready` (it entered exile on an earlier turn, so it may be cast now: `entered_turn` < turn). The shadow
  restores the flag after a rebuild from the record (`ShadowRecovery.plotted`); search copies keep it (`GameCopier`).
- **E2, the opponent's graveyard and exile**: `DerivedInputs.opponent_castable` also lists the opponent's face-up
  graveyard and exile cards with a way to cast or activate them there (`ForgeGameSession.zoneCasts`): flashback,
  escape, a "may cast from the graveyard" bestow, a plotted card (from a later turn; added without Forge's own sorcery
  timing check, as every castability list here ignores timing), an exiled card an effect lets it play, an adventurer
  on an adventure, and activated abilities that work from the graveyard (Cauldron Familiar). One entry per card, keyed
  by its first payable way (else its first way: `OpponentCastable.spell` / `ability`). Every cost part is judged
  (`ManaPayments.payableFromPublic`) on public resources: the opponent's battlefield, graveyard, exile and pool. Forge's
  cost adjustment is skipped when it could ask the opponent's controller (delve, convoke, improvise, assist, offering,
  emerge, a cost-changing static on the battlefield): those are approximate, as are affinity, X and cost parts on
  hidden cards (discard, reveal or exile from the hand). Lands get no entry. The same token columns as the hand cards
  (`e10_castable_*`) carry it.
- **E3, optional costs on the stack**: `StackItem.optional_costs` (`kicker`, `kicker_2`, `multikicker` per payment,
  `buyback`, `entwine`, `bargain`, `retrace`, `jump_start`, `gift`, `offering`, `teamwork`, `flash`, `generic`; Forge's
  paid `OptionalCost`s of the spell's root ability); token `e11_kicked` (kicker payments /3) and `e11_optional_costs`
  (/4). Orim's Chant's and Consult the Star Charts' kicker.
- **E4, can't be countered**: `StackItem.cant_be_countered`, Forge's own check (`Spell.isCounterableBy`: a "can't be
  countered" replacement, the card's own or Delighted Halfling's mana); token `e11_cant_be_countered`.
- **E5, extra combats and attacks this turn**: `GameGlobal.extra_combats_pending` (Forge's added phases that are a
  beginning of combat not yet begun: Fear of Missing Out), global `e11_extra_combats_known` and `e11_extra_combats`
  (/2); `GameObject.attacked_this_turn` on battlefield creatures (Forge's attack history), token `e11_attacked` and
  `e11_attacked_known`. Search copies do not keep either yet (copy gaps, reported to the copy-fidelity work).
- **E6, exiled until a host leaves**: `GameObject.exiled_until_leaves_id` on an exiled card that returns when a
  battlefield object leaves (Seam Rip): Forge keeps the cards on the host (`Card.getUntilLeavesBattlefield`), counted
  while the same object is still in exile. Token `e11_exiled_until` and a SOURCE relation from the card to its host.
  A rebuild from a turn-start snapshot and search copies do not restore the link yet (audit X1, copy gap).
- **E7, loyalty used**: `GameObject.loyalty_activated_this_turn` on battlefield planeswalkers (Forge's activations
  this turn); token `e11_loyalty_used` and `e11_loyalty_known`.
- **E8, library tops their owner looked at**: `PlayerState.library_top_known_to_owner`, both players, a public count:
  how many cards on top of the library its owner looked at by a scry or surveil since the last shuffle, still there.
  Kept from public events only (`SeatKnowledge.lookedTop`): a scry or surveil sets it from its counts (the kept
  cards plus the known cards below the looked-at ones), a card leaving the library or moved to its bottom takes one
  off, a card put into the library inside the known top cuts it there, a shuffle ends it. Not by card identity: a
  shadow's hidden cards are samples it reorders to follow the real game, which an identity count would not survive
  (`ShadowScenarioTest.kozileksCommandKeepsItsAnnouncedX` caught it). Restored from the snapshot after a rebuild and
  inherited by search copies. Token `e11_lib_top_known_set` and `e11_lib_top_known` (/5) on player tokens.
- **E9, the reach's defending life**: `DamageReach.defender_life` was set but never read. It is read now as each
  reach's margin over that life: global `e11_my_reach_margin_min`, `e11_my_reach_margin_max`,
  `e11_opp_reach_margin_min`, `e11_opp_reach_margin_max` ((total - life) / 20, clipped to [-1, 1]; positive is lethal).
  Read rather than dropped: the life is on the player token, but the reach is a global column, and the difference with
  the life the reach was computed against puts "how far from lethal" in one place (the lethal flags only say yes or no).
- **Older records**: a log written before protocol 36 has none of these fields. The shadow's fingerprint
  comparisons and the search's copy-root check leave them out on both sides for such a record
  (`Fingerprint.forRecord`); the live shadow takes the protocol from the engine's Hello, and SearchReplay and LiveReplay
  from the log header.

## Encoder 10 (protocol 32, 2026-12-02)

Directive 2026-12-02 "입력 계산값 추가: 인코더 10": values that follow from the rules and are hard for the network to
work out, no judgements (no combo detection, card roles, threat scores or Forge AI evaluations). New columns are
named `e10_*` so one ablation masks them all.

- **Potential casts judge every cost part (item 5)**: `potential_casts` (protocol 32) also lists the viewer's graveyard
  and exile cards it may cast from there (flashback, escape, Detective's Phoenix's bestow, any alternative cost
  `GameActionUtil.getAlternativeCosts` gives), and a cast counts when the zone allows it and every cost part is
  payable now (`ManaPayments.payableNow`: mana with the sources a payment may activate, sacrifice, exile from the
  graveyard, collect evidence without the card itself, discard). Before, only hand cards and their mana. Exact
  (timing still ignored). No new column: the object token's `potential_cast` flag and the potential-cast tokens.
- **Plumbing (items 2-4)**: `Observation.derived_inputs` (`DerivedInputs`), set by agent-core like the combat summary
  (`DerivedFeatures.inputs`, called from `CombatFeatures.attach` inside `IdCounters.keeping`), recorded on
  `DecisionResponse.derived_inputs` and restored by `asEncoded`; an engine that sets it is refused and `CanonicalKey`
  leaves it out.
- **Own library (item 3)**, `DerivedInputs.my_library`, global `e10_lib_known`, `e10_lib_cards`, `e10_lib_lands`,
  `e10_lib_nonlands` (/60), `e10_land_next`, `e10_next_known`: the library of the synchronised game holds the viewer's
  composition (deck minus its cards seen elsewhere; only the order is sampled); the cards whose place the viewer knows
  (`library_position`) are left out of the draw's odds, and a known top card decides it (0 or 1). Exact.
- **Opponent's known hand cards (item 4)**, `DerivedInputs.opponent_castable`, token `e10_castable_known`,
  `e10_castable`, `e10_castable_approx` on the opponent's hand objects with an identity: its printed mana cost (X at 0)
  against its public mana (untapped sources and pool, the payment check `ManaSources.payable`), timing ignored, as for
  potential casts; read without the opponent's controller (a shadow's opponent answers from the record). Approximate
  for delve, convoke, improvise, affinity, X and any cost-changing static on the battlefield. Lands get no entry.
- **Target outcomes (item 1)**, `CandidateOutlook.target` (`TargetOutcome`), candidate `e10_tgt_known`,
  `e10_tgt_removed` (dies or exiled), `e10_tgt_bounced` (to hand or library, kept apart from a death), `e10_tgt_damage` (/10), `e10_tgt_life` (a player's life change, /10), `e10_tgt_stopped`,
  `e10_tgt_approx`, on every TARGET candidate (object or player): the spell or ability the context names
  (`ForgeGameSession.abilityOf`: the card's spell, activated ability or trigger, with the modes being cast) applied to
  the candidate as it would resolve now (`TargetFeatures`): the parts of its chain that may target it, and parts acting
  on the parent's targets. DealDamage (after prevention: `ComputerUtilCombat.predictDamageTo`; removed at lethal damage
  or with deathtouch, not when indestructible; planeswalker loyalty), Destroy (stopped by indestructible), ChangeZone
  out of its zone (exile, bounce), Pump to toughness 0 or less, LoseLife and GainLife, Counter (stopped when it cannot
  be countered by it). Other effects: approximate, and not known when no part was recognised. Approximate also for X,
  divided damage, conditions, regeneration shields and several parts that may take the same target. Protection and
  hexproof make a target illegal, so it is no candidate (the engine gives the legal targets).
- **Damage reach this turn (item 2)**, `DerivedInputs.my_reach` and `opponent_reach` (`DamageReach`), global
  `e10_my_reach_*` and `e10_opp_reach_*` (known; combat least and most, burn, total least and most /20; lethal confirmed:
  least total >= life, the confirmed kill; lethal possible: most total >= life; approximate), `DamageReachFeatures`.
  Combat: KillCheck's least damage (the defender's best blocks) and most damage (no blocks) while that player's combat
  damage this turn is still ahead, else 0. Burn: the best set of spells and activated abilities
  that deal damage to the defending player or make it lose life (hand, for the opponent only the cards the viewer
  knows; graveyard casts by flashback and escape; the battlefield's activated abilities) whose mana costs fit together
  in the available mana (the costs combined, `ManaSources.payable`, every subset of at most 8 sources), each with its
  other costs payable; damage after prevention. Each noncreature spell of the set adds the prowess instances of the
  attackers the best blocks leave unblocked to the least total, of every attacker to the most (approximate). Timing ignored, as for potential casts. Approximate also for X (at 0), delve, convoke,
  improvise, affinity, other costs that compete with the mana, more than 8 sources (the 8 largest are combined), and
  KillCheck's own factors. Replaces Forge AI's `ComputerUtil.possibleNonCombatDamage` (`CombatSummary`
  `my_noncombat_damage` is reserved; the global columns `my_noncombat` and `my_lethal_with_noncombat` are gone).

## Encoder 9 (protocol 30, 2026-12-01)

Mana payment A′ (directive 2026-12-01 "마나 지불 A′ 구현"; `docs/mana-payment.md`). Mana-only abilities left the priority
candidates; a payment asks which kind of mana source pays next (MANA_PAYMENT with `ManaSourceCandidate`).

- **Payment context**: token column `paid_source` on the objects whose mana this payment has spent so far
  (`DecisionContext.paid_source_ids`). The context token already carried the spell or ability being paid for, the
  remaining cost (`cost_*`) and the colours spent (`paid_*`).
- **Payment candidates**: `rest_known`, `rest_w` .. `rest_g`, `rest_c`, `rest_generic`, `rest_other` (hybrid, Phyrexian,
  2/colour symbols), `rest_total` (the cost a step leaves, `Candidate.cost_after`, /10) on pool-mana, mana-source and
  pay-life candidates, and `life_cost` (the source's life, 2 for pay_life; /10). A mana-source candidate keeps its
  encoder-7 columns (source token, ability key, `pool_*` = the colour it adds, `source_count`).
- **Mana left after a cast** (`after_*`, protocol 28) is redefined: each entry at its best over the ways to pay the
  cost (the cast no longer fixes the payment), exact (`ManaFeatures.after`; `docs/mana-payment.md` point 5).
- **Widths**: token 128, candidate 42 (global unchanged). Vocabulary stays 6 (no new strings) and model version 3 (the
  ONNX inputs are the same tensors); an encoder-8 model is refused by the encoder version.

## Encoder 8 (protocol 28, 2026-11-30)

Directive 2026-11-30 "입력 추가" (user-approved items 1, 3, 4, 5; item 2, how long hidden cards have been in the
opponent's hand, was rejected: it belongs to belief, and a real hand can be shuffled).

- **Opponent's available mana** (`Observation.opponent_available_mana`, global `opp_mana_*`): `ManaFeatures` for the
  opponent seat, from public information only (its untapped sources on the battlefield and its pool), the same
  columns as the seat's own: known, total, approximate, the 31 colour sets. What it can still do at instant speed.
- **Combat pairings** (`DecisionRequest.candidate_outlooks[].combat`, candidate `cmb_*`), `CandidateFeatures`:
  a BLOCK candidate's block alone (the attacker destroyed, the blocker destroyed; blockable always 1); an ATTACK
  candidate against the defending player's best blocker (one that destroys it and survives, else one that destroys
  it, else one that survives, else any): blockable by one creature, the attacker destroyed, that blocker destroyed.
  Forge AI's combat rules on the board as it is (`ComputerUtilCombat.canDestroyAttacker/Blocker` without activated
  abilities: first strike, double strike, deathtouch, indestructible, flanking, ...). Approximate: the attacker has
  combat triggers (`KillCheck`'s list) or menace, or the block is one of several on the attacker. Other creatures in
  the same combat are left out.
- **Graveyard aggregates** (player token `gy_size` /20, `gy_types` /8, `gy_instants_sorceries` /10): counted by the
  encoder from the graveyard's objects (public): its size, its distinct card types (artifact, battle, creature,
  enchantment, instant, kindred, land, planeswalker, sorcery: delirium is 4), its instants and sorceries (delve,
  flashback counts).
- **Mana left after a cast** (`candidate_outlooks[].mana_after`, candidate `after_known`, `after_total` /10,
  `after_approx`, `after_w`..`after_g` /10: the most of each colour), `ManaFeatures.after`: for CAST_SPELL and non-mana
  ACTIVATE_ABILITY candidates, the available mana once the cost is paid. Priority candidates are payable from the
  pool (mana is made in advance), so the cost (Forge's, with cost changes, X at its least) is taken from the pool:
  coloured symbols from their colour, {C} from colourless, generic from colourless first, then the colour the pool
  has most of. A mana source the cost taps or sacrifices is gone. Approximate as the available mana is, and also when
  the generic part had several colours to choose from, for hybrid, Phyrexian, X and snow symbols, and for costs other
  than mana, tapping or sacrificing the source, life, discarding and exiling.
- **Plumbing**: like the combat summary. agent-core attaches them from its synchronised game (`CombatFeatures.attach`
  with the session that names the game's objects: the shadow's, a search copy's at leaves and boundaries), records
  them on the answer (`DecisionResponse.opponent_available_mana`, `candidate_outlooks`) and restores them on replay
  (`asEncoded`); an engine that sets them is refused; `CanonicalKey` leaves them out. Without a game: known 0.
  Imitation games (the runner's real-game Forge AI, agent spec `forge-ai`, no agent-core) get them the same way since
  2026-12-03: `ForgeAiClient.beforeDelegation` (hook `DelegatingClient.beforeDelegation`, called by
  `DecisionExchange.resolveDelegation` before Forge AI answers) runs `CombatFeatures.attach` on the real game and
  `record`s them on the logged answer. Imitation sets made before that have them all at 0 and the Python imitation
  loader refuses them (`MissingDerivedInputs`).
  The reads must leave the shadow game as it was: its Forge AI may answer next. A first version looked a candidate's
  ability up through Forge AI's ability lists (`ComputerUtilAbility.getSpellAbilities`,
  `getOriginalAndAltCostAbilities`), which change the card's abilities (alternative and optional cost copies, a
  kicker spell's); the shadow's Forge AI then played differently (AllPairings 16×3 on the same seeds: 27 of 112 games
  differed from main, against 2, the known attacker-order race, between two main runs). The lookup now reads the
  card's own abilities only (`AgentPlayerController.withActionFor`, the activating player put back; a cast by an
  alternative cost or a granted ability gets no mana-after), and runs inside `IdCounters.keeping`, which puts the
  game's per-game ability ID counters (Forge bb13cb2) back in case a cost calculation makes an ability.
- **Widths**: global 134, token 127, candidate 31. Model version stays 3: the ONNX inputs are the same tensors (widths
  travel in the shard metadata and the model's config), and an encoder-7 model is refused by the encoder version.

## Encoder 7 (protocol 25, 2026-11-29)

Directive "input enrichment before gen0 regeneration" (design 관측·행동 "망 입력 목록"). Before it, the encoder read no
`DecisionContext` field, and a spell being cast had no token at all (objects in the stack zone are skipped as their
stack item's, and a spell is not a stack item until it is paid for), so target, mode, X, payment and damage
decisions did not see what they were for.

- **Decision context token** (kind 5), when the request has a context: card (a spell) and key (an ability, or a
  spell's cast method), `face`, `x`/`x_set`, `mode_0`..`mode_7` (chosen modes; 7 also holds later ones),
  `ctx_new_targets`, `mine` (copied from the source token when there is one); remaining mana cost `cost_known`,
  `cost_w`..`cost_c` (coloured symbols), `cost_generic`, `cost_hybrid`, `cost_phyrexian` (counted, colours not split
  out), `cost_x` (X symbols), `cost_total` (mana value left, X as 0), all /10; paid mana `paid_w`..`paid_c` (/10);
  damage assignment `dmg_total`, `dmg_remaining` (/10), `dmg_trample`. Relations: source (to the source's token,
  when it is one: a permanent activating, the resolving stack item) and targets chosen so far. On the recipients'
  tokens: `dmg_recipient` (this request's), `dmg_lethal` and `dmg_default` (the engine's division), /10.
- **Context modes** are filled by the adapter since protocol 25 (`Asking.context`), empty at the mode
  choice itself.
- **Stack items:** `mode_0`..`mode_7` instead of the mode count; `face` of a spell.
- **Potential casts:** `potential_cast` on the source token, and a token of their own (kind 6: card, key, `face`,
  `mine`) related to the source token.
- **Option candidates** (`CHOOSE_OPTION`; protocol 25, audit B3/B4): mode options are numbered by the mode's oracle
  index (before, by Forge's list of modes still available); yes/no options are 0 no, 1 yes. Options carry typed
  content where the index says nothing: the named spell or ability's source token, card and key (opening-hand
  actions, which ability to play, spells for an effect, replacement effects), colours and mana combinations in the
  pool columns, the counter kind (`counter:` string), optional costs (`optional_cost:` string of the first,
  `optional_costs` count). An announced number's context says whether it is X (`ctx_choice_x`) or a number of the
  card's own (`ctx_choice_other`, March of Otherworldly Light's exile count). Cost-change order stays index-only.
  Label text is never encoded.
- **Library places** count from 1 (`(place + 1) / 60`), so a known top card and a known bottom card differ (audit
  logs 4).
- **Adapter fields now filled** (protocol 25): `can_attack` (Forge's `CombatUtil.canAttack` against the controller's
  opponent, audit logs 3), a copy's `copy_of_id` and a delayed trigger's `effect_id` on stack items, a spell copy's
  `ObjectCreated.copy_of_id` (audit S2; `ObjectCreated.source_id` stays unset).
- **Characteristics** (the adapter sets them on every object whose identity the viewer knows since protocol 25,
  keywords sorted): `chars_known`, `color_w`..`color_g`, `colorless`, and the `keyword:`/`type:` attributes. They
  are the current ones; the printed ones are in the card embedding, so a change shows as the difference.
- **Counters** by kind as attributes; the old `counter_p1p1`, `counter_loyalty`, `counter_other` columns are gone.
  Player counters other than poison also stay summed in `player_counters`.
- **Token fallback key:** a token without a Scryfall token card was a hidden card (card index 1, no key). It now has
  no card index, its maker's ability as key, `token_fallback` 1 and `token_ordinal` (/5).
- **Available mana** (`Observation.available_mana`, agent-core's `ManaFeatures`, attached, recorded and restored like
  the combat summary): `mana_known`, `mana_total`, `mana_approx`, and `mana_<colours>` for each of the 31 non-empty
  sets of WUBRG (/10): the most mana whose colours are in the set (Hall's condition: a colour demand is makeable iff
  for every set the demand in it is at most that number; exact when every source makes one mana). Each untapped source
  counts once with its best activatable mana ability, plus the pool. Approximate when a source makes more than one
  mana, its ability costs more than {T}, it is restricted or makes a combination, an ability has a sub-ability, or a
  source's abilities make different amounts; pool mana with a restriction too. Not counted: rituals and other mana
  from hand, filters' net effect, the opponent's mana.
- **Model inputs:** `attr_token`, `attr_string`, `attr_value`, `attr_mask` (ONNX axis `attrs`), model version 3; shard
  schema 4. Tests: `EncoderTest.contextToken`, `damageAssignment`, `attributesManaAndFlags`, `CombatFeaturesTest`
  (available mana on a Forge board), Python `test_attributes_reach_their_token`.

- **Player state** (protocol 25, directive "input enrichment addendum"; the adapter fills optional engine fields from
  Forge): `land_plays_left` ((max plays − lands played) / 3, `land_plays_known`) and `land_plays_unlimited`
  (`PlayerState.max_land_plays_this_turn`, `land_plays_unlimited`); the two this-turn conditions the four decks of the 11-29 lineup (now `decks/retired/` for two of them) check
  that were not inputs yet: `cards_drawn` (/5, Narset, Parter of Veils) and `left_battlefield` (Fatal Push's Revolt),
  each with a `_known` column. Lands played (River of Tears) and spells cast (Cori-Steel Cutter, High Noon) were
  inputs already. No general event history.
- **Zone entry and control** (protocol 25, directive "input check"; design 관측 스키마 "존 진입 턴(과 단계)·조종 시작
  턴"): on public objects, `entered_turns_ago` and `controlled_turns_ago` (/10, capped at 1), `entered_this_turn`,
  `entered_step` (step value / 14, this turn only), with `entered_known` and `control_known`. The adapter takes the
  entry turn from Forge (`Card.getTurnInZone`), the step from the zone move it saw, and the control start from its own
  tracking of each battlefield object's controller.
- **Pass outcome** (protocol 25, `GameGlobal.pass_outcome`, read from Forge's priority bookkeeping): `pass_resolves`
  (everyone else passed: the top of the stack resolves), `pass_opponent` (the next player gets priority),
  `pass_advances` (everyone else passed on an empty stack: the step ends).
- **Chosen values** (protocol 25, `GameObject.chosen`, from the card's public view: a secret choice stays out): a
  token each (kind 7, chosen value) related to the permanent (source): a chosen card name as the card index (its
  oracle id), a chosen type as a `type:` attribute, a chosen colour in the colour columns (Cavern of Souls, Disruptor
  Flute).
- **Entry and control turns** come from the session's own record of each zone move (the shadow sees the same moves; a
  shadow rebuilt at a turn start takes them from the snapshot), not Forge's `turnInZone`, which a replayed move leaves
  at 0.
- **Fingerprint:** the new player counts, entry and control turns, chosen values and the pass outcome are minor
  fields.
- **Temporary effects** (2026-11-29 user decision; `EffectObservationTest`): an effect that remembers nothing acts on
  the creator's targets, else the players its static or replacement abilities name (`Caster`/`Activator`/
  `ValidPlayer`/`Affected`: You, Opponent); Silence now affects the opponent. An effect is never anonymous: a creator
  without a description is named by its root ability's key, an effect without a creator by its source's spell (keys
  exist for the decks' cards). Every effect token relates to its source object. Pumps and keyword grants that Forge
  applies to the card itself show in its current P/T and keywords. Not covered, listed: a non-keyword ability granted
  to a card (Forge's changed card traits, e.g. a granted trigger) and a replacement Forge adds to the card itself
  (`LeaveBattlefield` on a pumped or flickered card): neither is an Effect nor an input (granted abilities deferred).
- **Replacement and prevention effects** in the four decks of the 11-29 lineup (2026-11-29 check; Esper Blink and Broodscale are now in `decks/retired/`): no card creates a shield (an Effect of
  kind SHIELD). The replacements there are static abilities of permanents (shock and tap lands' entering tapped,
  Monumental Henge, Shifting Woodland, Theorist's Sanctum, Murktide Regent's counters, Quantum Riddler's draw,
  Grafdigger's Cage, Supreme Verdict's "can't be countered"): they are named by the object and its ability key, not
  Effects (Q5). The rest apply at once inside a resolution (Force of Negation and No More Lies exiling the countered
  spell, Ephemerate's rebound). The deck cards that create Effects make continuous ones (Orim's Chant, Silence,
  Expressive Iteration, Teferi's +1) or a delayed trigger (Devourer of Destiny).

## Input checks

Three scripts, run whenever the encoder version changes and whenever the decks or cards change (the first also every
generation, in the loop):

1. **Protocol vs encoder:** `InputCoverage` (below): request fields the encoder does not read.
2. **Design vs protocol:** `DesignCoverage` reads `docs/checks/design-observation-schema.tsv`, a checked-in copy of
   the design doc's "관측 스키마" and "확정 정보" tables (tab revision 8, 2026-11-29) with the request fields each item
   is carried by, checks the fields exist and lists items without one. The copy is kept current by hand: when the
   tab's tables change, the change that follows them edits the file.
3. **Card text vs inputs:** `CardTextCheck` splits the oracle text of every deck card (Forge's card scripts, main and
   sideboard, reminder text removed) into sentences, keeps those with a state marker ("this turn", "entered", "dies",
   "counter", "instead", "chosen", "kicked", ...) and pairs each with a row of `docs/checks/card-text-inputs.tsv`
   (regex, kind input / rule / unpaired, the input). It lists sentences no row covers and the unpaired ones.

```powershell
mvn -pl agent-core exec:exec "-Djvm.args=-Xmx1g" "-Dexec.mainClass=magicdosa.agent.encoder.DesignCoverage" "-Dexec.args=<abs repo>/docs/checks/design-observation-schema.tsv"
mvn -pl agent-core exec:exec "-Djvm.args=-Xmx1g" "-Dexec.mainClass=magicdosa.agent.encoder.CardTextCheck" "-Dexec.args=<abs decks> <abs forge-gui>/res/cardsfolder <abs repo>/docs/checks/card-text-inputs.tsv"
```

## Input coverage

`InputCoverage` (agent-core test sources) changes each leaf field of `DecisionRequest` in turn on logged requests (up
to 30 per decision type from about 60 logs) and compares the encoding (and the vocabulary misses looked up) with the
unchanged request. Where no logged request has the field, it is filled in (new messages' ID fields point at an
existing token, amounts are 1, colours W), and the comparison is against the same filled-in request without the
change. Unread fields are listed apart: expected ones (bookkeeping, debugging text, inputs deferred by decision, each
with its reason in `InputCoverage.EXPECTED`) and the rest, which a generation's check reviews. A field read only in a
state no log has (a token without a Scryfall card) is listed as expected with the unit test that covers it.

Run on 2026-11-29 (342 requests from `exp-forge-ids/fm-allpairings-t8`, encoder 7): 278 leaf fields, 232 read, 46
unread as expected, 0 other. Its first runs found, and encoder 7 now reads: a mana source's produced mana, the card
face of casts, land plays, stack spells and the context, trigger-order candidates' token, an effect's source, a
delayed trigger's effect, player counters by kind. The generation loop runs it after `collect` (docs/league.md).

## Combat summary (encoder 6, protocol 21)

Design 관측·행동 "전투·피해 계산" (decided 2026-11-16: the confirmed-kill checker becomes an observation feature from
phase 4), put in by directive 2026-11-29. agent-core derives it; the engine does not.

- **Where it comes from:** `CombatFeatures` (`agent-core/.../search`) reads a Forge game that holds the request's state
  and fills `Observation.combat_summary`: the live shadow at a real decision (`ShadowGame`, after the fingerprint
  check, on every answer path: search, network alone, the shadow's Forge AI), and the search copy at every network
  leaf (`ForgeSearchGame`: tree exit, horizon, boundary). The answer records it (`DecisionResponse.combat_summary`)
  because the logged request is the engine's; `ShardWriter` encodes the logged pair with it
  (`CombatFeatures.asEncoded`). A request an engine sends with the field set is refused. Without a synchronised game
  (before the shadow starts, the shadow stopped, a turn it could not follow, the other seat's requests) there is no
  summary and its columns are zero with `combat_known` 0. Logs older than protocol 21 encode the same way.
- **Numbers:** per side, from the deciding seat's view (`my_attack`: it attacks the opponent; `opponent_attack`: the
  opponent attacks it), KillCheck's least damage (the defender's best blocks, Hungarian matching on Forge's block
  legality and lethal damage) and most damage (no blocks), its approximate flag, and the defender's life. The attack is
  this turn's while it is still ahead (the attacker is active and combat damage is not dealt yet), else the attacker's
  next turn (Forge's `canAttackNextTurn` and `canBlock(nextTurn)`). Once attackers are declared they are the ones
  counted; once blocks are declared, the blocks made (`KillCheck.damageWith`; several blockers on one attacker mark it
  approximate). `my_noncombat_damage` is Forge AI's own estimate (`ComputerUtil.possibleNonCombatDamage`: the largest
  damage one spell or ability the seat can pay for deals the opponent, plus attack-trigger life loss), from the seat's
  own hand and permanents; the opponent's hand is hidden, so it has no such number.
- **Attack declarations in progress:** the summary is the request's, computed for all possible attackers, the same for
  every selection step of the declaration. The attackers picked so far are already in the step's input (`selected`
  tokens); a declared-so-far number would need KillCheck's matching per step, at encoding time without a game.
- **Columns** (`Encoder.COMBAT`, appended to `global`): `combat_known`; for `my_atk_` and `opp_atk_`: `this_turn`,
  `min` and `max` (/20, as life), `min_ratio` and `max_ratio` (damage over the defender's life, capped at 2), `lethal`
  (least damage >= life), `approx`; `my_noncombat` (/20) and `my_lethal_with_noncombat` (least damage of my attack
  plus `my_noncombat` >= the opponent's life).
- **Tests:** `EncoderTest.combatSummary` (columns), `CombatFeaturesTest` (Forge boards: best blocks, next turn, after
  combat, Lightning Bolt in hand, the mirrored view, plumbing).

## Shard rows

One row per decision step (E5): identity (`game_id`, `match_id`, `game_number`, `decision_id`, `step`, `steps`,
`seat`, `acting_seat`, `decision_type`, `bundle_id` and `bundle_step`: the Q18 step bundle a mana payment or
sideboarding request belongs to, 0 otherwise; encoder 3), decision record (`decider`, `prior`, `search_ran`, `search_skip_reason`,
`search_nodes`), inputs (lists as above; a multi-select step lists its open candidates plus "done" and marks the
tokens chosen in earlier steps as `selected`), labels (`chosen`, `visit_ratio`, `result`, `is_draw`, `end_reason`,
`turns`), training-only columns (`priv_opp_hand`, `priv_my_library`, `priv_opp_library` from the privileged record of
that decision), and `oov`. Metadata: protocol, encoder, vocabulary, model and engine versions, feature names, `oov`.
Rows of the phase-1 random policy have a uniform prior and no search: `policy_rows` leaves them out.

## Version history

The encoder version is raised whenever what the encoder is given changes, also when the tensors' layout stays the
same: a model trained on shards of one version is not fed observations of another.

- **14 (2026-12-18, provisional; protocol 53, vocabulary 8, model 6)**: section "Encoder 14". 21 candidate columns
  more; the sample shard converted from the encoder 13 one (columns appended, zero); the export golden values
  re-anchored.
- **13 (2026-12-14, protocol 49, vocabulary 8, model 4, shard schema 17)**: section "Encoder 13". Same layout; the sample
  shard's metadata was relabelled, and the export golden values re-anchored for the final vocabulary 8.
- **12 (2026-12-13, protocol 49, vocabulary 7, model 4, shard schema 17)**: section "Encoder 12". The sample shard was
  converted from the encoder 11 one (columns appended, new ones zero); the export golden values were re-anchored on it.
- **11 (2026-12-04, protocol 36, vocabulary 7, model 3)**: section "Encoder 11". The sample shard was converted from
  the encoder 10 one (columns appended, new ones zero); the export golden values were re-anchored on it.
- **10 (2026-12-02, protocol 32, vocabulary 7, model 3)**: section "Encoder 10".
- **9 (2026-12-01, protocol 30, vocabulary 6, model 3)**: section "Encoder 9". The sample shard was converted from the
  encoder 8 one (columns appended by name, new ones zero).
- **8 (2026-11-30, protocol 28, vocabulary 6, model 3)**: section "Encoder 8". The sample shard was converted from
  the encoder 7 one (columns moved by name, new ones zero).
- **7 (2026-11-29, protocol 25, vocabulary 4, model 3)**: section "Encoder 7". The sample shard was converted from
  the encoder 6 one (columns moved by name, new ones zero, attributes empty).
- **6 (2026-11-29, protocol 21)**: the combat summary columns at the end of `global` (section above). The sample shard
  in `python/tests/data` gained the columns as zeros (`combat_known` 0) and the new version in its metadata. Version 5
  (the 3단계 branch) is not described here.

- **4 (2026-11-14)**: the encoder code and the vocabulary are unchanged (vocabulary stays 3); the observations it
  encodes changed since encoder 3 (2026-11-10, a429203):
  - Library positions (1fb9d38): a library card the viewer sees has an exact place only while it sees every card
    above it, and a place known from the top (bottom) holds only while the seat knows every card above (below) it.
    Before, a card put on the bottom in a random order (a dig's rest) kept its exact index: hidden information
    reached the observation. Fewer library objects carry a `library_position`.
  - Effects (f6e5190): a delayed trigger lists what it will act on in `affected` (the rebound card, a player to
    draw), which become "affected by" relations.
  - Hands (e403f0b): a card in the opponent's hand that the viewer saw as this object (revealed from that hand, or
    seen before it went there) shows its identity.
  - Stack modes (f6e5190, 2850ffd): a charm on the stack shows the modes it was cast with, read from its chained
    modes; a cast on the human play path showed the modes Forge AI weighed earlier.
  - Match context (124f1b7): the starting player falls back to the session's first player while Forge has none
    (the start features of the game's first observation).
  - Library positions, moves inside a library (2026-11-14, after the final 16x60, no model trained on 4 yet): cards
    an effect moves within their library (a dig's rest to the bottom in a random order) take the place the effect
    gives them: several put on the bottom in an order the seat did not choose are a bottom group. Before, the anchor
    rule could still give a card known on top an exact place when the random order happened to leave it there.
    Opponent's seen cards (`seen_in_earlier_games`) are listed by `oracle_id`.
  Not reasons: 9ee8f21 (the dug cards reach only the digger's own stream as reveals; the encoder reads the
  observation), 269964d and 5275d58 (decision context fields the encoder does not read), and the shadow-only
  changes.

## Commands

```powershell
# vocabulary: extend agent-core's vocab.tsv from the decks and some game logs (working directory forge/forge-gui)
mvn -pl runner/forge exec:exec "-Dexec.mainClass=magicdosa.runner.forge.tools.VocabBuilder" "-Dexec.args=<abs decks> <abs vocab.tsv> <abs vocab.tsv> <version> <abs log dir>..."
# vocabulary coverage of the decks' 75s (main and sideboard): every card's keys looked up (working directory forge/forge-gui)
mvn -pl agent-core exec:exec "-Dexec.mainClass=magicdosa.agent.encoder.VocabCoverage" "-Dexec.args=<abs decks>"
# a model of an older vocabulary on the current one (outputs unchanged), then export
python -m magicdosa.widen --vocab <agent-core vocab.tsv> --init <model.pt> --out <widened.pt>
# input coverage, once per generation (unread request fields; logs of that generation)
mvn -pl agent-core exec:exec "-Djvm.args=-Xmx1g" "-Dexec.mainClass=magicdosa.agent.encoder.InputCoverage" "-Dexec.args=<abs log dir>..."
# RandomGames with shards (fails on a vocabulary miss)
mvn -pl runner/forge exec:exec "-Djvm.args=-Xmx3g -Dmagicdosa.shards=<abs dir>" "-Dexec.args=<abs decks> IzzetProwess.dck retired/EsperBlink.dck 20 -"
cd python; pytest tests
```

`python/tests/data/sample-shard.arrow` is the first rows of a real shard; rebuild it when a version changes. The tests
here ran on Python 3.9 with pyarrow 21 (the project targets 3.11; the code avoids newer syntax).
