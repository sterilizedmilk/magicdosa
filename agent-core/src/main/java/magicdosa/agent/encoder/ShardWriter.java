package magicdosa.agent.encoder;

import magicdosa.agent.AgentCore;
import magicdosa.protocol.Versions;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.HiddenIdentity;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.Privileged;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.StepCandidate;
import magicdosa.protocol.v1.Zone;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.impl.UnionListWriter;
import org.apache.arrow.vector.ipc.ArrowFileWriter;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One game's training samples as an Arrow IPC file (encoder E5, E6; design: 학습 전략과 보상 "학습 데이터 경로"):
 * {@code <game_id>.arrow}, one row per decision step, written when the game is over (after GameOver brought the
 * privileged records). Variable-length values are flat lists; widths and feature names, and the protocol, encoder,
 * vocabulary, model and engine versions, are in the schema metadata. Rows of steps that agent-core did not decide by
 * itself are kept with their decider, so training can leave them out.
 */
public final class ShardWriter {
    private static final ArrowType I32 = new ArrowType.Int(32, true);
    private static final ArrowType I64 = new ArrowType.Int(64, true);
    private static final ArrowType F32 = new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE);

    private static final List<String> INT_COLS = List.of("game_number", "seat", "acting_seat", "decision_type", "step",
        "steps", "bundle_step", "decider", "prior", "search_skip_reason", "search_rollout", "search_horizon", "search_leaf_evaluation", "search_status", "search_tree_reuse", "kill_check", "kill_check_approximate", "search_algorithm", "search_gumbel_noise", "not_teacher_choice", "payment_format",
        "search_gumbel_k", "search_q_normalize", "search_combat_leaf", "search_root_arms", "search_copy_knowledge", "search_node_key", "search_depth_max", "search_leaf_view", "search_carry", "search_common_deals", "search_leaf_value", "search_playout_max_requests", "search_playout_cut_quiet", "search_deals_n", "lbl_opp_next_kind", "lbl_opp_next_card", "lbl_opp_next_key", "lbl_opp_hand_valid", "row_kind", "game_turn", "chosen",
        "mull_hands6", "mull_hands5", "mull_hands4", "mull_cached", "mull_explored",
        "end_reason", "turns", "oov", "lbl_life_ended_1", "lbl_life_ended_2");
    private static final List<String> FLOAT_COLS = List.of("search_c_visit", "search_c_scale", "search_q_floor",
        "search_q_floor_tree", "search_depth_mean", "search_prior_mix", "search_match_leverage", "search_deals_mean", "search_deals_var",
        "search_deals_below", "search_deals_above", "search_deals_extreme", "mull_keep", "mull_v6", "mull_v5", "mull_v4",
        "lbl_life_my_1", "lbl_life_opp_1", "lbl_life_my_2", "lbl_life_opp_2");
    /**
     * Shard schema 21 (protocol 56, SearchCost, recording only): what the row's search spent, on the decision's first step
     * (-1 elsewhere, NaN for the CPU time).
     */
    private static final List<String> COST_COLS = List.of("search_tree_decisions", "search_playout_decisions",
        "search_leaf_evaluations", "search_network_runs", "search_network_calls");
    private static final List<String> STRING_COLS = List.of("search_leaf_model", "search_leaf_model_sha256");
    private static final List<String> FLOAT_LISTS = List.of("global", "token_feat", "attr_value", "cand_feat", "deck_feat",
        "visit_ratio", "cand_q", "cand_prior", "cand_deals_mean", "cand_deals_var");
    private static final List<String> INT_LISTS = List.of("token_kind", "token_card", "token_key", "attr_token",
        "attr_string", "rel_src", "rel_dst",
        "rel_kind", "deck_card", "deck_count", "deck_group", "cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key",
        "cand_string", "priv_opp_hand", "priv_my_library", "priv_opp_library", "cand_visits", "lbl_opp_hand_hidden", "cand_deals_n");

    /**
     * Shard layout version (schema metadata {@code shard_schema_version}; Python's versions.SHARD_SCHEMA_VERSION). 2
     * (protocol 17): search_status, search_root_value, cand_visits, cand_q, cand_prior, search_tree_reuse,
     * search_inherited_visits, kill_check, kill_check_approximate. 3 (protocol 18): search_algorithm (0 no search, 1
     * UCB1, 2 Gumbel), search_gumbel_noise. 4 (protocol 25, encoder 7): attr_token, attr_string, attr_value (token
     * attributes: keywords, types, counters). A shard without it is 1. Protocol 26 adds the column not_teacher_choice
     * (1: an intended delegation answered in the engine AI's place, DecisionStep.substituted) without a new layout:
     * Python's imitation loader reads it when present (magicdosa.imitation.NOT_TEACHER_CHOICE) and drops nothing else.
     * 5 (protocol 27, 2026-11-29 pre-gen0 audit S3: the search settings that change the targets): search_gumbel_k,
     * search_c_visit, search_c_scale, search_q_normalize, search_combat_leaf (the protocol's CombatLeaf), search_root_arms,
     * search_copy_knowledge, search_leaf_model, search_leaf_model_sha256 (0, NaN or empty without search).
     * 6 (protocol 29, 2026-11-30 directive "처리량" item 3, budget randomization): search_status 4 (reduced budget) and
     * search_full_budget (the root's full budget; search_budget is the budget it got, 0 without search).
     * 7 (protocol 30, mana payment A′, docs/mana-payment.md): payment_format (1: a MANA_PAYMENT step of the A′ form, the
     * kinds of mana source asked while paying; 0 otherwise). Older shards read 0.
     * 8 (protocol 33, 2026-12-03 user decision): search_q_floor, search_q_floor_tree (the completed-Q normalizer floors
     * the search ran with; NaN without search). Older shards read 0 where a search ran (no floor existed), else NaN.
     * 9 (protocol 35, 2026-12-03 audit G5): search_node_key (0 not recorded or no search, 1 raw, 2 canonical, 3 tree
     * reuse's key: how the tree's nodes below the root were keyed), search_depth_mean and search_depth_max (tree steps per
     * backed-up simulation; NaN / 0 without search), search_simulations and search_failed_sims (simulations started and not
     * backed up; 0 without search). Older shards read 0 for the key, NaN / 0 for the depths, 0 for the counts (not
     * recorded); shards.search_health summarizes them.
     * 10 (protocol 37, 2026-12-04 audit-search F1): search_leaf_view (0 not recorded or no leaf network, 1 the seat
     * asked at the leaf, 2 the root seat). Older shards read 0.
     * 11 (protocol 40, 2026-12-05 user decision): search_prior_mix (the uniform share of the root's policy prior; NaN
     * without search). Older shards read 0 where a search ran (no mix existed), else NaN.
     * 12 (2026-12-04 audit-search F4, time-consistent value target): row_kind (0 a decision step, 1 a turn-boundary
     * header: value only, never a policy target, {@link #ROW_BOUNDARY}) and game_turn (the observation's game turn,
     * not capped like the "turn" feature). Older shards read row_kind 0 and game_turn from the "turn" feature.
     * 13 (protocol 41, 2026-12-06 subtree carry-over): search_carry (SearchRun.carry: 0 not recorded or no search, 1
     * carried, 2-8 why it started afresh). A carried root's visits include the carried ones (search_inherited_visits,
     * search_tree_reuse 1). Older shards read 0.
     * 14 (protocol 43, 2026-12-07 user decision, docs/mulligan-value.md): a MULLIGAN decided by the value network, the
     * values it compared (Diagnostics.mulligan): mull_keep, mull_v6, mull_v5, mull_v4 (NaN elsewhere), mull_hands6/5/4
     * (hands dealt per level, 0 elsewhere), mull_cached (0 no table, 1 computed by this decision, 2 the match's table
     * reused). Older shards read NaN and 0.
     * 15 (protocol 44, 2026-12-08 user decision): mull_explored (1 a self-play exploration mulligan, whose row is not a
     * value target; 0 elsewhere). Older shards read 0.
     * 16 (protocol 48, 2026-12-13 user decision): search_common_deals (SearchRun.common_deals: 1 the Gumbel arms of a
     * halving round were compared on shared deals, 0 independent deals or no search). Older shards read 0.
     * 17 (encoder 12 item 4, training-only auxiliary labels): lbl_life_my_1, lbl_life_opp_1, lbl_life_my_2,
     * lbl_life_opp_2 (the row seat's and its opponent's life /20 at the start of game turn game_turn + 1 and + 2; NaN when
     * no observation of that turn's start was recorded) and lbl_life_ended_1 / _2 (1: the game ended before that turn
     * began, the life values are the last observed, a player who lost on life at 0). Older shards read NaN and 0; also
     * (encoder 12 item 3, placement B) deck_feat (Encoder.DECK per deck token, metadata deck_features) and metadata
     * hand_pool_rule.
     * 18 (protocol 51, 2026-12-14, docs/match-value.md): search_leaf_value (SearchRun.leaf_value: 0 not recorded, 1 game,
     * 2 match) and search_match_leverage (the root's leverage L with match value, 0 otherwise). Older shards read 0.
     * 19 (2026-12-14 user decision "상대헤드는 넣고 지켜보자", training-only labels of the opponent heads): lbl_opp_next_kind /
     * _card / _key (the opponent's first action after the row's applied_seq in the row seat's own event stream, up to
     * the end of the next game turn: {@link OppAction} kinds; passes, mana abilities and resolution choices are not
     * actions; card and key by vocabulary index, 0 where the kind has none) and lbl_opp_hand_hidden (the opponent's hand
     * cards hidden from the row seat at the decision, by vocabulary index, from the privileged block) with
     * lbl_opp_hand_valid (1 when the row had a privileged record). Older shards: kind 0 (unknown), valid 0. Also (protocol
     * 50, user decision "측정에는 넣자", docs/value-shape.md, recording only) the spread of the root seat's per-deal
     * simulation values, SearchRun.deal_values: search_deals_n, search_deals_mean, search_deals_var, search_deals_below,
     * search_deals_above, search_deals_extreme (0 / NaN without search), and per candidate of the root step, parallel to
     * cand_visits, CandidateStats.deal_values: cand_deals_n, cand_deals_mean, cand_deals_var (0 / NaN where not
     * recorded). Older shards read 0 and NaN.
     * 20 (protocol 52, 2026-12-15, docs/search.md): search_playout_max_requests (the turn playout's cap: 0 none, the
     * playout reached the turn boundary; -1 no search or no turn playout) and search_playout_cut_quiet (1: the capped
     * playout was valued only with nothing unresolved). Older shards read -1 (not recorded) and 0.
     * 21 (protocol 56; both numbers provisional, renumbered by merge order; 2026-12-17, docs/search-cost.md, recording only): search_tree_decisions, search_playout_decisions,
     * search_leaf_evaluations, search_network_runs, search_network_calls (int64, -1 where not recorded: rows other than a
     * search's first step, older shards) and search_cpu_ms (the search thread's CPU time, NaN where not recorded).
     */
    public static final int SHARD_SCHEMA_VERSION = 21;

    /** {@code row_kind}: a decision step. */
    public static final int ROW_DECISION = 0;
    /**
     * {@code row_kind}: a turn-boundary header (shard schema 12): the seat's value-only request at the start of a turn
     * ({@code magicdosa.agent.search.BoundaryHeader#turnStart}), the request the search values its horizon with.
     */
    public static final int ROW_BOUNDARY = 1;

    /** {@code search_status}: no search decision on this step (another decider, or no method recorded). */
    public static final int STATUS_NONE = 0;
    /** Search ran (every step of a multi-step search too). */
    public static final int STATUS_COMPLETED = 1;
    /** Search skipped for a cause ({@code search_skip_reason}). */
    public static final int STATUS_SKIPPED = 2;
    /** The wall-clock safety net stopped the shadow (hang safeguard): {@code SEARCH_SKIP_REASON_SHADOW_STOPPED}. */
    public static final int STATUS_ABORTED = 3;
    /**
     * Search ran on a reduced budget (protocol 29, budget randomization in self-play): a value target only, its visits are
     * no policy target.
     */
    public static final int STATUS_REDUCED_BUDGET = 4;

    /** The step's search status (protocol 17 column; derived from the step's method, so older logs give the same). */
    public static int searchStatus(DecisionStep step) {
        if (step.getMethod().hasRan()) {
            return step.getMethod().getRan().getReducedBudget() ? STATUS_REDUCED_BUDGET : STATUS_COMPLETED;
        }
        if (step.getMethod().getSkipped() == magicdosa.protocol.v1.SearchSkipReason.SEARCH_SKIP_REASON_SHADOW_STOPPED) {
            return STATUS_ABORTED;
        }
        return step.getMethod().getSkippedValue() != 0 ? STATUS_SKIPPED : STATUS_NONE;
    }

    /**
     * zstd level of the shards' buffer compression (2026-11-25: the disk is the bottleneck); 0 writes them uncompressed.
     * -Dmagicdosa.shards.zstdLevel, default 3.
     */
    static final int ZSTD_LEVEL = Integer.getInteger("magicdosa.shards.zstdLevel", 3);

    private final Encoder encoder;
    private final Path dir;
    private final String modelVersion;
    private final String policy;

    public Vocab vocabulary() {
        return encoder.vocab();
    }

    /**
     * {@code modelVersion}: the network the decisions came from, {@value #NO_MODEL} when there is none (phase 3);
     * {@code policy}: how agent-core decided (random, search-uniform, ...).
     */
    public ShardWriter(Encoder encoder, Path dir, String modelVersion, String policy) {
        this.encoder = encoder;
        this.dir = dir;
        this.modelVersion = modelVersion;
        this.policy = policy;
    }

    /** The model version of shards written without a network. */
    public static final String NO_MODEL = "none";

    /**
     * A response whose steps do not name their candidates: an answer the shadow's Forge AI gave (an intended delegation
     * carries only its decider). Such a decision has no row without {@link #withSteps}.
     */
    public static boolean needsSteps(DecisionResponse r) {
        return r.getStepsCount() == 0 || r.getSteps(0).getCandidatesCount() == 0;
    }

    /**
     * The response's choice as steps: one per pick, then "done" where the selection may stop before its maximum, each
     * step offering what agent-core's own walk of the selection offers ({@code ForgeSearchGame.fits} and
     * {@code mayStop}: pair limits, a menace minimum completed first), the picks in the answer's order where it fits
     * the walk; each with the response's decider
     * (an intended delegation when it names none), so a loader takes the label from it and never mistakes it for a
     * search target (no visit ratios).
     */
    public static DecisionResponse withSteps(DecisionRequest q, DecisionResponse r) {
        magicdosa.protocol.v1.Decider who = r.getStepsCount() > 0
            && r.getSteps(0).getDecider() != magicdosa.protocol.v1.Decider.DECIDER_UNSPECIFIED
            ? r.getSteps(0).getDecider() : magicdosa.protocol.v1.Decider.DECIDER_INTENDED_DELEGATION;
        // an answer the decision layer gave in place of Forge AI's own (audit S4) stays marked on every step, so the
        // shards' not_teacher_choice keeps it out of the imitation policy (audit 2026-12-03, finding 3)
        boolean substituted = r.getStepsCount() > 0 && r.getSteps(0).getSubstituted();
        magicdosa.protocol.v1.SelectionConstraints c = q.getConstraints();
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < q.getCandidatesCount(); i++) {
            remaining.add(i);
        }
        DecisionResponse.Builder b = r.toBuilder().clearSteps();
        List<Integer> toPick = new ArrayList<>(r.getChosenList());
        List<Integer> chosen = new ArrayList<>();
        while (!toPick.isEmpty()) {
            // each step offers what agent-core's own walk offers (NetworkPolicy, the search): the candidates still
            // within their objects' pair limits, "done" where the selection may stop (audit 2026-12-03, finding 2)
            List<Integer> fit = magicdosa.agent.search.ForgeSearchGame.fits(q, remaining, chosen);
            int pick = -1;
            for (int x : toPick) {
                if (fit.contains(x)) {
                    pick = x; // the answer's next pick that fits here (a pair-limited object completed first)
                    break;
                }
            }
            if (pick < 0) {
                // no order of the answer fits the walk: the step offers every remaining candidate (as before), counted
                UNFIT_STEPS.incrementAndGet();
                fit = new ArrayList<>(remaining);
                pick = toPick.get(0);
            }
            boolean doneAllowed = magicdosa.agent.search.ForgeSearchGame.mayStop(q, chosen)
                && !(c.getMin() == 1 && c.getMax() == 1);
            DecisionStep.Builder s = DecisionStep.newBuilder().setDecider(who).setSubstituted(substituted);
            for (int i : fit) {
                s.addCandidates(StepCandidate.newBuilder().setIndex(i));
            }
            if (doneAllowed) {
                s.addCandidates(StepCandidate.newBuilder().setDone(true));
            }
            int at = fit.indexOf(pick);
            if (at < 0 || !remaining.contains(pick)) {
                throw new IllegalStateException("decision " + q.getDecisionId() + ": chosen " + pick + " is not a remaining candidate");
            }
            b.addSteps(s.setChosen(at));
            remaining.remove(Integer.valueOf(pick));
            toPick.remove(Integer.valueOf(pick));
            chosen.add(pick);
        }
        boolean doneAllowed = magicdosa.agent.search.ForgeSearchGame.mayStop(q, chosen)
            && !(c.getMin() == 1 && c.getMax() == 1);
        List<Integer> fit = magicdosa.agent.search.ForgeSearchGame.fits(q, remaining, chosen);
        if (chosen.size() < c.getMax() && doneAllowed && !fit.isEmpty()) {
            DecisionStep.Builder s = DecisionStep.newBuilder().setDecider(who).setSubstituted(substituted);
            for (int i : fit) {
                s.addCandidates(StepCandidate.newBuilder().setIndex(i));
            }
            s.addCandidates(StepCandidate.newBuilder().setDone(true));
            b.addSteps(s.setChosen(fit.size()));
        }
        return b.build();
    }

    /** Rebuilt steps whose answer no order of picks fitted agent-core's walk (offered every candidate), over the JVM. */
    public static final java.util.concurrent.atomic.AtomicLong UNFIT_STEPS = new java.util.concurrent.atomic.AtomicLong();

    /** A decision as agent-core answered it. */
    public record Decided(DecisionRequest request, DecisionResponse response) {}

    /**
     * Shard schema 19: an opponent action in a seat's event stream (the label of the opponent next-action head). Kinds:
     * 0 unknown (no stream), 1 cast, 2 activate (not a mana ability), 3 land, 4 attack (at least one attacker), 5 block
     * (at least one blocker), 6 none (no action up to the end of the next game turn).
     */
    public record OppAction(long seq, int turn, int kind, int card, int key) {}

    public static final int OPP_UNKNOWN = 0, OPP_CAST = 1, OPP_ACTIVATE = 2, OPP_LAND = 3, OPP_ATTACK = 4, OPP_BLOCK = 5,
        OPP_NONE = 6;

    /**
     * The opponent action {@code e} shows its viewer, or null (the viewer's own action, a pass, a mana ability, a
     * resolution choice, an empty attack or block, a state change).
     */
    public OppAction oppAction(magicdosa.protocol.v1.Event e) {
        int viewer = e.getViewerSeat();
        Vocab v = encoder.vocab();
        switch (e.getBodyCase()) {
            case CAST_SPELL:
                return e.getCastSpell().getSeat() == viewer ? null : new OppAction(e.getSeq(), e.getTurn(), OPP_CAST,
                    v.card(e.getCastSpell().getSpell().getCard().getOracleId()), 0);
            case ACTIVATE_ABILITY: {
                var a = e.getActivateAbility();
                String oracle = a.getAbility().hasPrinted() ? a.getAbility().getPrinted().getOracleId() : "";
                return a.getSeat() == viewer ? null : new OppAction(e.getSeq(), e.getTurn(), OPP_ACTIVATE,
                    oracle.isEmpty() ? 0 : v.card(oracle), v.ability(a.getAbility()));
            }
            case PLAY_LAND:
                return e.getPlayLand().getSeat() == viewer ? null : new OppAction(e.getSeq(), e.getTurn(), OPP_LAND,
                    v.card(e.getPlayLand().getLand().getOracleId()), 0);
            case DECLARE_ATTACKERS:
                return e.getDeclareAttackers().getSeat() == viewer || e.getDeclareAttackers().getAttacksCount() == 0 ? null
                    : new OppAction(e.getSeq(), e.getTurn(), OPP_ATTACK, 0, 0);
            case DECLARE_BLOCKERS:
                return e.getDeclareBlockers().getSeat() == viewer || e.getDeclareBlockers().getBlocksCount() == 0 ? null
                    : new OppAction(e.getSeq(), e.getTurn(), OPP_BLOCK, 0, 0);
            default:
                return null;
        }
    }

    /**
     * Shard schema 19: the next-action label of a row of a seat whose request applied events up to {@code appliedSeq}
     * at game turn {@code turn}: the first opponent action after it up to the end of turn + 1, else none; unknown
     * without that seat's stream ({@code actions} null).
     */
    static void oppNextLabels(Map<String, Object> r, List<OppAction> actions, long appliedSeq, int turn) {
        OppAction next = null;
        if (actions != null) {
            for (OppAction a : actions) {
                if (a.seq() > appliedSeq) {
                    next = a.turn() <= turn + 1 ? a : null;
                    break;
                }
            }
        }
        int kind = actions == null ? OPP_UNKNOWN : next == null ? OPP_NONE : next.kind();
        r.put("lbl_opp_next_kind", kind);
        r.put("lbl_opp_next_card", next == null ? 0 : next.card());
        r.put("lbl_opp_next_key", next == null ? 0 : next.key());
    }

    /** Writes the game's shard; returns its path. */
    public Path write(Hello hello, List<Decided> decided, GameOver over) throws IOException {
        return write(hello, decided, over, Map.of());
    }

    /** {@code extra}: more schema metadata (e.g. "reproducible": false where the shadow's hang safeguard fired). */
    public Path write(Hello hello, List<Decided> decided, GameOver over, Map<String, String> extra) throws IOException {
        return write(hello, decided, List.of(), over, extra);
    }

    /**
     * {@code boundaries}: the seat's turn-boundary headers (shard schema 12), written after the decision rows as
     * value-only rows ({@link #ROW_BOUNDARY}); empty without a shadow.
     */
    public Path write(Hello hello, List<Decided> decided, List<DecisionRequest> boundaries, GameOver over,
                      Map<String, String> extra) throws IOException {
        return write(hello, decided, boundaries, over, extra, null);
    }

    /**
     * {@code oppActions}: per agent seat, the opponent actions of its event stream in order ({@link #oppAction}), or
     * null where the streams were not kept (labels unknown).
     */
    public Path write(Hello hello, List<Decided> decided, List<DecisionRequest> boundaries, GameOver over,
                      Map<String, String> extra, Map<Integer, List<OppAction>> oppActions) throws IOException {
        Map<String, PrivilegedRecord> privileged = new HashMap<>();
        for (PrivilegedRecord p : over.getPrivilegedList()) {
            privileged.put(p.getDecisionId() + "/" + p.getSeat(), p);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        long oovBefore = encoder.vocab().oovCountOnThisThread();
        List<Decided> withSteps = new ArrayList<>();
        for (Decided d : decided) {
            withSteps.add(needsSteps(d.response()) ? new Decided(d.request(), withSteps(d.request(), d.response())) : d);
        }
        decided = withSteps;
        Life life = life(decided, boundaries, over);
        for (Decided d : decided) {
            long oovStart = encoder.vocab().oovCountOnThisThread();
            // protocol 21: the combat summary agent-core encoded is on the answer
            Encoder.Encoded e = encoder.encode(magicdosa.agent.search.CombatFeatures.asEncoded(d.request(), d.response()));
            int oov = (int) (encoder.vocab().oovCountOnThisThread() - oovStart);
            PrivilegedRecord priv = privileged.get(d.request().getDecisionId() + "/" + d.request().getSeat());
            List<Integer> chosen = new ArrayList<>(); // the request's candidates earlier steps chose (Encoder.step)
            List<DecisionStep> steps = d.response().getStepsList();
            for (int s = 0; s < steps.size(); s++) {
                Map<String, Object> r = row(hello, d, e, steps.get(s), s, steps.size(), chosen, priv, over, oov, life);
                oppNextLabels(r, oppActions == null ? null : oppActions.get(d.request().getSeat()),
                    d.request().getAppliedSeq(), d.request().getObservation().getGame().getTurn()); // shard schema 19
                rows.add(r);
                StepCandidate picked = steps.get(s).getCandidates(steps.get(s).getChosen());
                if (picked.hasIndex()) {
                    chosen.add(picked.getIndex());
                }
            }
        }
        for (DecisionRequest b : boundaries) {
            Map<String, Object> r = boundaryRow(hello, b, over, life);
            oppNextLabels(r, null, 0, 0); // value-only rows: unknown
            rows.add(r);
        }
        Files.createDirectories(dir);
        Path file = dir.resolve(hello.getGameId() + ".arrow");
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("protocol_version", String.valueOf(Versions.PROTOCOL));
        meta.put("shard_schema_version", String.valueOf(SHARD_SCHEMA_VERSION));
        meta.put("encoder_version", String.valueOf(AgentCore.ENCODER_VERSION));
        meta.put("vocab_version", String.valueOf(encoder.vocab().version()));
        meta.put("model_version", modelVersion);
        meta.put("policy", policy);
        // the match this game belongs to (3단계 게임 전 샤드 항목, 2026-11-24): our deck, the opponent's, game number
        meta.put("match_id", hello.getMatchId());
        meta.put("game_number", String.valueOf(hello.getGameNumber()));
        // the handicap of a mulligan measurement ("n0,n1", empty: none): such shards are never training data
        meta.put("forced_mulligans", hello.getForcedMulligansList().stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        int me = hello.getAgentSeatsCount() > 0 ? hello.getAgentSeats(0) : 0;
        meta.put("agent_seat", String.valueOf(me));
        if (!decided.isEmpty()) {
            for (var mp : decided.get(0).request().getObservation().getMatch().getPlayersList()) {
                String deck = mp.getDeckName() + (mp.getDeckVersion().isEmpty() ? "" : "@" + mp.getDeckVersion());
                meta.put(mp.getSeat() == me ? "our_deck" : "opponent_deck", deck);
            }
        }
        meta.put("engine", hello.getAdapter() + " " + hello.getEngineVersion());
        meta.put("global_features", String.join(",", Encoder.GLOBAL));
        meta.put("token_features", String.join(",", Encoder.TOKEN));
        meta.put("candidate_features", String.join(",", Encoder.CANDIDATE));
        meta.put("deck_features", String.join(",", Encoder.DECK));
        meta.put("hand_pool_rule", HandPrior.POOL_75_IN_GAME_1 ? "75 in every game" : "game 1 main 60, games 2-3 the 75");
        meta.put("oov", String.valueOf(encoder.vocab().oovCountOnThisThread() - oovBefore));
        // the pregame settings this agent-core ran with (2026-12-13): a self-play run launched without the exploration
        // mulligan property (hand-made gen1-2x / x4b3 / x4b4 pipelines) is told by its shards, not by its row counts
        meta.put("pregame_value_network", String.valueOf(Boolean.getBoolean("magicdosa.pregame.valueNetwork")));
        meta.put("pregame_explore_mulligan", System.getProperty("magicdosa.pregame.exploreMulligan", "0"));
        meta.putAll(extra);
        write(file, rows, meta);
        return file;
    }

    /**
     * Shard schema 17: each seat's life at the start of each game turn, by turn, and at the game's end (null when no
     * observation was recorded). One per {@link #write} call: a writer serves several games at once.
     */
    private record Life(Map<Integer, int[]> byTurn, int[] last) {}

    /**
     * Shard schema 17: life at the start of each game turn, from the turn-boundary headers (taken at the turn's start)
     * and, for turns without one, the turn's earliest decision; and the life the game ended with (the last observation,
     * a player who lost on life at 0).
     */
    private static Life life(List<Decided> decided, List<DecisionRequest> boundaries, GameOver over) {
        Map<Integer, int[]> out = new HashMap<>();
        for (DecisionRequest b : boundaries) {
            out.putIfAbsent(b.getObservation().getGame().getTurn(), life(b.getObservation()));
        }
        int lastTurn = -1;
        int[] last = null;
        for (Decided d : decided) {
            var o = d.request().getObservation();
            out.putIfAbsent(o.getGame().getTurn(), life(o));
            if (o.getGame().getTurn() >= lastTurn) {
                lastTurn = o.getGame().getTurn();
                last = life(o);
            }
        }
        int[] finalLife = last == null ? null : last.clone();
        if (finalLife != null && over.hasWinnerSeat() && over.getReason() == magicdosa.protocol.v1.GameEndReason.GAME_END_REASON_LIFE) {
            for (int s = 0; s < finalLife.length; s++) {
                if (s != over.getWinnerSeat()) {
                    finalLife[s] = 0;
                }
            }
        }
        return new Life(out, finalLife);
    }

    private static int[] life(magicdosa.protocol.v1.Observation o) {
        int[] l = new int[Math.max(2, o.getPlayersCount())];
        for (var p : o.getPlayersList()) {
            if (p.getSeat() < l.length) {
                l[p.getSeat()] = p.getLife();
            }
        }
        return l;
    }

    /** Shard schema 17: the life labels of a row of {@code seat} at game turn {@code turn}. */
    private static void lifeLabels(Map<String, Object> r, int seat, int turn, GameOver over, Life life) {
        for (int k = 1; k <= 2; k++) {
            int[] l = turn + k > over.getTurns() ? life.last() : life.byTurn().get(turn + k);
            boolean ended = turn + k > over.getTurns();
            r.put("lbl_life_ended_" + k, ended ? 1 : 0);
            r.put("lbl_life_my_" + k, l == null ? Float.NaN : Math.max(0, l[seat]) / 20f);
            r.put("lbl_life_opp_" + k, l == null ? Float.NaN : Math.max(0, l[1 - seat]) / 20f);
        }
    }

    /**
     * A turn-boundary header's row (shard schema 12): encoded as the search's leaf network encodes it (the request as
     * built, one step offering its single pass candidate, nothing chosen before), value only: no decider, no search, no
     * privileged labels, {@code row_kind} {@link #ROW_BOUNDARY}, {@code decision_id} 0.
     */
    private Map<String, Object> boundaryRow(Hello hello, DecisionRequest b, GameOver over, Life life) {
        long oovStart = encoder.vocab().oovCountOnThisThread();
        Encoder.Encoded e = encoder.encode(b);
        int oov = (int) (encoder.vocab().oovCountOnThisThread() - oovStart);
        DecisionStep step = DecisionStep.newBuilder().addCandidates(StepCandidate.newBuilder().setIndex(0)).setChosen(0).build();
        Decided d = new Decided(b, DecisionResponse.newBuilder().setGameId(b.getGameId()).addSteps(step).build());
        Map<String, Object> r = row(hello, d, e, step, 0, 1, new ArrayList<>(), null, over, oov, life);
        r.put("row_kind", ROW_BOUNDARY);
        return r;
    }

    private Map<String, Object> row(Hello hello, Decided d, Encoder.Encoded e, DecisionStep step, int s, int steps,
                                    List<Integer> chosen, PrivilegedRecord priv, GameOver over, int oov, Life life) {
        DecisionRequest q = d.request();
        Map<String, Object> r = new HashMap<>();
        r.put("game_id", hello.getGameId());
        r.put("match_id", hello.getMatchId());
        r.put("decision_id", q.getDecisionId());
        r.put("game_number", hello.getGameNumber());
        r.put("seat", q.getSeat());
        r.put("acting_seat", q.hasActingSeat() ? q.getActingSeat() : q.getSeat());
        r.put("decision_type", q.getTypeValue());
        r.put("step", s);
        r.put("steps", steps);
        r.put("bundle_id", q.hasBundle() ? q.getBundle().getId() : 0L);   // Q18: 0 when the request is not a bundle step
        r.put("bundle_step", q.hasBundle() ? q.getBundle().getStep() : 0);
        r.put("decider", step.getDeciderValue());
        r.put("prior", step.getMethod().getPriorValue());
        r.put("search_ran", step.getMethod().hasRan());
        r.put("search_skip_reason", step.getMethod().getSkippedValue());
        r.put("search_rollout", step.getMethod().hasRan() ? step.getMethod().getRan().getRolloutValue() : 0);
        r.put("search_horizon", step.getMethod().hasRan() ? step.getMethod().getRan().getHorizonValue() : 0);
        r.put("search_leaf_evaluation", step.getMethod().hasRan() ? step.getMethod().getRan().getLeafEvaluationValue() : 0);
        r.put("search_tree_reuse", step.getMethod().hasRan() && step.getMethod().getRan().getTreeReuse() ? 1 : 0);
        r.put("search_inherited_visits", step.getMethod().hasRan() ? step.getMethod().getRan().getInheritedVisits() : 0L);
        r.put("search_nodes", step.getMethod().hasRan() ? step.getMethod().getRan().getNodes() : 0L);
        r.put("search_budget", step.getMethod().hasRan() ? step.getMethod().getRan().getBudget() : 0L);
        // shard schema 9 (search health): simulations started and those not backed up (failed), 0 without search
        r.put("search_simulations", step.getMethod().hasRan() ? step.getMethod().getRan().getSimulations() : 0L);
        r.put("search_failed_sims", step.getMethod().hasRan() ? step.getMethod().getRan().getFailed() : 0L);
        // shard schema 6: the full budget (protocol 28 and older runs recorded none: their budget was the full one)
        r.put("search_full_budget", !step.getMethod().hasRan() ? 0L : step.getMethod().getRan().getFullBudget() != 0
            ? step.getMethod().getRan().getFullBudget() : step.getMethod().getRan().getBudget());
        r.put("search_seed", step.getMethod().hasRan() ? step.getMethod().getRan().getSeed() : 0L);
        r.put("chosen", step.getChosen());
        r.put("visit_ratio", toList(step.getVisitRatioList()));
        r.put("search_status", searchStatus(step));
        r.put("search_algorithm", step.getMethod().hasRan() ? step.getMethod().getRan().getAlgorithmValue() : 0);
        r.put("search_gumbel_noise", step.getMethod().hasRan() && step.getMethod().getRan().getGumbelNoise() ? 1 : 0);
        r.put("not_teacher_choice", step.getSubstituted() ? 1 : 0); // audit S4: not the teacher's own answer
        // shard schema 7: a payment step of mana payment A′ (protocol 30)
        r.put("payment_format", q.getType() == magicdosa.protocol.v1.DecisionType.DECISION_TYPE_MANA_PAYMENT ? 1 : 0);
        // shard schema 5: the settings that change the targets (completed-Q constants, combat leaf, arms, copy knowledge)
        magicdosa.protocol.v1.SearchRun run = step.getMethod().hasRan() ? step.getMethod().getRan() : null;
        r.put("search_gumbel_k", run == null ? 0 : run.getGumbelK());
        r.put("search_c_visit", run == null ? Float.NaN : run.getCVisit());
        r.put("search_c_scale", run == null ? Float.NaN : run.getCScale());
        r.put("search_q_normalize", run != null && run.getQNormalize() ? 1 : 0);
        // shard schema 8: the completed-Q normalizer floors (protocol 33)
        r.put("search_q_floor", run == null ? Float.NaN : run.getQFloor());
        r.put("search_q_floor_tree", run == null ? Float.NaN : run.getQFloorTree());
        r.put("search_prior_mix", run == null ? Float.NaN : run.getPriorMix()); // shard schema 11 (protocol 40)
        r.put("search_combat_leaf", run == null ? 0 : run.getCombatLeafValue());
        r.put("search_root_arms", run != null && run.getRootArms() ? 1 : 0);
        r.put("search_copy_knowledge", run != null && run.getCopyKnowledge() ? 1 : 0);
        r.put("search_node_key", run == null ? 0 : run.getNodeKeyValue()); // shard schema 9 (protocol 35)
        r.put("search_carry", run == null ? 0 : run.getCarryValue()); // shard schema 13 (protocol 41)
        r.put("search_common_deals", run != null && run.getCommonDeals() ? 1 : 0); // shard schema 16 (protocol 48)
        r.put("search_leaf_value", run == null ? 0 : run.getLeafValueValue()); // shard schema 18 (protocol 51)
        r.put("search_match_leverage", run == null ? 0f : run.getMatchLeverage()); // shard schema 18 (protocol 51)
        // shard schema 20 (protocol 52): where the turn playout was cut; a run before protocol 39 has no turn playout
        r.put("search_playout_max_requests", run == null || run.getTurnPlayout()
            != magicdosa.protocol.v1.TurnPlayout.TURN_PLAYOUT_POLICY ? -1 : run.getTurnPlayoutMaxRequests());
        r.put("search_playout_cut_quiet", run != null && run.getTurnPlayoutCutQuiet() ? 1 : 0);
        // shard schema 19 (protocol 51, docs/value-shape.md): the per-deal value spread, recording only
        boolean deals = run != null && run.hasDealValues() && run.getDealValues().getCount() > 0;
        r.put("search_deals_n", deals ? run.getDealValues().getCount() : 0);
        r.put("search_deals_mean", deals ? run.getDealValues().getMean() : Float.NaN);
        r.put("search_deals_var", deals ? run.getDealValues().getVariance() : Float.NaN);
        r.put("search_deals_below", deals ? run.getDealValues().getBelowHalf() : Float.NaN);
        r.put("search_deals_above", deals ? run.getDealValues().getAboveHalf() : Float.NaN);
        r.put("search_deals_extreme", deals ? run.getDealValues().getExtreme() : Float.NaN);
        // shard schema 21 (protocol 56, recording only): the search's cost, on the step that carries it
        if (step.getDiagnostics().hasSearchCost()) {
            magicdosa.protocol.v1.SearchCost cost = step.getDiagnostics().getSearchCost();
            r.put("search_tree_decisions", cost.getTreeDecisions());
            r.put("search_playout_decisions", cost.getPlayoutDecisions());
            r.put("search_leaf_evaluations", cost.getLeafEvaluations());
            r.put("search_network_runs", cost.getNetworkRuns());
            r.put("search_network_calls", cost.getNetworkCalls());
            r.put("search_cpu_ms", cost.getCpuMs());
        }
        r.put("search_depth_mean", run == null ? Float.NaN : run.getDepthMean());
        r.put("search_depth_max", run == null ? 0 : run.getDepthMax());
        r.put("search_leaf_view", run == null ? 0 : run.getLeafViewValue()); // shard schema 10 (protocol 37)
        r.put("row_kind", ROW_DECISION); // shard schema 12
        // shard schema 14 (protocol 43): the mulligan values a value-network MULLIGAN compared
        magicdosa.protocol.v1.MulliganValues mv = step.getDiagnostics().hasMulligan() ? step.getDiagnostics().getMulligan() : null;
        r.put("mull_keep", mv == null ? Float.NaN : mv.getKeep());
        r.put("mull_v6", mv == null ? Float.NaN : mv.getV6());
        r.put("mull_v5", mv == null ? Float.NaN : mv.getV5());
        r.put("mull_v4", mv == null ? Float.NaN : mv.getV4());
        r.put("mull_hands6", mv == null ? 0 : mv.getHands6());
        r.put("mull_hands5", mv == null ? 0 : mv.getHands5());
        r.put("mull_hands4", mv == null ? 0 : mv.getHands4());
        r.put("mull_cached", mv == null ? 0 : mv.getCached() ? 2 : 1);
        r.put("mull_explored", mv != null && mv.getExplored() ? 1 : 0); // shard schema 15 (protocol 44)
        r.put("game_turn", q.getObservation().getGame().getTurn());
        lifeLabels(r, q.getSeat(), q.getObservation().getGame().getTurn(), over, life); // shard schema 17
        r.put("search_leaf_model", run == null ? "" : run.getLeafModel());
        r.put("search_leaf_model_sha256", run == null ? "" : run.getLeafModelSha256());
        r.put("kill_check", d.response().getKillCheckValue());    // per decision: the same on every step of it
        r.put("kill_check_approximate", d.response().getKillCheckApproximate() ? 1 : 0);
        r.put("search_root_value", step.getMethod().hasRan() ? step.getMethod().getRan().getRootEstimate() : Float.NaN);
        // per candidate of the step (parallel to visit_ratio): N, Q and the prior logit, NaN where missing
        List<Integer> visits = new ArrayList<>();
        List<Float> meanQ = new ArrayList<>();
        List<Float> prior = new ArrayList<>();
        List<Integer> dealsN = new ArrayList<>();
        List<Float> dealsMean = new ArrayList<>();
        List<Float> dealsVar = new ArrayList<>();
        for (magicdosa.protocol.v1.CandidateStats c : step.getCandidateStatsList()) {
            visits.add((int) Math.min(Integer.MAX_VALUE, c.getVisits()));
            meanQ.add(c.hasMeanValue() ? c.getMeanValue() : Float.NaN);
            prior.add(c.hasPrior() ? c.getPrior() : Float.NaN);
            boolean dv = c.hasDealValues() && c.getDealValues().getCount() > 0;
            dealsN.add(dv ? c.getDealValues().getCount() : 0);
            dealsMean.add(dv ? c.getDealValues().getMean() : Float.NaN);
            dealsVar.add(dv ? c.getDealValues().getVariance() : Float.NaN);
        }
        r.put("cand_deals_n", dealsN);
        r.put("cand_deals_mean", dealsMean);
        r.put("cand_deals_var", dealsVar);
        r.put("cand_visits", visits);
        r.put("cand_q", meanQ);
        r.put("cand_prior", prior);
        boolean draw = !over.hasWinnerSeat();
        r.put("is_draw", draw);
        r.put("result", draw ? 0f : over.getWinnerSeat() == q.getSeat() ? 1f : 0f);
        r.put("end_reason", over.getReasonValue());
        r.put("turns", over.getTurns());
        r.put("oov", oov);
        r.put("global", toList(e.global()));
        // this step's candidates: the request's candidates still open, plus "done"
        List<Integer> stepCandidates = new ArrayList<>();
        for (StepCandidate c : step.getCandidatesList()) {
            stepCandidates.add(c.hasIndex() ? c.getIndex() : -1);
        }
        Encoder.Step st = Encoder.step(e, stepCandidates, chosen);
        r.put("token_feat", toList(st.tokenFeat()));
        r.put("token_kind", toList(e.tokenKind()));
        r.put("token_card", toList(e.tokenCard()));
        r.put("token_key", toList(e.tokenKey()));
        r.put("attr_token", toList(e.attrToken()));
        r.put("attr_string", toList(e.attrString()));
        r.put("attr_value", toList(e.attrValue()));
        r.put("rel_src", toList(e.relSrc()));
        r.put("rel_dst", toList(e.relDst()));
        r.put("rel_kind", toList(e.relKind()));
        r.put("deck_card", toList(e.deckCard()));
        r.put("deck_count", toList(e.deckCount()));
        r.put("deck_group", toList(e.deckGroup()));
        r.put("deck_feat", toList(e.deckFeat())); // encoder 12 item 3 (placement B): Encoder.DECK per deck token
        r.put("cand_kind", toList(st.candKind()));
        r.put("cand_ref0", toList(st.candRef0()));
        r.put("cand_ref1", toList(st.candRef1()));
        r.put("cand_card", toList(st.candCard()));
        r.put("cand_key", toList(st.candKey()));
        r.put("cand_string", toList(st.candString()));
        r.put("cand_feat", toList(st.candFeat()));
        // critic and belief labels (Q11): hidden cards of this decision's moment, by vocabulary index
        List<Integer> oppHand = new ArrayList<>(), myLib = new ArrayList<>(), oppLib = new ArrayList<>();
        List<Integer> oppHidden = new ArrayList<>(); // shard schema 19: the hand cards this seat cannot name
        if (priv != null) {
            Privileged p = priv.getPrivileged();
            Map<Long, String> identity = new HashMap<>();
            // a library card the seat can name (revealed on top, put back known) is not hidden from it: its identity is
            // in the observation, not in the privileged identities
            for (GameObject g : q.getObservation().getObjectsList()) {
                if (!g.getOracleId().isEmpty()) {
                    identity.put(g.getId(), g.getOracleId());
                }
            }
            for (HiddenIdentity h : p.getIdentitiesList()) {
                identity.put(h.getId(), h.getOracleId());
            }
            for (GameObject g : q.getObservation().getObjectsList()) {
                if (g.getZone() == Zone.ZONE_HAND && g.getOwnerSeat() != q.getSeat()) {
                    oppHand.add(encoder.vocab().card(identity.getOrDefault(g.getId(), g.getOracleId())));
                    if (g.getOracleId().isEmpty()) {
                        oppHidden.add(encoder.vocab().card(identity.getOrDefault(g.getId(), "")));
                    }
                }
            }
            for (var lib : p.getLibrariesList()) {
                List<Integer> out = lib.getSeat() == q.getSeat() ? myLib : oppLib;
                for (long id : lib.getIdsList()) {
                    out.add(encoder.vocab().card(identity.getOrDefault(id, "")));
                }
            }
        }
        r.put("priv_opp_hand", oppHand);
        r.put("lbl_opp_hand_hidden", oppHidden);
        r.put("lbl_opp_hand_valid", priv == null ? 0 : 1);
        r.put("priv_my_library", myLib);
        r.put("priv_opp_library", oppLib);
        return r;
    }

    private static List<Float> toList(float[] a) {
        List<Float> out = new ArrayList<>(a.length);
        for (float f : a) {
            out.add(f);
        }
        return out;
    }

    private static List<Float> toList(List<Float> a) {
        return a;
    }

    private static List<Integer> toList(int[] a) {
        List<Integer> out = new ArrayList<>(a.length);
        for (int i : a) {
            out.add(i);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void write(Path file, List<Map<String, Object>> rows, Map<String, String> meta) throws IOException {
        List<Field> fields = new ArrayList<>();
        fields.add(new Field("game_id", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null));
        fields.add(new Field("match_id", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null));
        for (String c : STRING_COLS) {
            fields.add(new Field(c, FieldType.notNullable(ArrowType.Utf8.INSTANCE), null));
        }
        fields.add(new Field("decision_id", FieldType.notNullable(I64), null));
        fields.add(new Field("bundle_id", FieldType.notNullable(I64), null));
        fields.add(new Field("search_inherited_visits", FieldType.notNullable(I64), null));
        fields.add(new Field("search_nodes", FieldType.notNullable(I64), null));
        fields.add(new Field("search_budget", FieldType.notNullable(I64), null));
        fields.add(new Field("search_simulations", FieldType.notNullable(I64), null));
        fields.add(new Field("search_failed_sims", FieldType.notNullable(I64), null));
        fields.add(new Field("search_full_budget", FieldType.notNullable(I64), null));
        fields.add(new Field("search_seed", FieldType.notNullable(I64), null));
        for (String c : COST_COLS) {
            fields.add(new Field(c, FieldType.notNullable(I64), null));
        }
        fields.add(new Field("search_cpu_ms", FieldType.notNullable(F32), null));
        for (String c : INT_COLS) {
            fields.add(new Field(c, FieldType.notNullable(I32), null));
        }
        fields.add(new Field("search_ran", FieldType.notNullable(ArrowType.Bool.INSTANCE), null));
        fields.add(new Field("is_draw", FieldType.notNullable(ArrowType.Bool.INSTANCE), null));
        fields.add(new Field("result", FieldType.notNullable(F32), null));
        fields.add(new Field("search_root_value", FieldType.notNullable(F32), null));
        for (String c : FLOAT_COLS) {
            fields.add(new Field(c, FieldType.notNullable(F32), null));
        }
        for (String c : FLOAT_LISTS) {
            fields.add(listOf(c, F32));
        }
        for (String c : INT_LISTS) {
            fields.add(listOf(c, I32));
        }
        Schema schema = new Schema(fields, meta);
        try (BufferAllocator alloc = new RootAllocator();
             VectorSchemaRoot root = VectorSchemaRoot.create(schema, alloc)) {
            root.allocateNew();
            int n = rows.size();
            for (int i = 0; i < n; i++) {
                Map<String, Object> r = rows.get(i);
                ((VarCharVector) root.getVector("game_id")).setSafe(i, ((String) r.get("game_id")).getBytes(StandardCharsets.UTF_8));
                ((VarCharVector) root.getVector("match_id")).setSafe(i, ((String) r.get("match_id")).getBytes(StandardCharsets.UTF_8));
                ((BigIntVector) root.getVector("decision_id")).setSafe(i, (Long) r.get("decision_id"));
                ((BigIntVector) root.getVector("bundle_id")).setSafe(i, (Long) r.get("bundle_id"));
                ((BigIntVector) root.getVector("search_inherited_visits")).setSafe(i, (Long) r.get("search_inherited_visits"));
                ((BigIntVector) root.getVector("search_nodes")).setSafe(i, (Long) r.get("search_nodes"));
                ((BigIntVector) root.getVector("search_budget")).setSafe(i, (Long) r.get("search_budget"));
                ((BigIntVector) root.getVector("search_simulations")).setSafe(i, (Long) r.get("search_simulations"));
                ((BigIntVector) root.getVector("search_failed_sims")).setSafe(i, (Long) r.get("search_failed_sims"));
                ((BigIntVector) root.getVector("search_full_budget")).setSafe(i, (Long) r.get("search_full_budget"));
                ((BigIntVector) root.getVector("search_seed")).setSafe(i, (Long) r.get("search_seed"));
                for (String c : COST_COLS) { // shard schema 21: -1 where nothing was recorded (header rows included)
                    ((BigIntVector) root.getVector(c)).setSafe(i, ((Number) r.getOrDefault(c, -1L)).longValue());
                }
                ((Float4Vector) root.getVector("search_cpu_ms")).setSafe(i, ((Number) r.getOrDefault("search_cpu_ms", Float.NaN)).floatValue());
                for (String c : INT_COLS) {
                    ((IntVector) root.getVector(c)).setSafe(i, ((Number) r.get(c)).intValue());
                }
                ((BitVector) root.getVector("search_ran")).setSafe(i, (Boolean) r.get("search_ran") ? 1 : 0);
                ((BitVector) root.getVector("is_draw")).setSafe(i, (Boolean) r.get("is_draw") ? 1 : 0);
                ((Float4Vector) root.getVector("result")).setSafe(i, (Float) r.get("result"));
                ((Float4Vector) root.getVector("search_root_value")).setSafe(i, (Float) r.get("search_root_value"));
                for (String c : FLOAT_COLS) {
                    ((Float4Vector) root.getVector(c)).setSafe(i, (Float) r.get(c));
                }
                for (String c : STRING_COLS) {
                    ((VarCharVector) root.getVector(c)).setSafe(i, ((String) r.get(c)).getBytes(StandardCharsets.UTF_8));
                }
            }
            for (String c : FLOAT_LISTS) {
                UnionListWriter w = ((ListVector) root.getVector(c)).getWriter();
                for (int i = 0; i < n; i++) {
                    w.setPosition(i);
                    w.startList();
                    for (Float f : (List<Float>) rows.get(i).get(c)) {
                        w.writeFloat4(f);
                    }
                    w.endList();
                }
                w.setValueCount(n);
            }
            for (String c : INT_LISTS) {
                UnionListWriter w = ((ListVector) root.getVector(c)).getWriter();
                for (int i = 0; i < n; i++) {
                    w.setPosition(i);
                    w.startList();
                    for (Integer v : (List<Integer>) rows.get(i).get(c)) {
                        w.writeInt(v);
                    }
                    w.endList();
                }
                w.setValueCount(n);
            }
            for (FieldVector v : root.getFieldVectors()) {
                v.setValueCount(n);
            }
            root.setRowCount(n);
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING); // a game ID seen before fails (shard error) instead of overwriting
                 ArrowFileWriter writer = ZSTD_LEVEL <= 0 ? new ArrowFileWriter(root, null, ch)
                     : new ArrowFileWriter(root, null, ch, null, org.apache.arrow.vector.ipc.message.IpcOption.DEFAULT,
                         ZstdCodec.factory(ZSTD_LEVEL), org.apache.arrow.vector.compression.CompressionUtil.CodecType.ZSTD,
                         java.util.Optional.of(ZSTD_LEVEL))) {
                writer.start();
                writer.writeBatch();
                writer.end();
            }
        }
    }

    private static Field listOf(String name, ArrowType item) {
        return new Field(name, FieldType.notNullable(ArrowType.List.INSTANCE),
            List.of(new Field("item", FieldType.notNullable(item), null)));
    }
}
