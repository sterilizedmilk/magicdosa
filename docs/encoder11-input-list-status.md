# Encoder 11: status notes for the design document's input list (망 입력 목록)

For the planning chat to copy into the design document's "망 입력 목록" status column (this note does not change the
design; the design document is edited there). Protocol 36, encoder 11, 2026-12-04, branch `claude/encoder11`. Details
are in `docs/encoder.md`, section "Encoder 11"; the survey is `metrics/encoder11-survey-1204.md`.

| Item | Input (protocol / encoder columns) | Status | Exactness and gaps |
| --- | --- | --- | --- |
| E0 | Earlier steps' chosen pairs: token `e11_selected_partner` (the attacker a chosen blocker blocks, the defender a chosen attacker attacks) | Done (encoder only) | Exact. Shards and inference share `Encoder.step` |
| E1 | `GameObject.plotted`; tokens `e11_plotted`, `e11_plot_ready` | Done | Exact. Shadow rebuild and search copies keep it |
| E2 | `DerivedInputs.opponent_castable` for the opponent's graveyard and exile cards (spell or ability key); tokens `e10_castable_*` | Done | Every cost part on public resources. Approximate where Forge's cost adjustment would ask the controller or a cost part is on hidden cards. Timing ignored |
| E3 | `StackItem.optional_costs`; tokens `e11_kicked`, `e11_optional_costs` | Done | Exact |
| E4 | `StackItem.cant_be_countered`; token `e11_cant_be_countered` | Done | Exact (Forge's own check) |
| E5 | `GameGlobal.extra_combats_pending`, `GameObject.attacked_this_turn`; global `e11_extra_combats*`, tokens `e11_attacked*` | Done in the observation | Search copies lose both (copy gap, sent to the copy-fidelity work) |
| E6 | `GameObject.exiled_until_leaves_id`; token `e11_exiled_until`, SOURCE relation to the host | Done in the observation | Rebuild and search copies lose the link (audit X1, copy gap) |
| E7 | `GameObject.loyalty_activated_this_turn`; tokens `e11_loyalty_used`, `e11_loyalty_known` | Done | Exact; copies keep the activations |
| E8 | `PlayerState.library_top_known_to_owner`; tokens `e11_lib_top_known*` | Done | Exact public count from public events (scry, surveil, moves, shuffle); identities stay privileged |
| E9 | `DamageReach.defender_life` read as margins `e11_{my,opp}_reach_margin_{min,max}` | Done | Exact (the reach's own approximations apply) |

Ablation: every new column is `e11_*` (E2 reuses `e10_castable_*`, so masking `e10_*` also masks E2).
