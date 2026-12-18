"""Versions checked against agent-core. Keep in step with magicdosa.protocol.Versions and AgentCore.ENCODER_VERSION."""

PROTOCOL_VERSION = 53
# 53 (2026-12-17, docs/handicap-mulligan.md): Hello.forced_mulligans and LogHeader.forced_mulligans, a handicap mulligan
# measurement (shard meta forced_mulligans; shards with a handicap are refused by shards.read_shard). No shard schema change.
# 52 (2026-12-15, docs/search.md): SearchRun.turn_playout_cut_quiet (shard schema 20 search_playout_max_requests,
# search_playout_cut_quiet); protocol 51 and older shards are read as is (cap not recorded, not quiet).
# 51 (2026-12-14, user decision "매치가치도 미리 넣자", docs/match-value.md): SearchRun.leaf_value, match_leverage (shard
# schema 18 search_leaf_value, search_match_leverage); protocol 50 and older shards are read as is (game value, leverage 0).
# 50 (2026-12-14, Rakdos shadow mismatches): an agent seat's "payOrNot" answer (a cost of mana alone paid while
# something resolves: Nihil Spellbomb's {B}) is a public choice in the event stream. No message or shard change.
# 49 (2026-12-13, encoder 12, user decision "4번까지해버리자"): MatchContext.clock, GameObject.abilities_removed and
# granted_by_ids, CandidateOutlook.bound (docs/encoder.md "Encoder 12"). Shard changes come with encoder 12.
# 48 (2026-12-13, user decision "기본값으로 가자 성능저하 없으면 안할이유가 없지"): SearchRun.common_deals, Gumbel common
# deals on by default (the i-th simulation of every arm in a halving round draws the same deal; switch
# magicdosa.search.commonDeals). Shard schema 16 (search_common_deals); protocol 47 shards are read as is (0).
# 47 (2026-12-13, search failed on a dig): a dig's looked-at cards that cannot be taken stay known to the agent seat
# while it chooses (its observation names them). No message or shard change.
# 46 (2026-12-09, user decision: match clock): GameEndReason TIME (shard end_reason 8), a game drawn when the match
# clock ran out; is_draw as for any draw (value target 0.5). No shard schema change.
# 45 (2026-12-08, gen1 re-judge shadow recovery): a dig (Narset, Monumental Henge, Consult the Star Charts) tells the
# agent seat every card it looked at, not only the takeable ones. More LOOKED_AT reveals, no message or shard change.
# 44 (2026-12-08, user decision "모험적으로 멀리건 시키긴 해야겠다"): MulliganValues.explored, a self-play exploration
# mulligan (magicdosa.pregame.exploreMulligan, drawn from the decision seed). Shard schema 15 (mull_explored).
# 43 (2026-12-07, user decision, docs/mulligan-value.md): Diagnostics.mulligan, the values a value-network MULLIGAN
# compared (keep, v6/v5/v4 per-match means, hands per level, cached); the pregame search removed (SearchHorizon PREGAME
# reserved). Shard schema 14 (mull_* columns); protocol 42 shards are read as is (NaN / 0).
# 42 (2026-12-07, user decision "멀리건 탐색"): SearchHorizon PREGAME (4, a new value of search_horizon): a MULLIGAN
# request searched from the game start to the end of the seat's second own turn (switch magicdosa.pregame.search). Its
# rows carry visits and are policy targets (shards.policy_target_rows); no shard column changes, 41 is read as is.
# 41 (2026-12-06, subtree carry-over): SearchRun.carry and carry_first_multiplier: a Gumbel search starts from the
# seat's previous tree at the same public state (CARRIED) or afresh (the reason). Shard schema 13 (search_carry);
# protocol 40 shards are read as is (0).
# 40 (2026-12-05, user decision "탐색 보장"): SearchRun.prior_mix, the uniform share mixed into the root's policy prior
# (0.2 by default with the policy prior; cand_prior holds the mixed root logits). Shard schema 11 (search_prior_mix);
# protocol 38 and 39 shards are read as is (0 where a search ran).
# 39 (2026-12-05, audit-search F4 option 가): SearchRun.turn_playout and turn_playout_max_requests: a simulation that
# leaves the tree inside the root seat's turn is played on by the policy head to the turn boundary (default). Recorded
# in the protocol log only; no shard change, protocol 38 shards are read as is.
# 38 (2026-12-04, audit R2): optional costs (kicker) are asked once per cast, no longer while the seat's abilities are
# listed (fewer CHOOSE_OPTION "optional costs" requests). No shard change; protocol 36 and 37 shards are read as is.
# 37 (2026-12-04, audit-search F1): SearchRun.leaf_view, whose information set the leaves were valued in (the root seat
# by default; the seat asked there before). Shard schema 10 (search_leaf_view); protocol 36 shards are read as is (0).
# 36 (2026-12-04, encoder 11): observation fields (plotted, attacked_this_turn, exiled_until_leaves_id,
# loyalty_activated_this_turn, StackItem.optional_costs and cant_be_countered, GameGlobal.extra_combats_pending,
# PlayerState.library_top_known_to_owner) and OpponentCastable for graveyard and exile cards. Shard tensors unchanged
# (schema 9); the encoder widths are in the shard metadata.
# 35 (2026-12-03, audit G5): SearchRun.node_key, how the search keyed its tree nodes below the root (canonical, the new
# default, or raw as before). Shard schema 9 (search_node_key); protocol 33 and 34 shards are read as is (0: not
# recorded, the raw key). 34 is payUnlessCost's (DecisionContext.unless_cost; no shard tensor change).
# 34 (2026-12-03, adapter fix): CHOOSE_OPTION "payUnlessCost", asked before an unless cost with a non-mana part is paid (a
# shock land's 2 life was always paid, nothing asked); DecisionContext.unless_cost names those parts. Shard columns
# and the encoder (10) unchanged: the field is logged for a later encoder; protocol 33 shards are read as is.
# 33 (2026-12-03, user decision "차이가 거의 차이 안나면 그 수도 둘 경우가 있어야해"): SearchRun.q_floor and q_floor_tree, the
# floors of the search's completed-Q min-max normalizer (root answers / below the root; 0 the plain stretch, the default).
# Shard schema 8 (search_q_floor, search_q_floor_tree); protocol 32 shards are read as is (no floor).
# 31 (2026-12-02, P4′): SearchSkipReason STACK_NOT_COPYABLE (8) and NO_ANCHOR (9): a root the search cannot copy, answered
# by the policy head (switch, default off). New values of search_skip_reason only (skipped: never a policy target);
# shard schema unchanged, protocol 30 shards are read as is.
# 30 (2026-12-01, directive "마나 지불 A′ 구현"): mana payment A′. Mana-only abilities leave the priority candidates; a
# payment asks which kind of mana source pays next (MANA_PAYMENT with ManaSourceCandidate; DecisionContext.paid_source_ids,
# Candidate.cost_after, ManaSourceCandidate.life); protocol 28's "mana after a cast" is redefined (each entry at its
# best over the payments). Shard schema 7, encoder 9. docs/mana-payment.md.
# 29 (2026-11-30, directive "처리량" item 3): SearchRun.reduced_budget, full_budget, full_budget_p,
# reduced_budget_fraction (budget randomization, self-play only); shard schema 6. Protocol 28 shards have the same
# tensors and are read as is (every search on its full budget).
# 28 (2026-11-30, encoder 8): Observation.opponent_available_mana, DecisionRequest.candidate_outlooks (derived by
# agent-core, recorded on DecisionResponse); shard tensors unchanged apart from the encoder's widths.
# Older protocols whose shards have the same tensors, read without being asked for: 15 (protocol 16 only added
# LEAF_EVALUATION_NETWORK, a new value of the search_leaf_evaluation column, 2026-11-28) and 16 (protocol 17 added the
# per-candidate search statistics; read_shard fills their columns for older shards).
COMPATIBLE_PROTOCOLS = (15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52)
# Shard layout (schema metadata shard_schema_version; agent-core ShardWriter.SHARD_SCHEMA_VERSION). A shard without it
# is 1. 2 (protocol 17): search_status, search_root_value, cand_visits, cand_q, cand_prior, search_tree_reuse,
# search_inherited_visits, kill_check (0 not checked, 1 none, 2 confirmed kill, 3 confirmed death), kill_check_approximate.
# 3 (protocol 18, Gumbel search): search_algorithm (0 no search, 1 UCB1, 2 Gumbel), search_gumbel_noise. Older shards
# read as UCB1 where search ran, no noise. Protocol 17 shards are read without being asked (the same tensors).
# Protocol 19 (Gumbel v2: v_mix and normalized Q, SearchRun.q_normalize) keeps shard schema 3; 18 is read as is.
# Protocol 20 (log record GameAborted) changes no shard column; 19 is read as is.
# Protocol 21 (Observation.combat_summary) changes no shard column either: the 17 combat features are new 'global'
# columns (encoder 6), named in the shard metadata; 20 is read as is (its encoder version still has to match).
# Protocol 22 (SearchRun.combat_leaf, 2026-11-29) changes no shard column; 21 is read as is.
# Protocol 23 (SearchHorizon NONE, the horizon lifted: a new value of search_horizon) changes no column; 22 is read as is.
# Protocol 24 (SearchSkipReason VALUE_NETWORK: pregame decisions by the value net, a new value of search_skip_reason,
# never a policy target) changes no column; 23 is read as is.
# Protocol 26 (2026-11-29 adapter audit: libraries listed in entity ID order, not their hidden real order) changes no
# shard column; 25 is read as is.
# 4 (protocol 25, encoder 7): attr_token, attr_string, attr_value (token attributes). Older shards have another encoder
# version and are refused anyway.
# 5 (protocol 27, 2026-11-29 pre-gen0 audit S3): the search settings that change the targets, per row (0 / NaN / empty
# without search): search_gumbel_k, search_c_visit, search_c_scale, search_q_normalize, search_combat_leaf (0 unspecified,
# 1 off, 2 forge-ai, 3 random), search_root_arms, search_copy_knowledge (audit B1: the copies observed what the real game
# does), search_leaf_model, search_leaf_model_sha256. Older shards get them as "not recorded": 0, NaN, empty (q_normalize
# then 1 where search ran from protocol 19 on is not assumed: unknown is 0). Protocols 25 and 26 are read as is.
# 6 (protocol 29, 2026-11-30 directive "처리량" item 3, budget randomization): search_status 4 (search ran on a reduced
# budget: value target only, never a policy target) and search_full_budget (the root's full budget; search_budget is the
# budget it got). Older shards read search_full_budget = search_budget, no reduced rows.
# 7 (protocol 30, mana payment A′): payment_format (1: a MANA_PAYMENT step of the A′ form). Older shards read 0.
# 8 (protocol 33): search_q_floor, search_q_floor_tree (the search's completed-Q normalizer floors; NaN without search).
# Older shards read 0 where a search ran (no floor existed), NaN elsewhere.
# 9 (protocol 35): search_node_key (0 not recorded or no search, 1 raw, 2 canonical, 3 tree reuse's key),
# search_depth_mean / search_depth_max (tree steps per backed-up simulation), search_simulations / search_failed_sims
# (simulations started, not backed up). Older shards read 0, NaN, 0, 0, 0. shards.search_health summarizes them. Older shards read 0.
# 10 (protocol 37): search_leaf_view (0 not recorded or no leaf network, 1 the seat asked at the leaf, 2 the root seat).
# Older shards read 0.
# 11 (protocol 40): search_prior_mix (the uniform share of the root's policy prior; NaN without search). Older shards read
# 0 where a search ran, NaN elsewhere.
# 12 (2026-12-04 audit-search F4, time-consistent value target): row_kind (0 a decision step, 1 a turn-boundary header:
# the seat's value-only request at a turn start, the search's horizon request; never a policy target) and game_turn
# (the observation's game turn, uncapped). Older shards read row_kind 0 and game_turn from the "turn" feature.
# 13 (protocol 41, 2026-12-06 subtree carry-over): search_carry (0 not recorded or no search, 1 carried, 2-8 why the
# search started afresh). Older shards read 0.
# 14 (protocol 43, 2026-12-07): mull_keep, mull_v6, mull_v5, mull_v4 (NaN elsewhere), mull_hands6/5/4 (0 elsewhere),
# mull_cached (0 no table, 1 computed, 2 the match's table reused). Older shards read NaN and 0.
# 15 (protocol 44, 2026-12-08): mull_explored (1 an exploration mulligan: the row is not a value target). Older shards
# read 0.
# 16 (protocol 48, 2026-12-13): search_common_deals (1 Gumbel arms compared on shared deals, 0 independent or no
# search). Older shards read 0.
# 17 (encoder 12 item 4, 2026-12-13): training-only life labels lbl_life_my_1 / _opp_1 / _my_2 / _opp_2 (life /20 at
# the next two game turns' starts, NaN unknown) and lbl_life_ended_1 / _2 (magicdosa.aux_labels). Older shards: NaN, 0.
# Also deck_feat (encoder 12 item 3, placement B: the hand prior per deck token, metadata deck_features).
# 18 (protocol 51, 2026-12-14, docs/match-value.md): search_leaf_value (0 not recorded, 1 game, 2 match) and
# search_match_leverage (the root's leverage with match value, 0 otherwise). Older shards read 0.
# 19 (2026-12-14 user decision "상대헤드는 넣고 지켜보자"): training-only opponent-head labels lbl_opp_next_kind / _card /
# _key, lbl_opp_hand_hidden, lbl_opp_hand_valid (magicdosa.aux_labels). Older shards: kind 0 (unknown), valid 0.
# Also (protocol 51, "측정에는 넣자", docs/value-shape.md, recording only): search_deals_n / _mean / _var / _below /
# _above / _extreme and cand_deals_n / _mean / _var, the spread of the root seat's per-deal simulation values (0 / NaN before).
# 20 (protocol 52, 2026-12-15): search_playout_max_requests (the turn playout's cap: 0 none, -1 no search, no turn playout
# or not recorded) and search_playout_cut_quiet (1: the capped playout was valued only with an empty stack). Older
# shards read -1 (never a guessed cap) and 0.
SHARD_SCHEMA_VERSION = 20
# Encoder 6 (2026-11-29, protocol 21): the combat summary columns at the end of 'global' (combat_known first).
# Encoder 7 (2026-11-29, protocol 25): decision-context token (kind 5), available-mana 'global' columns, current
# characteristics, mode multi-hot, potential casts, token fallback key, attribute lists (attr_*). docs/encoder.md.
# Encoder 8 (2026-11-30, protocol 28): opponent available-mana 'global' columns (opp_mana_*), graveyard aggregates on
# player tokens (gy_*), candidate outlooks (cmb_*: attack/block pairing, after_*: mana left after a cast).
# Encoder 9 (2026-12-01, protocol 30): token column paid_source (an object whose mana the payment has spent), candidate
# columns rest_* (the cost a payment step leaves) and life_cost.
# Encoder 10 (2026-12-02, protocol 32): rule-derived inputs, every column named e10_* (docs/encoder.md).
# Encoder 11 (2026-12-04, protocol 36): e11_* columns (docs/encoder.md "Encoder 11"); the token flag
# e11_selected_partner marks the other side of pairs chosen in earlier steps (blocked attackers).
# Encoder 12 (2026-12-13, protocol 49): match clock and score globals (e12_clock_*, e12_time_draw_value,
# e12_match_point_*, e12_last_game), abilities removed / granted-by tokens, choice-bound candidate columns, the
# opponent hand prior's globals (e12_hand_*; docs/encoder.md "Encoder 12").
# Encoder 13 (2026-12-14, user "그렇게해"): same layout; castable inputs (e10_castable, potential casts) respect static
# cast locks through Forge's own CantBeCast check, and protection adds the attribute keyword:protection:<from>.
# Encoder 14 (2026-12-18, provisional: the bundle waits for the user's approval): pass detail, candidate columns
# e14_pass_* (a pass on a stack refers to the top stack object's token, card and key; on an empty stack, the next
# step and whether the turn ends; docs/encoder.md "Encoder 14"). Models widen with `magicdosa.widen --features`.
ENCODER_VERSION = 14
# Older encoders whose shards read as is (read only, for training). None for encoder 14: encoder 12 and 13 shards
# lack the e14_pass_* columns and the pass candidates' references (docs/encoder.md "Encoder 14", open point).
COMPATIBLE_ENCODERS = ()
# 4 (2026-11-29): keyword:, counter: and type: strings for every Forge keyword, counter kind and type word.
# 5 (2026-11-30): keyword: strings for Forge's internal keywords too (Chapter, etbCounter, ETBReplacement,
# MayEffectFromOpeningHand, rule sentences): every name the card scripts can give (adapter KeywordNames).
# 6 (2026-11-30): Forge 2.0.17 (pin bb13cb2): keyword:prismatic and 21 new creature type words.
# 7 (2026-12-01): the four-deck lineup (Yawgmoth, Rakdos Midrange): their cards, ability keys, tokens and strings.
# 8 (2026-12-14, user "사이드 능력키 다 넣어"): the four 75s' sideboard keys found missing by random sideboarding
# (Ob Nixilis's casualty, the Devil token's ability, Voice of Victory's mobilize, keyword statics of deck cards;
# agent-core VocabCoverage and the coverage run's logs; protection keys with what they are from and the
# keyword:protection:<from> strings, encoder 13). Models widen with `magicdosa.widen --vocab`.
VOCAB_VERSION = 8
# Older vocabularies whose shards read as is: the vocabulary is append-only, so their indices mean the same entries
# (a key a shard of vocabulary 7 recorded as "not in the vocabulary" stays 2, whose row is where vocab 8's new rows
# start from).
COMPATIBLE_VOCABS = (7,)
# Play-network structure (inputs, layers, heads, outputs). Raise it whenever a checkpoint of the old structure can no
# longer be loaded or the ONNX contract changes. 1: generation-0 placeholder network (2026-11-26).
# 2 (2026-11-29, planning issue 4): one shared candidate-scoring head given the decision type, instead of 15 heads.
# 3 (2026-11-29, encoder 7): attribute inputs attr_token/attr_string/attr_value/attr_mask summed into the tokens.
# 4 (2026-12-13, encoder 12 item 3, placement B): ONNX input deck_feat, deck group 8 (the opponent's hand prior per
# card name), PlayEncoder.deck_feat and hand_mix.
# 5 (2026-12-14, match value at search leaves, docs/match-value.md): ONNX output match_value (the match-result head)
# when the network has the head, metadata match_head. Inputs unchanged: a model-4 checkpoint exports as model 5 as is.
# 6 (2026-12-16, user "고쳐"): the deck tokens are also summed per group, weighted by copies (Encoder.deck_sum_mix);
# the one mean over all groups could not tell my deck from the opponent's, main from sideboard, or 1 copy from 4.
# ONNX inputs and outputs unchanged. Older checkpoints load with the new part at zero output (model.upgrade_state).
MODEL_VERSION = 6
# checkpoint model versions a MODEL_VERSION network takes with the same outputs (model.upgrade_state adds model 6's
# zero-output part; finetune.check_checkpoint)
SAME_WEIGHTS_MODELS = (4, 5, 6)
# Match module (sideboarding) model, docs/sideboard-learning.md; agent-core SideboardModel.VERSION. Its own structure
# version: it is a separate ONNX file with its own inputs, not the play network.
# 1 (2026-12-18): inputs my_delta, my_main, opp_main [batch, vocab cards] and context [batch, 5]; outputs game_value,
# match_value.
# 2 (2026-12-18): my_delta split into my_in and my_out (inputs my_in, my_out, my_main, opp_main, context): a card has
# an effect put in and another taken out.
SIDEBOARD_MODEL_VERSION = 2
