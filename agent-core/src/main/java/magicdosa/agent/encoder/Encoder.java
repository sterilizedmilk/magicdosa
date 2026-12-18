package magicdosa.agent.encoder;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CandidateOutlook;
import magicdosa.protocol.v1.CombatPairing;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.CombatOutlook;
import magicdosa.protocol.v1.CombatSummary;
import magicdosa.protocol.v1.Counter;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.ColorSetMana;
import magicdosa.protocol.v1.DamageShare;
import magicdosa.protocol.v1.ManaUnit;
import magicdosa.protocol.v1.PotentialCast;
import magicdosa.protocol.v1.KeywordAbility;
import magicdosa.protocol.v1.Effect;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PassOutcome;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.PoolMana;
import magicdosa.protocol.v1.StackItem;
import magicdosa.protocol.v1.StackItemKind;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Observation and candidates of one decision request as tensors (encoder E1-E7; design: 관측 스키마, 행동 스키마). All
 * values are from the deciding seat's point of view: players are "mine" or not, entity IDs become token positions and
 * are never inputs themselves. Variable-length groups are flat lists; the feature names (and so the widths) are part of
 * the shard metadata, so Python batches the tensors without knowing how they were made.
 *
 * Derived features: the combat summary (encoder 6, {@link #COMBAT}) and the available mana (encoder 7, {@link #MANA}).
 * Encoder 7 (2026-11-29, design 관측·행동 "망 입력 목록"): the decision context as a token of its own ({@link #CONTEXT}),
 * potential casts, current characteristics, the chosen modes as a multi-hot, counters by kind and a token fallback key;
 * keywords, types and counters are an attribute list (token, vocabulary string, value) the network sums as embeddings.
 * Not in this version (deferred 2026-11-29): event history, granted abilities, choice constraints beyond min/max, pool
 * restrictions and persistence, designation kinds, belief, strategy labels, the number of refusals. Optional fields have
 * a "known" column; masking them for training is done in Python.
 */
public final class Encoder {
    // ---- feature layouts (names in order; Python reads them from the shard metadata) ----

    /**
     * Encoder 6 (protocol 21): the combat summary agent-core derives ({@code Observation.combat_summary},
     * {@code magicdosa.agent.search.CombatFeatures}). {@code combat_known} 0: no summary (all zero). Per side
     * ({@code my_atk_} the deciding seat attacking, {@code opp_atk_} the opponent attacking it): this turn's attack (1) or
     * the attacker's next turn (0), least and most damage to the defender (/20, as life), the same over the defender's
     * life (capped at 2), lethal (least damage >= life), and KillCheck's approximate flag. (Encoder 6-9 also had
     * {@code my_noncombat} and {@code my_lethal_with_noncombat}, Forge AI's estimate; encoder 10 has the damage reach,
     * {@code e10_*_reach_*}, instead.)
     */
    public static final List<String> COMBAT = List.of("combat_known", "my_atk_this_turn", "my_atk_min", "my_atk_max",
        "my_atk_min_ratio", "my_atk_max_ratio", "my_atk_lethal", "my_atk_approx", "opp_atk_this_turn", "opp_atk_min", "opp_atk_max", "opp_atk_min_ratio",
        "opp_atk_max_ratio", "opp_atk_lethal", "opp_atk_approx");

    /**
     * Encoder 7 (protocol 25): the deciding seat's available mana agent-core derives ({@code Observation.available_mana},
     * {@code magicdosa.agent.search.ManaFeatures}). {@code mana_known} 0: none (all zero). {@code mana_total} (/10), the
     * approximate flag, then for each non-empty set of colours (letters in WUBRG order) the most mana of those colours
     * together (/10; Hall's condition).
     */
    public static final List<String> MANA = manaNames();

    private static List<String> manaNames() {
        List<String> out = new ArrayList<>(List.of("mana_known", "mana_total", "mana_approx"));
        for (int set = 1; set < 32; set++) {
            out.add("mana_" + colorLetters(set).toLowerCase(java.util.Locale.ROOT));
        }
        return List.copyOf(out);
    }

    /**
     * Encoder 8 (protocol 28): the opponent's available mana from public information
     * ({@code Observation.opponent_available_mana}), as {@link #MANA} with {@code opp_} names.
     */
    public static final List<String> OPP_MANA = oppManaNames();

    private static List<String> oppManaNames() {
        List<String> out = new ArrayList<>();
        for (String m : manaNames()) {
            out.add("opp_" + m);
        }
        return List.copyOf(out);
    }

    /** The letters of a WUBRG bit set in WUBRG order (as ManaFeatures writes {@code ColorSetMana.colors}). */
    static String colorLetters(int set) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            if ((set & (1 << i)) != 0) {
                sb.append("WUBRG".charAt(i));
            }
        }
        return sb.toString();
    }

    /**
     * Encoder 10 (protocol 32, Observation.derived_inputs) global columns, all named {@code e10_*} (one ablation masks
     * them): the viewer's library (known; cards, lands and nonlands /60; the chance the next draw is a land; the top
     * card known).
     */
    static final List<String> E10_GLOBAL = List.of("e10_lib_known", "e10_lib_cards", "e10_lib_lands", "e10_lib_nonlands",
        "e10_land_next", "e10_next_known",
        // item 2: damage reach this turn, mine and the opponent's (known; combat least and most, burn, total least and
        // most /20; lethal confirmed (least total >= life) and possible (most total >= life); approximate)
        "e10_my_reach_known", "e10_my_reach_combat_min", "e10_my_reach_combat_max", "e10_my_reach_burn",
        "e10_my_reach_total_min", "e10_my_reach_total_max", "e10_my_reach_lethal_confirmed", "e10_my_reach_lethal_possible",
        "e10_my_reach_approx", "e10_opp_reach_known", "e10_opp_reach_combat_min", "e10_opp_reach_combat_max",
        "e10_opp_reach_burn", "e10_opp_reach_total_min", "e10_opp_reach_total_max", "e10_opp_reach_lethal_confirmed",
        "e10_opp_reach_lethal_possible", "e10_opp_reach_approx");

    /**
     * Encoder 11 (protocol 36) global columns, all named {@code e11_*}: additional combats added to this turn that have
     * not begun (known; count /2), and (item E9) each reach's margin over the defending player's life (total least and
     * most minus that life, /20, clipped to [-1, 1]; positive: lethal).
     */
    static final List<String> E11_GLOBAL = List.of("e11_extra_combats_known", "e11_extra_combats",
        "e11_my_reach_margin_min", "e11_my_reach_margin_max", "e11_opp_reach_margin_min", "e11_opp_reach_margin_max");

    /**
     * Encoder 12 (protocol 49) item 1, global: the match clock (MatchContext.clock: known; used share of the limit; this
     * turn's charge over the turn cap; ran out in this game; turns left before a time draw, 1 before it ran out; the
     * deciding seat's match result if this game ends drawn on time: 1 / 0.5 / 0) and the score's consequences (winning
     * this game wins the match; losing it loses the match; no game follows this one: game 3 or the clock ran out).
     */
    static final List<String> E12_CLOCK = List.of("e12_clock_known", "e12_clock_used", "e12_clock_turn_used",
        "e12_clock_expired", "e12_clock_turns_left", "e12_time_draw_value", "e12_match_point_me", "e12_match_point_opp",
        "e12_last_game");

    public static final List<String> GLOBAL = concat(concat(names(List.of("turn", "my_turn", "my_priority",
        "nobody_priority", "day", "night", "sel_min", "sel_max", "ordered", "game_number", "my_games_won", "opp_games_won",
        "on_the_play", "start_known", "acting_for_other", "effects_provided",
        // encoder 7 (protocol 25): what passing priority now leads to (GameGlobal.pass_outcome)
        "pass_resolves", "pass_opponent", "pass_advances"), "step_", 15, "type_", 15), COMBAT),
        concat(concat(concat(concat(MANA, OPP_MANA), E10_GLOBAL), E11_GLOBAL), concat(E12_CLOCK, HandPrior.GLOBAL)));

    /** Mode multi-hot columns: {@code mode_0} .. {@code mode_7}; mode_7 also holds every later mode. */
    static final int MODE_COLUMNS = 8;

    public static final List<String> TOKEN = concat(names(List.of(
        "mine", "life", "poison", "hand", "library", "lands_played", "mulligans", "pool_w", "pool_u", "pool_b", "pool_r",
        "pool_g", "pool_c", "designations", "player_counters", "spells_cast", "spells_cast_known", "controlled_by_other",
        // encoder 7 (protocol 25): land plays left this turn, the this-turn conditions the decks check
        "land_plays_left", "land_plays_unlimited", "land_plays_known", "cards_drawn", "cards_drawn_known",
        "left_battlefield", "left_battlefield_known",
        "face", "token", "copy", "face_down", "owner_mine", "position", "tapped", "sick", "power", "toughness",
        "power_known", "damage", "lib_from_top", "lib_from_bottom",
        "lib_group", "lib_known", "can_attack", "can_attack_known", "attached", "attacking", "blocking", "selected",
        "stack_pos", "sk_spell", "sk_activated", "sk_triggered", "x", "x_set", "ek_delayed", "ek_continuous",
        "ek_shield",
        // encoder 7
        "potential_cast", "token_fallback", "token_ordinal", "chars_known", "color_w", "color_u", "color_b", "color_r",
        "color_g", "colorless", "ctx_new_targets", "ctx_choice_x", "ctx_choice_other", "cost_known", "cost_w", "cost_u", "cost_b", "cost_r", "cost_g",
        "cost_c", "cost_generic", "cost_hybrid", "cost_phyrexian", "cost_x", "cost_total", "paid_w", "paid_u", "paid_b",
        "paid_r", "paid_g", "paid_c", "dmg_total", "dmg_remaining", "dmg_trample", "dmg_recipient", "dmg_lethal",
        "dmg_default",
        // encoder 7 (protocol 25): zone-entry and control-start turns, as turns ago (/10, capped at 1)
        "entered_known", "entered_turns_ago", "entered_this_turn", "entered_step", "control_known",
        "controlled_turns_ago"), "zone_", 10, "duration_", 7), concat(names(List.of(), "mode_", MODE_COLUMNS, "", 0),
        // encoder 8 (player tokens): the graveyard's size (/20), its distinct card types (/8; delirium is 4), its
        // instants and sorceries (/10), counted from the graveyard's objects (public)
        List.of("gy_size", "gy_types", "gy_instants_sorceries",
            // encoder 9 (protocol 30, mana payment A′): an object whose mana this payment has spent so far
            // (DecisionContext.paid_source_ids)
            "paid_source",
            // encoder 9 (planning N3): on the context token, what the payment has spent so far (/10)
            "paid_units", "paid_life", "paid_convoke",
            // encoder 10 (protocol 32, DerivedInputs.opponent_castable): on an opponent's hand card the viewer knows,
            // whether the opponent can pay for it now from its public mana (known, castable, approximate)
            "e10_castable_known", "e10_castable", "e10_castable_approx",
            // encoder 11 (protocol 36). E0: the other side of a pair an earlier step of this decision chose (the attacker
            // an already chosen blocker blocks, the player or planeswalker an already chosen attacker attacks).
            "e11_selected_partner",
            // E1: a plotted card in exile, and whether it may be cast now (it entered exile on an earlier turn)
            "e11_plotted", "e11_plot_ready",
            // E5: a creature attacked this turn (known); E6: an exiled card that returns when its host leaves (related to
            // the host as SOURCE); E7: a planeswalker's loyalty ability activated this turn (known)
            "e11_attacked", "e11_attacked_known", "e11_exiled_until", "e11_loyalty_used", "e11_loyalty_known",
            // E3, E4 (stack items): kicker payments (/3), optional costs paid (/4), can't be countered
            "e11_kicked", "e11_optional_costs", "e11_cant_be_countered",
            // E8 (player tokens): the top cards of the player's library it looked at since the last shuffle (known; /5)
            "e11_lib_top_known_set", "e11_lib_top_known",
            // encoder 12 item 2a (protocol 49): an effect removed some of the permanent's own abilities (Blood Moon);
            // how many permanents grant it a non-keyword ability now (/3; each related to it as SOURCE)
            "e12_abilities_removed", "e12_granted")));

    /**
     * Candidate columns. pool_* and pool_amount: the mana a POOL_MANA candidate spends or (encoder 7) a MANA_SOURCE
     * candidate makes; face (encoder 7): the card face a land play or a cast uses (/2); source_count (encoder 7): how
     * many identical sources a MANA_SOURCE candidate stands for (/10); optional_costs (encoder 7): how many optional
     * costs an option pays (/4). An option's colours or mana combination go in pool_*; what it names (protocol 25) in
     * the reference, card, key and string indices.
     */
    public static final List<String> CANDIDATE = List.of("x", "x_set", "option_index", "mana_ability", "keep", "play",
        "pay_life", "pool_w", "pool_u", "pool_b", "pool_r", "pool_g", "pool_c", "pool_amount", "done", "face",
        "source_count", "optional_costs",
        // encoder 8 (protocol 28, DecisionRequest.candidate_outlooks): an ATTACK or BLOCK candidate's pairing (known,
        // blockable alone, the attacker destroyed, the blocker destroyed, approximate), and a cast's or activation's
        // available mana once paid (known, total /10, approximate, then the most of each colour /10)
        "cmb_known", "cmb_blockable", "cmb_attacker_dies", "cmb_blocker_dies", "cmb_approx", "after_known", "after_total",
        "after_approx", "after_w", "after_u", "after_b", "after_r", "after_g",
        // encoder 9 (protocol 30, mana payment A′): a MANA_PAYMENT step's cost left after it (Candidate.cost_after: known,
        // coloured symbols by colour, generic, hybrid or Phyrexian, mana value; /10) and the life it costs (/10)
        "rest_known", "rest_w", "rest_u", "rest_b", "rest_r", "rest_g", "rest_c", "rest_generic", "rest_other",
        "rest_total", "life_cost", "spends_mana",
        // encoder 10 item 1 (protocol 32, CandidateOutlook.target): what the spell or ability being cast does to this
        // target (known, removed: dies or exiled, bounced: to hand or library, damage /10, a player's life change /10,
        // stopped, approximate)
        "e10_tgt_known", "e10_tgt_removed", "e10_tgt_bounced", "e10_tgt_damage", "e10_tgt_life", "e10_tgt_stopped",
        "e10_tgt_approx",
        // encoder 12 item 2b (protocol 49, CandidateOutlook.bound): a later step's bound this choice sets or meets
        // (known; need /5: the target's mana value or the sacrifice's bound; reachable: the payment can meet it or pay
        // this X; the spell's mana cost with this target /5; hits /10: what the later step may take with this choice,
        // and whether hits is set)
        "e12_bound_known", "e12_bound_need", "e12_bound_reachable", "e12_cost_after_target", "e12_x_hits",
        "e12_x_hits_known",
        // encoder 14 item 1 (pass detail, 2026-12-18 user "넘기기는 세분화할까 단 넘어가는건 의미가 완전 다른데"): what a
        // priority pass does, from the observation. Stack not empty: the top object that resolves once everyone passes
        // (the candidate also refers to its token, card and key), mine or not, its kind, the stack size /10. Empty stack:
        // the step that begins next and whether the turn ends. Either way, whether the opponent gets priority first.
        "e14_pass_stack", "e14_pass_top_mine", "e14_pass_top_spell", "e14_pass_top_triggered", "e14_pass_top_activated",
        "e14_pass_stack_size", "e14_pass_opp_first", "e14_pass_turn_ends", "e14_pass_next_untap", "e14_pass_next_upkeep",
        "e14_pass_next_draw", "e14_pass_next_main1", "e14_pass_next_begin_combat", "e14_pass_next_declare_attackers",
        "e14_pass_next_declare_blockers", "e14_pass_next_first_strike_damage", "e14_pass_next_combat_damage",
        "e14_pass_next_end_combat", "e14_pass_next_main2", "e14_pass_next_end", "e14_pass_next_cleanup");

    /**
     * Token kinds. CONTEXT (encoder 7): the spell or ability the decision is about ({@code DecisionContext}).
     * POTENTIAL (encoder 7): a spell or ability the seat could pay for with more mana made ({@code potential_casts}),
     * card and key, related to its source token.
     */
    public static final int PLAYER = 1, OBJECT = 2, STACK = 3, EFFECT = 4, CONTEXT = 5, POTENTIAL = 6;
    /** CHOSEN (encoder 7): a value a permanent chose (a card name as the card index, a type attribute, a colour). */
    public static final int CHOSEN = 7;
    /** Relation kinds (E2). */
    public static final int ATTACHED = 1, ATTACKS = 2, BLOCKS = 3, TARGETS = 4, SOURCE = 5, AFFECTS = 6;
    /** Deck token groups (E3). */
    public static final int MY_CURRENT = 1, MY_SIDEBOARD = 2, OPP_MAIN = 3, OPP_SIDEBOARD = 4, OPP_SEEN_EARLIER = 5,
        MY_REMAINING = 6, OPP_REMAINING = 7;
    /**
     * Encoder 12 item 3, placement B (user 12-13): the opponent's hand prior, one deck token per card name it may still
     * hold (card index = the name, count = the copies not yet seen), its {@link HandPrior#COLUMNS} in {@code deckFeat}.
     */
    public static final int OPP_HAND_PRIOR = 8;
    /** Feature columns of a deck token ({@code deck_feat}; zero for every group but {@link #OPP_HAND_PRIOR}). */
    public static final List<String> DECK = HandPrior.COLUMNS;
    /** Candidate kind of the "done" step candidate (Q9); others are Candidate.ActionCase numbers. */
    public static final int DONE = 31;

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return List.copyOf(out);
    }

    private static List<String> names(List<String> base, String p1, int n1, String p2, int n2) {
        List<String> out = new ArrayList<>(base);
        for (int i = 0; i < n1; i++) {
            out.add(p1 + i);
        }
        for (int i = 0; i < n2; i++) {
            out.add(p2 + i);
        }
        return List.copyOf(out);
    }

    private static final Map<String, Integer> T = index(TOKEN);
    private static final Map<String, Integer> G = index(GLOBAL);
    private static final Map<String, Integer> C = index(CANDIDATE);

    private static Map<String, Integer> index(List<String> names) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < names.size(); i++) {
            m.put(names.get(i), i);
        }
        return m;
    }

    /** One request, encoded; a training sample adds the step (candidates, chosen, selected tokens) and labels. */
    public record Encoded(float[] global, int[] tokenKind, int[] tokenCard, int[] tokenKey, float[] tokenFeat,
                          int[] attrToken, int[] attrString, float[] attrValue, int[] relSrc, int[] relDst, int[] relKind, int[] deckCard, int[] deckCount, int[] deckGroup,
                          float[] deckFeat, int[] candKind, int[] candRef0, int[] candRef1, int[] candCard, int[] candKey, int[] candString,
                          float[] candFeat, Map<Long, Integer> tokenOfEntity, Map<Integer, Integer> tokenOfPlayer) {}

    private final Vocab vocab;

    public Encoder(Vocab vocab) {
        this.vocab = vocab;
    }

    public Vocab vocab() {
        return vocab;
    }

    public Encoded encode(DecisionRequest q) {
        Observation o = q.getObservation();
        int me = q.getSeat();
        // tokens
        List<Integer> kind = new ArrayList<>(), card = new ArrayList<>(), key = new ArrayList<>();
        List<float[]> feat = new ArrayList<>();
        List<Integer> attrTok = new ArrayList<>(), attrStr = new ArrayList<>();
        List<Float> attrVal = new ArrayList<>();
        Map<Long, Integer> ofEntity = new HashMap<>();
        Map<Integer, Integer> ofPlayer = new HashMap<>();
        for (PlayerState p : o.getPlayersList()) {
            float[] f = new float[TOKEN.size()];
            f[T.get("mine")] = p.getSeat() == me ? 1 : 0;
            f[T.get("life")] = p.getLife() / 20f;
            f[T.get("hand")] = p.getHandSize() / 10f;
            f[T.get("library")] = p.getLibrarySize() / 60f;
            f[T.get("lands_played")] = p.getLandsPlayedThisTurn();
            f[T.get("mulligans")] = p.getMulligans() / 7f;
            for (Counter c : p.getCountersList()) {
                if (c.getKind().equals("poison")) {
                    f[T.get("poison")] = c.getCount() / 10f;
                } else {
                    f[T.get("player_counters")] += c.getCount() / 10f;
                }
                // encoder 7: each kind as an attribute of the player token (energy, experience, ...)
                attr(attrTok, attrStr, attrVal, kind.size(), "counter:" + c.getKind(), c.getCount() / 10f);
            }
            for (PoolMana m : p.getManaPoolList()) {
                Integer i = T.get("pool_" + m.getColor().toLowerCase());
                if (i != null) {
                    f[i] += m.getAmount() / 10f;
                }
            }
            f[T.get("designations")] = p.getDesignationsCount() / 5f;
            f[T.get("spells_cast")] = p.getSpellsCastThisTurn() / 10f;
            f[T.get("spells_cast_known")] = p.hasSpellsCastThisTurn() ? 1 : 0;
            f[T.get("controlled_by_other")] = p.hasControlledBySeat() && p.getControlledBySeat() != p.getSeat() ? 1 : 0;
            if (p.hasMaxLandPlaysThisTurn()) {
                f[T.get("land_plays_known")] = 1;
                f[T.get("land_plays_left")] = Math.max(0, p.getMaxLandPlaysThisTurn() - p.getLandsPlayedThisTurn()) / 3f;
            }
            f[T.get("land_plays_unlimited")] = p.getLandPlaysUnlimited() ? 1 : 0;
            if (p.hasCardsDrawnThisTurn()) {
                f[T.get("cards_drawn_known")] = 1;
                f[T.get("cards_drawn")] = Math.min(10, p.getCardsDrawnThisTurn()) / 5f;
            }
            if (p.hasPermanentLeftBattlefieldThisTurn()) {
                f[T.get("left_battlefield_known")] = 1;
                f[T.get("left_battlefield")] = p.getPermanentLeftBattlefieldThisTurn() ? 1 : 0;
            }
            if (p.hasLibraryTopKnownToOwner()) { // encoder 11 item E8
                f[T.get("e11_lib_top_known_set")] = 1;
                f[T.get("e11_lib_top_known")] = Math.min(10, p.getLibraryTopKnownToOwner()) / 5f;
            }
            graveyard(f, o, p.getSeat());
            ofPlayer.put(p.getSeat(), kind.size());
            add(kind, card, key, feat, PLAYER, Vocab.PAD, Vocab.PAD, f);
            for (var d : p.getDesignationsList()) {
                vocab.of(Vocab.Kind.STRING, "designation:" + d.getName()); // vocabulary coverage
            }
        }
        Map<Long, magicdosa.protocol.v1.OpponentCastable> castable = new HashMap<>(); // encoder 10 item 4
        o.getDerivedInputs().getOpponentCastableList().forEach(x -> castable.put(x.getId(), x));
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() == Zone.ZONE_LIBRARY && !g.hasLibraryPosition() && g.getOracleId().isEmpty()) {
                continue; // E3: an unknown library card is not a token, it is part of the remaining composition
            }
            if (g.getZone() == Zone.ZONE_STACK) {
                continue; // a spell on the stack is its stack item's token
            }
            float[] f = new float[TOKEN.size()];
            f[T.get("mine")] = g.getControllerSeat() == me ? 1 : 0;
            f[T.get("zone_" + Math.min(9, g.getZoneValue()))] = 1;
            f[T.get("face")] = g.getFace() / 2f;
            f[T.get("token")] = g.getToken() ? 1 : 0;
            f[T.get("copy")] = g.getCopy() ? 1 : 0;
            f[T.get("face_down")] = g.getFaceDown() ? 1 : 0;
            var oc = castable.get(g.getId());
            if (oc != null) {
                f[T.get("e10_castable_known")] = 1;
                f[T.get("e10_castable")] = oc.getCastable() ? 1 : 0;
                f[T.get("e10_castable_approx")] = oc.getApproximate() ? 1 : 0;
            }
            f[T.get("owner_mine")] = g.getOwnerSeat() == me ? 1 : 0;
            f[T.get("position")] = g.hasPosition() ? g.getPosition() / 60f : 0;
            f[T.get("tapped")] = g.getTapped() ? 1 : 0;
            f[T.get("sick")] = g.getSummoningSick() ? 1 : 0;
            if (g.hasPower()) {
                f[T.get("power")] = g.getPower() / 10f;
                f[T.get("toughness")] = g.getToughness() / 10f;
                f[T.get("power_known")] = 1;
            }
            f[T.get("damage")] = g.getDamage() / 10f;
            int now = o.getGame().getTurn();
            if (g.hasEnteredTurn()) {
                f[T.get("entered_known")] = 1;
                f[T.get("entered_turns_ago")] = Math.min(10, Math.max(0, now - g.getEnteredTurn())) / 10f;
                f[T.get("entered_this_turn")] = g.getEnteredTurn() == now ? 1 : 0;
                if (g.hasEnteredStep() && g.getEnteredTurn() == now) {
                    f[T.get("entered_step")] = g.getEnteredStepValue() / 14f;
                }
            }
            if (g.hasControlledSinceTurn()) {
                f[T.get("control_known")] = 1;
                f[T.get("controlled_turns_ago")] = Math.min(10, Math.max(0, now - g.getControlledSinceTurn())) / 10f;
            }
            int self = kind.size(); // this object's token
            for (Counter c : g.getCountersList()) {
                attr(attrTok, attrStr, attrVal, self, "counter:" + c.getKind(), c.getCount() / 10f);
            }
            if (g.hasCharacteristics()) {
                var ch = g.getCharacteristics();
                f[T.get("chars_known")] = 1;
                for (String col : ch.getColorsList()) {
                    Integer i = T.get("color_" + col.toLowerCase(java.util.Locale.ROOT));
                    if (i != null) {
                        f[i] = 1;
                    }
                }
                f[T.get("colorless")] = ch.getColorsCount() == 0 ? 1 : 0;
                for (String t : ch.getTypesList()) {
                    attr(attrTok, attrStr, attrVal, self, "type:" + t, 1f);
                }
                for (KeywordAbility kw : ch.getKeywordsList()) {
                    attr(attrTok, attrStr, attrVal, self, "keyword:" + kw.getName(), 1f);
                    if (kw.getName().equals("protection") && kw.getParamsCount() > 0) {
                        // encoder 13: what it is protected from (Sanctifier en-Vec's black and red, Yawgmoth's Humans)
                        attr(attrTok, attrStr, attrVal, self, "keyword:protection:" + String.join(":", kw.getParamsList()), 1f);
                    }
                }
            }
            int objKey = Vocab.PAD;
            if (g.getToken() && g.getOracleId().isEmpty() && g.hasTokenFallback()) {
                // Q3: a token with no Scryfall token card is named by the ability that made it and its place in that
                // ability's token list (encoder 7; before, it looked like a hidden card)
                f[T.get("token_fallback")] = 1;
                f[T.get("token_ordinal")] = g.getTokenFallback().getOrdinal() / 5f;
                objKey = vocab.ability(g.getTokenFallback().getCreatedBy());
            }
            if (g.hasLibraryPosition()) {
                var lp = g.getLibraryPosition();
                f[T.get("lib_known")] = 1;
                // (place + 1) / 60: the top card (from_top 0) and the bottom card (from_bottom 0) differ (audit logs 4)
                if (lp.hasFromTop()) {
                    f[T.get("lib_from_top")] = (lp.getFromTop() + 1) / 60f;
                } else if (lp.hasFromBottom()) {
                    f[T.get("lib_from_bottom")] = (lp.getFromBottom() + 1) / 60f;
                } else {
                    f[T.get("lib_group")] = lp.getBottomGroup().getSize() / 10f;
                }
            }
            if (g.hasCanAttack()) {
                f[T.get("can_attack")] = g.getCanAttack() ? 1 : 0;
                f[T.get("can_attack_known")] = 1;
            }
            f[T.get("attached")] = g.getAttachedToId() != 0 ? 1 : 0;
            // encoder 11 (protocol 36)
            if (g.getPlotted()) { // E1
                f[T.get("e11_plotted")] = 1;
                f[T.get("e11_plot_ready")] = g.hasEnteredTurn() && g.getEnteredTurn() < now ? 1 : 0;
            }
            if (g.hasAttackedThisTurn()) { // E5
                f[T.get("e11_attacked_known")] = 1;
                f[T.get("e11_attacked")] = g.getAttackedThisTurn() ? 1 : 0;
            }
            f[T.get("e11_exiled_until")] = g.getExiledUntilLeavesId() != 0 ? 1 : 0; // E6
            f[T.get("e12_abilities_removed")] = g.getAbilitiesRemoved() ? 1 : 0; // encoder 12 item 2a
            f[T.get("e12_granted")] = Math.min(3, g.getGrantedByIdsCount()) / 3f;
            if (g.hasLoyaltyActivatedThisTurn()) { // E7
                f[T.get("e11_loyalty_known")] = 1;
                f[T.get("e11_loyalty_used")] = g.getLoyaltyActivatedThisTurn() ? 1 : 0;
            }
            ofEntity.put(g.getId(), kind.size());
            add(kind, card, key, feat, OBJECT, f[T.get("token_fallback")] > 0 ? Vocab.PAD : objectCard(g), objKey, f);
        }
        // chosen values (encoder 7, protocol 25): a token each, related to the permanent that chose it
        List<int[]> chosenOf = new ArrayList<>();
        for (GameObject g : o.getObjectsList()) {
            Integer owner = ofEntity.get(g.getId());
            if (owner == null) {
                continue;
            }
            for (var cv : g.getChosenList()) {
                float[] f = new float[TOKEN.size()];
                f[T.get("mine")] = feat.get(owner)[T.get("mine")];
                int c = Vocab.PAD;
                int self = kind.size();
                switch (cv.getValueCase()) {
                    case ORACLE_ID -> c = vocab.card(cv.getOracleId());
                    case TYPE -> attr(attrTok, attrStr, attrVal, self, "type:" + cv.getType(), 1f);
                    case COLOR -> {
                        Integer i = T.get("color_" + cv.getColor().toLowerCase(java.util.Locale.ROOT));
                        if (i != null) {
                            f[i] = 1;
                        }
                    }
                    default -> { }
                }
                chosenOf.add(new int[] {self, owner});
                add(kind, card, key, feat, CHOSEN, c, Vocab.PAD, f);
            }
        }
        for (int i = 0; i < o.getStackCount(); i++) {
            StackItem s = o.getStack(i);
            float[] f = new float[TOKEN.size()];
            f[T.get("mine")] = s.getControllerSeat() == me ? 1 : 0;
            f[T.get("zone_" + Zone.ZONE_STACK_VALUE)] = 1;
            f[T.get("stack_pos")] = i / 10f;
            f[T.get(s.getKind() == StackItemKind.STACK_ITEM_KIND_SPELL ? "sk_spell"
                : s.getKind() == StackItemKind.STACK_ITEM_KIND_TRIGGERED ? "sk_triggered" : "sk_activated")] = 1;
            if (s.hasX()) {
                f[T.get("x")] = s.getX() / 10f;
                f[T.get("x_set")] = 1;
            }
            modes(f, s.getModesList());
            f[T.get("copy")] = s.getCopyOfId() != 0 ? 1 : 0;
            if (s.hasSpell()) {
                f[T.get("face")] = s.getSpell().getCard().getFace() / 2f; // encoder 7: adventure / MDFC back face
            }
            // encoder 11 items E3, E4
            int kicked = 0;
            for (String oc : s.getOptionalCostsList()) {
                kicked += oc.startsWith("kicker") || oc.equals("multikicker") ? 1 : 0;
            }
            f[T.get("e11_kicked")] = Math.min(3, kicked) / 3f;
            f[T.get("e11_optional_costs")] = Math.min(4, s.getOptionalCostsCount()) / 4f;
            f[T.get("e11_cant_be_countered")] = s.getCantBeCountered() ? 1 : 0;
            int c = s.hasSpell() ? vocab.card(s.getSpell().getCard().getOracleId()) : Vocab.PAD;
            int k = s.hasAbility() ? vocab.ability(s.getAbility())
                : s.hasSpell() && s.getSpell().hasCastMethod() ? vocab.ability(s.getSpell().getCastMethod()) : Vocab.PAD;
            ofEntity.put(s.getId(), kind.size());
            add(kind, card, key, feat, STACK, c, k, f);
        }
        for (Effect e : o.getEffectsList()) {
            float[] f = new float[TOKEN.size()];
            f[T.get("mine")] = e.getControllerSeat() == me ? 1 : 0;
            f[T.get(switch (e.getKind()) {
                case EFFECT_KIND_DELAYED_TRIGGER -> "ek_delayed";
                case EFFECT_KIND_SHIELD -> "ek_shield";
                default -> "ek_continuous";
            })] = 1;
            f[T.get("duration_" + Math.min(6, e.getDurationValue()))] = 1;
            ofEntity.put(e.getId(), kind.size());
            add(kind, card, key, feat, EFFECT, Vocab.PAD, vocab.ability(e.getAbility()), f);
        }
        // the decision context (encoder 7)
        int ctxToken = -1;
        DecisionContext x = q.getContext();
        if (hasContext(x)) {
            float[] f = new float[TOKEN.size()];
            Integer src = x.getSourceId() == 0 ? null : ofEntity.get(x.getSourceId());
            if (src != null) {
                f[T.get("mine")] = feat.get(src)[T.get("mine")];
            }
            if (x.hasX()) {
                f[T.get("x")] = x.getX() / 10f;
                f[T.get("x_set")] = 1;
            }
            modes(f, x.getModesList());
            f[T.get("ctx_new_targets")] = x.getNewTargets() ? 1 : 0;
            // what an announced number is (protocol 25): X, or a number of the card's own (March's exile count)
            if (!x.getChoiceKind().isEmpty()) {
                f[T.get(x.getChoiceKind().equals("x") ? "ctx_choice_x" : "ctx_choice_other")] = 1;
            }
            if (x.hasSpell()) {
                f[T.get("face")] = x.getSpell().getCard().getFace() / 2f;
            }
            manaCost(f, x.getManaCost());
            for (ManaUnit m : x.getPaidList()) {
                Integer i = T.get("paid_" + m.getColor().toLowerCase(java.util.Locale.ROOT));
                if (i != null) {
                    f[i] += m.getAmount() / 10f;
                }
            }
            if (x.hasDamage()) {
                f[T.get("dmg_total")] = x.getDamage().getTotal() / 10f;
                f[T.get("dmg_remaining")] = x.getDamage().getRemaining() / 10f;
                f[T.get("dmg_trample")] = x.getDamage().getTrample() ? 1 : 0;
            }
            int c = x.hasSpell() ? vocab.card(x.getSpell().getCard().getOracleId()) : Vocab.PAD;
            int k = x.hasAbility() ? vocab.ability(x.getAbility())
                : x.hasSpell() && x.getSpell().hasCastMethod() ? vocab.ability(x.getSpell().getCastMethod()) : Vocab.PAD;
            ctxToken = kind.size();
            add(kind, card, key, feat, CONTEXT, c, k, f);
            f[T.get("paid_units")] = x.getPaidManaUnits() / 10f; // encoder 9
            f[T.get("paid_life")] = x.getPaidLife() / 10f;
            f[T.get("paid_convoke")] = x.getPaidConvoke() / 10f;
            for (long id : x.getPaidSourceIdsList()) {
                mark(feat, ofEntity.get(id), "paid_source"); // encoder 9
            }
            if (x.hasDamage()) {
                mark(feat, ref(x.getDamage().getRecipient(), ofEntity, ofPlayer), "dmg_recipient");
                for (DamageShare d : x.getDamage().getLethalList()) {
                    set(feat, ref(d.getTo(), ofEntity, ofPlayer), "dmg_lethal", d.getAmount() / 10f);
                }
                for (DamageShare d : x.getDamage().getEngineDefaultList()) {
                    set(feat, ref(d.getTo(), ofEntity, ofPlayer), "dmg_default", d.getAmount() / 10f);
                }
            }
        }
        List<int[]> potentialOf = new ArrayList<>(); // (potential token, source token)
        for (PotentialCast pc : o.getPotentialCastsList()) {
            Integer src = ofEntity.get(pc.getSourceId());
            mark(feat, src, "potential_cast");
            float[] f = new float[TOKEN.size()];
            f[T.get("mine")] = 1; // the viewer's own (protocol: potential_casts are the viewer's)
            int c = pc.hasSpell() ? vocab.card(pc.getSpell().getCard().getOracleId()) : Vocab.PAD;
            int k = pc.hasAbility() ? vocab.ability(pc.getAbility())
                : pc.hasSpell() && pc.getSpell().hasCastMethod() ? vocab.ability(pc.getSpell().getCastMethod()) : Vocab.PAD;
            if (pc.hasSpell()) {
                f[T.get("face")] = pc.getSpell().getCard().getFace() / 2f;
            }
            if (src != null) {
                potentialOf.add(new int[] {kind.size(), src});
            }
            add(kind, card, key, feat, POTENTIAL, c, k, f);
        }
        // relations
        List<int[]> rel = new ArrayList<>();
        for (GameObject g : o.getObjectsList()) {
            relate(rel, ofEntity, ofPlayer, g.getId(), ObjectRef.newBuilder().setEntityId(g.getAttachedToId()).build(), ATTACHED);
            if (g.getExiledUntilLeavesId() != 0) { // encoder 11 item E6: the exiled card and the host it returns from
                relate(rel, ofEntity, ofPlayer, g.getId(), ObjectRef.newBuilder().setEntityId(g.getExiledUntilLeavesId()).build(), SOURCE);
            }
            for (long granter : g.getGrantedByIdsList()) { // encoder 12 item 2a: the permanent and what grants it an ability
                relate(rel, ofEntity, ofPlayer, g.getId(), ObjectRef.newBuilder().setEntityId(granter).build(), SOURCE);
            }
        }
        if (o.hasCombat()) {
            for (var a : o.getCombat().getAttacksList()) {
                relate(rel, ofEntity, ofPlayer, a.getAttackerId(), a.getDefender(), ATTACKS);
                mark(feat, ofEntity.get(a.getAttackerId()), "attacking");
            }
            for (var b : o.getCombat().getBlocksList()) {
                relate(rel, ofEntity, ofPlayer, b.getBlockerId(), ObjectRef.newBuilder().setEntityId(b.getAttackerId()).build(), BLOCKS);
                mark(feat, ofEntity.get(b.getBlockerId()), "blocking");
            }
        }
        for (StackItem s : o.getStackList()) {
            for (ObjectRef t : s.getTargetsList()) {
                relate(rel, ofEntity, ofPlayer, s.getId(), t, TARGETS);
            }
            if (s.getSourceId() != s.getId()) {
                relate(rel, ofEntity, ofPlayer, s.getId(), ObjectRef.newBuilder().setEntityId(s.getSourceId()).build(), SOURCE);
            }
            if (s.getEffectId() != 0) { // encoder 7: a delayed trigger and the effect it was registered as
                relate(rel, ofEntity, ofPlayer, s.getId(), ObjectRef.newBuilder().setEntityId(s.getEffectId()).build(), SOURCE);
            }
        }
        for (Effect e : o.getEffectsList()) {
            for (ObjectRef a : e.getAffectedList()) {
                relate(rel, ofEntity, ofPlayer, e.getId(), a, AFFECTS);
            }
            if (e.getSourceId() != 0) { // encoder 7: the object that created it
                relate(rel, ofEntity, ofPlayer, e.getId(), ObjectRef.newBuilder().setEntityId(e.getSourceId()).build(), SOURCE);
            }
        }
        for (int[] p : potentialOf) {
            rel.add(new int[] {p[0], p[1], SOURCE});
        }
        for (int[] p : chosenOf) {
            rel.add(new int[] {p[0], p[1], SOURCE});
        }
        if (ctxToken >= 0) {
            Integer src = x.getSourceId() == 0 ? null : ofEntity.get(x.getSourceId());
            if (src != null) {
                rel.add(new int[] {ctxToken, src, SOURCE});
            }
            for (ObjectRef t : x.getTargetsList()) {
                Integer dst = ref(t, ofEntity, ofPlayer);
                if (dst != null) {
                    rel.add(new int[] {ctxToken, dst, TARGETS});
                }
            }
        }
        // deck tokens (E3), then the opponent's hand prior per name (encoder 12 item 3, placement B)
        List<int[]> deck = new ArrayList<>();
        decks(o, me, deck);
        HandPrior.Prior prior = HandPrior.of(o, me, vocab);
        int plain = deck.size();
        for (HandPrior.Name nm : prior.names()) {
            deck.add(new int[] {nm.card(), Math.round(nm.feat()[0] * 4), OPP_HAND_PRIOR});
        }
        float[] deckFeat = new float[deck.size() * DECK.size()];
        for (int i = 0; i < prior.names().size(); i++) {
            System.arraycopy(prior.names().get(i).feat(), 0, deckFeat, (plain + i) * DECK.size(), DECK.size());
        }
        // candidates
        int n = q.getCandidatesCount();
        int[] ck = new int[n], r0 = new int[n], r1 = new int[n], cc = new int[n], ckey = new int[n], cs = new int[n];
        float[] cf = new float[n * CANDIDATE.size()];
        for (int i = 0; i < n; i++) {
            candidate(q.getCandidates(i), i, ofEntity, ofPlayer, ck, r0, r1, cc, ckey, cs, cf);
            if (q.getCandidates(i).hasPass() && q.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                pass(o, me, i, ofEntity, r0, cc, ckey, cf); // encoder 14 item 1
            }
        }
        for (CandidateOutlook co : q.getCandidateOutlooksList()) {
            if (co.getIndex() < n) {
                outlook(cf, co.getIndex() * CANDIDATE.size(), co); // encoder 8
            }
        }
        float[] av = new float[attrVal.size()];
        for (int i = 0; i < av.length; i++) {
            av[i] = attrVal.get(i);
        }
        return new Encoded(global(q, prior), ints(kind), ints(card), ints(key), floats(feat, TOKEN.size()),
            ints(attrTok), ints(attrStr), av, col(rel, 0), col(rel, 1), col(rel, 2), col(deck, 0), col(deck, 1), col(deck, 2),
            deckFeat, ck, r0, r1, cc, ckey, cs, cf, ofEntity, ofPlayer);
    }

    /** Card types delirium counts (CR 205.2a; Forge's type words). */
    static final java.util.Set<String> CARD_TYPES = java.util.Set.of("Artifact", "Battle", "Creature", "Enchantment",
        "Instant", "Kindred", "Tribal", "Land", "Planeswalker", "Sorcery");

    /** Encoder 8: the player's graveyard size, distinct card types and instants and sorceries. */
    private static void graveyard(float[] f, Observation o, int seat) {
        int size = 0;
        int spells = 0;
        java.util.Set<String> types = new java.util.HashSet<>();
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() != Zone.ZONE_GRAVEYARD || g.getOwnerSeat() != seat) {
                continue;
            }
            size++;
            boolean spell = false;
            for (String t : g.getCharacteristics().getTypesList()) {
                if (CARD_TYPES.contains(t)) {
                    types.add(t.equals("Tribal") ? "Kindred" : t);
                }
                spell |= t.equals("Instant") || t.equals("Sorcery");
            }
            spells += spell ? 1 : 0;
        }
        f[T.get("gy_size")] = Math.min(40, size) / 20f;
        f[T.get("gy_types")] = types.size() / 8f;
        f[T.get("gy_instants_sorceries")] = Math.min(20, spells) / 10f;
    }

    private int objectCard(GameObject g) {
        if (!g.getOracleId().isEmpty()) {
            return vocab.card(g.getOracleId());
        }
        return Vocab.HIDDEN; // a hidden card, or a token without a Scryfall token (Q3 fallback: its key is in tokenKey)
    }

    private static void add(List<Integer> kind, List<Integer> card, List<Integer> key, List<float[]> feat, int k, int c,
                            int ky, float[] f) {
        kind.add(k);
        card.add(c);
        key.add(ky);
        feat.add(f);
    }

    private static void mark(List<float[]> feat, Integer token, String name) {
        set(feat, token, name, 1);
    }

    private static void set(List<float[]> feat, Integer token, String name, float v) {
        if (token != null) {
            feat.get(token)[T.get(name)] = v;
        }
    }

    /** One attribute of a token: a vocabulary string (keyword, type, counter kind) with a value, summed by the network. */
    private void attr(List<Integer> tok, List<Integer> str, List<Float> val, int token, String s, float v) {
        tok.add(token);
        str.add(vocab.of(Vocab.Kind.STRING, s));
        val.add(v);
    }

    /** Chosen mode indices as a multi-hot (mode_7 also holds later modes). */
    private static void modes(float[] f, List<Integer> modes) {
        for (int m : modes) {
            f[T.get("mode_" + Math.min(MODE_COLUMNS - 1, Math.max(0, m)))] = 1;
        }
    }

    private static boolean hasContext(DecisionContext x) {
        return x.getSourceId() != 0 || x.getKeyCase() != DecisionContext.KeyCase.KEY_NOT_SET || x.hasDamage()
            || !x.getManaCost().isEmpty() || x.getTargetsCount() > 0 || x.getModesCount() > 0 || x.hasX()
            || x.getPaidCount() > 0 || x.getNewTargets() || x.getPaidSourceIdsCount() > 0;
    }

    private static final java.util.regex.Pattern SYMBOL = java.util.regex.Pattern.compile("\\{([^}]*)}");

    /**
     * The remaining mana cost ({@code DecisionContext.mana_cost}, printed symbols such as "{X}{1}{R}{W/U}") per kind:
     * coloured symbols by colour, the generic amount, hybrid and Phyrexian symbols counted (their colours are not split
     * out), X symbols, and the mana value of what is left (X as 0). All /10.
     */
    static void manaCost(float[] f, String cost) {
        if (cost.isEmpty()) {
            return;
        }
        f[T.get("cost_known")] = 1;
        java.util.regex.Matcher m = SYMBOL.matcher(cost);
        float total = 0;
        while (m.find()) {
            String s = m.group(1).toUpperCase(java.util.Locale.ROOT);
            if (s.matches("\\d+")) {
                f[T.get("cost_generic")] += Integer.parseInt(s) / 10f;
                total += Integer.parseInt(s);
            } else if (s.equals("X")) {
                f[T.get("cost_x")] += 0.1f;
            } else if (s.contains("/")) {
                f[T.get(s.contains("P") ? "cost_phyrexian" : "cost_hybrid")] += 0.1f;
                total += s.startsWith("2/") ? 2 : 1;
            } else if (s.length() == 1 && "WUBRGC".contains(s)) {
                f[T.get("cost_" + s.toLowerCase(java.util.Locale.ROOT))] += 0.1f;
                total += 1;
            } else {
                f[T.get("cost_generic")] += 0.1f; // snow and other one-mana symbols
                total += 1;
            }
        }
        f[T.get("cost_total")] = total / 10f;
    }

    /** encoder 9: a payment step's cost left after it ({@code Candidate.cost_after}; "" = nothing left) in rest_*. */
    static void restCost(float[] cf, int base, String cost) {
        cf[base + C.get("rest_known")] = 1;
        java.util.regex.Matcher m = SYMBOL.matcher(cost);
        float total = 0;
        while (m.find()) {
            String s = m.group(1).toUpperCase(java.util.Locale.ROOT);
            if (s.matches("\\d+")) {
                cf[base + C.get("rest_generic")] += Integer.parseInt(s) / 10f;
                total += Integer.parseInt(s);
            } else if (s.equals("X")) {
                continue;
            } else if (s.contains("/")) {
                cf[base + C.get("rest_other")] += 0.1f;
                total += s.startsWith("2/") ? 2 : 1;
            } else if (s.length() == 1 && "WUBRGC".contains(s)) {
                cf[base + C.get("rest_" + s.toLowerCase(java.util.Locale.ROOT))] += 0.1f;
                total += 1;
            } else {
                cf[base + C.get("rest_generic")] += 0.1f;
                total += 1;
            }
        }
        cf[base + C.get("rest_total")] = total / 10f;
    }

    private static void relate(List<int[]> rel, Map<Long, Integer> ofEntity, Map<Integer, Integer> ofPlayer, long from,
                               ObjectRef to, int kind) {
        Integer src = ofEntity.get(from);
        Integer dst = to.hasPlayerSeat() ? ofPlayer.get(to.getPlayerSeat()) : ofEntity.get(to.getEntityId());
        if (src != null && dst != null) {
            rel.add(new int[] {src, dst, kind});
        }
    }

    private Integer ref(ObjectRef r, Map<Long, Integer> ofEntity, Map<Integer, Integer> ofPlayer) {
        return r.hasPlayerSeat() ? ofPlayer.get(r.getPlayerSeat()) : ofEntity.get(r.getEntityId());
    }

    private void decks(Observation o, int me, List<int[]> deck) {
        Map<String, Integer> visibleMine = new TreeMap<>();
        Map<String, Integer> visibleOpp = new TreeMap<>();
        for (GameObject g : o.getObjectsList()) {
            if (!g.getOracleId().isEmpty() && !g.getToken() && !g.getCopy()) {
                (g.getOwnerSeat() == me ? visibleMine : visibleOpp).merge(g.getOracleId(), 1, Integer::sum);
            }
        }
        for (MatchPlayer p : o.getMatch().getPlayersList()) {
            boolean mine = p.getSeat() == me;
            if (mine) {
                cards(deck, p.getCurrentDeckList(), MY_CURRENT);
                cards(deck, p.getSideboardList(), MY_SIDEBOARD);
                cards(deck, remaining(p.getCurrentDeckList(), visibleMine), MY_REMAINING);
            } else {
                cards(deck, p.getMainList(), OPP_MAIN);
                cards(deck, p.getSideboardList(), OPP_SIDEBOARD);
                cards(deck, p.getSeenInEarlierGamesList(), OPP_SEEN_EARLIER);
                // the opponent's 60 is known only in game 1 (its registered main deck)
                if (o.getMatch().getGameNumber() <= 1) {
                    cards(deck, remaining(p.getMainList(), visibleOpp), OPP_REMAINING);
                }
            }
        }
    }

    /** {@code deck} minus the cards whose identity is seen outside the hidden zones (the remaining composition). */
    private static List<CardCount> remaining(List<CardCount> deck, Map<String, Integer> seen) {
        List<CardCount> out = new ArrayList<>();
        for (CardCount c : deck) {
            int left = c.getCount() - seen.getOrDefault(c.getOracleId(), 0);
            if (left > 0) {
                out.add(CardCount.newBuilder().setOracleId(c.getOracleId()).setCount(left).build());
            }
        }
        return out;
    }

    private void cards(List<int[]> deck, List<CardCount> counts, int group) {
        for (CardCount c : counts) {
            deck.add(new int[] {vocab.card(c.getOracleId()), c.getCount(), group});
        }
    }

    private float[] global(DecisionRequest q, HandPrior.Prior prior) {
        Observation o = q.getObservation();
        int me = q.getSeat();
        float[] f = new float[GLOBAL.size()];
        f[G.get("turn")] = Math.min(40, o.getGame().getTurn()) / 40f;
        f[G.get("step_" + Math.min(14, o.getGame().getStepValue()))] = 1;
        f[G.get("my_turn")] = o.getGame().getActiveSeat() == me ? 1 : 0;
        if (o.getGame().hasPrioritySeat()) {
            f[G.get("my_priority")] = o.getGame().getPrioritySeat() == me ? 1 : 0;
        } else {
            f[G.get("nobody_priority")] = 1;
        }
        f[G.get("day")] = o.getGame().getDayNightValue() == 1 ? 1 : 0;
        f[G.get("night")] = o.getGame().getDayNightValue() == 2 ? 1 : 0;
        f[G.get("type_" + Math.min(14, q.getTypeValue()))] = 1;
        f[G.get("sel_min")] = Math.min(10, q.getConstraints().getMin()) / 10f;
        f[G.get("sel_max")] = Math.min(10, q.getConstraints().getMax()) / 10f;
        f[G.get("ordered")] = q.getConstraints().getOrdered() ? 1 : 0;
        f[G.get("game_number")] = o.getMatch().getGameNumber() / 3f;
        for (MatchPlayer p : o.getMatch().getPlayersList()) {
            f[G.get(p.getSeat() == me ? "my_games_won" : "opp_games_won")] = p.getGamesWon() / 2f;
        }
        if (o.getMatch().hasStartingSeat()) {
            f[G.get("start_known")] = 1;
            f[G.get("on_the_play")] = o.getMatch().getStartingSeat() == me ? 1 : 0;
        }
        f[G.get("acting_for_other")] = q.hasActingSeat() && q.getActingSeat() != me ? 1 : 0;
        f[G.get("effects_provided")] = o.getEffectsProvided() ? 1 : 0;
        switch (o.getGame().getPassOutcome()) {
            case PASS_OUTCOME_RESOLVES_TOP -> f[G.get("pass_resolves")] = 1;
            case PASS_OUTCOME_OPPONENT_PRIORITY -> f[G.get("pass_opponent")] = 1;
            case PASS_OUTCOME_STEP_ADVANCES -> f[G.get("pass_advances")] = 1;
            default -> { }
        }
        if (o.hasCombatSummary()) {
            CombatSummary c = o.getCombatSummary();
            f[G.get("combat_known")] = 1;
            outlook(f, "my_atk_", c.getMyAttack());
            outlook(f, "opp_atk_", c.getOpponentAttack());
        }
        if (o.hasAvailableMana()) {
            mana(f, "", o.getAvailableMana());
        }
        if (o.hasOpponentAvailableMana()) {
            mana(f, "opp_", o.getOpponentAvailableMana()); // encoder 8
        }
        if (o.getDerivedInputs().hasMyLibrary()) { // encoder 10 item 3
            var l = o.getDerivedInputs().getMyLibrary();
            f[G.get("e10_lib_known")] = 1;
            f[G.get("e10_lib_cards")] = l.getCards() / 60f;
            f[G.get("e10_lib_lands")] = l.getLands() / 60f;
            f[G.get("e10_lib_nonlands")] = l.getNonlands() / 60f;
            f[G.get("e10_land_next")] = l.getLandNext();
            f[G.get("e10_next_known")] = l.getNextKnown() ? 1 : 0;
        }
        if (o.getDerivedInputs().hasMyReach()) { // encoder 10 item 2
            reach(f, "e10_my_reach_", o.getDerivedInputs().getMyReach());
            margin(f, "e11_my_reach_", o.getDerivedInputs().getMyReach());
        }
        if (o.getDerivedInputs().hasOpponentReach()) {
            reach(f, "e10_opp_reach_", o.getDerivedInputs().getOpponentReach());
            margin(f, "e11_opp_reach_", o.getDerivedInputs().getOpponentReach());
        }
        if (o.getGame().hasExtraCombatsPending()) { // encoder 11 item E5
            f[G.get("e11_extra_combats_known")] = 1;
            f[G.get("e11_extra_combats")] = Math.min(4, o.getGame().getExtraCombatsPending()) / 2f;
        }
        clock(f, o, me);
        // encoder 12 item 3: the opponent's hidden hand against its pool (the per-name rows are deck tokens)
        float[] hand = prior.global();
        for (int i = 0; i < hand.length; i++) {
            f[G.get(HandPrior.GLOBAL.get(i))] = hand[i];
        }
        return f;
    }

    /** Encoder 12 item 1: the match clock and what the score makes of this game (docs/match-clock.md). */
    private static void clock(float[] f, Observation o, int me) {
        int mine = 0;
        int theirs = 0;
        for (MatchPlayer p : o.getMatch().getPlayersList()) {
            if (p.getSeat() == me) {
                mine = p.getGamesWon();
            } else {
                theirs = Math.max(theirs, p.getGamesWon());
            }
        }
        f[G.get("e12_match_point_me")] = mine == 1 ? 1 : 0;
        f[G.get("e12_match_point_opp")] = theirs == 1 ? 1 : 0;
        boolean expired = false;
        if (o.getMatch().hasClock()) {
            magicdosa.protocol.v1.MatchClockState c = o.getMatch().getClock();
            expired = c.hasExpiredTurn();
            f[G.get("e12_clock_known")] = 1;
            f[G.get("e12_clock_used")] = c.getLimitSeconds() > 0 ? (float) Math.min(1, c.getUsedSeconds() / c.getLimitSeconds()) : 0;
            f[G.get("e12_clock_turn_used")] = c.getTurnCapSeconds() > 0 ? (float) Math.min(1, c.getTurnSeconds() / c.getTurnCapSeconds()) : 0;
            f[G.get("e12_clock_expired")] = expired ? 1 : 0;
            float left = 1;
            if (expired) {
                int extra = c.getExtraTurns();
                left = Math.max(0, Math.min(1, (c.getExpiredTurn() + extra - o.getGame().getTurn() + 1) / (float) (extra + 1)));
            }
            f[G.get("e12_clock_turns_left")] = left;
            f[G.get("e12_time_draw_value")] = mine > theirs ? 1 : mine == theirs ? 0.5f : 0;
        }
        f[G.get("e12_last_game")] = o.getMatch().getGameNumber() >= 3 || expired ? 1 : 0;
    }

    private static void reach(float[] f, String p, magicdosa.protocol.v1.DamageReach r) {
        f[G.get(p + "known")] = 1;
        f[G.get(p + "combat_min")] = r.getCombatMin() / 20f;
        f[G.get(p + "combat_max")] = r.getCombatMax() / 20f;
        f[G.get(p + "burn")] = r.getBurn() / 20f;
        f[G.get(p + "total_min")] = r.getTotalMin() / 20f;
        f[G.get(p + "total_max")] = r.getTotalMax() / 20f;
        f[G.get(p + "lethal_confirmed")] = r.getLethalConfirmed() ? 1 : 0;
        f[G.get(p + "lethal_possible")] = r.getLethalPossible() ? 1 : 0;
        f[G.get(p + "approx")] = r.getApproximate() ? 1 : 0;
    }

    /** Encoder 11 item E9: the reach's margin over the defending player's life as the reach saw it (/20, in [-1, 1]). */
    private static void margin(float[] f, String p, magicdosa.protocol.v1.DamageReach r) {
        f[G.get(p + "margin_min")] = Math.max(-1f, Math.min(1f, (r.getTotalMin() - r.getDefenderLife()) / 20f));
        f[G.get(p + "margin_max")] = Math.max(-1f, Math.min(1f, (r.getTotalMax() - r.getDefenderLife()) / 20f));
    }

    private static void mana(float[] f, String p, AvailableMana m) {
        f[G.get(p + "mana_known")] = 1;
        f[G.get(p + "mana_total")] = m.getTotal() / 10f;
        f[G.get(p + "mana_approx")] = m.getApproximate() ? 1 : 0;
        for (ColorSetMana s : m.getColorSetsList()) {
            Integer i = G.get(p + "mana_" + s.getColors().toLowerCase(java.util.Locale.ROOT));
            if (i != null) {
                f[i] = s.getAmount() / 10f;
            }
        }
    }

    /** Encoder 8: a candidate's derived numbers (protocol 28). */
    private static void outlook(float[] cf, int base, CandidateOutlook x) {
        if (x.hasCombat()) {
            CombatPairing c = x.getCombat();
            cf[base + C.get("cmb_known")] = 1;
            cf[base + C.get("cmb_blockable")] = c.getBlockable() ? 1 : 0;
            cf[base + C.get("cmb_attacker_dies")] = c.getAttackerDies() ? 1 : 0;
            cf[base + C.get("cmb_blocker_dies")] = c.getBlockerDies() ? 1 : 0;
            cf[base + C.get("cmb_approx")] = c.getApproximate() ? 1 : 0;
        }
        if (x.hasTarget()) { // encoder 10 item 1
            var t = x.getTarget();
            cf[base + C.get("e10_tgt_known")] = t.getKnown() ? 1 : 0;
            cf[base + C.get("e10_tgt_removed")] = t.getRemoved() ? 1 : 0;
            cf[base + C.get("e10_tgt_bounced")] = t.getBounced() ? 1 : 0;
            cf[base + C.get("e10_tgt_damage")] = t.getDamage() / 10f;
            cf[base + C.get("e10_tgt_life")] = t.getLifeChange() / 10f;
            cf[base + C.get("e10_tgt_stopped")] = t.getStopped() ? 1 : 0;
            cf[base + C.get("e10_tgt_approx")] = t.getApproximate() ? 1 : 0;
        }
        if (x.hasBound() && x.getBound().getKnown()) { // encoder 12 item 2b
            var bd = x.getBound();
            cf[base + C.get("e12_bound_known")] = 1;
            cf[base + C.get("e12_bound_need")] = Math.min(10, bd.getNeed()) / 5f;
            cf[base + C.get("e12_bound_reachable")] = bd.getReachable() ? 1 : 0;
            if (bd.hasCostAfterTarget()) {
                cf[base + C.get("e12_cost_after_target")] = Math.min(10, bd.getCostAfterTarget()) / 5f;
            }
            if (bd.hasHits()) {
                cf[base + C.get("e12_x_hits_known")] = 1;
                cf[base + C.get("e12_x_hits")] = Math.min(20, bd.getHits()) / 10f;
            }
        }
        if (x.hasManaAfter()) {
            AvailableMana m = x.getManaAfter();
            cf[base + C.get("after_known")] = 1;
            cf[base + C.get("after_total")] = m.getTotal() / 10f;
            cf[base + C.get("after_approx")] = m.getApproximate() ? 1 : 0;
            for (ColorSetMana s : m.getColorSetsList()) {
                if (s.getColors().length() == 1) {
                    cf[base + C.get("after_" + s.getColors().toLowerCase(java.util.Locale.ROOT))] = s.getAmount() / 10f;
                }
            }
        }
    }

    private static void outlook(float[] f, String p, CombatOutlook a) {
        float life = Math.max(1, a.getDefenderLife());
        f[G.get(p + "this_turn")] = a.getThisTurn() ? 1 : 0;
        f[G.get(p + "min")] = a.getMinDamage() / 20f;
        f[G.get(p + "max")] = a.getMaxDamage() / 20f;
        f[G.get(p + "min_ratio")] = Math.min(2f, a.getMinDamage() / life);
        f[G.get(p + "max_ratio")] = Math.min(2f, a.getMaxDamage() / life);
        f[G.get(p + "lethal")] = a.getMinDamage() >= a.getDefenderLife() ? 1 : 0;
        f[G.get(p + "approx")] = a.getApproximate() ? 1 : 0;
    }

    /**
     * Encoder 14 item 1: what passing priority does. A pass on a stack refers to the top stack object (its token, card
     * and key); a pass on an empty stack carries the step that begins next ({@link #nextStep}) and whether the turn ends.
     */
    private void pass(Observation o, int me, int i, Map<Long, Integer> ofEntity, int[] r0, int[] cc, int[] ckey, float[] cf) {
        int base = i * CANDIDATE.size();
        cf[base + C.get("e14_pass_opp_first")] = o.getGame().getPassOutcome() == PassOutcome.PASS_OUTCOME_OPPONENT_PRIORITY ? 1 : 0;
        if (o.getStackCount() > 0) {
            StackItem top = o.getStack(0); // top of stack first
            cf[base + C.get("e14_pass_stack")] = 1;
            cf[base + C.get("e14_pass_top_mine")] = top.getControllerSeat() == me ? 1 : 0;
            cf[base + C.get(top.getKind() == StackItemKind.STACK_ITEM_KIND_SPELL ? "e14_pass_top_spell"
                : top.getKind() == StackItemKind.STACK_ITEM_KIND_TRIGGERED ? "e14_pass_top_triggered" : "e14_pass_top_activated")] = 1;
            cf[base + C.get("e14_pass_stack_size")] = Math.min(20, o.getStackCount()) / 10f;
            r0[i] = idx(ofEntity.get(top.getId()));
            if (top.hasSpell()) {
                cc[i] = vocab.card(top.getSpell().getCard().getOracleId());
                ckey[i] = top.getSpell().hasCastMethod() ? vocab.ability(top.getSpell().getCastMethod()) : Vocab.PAD;
            } else if (top.hasAbility()) {
                ckey[i] = vocab.ability(top.getAbility());
            }
            return;
        }
        magicdosa.protocol.v1.Step next = nextStep(o);
        if (next != magicdosa.protocol.v1.Step.STEP_UNSPECIFIED) {
            cf[base + C.get("e14_pass_next_" + next.name().substring(5).toLowerCase(java.util.Locale.ROOT))] = 1;
        }
        magicdosa.protocol.v1.Step now = o.getGame().getStep();
        cf[base + C.get("e14_pass_turn_ends")] = now == magicdosa.protocol.v1.Step.STEP_END || now == magicdosa.protocol.v1.Step.STEP_CLEANUP ? 1 : 0;
    }

    /**
     * The step that begins when the current one ends on an empty stack, from the observation alone (engine-neutral): the
     * turn's step order (CR 500), the draw step skipped on the first turn (CR 103.8a, two players), the combat damage
     * steps skipped when nothing attacks (CR 508.8), and an extra combat an effect added (extra_combats_pending: the
     * next combat after the end of combat; an approximation of where the engine puts it). The step after cleanup is the
     * next turn's untap step.
     */
    static magicdosa.protocol.v1.Step nextStep(Observation o) {
        magicdosa.protocol.v1.Step now = o.getGame().getStep();
        return switch (now) {
            case STEP_UNTAP -> magicdosa.protocol.v1.Step.STEP_UPKEEP;
            case STEP_UPKEEP -> o.getGame().getTurn() == 1 ? magicdosa.protocol.v1.Step.STEP_MAIN1 : magicdosa.protocol.v1.Step.STEP_DRAW;
            case STEP_DRAW -> magicdosa.protocol.v1.Step.STEP_MAIN1;
            case STEP_MAIN1 -> magicdosa.protocol.v1.Step.STEP_BEGIN_COMBAT;
            case STEP_BEGIN_COMBAT -> magicdosa.protocol.v1.Step.STEP_DECLARE_ATTACKERS;
            case STEP_DECLARE_ATTACKERS -> o.hasCombat() && o.getCombat().getAttacksCount() > 0 ? magicdosa.protocol.v1.Step.STEP_DECLARE_BLOCKERS
                : magicdosa.protocol.v1.Step.STEP_END_COMBAT;
            case STEP_DECLARE_BLOCKERS -> magicdosa.protocol.v1.Step.STEP_FIRST_STRIKE_DAMAGE;
            case STEP_FIRST_STRIKE_DAMAGE -> magicdosa.protocol.v1.Step.STEP_COMBAT_DAMAGE;
            case STEP_COMBAT_DAMAGE -> magicdosa.protocol.v1.Step.STEP_END_COMBAT;
            case STEP_END_COMBAT -> o.getGame().getExtraCombatsPending() > 0 ? magicdosa.protocol.v1.Step.STEP_BEGIN_COMBAT : magicdosa.protocol.v1.Step.STEP_MAIN2;
            case STEP_MAIN2 -> magicdosa.protocol.v1.Step.STEP_END;
            case STEP_END -> magicdosa.protocol.v1.Step.STEP_CLEANUP;
            case STEP_CLEANUP -> magicdosa.protocol.v1.Step.STEP_UNTAP;
            default -> magicdosa.protocol.v1.Step.STEP_UNSPECIFIED;
        };
    }

    private void candidate(Candidate c, int i, Map<Long, Integer> ofEntity, Map<Integer, Integer> ofPlayer, int[] ck,
                           int[] r0, int[] r1, int[] cc, int[] ckey, int[] cs, float[] cf) {
        int base = i * CANDIDATE.size();
        ck[i] = c.getActionCase().getNumber();
        r0[i] = -1;
        r1[i] = -1;
        if (c.hasPoolMana() || c.hasManaSource() || c.hasPayLife()) {
            restCost(cf, base, c.getCostAfter()); // encoder 9
            cf[base + C.get("spends_mana")] = c.getSpendsMana() ? 1 : 0;
        }
        switch (c.getActionCase()) {
            case PLAY_LAND -> {
                r0[i] = idx(ofEntity.get(c.getPlayLand().getCardId()));
                cc[i] = vocab.card(c.getPlayLand().getLand().getOracleId());
                cf[base + C.get("face")] = c.getPlayLand().getLand().getFace() / 2f;
            }
            case CAST_SPELL -> {
                r0[i] = idx(ofEntity.get(c.getCastSpell().getCardId()));
                cc[i] = vocab.card(c.getCastSpell().getSpell().getCard().getOracleId());
                cf[base + C.get("face")] = c.getCastSpell().getSpell().getCard().getFace() / 2f;
                ckey[i] = c.getCastSpell().getSpell().hasCastMethod() ? vocab.ability(c.getCastSpell().getSpell().getCastMethod()) : Vocab.PAD;
            }
            case ACTIVATE_ABILITY -> {
                r0[i] = idx(ofEntity.get(c.getActivateAbility().getSourceId()));
                ckey[i] = vocab.ability(c.getActivateAbility().getAbility());
                cf[base + C.get("mana_ability")] = c.getActivateAbility().getManaAbility() ? 1 : 0;
            }
            case TARGET -> r0[i] = idx(ref(c.getTarget(), ofEntity, ofPlayer));
            case ATTACK -> {
                r0[i] = idx(ofEntity.get(c.getAttack().getAttackerId()));
                r1[i] = idx(ref(c.getAttack().getDefender(), ofEntity, ofPlayer));
            }
            case BLOCK -> {
                r0[i] = idx(ofEntity.get(c.getBlock().getBlockerId()));
                r1[i] = idx(ofEntity.get(c.getBlock().getAttackerId()));
            }
            case OPTION -> {
                var op = c.getOption();
                cf[base + C.get("option_index")] = Math.min(30, op.getIndex()) / 10f;
                if (op.hasX()) {
                    cf[base + C.get("x")] = op.getX() / 10f;
                    cf[base + C.get("x_set")] = 1;
                }
                // protocol 25 (audit B4): what the option names
                if (op.getSourceId() != 0) {
                    r0[i] = idx(ofEntity.get(op.getSourceId()));
                }
                if (op.hasSpell()) {
                    cc[i] = vocab.card(op.getSpell().getCard().getOracleId());
                    cf[base + C.get("face")] = op.getSpell().getCard().getFace() / 2f;
                    ckey[i] = op.getSpell().hasCastMethod() ? vocab.ability(op.getSpell().getCastMethod()) : Vocab.PAD;
                } else if (op.hasAbility()) {
                    ckey[i] = vocab.ability(op.getAbility());
                }
                for (ManaUnit u : op.getManaList()) {
                    Integer col = C.get("pool_" + u.getColor().toLowerCase(java.util.Locale.ROOT));
                    if (col != null) {
                        cf[base + col] += u.getAmount() / 10f;
                    }
                    cf[base + C.get("pool_amount")] += u.getAmount() / 10f;
                }
                if (!op.getCounterKind().isEmpty()) {
                    cs[i] = vocab.of(Vocab.Kind.STRING, "counter:" + op.getCounterKind());
                } else if (op.getOptionalCostsCount() > 0) {
                    cs[i] = vocab.of(Vocab.Kind.STRING, "optional_cost:" + op.getOptionalCosts(0));
                }
                cf[base + C.get("optional_costs")] = op.getOptionalCostsCount() / 4f;
            }
            case CARD_ID -> r0[i] = idx(ofEntity.get(c.getCardId()));
            case MANA_SOURCE -> {
                r0[i] = c.getManaSource().getSourceIdsCount() == 0 ? -1 : idx(ofEntity.get(c.getManaSource().getSourceIds(0)));
                // encoder 7: identical sources are one candidate; how many there are
                cf[base + C.get("source_count")] = c.getManaSource().getSourceIdsCount() / 10f;
                cf[base + C.get("life_cost")] = c.getManaSource().getLife() / 10f; // encoder 9
                ckey[i] = vocab.ability(c.getManaSource().getAbility());
                // encoder 7: the mana it makes (a source that chooses a colour is one candidate per colour)
                for (ManaUnit u : c.getManaSource().getProducedList()) {
                    Integer col = C.get("pool_" + u.getColor().toLowerCase(java.util.Locale.ROOT));
                    if (col != null) {
                        cf[base + col] += u.getAmount() / 10f;
                    }
                    cf[base + C.get("pool_amount")] += u.getAmount() / 10f;
                }
            }
            case TRIGGERED_ABILITY_ID -> {
                // protocol 25: the trigger's source token and ability key (the trigger itself is not on the stack yet)
                Integer t = ofEntity.get(c.getTriggeredAbilityId());
                r0[i] = idx(t != null ? t : ofEntity.get(c.getTriggerSource().getSourceId()));
                ckey[i] = vocab.ability(c.getTriggerSource().getAbility());
            }
            case POOL_MANA -> {
                r0[i] = idx(ofEntity.get(c.getPoolMana().getSourceId()));
                Integer col = C.get("pool_" + c.getPoolMana().getColor().toLowerCase());
                if (col != null) {
                    cf[base + col] = 1;
                }
                cf[base + C.get("pool_amount")] = c.getPoolMana().getAmount() / 10f;
            }
            case KEEP -> cf[base + C.get("keep")] = c.getKeep() ? 1 : 0;
            case PLAY -> cf[base + C.get("play")] = c.getPlay() ? 1 : 0;
            case PAY_LIFE -> {
                cf[base + C.get("pay_life")] = 1;
                cf[base + C.get("life_cost")] = 0.2f;
            }
            case SIDEBOARD_SWAP -> {
                cc[i] = vocab.card(c.getSideboardSwap().getInOracleId());
                cs[i] = vocab.card(c.getSideboardSwap().getOutOracleId()); // the card taken out, same card index space
            }
            case NAMED_ORACLE_ID -> cc[i] = vocab.card(c.getNamedOracleId());
            case NAMED_TYPE -> cs[i] = vocab.of(Vocab.Kind.STRING, "type:" + c.getNamedType());
            default -> { }
        }
    }

    private static int idx(Integer token) {
        return token == null ? -1 : token;
    }

    private static int[] ints(List<Integer> l) {
        return l.stream().mapToInt(Integer::intValue).toArray();
    }

    private static int[] col(List<int[]> rows, int c) {
        int[] out = new int[rows.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = rows.get(i)[c];
        }
        return out;
    }

    private static float[] floats(List<float[]> rows, int width) {
        float[] out = new float[rows.size() * width];
        for (int i = 0; i < rows.size(); i++) {
            System.arraycopy(rows.get(i), 0, out, i * width, width);
        }
        return out;
    }

    /** Feature column of {@code name} in token rows (for the "selected" flag of multi-select steps). */
    public static int globalColumn(String name) {
        return G.get(name);
    }

    public static int tokenColumn(String name) {
        return T.get(name);
    }

    public static int candidateColumn(String name) {
        return C.get(name);
    }
    /**
     * One decision step of an encoded request, as a training row and the network see it: the token features with the
     * tokens chosen in earlier steps flagged "selected", and the step's candidates ({@code candidates}: indices of the
     * request's candidates, -1 for "done"). Shards ({@link ShardWriter}) and inference build their rows here.
     */
    public record Step(float[] tokenFeat, int[] candKind, int[] candRef0, int[] candRef1, int[] candCard, int[] candKey,
                       int[] candString, float[] candFeat) {}

    /**
     * @param chosen the request's candidates chosen in earlier steps of this decision: each one's first reference is
     *               flagged "selected" and (encoder 11 item E0, audit-data finding 5) its second reference, the other
     *               side of a pair (a block's attacker, an attack's defender), "e11_selected_partner"
     */
    public static Step step(Encoded e, List<Integer> candidates, List<Integer> chosen) {
        float[] feat = e.tokenFeat().clone();
        int width = TOKEN.size();
        for (int i : chosen) {
            if (e.candRef0()[i] >= 0) {
                feat[e.candRef0()[i] * width + tokenColumn("selected")] = 1;
            }
            if (e.candRef1()[i] >= 0) {
                feat[e.candRef1()[i] * width + tokenColumn("e11_selected_partner")] = 1;
            }
        }
        int n = candidates.size();
        int cw = CANDIDATE.size();
        int[] kind = new int[n], ref0 = new int[n], ref1 = new int[n], card = new int[n], key = new int[n], str = new int[n];
        float[] cf = new float[n * cw];
        for (int j = 0; j < n; j++) {
            int i = candidates.get(j);
            if (i >= 0) {
                kind[j] = e.candKind()[i];
                ref0[j] = e.candRef0()[i];
                ref1[j] = e.candRef1()[i];
                card[j] = e.candCard()[i];
                key[j] = e.candKey()[i];
                str[j] = e.candString()[i];
                System.arraycopy(e.candFeat(), i * cw, cf, j * cw, cw);
            } else {
                kind[j] = DONE;
                ref0[j] = -1;
                ref1[j] = -1;
                card[j] = Vocab.PAD;
                key[j] = Vocab.PAD;
                str[j] = Vocab.PAD;
                cf[j * cw + candidateColumn("done")] = 1f;
            }
        }
        return new Step(feat, kind, ref0, ref1, card, key, str, cf);
    }
}
