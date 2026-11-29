# Encoder and training shards

Implementation notes for agent-core's observation encoder (encoder version 6) and its Arrow shards, following
"관측 인코더 텐서 구성안" (https://claude.ai/artifact/WPT2PSq7RihqH7K3egDptU, E1-E7, decided 2026-11-06). The encoder is
only in agent-core; Python reads the shards and batches them without computing features.

## Pieces

| Where | Role |
| --- | --- |
| `agent-core/.../encoder/Vocab` | Vocabulary (E1): `vocab.tsv` in agent-core's resources, `kind<TAB>value`, indices in file order per kind from 3; 0 padding, 1 hidden card, 2 not in the vocabulary (counted). `#version` header = vocabulary version, separate from the encoder version (3 since 2026-11-10: ward and the adventure rule key from the 2026-11-08 run, the Eldrazi Scion token ability from the 2026-11-10 run) |
| `agent-core/.../encoder/Encoder` | One decision request as tensors: global vector, tokens (players, objects, stack items, effects), relations, deck tokens, candidates |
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
- Tokens: kind (1 player, 2 object, 3 stack item, 4 effect), card index, key index (ability key of a stack item or
  effect; a spell's cast method), features. A spell on the stack is its stack item's token only.
- E3: a library card whose identity the seat does not know is not a token. Known library cards are object tokens with
  their position (from top, from bottom, or the size of a bottom group). Deck tokens (card, count, group): my current
  60, my sideboard, the opponent's registered main and sideboard, the opponent's cards seen in earlier games, my
  remaining composition (my 60 minus my cards whose identity I see), and, in game 1 only, the opponent's remaining
  composition (its main minus its cards seen).
- Relations (E2): attached, attacks, blocks, targets, source of a stack item, affected by an effect.
- Candidates: kind (Candidate field number; 31 = done), references to tokens (-1 none), card / key / string indices,
  features (X, option index, mana ability, keep, play, pay life, pool mana color and amount, done).
- E7: optional fields have a "known" column (`power_known`, `can_attack_known`, `spells_cast_known`, `start_known`);
  hiding them for training is done in Python.
- Derived features: only the combat summary (encoder 6, below). Not in this version: event history (E4), other
  derived features, belief, strategy labels, refusal counts, granted ability
  lists.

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
mvn -pl runner/forge exec:exec "-Dexec.mainClass=magicdosa.runner.forge.tools.VocabBuilder" "-Dexec.args=<abs decks> <abs vocab.tsv> <abs vocab.tsv> 1 <abs log dir>..."
# RandomGames with shards (fails on a vocabulary miss)
mvn -pl runner/forge exec:exec "-Djvm.args=-Xmx3g -Dmagicdosa.shards=<abs dir>" "-Dexec.args=<abs decks> IzzetProwess.dck EsperBlink.dck 20 -"
cd python; pytest tests
```

`python/tests/data/sample-shard.arrow` is the first rows of a real shard; rebuild it when a version changes. The tests
here ran on Python 3.9 with pyarrow 21 (the project targets 3.11; the code avoids newer syntax).
