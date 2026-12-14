# Opponent heads (training only)

User decision 2026-12-14: "상대헤드는 넣고 지켜보자" — add the two opponent heads and watch them; they gate nothing.
Implementation note; the decision itself lives in the planning conversation.

## Labels (shard schema 19, `ShardWriter`)

No protocol change: the labels come from what agent-core already receives.

| column | meaning |
| --- | --- |
| `lbl_opp_next_kind` | the opponent's first action after the row's `applied_seq`, in the row seat's own event stream, up to the end of game turn `turn + 1`: 1 cast, 2 activate, 3 land, 4 attack (≥1 attacker), 5 block (≥1 blocker), 6 none in that window, 0 unknown (no stream: older shards, boundary rows, tools that write without events) |
| `lbl_opp_next_card` | cast and land: the card's vocabulary index; activate: the source card of a printed ability; else 0 |
| `lbl_opp_next_key` | activate: the ability key's vocabulary index; else 0 |
| `lbl_opp_hand_hidden` | the opponent's hand cards hidden from the row seat at the decision (observation without an oracle id), by vocabulary index, from the privileged block |
| `lbl_opp_hand_valid` | 1 when the row had a privileged record (the hand label is real), else 0 |

- Not actions: passes, mana abilities, resolution choices, empty attacks or blocks (plan Q7).
- The stream is per agent seat, so a Forge AI opponent's actions count too. In self-play each seat sees the other's.
- `GameSession` keeps each seat's opponent actions while shards are written. The re-encoder (`ImitationShards`) takes
  them from the logged events, so re-encoded logs get the labels as well.
- `priv_opp_hand` (all hand cards, revealed ones included) is unchanged. The hidden-only list exists so the label means
  the same thing as the hand prior it is compared with (the prior covers the cards the seat has not seen).

## Heads (`model.add_aux_heads`, never exported)

- **Next action:** a kind classifier over the pooled observation, plus card and key queries scored against the shared
  card and ability embeddings (dot product per vocabulary row). Loss: cross-entropy of the kind on rows with a known
  kind, of the card on cast and land rows, of the key on activate rows; `aux_opp_next` is their sum.
- **Hand:** per deck token of the hand prior (deck group 8), an MLP over [pooled, card embedding + deck features]
  gives P(a copy of this name is in the hidden hand). BCE on those tokens of rows with `lbl_opp_hand_valid`.
- Gradients go into the shared encoder (plan Q6). Weights `--aux-opp-next-weight 0.1`, `--aux-opp-hand-weight 0.1`
  by default (0 turns a head off). Checkpoints record `aux_opp_next` / `aux_opp_hand` in their config.

## Reports (`finetune`)

- Each evaluation point logs `train_aux_opp_next`, `train_aux_opp_hand` and `val_opp` (`finetune.opp_report`): the
  kind, card, key and hand losses with their row counts, and the hand head's calibration next to the prior's.
- Calibration: log-loss and ECE (10 equal-width bins) of the head's P against the label, and of the prior's own
  P(at least one copy), deck feature `e12_prior_any`, on the same tokens. Not accuracy: most tokens are 0.
- `metrics.json` has `best_opp_heads` for the validation and test splits.
- The with/without comparison on value and policy loss (plan Q9) needs two runs, one with both weights at 0. Run it
  when a comparison is due, on the same split and seed.
