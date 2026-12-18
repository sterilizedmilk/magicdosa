package magicdosa.agent.search;

import forge.ai.simulation.GameStateEvaluator;
import forge.game.Game;
import forge.game.GameOutcome;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.deck.Deck;
import magicdosa.adapter.forge.AgentPlayerController;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DelegatingClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ForgeRandom;
import magicdosa.adapter.forge.LogSink;
import magicdosa.agent.shadow.GameCopier;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.PairLimit;
import magicdosa.protocol.v1.SelectionConstraints;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.LongFunction;

/**
 * IS-MCTS over a shadow game (phase 3; design: 그림자·탐색 "탐색용 복제기", "탐색 분기 단위"). Every simulation copies
 * the shadow game at the root decision ({@link GameCopier}), deals the cards the root seat cannot see anew (uniform
 * belief, 3단계 기획 쟁점 1), and plays the copy with Forge's own loop. Both seats are our decision layer
 * ({@link AgentPlayerController}) over a session whose client is the search: in the tree it answers from the tree
 * (each step of a multi-select is a node), out of it Forge AI answers (the rollout policy, a delegation inside the
 * copy). The simulation ends at the start of the root seat's next turn or at the game's end; the leaf value is Forge's
 * {@code GameStateEvaluator} (3단계 기획 쟁점 4) or the result.
 *
 * <p>Skeleton limits (phase 3, written while the phase-2 gate ran; not run against games yet):
 * <ul>
 *   <li>Roots are priority decisions only; a root inside an action (targets, modes while casting) needs the copy from
 *       the point before the action with the choices made so far replayed (design), not done yet.</li>
 *   <li>The root seat's library is dealt anew except the cards Forge shows it (no use of the positions the shadow
 *       session knows from scry and the like yet).</li>
 *   <li>A copy shares the shadow's lobby players: a mind-control effect inside a simulation would bind to the shadow
 *       session.</li>
 *   <li>Out of the tree the rollout policy plays ({@link #withRollout}): by default both seats get plain Forge AI
 *       controllers at the first loop step after the walk leaves the tree (2026-11-26 user decision, early stage
 *       only); with {@code ROLLOUT_POLICY_LAYER} the decision layer stays and delegates each decision to Forge AI.</li>
 * </ul>
 * Decision types delegated inside simulations (decision 2, 11-16): mana payment (pool allocation), damage assignment,
 * trigger order, and the pre-game ones.
 */
public final class ForgeSearchGame implements SearchGame, TreeReuse.Names, SubtreeCarry.Root {
    /**
     * The game's waiting triggers (a guard: a simulation must never add to the source game's; Forge's copier once let a
     * copy's spent mana queue ManaExpend triggers in the shadow, which then held every copy).
     */
    static int waiting(Game g) {
        List<?> w = waitingList(g);
        return w == null ? -1 : w.size();
    }

    private static final Field WAITING_TRIGGERS;

    static {
        Field f = null;
        try {
            f = forge.game.trigger.TriggerHandler.class.getDeclaredField("waitingTriggers");
            f.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            // left null: waiting() reports -1
        }
        WAITING_TRIGGERS = f;
    }

    /** The trigger handler's waiting list itself (never changed here), or null. */
    static List<?> waitingList(Game g) {
        try {
            return WAITING_TRIGGERS == null ? null : (List<?>) WAITING_TRIGGERS.get(g.getTriggerHandler());
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    /** What a waiting list holds, by trigger mode ("ManaExpend", ...), for the diagnosis of a changed source. */
    static List<String> waitingModes(List<?> w) {
        List<String> out = new ArrayList<>();
        for (Object o : w) {
            out.add(o instanceof forge.game.trigger.TriggerWaiting t ? String.valueOf(t.getMode()) : String.valueOf(o));
        }
        return out;
    }

    /** Types the rollout policy answers even in the tree (3단계 기획 쟁점 2: delegated, rates recorded). */
    /**
     * Decisions searched at the root: priority (the shadow waits at a priority point) and the combat declarations (the
     * copy goes back to the step before and Forge's loop asks again). Roots inside an action are not done yet.
     */
    public static final Set<DecisionType> ROOTS = Set.of(DecisionType.DECISION_TYPE_PRIORITY,
        DecisionType.DECISION_TYPE_DECLARE_ATTACKERS, DecisionType.DECISION_TYPE_DECLARE_BLOCKERS);

    /**
     * Decisions inside an action searched at the root (3단계 기획 쟁점 2: targets, modes / X / costs, scry, surveil,
     * cards from the top): each copy starts from the anchor (a copy made at the root seat's last priority decision) and
     * replays the root seat's recorded answers since then, the other seat passing, until the engine asks the root
     * decision again (design: 그림자·탐색 "루트가 하위 결정이면 직전 상위 지점에서 복제한 뒤 이미 내린 선택을 다시 적용").
     */
    public static final Set<DecisionType> INNER_ROOTS = Set.of(DecisionType.DECISION_TYPE_TARGET,
        DecisionType.DECISION_TYPE_CHOOSE_OPTION, DecisionType.DECISION_TYPE_CHOOSE_CARDS);

    /**
     * The active seat's discard to hand size in the cleanup step (2026-12-01 directive, delegation removal P2): a
     * turn-based action no priority decision precedes in its step, so no anchor exists; searched at the root like a
     * combat declaration, the copy going back to the end of the end step ({@link PhaseState#rewindToCleanup}). Told
     * from the request alone: a card choice in the cleanup step with no source, the stack empty, by the active seat.
     */
    public static boolean cleanupDiscard(DecisionRequest r) {
        magicdosa.protocol.v1.GameGlobal g = r.getObservation().getGame();
        return r.getType() == DecisionType.DECISION_TYPE_CHOOSE_CARDS && g.getStep() == magicdosa.protocol.v1.Step.STEP_CLEANUP
            && r.getContext().getSourceId() == 0 && r.getObservation().getStackCount() == 0 && r.getSeat() == g.getActiveSeat();
    }

    /** A root searched without an anchor: {@link #ROOTS} and the {@link #cleanupDiscard}. */
    public static boolean rootWithoutAnchor(DecisionRequest r) {
        return ROOTS.contains(r.getType()) || cleanupDiscard(r);
    }

    /**
     * The root seat's last priority point: a copy of the shadow made there and the root seat's decisions answered
     * since (that priority decision first), as the real game recorded them; {@code tops}: per seat, the cards that were on top of its library at the anchor, top first, as the record shows
     * them to the root seat since (taken or looked at from the top; the shadow's Forge card numbers now, -1 for a card
     * whose ID is hidden). {@code others}: the other seat's actions since the anchor; {@code own}: the root seat's casts
     * and activations since (their payments name the sources of the steps no request asked). {@code record}: what else
     * the root seat's stream shows of the other seat since. {@code afterShuffles}: per seat, for each shuffle of its
     * library the record shows since the anchor (in order), the cards taken or looked at from the top after it, as
     * {@code tops} (lh-15-g1 decision 150: a fetch land's shuffle inside the anchored turn, then two surveils and
     * Expressive Iteration). {@code ownSeen}: the shadow's Forge card numbers of the cards the record shows the root seat
     * itself saw since the anchor (its own looks, draws and reveals, named in its stream); a look only the other seat made
     * at the root seat's library is in {@code tops} (which objects) but not here (what they are; audit 12-14 S1).
     */
    public record Anchor(Game game, List<magicdosa.protocol.v1.DecisionRecord> replay, Map<Integer, List<Integer>> tops,
                         List<magicdosa.protocol.v1.Event> others, List<magicdosa.protocol.v1.Event> own, OtherRecord record,
                         Map<Integer, List<List<Integer>>> afterShuffles, Set<Integer> ownSeen) {
        public Anchor(Game game, List<magicdosa.protocol.v1.DecisionRecord> replay, Map<Integer, List<Integer>> tops,
                      List<magicdosa.protocol.v1.Event> others, List<magicdosa.protocol.v1.Event> own, OtherRecord record,
                      Map<Integer, List<List<Integer>>> afterShuffles) {
            this(game, replay, tops, others, own, record, afterShuffles, Set.of());
        }

        public Anchor(Game game, List<magicdosa.protocol.v1.DecisionRecord> replay, Map<Integer, List<Integer>> tops,
                      List<magicdosa.protocol.v1.Event> others, List<magicdosa.protocol.v1.Event> own, OtherRecord record) {
            this(game, replay, tops, others, own, record, Map.of());
        }

        public Anchor(Game game, List<magicdosa.protocol.v1.DecisionRecord> replay) {
            this(game, replay, Map.of(), List.of(), List.of(), OtherRecord.NONE);
        }

        public Anchor(Game game, List<magicdosa.protocol.v1.DecisionRecord> replay, Map<Integer, List<Integer>> tops) {
            this(game, replay, tops, List.of(), List.of(), OtherRecord.NONE);
        }

        public Anchor(Game game, List<magicdosa.protocol.v1.DecisionRecord> replay, Map<Integer, List<Integer>> tops,
                      List<magicdosa.protocol.v1.Event> others) {
            this(game, replay, tops, others, List.of(), OtherRecord.NONE);
        }
    }

    /**
     * The other seat's public choices since the anchor, as the root seat's stream shows them. {@code choices}: its
     * {@code ResolutionChoice}, {@code TriggerOrderChoice} and {@code TriggeredAbilityStacked} events in order;
     * {@code triggered}: the {@code AbilityTriggered} event of each ability those name (its source and key);
     * {@code fromHand}: its cards whose first move since the anchor was out of its hand (their IDs before the move);
     * {@code fromLibrary}: its cards whose first move since the anchor was out of its library into a zone the root seat
     * sees (a fetched land, a milled or exiled card; their IDs before the move);
     * {@code tokens}: the tokens either seat made since the anchor (their IDs at creation), by name.
     */
    public record OtherRecord(List<magicdosa.protocol.v1.Event> choices,
                              Map<Long, magicdosa.protocol.v1.AbilityTriggered> triggered, List<Long> fromHand,
                              List<Long> fromLibrary, Map<Long, String> tokens) {
        public static final OtherRecord NONE = new OtherRecord(List.of(), Map.of(), List.of(), List.of(), Map.of());

        public OtherRecord(List<magicdosa.protocol.v1.Event> choices,
                           Map<Long, magicdosa.protocol.v1.AbilityTriggered> triggered, List<Long> fromHand) {
            this(choices, triggered, fromHand, List.of(), Map.of());
        }
    }

    private final Anchor anchor;
    private magicdosa.protocol.v1.RolloutPolicy rollout = SearchConfig.DEFAULT_ROLLOUT;
    private magicdosa.protocol.v1.SearchHorizon horizon = SearchConfig.DEFAULT_HORIZON;
    private magicdosa.protocol.v1.LeafEvaluation leafEvaluation = SearchConfig.DEFAULT_LEAF_EVALUATION;

    /** Null: simulations play on to the horizon; else the network values the node where the walk leaves the tree. */
    private magicdosa.agent.model.Evaluator leafNetwork;

    /**
     * Leaf evaluation by a network (an option, off by default; the phase-3 gate is network-free): a simulation stops at
     * the decision where the walk leaves the tree, and the value is the network's for that request (the deciding seat's
     * P(win), turned to the root seat's). A simulation that ends or reaches the horizon before leaving the tree is valued
     * as before. Null turns it off.
     */
    public ForgeSearchGame withNetworkLeaf(magicdosa.agent.model.Evaluator network) {
        return withNetworkLeaf(network, null);
    }

    /**
     * {@link #withNetworkLeaf(magicdosa.agent.model.Evaluator)} whose network cache starts with {@code previousCache}'s
     * answers (an earlier search of the same seat this turn, done; {@link magicdosa.agent.model.NetworkCache#KEEP_BYTES}).
     */
    public ForgeSearchGame withNetworkLeaf(magicdosa.agent.model.Evaluator network,
                                           magicdosa.agent.model.NetworkCache previousCache) {
        if (MatchValue.ON && network != null && !network.hasMatchValue()) {
            throw new IllegalArgumentException("-Dmagicdosa.search.leafValue=match: the leaf model has no match-result head"
                + " (match_value output, model 5; docs/match-value.md)");
        }
        this.leafNetwork = network;
        this.netCache = network == null ? null : new magicdosa.agent.model.NetworkCache(network,
            magicdosa.agent.model.NetworkCache.MODE, previousCache);
        if (!LEAF_PLAYOUT.isEmpty() && !LEAF_PLAYOUT.equals("policy") && !LEAF_PLAYOUT.equals("forge-ai")
                && !LEAF_PLAYOUT.equals("random")) {
            throw new IllegalArgumentException("unknown leaf playout " + LEAF_PLAYOUT + " (policy, forge-ai, random)");
        }
        this.playoutPolicy = network == null ? null : new magicdosa.agent.policy.NetworkPolicy(net("playout"), "playout");
        return this;
    }

    /**
     * This search's exact cache of the leaf network's answers ({@link magicdosa.agent.model.NetworkCache}, property
     * {@code magicdosa.search.netCache}); null without a leaf network.
     */
    private magicdosa.agent.model.NetworkCache netCache;

    /** The leaf network as {@code caller} asks it, through this search's cache (the network itself when the cache is off). */
    private magicdosa.agent.model.Evaluator net(String caller) {
        return netCache.view(caller);
    }

    /** This search's network cache (measurement), null without a leaf network. */
    public magicdosa.agent.model.NetworkCache netCache() {
        return netCache;
    }

    /** The leaf playout's uniform random player ({@link #LEAF_PLAYOUT} "random"), its numbers from each request's seed. */
    private static final magicdosa.agent.policy.RandomPolicy RANDOM_PLAYOUT = new magicdosa.agent.policy.RandomPolicy();

    /** The leaf playout's policy head player ({@link #LEAF_PLAYOUT} "policy"). */
    private magicdosa.agent.policy.NetworkPolicy playoutPolicy;

    /**
     * Leaf-horizon experiment (2026-11-27 planning decision; off by default, not recorded in SearchRun): with a network
     * leaf, {@code -Dmagicdosa.search.leafPlayout=policy|forge-ai|random} plays a simulation on after it leaves the tree,
     * with the network's policy head (its most probable action at each step), Forge AI on the decision layer, or the
     * uniform random policy (from each request's seed), until the
     * opponent's next turn has ended (the root seat's first turn start after an opponent turn began after the root's
     * turn); the network then values the first request asked there. The in-tree walk stops at that boundary as well, in
     * place of the horizon. The copy stays observed (the network reads each request's observation).
     */
    static final String LEAF_PLAYOUT = System.getProperty("magicdosa.search.leafPlayout", "");

    private boolean playout() {
        return leafNetwork != null && !LEAF_PLAYOUT.isEmpty();
    }

    /**
     * Turn playout (2026-12-05 user decision on audit-search F4, option 가; default {@code policy}): with a leaf network, a
     * simulation that leaves the tree inside the root seat's turn is not valued there. The leaf network's policy head
     * (its most probable candidate, each seat on its own request) answers both seats until the turn boundary, which the
     * horizon then values ({@link #boundaryValue}, the root seat's information set), so a "pass" arm that stops at the
     * root seat's next decision this turn and an arm that walks to the horizon are valued at the same moment. Types the
     * search always delegates ({@link #DELEGATED}: mana payment) stay as everywhere in the copy. A game that ends on the
     * way is valued exactly. {@code off} (property {@code magicdosa.search.turnPlayout=off}) values the exit at once, as in
     * protocol 38. It takes the place of the combat leaf for in-turn exits. Recorded as SearchRun.turn_playout.
     */
    public static volatile String TURN_PLAYOUT = turnPlayout(System.getProperty("magicdosa.search.turnPlayout", "policy"));

    /**
     * The turn playout's length (SearchRun.turn_playout_max_requests): after this many requests answered by the policy
     * head the network values the next request asked, wherever it is (property
     * {@code magicdosa.search.turnPlayoutMaxRequests}); 0 (default): no cap, the playout reaches the turn boundary.
     */
    public static volatile int TURN_PLAYOUT_MAX_REQUESTS = Integer.getInteger("magicdosa.search.turnPlayoutMaxRequests", 0);

    /**
     * Prototype (2026-12-15, default off; {@code magicdosa.search.turnPlayoutCutQuiet}): with a cap on the turn playout's
     * length, the cut waits for a quiet request ({@link #quiet}), the policy head answering until then, so the network
     * never values a spell or a triggered ability (an evoke's sacrifice) that has not resolved. The turn boundary still
     * ends the playout, and so does {@link #QUIET_WAIT_MAX}. Recorded as SearchRun.turn_playout_cut_quiet.
     */
    public static volatile boolean TURN_PLAYOUT_CUT_QUIET = Boolean.getBoolean("magicdosa.search.turnPlayoutCutQuiet");

    /**
     * What bounds the wait for a quiet request: after this many requests answered by the policy head the cut comes at the
     * next request wherever it is (counted "quiet wait over"), so a loop of triggers or activations that never empties the
     * stack cannot run on. A playout to the turn boundary answers about 10 requests.
     */
    public static volatile int QUIET_WAIT_MAX = Integer.getInteger("magicdosa.search.turnPlayoutQuietWaitMax", 50);

    /** Nothing waits to resolve and no action is under way: a priority or combat declaration with an empty stack. */
    static boolean quiet(DecisionType type, Game g) {
        return (type == DecisionType.DECISION_TYPE_PRIORITY || type == DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
            || type == DecisionType.DECISION_TYPE_DECLARE_BLOCKERS) && g.getStack().isEmpty() && !g.getStack().isResolving();
    }

    static String turnPlayout(String v) {
        return switch (v) {
            case "policy", "on", "true" -> "policy";
            case "off", "false", "" -> "off";
            default -> throw new IllegalArgumentException("magicdosa.search.turnPlayout: policy or off, not " + v);
        };
    }

    /** Whether this search plays in-turn tree exits on to the turn boundary ({@link #TURN_PLAYOUT}). */
    boolean turnPlayoutOn() {
        return leafNetwork != null && !playout() && TURN_PLAYOUT.equals("policy");
    }

    /** {@link #TURN_PLAYOUT} measurement over the JVM: simulations played on, and the requests the playouts answered. */
    public static final java.util.concurrent.atomic.LongAdder TURN_PLAYOUTS = new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder TURN_PLAYOUT_STEPS = new java.util.concurrent.atomic.LongAdder();

    /**
     * Combat leaf (2026-11-29 user directive, item 1: confirmed kills left unclosed; on by default since the user's
     * 2026-11-29 decision after the measurement in docs/search.md): with a network leaf, the combat leaf ({@code
     * -Dmagicdosa.search.combatLeaf=forge-ai}, the default, or {@code random}) keeps a simulation that leaves the tree
     * inside combat (declare attackers through combat damage, {@link #inCombat}) from being valued there: the copy plays
     * on with a fast policy (Forge AI on the decision layer, the uniform random policy from each request's seed, or, as a
     * measurement switch, {@code policy}: the leaf network's policy head) until combat damage is over, and the network then values the first request asked after it (a
     * game that ends meanwhile is valued exactly: 1 / 0). Mana payment stays Forge AI's (damage assignment and trigger
     * order are the fast policy's since P3, {@link #TREE_ORDER_AND_DAMAGE}), and the rest of a multi-step selection the walk left part-way (an attack
     * declaration) is finished at random, as in a rollout. {@code off} (a switch) values the tree exit wherever it is.
     * Read when a search starts.
     */
    public static String combatLeafSetting(magicdosa.protocol.v1.SearchHorizon h) {
        String set = System.getProperty("magicdosa.search.combatLeaf");
        return combatLeaf(set != null ? set : "forge-ai");
    }

    static String combatLeaf(String v) {
        return switch (v) {
            case "off", "", "false" -> "off";
            case "forge-ai", "true" -> "forge-ai";
            case "random" -> "random";
            // 2026-12-01 (delegation removal S2): the leaf network's policy head answers both seats until combat damage
            // is over; a measurement switch, not a default (the default is the user's decision)
            case "policy" -> "policy";
            default -> throw new IllegalArgumentException("magicdosa.search.combatLeaf: off, forge-ai, random or policy, not " + v);
        };
    }

    /** This search's combat leaf ({@link #combatLeafSetting}; set again with the search's horizon). */
    private String combatLeaf = combatLeafSetting(SearchConfig.DEFAULT_HORIZON);

    private boolean combatLeafOn() {
        return leafNetwork != null && !playout() && !combatLeaf.equals("off");
    }

    /** From the declare attackers step through the combat damage step (first strike included). */
    static boolean inCombat(PhaseHandler ph) {
        PhaseType p = ph.getPhase();
        return p == PhaseType.COMBAT_DECLARE_ATTACKERS || p == PhaseType.COMBAT_DECLARE_BLOCKERS
            || p == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE || p == PhaseType.COMBAT_DAMAGE;
    }

    /** Thrown inside a simulation that reached its network leaf; the value is kept on the client too. */
    private static final class LeafReached extends RuntimeException {
        LeafReached() {
            super("network leaf", null, false, false);
        }
    }

    /** The rollout policy of this search's simulations (the search's {@link SearchConfig#rollout()}). */
    public ForgeSearchGame withRollout(magicdosa.protocol.v1.RolloutPolicy p) {
        this.rollout = p;
        return this;
    }

    /** The search's rollout policy, horizon and leaf evaluation ({@link SearchConfig}). */
    public ForgeSearchGame withSettings(SearchConfig c) {
        this.reuse = c.gumbel() != null ? TreeReuse.Mode.OFF : TreeReuse.MODE; // Gumbel search starts fresh
        this.rollout = c.rollout();
        this.horizon = c.horizon();
        this.combatLeaf = combatLeafSetting(c.horizon());
        this.leafEvaluation = c.leafEvaluation();
        this.policyPrior = c.gumbel() != null && c.gumbel().policyPrior();
        return this;
    }

    /** The search's policy prior ({@link SearchConfig.Gumbel#policyPrior()}): tree decisions carry the network's policy. */
    private boolean policyPrior;

    /**
     * Anchored deals put the cards the root seat knows at their anchor positions ({@link Anchor#tops}, default);
     * {@code -Dmagicdosa.search.anchorOrder=false}: the earlier guess (cards that left on top, the rest where they are).
     */
    public static volatile boolean ANCHOR_ORDER =
        Boolean.parseBoolean(System.getProperty("magicdosa.search.anchorOrder", "true"));

    /**
     * Whether the root seat knows the shadow's card {@code n} now that it has left the library: it is in a zone the seat
     * sees (Forge's own view), or a hand card the seat knows (a discard spell's reveal), never by the shadow's sample.
     */
    private boolean knownOutside(Game shadow, int n, Player viewer) {
        Card now = shadow.findById(n);
        if (now == null || now.isInZone(ZoneType.Library)) {
            return false;
        }
        return now.getView().canBeShownTo(viewer.getView()) || seenNow.contains(n);
    }

    /** A copy of the shadow at the root seat's priority decision, to start anchored searches from. */
    /**
     * {@link #anchorCopy} at the root seat's own combat declaration (12-14 delegation removal): the copy goes back to the
     * start of the declaration ({@link PhaseState#rewindToDeclaration}), so a copy made from it asks the declaration
     * again (answered from the record) and goes on to the decisions inside it (an attack trigger's target).
     */
    public static Game declarationAnchorCopy(Game shadow) {
        Game copy = anchorCopy(shadow);
        PhaseState.rewindToDeclaration(copy);
        return copy;
    }

    public static Game anchorCopy(Game shadow) {
        // with the sideboards: a card the record shows after the anchor may still be in one here (see deal)
        GameCopier copier = new GameCopier(shadow).withStack(true).withSideboards(true);
        Game copy = copier.makeCopy();
        copy.AI_TIMEOUT = 600;
        PhaseState.copy(shadow, copy, copier);
        return copy;
    }
    /** Forge card numbers of the cards in hands and libraries the root seat can see at the root (kept when dealing). */
    private final Set<Integer> seenNow = new java.util.HashSet<>();
    /**
     * Per seat other than the root seat, the cards in its hand the root seat knows now (a hand a discard spell shows):
     * an anchor older than the reveal may hold them elsewhere (the shadow's earlier sample), see {@link #deal}.
     */
    private final Map<Integer, Set<Integer>> seenInHandNow = new HashMap<>();
    /** Forge card numbers of the cards the other seat cast or played from its hand since the anchor. */
    private final Set<Integer> playedSinceAnchor = new java.util.HashSet<>();
    /**
     * Forge card numbers of the cards the other seat took out of its library since the anchor into a zone the root seat
     * sees (a fetched land): in its library at the anchor, so the copy's replayed search finds them (cover3 c3-7-2-g2
     * decision 255: Verdant Catacombs fetched a Forest that the deal had put in the hand, the copy's fetch took another
     * land, the recorded Erode was never cast and its controller's "Search your library?", the root, never asked).
     */
    private final Set<Integer> fetchedSinceAnchor = new java.util.HashSet<>();
    /** Per seat, the library positions of the shadow's cards at the root (Forge card number -> index from the top). */
    private final Map<Integer, Map<Integer, Integer>> libraryPositionsNow = new HashMap<>();
    /** Per seat, the positions of the library cards the root seat sees at the root. */
    private final Map<Integer, Map<Integer, Integer>> seenLibraryPositions = new HashMap<>();
    /** Per seat, the library positions at the root of the cards the root seat sees there (no offset for cards that left). */
    private final Map<Integer, Map<Integer, Integer>> seenAtRoot = new HashMap<>();
    /** Per seat, the cards that left the library since the anchor and that the root seat knows now (drawn, milled, fetched). */
    private final Map<Integer, Set<Integer>> knownLeft = new HashMap<>();

    /**
     * Whether trigger order and combat damage division are tree decisions inside a simulation (2026-12-01 directive,
     * delegation removal P3; default on). Off (property {@code magicdosa.search.treeOrderAndDamage=false}) leaves them
     * to the copy's Forge AI as before, for comparison.
     */
    /**
     * How a tree node below the root is keyed when the tree is not reused (Gumbel; 2026-12-03 audit G5): {@code canonical}
     * (default) by {@link CanonicalKey#node}, the information key with the entity IDs renumbered, its actions by their
     * canonical names; {@code raw} (property {@code magicdosa.search.nodeKey=raw}) by the copy session's raw information
     * key, as before. A copy session numbers its objects in an order of its own, so with the raw key one information set
     * got a new key in every simulation and the tree never grew past the first new request (Mutagenic Growth at 2 life
     * was valued before its life was paid). Recorded as SearchRun.node_key. Not final: tests switch it.
     */
    public static boolean NODE_KEY_CANONICAL = switch (System.getProperty("magicdosa.search.nodeKey", "canonical")) {
        case "canonical" -> true;
        case "raw" -> false;
        default -> throw new IllegalArgumentException("magicdosa.search.nodeKey: canonical or raw");
    };

    /**
     * Tests only (search-health check, 2026-12-03 decision B): every tree key and its actions, as the tree sees them;
     * null in play.
     */
    public static volatile java.util.function.Consumer<String> KEY_TRACE;
    /**
     * Tests only: changes a copy session's seed (its entity ID salt, protocol 26 / B2) and nothing else, so two searches
     * of one root differ only in how the copies number their objects; null in play.
     */
    public static volatile java.util.function.LongUnaryOperator COPY_SEED_TWEAK;
    /** Tests only: every request a copy's session asks (either seat), as asked; null in play. */
    public static volatile java.util.function.Consumer<DecisionRequest> COPY_REQUEST_TRACE;
    /**
     * Measurement only (loop-find, 2026-12-18; ported for branch cost): every request a copy's session asks (either
     * seat), its answer (null when the walk ended there; empty when the engine answered) and where it was answered
     * ("root", "tree" or "playout"). Null in play; no search reads it.
     */
    public static volatile CopyDecisionTrace COPY_DECISION_TRACE;

    /** See {@link #COPY_DECISION_TRACE}. */
    public interface CopyDecisionTrace {
        void accept(DecisionRequest request, DecisionResponse response, String where, Game copy, ForgeGameSession session);
    }

    private static long copySessionSeed(long seed) {
        java.util.function.LongUnaryOperator t = COPY_SEED_TWEAK;
        return t == null ? seed : t.applyAsLong(seed);
    }

    /** Measurement: count the tree's requests by type, and those with candidates sharing a name (tests set it). */
    public static boolean NODE_KEY_STATS = Boolean.getBoolean("magicdosa.search.nodeKeyStats");

    static final boolean TREE_ORDER_AND_DAMAGE =
        Boolean.parseBoolean(System.getProperty("magicdosa.search.treeOrderAndDamage", "true"));

    static final Set<DecisionType> DELEGATED = TREE_ORDER_AND_DAMAGE
        ? Set.of(DecisionType.DECISION_TYPE_MANA_PAYMENT,
            DecisionType.DECISION_TYPE_MULLIGAN, DecisionType.DECISION_TYPE_BOTTOM_CARDS,
            DecisionType.DECISION_TYPE_PLAY_OR_DRAW, DecisionType.DECISION_TYPE_SIDEBOARD)
        : Set.of(DecisionType.DECISION_TYPE_MANA_PAYMENT,
            DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT, DecisionType.DECISION_TYPE_TRIGGER_ORDER,
            DecisionType.DECISION_TYPE_MULLIGAN, DecisionType.DECISION_TYPE_BOTTOM_CARDS,
            DecisionType.DECISION_TYPE_PLAY_OR_DRAW, DecisionType.DECISION_TYPE_SIDEBOARD);

    /** Scale of the score difference in the leaf value's logistic (property magicdosa.search.evalScale). */
    static final double EVAL_SCALE = Double.parseDouble(System.getProperty("magicdosa.search.evalScale", "400"));
    /**
     * How the network values the horizon (2026-11-28 directive, option 2): {@code on} (default) values the turn boundary
     * at once, from the observation alone ({@link #boundaryValue}); {@code first-request} plays on to the new turn's
     * first request and values it with its legal actions (protocol 16's way); {@code measure} does the latter and also
     * computes the boundary value, to compare the two ({@link #boundaryDiff}). Property magicdosa.search.boundary.
     */
    enum Boundary { ON, FIRST_REQUEST, MEASURE }

    static final Boundary BOUNDARY = switch (System.getProperty("magicdosa.search.boundary", "on")) {
        case "on", "true" -> Boundary.ON;
        case "first-request", "false" -> Boundary.FIRST_REQUEST;
        case "measure" -> Boundary.MEASURE;
        default -> throw new IllegalArgumentException("magicdosa.search.boundary: on, first-request or measure");
    };
    /**
     * Whose information set every leaf is valued in (2026-12-04 audit-search F1): {@code root} (default) values each leaf
     * (tree exit, combat leaf, horizon) as the root seat sees it; {@code asked} (property
     * {@code magicdosa.search.leafView=asked}) values it as the seat asked there, as before. That seat was mostly the
     * opponent, whose view of the root seat's hidden hand is a belief average, so holding a land, discarding one or not
     * attacking looked better than playing it out. Recorded as SearchRun.leaf_view. Not final: tests switch it.
     */
    public static boolean LEAF_ROOT_VIEW = switch (System.getProperty("magicdosa.search.leafView", "root")) {
        case "root" -> true;
        case "asked" -> false;
        default -> throw new IllegalArgumentException("magicdosa.search.leafView: root or asked");
    };
    /**
     * Whose request the boundary value is: the active player's (who is asked first in the new turn) or the root seat's.
     * Unset: as {@link #LEAF_ROOT_VIEW} (the root seat by default, the active seat with leafView=asked).
     */
    static boolean boundaryRootView() {
        String v = System.getProperty("magicdosa.search.boundaryView", "");
        return v.isEmpty() ? LEAF_ROOT_VIEW : "root".equals(v);
    }

    /**
     * Tests only (2026-12-04 F1): every leaf valuation's request seat and kind ("exit", "combat", "horizon", "playout"),
     * as valued; null in play.
     */
    public static volatile java.util.function.BiConsumer<String, Integer> LEAF_TRACE;

    private static void traceLeaf(String kind, int seat) {
        java.util.function.BiConsumer<String, Integer> t = LEAF_TRACE;
        if (t != null) {
            t.accept(kind, seat);
        }
    }
    private static final java.util.concurrent.atomic.DoubleAdder BOUNDARY_DIFF = new java.util.concurrent.atomic.DoubleAdder();
    private static final java.util.concurrent.atomic.LongAdder BOUNDARY_N = new java.util.concurrent.atomic.LongAdder();
    /** {@link #combatLeafSetting} measurement: requests the combat playouts answered, over the JVM. */
    static final java.util.concurrent.atomic.LongAdder COMBAT_PLAYOUT_STEPS = new java.util.concurrent.atomic.LongAdder();

    /** Measurement ({@link Boundary#MEASURE}): simulations compared and the mean absolute difference, boundary - first request. */
    public static String boundaryDiff() {
        long n = BOUNDARY_N.sum();
        return "boundary value vs first request: n=" + n + " meanAbsDiff=" + (n == 0 ? "-" : String.format("%.4f", BOUNDARY_DIFF.sum() / n));
    }

    /**
     * The value at the turn boundary for the root seat, without the new turn's legal actions: the observation of the
     * seat that is asked first in the new turn (the active player; {@link #boundaryRootView}: the root seat, the default since 2026-12-04 F1), in the
     * header the first request would have (priority in the upkeep, held by the active player, one of one), with a single
     * pass candidate the network's policy output is not read for. Only the value head is used; the encoder and the model
     * are the ones every request goes through ({@code ForgeGameSession.reask}, {@code Evaluator.evaluate}).
     */
    private double boundaryValue(ForgeGameSession s, Game copy) {
        long t = magicdosa.agent.Timing.start(); // measurement only
        int active = copy.getRegisteredPlayers().indexOf(copy.getPhaseHandler().getPlayerTurn());
        int seat = boundaryRootView() ? rootSeat : active;
        double v = seatValue(s, copy, seat, active, magicdosa.protocol.v1.Step.STEP_UPKEEP, "boundary");
        traceLeaf("horizon", seat);
        magicdosa.agent.Timing.addHistogram("search.boundaryValue", t);
        return seat == rootSeat ? v : 1 - v;
    }

    /**
     * The network's value of the copy's state for {@code seat}, from that seat's own observation (its information set),
     * without legal actions: a priority request with a single pass candidate whose policy output is not read, priority
     * shown with {@code prioritySeat}, the step {@code step} (null: the current one). The candidates of a request the
     * other seat is asked would name its hidden cards, so a leaf valued for the root seat never takes them.
     */
    private double seatValue(ForgeGameSession s, Game copy, int seat, int prioritySeat, magicdosa.protocol.v1.Step step,
                             String caller) {
        DecisionRequest r = BoundaryHeader.request(s, copy, root.getGameId(), seat, prioritySeat, step);
        return leaf(net(caller).evaluate(r, List.of(0), List.of()));
    }

    /**
     * A network answer as a leaf value for the answer's seat: P(win this game), or with
     * {@code -Dmagicdosa.search.leafValue=match} the match-result head's P(win the match) (docs/match-value.md).
     */
    private static double leaf(magicdosa.agent.model.Evaluator.Evaluation e) {
        return MatchValue.of(e);
    }

    /** The root seat's games won and the opponent's, before this game (match value, docs/match-value.md). */
    private int[] rootScore() {
        return MatchValue.score(root, rootSeat);
    }

    /**
     * Match value: the root's leverage L (how much this game moves the match), by which the Gumbel floors are scaled so
     * they keep their meaning in game-value units; 1 with game value.
     */
    @Override
    public double valueScale() {
        if (!MatchValue.ON) {
            return 1;
        }
        int[] s = rootScore();
        return MatchValue.leverage(s[0], s[1]);
    }

    /**
     * The leaf value for the root seat of request {@code r} (2026-12-04 F1): the root seat's own request is valued as it
     * is (with its candidates); the other seat's is valued as the root seat sees that state ({@link #seatValue}), unless
     * {@link #LEAF_ROOT_VIEW} is off (then the other seat's view, flipped, as before).
     */
    private double leafFor(DecisionRequest r, ForgeGameSession s, Game copy, double askedSeatValue, String kind) {
        if (r.getSeat() == rootSeat) {
            traceLeaf(kind, rootSeat);
            return askedSeatValue;
        }
        if (!LEAF_ROOT_VIEW) {
            traceLeaf(kind, r.getSeat());
            return 1 - askedSeatValue;
        }
        traceLeaf(kind, rootSeat);
        return seatValue(s, copy, rootSeat, r.getSeat(), null, "root-view leaf");
    }

    /**
     * Check (2026-11-29 audit B1, {@code -Dmagicdosa.search.checkRootObservation=true}, never read by a decision): each
     * simulation compares the copy's root request with the real one, observation by observation
     * ({@link CanonicalKey#observation}), counted as "root observation: ..." in the search counts and in the totals below.
     */
    public static volatile boolean CHECK_ROOT_OBSERVATION = Boolean.getBoolean("magicdosa.search.checkRootObservation");
    /** With {@link #CHECK_ROOT_OBSERVATION}: the samples carry both observations in full (diagnosis). */
    public static volatile boolean DUMP_ROOT_OBSERVATION = Boolean.getBoolean("magicdosa.search.checkRootObservationDump");
    public static final java.util.concurrent.atomic.LongAdder ROOT_OBSERVATION_CHECKED = new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder ROOT_OBSERVATION_DIFFERENT = new java.util.concurrent.atomic.LongAdder();
    /** The first differences found ({@link #CHECK_ROOT_OBSERVATION}). */
    public static final List<String> ROOT_OBSERVATION_SAMPLES = new ArrayList<>();
    /** The kinds of difference sampled so far ({@link #ROOT_OBSERVATION_SAMPLES} keeps one per new kind). */
    public static final java.util.Set<String> ROOT_OBSERVATION_KINDS = new java.util.HashSet<>();
    /** The roots (game/decision) found different so far (guarded by {@link #ROOT_OBSERVATION_SAMPLES}). */
    static final java.util.Set<String> ROOT_OBSERVATION_DECISIONS = new java.util.HashSet<>();

    /**
     * The copies know what the shadow session knows (2026-11-29 audit B1, default); {@code
     * -Dmagicdosa.search.inheritKnowledge=false} gives the earlier copies that start knowing nothing (to compare).
     */
    /** {@link LazyHand}: collapses done and the sum of their P(no usable card held) (measurement). */
    public static final java.util.concurrent.atomic.LongAdder LAZY_COLLAPSES = new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.DoubleAdder LAZY_P_NONE = new java.util.concurrent.atomic.DoubleAdder();
    /** Diagnosis: print every collapse. */
    static final boolean LAZY_TRACE = Boolean.getBoolean("magicdosa.search.lazyHand.trace");
    /**
     * Measurement only (lazy hand distribution check, 12-13): {@code -Dmagicdosa.search.lazyHand.handLog=<file>} appends
     * one TSV line per collapse (pool, exclusions, the filler hand before, the hand after, S, k) and one per tree exit
     * (the other seat's hidden hand and pool there). Null when unset: nothing is computed.
     */
    static final java.io.PrintWriter HAND_LOG = handLog(System.getProperty("magicdosa.search.lazyHand.handLog"));
    private static final java.util.concurrent.atomic.AtomicLong HAND_LOG_SIMS = new java.util.concurrent.atomic.AtomicLong();

    private static java.io.PrintWriter handLog(String file) {
        if (file == null || file.isEmpty()) {
            return null;
        }
        try {
            return new java.io.PrintWriter(new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file, true), java.nio.charset.StandardCharsets.UTF_8), true);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String names(java.util.Collection<Card> cards) {
        List<String> n = new ArrayList<>();
        for (Card c : cards) {
            n.add(c.getName());
        }
        java.util.Collections.sort(n);
        return String.join("|", n);
    }
    /** {@link LazyHand}: visits of each collapse point (the walk's path and the collapse count) in this search. */
    private final Map<String, long[]> collapseVisits = new java.util.concurrent.ConcurrentHashMap<>();
    /** {@link LazyHand}: this search's salt for the collapse strata (the root request's seed: random per decision). */
    private final long lazySalt;
    /**
     * {@link LazyHand}: the usable-now names S per collapse point, computed once per search (the castable-now query costs
     * milliseconds; search-efficiency-1212 measured 2.3-31 ms over the whole unseen pool). Any S that does not depend on
     * the hidden hand keeps the collapse exact, so reusing one simulation's S at the same point in another is exact too;
     * S only decides how well the strata split. Kept per name: the pool at one point can differ between simulations (a
     * card drawn in the tree is decided and leaves it), so a name the point has not been asked about yet is asked then
     * (12-13: Endurance, drawn in the first simulation at a point, was missing from the point's S in later ones).
     */
    private final Map<String, Map<String, Boolean>> collapseUsable = new java.util.concurrent.ConcurrentHashMap<>();
    /** {@link #LAZY_TRACE} diagnosis only: the first public key and message of the other seat at each tree path. */
    private final Map<String, String[]> publicKeysByPath = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, DecisionRequest> publicMessagesByPath = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger publicDiffsPrinted = new java.util.concurrent.atomic.AtomicInteger();

    /** What {@link CanonicalKey#publicNode} keys, before renumbering (diagnosis). */
    static DecisionRequest publicMessage(DecisionRequest r, Set<Long> hidden) {
        magicdosa.protocol.v1.Observation.Builder o = r.getObservation().toBuilder().clearObjects()
            .clearPotentialCasts().clearAvailableMana().clearOpponentAvailableMana().clearCombatSummary()
            .clearDerivedInputs();
        for (magicdosa.protocol.v1.GameObject g : r.getObservation().getObjectsList()) {
            if (!hidden.contains(g.getId())) {
                o.addObjects(g);
            }
        }
        return infoMessage(r.toBuilder().setObservation(o).build());
    }

    private static final Field ZONE_CARDS;

    static {
        try {
            ZONE_CARDS = forge.game.zone.Zone.class.getDeclaredField("cardList");
            ZONE_CARDS.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A zone's own card list (lazy hand's query moves cards for a moment without events: Zone.setCards fires one). */
    static forge.game.card.CardCollection zoneList(forge.game.zone.Zone z) {
        try {
            return (forge.game.card.CardCollection) ZONE_CARDS.get(z);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static volatile boolean INHERIT_KNOWLEDGE = Boolean.parseBoolean(System.getProperty("magicdosa.search.inheritKnowledge", "true"));

    /** Safeguard against a copy that never reaches the horizon (loop steps, never time). */
    static final int MAX_LOOP_STEPS = Integer.getInteger("magicdosa.search.maxLoopSteps", 20_000);

    private final Game shadow;
    private final ForgeGameSession shadowSession;
    private final DecisionRequest root;
    private final int rootSeat;
    private final CardKeys keys;
    private final List<Deck> decks;
    private final int[] gamesWon;
    private final String matchId;
    private final int gameNumber;
    private final List<String> rootActions;
    /** The root request's candidates by name, in candidate order. */
    private final List<String> rootNames;

    /** Merge identical root candidates into one arm (default; {@code -Dmagicdosa.search.rootArms=false} to compare). */
    static final boolean ROOT_ARMS = Boolean.parseBoolean(System.getProperty("magicdosa.search.rootArms", "true"));
    /**
     * Root arms by {@link CanonicalKey#armName} (default, 2026-12-06: hand cards and plain lands compared loosely) or by
     * the exact {@link CanonicalKey#contentName} as before ({@code -Dmagicdosa.search.armMerge=content}, for comparison).
     */
    static final boolean LOOSE_ARMS = !"content".equals(System.getProperty("magicdosa.search.armMerge", "loose"));
    /** Root actions that are identical to an earlier one (same action on objects of identical content) -> that one. */
    private final Map<String, String> rootArms = new HashMap<>();

    @Override
    public Map<String, String> rootArms() {
        return rootArms;
    }

    /** Subtree carry-over: the root seat's tree nodes (G5 key) -> their type and sorted canonical candidate names. */
    private final Map<String, String> nodeSignatures = new java.util.concurrent.ConcurrentHashMap<>();
    /** Subtree carry-over: the root request's G5 node key and canonical candidate names, computed once. */
    private CanonicalKey.Canon rootNode;

    static String signature(DecisionType type, List<String> names) {
        List<String> sorted = new ArrayList<>(names);
        java.util.Collections.sort(sorted);
        return type.name() + "|" + String.join(" ;; ", sorted);
    }

    /**
     * The request without agent-core's own inputs derived from the state (combat summary, available mana, derived
     * inputs, candidate outlooks): the real request carries them, a tree request never does (they are computed at the
     * leaves), so a key over them never matched a tree node (2026-12-06 measurement).
     */
    static DecisionRequest derivedFree(DecisionRequest r) {
        return r.toBuilder().clearCandidateOutlooks().setObservation(r.getObservation().toBuilder().clearCombatSummary()
            .clearAvailableMana().clearOpponentAvailableMana().clearDerivedInputs()).build();
    }

    private CanonicalKey.Canon rootNode() {
        if (rootNode == null) {
            rootNode = CanonicalKey.node(derivedFree(root));
        }
        return rootNode;
    }

    @Override
    public String rootNodeKey() {
        return rootNode().key();
    }

    @Override
    public String rootNodeSignature() {
        return signature(root.getType(), rootNode().candidates());
    }

    @Override
    public String rootNodeName(String rootAction) {
        if (DONE.equals(rootAction)) {
            return DONE;
        }
        int i = rootNames.indexOf(rootAction);
        return i < 0 ? null : rootNode().candidates().get(i);
    }

    /** Diagnosis ({@link SubtreeCarry#DEBUG}): the root seat's tree nodes -> the renumbered message their key hashes. */
    final Map<String, com.google.protobuf.Message> nodeMessages = new java.util.concurrent.ConcurrentHashMap<>();

    /** Diagnosis: a root-seat node's renumbered key message (kept with {@link SubtreeCarry#DEBUG}); null if not kept. */
    public com.google.protobuf.Message nodeMessage(String info) {
        return nodeMessages.get(info);
    }

    /** Diagnosis: the root's renumbered key message, as a tree node of the root seat would have it. */
    com.google.protobuf.Message rootNodeMessage() {
        return CanonicalKey.nodeMessage(derivedFree(root));
    }

    /** Subtree carry-over: the signatures of the searches whose nodes this search's carried root brought along. */
    private java.util.function.Function<String, String> inheritedSignatures;

    /** Subtree carry-over: a carried root's nodes were made by earlier searches, whose signatures this one answers too. */
    public void inheritNodeSignatures(java.util.function.Function<String, String> earlier) {
        this.inheritedSignatures = earlier;
    }

    /** Subtree carry-over: a root-seat tree node's signature ({@link #rootNodeSignature}); null if not kept. */
    public String nodeSignature(String info) {
        String s = nodeSignatures.get(info);
        return s == null && inheritedSignatures != null ? inheritedSignatures.apply(info) : s;
    }

    /** Tree reuse for this search: {@link TreeReuse#MODE}, off with Gumbel search ({@link #withSettings}). */
    private TreeReuse.Mode reuse = TreeReuse.MODE;
    /** Tree reuse measurement: a tree node's information key -> its canonical key ({@link CanonicalKey}). */
    private final Map<String, String> canonKeys = new HashMap<>();
    /** Tree reuse measurement: a tree node's information key -> its action names -> their canonical names. */
    private final Map<String, Map<String, String>> canonActions = new HashMap<>();
    /** Tree reuse diagnosis: canonical key -> the message it hashes (root seat's tree nodes). */
    final Map<String, com.google.protobuf.Message> canonMessages = new HashMap<>();
    /** Tree reuse: the root request's canonical key and its root action names -> canonical names. */
    private CanonicalKey.Canon rootCanon;
    private final Map<String, String> rootCanonByAction = new HashMap<>();

    /** The canonical key of a tree node's information key (the key itself when the tree is keyed canonically). */
    @Override
    public String canonKey(String info) {
        return reuse == TreeReuse.Mode.ON ? info : canonKeys.get(info);
    }

    /** The canonical name of an action at a tree node (the name itself when the tree is keyed canonically). */
    @Override
    public String canonAction(String info, String action) {
        if (reuse == TreeReuse.Mode.ON || DONE.equals(action)) {
            return action;
        }
        Map<String, String> m = canonActions.get(info);
        return m == null ? null : m.get(action);
    }

    /** The root request's canonical key (tree reuse on or measured), else null. */
    public String rootCanonKey() {
        ensureRootCanon();
        return rootCanon == null ? null : rootCanon.key();
    }

    /** The root request's canonical names, computed once when tree reuse is on or measured for this search. */
    private void ensureRootCanon() {
        if (rootCanon == null && reuse != TreeReuse.Mode.OFF) {
            rootCanon = CanonicalKey.of(root);
            for (int i = 0; i < rootNames.size(); i++) {
                rootCanonByAction.put(rootNames.get(i), rootCanon.candidates().get(i));
            }
        }
    }

    /** The canonical name of a root action ("done" as it is). */
    @Override
    public String rootCanonAction(String rootAction) {
        ensureRootCanon();
        return DONE.equals(rootAction) ? rootAction : rootCanonByAction.get(rootAction);
    }

    /** The searched request. */
    public DecisionRequest rootRequest() {
        return root;
    }

    /** The root action naming a candidate of the root request. */
    public String rootName(int candidate) {
        return rootNames.get(candidate);
    }

    /** The candidate index an action of the root decision's steps names; -1 for "done". */
    public int rootCandidate(String action) {
        return action.equals(DONE) ? -1 : rootNames.indexOf(action);
    }
    /** Diagnosis only (depth stats with search debug): the first root-seat request after each tree path. */
    private final Map<String, DecisionRequest> firstAfter = new HashMap<>();
    private int keyDiffsPrinted;
    /** What the simulations did, for the search's report. */
    public final Map<String, Integer> counts = new TreeMap<>();
    /**
     * Measurement only (2026-11-27 directive, depth of the tree): with {@code -Dmagicdosa.search.depthStats=true} each
     * simulation that reached the root decision counts how far its end lies from the root, in tree decisions (the
     * root's steps included), in agent requests after the root, in Forge phase steps and in turns.
     */
    static final boolean DEPTH_STATS = Boolean.getBoolean("magicdosa.search.depthStats");

    public ForgeSearchGame(Game shadow, ForgeGameSession shadowSession, DecisionRequest root, CardKeys keys, List<Deck> decks,
                           int[] gamesWon, String matchId, int gameNumber) {
        this(shadow, shadowSession, root, keys, decks, gamesWon, matchId, gameNumber, null);
    }

    /** {@code anchor}: required for {@link #INNER_ROOTS}, ignored otherwise. */
    public ForgeSearchGame(Game shadow, ForgeGameSession shadowSession, DecisionRequest root, CardKeys keys, List<Deck> decks,
                           int[] gamesWon, String matchId, int gameNumber, Anchor anchor) {
        if (!rootWithoutAnchor(root) && !(INNER_ROOTS.contains(root.getType()) && anchor != null)) {
            throw new IllegalArgumentException("not a search root: " + root.getType() + (anchor == null ? " (no anchor)" : ""));
        }
        this.anchor = rootWithoutAnchor(root) ? null : anchor;
        this.cardsBeforeAnchor = this.anchor == null ? Integer.MAX_VALUE : cardIdCounter(this.anchor.game());
        this.lazySalt = root.getSeed();
        Player viewerNow = shadow.getRegisteredPlayers().get(root.getSeat());
        for (Player p : shadow.getRegisteredPlayers()) {
            for (ZoneType z : List.of(ZoneType.Hand, ZoneType.Library)) {
                for (Card c : p.getCardsIn(z)) {
                    // what the seat's session knows (2026-11-29 audit B1: an opponent's hand card seen before, a library
                    // card put back where the seat knows it; protocol 26: not a library look a shuffle made stale);
                    // without inheritance, what Forge shows the seat
                    if (INHERIT_KNOWLEDGE ? shadowSession.knowsNow(root.getSeat(), c)
                            : c.getView().canBeShownTo(viewerNow.getView())) {
                        seenNow.add(c.getId());
                    }
                }
            }
        }
        for (Player p : shadow.getRegisteredPlayers()) {
            if (p != viewerNow) {
                Set<Integer> inHand = new java.util.HashSet<>();
                for (Card c : p.getCardsIn(ZoneType.Hand)) {
                    if (seenNow.contains(c.getId())) {
                        inHand.add(c.getId());
                    }
                }
                seenInHandNow.put(shadow.getRegisteredPlayers().indexOf(p), inHand);
                if (this.anchor != null) {
                    // the cards it cast or played since the anchor (shown now): in its hand at the anchor, so the copy can
                    // replay the action (audit G8 (a): a Lightning Bolt cast in response, missing in every copy)
                    for (magicdosa.protocol.v1.Event e : this.anchor.others()) {
                        long id = e.hasCastSpell() ? e.getCastSpell().getCardId() : e.hasPlayLand() ? e.getPlayLand().getCardId() : 0;
                        Card c = id == 0 ? null : shadowSession.cardOfFormer(id);
                        if (c != null && c.getOwner() == p) {
                            inHand.add(c.getId());
                            playedSinceAnchor.add(c.getId());
                        }
                    }
                    // the cards that left its hand since in any other way and are shown now (discarded or exiled as a
                    // cost or by an effect): in its hand at the anchor too, so the copy's replayed choice finds them
                    for (long id : this.anchor.record().fromHand()) {
                        Card c = shadowSession.cardOfFormer(id);
                        if (c != null && c.getOwner() == p && !c.isInZone(ZoneType.Hand) && !c.isInZone(ZoneType.Library)
                                && inHand.add(c.getId())) {
                            playedSinceAnchor.add(c.getId());
                            count("deal: a card that left the other seat's hand since the anchor kept in its hand");
                        }
                    }
                    for (long id : this.anchor.record().fromLibrary()) {
                        Card c = shadowSession.cardOfFormer(id);
                        if (c != null && c.getOwner() == p && !playedSinceAnchor.contains(c.getId())) {
                            fetchedSinceAnchor.add(c.getId());
                        }
                    }
                }
            }
        }
        for (Player p : shadow.getRegisteredPlayers()) {
            Map<Integer, Integer> at = new HashMap<>();
            List<Card> lib = new ArrayList<>(p.getCardsIn(ZoneType.Library));
            for (int i = 0; i < lib.size(); i++) {
                at.put(lib.get(i).getId(), i);
            }
            libraryPositionsNow.put(shadow.getRegisteredPlayers().indexOf(p), at);
        }
        // the cards the root decision itself shows (a scry's, the top cards to choose from): Forge does not mark them as
        // visible to the player, yet the root names them, so the copy must deal them where they are
        for (Candidate c : root.getCandidatesList()) {
            // a card choice names its cards by card_id, or as targets (a card from a hand the effect shows)
            long id = c.getCardId() != 0 ? c.getCardId() : c.hasTarget() && c.getTarget().hasEntityId() ? c.getTarget().getEntityId() : 0;
            if (id != 0) {
                Card card = shadowSession.cardOf(id);
                if (card != null) {
                    seenNow.add(card.getId());
                }
            }
        }
        if (this.anchor != null) {
            // the cards the root seat saw in the other seat's library since the anchor and that are still there: a
            // choice since (Surgical Extraction's search, one pick per request) showed them, and the seat knows them
            // after it closed. Without them the copy dealt that library anew, so the replayed search found fewer of
            // the named cards than the record chose from (se12-gen1a-203-g2 decision 37: "replay differs at step 3",
            // recorded CHOOSE_CARDS/3, asked /1 or /2). Only the other seat: the root seat's own library holds the
            // same cards in every deal (its hand is known), and a shuffle since makes the look stale.
            for (int n : this.anchor.ownSeen()) {
                Card c = shadow.findById(n);
                if (c != null && c.getOwner() != viewerNow && c.isInZone(ZoneType.Library)
                        && !this.anchor.afterShuffles().containsKey(shadow.getRegisteredPlayers().indexOf(c.getOwner()))
                        && seenNow.add(n)) {
                    count("deal: a card the root seat saw in the other seat's library since the anchor kept there");
                }
            }
        }
        libraryPositionsNow.forEach((seat, at) -> {
            Map<Integer, Integer> seen = new HashMap<>();
            boolean anchored = this.anchor != null && ANCHOR_ORDER && this.anchor.tops().containsKey(seat);
            if (anchored) {
                // copy fidelity (2026-12-02): an anchor is older than the root. The cards that were on top of the
                // library there are known from the record since (taken or looked at from the top, in that order,
                // ShadowGame.departures: what the root seat saw, never the shadow's sample). Those the root seat
                // knows now go back to their places in that top block, wherever they are now (in a hand, a
                // graveyard, exile, the bottom of the library after a scry or Expressive Iteration); the cards it
                // sees in the library now that were not in the block sit below it, in the order they are in now.
                // Before, the cards that left were put on top in a guessed order and the cards seen now where they
                // are now: a hand pick below the top or a scry to the bottom then made the replay look at and draw
                // other cards (trig2-1-g2, Expressive Iteration).
                List<Integer> top = this.anchor.tops().get(seat);
                Set<Integer> inTop = new java.util.HashSet<>(top);
                for (int k = 0; k < top.size(); k++) {
                    int n = top.get(k);
                    // a card of the root seat's own block that is in its library now unseen (a dig's look, the library
                    // shuffled since: sfAzoriousControl-8-g1, Monumental Henge then Arid Mesa) was seen there by the seat;
                    // only a card the seat itself saw: a look only the other seat made (Mishra's Bauble on the root
                    // seat's library) tells which object, not what it is (audit 12-14 S1)
                    boolean ownLook = OWN_LOOKS_ON_TOP && seat == root.getSeat() && this.anchor.ownSeen().contains(n);
                    if (n >= 0 && (at.containsKey(n) ? seenNow.contains(n) || ownLook : knownOutside(shadow, n, viewerNow))) {
                        if (seen.putIfAbsent(n, k) == null && at.containsKey(n) && !seenNow.contains(n)) {
                            count("anchor: own look put back on top");
                        }
                    }
                }
                List<Map.Entry<Integer, Integer>> now = new ArrayList<>(at.entrySet());
                now.sort(Map.Entry.comparingByValue());
                int fromTopAbove = 0; // cards of the block that are in the library now, above the card at hand
                for (Map.Entry<Integer, Integer> e : now) {
                    if (inTop.contains(e.getKey())) {
                        fromTopAbove++;
                    } else if (seenNow.contains(e.getKey())) {
                        seen.put(e.getKey(), top.size() + e.getValue() - fromTopAbove);
                    }
                }
            }
            // an anchor is older than the root: the cards that left a library since (drawn, milled, a surveil's) were on
            // top of it there. They go back on top in the anchor's order, where the viewer knows them now, so the replay
            // takes the same cards; the cards seen now sit as many places lower.
            List<Integer> left = new ArrayList<>();
            if (this.anchor != null) {
                for (Card c : this.anchor.game().getRegisteredPlayers().get(seat).getCardsIn(ZoneType.Library)) {
                    if (!at.containsKey(c.getId())) {
                        left.add(c.getId());
                    }
                }
            }
            Set<Integer> known = new java.util.HashSet<>();
            for (int k = 0; k < left.size(); k++) {
                Card now = shadow.findById(left.get(k));
                if (now != null && !now.isInZone(ZoneType.Library) && now.getView().canBeShownTo(viewerNow.getView())) {
                    if (!anchored) {
                        seen.put(left.get(k), k);
                    }
                    known.add(left.get(k));
                }
            }
            Map<Integer, Integer> atRoot = new HashMap<>();
            at.forEach((id, i) -> {
                if (seenNow.contains(id)) {
                    if (!anchored) {
                        seen.put(id, i + left.size());
                    }
                    atRoot.put(id, i);
                }
            });
            seenLibraryPositions.put(seat, seen);
            seenAtRoot.put(seat, atRoot);
            knownLeft.put(seat, known);
        });
        this.shadow = shadow;
        this.shadowSession = shadowSession;
        this.root = root;
        this.rootSeat = root.getSeat();
        this.keys = keys;
        this.decks = decks;
        this.gamesWon = gamesWon;
        this.matchId = matchId;
        this.gameNumber = gameNumber;
        List<String> a = new ArrayList<>();
        for (Candidate c : root.getCandidatesList()) {
            a.add(rootKey(c, id -> rootName(shadowSession, shadow, id)));
        }
        this.rootNames = List.copyOf(a);

        count("root " + root.getType().name().replace("DECISION_TYPE_", ""));
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i < root.getCandidatesCount(); i++) {
            all.add(i);
        }
        // the root decision's first step: its fitting candidates and, where it may stop at once, "done"
        this.rootActions = List.copyOf(stepActions(rootNames, fitting(root, all, List.of()), doneAllowed(root, List.of())));
        // identical candidates are one arm (2026-11-29 log review, finding 5): the first of each class stands for it;
        // hand cards and plain lands compare by CanonicalKey.armName (2026-12-06, search-redundant-1206 item C)
        Map<String, String> firstOfClass = new HashMap<>();
        for (int i = 0; i < root.getCandidatesCount(); i++) {
            String name = rootNames.get(i);
            if (!ROOT_ARMS || !rootActions.contains(name) || rootArms.containsKey(name)) {
                continue;
            }
            String rep = firstOfClass.computeIfAbsent(LOOSE_ARMS
                ? CanonicalKey.armName(root, root.getCandidates(i)) : CanonicalKey.contentName(root, root.getCandidates(i)), k -> name);
            if (!rep.equals(name)) {
                rootArms.put(name, rep);
            }
        }
        if (!rootArms.isEmpty()) {
            count("root arms: " + rootArms.size() + " identical candidates merged");
        }
    }

    @Override
    public int rootSeat() {
        return rootSeat;
    }

    private magicdosa.agent.model.Evaluator.Evaluation rootEvaluation;

    /** The leaf network's evaluation of the root request over its first step's candidates (once per search). */
    private magicdosa.agent.model.Evaluator.Evaluation rootEvaluation() {
        if (rootEvaluation == null) {
            List<Integer> candidates = new ArrayList<>();
            for (String a : rootActions) {
                candidates.add(rootCandidate(a));
            }
            rootEvaluation = net("root").evaluate(root, candidates, List.of());
        }
        return rootEvaluation;
    }

    /** The leaf network's value of the root request over its first step's candidates (once per search). */
    @Override
    public double rootValue() {
        if (leafNetwork == null || playout()) {
            return Double.NaN;
        }
        return leaf(rootEvaluation());
    }

    /** The leaf network's policy over the root's first step (the same evaluation as {@link #rootValue()}). */
    @Override
    public float[] rootPriors() {
        return leafNetwork == null ? null : rootEvaluation().priors();
    }

    @Override
    public boolean leafIsNetwork() {
        return leafNetwork != null && !playout();
    }

    @Override
    public int rootTurn() {
        return root.getObservation().getGame().getTurn();
    }

    @Override
    public List<String> rootActions() {
        return rootActions;
    }

    /** A root candidate named by Forge card numbers, which a copy keeps (the copy's entity IDs are its own). */
    static String rootKey(Candidate c, LongFunction<String> name) {
        return IdNames.text(c, name);
    }

    /**
     * A root object's name: a card by its Forge card number, an ability on the stack by its place there (a copy's
     * abilities have their own IDs and Forge numbers: e12 dry run 12-14, v8dry-game1-0-g3 decision 111, a replicated
     * Consign to Memory's new targets, prowess triggers, were e498.. in the real game and e121.. in every copy), else by
     * the entity ID. A card made since the anchor (a token) is named by its place among the cards made since then: the
     * copy makes them again as it replays the record, in the same order, but its Forge card numbers may run ahead of the
     * real game's (cover3 12-14, c3-6-1-g1 decision 50: Solitude's target, a Cori-Steel Cutter Monk made this upkeep,
     * was c154 in the shadow and c155 in every copy).
     */
    private String rootName(magicdosa.adapter.forge.ForgeGameSession s, Game game, long id) {
        Card c = s.cardOf(id);
        if (c != null) {
            return c.getId() <= cardsBeforeAnchor ? "c" + c.getId() : "n" + madeSincePlace(game, c);
        }
        int place = s.stackPlaceOf(id);
        return place >= 0 ? "s" + place : "e" + id;
    }

    /** Forge's card counter of the anchor (no card made since an anchor-less root: every card keeps its number). */
    private final int cardsBeforeAnchor;

    /** The card's place among the cards made since the anchor that are in the game outside the libraries, by number. */
    private int madeSincePlace(Game game, Card c) {
        int place = 0;
        for (Card k : game.getCardsInGame()) {
            if (k.getId() > cardsBeforeAnchor && k.getId() < c.getId() && !k.isInZone(ZoneType.Library)) {
                place++;
            }
        }
        return place;
    }

    private static final java.lang.reflect.Field CARD_ID_COUNTER = cardIdCounterField();

    private static java.lang.reflect.Field cardIdCounterField() {
        try {
            java.lang.reflect.Field f = Game.class.getDeclaredField("cardIdCounter");
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The last Forge card number the game handed out. */
    private static int cardIdCounter(Game game) {
        try {
            return CARD_ID_COUNTER.getInt(game);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private void count(String what) {
        counts.merge(what, 1, Integer::sum);
    }

    /**
     * Test only: the other seat's recorded choices before the root are left out, so its requests there are ones the
     * record does not answer (no real log has one: 0 in the gen0-c305 mixed-prior logs).
     */
    public static volatile boolean IGNORE_OTHER_CHOICES;

    /** Diagnosis only ({@code magicdosa.search.replayTrace}): the other seat's replayed priorities before the root. */
    static final boolean REPLAY_TRACE = Boolean.getBoolean("magicdosa.search.replayTrace");

    private Boolean fromSideboard;

    private boolean seenInHand(int n) {
        return seenInHandNow.values().stream().anyMatch(h -> h.contains(n));
    }

    /** Whether the anchor holds a card in a sideboard that the copy must deal (shown by the record since; see deal). */
    private boolean fromSideboard() {
        if (fromSideboard == null) {
            boolean any = false;
            if (anchor != null) {
                for (Card c : anchor.game().getCardsIn(ZoneType.Sideboard)) {
                    Card now = shadow.findById(c.getId()); // null while it is in a sideboard
                    any |= now != null && (playedSinceAnchor.contains(c.getId()) || seenInHand(c.getId())
                        || seenLibraryPositions.values().stream().anyMatch(m -> m.containsKey(c.getId())));
                }
            }
            fromSideboard = any;
        }
        return fromSideboard;
    }

    @Override
    public Simulation determinize(SplittableRandom rng) {
        return determinize(rng, rng);
    }

    /** {@link #determinize(SplittableRandom)} with the play's randomness drawn from {@code playRng}. */
    private Simulation determinize(SplittableRandom rng, SplittableRandom playRng) {
        long t0 = magicdosa.agent.Timing.start(); // measurement only
        long tc = SimCost.ON ? System.nanoTime() : 0;
        Game source = anchor == null ? shadow : anchor.game();
        List<?> wl = waitingList(source);
        List<Object> w0 = wl == null ? List.of() : new ArrayList<>(wl);
        GameCopier copier = new GameCopier(source).withStack(true).withSideboards(fromSideboard());
        Game copy = copier.makeCopy();
        if (wl != null && !w0.equals(wl)) {
            List<Object> added = new ArrayList<>(wl);
            added.removeAll(w0);
            List<Object> removed = new ArrayList<>(w0);
            removed.removeAll(wl);
            count("problem: copying changed the " + (anchor == null ? "shadow's" : "anchor's") + " waiting triggers: added "
                + waitingModes(added) + " removed " + waitingModes(removed));
        }
        copy.AI_TIMEOUT = 600; // Forge AI's wall-clock limit as a safeguard only (as in the shadow), never a budget
        PhaseState.copy(source, copy, copier);
        if (copy.getStack().size() != source.getStack().size()) {
            throw new IllegalStateException("stack not copied: " + copy.getStack().size() + " of " + source.getStack().size());
        }
        if (root.getType() == DecisionType.DECISION_TYPE_DECLARE_ATTACKERS
                || root.getType() == DecisionType.DECISION_TYPE_DECLARE_BLOCKERS) {
            PhaseState.rewindToDeclaration(copy);
        } else if (cleanupDiscard(root)) {
            PhaseState.rewindToCleanup(copy);
        }
        long td = SimCost.ON ? System.nanoTime() : 0;
        deal(source, copier, rng);
        if (SimCost.ON) {
            long now = System.nanoTime();
            SimCost.sim(td - tc, now - td); // measurement only
        }
        magicdosa.agent.Timing.add("search.copy", t0);
        return chooser -> {
            long t1 = magicdosa.agent.Timing.start();
            long ts = SimCost.ON ? System.nanoTime() : 0;
            int p0 = waiting(source);
            try {
                return play(copy, chooser, playRng, null);
            } finally {
                if (SimCost.ON) {
                    SimCost.simEnd(System.nanoTime() - ts, lastSetupNs);
                }
                if (waiting(source) != p0) {
                    count("problem: a simulation changed the source's waiting triggers");
                }
                magicdosa.agent.Timing.addHistogram("search.simulation", t1);
            }
        };
    }

    /**
     * Deals anew, among themselves, the cards the root seat cannot see: the other seat's hand and library together,
     * the root seat's library. The copy holds the shadow's sample; a permutation of the unseen cards is a fresh uniform
     * sample of the same 60 (game 1; the 60 of games 2 and 3 stays the shadow's sample).
     */
    private void deal(Game source, GameCopier copier, SplittableRandom rng) {
        Player viewer = source.getRegisteredPlayers().get(rootSeat);
        for (Player po : source.getRegisteredPlayers()) {
            Player pc = (Player) copier.find(po);
            int seat = source.getRegisteredPlayers().indexOf(po);
            Map<Integer, Integer> libraryAt = seenLibraryPositions.getOrDefault(seat, Map.of());
            List<ZoneType> zones = po == viewer ? List.of(ZoneType.Library) : List.of(ZoneType.Hand, ZoneType.Library);
            Map<ZoneType, List<Card>> lists = new EnumMap<>(ZoneType.class);
            List<ZoneType> slotZone = new ArrayList<>();
            List<Integer> slotIndex = new ArrayList<>();
            List<Card> pool = new ArrayList<>();
            for (ZoneType z : zones) {
                List<Card> orig = new ArrayList<>(po.getCardsIn(z));
                List<Card> copied = new ArrayList<>(pc.getCardsIn(z));
                if (orig.size() != copied.size()) {
                    throw new IllegalStateException("copy of " + z + " has " + copied.size() + " cards, the shadow " + orig.size());
                }
                lists.put(z, copied);
                for (int i = 0; i < orig.size(); i++) {
                    Card o = orig.get(i);
                    boolean placedByShadow = libraryAt.containsKey(o.getId());
                    boolean seenHere = seenNow.contains(o.getId()) || o.getView().canBeShownTo(viewer.getView());
                    if (placedByShadow || !seenHere) {
                        // dealt: either to where the shadow has it now (a card seen in a library: the scry's), or at random
                        slotZone.add(z);
                        slotIndex.add(i);
                        pool.add(copied.get(i));
                    }
                }
            }
            // games 2 and 3: a card the record has shown since the anchor that the anchor still holds in the sideboard
            // (the shadow's sampled 60 did not have it; the reveal brought it in for a sampled card, which went to the
            // sideboard) takes that sampled card's place in the copy too, so the deal can put it where the record had
            // it (mxs-7-g2: the other seat's surveil put an Expressive Iteration into its graveyard that no copy had)
            if (anchor != null && po != viewer) {
                Player now = shadow.getRegisteredPlayers().get(seat);
                List<Card> side = new ArrayList<>(pc.getCardsIn(ZoneType.Sideboard));
                boolean traded = false;
                for (int i = 0; i < side.size(); i++) {
                    Card in = side.get(i);
                    Card inNow = shadow.findById(in.getId());
                    // or one the root seat sees in that hand now (a discard spell's reveal: c3-4-2-g2, a sided-in Meltdown
                    // Thoughtseize showed was in the sideboard of every copy)
                    boolean wanted = libraryAt.containsKey(in.getId()) || playedSinceAnchor.contains(in.getId())
                        || fetchedSinceAnchor.contains(in.getId())
                        || seenInHandNow.getOrDefault(seat, Set.of()).contains(in.getId());
                    if (!wanted || inNow == null || inNow.isInZone(ZoneType.Sideboard)) {
                        continue;
                    }
                    for (int k = 0; k < pool.size(); k++) {
                        Card out = pool.get(k);
                        boolean outNow = false;
                        for (Card x : now.getCardsIn(ZoneType.Sideboard)) {
                            outNow |= x.getId() == out.getId();
                        }
                        if (outNow) {
                            pool.set(k, in);
                            side.set(i, out);
                            traded = true;
                            count("deal: a card shown since the anchor taken from the copy's sideboard");
                            break;
                        }
                    }
                }
                if (traded) {
                    pc.getZone(ZoneType.Sideboard).setCards(side);
                }
            }
            // a card the root seat sees in this hand now that the copy holds in its library (the anchor is older than the
            // reveal: the shadow's sample then put it there) goes to a dealt hand slot, and its library place is dealt
            // instead (2026-12-02 root-observation check: a discard spell's choice showed other cards in every copy)
            Set<Integer> toHand = seenInHandNow.getOrDefault(seat, Set.of());
            if (lists.containsKey(ZoneType.Hand) && !toHand.isEmpty()) {
                List<Card> lib = lists.get(ZoneType.Library);
                List<Card> hand = lists.get(ZoneType.Hand);
                for (int iy = 0; iy < lib.size(); iy++) {
                    Card y = lib.get(iy);
                    if (!toHand.contains(y.getId()) || pool.contains(y)) {
                        continue;
                    }
                    int k = slotZone.indexOf(ZoneType.Hand);
                    if (k < 0) {
                        count("problem: a card seen in a hand now has no hand slot to go to");
                        break;
                    }
                    hand.set(slotIndex.get(k), y);
                    slotZone.set(k, ZoneType.Library);
                    slotIndex.set(k, iy);
                    count("deal: a card seen in a hand now taken from the copy's library");
                }
            }
            // a card the other seat played since the anchor that the deal would put anywhere: into a dealt hand slot; so
            // does a card seen in the hand now that the deal holds (taken from the copy's sideboard above), unless the
            // record places it in the library (drawn since the anchor)
            if (lists.containsKey(ZoneType.Hand)) {
                for (Card y : new ArrayList<>(pool)) {
                    if (!playedSinceAnchor.contains(y.getId()) && !(toHand.contains(y.getId()) && !libraryAt.containsKey(y.getId()))) {
                        continue;
                    }
                    int k = slotZone.indexOf(ZoneType.Hand);
                    if (k < 0) {
                        count("problem: a card played since the anchor has no hand slot to go to");
                        break;
                    }
                    lists.get(ZoneType.Hand).set(slotIndex.get(k), y);
                    pool.remove(y);
                    slotZone.remove(k);
                    slotIndex.remove(k);
                }
            }
            // a card the other seat took out of its library since the anchor (seen now): into a dealt library slot at
            // random, away from the places of the cards the root seat sees in that library
            if (lists.containsKey(ZoneType.Hand)) {
                for (Card y : new ArrayList<>(pool)) {
                    if (!fetchedSinceAnchor.contains(y.getId()) || libraryAt.containsKey(y.getId())) {
                        continue; // a card with a known place (one milled from the top) goes there below
                    }
                    List<Integer> free = new ArrayList<>();
                    for (int k = 0; k < slotZone.size(); k++) {
                        if (slotZone.get(k) == ZoneType.Library && !libraryAt.containsValue(slotIndex.get(k))) {
                            free.add(k);
                        }
                    }
                    if (free.isEmpty()) {
                        count("problem: a card taken from a library since the anchor has no library slot to go to");
                        break;
                    }
                    int k = free.get(rng.nextInt(free.size()));
                    lists.get(ZoneType.Library).set(slotIndex.get(k), y);
                    pool.remove(y);
                    slotZone.remove(k);
                    slotIndex.remove(k);
                    count("deal: a card taken from the other seat's library since the anchor kept in its library");
                }
            }
            // cards seen in a library now go where the shadow has them now (an anchor is older: the shadow put the cards a
            // scry shows on top when they were shown), the rest of the slots are dealt at random
            List<Card> library = lists.get(ZoneType.Library);
            Map<Integer, Card> fixedAt = new java.util.TreeMap<>();
            for (Card c : pool) {
                Integer at = libraryAt.get(c.getId());
                if (at != null && at < library.size() && !fixedAt.containsKey(at)) {
                    fixedAt.put(at, c);
                }
            }
            pool.removeAll(fixedAt.values());
            List<ZoneType> freeZone = new ArrayList<>();
            List<Integer> freeIndex = new ArrayList<>();
            for (int k = 0; k < slotZone.size(); k++) {
                boolean taken = slotZone.get(k) == ZoneType.Library && fixedAt.containsKey(slotIndex.get(k));
                if (!taken) {
                    freeZone.add(slotZone.get(k));
                    freeIndex.add(slotIndex.get(k));
                }
            }
            fixedAt.forEach(library::set);
            // a fixed position that was not a dealt slot (a seen card was there already) leaves one more card than slots
            while (pool.size() > freeZone.size()) {
                pool.remove(pool.size() - 1);
            }
            for (int i = pool.size() - 1; i > 0; i--) {
                int j = rng.nextInt(i + 1);
                Card t = pool.get(i);
                pool.set(i, pool.get(j));
                pool.set(j, t);
            }
            for (int k = 0; k < pool.size(); k++) {
                lists.get(freeZone.get(k)).set(freeIndex.get(k), pool.get(k));
            }
            for (ZoneType z : zones) {
                pc.getZone(z).setCards(lists.get(z));
            }
        }
    }

    /**
     * A library shuffle in the copy while the anchor's answers are replayed (a fetch land's search between the anchor and
     * the root): the shuffle undoes where {@link #deal} put the cards the root seat sees at the root, so a scry root after
     * it looked at other cards and every simulation missed the root. After such a shuffle, the cards that leave the
     * library before the root and that the root seat knows now go on top (in the shuffled order), and the cards it sees in
     * the library at the root go where the shadow has them, as many places lower; the rest keep the shuffled order.
     * <p>
     * {@code taken}: the cards the record takes or looks at from the top after this shuffle, in that order ({@link
     * Anchor#afterShuffles}), or null. With it, those the root seat knows now go on top in the record's order (lh-15-g1
     * decision 150: in the shuffled order Lava Dart could be on top where the record's surveil put Bloodstained Mire
     * into the graveyard, and Lava Dart's flashback asked a priority the game never had); the cards it sees at the root
     * outside that block sit as many places lower as the block has cards that left the library. A card the root seat
     * does not know (never seen, or an opponent's hidden card) is never placed: it keeps the shuffled order.
     */
    List<Card> arrangeShuffled(int seat, List<Card> shuffled) {
        return arrangeShuffled(seat, shuffled, null);
    }

    List<Card> arrangeShuffled(int seat, List<Card> shuffled, List<Integer> taken) {
        return arrange(shuffled, Card::getId, seenAtRoot.getOrDefault(seat, Map.of()),
            knownLeft.getOrDefault(seat, Set.of()), SHUFFLE_ORDER ? taken : null);
    }

    /**
     * Whether the cards of the root seat's own anchor block ({@link Anchor#tops}: taken or looked at from the top) that
     * the seat itself saw ({@link Anchor#ownSeen}) and that are in its library at the root, unseen there, go back to their
     * places in the block (default on, 12-13; seen by the seat itself, 12-14). Off ({@code
     * magicdosa.search.ownLooksOnTop=false}): dealt at random, as before.
     */
    public static volatile boolean OWN_LOOKS_ON_TOP = !"false".equals(System.getProperty("magicdosa.search.ownLooksOnTop"));

    /**
     * Whether a shuffle before the root puts the known cards taken after it on top in the record's order ({@link
     * Anchor#afterShuffles}; default on). Off (property {@code magicdosa.search.shuffleOrder=false}): in the shuffled
     * order, as before (12-13).
     */
    public static volatile boolean SHUFFLE_ORDER = !"false".equals(System.getProperty("magicdosa.search.shuffleOrder"));

    /**
     * {@link #arrangeShuffled} on card numbers ({@code id}): {@code atRoot} the positions at the root of the library
     * cards the root seat sees there, {@code left} the cards it knows that left the library before the root, {@code
     * taken} the record's order after the shuffle or null. Only cards in {@code atRoot} or {@code left} are placed.
     */
    static <T> List<T> arrange(List<T> shuffled, java.util.function.ToIntFunction<T> id, Map<Integer, Integer> atRoot,
                               Set<Integer> left, List<Integer> taken) {
        if (atRoot.isEmpty() && left.isEmpty()) {
            return shuffled;
        }
        List<T> top = new ArrayList<>();
        int gone = 0; // cards of the top block not in the library at the root
        if (taken != null) {
            Map<Integer, T> byId = new HashMap<>();
            for (T c : shuffled) {
                byId.put(id.applyAsInt(c), c);
            }
            for (int n : taken) {
                T c = byId.get(n);
                // the root seat's knowledge only: a card it never saw keeps the shuffled order
                if (c != null && !top.contains(c) && (left.contains(n) || atRoot.containsKey(n))) {
                    top.add(c);
                    if (!atRoot.containsKey(n)) {
                        gone++;
                    }
                }
            }
        } else {
            for (T c : shuffled) {
                if (left.contains(id.applyAsInt(c))) {
                    top.add(c);
                }
            }
            gone = top.size();
        }
        Map<Integer, T> fixedAt = new TreeMap<>();
        for (int i = 0; i < top.size(); i++) {
            fixedAt.put(i, top.get(i));
        }
        for (T c : shuffled) {
            Integer at = atRoot.get(id.applyAsInt(c));
            if (at != null && !top.contains(c) && at + gone < shuffled.size() && !fixedAt.containsKey(at + gone)) {
                fixedAt.put(at + gone, c);
            }
        }
        List<T> rest = new ArrayList<>(shuffled);
        rest.removeAll(fixedAt.values());
        List<T> out = new ArrayList<>(shuffled.size());
        java.util.Iterator<T> it = rest.iterator();
        for (int i = 0; i < shuffled.size(); i++) {
            T f = fixedAt.get(i);
            out.add(f != null ? f : it.next());
        }
        return out;
    }

    private Set<Integer> tappedAtRoot;

    /** Forge card numbers of the objects the real request shows tapped (the shadow's cards under their entity IDs). */
    private Set<Integer> tappedAtRoot() {
        if (tappedAtRoot == null) {
            Set<Integer> out = new java.util.HashSet<>();
            for (magicdosa.protocol.v1.GameObject o : root.getObservation().getObjectsList()) {
                Card c = o.getTapped() ? shadowSession.cardOf(o.getId()) : null;
                if (c != null) {
                    out.add(c.getId());
                }
            }
            tappedAtRoot = out;
        }
        return tappedAtRoot;
    }

    /** The copy's decision layer; before the root of an anchored search, its library shuffles keep what the root sees. */
    private AgentPlayerController controller(Game copy, Player p, ForgeGameSession s, Client client) {
        if (anchor == null && !LazyHand.ON) {
            return new AgentPlayerController(copy, p, p.getLobbyPlayer(), s);
        }
        int seat = copy.getRegisteredPlayers().indexOf(p);
        return new AgentPlayerController(copy, p, p.getLobbyPlayer(), s) {
            /** This seat's library shuffles before the root so far (the k-th is the record's k-th since the anchor). */
            private int shuffles;

            @Override
            public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                if (LazyHand.ON && seat != rootSeat) {
                    client.collapseHand(this, p); // lazy hand: decide what the other seat could use now (prototype)
                }
                return super.chooseSpellAbilityToPlay();
            }

            @Override
            protected boolean askWhenOnlyPass() {
                // lazy hand: "holds no answer" and "holds one but passes" are one node of the other seat
                return LazyHand.ON && seat != rootSeat && client.lazyInTree();
            }

            @Override
            protected Card sourceInKind(List<Card> kind) {
                if (anchor == null) {
                    return super.sourceInKind(kind);
                }
                int want = client.tappedAsRecorded;
                client.tappedAsRecorded = -1;
                if (client.askedRoot) {
                    return null;
                }
                if (want >= 0) {
                    for (Card c : kind) {
                        if (c.getId() == want) {
                            if (seat == rootSeat) {
                                client.ownSourceSpent(c);
                            }
                            return c;
                        }
                    }
                    count("replay: the recorded source is not in the copy's kind");
                }
                // a step neither game asks (one option) of a recorded action: the source its payment names (mod-0-g3
                // decision 119: the land tapped for one spell and sacrificed for the next, which the root no longer
                // shows tapped); the root seat's own payments the same way
                Card paid = seat == rootSeat ? client.ownRecordedSource(kind) : client.recordedSource(kind);
                if (paid != null) {
                    return paid;
                }
                // a step the real game did not ask (one option): a card of the kind the root shows tapped
                for (Card c : kind) {
                    if (!c.isTapped() && tappedAtRoot().contains(c.getId())) {
                        return c;
                    }
                }
                return null;
            }

            @Override
            public forge.game.card.CardCollectionView cheatShuffle(forge.game.card.CardCollectionView list) {
                forge.game.card.CardCollectionView shuffled = super.cheatShuffle(list);
                if (anchor == null || client.askedRoot) {
                    return shuffled;
                }
                count("replay: library shuffled before the root");
                List<List<Integer>> after = anchor.afterShuffles().getOrDefault(seat, List.of());
                List<Integer> taken = shuffles < after.size() ? after.get(shuffles) : null;
                shuffles++;
                return new forge.game.card.CardCollection(arrangeShuffled(seat, new ArrayList<>(shuffled), taken));
            }
        };
    }

    /** Measurement only ({@link SimCost}): the last simulation's set-up time before its first engine step. */
    private long lastSetupNs;

    private double play(Game copy, Chooser chooser, SplittableRandom rng, Snapshot from) {
        long playStart = SimCost.ON ? System.nanoTime() : 0;
        Client client = new Client(chooser, rng.split());
        ForgeGameSession s = new ForgeGameSession(copy, matchId, gameNumber, decks, gamesWon.clone(), Set.of(0, 1), client,
            keys, LogSink.DISCARD, Mode.MODE_TRAINING, copySessionSeed(rng.nextLong()));
        client.session = s;
        client.copyGame = copy;
        // a copy answers as the shadow's record does (an older record never asked payUnlessCost), so the steps from the
        // anchor to the root replay as recorded
        if (shadowSession != null) {
            s.recordProtocol(shadowSession.recordProtocol());
        }
        s.attachToCopy();
        // the copy's seats know what they know in the shadow (2026-11-29 audit B1): the network values copy requests
        // with the observation the real game would give
        if (from != null) {
            s.inheritIdOrder(from.session()); // objects named in the order the kept simulation named them
        }
        if (INHERIT_KNOWLEDGE) {
            // a resumed simulation (prototype, IsMcts.SNAPSHOTS): what the seats knew in the simulation that kept the copy
            s.inheritKnowledge(from == null ? shadowSession : from.session());
        }
        // protocol 49: leaves see the root's match clock (the shadow's context holds its turn start's)
        if (root.getObservation().getMatch().hasClock()) {
            s.fixMatchClock(root.getObservation().getMatch().getClock());
        }
        for (Player p : copy.getRegisteredPlayers()) {
            p.dangerouslySetController(controller(copy, p, s, client));
        }
        java.util.Random saved = ForgeRandom.current();
        ForgeRandom.seed(rng.nextLong());
        if (from != null) {
            ForgeRandom.restore(from.random()); // prototype (IsMcts.SNAPSHOTS): the kept simulation's draws go on
        }
        if (SimCost.ON) {
            lastSetupNs = System.nanoTime() - playStart;
            SimCost.resetPending();
            client.phaseMark = System.nanoTime();
        }
        try {
            PhaseHandler ph = copy.getPhaseHandler();
            Player me = copy.getRegisteredPlayers().get(rootSeat);
            int rootTurn = from == null ? ph.getTurn() : from.loopRootTurn();
            client.loopRootTurn = rootTurn;
            if (from != null) {
                from.restore(client); // prototype (IsMcts.SNAPSHOTS): the walk goes on below the root
            }
            int steps = 0;
            boolean plain = false;
            boolean opponentTurnBegan = false;
            while (!copy.isGameOver() && client.leafValue == null) {
                if (!plain && !playout() && !client.combatPlayout && !client.turnPlayout
                        && rollout == magicdosa.protocol.v1.RolloutPolicy.ROLLOUT_POLICY_PLAIN_FORGE_AI && chooser.outOfTree()) {
                    // the rollout from here on is Forge's own play (between loop steps: no controller call is under way)
                    plain = true;
                    s.stopListening();
                    for (Player p : copy.getRegisteredPlayers()) {
                        p.dangerouslySetController(new forge.ai.PlayerControllerAi(copy, p, p.getLobbyPlayer()));
                    }
                }
                try {
                    ph.mainLoopStep();
                } catch (LeafReached e) {
                    break;
                }
                if (client.leafValue != null) {
                    break; // Forge's own code caught the exception
                }
                if (playout()) {
                    opponentTurnBegan |= ph.getTurn() > rootTurn && ph.getPlayerTurn() != me;
                    if (opponentTurnBegan && ph.getPlayerTurn() == me && !client.valueNext) {
                        client.valueNext = true; // the boundary: the network values the next request
                        count("playout boundary");
                    }
                } else if (client.turnPlayout && horizon == magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NONE
                        && ph.getTurn() > client.rootTurnAt) {
                    // no horizon cuts the walk: the turn playout still ends at the turn boundary, valued as a horizon is
                    client.leafValue = boundaryValue(s, copy);
                    count("turn playout: boundary value without a horizon");
                    break;
                } else if (horizon != magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NONE && ph.getTurn() > rootTurn
                        && (horizon == magicdosa.protocol.v1.SearchHorizon.SEARCH_HORIZON_NEXT_TURN || ph.getPlayerTurn() == me)) {
                    if (leafNetwork == null) {
                        count("horizon");
                        break; // the start of the root seat's next turn (3단계 기획 쟁점 4)
                    }
                    if (!client.valueNext && BOUNDARY != Boundary.FIRST_REQUEST) {
                        double vb = boundaryValue(s, copy);
                        if (BOUNDARY == Boundary.ON) {
                            client.leafValue = vb;
                            count("horizon: boundary value");
                            break;
                        }
                        client.boundaryValue = vb; // measure: compared with the first request's value below
                    }
                    if (!client.valueNext) {
                        // 2026-11-28 user decision (one evaluator for every leaf): with a leaf network the horizon is
                        // valued by it too, at the first request asked there, never by Forge's score
                        client.valueNext = true;
                        count("horizon: network");
                    }
                }
                if (++steps > MAX_LOOP_STEPS) {
                    throw new IllegalStateException("no horizon after " + MAX_LOOP_STEPS + " loop steps");
                }
            }
            if (SimCost.ON) {
                SimCost.request("after the last request", "-", System.nanoTime() - client.phaseMark, 0);
            }
            if (client.askedRoot) {
                SearchDepth.add(client.treeSteps, ph.getTurn() - client.rootTurnAt); // measurement only
            }
            if (DEPTH_STATS && client.askedRoot) {
                String end = client.leafValue != null ? (client.valueNext ? (playout() ? "playout" : "horizon network") : "network")
                    : copy.isGameOver() ? "game over" : "horizon";
                int steps0 = PhaseType.values().length;
                int phase = ph.getPhase() == null ? 0 : ph.getPhase().ordinal();
                count(String.format("depth %s: decisions %03d", end, client.treeSteps));
                count(String.format("depth %s: requests %03d", end, client.requests));
                count(String.format("depth %s: phase steps %03d", end,
                    (ph.getTurn() - client.rootTurnAt) * steps0 + phase - client.rootPhaseAt));
                count(String.format("depth %s: turns %d", end, ph.getTurn() - client.rootTurnAt));
            }
            if (!client.askedRoot) {
                count("no root: " + root.getType().name().replace("DECISION_TYPE_", "") + " at "
                    + root.getObservation().getGame().getStep() + (copy.isGameOver() ? " (game over)" : " (horizon)")
                    + (root.getObservation().getStackCount() > 0 ? " stack" : ""));
                return 0.5; // the walk reports it: the root decision was never asked
            }
            if (client.combatPlayout) {
                count("combat leaf: " + (client.leafValue != null ? "valued after combat" : copy.isGameOver() ? "game over"
                    : "horizon"));
                COMBAT_PLAYOUT_STEPS.add(client.combatRequests);
            }
            if (client.turnPlayout) {
                count("turn playout: " + (copy.isGameOver() ? "game over" : client.valueNext ? "cut, valued at a request"
                    : "valued at the turn boundary"));
                TURN_PLAYOUTS.increment();
                TURN_PLAYOUT_STEPS.add(client.turnPlayoutRequests);
            }
            if (client.leafValue != null) {
                count("leaf: network");
                if (client.boundaryValue != null) {
                    BOUNDARY_DIFF.add(Math.abs(client.boundaryValue - client.leafValue));
                    BOUNDARY_N.increment();
                }
                return client.leafValue;
            }
            long tv = magicdosa.agent.Timing.start();
            double v = value(copy, me);
            magicdosa.agent.Timing.add("search.leafValue", tv);
            return v;
        } finally {
            ForgeRandom.restore(saved);
        }
    }

    /**
     * Forge's score of a board without the combat simulation: {@code GameStateEvaluator} has no public method for it
     * (docs/upstream-candidates.md 18), so its private one is called; a Forge without it fails here, at class load.
     */
    private static final java.lang.reflect.Method SCORE_IMPL;

    static {
        try {
            SCORE_IMPL = GameStateEvaluator.class.getDeclaredMethod("getScoreForGameStateImpl", Game.class, Player.class);
            SCORE_IMPL.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Forge's score of the board as it stands, without its combat simulation ({@code forge-static}). */
    private static double staticScore(GameStateEvaluator ev, Game copy, Player p) {
        if (!p.isInGame()) {
            return ev.getScoreForGameState(copy, p).value; // the terminal score
        }
        try {
            return ((GameStateEvaluator.Score) SCORE_IMPL.invoke(ev, copy, p)).value;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 1 a win, 0 a loss, 0.5 a draw; else the logistic of the score difference of Forge's state evaluator. */
    private double value(Game copy, Player me) {
        if (copy.isGameOver()) {
            count("game over");
            GameOutcome o = copy.getOutcome();
            double result = o == null || o.isDraw() || o.getWinningLobbyPlayer() == null ? 0.5
                : o.getWinningLobbyPlayer() == me.getLobbyPlayer() ? 1 : 0;
            if (MatchValue.ON) {
                int[] s = rootScore(); // me is the root seat
                return MatchValue.afterGame(s[0], s[1], result);
            }
            return result;
        }
        if (MatchValue.ON) {
            throw new IllegalStateException("leafValue=match values leaves by the network only, never Forge's score");
        }
        Player opp = me.getWeakestOpponent();
        GameStateEvaluator ev = new GameStateEvaluator();
        boolean staticScore = leafEvaluation == magicdosa.protocol.v1.LeafEvaluation.LEAF_EVALUATION_FORGE_STATIC;
        double mine = staticScore ? staticScore(ev, copy, me) : ev.getScoreForGameState(copy, me).value;
        double theirs = staticScore ? staticScore(ev, copy, opp) : ev.getScoreForGameState(copy, opp).value;
        if (GameStateEvaluator.isWinning((int) mine)) {
            return 1;
        }
        if (GameStateEvaluator.isWinning((int) theirs)) {
            return 0;
        }
        return 1 / (1 + Math.exp(-(mine - theirs) / EVAL_SCALE));
    }

    /**
     * The copy's decision client: the tree-lookup controller. A request becomes one tree decision per step (the step's
     * remaining candidates plus "done" where the selection may stop); {@link Chooser#ROLLOUT} hands the request to
     * Forge AI (a delegation in the copy), or, in the middle of a multi-select, finishes it at random.
     */
    private final class Client implements DelegatingClient {
        /** Rollout answers that mapped to no candidate printed so far (search debug), over the JVM. */
        private static int unmappedPrinted;
        private final Chooser chooser;
        private final SplittableRandom rng;
        ForgeGameSession session;
        boolean askedRoot;
        private boolean delegate;
        /** The network's value of the leaf, for the root seat; set when the simulation stops there. */
        Double leafValue;
        /** Diagnosis: the tree actions this simulation took. */
        final List<String> path = new ArrayList<>();
        /** {@link LazyHand}: how many leading entries of {@link #path} are the root decision's own steps (the arm). */
        int rootPathSteps;
        /** {@link #LEAF_PLAYOUT}: the boundary is passed, the network values the next request with candidates. */
        boolean valueNext;
        /** {@link #BOUNDARY} measure: the boundary value of this simulation's horizon, for the root seat. */
        Double boundaryValue;
        /** {@link #combatLeafSetting}: the walk left the tree inside combat; the fast policy plays until combat damage is over. */
        boolean combatPlayout;
        /** Requests the combat playout answered (measurement). */
        int combatRequests;
        /** {@link #TURN_PLAYOUT}: the walk left the tree inside the root seat's turn; the policy head plays to the boundary. */
        boolean turnPlayout;
        /** Requests the turn playout answered ({@link #TURN_PLAYOUT_MAX_REQUESTS}, measurement). */
        int turnPlayoutRequests;
        /** {@link #DEPTH_STATS}: tree steps chosen, requests after the root, and the copy's turn and phase at the root. */
        int treeSteps;
        int requests;
        int rootTurnAt;
        int rootPhaseAt;
        /** Prototype ({@link IsMcts#SNAPSHOTS}): the play loop's root turn; the requests traced so far (measurement). */
        int loopRootTurn;
        final List<Object[]> traceLog = new ArrayList<>();
        Game copyGame;
        /** {@link LazyHand}: the other seat's hand ledger of this simulation. */
        final LazyHand.Ledger ledger = new LazyHand.Ledger();
        /** Measurement only ({@link #HAND_LOG}): this simulation's id in the log, and whether its tree exit was logged. */
        final long handLogSim = HAND_LOG == null ? 0 : HAND_LOG_SIMS.incrementAndGet();
        boolean handLogExit;

        Client(Chooser chooser, SplittableRandom rng) {
            this.chooser = chooser;
            this.rng = rng;
        }

        /** {@link LazyHand}: the walk is inside the tree after the root (where the other seat's hand stays lazy). */
        boolean lazyInTree() {
            // only with the canonical node keys and tree reuse off: the other modes key the other seat's node by its own
            // request and never check what a request reads (review 12-13, finding 6)
            return askedRoot && !chooser.outOfTree() && !turnPlayout && !combatPlayout && leafValue == null
                && !playout() && reuse == TreeReuse.Mode.OFF && NODE_KEY_CANONICAL;
        }

        /** Whether the root seat cannot see {@code c} (in this copy, or at the root). */
        boolean hiddenFromRoot(Card c) {
            return !seenNow.contains(c.getId()) && !session.knowsNow(rootSeat, c);
        }

        /** The other seat's hand and library objects of {@code r} the root seat does not know (lazy hand's public key). */
        Set<Long> hiddenObjects(DecisionRequest r) {
            Set<Long> out = new java.util.HashSet<>();
            for (magicdosa.protocol.v1.GameObject g : r.getObservation().getObjectsList()) {
                if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_HAND || g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY) {
                    Card c = session.cardOf(g.getId());
                    if (c != null && c.getOwner() != copyGame.getRegisteredPlayers().get(rootSeat) && hiddenFromRoot(c)) {
                        out.add(g.getId());
                    }
                }
            }
            return out;
        }

        /**
         * {@link LazyHand}: a request of the other seat inside the tree whose candidates name one of its hidden hand cards
         * read the hand (a discard, a pitch, or a card the collapse did not decide): the whole hand is fixed.
         */
        private void fixIfRead(DecisionRequest r, Set<Long> hidden) {
            if (!LazyHand.COLLAPSE || ledger.fixed || hidden.isEmpty()) {
                return;
            }
            Set<Long> inHand = new java.util.HashSet<>();
            for (magicdosa.protocol.v1.GameObject g : r.getObservation().getObjectsList()) {
                if (g.getZone() == magicdosa.protocol.v1.Zone.ZONE_HAND && hidden.contains(g.getId())) {
                    Card c = session.cardOf(g.getId());
                    if (c == null || !ledger.decided.contains(c.getId())) {
                        inHand.add(g.getId()); // an undetermined slot: naming it reads it
                    }
                }
            }
            for (Candidate k : r.getCandidatesList()) {
                List<Long> ids = new ArrayList<>();
                CanonicalKey.ids(k, ids);
                for (long id : ids) {
                    if (inHand.contains(id)) {
                        if (LAZY_TRACE && r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
                            Card c = session.cardOf(id);
                            System.out.printf("lazy hand: undecided card offered: %s, candidate %s, phase %s, stack %d, excluded %s, collapses %d, fixed %b%n",
                                c == null ? "?" : c.getName(), com.google.protobuf.TextFormat.shortDebugString(k).replaceAll("\\s+", " ").substring(0, Math.min(160, k.toString().length())),
                                copyGame.getPhaseHandler().getPhase(), copyGame.getStack().size(), ledger.excluded, ledger.collapses, ledger.fixed);
                        }
                        ledger.fix();
                        count(r.getType() == DecisionType.DECISION_TYPE_PRIORITY
                            ? "problem: lazy hand: a priority candidate names a hand card the collapse did not decide"
                            : "lazy hand: fixed, a request names a hidden hand card " + r.getType().name().replace("DECISION_TYPE_", ""));
                        return;
                    }
                }
            }
        }

        /**
         * {@link LazyHand}: at a priority of the other seat inside the tree, the cards it could use now are decided with
         * exact probability, the rest of its hand stays undetermined (docs/search-lazy-hand.md, "The collapse").
         */
        void collapseHand(AgentPlayerController controller, Player p) {
            if (!LazyHand.COLLAPSE || ledger.fixed || !lazyInTree()) {
                return;
            }
            long t0 = magicdosa.agent.Timing.start();
            try {
                collapseHandNow(controller, p);
            } finally {
                magicdosa.agent.Timing.add("search.lazyHand", t0);
            }
        }

        private void collapseHandNow(AgentPlayerController controller, Player p) {
            int seat = copyGame.getRegisteredPlayers().indexOf(p);
            List<Card> hand = new ArrayList<>(p.getCardsIn(ZoneType.Hand));
            Set<Integer> handIds = new java.util.HashSet<>();
            for (Card c : hand) {
                handIds.add(c.getId());
            }
            if (ledger.handAtLastCollapse != null && !ledger.handAtLastCollapse.containsAll(handIds)) {
                // a card the hand gained since the last collapse (a draw) is uniform from the library as dealt, not
                // conditioned on the exclusions: it is decided as it is, the other slots stay undetermined
                for (Card c : hand) {
                    if (!ledger.handAtLastCollapse.contains(c.getId()) && ledger.decided.add(c.getId())) {
                        count("lazy hand: a card the hand gained is decided as dealt");
                    }
                }
            }
            List<Card> undetermined = new ArrayList<>();
            for (Card c : hand) {
                if (ledger.decided.contains(c.getId())) {
                    continue;
                }
                if (hiddenFromRoot(c)) {
                    undetermined.add(c);
                } else if (!seenNow.contains(c.getId())) {
                    ledger.fix(); // shown to the root seat since the root: something read the hand
                    count("lazy hand: fixed, a hand card shown to the root seat");
                    return;
                }
            }
            ledger.handAtLastCollapse = handIds;
            if (undetermined.isEmpty()) {
                count("lazy hand: nothing undetermined");
                return;
            }
            Map<Integer, Integer> placed = seenLibraryPositions.getOrDefault(seat, Map.of());
            List<Card> library = new ArrayList<>();
            for (Card c : p.getCardsIn(ZoneType.Library)) {
                if (hiddenFromRoot(c) && !session.knowsNow(seat, c) && !placed.containsKey(c.getId())
                        && !ledger.excluded.contains(c.getName())) {
                    library.add(c);
                }
            }
            // the names the seat could use now with some hand: one card of each name in hand for the query
            // up to two cards of each pool name for the query (undetermined slots first, then the library)
            Map<String, List<Card>> reps = new java.util.LinkedHashMap<>();
            for (Card c : undetermined) {
                List<Card> l = reps.computeIfAbsent(c.getName(), k -> new ArrayList<>());
                if (l.size() < 2) {
                    l.add(c);
                }
            }
            for (Card c : library) {
                List<Card> l = reps.computeIfAbsent(c.getName(), k -> new ArrayList<>());
                if (l.size() < 2) {
                    l.add(c);
                }
            }
            // the collapse point without the root arm: with common deals the arms' i-th simulations share the deal, and
            // the j-th visit of every arm to the corresponding point shares the stratum (common random numbers); S is
            // cached by the full path (its public state may differ between arms)
            String below = String.join("/", path.subList(rootPathSteps, path.size())) + "#" + ledger.collapses;
            String arm = String.join("/", path.subList(0, rootPathSteps));
            String point = arm + "/" + below;
            Map<String, Boolean> cached = collapseUsable.computeIfAbsent(point, k -> new java.util.concurrent.ConcurrentHashMap<>());
            if (!cached.keySet().containsAll(reps.keySet())) {
                List<Card> query = new ArrayList<>();
                reps.values().forEach(query::addAll);
                Set<String> found = usableNames(controller, p, query, undetermined);
                for (String n : reps.keySet()) {
                    cached.putIfAbsent(n, found.contains(n)); // the first answer per name stays: S is one set per point
                }
                count("lazy hand: usable-now query");
            }
            Set<String> usable = new java.util.HashSet<>();
            for (String n : reps.keySet()) {
                if (Boolean.TRUE.equals(cached.get(n))) {
                    usable.add(n);
                }
            }
            if (usable.isEmpty()) {
                count(ledger.excluded.isEmpty() ? "lazy hand: no usable card in the pool" : "lazy hand: nothing new to decide");
                if (LAZY_TRACE) {
                    System.out.printf("lazy hand: none usable at %s, stack %d, untapped lands %d, pool names %s%n",
                        copyGame.getPhaseHandler().getPhase(), copyGame.getStack().size(),
                        p.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.isLand() && !c.isTapped()).count(),
                        reps.keySet());
                }
                return;
            }
            long j = collapseVisits.computeIfAbsent(point, k -> new long[1])[0]++;
            double u = LazyHand.STRATIFY ? LazyHand.stratified(lazySalt, below, j) : rng.nextDouble();
            SplittableRandom pick = new SplittableRandom(LazyHand.ForgeSearchGameKeys.mix(lazySalt ^ (below.hashCode() * 31L + j)));
            LazyHand.Decision<Card> d = LazyHand.collapse(undetermined, library, c -> usable.contains(c.getName()), u, pick);
            if (HAND_LOG != null) {
                List<Card> pool = new ArrayList<>(undetermined);
                pool.addAll(library);
                synchronized (HAND_LOG) {
                    HAND_LOG.println(String.join("\t", "C", Integer.toHexString(System.identityHashCode(ForgeSearchGame.this)),
                        Long.toString(handLogSim), arm, below, Integer.toString(ledger.collapses), "",
                        Integer.toString(undetermined.size()), String.join("|", new java.util.TreeSet<>(ledger.excluded)),
                        names(pool), names(undetermined), names(d.hand()), String.join("|", new java.util.TreeSet<>(usable)),
                        Integer.toString(d.k()), Long.toString(j)));
                }
            }
            List<Card> leaving = new ArrayList<>(undetermined);
            leaving.removeAll(d.hand());
            List<Card> coming = new ArrayList<>(d.hand());
            coming.removeAll(undetermined);
            for (int i = 0; i < leaving.size(); i++) {
                if (!session.swapHiddenCards(leaving.get(i), coming.get(i))) {
                    count("problem: lazy hand swap refused");
                    ledger.fix();
                    return;
                }
            }
            Set<Integer> after = new java.util.HashSet<>();
            for (Card c : p.getCardsIn(ZoneType.Hand)) {
                after.add(c.getId());
            }
            ledger.handAtLastCollapse = after; // the cards the swaps put there
            ledger.collapses++;
            LAZY_COLLAPSES.increment();
            LAZY_P_NONE.add(d.pNone());
            count("lazy hand: collapse, usable cards held " + Math.min(d.k(), 3) + (d.k() >= 3 ? "+" : ""));
            if (!ledger.decided.isEmpty()) {
                count("lazy hand: collapse beside decided cards"); // the hand was partly decided before: still lazy
            }
            // what the priority's actions need is decided (12-13, the user's "fix only what the action needs"): the usable
            // cards held, so the counts of the usable names are known; the other slots stay undetermined, drawn from the
            // pool without those names (their exact conditional law). A held card whose use reads other hand cards (a
            // pitch, a discard or reveal cost) would read the undetermined slots: then the whole hand is decided.
            ledger.excluded.addAll(usable);
            boolean readsHand = false;
            for (Card c : d.hand()) {
                if (usable.contains(c.getName())) {
                    ledger.decided.add(c.getId());
                    readsHand |= costReadsHand(c);
                }
            }
            if (readsHand) {
                ledger.fix();
                count("lazy hand: fixed, a held usable card's cost reads the hand");
            }
            if (LAZY_TRACE) {
                System.out.printf("lazy hand: point %s j %d u %.3f pool %d special %d h %d k %d pNone %.3f usable %s%n",
                    point, j, u, undetermined.size() + library.size(), d.special(), undetermined.size(), d.k(), d.pNone(),
                    new java.util.TreeSet<>(usable));
            }
        }

        /** Measurement only ({@link #HAND_LOG}): the other seat's hidden hand and its pool at the tree exit. */
        private void logHandAtExit() {
            int seat = 1 - rootSeat;
            Player p = copyGame.getRegisteredPlayers().get(seat);
            List<Card> hidden = new ArrayList<>();
            for (Card c : p.getCardsIn(ZoneType.Hand)) {
                if (hiddenFromRoot(c)) {
                    hidden.add(c);
                }
            }
            Map<Integer, Integer> placed = seenLibraryPositions.getOrDefault(seat, Map.of());
            List<Card> pool = new ArrayList<>(hidden);
            for (Card c : p.getCardsIn(ZoneType.Library)) {
                if (hiddenFromRoot(c) && !session.knowsNow(seat, c) && !placed.containsKey(c.getId())) {
                    pool.add(c);
                }
            }
            synchronized (HAND_LOG) {
                HAND_LOG.println(String.join("\t", "X", Integer.toHexString(System.identityHashCode(ForgeSearchGame.this)),
                    Long.toString(handLogSim), String.join("/", path.subList(0, Math.min(rootPathSteps, path.size()))),
                    String.join("/", path.subList(Math.min(rootPathSteps, path.size()), path.size())),
                    Integer.toString(ledger.collapses), Boolean.toString(ledger.fixed), Integer.toString(hidden.size()),
                    String.join("|", new java.util.TreeSet<>(ledger.excluded)), names(pool), names(hidden),
                    names(hidden.stream().filter(c -> ledger.decided.contains(c.getId())).toList()), "", "", "",
                    Integer.toString(p.getCardsIn(ZoneType.Hand).size())));
            }
        }

        /**
         * Whether a way to use {@code c} reads other hand cards: a cost that discards, reveals or exiles cards from the hand
         * other than {@code c} itself (Force of Negation, Solitude's evoke, a discard as an additional cost), or puts hand
         * cards on the library. Conservative: an unknown cost part counts as reading.
         */
        private static boolean costReadsHand(Card c) {
            for (forge.game.spellability.SpellAbility sa : c.getAllSpellAbilities()) {
                if (costReadsHand(sa.getPayCosts(), c)) {
                    return true;
                }
            }
            for (forge.game.spellability.SpellAbility sa : c.getSpells()) {
                for (forge.game.spellability.SpellAbility alt : forge.game.GameActionUtil.getAlternativeCosts(sa, c.getController(), false)) {
                    if (costReadsHand(alt.getPayCosts(), c)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static boolean costReadsHand(forge.game.cost.Cost cost, Card self) {
            if (cost == null) {
                return false;
            }
            for (forge.game.cost.CostPart part : cost.getCostParts()) {
                if (part instanceof forge.game.cost.CostDiscard || part instanceof forge.game.cost.CostReveal
                        || part instanceof forge.game.cost.CostPutCardToLib) {
                    if (!selfOnly(part)) {
                        return true;
                    }
                } else if (part instanceof forge.game.cost.CostExile ex && ex.getFrom().contains(ZoneType.Hand) && !selfOnly(part)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean selfOnly(forge.game.cost.CostPart part) {
            return part.payCostFromSource();
        }

        /** A spell the seat may cast at instant speed, or an ability activated from the hand (cycling, channel, ninjutsu). */
        private static boolean instantSpeed(Card c, Player p) {
            for (forge.game.spellability.SpellAbility sa : c.getAllSpellAbilities()) {
                if (sa.isSpell() ? sa.withFlash(c, p)
                        : sa.getRestrictions() != null && sa.getRestrictions().getZone() == ZoneType.Hand) {
                    return true;
                }
            }
            return false;
        }

        /**
         * The names of the pool the seat could use at this priority with some hand ("덱 전체를 든 것으로 보고"). For the
         * query the hand list is, without events or ID changes, the hand's known and decided cards plus up to two cards
         * of each pool name ({@code reps}), whatever the undetermined slots hold now: the result depends on the pool's
         * names, not on this deal (review 12-13, finding 4; two copies so a card that pitches its own name is judged).
         * Everything is put back exactly.
         */
        private Set<String> usableNames(AgentPlayerController controller, Player p, List<Card> reps, List<Card> undetermined) {
            List<Card> checked = reps;
            if (!p.canCastSorcery()) {
                // outside the seat's own sorcery windows only cards with a way to be used at instant speed can be
                // usable: skip the query for the rest (a miss only weakens the strata, never the exactness)
                checked = new ArrayList<>();
                for (Card c : reps) {
                    if (instantSpeed(c, p)) {
                        checked.add(c);
                    }
                }
                if (checked.isEmpty()) {
                    return Set.of();
                }
            }
            forge.game.zone.Zone hz = p.getZone(ZoneType.Hand);
            Map<forge.game.zone.Zone, List<Card>> saved = new HashMap<>();
            Map<Card, forge.game.zone.Zone> from = new HashMap<>();
            saved.put(hz, new ArrayList<>(hz.getCards()));
            for (Card c : reps) {
                if (c.getZone() != hz) {
                    from.put(c, c.getZone());
                    saved.computeIfAbsent(c.getZone(), z -> new ArrayList<>(z.getCards()));
                }
            }
            Set<String> out = new java.util.HashSet<>();
            try {
                Set<Card> leaveOut = new java.util.HashSet<>(undetermined);
                reps.forEach(leaveOut::remove);
                forge.game.card.CardCollection handList = zoneList(hz);
                handList.removeAll(leaveOut);
                for (Map.Entry<Card, forge.game.zone.Zone> e : from.entrySet()) {
                    zoneList(e.getValue()).remove(e.getKey());
                    handList.add(e.getKey());
                    e.getKey().setZone(hz);
                }
                forge.game.card.CardCollection cards = new forge.game.card.CardCollection(checked);
                for (forge.game.spellability.SpellAbility sa : controller.playableNow(cards)) {
                    Card host = sa.getHostCard();
                    if (host != null && checked.contains(host)) {
                        out.add(host.getName());
                    }
                }
            } finally {
                for (Map.Entry<forge.game.zone.Zone, List<Card>> e : saved.entrySet()) {
                    forge.game.card.CardCollection list = zoneList(e.getKey());
                    list.clear();
                    list.addAll(e.getValue());
                }
                from.forEach(Card::setZone);
            }
            if (LAZY_TRACE) {
                System.out.printf("lazy hand: query at %s stack %d sorcery %b: checked %s -> usable %s; query hand %d%n",
                    copyGame.getPhaseHandler().getPhase(), copyGame.getStack().size(), p.canCastSorcery(),
                    checked.stream().map(Card::getName).sorted().toList(), out, reps.size());
            }
            return out;
        }

        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.newBuilder().setAccepted(true).build();
        }

        @Override
        public void send(AdapterMessage message) {
            // events, snapshots and the game end of a copy are not kept
            if (anchor != null && !askedRoot && message.hasEvent()) {
                // before the root, a priority the other seat had with nothing to do (its dealt hand has no action
                // there, so it is not asked) is still one of its recorded priorities: without this the record's
                // passes ran behind, and its next spell was cast a priority late or not at all (mxs-7-g2 decision 213:
                // a flashback Lava Dart missing at the root)
                magicdosa.protocol.v1.Event e = message.getEvent();
                if (e.hasPassPriority() && e.getEngineHandled() && e.getViewerSeat() == rootSeat
                        && e.getPassPriority().getSeat() != rootSeat && otherNext < anchor.others().size()) {
                    if (REPLAY_TRACE && replayTracePrinted++ < 40) { // diagnosis only
                        System.out.println("replay trace: other engine pass " + otherNext + "/" + anchor.others().size() + " next "
                            + anchor.others().get(otherNext).getBodyCase() + " seq " + anchor.others().get(otherNext).getSeq()
                            + " at " + copyGame.getPhaseHandler().getPhase() + " stack " + copyGame.getStack().size());
                    }
                    magicdosa.protocol.v1.Event missed = anchor.others().get(otherNext++);
                    if (!missed.hasPassPriority()) {
                        count("replay: the other seat had no action where the record has one");
                        if (Boolean.getBoolean("magicdosa.search.debug") && notRecordedPrinted++ < 12) { // diagnosis only
                            Player o = copyGame.getRegisteredPlayers().get((int) e.getPassPriority().getSeat());
                            System.out.println("search debug: the other seat had no action where the record has one: "
                                + com.google.protobuf.TextFormat.shortDebugString(missed) + " | at " + copyGame.getPhaseHandler().getPhase()
                                + " stack " + copyGame.getStack().size() + " pool " + o.getManaPool().totalMana()
                                + " | hand " + o.getCardsIn(ZoneType.Hand).stream().map(c -> c.getName() + "/" + c.getId()).toList()
                                + " | untapped " + o.getCardsIn(ZoneType.Battlefield).stream().filter(c -> !c.isTapped())
                                    .map(c -> c.getName() + "/" + c.getId()).toList());
                        }
                    }
                }
            }
        }

        @Override
        public boolean delegateLast() {
            return delegate;
        }

        private int replayed;
        private boolean rootChosen;

        /**
         * Before the root of an anchored search: the root seat's recorded answers in order (by candidate index: the
         * same decision layer asks the same request), the other seat passing. Null when the root is next.
         */
        private DecisionResponse replay(DecisionRequest r, DecisionResponse.Builder out) {
            if (r.getSeat() != rootSeat) {
                DecisionResponse other = replayOther(r, out);
                if (other != null) {
                    return other;
                }
                if (r.getType() != DecisionType.DECISION_TYPE_PRIORITY) {
                    // what its replayed action set off asks it (since 197acf0; sgen1-6-g1: ordering its own triggers,
                    // then a Dragon's Rage Channeler surveil) and the record does not answer: the policy head answers,
                    // as the other seat's requests before an unanchored root are answered (counted "before the root";
                    // the root observation check shows the effect on the root)
                    return null;
                }
                throw new IllegalStateException("replay: the other seat asked " + r.getType());
            }
            if (replayed >= anchor.replay().size()) {
                return null;
            }
            magicdosa.protocol.v1.DecisionRecord rec = anchor.replay().get(replayed++);
            if (rec.getRequest().getType() != r.getType() || rec.getRequest().getCandidatesCount() != r.getCandidatesCount()
                    || !rec.hasResponse()) {
                throw new IllegalStateException("replay differs at step " + replayed + ": recorded "
                    + rec.getRequest().getType() + "/" + rec.getRequest().getCandidatesCount() + ", asked " + r.getType()
                    + "/" + r.getCandidatesCount() + " (recorded decision " + rec.getRequest().getDecisionId() + ")");
            }
            List<Integer> chosen = sameCards(rec.getRequest(), rec.getResponse().getChosenList(), r);
            tappedAsRecorded = -1;
            if (r.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT && rec.getResponse().getChosenCount() == 1) {
                // a kind of mana source: the real game tapped its first card (entity ID order of the shadow), which
                // the copy's own IDs may order elsewhere in the kind (audit G8 (b): another land tapped at the root)
                Candidate c = rec.getRequest().getCandidates(rec.getResponse().getChosen(0));
                if (c.hasManaSource() && c.getManaSource().getSourceIdsCount() > 0) {
                    Card tapped = shadowSession.cardOf(c.getManaSource().getSourceIds(0));
                    tappedAsRecorded = tapped == null ? -1 : tapped.getId();
                }
            }
            return out.addAllChosen(chosen).build();
        }

        private int replayTracePrinted;

        /** Before the root: the next of the other seat's recorded actions ({@link Anchor#others}). */
        private int otherNext;
        /** The other seat's recorded cast or activation under way (its targets and payment answer its next requests). */
        private magicdosa.protocol.v1.Event otherAction;
        private int otherPayment;

        /**
         * Before the root, the other seat as the record shows it since the anchor (audit G8 (a)): at a priority decision
         * its next recorded action (a pass; a cast, activation or land play, matched by the card's Forge card number and
         * the spell or ability key), then that action's recorded targets, mana payment and the cards it paid as a cost
         * ({@code cost_ids}). Null: not answerable here.
         */
        private DecisionResponse replayOther(DecisionRequest r, DecisionResponse.Builder out) {
            List<magicdosa.protocol.v1.Event> others = anchor.others();
            switch (r.getType()) {
                case DECISION_TYPE_PRIORITY -> {
                    otherAction = null;
                    magicdosa.protocol.v1.Event next = otherNext < others.size() ? others.get(otherNext) : null;
                    if (REPLAY_TRACE && replayTracePrinted++ < 40) { // diagnosis only
                        System.out.println("replay trace: other priority " + otherNext + "/" + others.size() + " next "
                            + (next == null ? "none" : next.getBodyCase() + " seq " + next.getSeq()) + " at "
                            + copyGame.getPhaseHandler().getPhase() + " stack " + copyGame.getStack().size() + " | "
                            + r.getCandidatesList().stream().map(c -> c.getActionCase().name()).toList());
                    }
                    if (next != null && !next.hasPassPriority()) {
                        int j = sameAction(next, r);
                        if (j >= 0) {
                            otherNext++;
                            otherAction = next;
                            otherPayment = 0;
                            return out.addChosen(j).build();
                        }
                        count("replay: the other seat's recorded action is not among its candidates");
                        if (Boolean.getBoolean("magicdosa.search.debug") && notRecordedPrinted++ < 12) { // diagnosis only
                            System.out.println("search debug: the other seat's recorded action is not among its candidates: "
                                + com.google.protobuf.TextFormat.shortDebugString(next) + " | candidates "
                                + r.getCandidatesList().stream().map(c -> {
                                    long id = c.hasCastSpell() ? c.getCastSpell().getCardId()
                                        : c.hasActivateAbility() ? c.getActivateAbility().getSourceId()
                                        : c.hasPlayLand() ? c.getPlayLand().getCardId() : 0;
                                    Card k = id == 0 ? null : session.cardOf(id);
                                    return c.getActionCase() + (k == null ? "" : ":" + k.getName() + "/" + k.getId());
                                }).toList()
                                + " | recorded card " + shadowSession.cardNumberOfFormer(next.hasCastSpell() ? next.getCastSpell().getCardId()
                                    : next.hasActivateAbility() ? next.getActivateAbility().getSourceId() : next.getPlayLand().getCardId())
                                + " | hand " + copyGame.getRegisteredPlayers().get((int) r.getSeat()).getCardsIn(ZoneType.Hand).stream()
                                    .map(c -> c.getName() + "/" + c.getId()).toList());
                        }
                    }
                    if (next != null) {
                        otherNext++;
                    }
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        if (r.getCandidates(i).hasPass()) {
                            return out.addChosen(i).build();
                        }
                    }
                    return null;
                }
                case DECISION_TYPE_TARGET -> {
                    // a triggered ability's targets (its context names the ability; a cast's names the spell)
                    boolean ofAction = otherAction != null && (!r.getContext().hasAbility()
                        || otherAction.hasActivateAbility() && otherAction.getActivateAbility().getAbility().equals(r.getContext().getAbility()));
                    if (!ofAction) {
                        return recordedChoice(r, out);
                    }
                    List<magicdosa.protocol.v1.ObjectRef> targets = otherAction == null ? List.of()
                        : otherAction.hasCastSpell() ? otherAction.getCastSpell().getTargetsList()
                        : otherAction.getActivateAbility().getTargetsList();
                    List<Integer> chosen = new ArrayList<>();
                    for (magicdosa.protocol.v1.ObjectRef t : targets) {
                        for (int i = 0; i < r.getCandidatesCount(); i++) {
                            if (!chosen.contains(i) && r.getCandidates(i).hasTarget() && sameRef(t, r.getCandidates(i).getTarget())) {
                                chosen.add(i);
                                break;
                            }
                        }
                    }
                    if (chosen.isEmpty() || chosen.size() > r.getConstraints().getMax()) {
                        return recordedChoice(r, out);
                    }
                    return out.addAllChosen(chosen).build();
                }
                case DECISION_TYPE_MANA_PAYMENT -> {
                    List<magicdosa.protocol.v1.ManaPayment> pay = otherAction == null ? List.of()
                        : otherAction.hasCastSpell() ? otherAction.getCastSpell().getPaymentList()
                        : otherAction.getActivateAbility().getPaymentList();
                    while (otherPayment < pay.size()) {
                        magicdosa.protocol.v1.ManaPayment piece = pay.get(otherPayment++);
                        int j = samePayment(piece, r);
                        if (j >= 0) {
                            return out.addChosen(j).build();
                        }
                    }
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        if (r.getCandidates(i).getPayLife()) {
                            return out.addChosen(i).build(); // Phyrexian life (no mana piece recorded for it)
                        }
                    }
                    return null;
                }
                case DECISION_TYPE_CHOOSE_CARDS -> {
                    if (!session.askingMethod().startsWith("cost:")) {
                        return recordedChoice(r, out);
                    }
                    // the cards its recorded action paid as a cost (sacrificed, discarded, exiled; mod-0-g3 decision
                    // 119: a flashback Lava Dart's Mountain, where Forge AI sacrificed the other land in every copy)
                    List<Long> costs = otherAction == null ? List.of()
                        : otherAction.hasCastSpell() ? otherAction.getCastSpell().getCostIdsList()
                        : otherAction.getActivateAbility().getCostIdsList();
                    List<Integer> chosen = new ArrayList<>();
                    List<Long> unmatched = new ArrayList<>();
                    for (long cost : costs) {
                        int found = -1;
                        for (int i = 0; i < r.getCandidatesCount(); i++) {
                            if (!chosen.contains(i) && r.getCandidates(i).getActionCase() == Candidate.ActionCase.CARD_ID
                                    && sameCard(cost, r.getCandidates(i).getCardId())) {
                                found = i;
                                break;
                            }
                        }
                        if (found >= 0) {
                            chosen.add(found);
                        } else {
                            unmatched.add(cost);
                        }
                    }
                    // a token made since the anchor: the copy made its own under another Forge card number when the
                    // shadow's took numbers the copy's did not (Forge AI weighing the other seat's actions in the shadow
                    // builds token prototypes, TokenAi, each taking a card number; q005 Yawgmoth mirror c20 23-g2
                    // D110: the Food of every Cauldron Familiar loop): the copy's token of that name made since the
                    // anchor, which no other recorded cost names (12-14 audit L5)
                    if (!unmatched.isEmpty() && chosen.size() < r.getConstraints().getMax()) {
                        boolean byName = false;
                        for (long cost : unmatched) {
                            String name = anchor.record().tokens().get(cost);
                            if (name == null || chosen.size() >= r.getConstraints().getMax()) {
                                continue;
                            }
                            for (int i = 0; i < r.getCandidatesCount(); i++) {
                                if (!chosen.contains(i) && madeSinceAnchor(r.getCandidates(i), name)) {
                                    chosen.add(i); // matched costs' cards are chosen already, so never one of theirs
                                    byName = true;
                                    break;
                                }
                            }
                        }
                        if (byName) {
                            count("replay: the other seat's recorded cost cards, a token made since the anchor by name");
                        }
                    }
                    if (chosen.isEmpty() || chosen.size() < r.getConstraints().getMin()
                            || chosen.size() > r.getConstraints().getMax()) {
                        if (Boolean.getBoolean("magicdosa.search.debug")) { // diagnosis only
                            System.out.println("search debug: cost not matched: recorded " + costs.stream().map(c -> {
                                Card was = shadowSession.cardOfFormer(c);
                                return c + "=" + shadowSession.cardNumberOfFormer(c) + (was == null ? "" : "/" + was.getName()
                                    + (was.isToken() ? "(token)" : ""));
                            }).toList() + " | action " + (otherAction == null ? "none" : otherAction.getBodyCase() + " seq " + otherAction.getSeq())
                                + " | offered " + r.getCandidatesList().stream().filter(x -> x.getCardId() != 0).map(x -> {
                                    Card c = session.cardOf(x.getCardId());
                                    return c == null ? "?" : c.getName() + "/" + c.getId() + (c.isToken() ? "(token)" : "");
                                }).toList());
                        }
                        return notRecorded(r, "cost cards the copy does not offer");
                    }
                    count("replay: the other seat's recorded cost cards");
                    return out.addAllChosen(chosen).build();
                }
                case DECISION_TYPE_CHOOSE_OPTION -> {
                    if (otherAction != null && otherAction.hasActivateManaAbility()
                            && otherAction.getActivateManaAbility().getProducedCount() > 0) {
                        // the colour of a mana ability floated outside a payment (City of Brass): what it made
                        String color = otherAction.getActivateManaAbility().getProduced(0).getColor();
                        for (int i = 0; i < r.getCandidatesCount(); i++) {
                            var o = r.getCandidates(i).getOption();
                            if (o.getManaCount() > 0 ? o.getMana(0).getColor().equals(color) : o.getLabel().equals(color)) {
                                count("replay: the other seat's recorded mana colour");
                                return out.addChosen(i).build();
                            }
                        }
                    }
                    return recordedChoice(r, out);
                }
                default -> {
                    return recordedChoice(r, out);
                }
            }
        }

        private int notRecordedPrinted;

        /** Before the root: which of the other seat's recorded choices ({@link OtherRecord#choices}) a request has used. */
        private boolean[] choiceUsed;
        /** The surveil or scry choice whose later steps (the piles' orders) are asked next. */
        private magicdosa.protocol.v1.ResolutionChoice arranged;

        /** The other seat's first unused recorded choice of {@code kind} that {@code fits} (then used), null if none. */
        private magicdosa.protocol.v1.Event takeChoice(magicdosa.protocol.v1.Event.BodyCase kind,
                                                       java.util.function.Predicate<magicdosa.protocol.v1.Event> fits) {
            List<magicdosa.protocol.v1.Event> choices = anchor.record().choices();
            if (choiceUsed == null) {
                choiceUsed = new boolean[choices.size()];
            }
            for (int i = 0; i < choices.size(); i++) {
                if (!choiceUsed[i] && choices.get(i).getBodyCase() == kind && fits.test(choices.get(i))) {
                    choiceUsed[i] = true;
                    return choices.get(i);
                }
            }
            return null;
        }

        private magicdosa.protocol.v1.ResolutionChoice takeResolution(String prompt) {
            magicdosa.protocol.v1.Event e = takeChoice(magicdosa.protocol.v1.Event.BodyCase.RESOLUTION_CHOICE,
                x -> x.getResolutionChoice().getEnginePrompt().equals(prompt));
            return e == null ? null : e.getResolutionChoice();
        }

        /** A request of the other seat before the root that the record does not answer: counted with its cause; the policy head answers. */
        private DecisionResponse notRecorded(DecisionRequest r, String why) {
            String method = session.askingMethod();
            if (Boolean.getBoolean("magicdosa.search.debug") && notRecordedPrinted++ < 12) { // diagnosis only
                System.out.println("search debug: not answered from the record (" + why + "): " + method + " "
                    + com.google.protobuf.TextFormat.shortDebugString(r.getContext()) + " | action "
                    + (otherAction == null ? "none" : otherAction.getBodyCase() + " seq " + otherAction.getSeq())
                    + " | next " + (otherNext < anchor.others().size() ? anchor.others().get(otherNext).getBodyCase() + " seq "
                        + anchor.others().get(otherNext).getSeq() : "none") + " of " + anchor.others().size()
                    + " | choices " + anchor.record().choices().stream().map(x -> x.getBodyCase() + (x.hasResolutionChoice()
                        ? ":" + x.getResolutionChoice().getEnginePrompt() : "") + "@" + x.getSeq()).toList()
                    + " | asked " + r.getCandidatesList().stream().filter(x -> x.getCardId() != 0).map(x -> {
                        Card c = session.cardOf(x.getCardId());
                        return c == null ? "?" : c.getName() + "/" + c.getId();
                    }).toList()
                    + (arranged == null ? "" : " | recorded " + arranged.getChosenList().stream().map(x -> x.getEntityId() + "="
                        + shadowSession.cardNumberOfFormer(x.getEntityId())).toList())
                    + " | tops " + anchor.tops() + " anchor library top " + anchor.game().getRegisteredPlayers()
                        .get((int) r.getSeat()).getCardsIn(ZoneType.Library).stream().limit(4).map(c -> c.getName() + "/" + c.getId()
                        + "@" + (shadow.findById(c.getId()) == null ? "gone" : String.valueOf(shadow.findById(c.getId()).getZone()))).toList());
            }
            count("before the root, not answered from the record: " + (method.isEmpty()
                ? r.getType().name().replace("DECISION_TYPE_", "") : method) + " (" + why + ")");
            return null;
        }

        /** The answer when it fits the request; counted. */
        private DecisionResponse recorded(DecisionRequest r, DecisionResponse.Builder out, List<Integer> chosen, String what) {
            DecisionResponse resp = out.addAllChosen(chosen).build();
            if (!ForgeGameSession.answerFits(r, resp)) {
                return notRecorded(r, "the recorded " + what + " does not fit the request");
            }
            count("replay: the other seat's recorded " + what);
            return resp;
        }

        /** The copy's candidates that name the recorded objects, in their order; null if one is not offered. */
        private List<Integer> candidatesOf(List<magicdosa.protocol.v1.ObjectRef> refs, DecisionRequest r) {
            List<Integer> chosen = new ArrayList<>();
            for (magicdosa.protocol.v1.ObjectRef ref : refs) {
                int found = -1;
                for (int i = 0; i < r.getCandidatesCount() && found < 0; i++) {
                    Candidate c = r.getCandidates(i);
                    if (!chosen.contains(i) && (c.getActionCase() == Candidate.ActionCase.CARD_ID
                            ? !ref.hasPlayerSeat() && sameCard(ref.getEntityId(), c.getCardId())
                            : c.hasTarget() && sameRef(ref, c.getTarget()))) {
                        found = i;
                    }
                }
                if (found < 0) {
                    return null;
                }
                chosen.add(found);
            }
            return chosen;
        }

        /** Every candidate in the request's order: an order the root seat cannot see is left as the copy has it. */
        private DecisionResponse hiddenOrder(DecisionRequest r, DecisionResponse.Builder out) {
            List<Integer> all = new ArrayList<>();
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                all.add(i);
            }
            return recorded(r, out, all, "hidden order, left as the copy has it (" + session.askingMethod() + ")");
        }

        /**
         * Before the root, a request of the other seat that is no part of a recorded cast or activation: answered from
         * its public choices in the record (known gap C1, 2026-12-05). The request's engine method names the choice
         * ({@code ResolutionChoice.engine_prompt}); a trigger order and a triggered ability's targets have their own
         * events. What the record does not show (a scry's cards, an order inside a library) follows the copy's deal and is
         * counted; a request the record does not answer goes to the policy head, counted with its cause.
         */
        private DecisionResponse recordedChoice(DecisionRequest r, DecisionResponse.Builder out) {
            if (IGNORE_OTHER_CHOICES) {
                return notRecorded(r, "the record is left out (test)");
            }
            OtherRecord rec = anchor.record();
            String method = session.askingMethod();
            int colon = method.indexOf(':');
            String base = colon < 0 ? method : method.substring(0, colon);
            String step = colon < 0 ? "" : method.substring(colon + 1);
            if (r.getType() == DecisionType.DECISION_TYPE_TRIGGER_ORDER) {
                magicdosa.protocol.v1.Event e = takeChoice(magicdosa.protocol.v1.Event.BodyCase.TRIGGER_ORDER, x -> true);
                if (e == null) {
                    return notRecorded(r, "no trigger order in the record");
                }
                // the event lists them first on the stack first; the answer is that order reversed (TriggerOrder)
                List<Long> ids = e.getTriggerOrder().getAbilityIdsList();
                List<Integer> chosen = new ArrayList<>();
                for (int k = ids.size() - 1; k >= 0; k--) {
                    magicdosa.protocol.v1.AbilityTriggered t = rec.triggered().get(ids.get(k));
                    int found = -1;
                    for (int i = 0; t != null && i < r.getCandidatesCount() && found < 0; i++) {
                        magicdosa.protocol.v1.TriggerSource src = r.getCandidates(i).getTriggerSource();
                        if (!chosen.contains(i) && src.getAbility().equals(t.getAbility()) && sameCard(t.getSourceId(), src.getSourceId())) {
                            found = i;
                        }
                    }
                    if (found < 0) {
                        return notRecorded(r, "a recorded trigger is not among the copy's");
                    }
                    chosen.add(found);
                }
                return recorded(r, out, chosen, "trigger order");
            }
            if (r.getType() == DecisionType.DECISION_TYPE_TARGET) {
                // a request whose context names only its source (a reflexive trigger: Ajani, Nacatl Avenger's "when you do")
                // is matched by that card: unmatched, the copy's trigger hit another target than the recorded Cat, and
                // the root seat's trigger on that Cat's death, the root itself, was never asked (se12-gen1a-401-g1
                // decisions 287 and 353)
                boolean named = r.getContext().hasAbility();
                magicdosa.protocol.v1.Event e = takeChoice(magicdosa.protocol.v1.Event.BodyCase.TRIGGER_STACKED, x -> {
                    magicdosa.protocol.v1.AbilityTriggered t = rec.triggered().get(x.getTriggerStacked().getAbilityId());
                    return t != null && x.getTriggerStacked().getTargetsCount() > 0
                        && (named ? t.getAbility().equals(r.getContext().getAbility())
                            : sameCard(t.getSourceId(), r.getContext().getSourceId()));
                });
                List<Integer> chosen = e == null ? null : candidatesOf(e.getTriggerStacked().getTargetsList(), r);
                if (chosen == null) {
                    return notRecorded(r, e == null ? named ? "no stacked trigger of that ability with targets in the record"
                        : "targets of no recorded action"
                        : "a recorded target is not among the copy's");
                }
                return recorded(r, out, chosen, "trigger targets");
            }
            if (base.equals("arrangeForSurveil") || base.equals("arrangeForScry")) {
                if (step.equals("graveyard") || step.equals("bottom")) {
                    arranged = takeResolution(base);
                    if (arranged == null) {
                        return notRecorded(r, "no such choice in the record");
                    }
                    if (base.equals("arrangeForSurveil")) {
                        // the cards put into the graveyard are public
                        List<Integer> chosen = candidatesOf(arranged.getChosenList(), r);
                        return chosen == null ? notRecorded(r, "a recorded card is not among the copy's")
                            : recorded(r, out, chosen, "surveil");
                    }
                    // a scry shows how many went to the bottom, not which: the cards the record does not see leave the
                    // top later (Anchor.tops) first, then the copy's last
                    int bottom = arranged.getValuesCount() > 1 ? (int) arranged.getValues(1).getNumber() : 0;
                    List<Integer> known = anchor.tops().getOrDefault((int) r.getSeat(), List.of());
                    List<Integer> chosen = new ArrayList<>();
                    for (int pass = 0; pass < 2 && chosen.size() < bottom; pass++) {
                        for (int i = r.getCandidatesCount() - 1; i >= 0 && chosen.size() < bottom; i--) {
                            Card c = session.cardOf(r.getCandidates(i).getCardId());
                            if (!chosen.contains(i) && c != null && (pass == 1 || !known.contains(c.getId()))) {
                                chosen.add(i);
                            }
                        }
                    }
                    if (chosen.size() != bottom) {
                        return notRecorded(r, "fewer cards than the record put on the bottom");
                    }
                    return recorded(r, out, chosen, "scry count, its cards by the copy's deal");
                }
                if (step.equals("graveyard order") && arranged != null) {
                    List<Integer> chosen = candidatesOf(arranged.getChosenList(), r);
                    return chosen == null ? notRecorded(r, "a recorded card is not among the copy's")
                        : recorded(r, out, chosen, "surveil order");
                }
                return hiddenOrder(r, out);
            }
            if (r.getType() == DecisionType.DECISION_TYPE_CHOOSE_OPTION && r.getCandidatesCount() == 2) {
                // a yes / no question: the recorded flag (option 1 is yes, pay; chooseBinary's first option is index 0)
                String prompt = base.equals("payUnlessCost") ? "payCostToPreventEffect" : base;
                if (Set.of("confirmAction", "confirmTrigger", "confirmReplacementEffect", "confirmPayment", "chooseBinary",
                        "payCostToPreventEffect", "payOrNot").contains(prompt)) {
                    magicdosa.protocol.v1.ResolutionChoice c = takeResolution(prompt);
                    if (c == null || c.getValuesCount() != 1
                            || c.getValues(0).getValueCase() != magicdosa.protocol.v1.ChoiceValue.ValueCase.FLAG) {
                        return notRecorded(r, "no such choice in the record");
                    }
                    int index = c.getValues(0).getFlag() == prompt.equals("chooseBinary") ? 0 : 1;
                    for (int i = 0; i < 2; i++) {
                        if (r.getCandidates(i).getOption().getIndex() == index) {
                            return recorded(r, out, List.of(i), "yes or no (" + base + ")");
                        }
                    }
                    return notRecorded(r, "the recorded option is not among the copy's");
                }
            }
            if (method.isEmpty()) {
                return notRecorded(r, "a request naming no engine method");
            }
            magicdosa.protocol.v1.Event e = takeChoice(magicdosa.protocol.v1.Event.BodyCase.RESOLUTION_CHOICE,
                x -> x.getResolutionChoice().getEnginePrompt().equals(base) && x.getResolutionChoice().getType() == r.getType());
            if (e == null) {
                return notRecorded(r, "no such choice in the record");
            }
            magicdosa.protocol.v1.ResolutionChoice c = e.getResolutionChoice();
            if (c.getValuesCount() == 1 && !c.hasX()
                    && c.getValues(0).getValueCase() == magicdosa.protocol.v1.ChoiceValue.ValueCase.NUMBER) {
                // a chosen number (chooseNumber: Wrath of the Skies' energy paid, cover3 c3-7-1-g2 decision 233): the
                // candidate offering that number. The policy head's number made another board, whose order question
                // was not the root's.
                long number = c.getValues(0).getNumber();
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    Candidate o = r.getCandidates(i);
                    if (o.hasOption() && o.getOption().hasX() && o.getOption().getX() == number) {
                        return recorded(r, out, List.of(i), "number (" + base + ")");
                    }
                }
                return notRecorded(r, "the recorded number is not among the copy's");
            }
            if (c.getValuesCount() > 0 || c.hasX()) {
                return notRecorded(r, "a choice of values");
            }
            List<Integer> chosen;
            if (c.getOptionsCount() > 0) {
                chosen = new ArrayList<>();
                for (int option : c.getOptionsList()) {
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        if (!chosen.contains(i) && r.getCandidates(i).hasOption() && r.getCandidates(i).getOption().getIndex() == option) {
                            chosen.add(i);
                            break;
                        }
                    }
                }
                if (chosen.size() != c.getOptionsCount()) {
                    return notRecorded(r, "a recorded option is not among the copy's");
                }
            } else {
                chosen = candidatesOf(c.getChosenList(), r);
                if (chosen == null) {
                    return notRecorded(r, "a recorded object is not among the copy's");
                }
            }
            return recorded(r, out, chosen, "choice (" + base + ")");
        }

        /** The candidate of {@code r} that takes the recorded action {@code e}, -1 if none. */
        private int sameAction(magicdosa.protocol.v1.Event e, DecisionRequest r) {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                Candidate c = r.getCandidates(i);
                if (e.hasActivateManaAbility() && c.hasActivateAbility() && c.getActivateAbility().getManaAbility()
                        && c.getActivateAbility().getAbility().equals(e.getActivateManaAbility().getAbility())
                        && sameCard(e.getActivateManaAbility().getSourceId(), c.getActivateAbility().getSourceId())) {
                    return i;
                }
                if (e.hasCastSpell() && c.hasCastSpell() && c.getCastSpell().getSpell().equals(e.getCastSpell().getSpell())
                        && sameCard(e.getCastSpell().getCardId(), c.getCastSpell().getCardId())) {
                    return i;
                }
                if (e.hasActivateAbility() && c.hasActivateAbility()
                        && c.getActivateAbility().getAbility().equals(e.getActivateAbility().getAbility())
                        && sameCard(e.getActivateAbility().getSourceId(), c.getActivateAbility().getSourceId())) {
                    return i;
                }
                if (e.hasPlayLand() && c.hasPlayLand() && sameCard(e.getPlayLand().getCardId(), c.getPlayLand().getCardId())) {
                    return i;
                }
            }
            return -1;
        }

        /** Whether {@code c} names a token called {@code name} the copy made since the anchor (not in the anchor's game). */
        private boolean madeSinceAnchor(Candidate c, String name) {
            if (c.getActionCase() != Candidate.ActionCase.CARD_ID) {
                return false;
            }
            Card mine = session.cardOf(c.getCardId());
            return mine != null && mine.isToken() && name.equals(mine.getName()) && anchor.game().findById(mine.getId()) == null;
        }

        /** Whether the shadow's object {@code shadowId} (followed to what it is now) is the copy's {@code copyId}. */
        private boolean sameCard(long shadowId, long copyId) {
            // by Forge card number: a token that has ceased to exist since (a recorded target the root no longer has)
            // is still in the copy
            int was = shadowSession.cardNumberOfFormer(shadowId);
            Card mine = session.cardOf(copyId);
            if (was >= 0 && mine != null && was == mine.getId()) {
                return true;
            }
            // a token made since the anchor: the copy numbers the tokens it makes itself (cover3 c3-7-2-g2 decision 255:
            // Gilded Goose's Food was 160 in the shadow and 159 in the copy, so the recorded Food activation, then the
            // rest of the turn up to the root, was not replayed). The copy's token made since the anchor with the same
            // name and controller is it.
            if (was < 0 || mine == null || !mine.isToken() || anchor.game().findById(was) != null
                    || anchor.game().findById(mine.getId()) != null) {
                return false;
            }
            Card theirs = shadowSession.cardOfFormer(shadowId);
            if (theirs == null) {
                theirs = shadow.findById(was);
            }
            if (theirs == null) {
                return true; // it ceased to exist since (a sacrificed Food): a recorded action's ability key still names its kind
            }
            return theirs.isToken() && theirs.getName().equals(mine.getName())
                && theirs.getController() != null && mine.getController() != null
                && shadow.getRegisteredPlayers().indexOf(theirs.getController())
                    == mine.getGame().getRegisteredPlayers().indexOf(mine.getController());
        }

        private boolean sameRef(magicdosa.protocol.v1.ObjectRef recorded, magicdosa.protocol.v1.ObjectRef asked) {
            if (recorded.hasPlayerSeat() || asked.hasPlayerSeat()) {
                return recorded.hasPlayerSeat() && asked.hasPlayerSeat() && recorded.getPlayerSeat() == asked.getPlayerSeat();
            }
            return sameCard(recorded.getEntityId(), asked.getEntityId());
        }

        /** The payment step of {@code r} that spends the recorded piece (its source's kind, or the pool's colour), -1 if none. */
        private int samePayment(magicdosa.protocol.v1.ManaPayment piece, DecisionRequest r) {
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                Candidate c = r.getCandidates(i);
                if (piece.hasAbility() && c.hasManaSource()) {
                    Card was = shadowSession.cardOfFormer(piece.getAbility().getSourceId());
                    for (long id : c.getManaSource().getSourceIdsList()) {
                        Card mine = session.cardOf(id);
                        if (was != null && mine != null && was.getId() == mine.getId()) {
                            tappedAsRecorded = was.getId();
                            return i;
                        }
                    }
                }
                if (piece.hasPool() && c.hasPoolMana() && c.getPoolMana().getColor().equals(piece.getPool().getColor())) {
                    return i;
                }
            }
            // a piece naming the source of mana floated before the cast (cover3 c3-7-2-g2 decision 253: Erode paid with
            // City of Brass's W, made at an earlier priority): the copy's request offers that mana in the pool
            if (piece.hasAbility() && piece.getAbility().getProducedCount() > 0) {
                String color = piece.getAbility().getProduced(0).getColor();
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    Candidate c = r.getCandidates(i);
                    if (c.hasPoolMana() && c.getPoolMana().getColor().equals(color)) {
                        count("replay: the other seat's recorded source paid from its floated mana");
                        return i;
                    }
                }
            }
            return -1;
        }

        /**
         * Before the root: the untapped card of {@code kind} that the next source piece of the other seat's recorded
         * payment names (the piece is then spent), null if it names none of them.
         */
        private Card recordedSource(List<Card> kind) {
            List<magicdosa.protocol.v1.ManaPayment> pay = otherAction == null ? List.of()
                : otherAction.hasCastSpell() ? otherAction.getCastSpell().getPaymentList()
                : otherAction.getActivateAbility().getPaymentList();
            for (int i = otherPayment; i < pay.size(); i++) {
                Card was = pay.get(i).hasAbility() ? shadowSession.cardOfFormer(pay.get(i).getAbility().getSourceId()) : null;
                for (Card c : kind) {
                    if (was != null && !c.isTapped() && c.getId() == was.getId()) {
                        otherPayment = i + 1;
                        count("replay: the other seat's recorded source for a step not asked");
                        return c;
                    }
                }
            }
            return null;
        }

        /** Before the root: the sources (shadow IDs) the root seat's recorded payments since the anchor tapped, in order. */
        private List<Long> ownSources;
        private boolean[] ownSpent;

        private List<Long> ownSources() {
            if (ownSources == null) {
                ownSources = new ArrayList<>();
                for (magicdosa.protocol.v1.Event e : anchor.own()) {
                    for (magicdosa.protocol.v1.ManaPayment piece : e.hasCastSpell() ? e.getCastSpell().getPaymentList()
                            : e.getActivateAbility().getPaymentList()) {
                        if (piece.hasAbility()) {
                            ownSources.add(piece.getAbility().getSourceId());
                        }
                    }
                }
                ownSpent = new boolean[ownSources.size()];
            }
            return ownSources;
        }

        /** The root seat's replayed payment step tapped {@code c}: its piece of the record is spent. */
        private void ownSourceSpent(Card c) {
            for (int i = 0; i < ownSources().size(); i++) {
                Card was = ownSpent[i] ? null : shadowSession.cardOfFormer(ownSources.get(i));
                if (was != null && was.getId() == c.getId()) {
                    ownSpent[i] = true;
                    return;
                }
            }
        }

        /**
         * Before the root: the untapped card of {@code kind} that the first unspent source piece of the root seat's
         * recorded payments names (the piece is then spent), null if they name none of them.
         */
        private Card ownRecordedSource(List<Card> kind) {
            for (int i = 0; i < ownSources().size(); i++) {
                Card was = ownSpent[i] ? null : shadowSession.cardOfFormer(ownSources.get(i));
                for (Card c : kind) {
                    if (was != null && !c.isTapped() && c.getId() == was.getId()) {
                        ownSpent[i] = true;
                        count("replay: the root seat's recorded source for a step not asked");
                        return c;
                    }
                }
            }
            return null;
        }

        /** Before the root: the Forge card number of the source the recorded payment step tapped (-1: none). */
        private int tappedAsRecorded = -1;

        /**
         * The recorded answer in the copy's candidate order: a candidate that names a card (a card choice, a target) is
         * matched by the card (the copier keeps Forge card numbers), since the copy may deal hidden library cards in
         * another order than the real game had them (Expressive Iteration's "put one on the bottom" after "one into
         * your hand": the hand pick replayed by index took another card, gate 1 step 3); any other answer by its index.
         */
        private List<Integer> sameCards(DecisionRequest recorded, List<Integer> chosen, DecisionRequest asked) {
            int n = recorded.getCandidatesCount();
            if (session == null || n != asked.getCandidatesCount()) {
                return chosen;
            }
            // recorded index -> asked index: by card where the shadow still knows the recorded card (a card that has moved
            // since, such as the one put into the hand, has a new ID), the rest by elimination in their order
            int[] map = new int[n];
            java.util.Arrays.fill(map, -1);
            boolean[] taken = new boolean[n];
            boolean anyCard = false;
            for (int i = 0; i < n; i++) {
                if (recorded.getCandidates(i).hasManaSource()) {
                    // a payment step's source kind (mana payment A′): kinds are ordered by entity ID, which the copy may
                    // order otherwise, so the recorded kind is found by a card it names and the same units (gate 12-02:
                    // replay differs at step 3, the copy paid {R} with the Mountain where the game paid {U} with Steam Vents)
                    int j = sameSource(recorded.getCandidates(i).getManaSource(), asked, taken);
                    if (j >= 0) {
                        map[i] = j;
                        taken[j] = true;
                        anyCard = true;
                    }
                    continue;
                }
                int card = forgeCard(shadowSession, recorded.getCandidates(i));
                if (card < 0 && chosen.contains(i)) {
                    // a chosen card that has moved since (a fetch land's land, now on the battlefield): the card it
                    // became. By index it named another card, since the copy's library is in another order (the
                    // replay took a different land, the later scry root never matched: search failed, 2026-11-30)
                    card = formerCard(recorded.getCandidates(i));
                }
                if (card < 0) {
                    continue;
                }
                for (int j = 0; j < n; j++) {
                    if (!taken[j] && forgeCard(session, asked.getCandidates(j)) == card) {
                        map[i] = j;
                        taken[j] = true;
                        anyCard = true;
                        break;
                    }
                }
            }
            if (!anyCard) {
                return chosen; // nothing names a card: by index, as recorded
            }
            int next = 0;
            for (int i = 0; i < n; i++) {
                if (map[i] < 0) {
                    while (next < n && taken[next]) {
                        next++;
                    }
                    if (next < n) {
                        map[i] = next;
                        taken[next] = true;
                    }
                }
            }
            List<Integer> out = new ArrayList<>();
            for (int i : chosen) {
                out.add(map[i] >= 0 ? map[i] : i);
            }
            return out;
        }

        /**
         * The first free asked candidate that offers the recorded payment kind: a source kind naming one of the recorded
         * kind's cards with the same units; -1 if none.
         */
        private int sameSource(magicdosa.protocol.v1.ManaSourceCandidate rec, DecisionRequest asked, boolean[] taken) {
            java.util.Set<Integer> cards = new java.util.HashSet<>();
            for (long id : rec.getSourceIdsList()) {
                Card c = shadowSession.cardOf(id);
                if (c != null) {
                    cards.add(c.getId());
                }
            }
            for (int j = 0; j < asked.getCandidatesCount(); j++) {
                Candidate a = asked.getCandidates(j);
                if (taken[j] || !a.hasManaSource() || !a.getManaSource().getProducedList().equals(rec.getProducedList())) {
                    continue;
                }
                for (long id : a.getManaSource().getSourceIdsList()) {
                    Card c = session.cardOf(id);
                    if (c != null && cards.contains(c.getId())) {
                        return j;
                    }
                }
            }
            return -1;
        }

        /** The Forge card number of the card a recorded candidate named, followed through its moves since; -1 if none. */
        private int formerCard(Candidate c) {
            long id = c.getCardId() != 0 ? c.getCardId() : c.hasTarget() && c.getTarget().hasEntityId() ? c.getTarget().getEntityId() : 0;
            Card card = id == 0 ? null : shadowSession.cardOfFormer(id);
            return card == null ? -1 : card.getId();
        }

        /** The Forge card number a candidate names (a card choice's or a target's), -1 when it names none or is unknown. */
        private int forgeCard(ForgeGameSession s, Candidate c) {
            long id = c.getCardId() != 0 ? c.getCardId() : c.hasTarget() && c.getTarget().hasEntityId() ? c.getTarget().getEntityId() : 0;
            Card card = id == 0 ? null : s.cardOf(id);
            return card == null ? -1 : card.getId();
        }

        /**
         * A playout step ({@link #LEAF_PLAYOUT}): the policy head's answer, a uniform random answer, or the request handed
         * to Forge AI. Until the policy head is repaired the fast policy is Forge AI or random only (2026-11-28 user
         * directive); "policy" stays for comparison only.
         */
        private DecisionResponse playoutAnswer(DecisionRequest r, DecisionResponse.Builder out) {
            return fastAnswer(r, out, LEAF_PLAYOUT);
        }

        /** A fast policy's answer: "policy" (the policy head, comparison only), "random", or else Forge AI's. */
        private DecisionResponse fastAnswer(DecisionRequest r, DecisionResponse.Builder out, String policy) {
            if (r.getConstraints().getMax() == 0) {
                return out.build();
            }
            if (policy.equals("policy")) {
                long tp = magicdosa.agent.Timing.start();
                List<Integer> chosen = playoutPolicy.decide(r).getChosenList();
                magicdosa.agent.Timing.addHistogram("search.playoutPolicy", tp);
                count("playout policy " + r.getType().name().replace("DECISION_TYPE_", ""));
                return out.addAllChosen(chosen).build();
            }
            if (policy.equals("random")) {
                count("playout random " + r.getType().name().replace("DECISION_TYPE_", ""));
                return out.addAllChosen(RANDOM_PLAYOUT.decide(r).getChosenList()).build();
            }
            delegate = true;
            delegatedAt = magicdosa.agent.Timing.start();
            return out.build();
        }

        /** When the last delegated request went to Forge AI (measurement only: rollout decision times). */
        private long delegatedAt;

        /** {@link #CHECK_ROOT_OBSERVATION}: the copy's root request observes what the real one does. */
        private void checkRootObservation(DecisionRequest r) {
            // a record before protocol 36 lacks that protocol's fields: left out on both sides
            int protocol = shadowSession.recordProtocol();
            com.google.protobuf.Message real = CanonicalKey.observation(magicdosa.agent.shadow.Fingerprint.forRecord(root, protocol));
            com.google.protobuf.Message mine = CanonicalKey.observation(magicdosa.agent.shadow.Fingerprint.forRecord(r, protocol));
            ROOT_OBSERVATION_CHECKED.increment();
            if (real.equals(mine)) {
                count("root observation: same as the real one");
                return;
            }
            ROOT_OBSERVATION_DIFFERENT.increment();
            List<magicdosa.agent.shadow.Fingerprint.Diff> d = magicdosa.agent.shadow.Fingerprint.diff(real, mine);
            String first = d.isEmpty() ? "?" : d.get(0).toString();
            count("root observation differs: " + (first.length() > 100 ? first.substring(0, 100) : first));
            // what truly differs, with objects matched by content (measurement only)
            for (String k : new java.util.TreeSet<>(CanonicalKey.contentDiff(root, r))) {
                count("root observation content diff: " + k);
            }
            // every kind of difference (its field path, entity keys and values left out), each sampled once
            java.util.Set<String> kinds = new java.util.TreeSet<>();
            for (magicdosa.agent.shadow.Fingerprint.Diff x : d) {
                String k = x.toString();
                k = (k.contains(": ") ? k.substring(0, k.indexOf(": ")) : k).replaceAll("#[0-9]+", "#K");
                kinds.add(k);
            }
            for (String k : kinds) {
                count("root observation diff kind: " + k);
            }
            synchronized (ROOT_OBSERVATION_SAMPLES) {
                if (ROOT_OBSERVATION_DECISIONS.add(root.getGameId() + "/" + root.getDecisionId())
                        && Boolean.getBoolean("magicdosa.search.checkRootObservationEach")) {
                    // diagnosis only: each differing root once, with the real entity IDs and the replayed decisions
                    List<Long> replayedIds = new ArrayList<>();
                    for (int i = 0; i < replayed && i < anchor.replay().size(); i++) {
                        replayedIds.add(anchor.replay().get(i).getRequest().getDecisionId());
                    }
                    System.out.println("root differs: " + root.getGameId() + " decision " + root.getDecisionId() + " "
                        + root.getType() + " turn " + root.getObservation().getGame().getTurn() + " replayed "
                        + replayedIds + ": " + d.stream().limit(10).toList() + " | content: "
                        + new java.util.TreeSet<>(CanonicalKey.contentDiff(root, r)) + "\n  real stack "
                        + root.getObservation().getStackList().stream().map(x -> x.getId() + "<-" + x.getSourceId()).toList()
                        + " copy stack " + r.getObservation().getStackList().stream().map(x -> x.getId() + "<-" + x.getSourceId()
                            + "(" + r.getObservation().getObjectsList().stream().filter(o -> o.getId() == x.getSourceId())
                            .map(o -> o.getZone() + " " + o.getCharacteristics().getName()).findFirst().orElse("none") + ")").toList()
                        + "\n  anchor tops " + anchor.tops() + " placed " + seenLibraryPositions + " at root " + seenAtRoot
                        + " left known " + knownLeft);
                }
                boolean newKind = !ROOT_OBSERVATION_KINDS.containsAll(kinds);
                ROOT_OBSERVATION_KINDS.addAll(kinds);
                if (newKind && ROOT_OBSERVATION_SAMPLES.size() < 40) {
                    ROOT_OBSERVATION_SAMPLES.add(root.getType() + " turn " + root.getObservation().getGame().getTurn()
                        + ": " + d.stream().limit(8).toList()
                        + (DUMP_ROOT_OBSERVATION ? "\nREAL " + com.google.protobuf.TextFormat.shortDebugString(real)
                            + "\nCOPY " + com.google.protobuf.TextFormat.shortDebugString(mine) : ""));
                }
            }
        }

        @Override
        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
            count("rollout " + request.getType().name().replace("DECISION_TYPE_", ""));
            magicdosa.agent.Timing.addHistogram("search.forgeAi." + request.getType().name().replace("DECISION_TYPE_", ""),
                delegatedAt);
        }

        @Override
        public void unmapped(DecisionRequest request, String engineDecision) {
            count("rollout answer matched no candidate: " + request.getType().name().replace("DECISION_TYPE_", ""));
            if (Boolean.getBoolean("magicdosa.search.debug") && unmappedPrinted++ < 20) { // diagnosis only
                System.out.println("search debug: rollout answer matched no candidate: " + engineDecision + " | "
                    + com.google.protobuf.TextFormat.shortDebugString(request.getConstraints()) + " | candidates "
                    + request.getCandidatesCount() + " " + com.google.protobuf.TextFormat.shortDebugString(request.getContext()));
            }
        }

        /** Measurement only ({@link SimCost}): when the last answer ended (engine time is counted from here). */
        long phaseMark;

        /** Measurement only: the phase a request belongs to. */
        String phaseOf(DecisionRequest r) {
            if (valueNext && askedRoot && r.getCandidatesCount() > 0) {
                return "valued request";
            }
            if (!askedRoot) {
                return r.getSeat() != rootSeat ? "before root, other seat"
                    : anchor != null && replayed < anchor.replay().size() ? "before root, replay" : "root";
            }
            if (combatPlayout || turnPlayout || chooser.outOfTree()) {
                return "playout";
            }
            return r.getSeat() == rootSeat ? "tree, root seat" : "tree, other seat";
        }

        @Override
        public DecisionResponse decide(DecisionRequest r) {
            if (!SimCost.ON) {
                return decide0(r);
            }
            long now = System.nanoTime();
            String phase = phaseOf(r);
            long engine = now - phaseMark;
            long[] pending = magicdosa.adapter.forge.PhaseTimes.PENDING.get().clone();
            SimCost.resetPending();
            try {
                return decide0(r);
            } finally {
                long end = System.nanoTime();
                long[] p = magicdosa.adapter.forge.PhaseTimes.PENDING.get();
                // the engine work done inside the answer (observation of a later step, nested requests) stays with it
                p[0] = pending[0];
                p[1] = pending[1];
                p[2] = pending[2];
                SimCost.request(phase, r.getType().name().replace("DECISION_TYPE_", ""), engine, end - now);
                phaseMark = System.nanoTime();
            }
        }

        private DecisionResponse decide0(DecisionRequest r) {
            CopyDecisionTrace t = COPY_DECISION_TRACE;
            if (t == null) {
                return decideCopy(r);
            }
            String where = turnPlayout ? "playout" : "tree";
            boolean before = askedRoot;
            DecisionResponse resp = null;
            try {
                resp = decideCopy(r);
                return resp;
            } catch (RuntimeException e) {
                where += "-end";
                throw e;
            } finally {
                where = !before && askedRoot ? "root" : turnPlayout && !where.endsWith("-end") ? "playout" : where;
                DecisionResponse traced = resp == null ? null : delegate ? DecisionResponse.getDefaultInstance() : resp;
                if (chooser instanceof Tape) {
                    traceLog.add(new Object[] {r, traced, where}); // a snapshot hands the trace its prefix
                }
                t.accept(r, traced, where, copyGame, session);
            }
        }

        private DecisionResponse decideCopy(DecisionRequest r) {
            delegate = false;
            java.util.function.Consumer<DecisionRequest> trace = COPY_REQUEST_TRACE;
            if (trace != null) {
                trace.accept(r);
            }
            if (leafValue != null) {
                throw new LeafReached(); // asked again after Forge caught it: keep stopping
            }
            DecisionResponse.Builder out = DecisionResponse.newBuilder().setGameId(r.getGameId()).setDecisionId(r.getDecisionId());
            if (combatPlayout && !valueNext && !inCombat(copyGame.getPhaseHandler())) {
                valueNext = true; // combat damage is over: the network values this request
            }
            if (turnPlayout && !valueNext && TURN_PLAYOUT_MAX_REQUESTS > 0 && turnPlayoutRequests >= TURN_PLAYOUT_MAX_REQUESTS
                    && (!TURN_PLAYOUT_CUT_QUIET || turnPlayoutRequests >= QUIET_WAIT_MAX || quiet(r.getType(), copyGame))) {
                if (TURN_PLAYOUT_CUT_QUIET && !quiet(r.getType(), copyGame)) {
                    count("turn playout: quiet wait over");
                }
                valueNext = true; // the playout's length is reached: the network values this request
            }
            if (valueNext && askedRoot && r.getCandidatesCount() > 0) {
                List<Integer> all = new ArrayList<>();
                for (int i = 0; i < r.getCandidatesCount(); i++) {
                    all.add(i);
                }
                List<Integer> stepCandidates = fitting(r, all, List.of());
                if (doneAllowed(r, List.of())) {
                    stepCandidates.add(-1);
                }
                if (!stepCandidates.isEmpty()) {
                    if (turnPlayout) {
                        // measurement: where the cap cuts (the network values a position with something unresolved or not)
                        count("turn playout: cut " + (quiet(r.getType(), copyGame) ? "quiet"
                            : copyGame.getStack().isEmpty() ? "inside an action" : "stack not empty"));
                    }
                    long tn = magicdosa.agent.Timing.start();
                    // the asked seat's own request only where it is the value (the root seat's, or the old view)
                    double v = r.getSeat() == rootSeat || !LEAF_ROOT_VIEW
                        ? leaf(net("cut").evaluate(CombatFeatures.attach(r, copyGame, session), stepCandidates, List.of()))
                        : Double.NaN;
                    leafValue = leafFor(r, session, copyGame, v, combatPlayout ? "combat" : playout() ? "playout"
                        : turnPlayout ? "turn-playout-cut" : "horizon");
                    magicdosa.agent.Timing.addHistogram("search.leafNetwork", tn);
                    throw new LeafReached();
                }
            }
            if (anchor != null && !askedRoot) {
                DecisionResponse replayed = replay(r, out);
                if (replayed != null) {
                    return replayed;
                }
            }
            if (!askedRoot && r.getSeat() != rootSeat) {
                // the other seat is asked before the root and the record has no answer (an anchored copy: counted with
                // its cause by notRecorded; an unanchored one: its triggers the copy puts on the stack first). The
                // policy head answers (2026-12-06 user decision), never the copy's Forge AI; without a model the
                // simulation fails.
                String type = r.getType().name().replace("DECISION_TYPE_", "");
                count("before the root: " + type);
                count("before the root, asked: " + type + " "
                    + r.getContext().getEnginePrompt() + (r.getContext().getChoiceKind().isEmpty() ? "" : " (" + r.getContext().getChoiceKind() + ")"));
                if (r.getCandidatesCount() == 0 || r.getConstraints().getMax() == 0) {
                    // nothing to choose from: the engine's own step, as in the real game (an intended delegation there)
                    count("before the root, no candidates, left to the engine: " + type);
                    delegate = true;
                    delegatedAt = magicdosa.agent.Timing.start();
                    return out.build();
                }
                if (playoutPolicy == null) {
                    count("before the root, no model to answer: " + type);
                    throw new IllegalStateException("before the root: the other seat's " + type
                        + " is not in the record and no model is loaded to answer it");
                }
                long tp = magicdosa.agent.Timing.start();
                List<Integer> chosen = playoutPolicy.decide(r).getChosenList();
                magicdosa.agent.Timing.addHistogram("search.beforeRootPolicy", tp);
                count("before the root, answered by the policy head: " + type);
                return out.addAllChosen(chosen).build();
            }
            boolean isRoot = !askedRoot;
            askedRoot = true;
            if (isRoot && CHECK_ROOT_OBSERVATION) {
                checkRootObservation(r);
            }
            if (isRoot) {
                PhaseHandler at = copyGame.getPhaseHandler();
                rootTurnAt = at.getTurn();
                rootPhaseAt = at.getPhase() == null ? 0 : at.getPhase().ordinal();
            } else if (!isRoot) {
                requests++;
            }
            if (!isRoot && (DELEGATED.contains(r.getType()) || r.getCandidatesCount() == 0)) {
                count("delegated " + r.getType().name().replace("DECISION_TYPE_", ""));
                delegate = true;
                delegatedAt = magicdosa.agent.Timing.start();
                return out.build();
            }
            if (!isRoot && (r.getType() == DecisionType.DECISION_TYPE_TRIGGER_ORDER
                    || r.getType() == DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT)) {
                count("asked " + r.getType().name().replace("DECISION_TYPE_", "")); // P3: no longer delegated here
            }
            SelectionConstraints c = r.getConstraints();
            if (!isRoot && combatPlayout) {
                combatRequests++;
                return fastAnswer(r, out, combatLeaf);
            }
            if (!isRoot && turnPlayout) {
                turnPlayoutRequests++;
                return fastAnswer(r, out, "policy");
            }
            if (!isRoot && chooser.outOfTree() && playout()) {
                return playoutAnswer(r, out);
            }
            if (!isRoot && chooser.outOfTree()) {
                // out of the tree every step is the rollout's: the loop below without the tree's keys (its first step
                // delegates the request), and from here on the copy's session builds nothing the rollout does not read
                session.quiet();
                if (c.getMax() > 0) {
                    List<Integer> all = new ArrayList<>();
                    for (int i = 0; i < r.getCandidatesCount(); i++) {
                        all.add(i);
                    }
                    List<Integer> fit = fitting(r, all, List.of());
                    if (fit.isEmpty() && !doneAllowed(r, List.of())) {
                        throw new IllegalStateException(r.getType() + ": no legal way to complete the selection");
                    }
                    if (!fit.isEmpty()) {
                        delegate = true;
                        delegatedAt = magicdosa.agent.Timing.start();
                    }
                }
                return out.build();
            }
            // the root decision's candidates are named by Forge card numbers (they must equal the real request's);
            // elsewhere by the copy's own entity IDs
            List<String> names = new ArrayList<>();
            for (Candidate k : r.getCandidatesList()) {
                names.add(isRoot ? rootKey(k, id -> rootName(session, copyGame, id))
                    : com.google.protobuf.TextFormat.shortDebugString(k));
            }
            // with reuse on the canonical key below replaces the information key
            // a node is one information set in every copy (audit G5): keyed and its actions named with the IDs renumbered
            boolean canonicalNode = !isRoot && reuse == TreeReuse.Mode.OFF && NODE_KEY_CANONICAL;
            long tk = magicdosa.agent.Timing.start();
            long tkSim = SimCost.ON ? System.nanoTime() : 0;
            String info;
            if (isRoot) {
                info = "root";
            } else if (reuse == TreeReuse.Mode.ON) {
                info = null;
            } else if (canonicalNode) {
                CanonicalKey.Canon canon;
                if (LazyHand.ON && r.getSeat() != rootSeat) {
                    // lazy hand: the other seat's node is the root seat's information set (its hidden cards left out)
                    Set<Long> hidden = hiddenObjects(r);
                    fixIfRead(r, hidden);
                    canon = CanonicalKey.publicNode(r, hidden);
                    if (LAZY_TRACE) {
                        // diagnosis: the same tree path giving another public key, and what differs
                        DecisionRequest pub = publicMessage(r, hidden);
                        String at = String.join("/", path);
                        String[] seen = publicKeysByPath.putIfAbsent(at, new String[] {canon.key()});
                        DecisionRequest first = publicMessagesByPath.putIfAbsent(at, pub);
                        if (seen != null && !seen[0].equals(canon.key()) && first != null && publicDiffsPrinted.getAndIncrement() < 8) {
                            System.out.println("lazy hand: public key differs at " + at + ": "
                                + magicdosa.agent.shadow.Fingerprint.diff(first, pub).stream().limit(8).toList());
                        }
                    }
                } else {
                    canon = CanonicalKey.node(r);
                }
                info = canon.key();
                if (IsMcts.SNAPSHOTS && Boolean.getBoolean("magicdosa.search.snapshotDebug")) {
                    SNAPSHOT_DEBUG.putIfAbsent(info, CanonicalKey.nodeMessage(r));
                }
                names.clear();
                names.addAll(canon.candidates());
                if (canon.outsideRefs() > 0) {
                    count("node key: candidates naming objects outside the key " + r.getType().name().replace("DECISION_TYPE_", ""));
                }
                if (SubtreeCarry.ON && r.getSeat() == rootSeat && !nodeSignatures.containsKey(info)) {
                    nodeSignatures.put(info, signature(r.getType(), names)); // subtree carry-over's L3 check
                    if (SubtreeCarry.DEBUG) {
                        nodeMessages.put(info, CanonicalKey.nodeMessage(r));
                    }
                }
                if (NODE_KEY_STATS) {
                    count("node key: tree request " + r.getType().name().replace("DECISION_TYPE_", "")
                        + (new java.util.HashSet<>(names).size() < names.size() ? " (merged names)" : ""));
                }
            } else {
                info = infoKey(r);
            }
            if (!isRoot) {
                magicdosa.agent.Timing.add("search.nodeKey", tk); // measurement: the key's cost, raw or canonical
                if (SimCost.ON) {
                    SimCost.netTime(2, System.nanoTime() - tkSim);
                }
            }
            if (!isRoot && reuse != TreeReuse.Mode.OFF) {
                CanonicalKey.Canon canon = CanonicalKey.of(r);
                if (reuse == TreeReuse.Mode.ON) {
                    // reuse: the tree is keyed in names a later search (another copy session) gives the same set too
                    info = canon.key();
                    names.clear();
                    names.addAll(canon.candidates());
                } else {
                    // measurement: the tree as without reuse, the canonical names beside it
                    Map<String, String> byName = new HashMap<>();
                    for (int i = 0; i < names.size(); i++) {
                        byName.put(names.get(i), canon.candidates().get(i));
                    }
                    canonKeys.put(info, canon.key());
                    if (TreeReuse.DEBUG && r.getSeat() == rootSeat) {
                        canonMessages.putIfAbsent(canon.key(), CanonicalKey.message(r));
                    }
                    canonActions.put(info, byName);
                }
            }
            List<Integer> remaining = new ArrayList<>();
            for (int i = 0; i < r.getCandidatesCount(); i++) {
                remaining.add(i);
            }
            if (isRoot) {
                // the root's candidates in the searched order, matched by name: cards from a hidden zone (a library
                // search) come in that zone's order, which is hidden and differs between the shadow and a copy
                remaining.sort(java.util.Comparator.comparingInt(i -> {
                    int at = rootNames.indexOf(names.get(i));
                    return at < 0 ? Integer.MAX_VALUE : at;
                }));
            }
            List<Integer> chosen = new ArrayList<>();
            boolean inTree = true;
            while (chosen.size() < c.getMax()) {
                List<Integer> fit = fitting(r, remaining, chosen);
                if (canonicalNode) {
                    // in canonical-name order: a copy lists the candidates in an order of its own (its entity IDs), and
                    // the order decides selection ties and rollout picks (search-health check, 2026-12-03 decision B)
                    fit = new ArrayList<>(fit);
                    fit.sort(java.util.Comparator.comparing(names::get));
                }
                boolean doneAllowed = doneAllowed(r, chosen);
                if (fit.isEmpty() && !doneAllowed) {
                    throw new IllegalStateException(r.getType() + ": no legal way to complete the selection");
                }
                if (fit.isEmpty()) {
                    break;
                }
                int pick = Chooser.ROLLOUT;
                if (inTree && SYMMETRIC_IN_TREE && !isRoot && !chooser.outOfTree() && fit.size() > 1) {
                    // prototype (branch cost 12-18, off by default): in the tree, candidates of one content name are one
                    // action, the first in canonical order stands for them (as the root arms do at the root)
                    java.util.Set<String> seenNames = new java.util.HashSet<>();
                    List<Integer> reps = new ArrayList<>();
                    List<String> contents = CanonicalKey.contentNames(r);
                    for (int i : fit) {
                        if (seenNames.add(contents.get(i))) {
                            reps.add(i);
                        }
                    }
                    if (reps.size() < fit.size()) {
                        count("prototype: symmetric candidates folded in the tree " + r.getType().name().replace("DECISION_TYPE_", ""));
                        fit = reps;
                    }
                }
                if (inTree) {
                    List<String> actions = stepActions(names, fit, doneAllowed);
                    // a step's information set: the decision's plus what is chosen so far, in order-free form unless
                    // the order is the answer (trigger order, scry and surveil order: P3, 2026-12-01)
                    List<Integer> sorted = new ArrayList<>(chosen);
                    if (!c.getOrdered()) {
                        sorted.sort(Integer::compare);
                    }
                    // canonical nodes and the root: the chosen candidates by name (a copy may list the candidates in
                    // another order; the root's names are the real request's, audit-search remark a)
                    String chosenKey = sorted.toString();
                    if (canonicalNode || isRoot) {
                        List<String> chosenNames = new ArrayList<>();
                        for (int i : chosen) {
                            chosenNames.add(names.get(i));
                        }
                        if (!c.getOrdered()) {
                            java.util.Collections.sort(chosenNames);
                        }
                        chosenKey = chosenNames.toString();
                    }
                    java.util.function.Supplier<float[]> priors = null;
                    if (policyPrior && leafNetwork != null && !(LazyHand.ON && r.getSeat() != rootSeat)) {
                        // (lazy hand: the other seat's public nodes keep the uniform prior, one deal's hand may not set it)
                        // the policy prior of a tree node (the root's later steps too; the root itself uses rootPriors), evaluated
                        // only when the search asks (a node without one yet)
                        List<Integer> stepCandidates = new ArrayList<>(fit);
                        if (doneAllowed) {
                            stepCandidates.add(-1);
                        }
                        List<Integer> chosenNow = List.copyOf(chosen);
                        priors = () -> net("tree prior").evaluate(CombatFeatures.attach(r, copyGame, session), stepCandidates,
                            chosenNow).priors();
                    }
                    if (KEY_TRACE != null) {
                        KEY_TRACE.accept(r.getSeat() + "|" + (chosen.isEmpty() ? info : info + "|" + chosenKey) + " -> " + actions);
                    }
                    if (SimCost.ON && !chooser.outOfTree()) {
                        long tm = System.nanoTime();
                        SimCost.kind(isRoot ? "root" : r.getSeat() == rootSeat ? "tree, root seat" : "tree, other seat",
                            r.getType().name().replace("DECISION_TYPE_", "") + (chosen.isEmpty() ? "" : " later step"),
                            decisionKind(r, fit, doneAllowed, actions));
                        SimCost.netTime(4, System.nanoTime() - tm); // the measurement's own cost, reported apart
                    }
                    if (chooser instanceof Tape tape && !isRoot && chosen.isEmpty()
                            && r.getType() == DecisionType.DECISION_TYPE_PRIORITY && !chooser.outOfTree() && !playout()
                            && !turnPlayout && !combatPlayout && !LazyHand.ON && tape.wantsSnapshot(info)) {
                        tape.pendingSnap = snapshot(this); // prototype (IsMcts.SNAPSHOTS): a later walk may resume here
                    }
                    pick = chooser.choose(new Decision(r.getSeat(), chosen.isEmpty() ? info : info + "|" + chosenKey, actions,
                        !chosen.isEmpty(), priors));
                    treeSteps++;
                    if (DEPTH_STATS && Boolean.getBoolean("magicdosa.search.debug") && chooser.outOfTree() && !isRoot
                            && r.getSeat() == rootSeat) {
                        // diagnosis only: the first request seen after this path, and what differs in a later one
                        DecisionRequest norm = magicdosa.agent.shadow.Fingerprint.normalise(
                            r.toBuilder().clearCandidates().clearConstraints().build());
                        DecisionRequest first = firstAfter.putIfAbsent(String.join("/", path), norm);
                        if (first != null && !first.equals(norm) && keyDiffsPrinted++ < 6) {
                            System.out.println("search debug: key differs after " + path + ": "
                                + magicdosa.agent.shadow.Fingerprint.diff(first, norm).stream().limit(6).toList());
                        }
                    }
                    if (pick >= 0 && pick < actions.size()) {
                        path.add(actions.get(pick));
                        if (isRoot) {
                            rootPathSteps = path.size(); // LazyHand: the root arm's part of the path
                        }
                    }
                    rootChosen |= isRoot;
                    if (HAND_LOG != null && !handLogExit && chooser.outOfTree()) {
                        handLogExit = true;
                        logHandAtExit();
                    }
                    if (turnPlayoutOn() && chooser.outOfTree() && copyGame.getPhaseHandler().getTurn() == rootTurnAt) {
                        // the walk left the tree inside the root seat's turn: the policy head plays on to the turn
                        // boundary, valued there as the horizon is (TURN_PLAYOUT)
                        turnPlayout = true;
                        if (policyPrior && priors != null) {
                            chooser.leafPriors(priors.get()); // the new node's prior, as a valued exit gives it
                        }
                        count("turn playout: tree exit " + r.getType().name().replace("DECISION_TYPE_", "")
                            + (inCombat(copyGame.getPhaseHandler()) ? " in combat" : ""));
                    } else if (leafNetwork != null && !playout() && chooser.outOfTree() && combatLeafOn()
                            && inCombat(copyGame.getPhaseHandler())) {
                        // the walk left the tree inside combat: played on until combat damage is over (COMBAT_LEAF)
                        combatPlayout = true;
                        count("combat leaf: tree exit in combat " + r.getType().name().replace("DECISION_TYPE_", ""));
                    } else if (leafNetwork != null && !playout() && chooser.outOfTree()) {
                        // the walk left the tree here: the network values this step instead of a rollout
                        if (inCombat(copyGame.getPhaseHandler())) {
                            count("tree exit in combat, valued there"); // measurement: the share it would change
                        }
                        List<Integer> stepCandidates = new ArrayList<>(fit);
                        if (doneAllowed) {
                            stepCandidates.add(-1);
                        }
                        long tn = magicdosa.agent.Timing.start();
                        double v = Double.NaN;
                        boolean lazyPublic = LazyHand.ON && r.getSeat() != rootSeat;
                        if (r.getSeat() == rootSeat || !LEAF_ROOT_VIEW || (policyPrior && !lazyPublic)) {
                            magicdosa.agent.model.Evaluator.Evaluation e =
                                net("exit").evaluate(CombatFeatures.attach(r, copyGame, session), stepCandidates, chosen);
                            v = leaf(e);
                            if (policyPrior && !lazyPublic) {
                                chooser.leafPriors(e.priors()); // the new node's prior, from this same evaluation
                            }
                        }
                        leafValue = leafFor(r, session, copyGame, v, "exit");
                        magicdosa.agent.Timing.addHistogram("search.leafNetwork", tn);
                        if (DEPTH_STATS) {
                            count("depth network: leaf seat " + (r.getSeat() == rootSeat ? "root's" : "other's") + " "
                                + r.getType().name().replace("DECISION_TYPE_", ""));
                        }
                        throw new LeafReached();
                    }
                    if (chooser.outOfTree() && !playout() && !combatPlayout && !turnPlayout) {
                        session.quiet(); // the walk left the tree at this decision
                    }
                    if (pick == Chooser.ROLLOUT) {
                        if (chosen.isEmpty() && playout()) {
                            return playoutAnswer(r, out);
                        }
                        if (chosen.isEmpty() && turnPlayout) {
                            turnPlayoutRequests++;
                            return fastAnswer(r, out, "policy");
                        }
                        if (chosen.isEmpty() && combatPlayout) {
                            combatRequests++;
                            return fastAnswer(r, out, combatLeaf);
                        }
                        if (chosen.isEmpty()) {
                            delegate = true; // Forge AI answers the whole request
                            delegatedAt = magicdosa.agent.Timing.start();
                            return out.build();
                        }
                        inTree = false;
                    }
                }
                if (!inTree) {
                    pick = rng.nextInt(fit.size() + (doneAllowed ? 1 : 0)); // rest of a step selection: at random
                }
                if (pick == fit.size()) {
                    break; // done
                }
                int idx = fit.get(pick);
                chosen.add(idx);
                remaining.remove(Integer.valueOf(idx));
            }
            if (isRoot && !rootChosen) {
                count("root request without a tree decision: " + r.getType().name().replace("DECISION_TYPE_", "") + " seat "
                    + r.getSeat() + " min " + c.getMin() + " max " + c.getMax() + " candidates " + r.getCandidatesCount());
            }
            return out.addAllChosen(chosen).build();
        }
    }

    /**
     * A decision's information set in the tree: the request without its candidates and constraints, and without the
     * objects whose identity the deciding seat does not know in a hand or a library. A copy keeps Forge's card numbers,
     * so a hidden card's entity ID follows the card a determinization dealt there: with those objects in the key, the
     * same information set got a new key in every determinization and the tree never grew below the root's children
     * (depth measurement, 2026-11-27). The zone sizes stay in the player states.
     */
    static String infoKey(DecisionRequest r) {
        return magicdosa.agent.shadow.Fingerprint.hash(infoMessage(r));
    }

    /** What {@link #infoKey} hashes. */
    static DecisionRequest infoMessage(DecisionRequest r) {
        DecisionRequest n = magicdosa.agent.shadow.Fingerprint.normalise(r.toBuilder().clearCandidates().clearConstraints().build());
        magicdosa.protocol.v1.Observation.Builder o = n.getObservation().toBuilder().clearObjects();
        for (magicdosa.protocol.v1.GameObject g : n.getObservation().getObjectsList()) {
            boolean hiddenZone = g.getZone() == magicdosa.protocol.v1.Zone.ZONE_HAND
                || g.getZone() == magicdosa.protocol.v1.Zone.ZONE_LIBRARY;
            if (!(hiddenZone && g.getOracleId().isEmpty() && !g.getToken())) {
                o.addObjects(g);
            }
        }
        return n.toBuilder().setObservation(o).build();
    }

    /** A step's actions: the fitting candidates' names, then "done" where the selection may stop. */
    static List<String> stepActions(List<String> names, List<Integer> fit, boolean doneAllowed) {
        List<String> actions = new ArrayList<>();
        for (int i : fit) {
            actions.add(names.get(i));
        }
        if (doneAllowed) {
            actions.add(DONE);
        }
        return actions;
    }

    /** The "done" action of a multi-select step. */
    public static final String DONE = "done";

    /** Whether a selection with these constraints may stop with "done" after {@code chosen} picks. */
    static boolean doneAllowed(DecisionRequest r, List<Integer> chosen) {
        SelectionConstraints c = r.getConstraints();
        return chosen.size() >= c.getMin() && complete(r, chosen) && !(c.getMin() == 1 && c.getMax() == 1);
    }

    /**
     * Whether the request leaves nothing to choose: one candidate that must be chosen (priority with one candidate, or a
     * selection of at least one from one that fits). Such a decision is answered without search (single candidate).
     */
    /**
     * Measurement only ({@link SimCost}): forced (one action), symmetric (every fitting candidate has one content name
     * and stopping is not an option), partly symmetric (fewer content names than actions), or a real choice.
     */
    static String decisionKind(DecisionRequest r, List<Integer> fit, boolean doneAllowed, List<String> actions) {
        if (new java.util.HashSet<>(actions).size() <= 1) {
            return "forced";
        }
        java.util.Set<String> names = new java.util.HashSet<>();
        List<String> all = CanonicalKey.contentNames(r);
        for (int i : fit) {
            names.add(all.get(i));
        }
        int classes = names.size() + (doneAllowed ? 1 : 0);
        return classes <= 1 ? "symmetric" : classes < actions.size() ? "partly" : "choice";
    }

    /**
     * Prototype, measurement switch (branch cost 2026-12-18, {@code -Dmagicdosa.search.symmetricInTree=true}; off by
     * default, not in SearchRun): below the root, a tree step offers one action per content name.
     */
    public static boolean SYMMETRIC_IN_TREE = Boolean.getBoolean("magicdosa.search.symmetricInTree");

    // ---- prototype: resuming from snapshots (branch cost §4.1, 2026-12-18; IsMcts.SNAPSHOTS, off by default) ----

    /** A tree decision one deal's simulations met, and the copy kept where it was asked (null: none). */
    private static final class TNode {
        final Decision d;
        Snapshot snap;
        final Map<Integer, TNode> next = new HashMap<>();

        TNode(Decision d) {
            // without the prior's supplier: it would hold the simulation's whole copy
            this.d = new Decision(d.seat(), d.infoKey(), d.actions(), d.continuation(), null);
        }
    }

    /** One deal's decisions in the tree so far, by the walk's answers. */
    private static final class DealTrie {
        TNode root;
        int snapshots;
        /** Root picks each arm's simulations took: an arm's copies are freed after its group's last simulation. */
        final Map<String, Set<Integer>> armPicks = new HashMap<>();

        /** Drops the copies kept below the root under the arm's picks (no later walk of that arm resumes there). */
        int free(String arm) {
            Set<Integer> armRoot = armPicks.remove(arm);
            int freed = 0;
            if (armRoot == null || root == null) {
                return freed;
            }
            List<TNode> todo = new ArrayList<>();
            for (int pick : armRoot) {
                TNode n = root.next.get(pick);
                if (n != null) {
                    todo.add(n);
                }
            }
            while (!todo.isEmpty()) {
                TNode n = todo.remove(todo.size() - 1);
                if (n.snap != null) {
                    n.snap.session().stopListening();
                    n.snap = null;
                    snapshots--;
                    freed++;
                }
                todo.addAll(n.next.values());
            }
            return freed;
        }
    }

    /** Snapshots one deal keeps at most (memory). */
    private static final int SNAPSHOTS_PER_DEAL = Integer.getInteger("magicdosa.search.snapshotsPerDeal", 64);

    /** A copy paused at a priority request inside the tree, its session (synced) and the client's state there. */
    private record Snapshot(Game game, ForgeGameSession session, List<String> path, int rootPathSteps, int treeSteps,
                            int requests, int rootTurnAt, int rootPhaseAt, int loopRootTurn, List<Object[]> trace,
                            byte[] forgeRandom) {
        /** Forge's random as it stood at the kept request: the resumed play goes on with the same draws. */
        java.util.Random random() {
            try (java.io.ObjectInputStream in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(forgeRandom))) {
                return (java.util.Random) in.readObject();
            } catch (java.io.IOException | ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }

        void restore(Client c) {
            c.askedRoot = true;
            c.rootChosen = true;
            c.path.addAll(path);
            c.rootPathSteps = rootPathSteps;
            c.treeSteps = treeSteps;
            c.requests = requests - 1; // the kept request is asked again, and counted again
            c.rootTurnAt = rootTurnAt;
            c.rootPhaseAt = rootPhaseAt;
            c.loopRootTurn = loopRootTurn;
            c.traceLog.addAll(trace);
            CopyDecisionTrace t = COPY_DECISION_TRACE;
            if (t != null) {
                for (Object[] e : trace) { // the measurement sees the prefix it would have seen
                    t.accept((DecisionRequest) e[0], (DecisionResponse) e[1], (String) e[2], null, null);
                }
            }
        }
    }

    private final Map<Long, DealTrie> tries = new HashMap<>();
    private int trieRound = -1;

    @Override
    public Simulation determinize(SplittableRandom dealRng, long dealKey, SplittableRandom playRng) {
        // grouped deals with and without snapshots take the same path (the walk replays the deal's known decisions);
        // only IsMcts.SNAPSHOTS keeps copies to resume from
        int round = (int) (dealKey >>> 32);
        if (round != trieRound) {
            tries.clear(); // a deal is never drawn again in a later round
            trieRound = round;
        }
        DealTrie trie = tries.computeIfAbsent(dealKey, k -> new DealTrie());
        boolean keep = IsMcts.snapshotsWanted;
        String arm = IsMcts.snapshotArm;
        return chooser -> resume(trie, dealRng, playRng, chooser, keep, arm);
    }

    /**
     * The walk first goes down the deal's decisions already met (the chooser answering as in a full replay); the
     * simulation then starts from the deepest kept copy on that path, the answers below it replayed by the tape.
     */
    /** Snapshot prototype: the group's last simulation plays on the kept copy instead of a copy of it (default on). */
    static boolean CONSUME_LAST = !"false".equals(System.getProperty("magicdosa.search.snapshotConsume"));

    private double resume(DealTrie trie, SplittableRandom dealRng, SplittableRandom playRng, Chooser chooser, boolean keep,
                          String arm) {
        Tape[] played = new Tape[1];
        try {
            return resume(trie, dealRng, playRng, chooser, keep, played);
        } finally {
            Tape tape = played[0];
            if (arm != null && tape != null) {
                Integer rootPick = !tape.walkPicks.isEmpty() ? tape.walkPicks.get(0) : tape.rootPick;
                if (rootPick != null) {
                    trie.armPicks.computeIfAbsent(arm, k -> new HashSet<>()).add(rootPick);
                }
                if (!keep) {
                    // memory: otherwise every arm's copies live until the halving round ends
                    for (int i = trie.free(arm); i > 0; i--) {
                        count("snapshot: freed after its group's last simulation");
                    }
                }
            }
        }
    }

    private double resume(DealTrie trie, SplittableRandom dealRng, SplittableRandom playRng, Chooser chooser, boolean keep,
                          Tape[] played) {
        List<TNode> visited = new ArrayList<>();
        List<Integer> picks = new ArrayList<>();
        for (TNode at = trie.root; at != null && !chooser.outOfTree(); ) {
            int idx = chooser.choose(at.d);
            visited.add(at);
            picks.add(idx);
            at = at.next.get(idx);
        }
        int from = -1;
        for (int i = 0; i < visited.size(); i++) {
            if (visited.get(i).snap != null) {
                from = i;
            }
        }
        Tape tape = new Tape(chooser, trie);
        played[0] = tape;
        tape.walkPicks = picks;
        tape.keep = keep;
        int start = Math.max(from, 0);
        for (int i = start; i < visited.size(); i++) {
            tape.expected.add(visited.get(i).d);
            tape.picks.add(picks.get(i));
        }
        if (from > 0) {
            tape.parent = visited.get(from - 1);
            tape.parentIdx = picks.get(from - 1);
        }
        boolean debug = Boolean.getBoolean("magicdosa.search.snapshotDebug");
        if (from < 0) {
            count("snapshot: none on the path, replayed from the root " + visited.size());
            Simulation s = determinize(dealRng, playRng);
            double v = s.play(tape);
            if (debug) {
                System.out.println("snapshot sim " + trieRound + " " + Long.toHexString(trie.hashCode()) + " from -1 picks " + picks + " value " + v + " path " + tape.trail);
            }
            return v;
        }
        count("snapshot: resumed below the root at tree step " + from);
        Snapshot snap = visited.get(from).snap;
        tape.resumed = true;
        long tc = SimCost.ON ? System.nanoTime() : 0;
        Game copy;
        if (!keep && CONSUME_LAST) {
            // the group's last simulation: no later walk of this arm and deal comes, and other arms part at the root, so
            // it plays on the kept copy itself (one copy fewer); the kept session stops following that game
            visited.get(from).snap = null;
            snap.session().stopListening();
            copy = snap.game();
            count("snapshot: consumed by the group's last simulation");
        } else {
            GameCopier copier = new GameCopier(snap.game()).withStack(true).withSideboards(fromSideboard());
            copy = copier.makeCopy();
            copy.AI_TIMEOUT = 600;
            PhaseState.copy(snap.game(), copy, copier);
            if (copy.getStack().size() != snap.game().getStack().size()) {
                throw new IllegalStateException("snapshot: stack not copied");
            }
        }
        long ts = SimCost.ON ? System.nanoTime() : 0;
        if (SimCost.ON) {
            SimCost.sim(ts - tc, 0); // measurement only: the resumed simulation's copy
        }
        try {
            double v = play(copy, tape, playRng, snap);
            if (debug) {
                System.out.println("snapshot sim " + trieRound + " " + Long.toHexString(trie.hashCode()) + " from " + from + " picks " + picks + " value " + v + " path " + tape.trail);
            }
            return v;
        } finally {
            if (SimCost.ON) {
                SimCost.simEnd(System.nanoTime() - ts, lastSetupNs);
            }
        }
    }

    /** The copy as it stands at the client's request (a priority request inside the tree), for later walks. */
    private Snapshot snapshot(Client c) {
        long t0 = System.nanoTime();
        Game from = c.copyGame;
        GameCopier copier = new GameCopier(from).withStack(true).withSideboards(fromSideboard());
        Game g = copier.makeCopy();
        g.AI_TIMEOUT = 600;
        PhaseState.copy(from, g, copier);
        if (g.getStack().size() != from.getStack().size()) {
            throw new IllegalStateException("snapshot: stack not copied");
        }
        ForgeGameSession s = new ForgeGameSession(g, matchId, gameNumber, decks, gamesWon.clone(), Set.of(0, 1), NO_CLIENT,
            keys, LogSink.DISCARD, Mode.MODE_TRAINING, 0L);
        s.recordProtocol(c.session.recordProtocol());
        s.attachToCopy();
        s.inheritIdOrder(c.session);
        if (INHERIT_KNOWLEDGE) {
            s.inheritKnowledge(c.session);
        }
        if (root.getObservation().getMatch().hasClock()) {
            s.fixMatchClock(root.getObservation().getMatch().getClock());
        }
        s.observe(rootSeat); // takes in what it inherited, so a copy of this copy can inherit it in turn
        count("snapshot: taken");
        SNAPSHOT_NANOS.add(System.nanoTime() - t0);
        java.io.ByteArrayOutputStream random = new java.io.ByteArrayOutputStream();
        try (java.io.ObjectOutputStream out = new java.io.ObjectOutputStream(random)) {
            out.writeObject(ForgeRandom.current());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return new Snapshot(g, s, List.copyOf(c.path), c.rootPathSteps, c.treeSteps, c.requests, c.rootTurnAt,
            c.rootPhaseAt, c.loopRootTurn, List.copyOf(c.traceLog), random.toByteArray());
    }

    /** Diagnosis only (-Dmagicdosa.search.snapshotDebug): each node key's canonical message. */
    private static final Map<String, com.google.protobuf.Message> SNAPSHOT_DEBUG = new java.util.concurrent.ConcurrentHashMap<>();

    /** Measurement only: time spent taking snapshots (prototype). */
    public static final java.util.concurrent.atomic.LongAdder SNAPSHOT_NANOS = new java.util.concurrent.atomic.LongAdder();

    private static final magicdosa.adapter.forge.DecisionClient NO_CLIENT = new magicdosa.adapter.forge.DecisionClient() {
        @Override
        public magicdosa.protocol.v1.HelloReply hello(magicdosa.protocol.v1.Hello hello) {
            throw new IllegalStateException("a snapshot's session never plays");
        }

        @Override
        public void send(magicdosa.protocol.v1.AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new IllegalStateException("a snapshot's session never plays");
        }
    };

    /**
     * The chooser of a simulation of a kept deal: answers the decisions the walk already took (the replayed part) from
     * the tape, the rest from the walk; records the deal's decisions in its trie and attaches the snapshots taken.
     */
    private final class Tape implements Chooser {
        final Chooser real;
        final DealTrie trie;
        final List<Decision> expected = new ArrayList<>();
        final List<Integer> picks = new ArrayList<>();
        int pos;
        TNode parent;
        int parentIdx;
        Snapshot pendingSnap;
        /** Diagnosis: the simulation started from a kept copy. */
        boolean resumed;
        /** Whether this simulation keeps copies ({@link IsMcts#snapshotsWanted}). */
        boolean keep = true;
        /** The virtual walk's picks (its first is the root pick when the trie had a root). */
        List<Integer> walkPicks = List.of();
        /** The root pick when this simulation asked the root itself. */
        Integer rootPick;
        /** Diagnosis: every answer this simulation's chooser gave after the virtual walk. */
        final List<String> trail = new ArrayList<>();

        Tape(Chooser real, DealTrie trie) {
            this.real = real;
            this.trie = trie;
        }

        boolean replaying() {
            return pos < picks.size();
        }

        private TNode target() {
            return parent == null ? trie.root : parent.next.get(parentIdx);
        }

        /** Whether the decision about to be asked has no copy kept yet (and the deal may keep one more). */
        boolean wantsSnapshot(String info) {
            TNode n = target();
            return IsMcts.SNAPSHOTS && keep && trie.snapshots < SNAPSHOTS_PER_DEAL && (n == null || n.snap == null || !n.d.infoKey().equals(info));
        }

        @Override
        public int choose(Decision d) {
            boolean inTree = replaying() || !real.outOfTree();
            int idx;
            if (replaying()) {
                Decision e = expected.get(pos);
                if (!e.infoKey().equals(d.infoKey()) || !e.actions().equals(d.actions())) {
                    count("problem: snapshot: a replayed decision differs");
                    if (Boolean.getBoolean("magicdosa.search.snapshotDebug")) {
                        System.out.println("snapshot debug: replay " + pos + "/" + picks.size() + (resumed ? " resumed" : " from the root")
                            + "\n  kept " + e.infoKey() + " " + e.actions() + "\n  now  " + d.infoKey() + " " + d.actions());
                        com.google.protobuf.Message k = SNAPSHOT_DEBUG.get(e.infoKey().split("\\|")[0]);
                        com.google.protobuf.Message n = SNAPSHOT_DEBUG.get(d.infoKey().split("\\|")[0]);
                        if (k != null && n != null) {
                            System.out.println("  diff " + magicdosa.agent.shadow.Fingerprint.diff(k, n).stream().limit(12).toList());
                            for (com.google.protobuf.Message m : List.of(k, n)) {
                                StringBuilder sb = new StringBuilder("  effects");
                                for (var fd : m.getDescriptorForType().getFields()) {
                                    if (fd.getName().equals("observation")) {
                                        com.google.protobuf.Message o = (com.google.protobuf.Message) m.getField(fd);
                                        var ef = o.getDescriptorForType().findFieldByName("effects");
                                        for (int i = 0; i < o.getRepeatedFieldCount(ef); i++) {
                                            sb.append("\n    ").append(o.getRepeatedField(ef, i).toString().replace("\n", " "));
                                        }
                                    }
                                }
                                System.out.println(sb);
                            }
                        }
                    }
                    throw new IllegalStateException("snapshot: a replayed decision differs");
                }
                idx = picks.get(pos++);
            } else {
                idx = real.choose(d);
            }
            if (Boolean.getBoolean("magicdosa.search.snapshotDebug")) {
                trail.add(idx + (inTree ? "" : "o"));
            }
            if (inTree) {
                TNode n = target();
                if (n == null || !n.d.infoKey().equals(d.infoKey()) || !n.d.actions().equals(d.actions())) {
                    if (n != null) {
                        count("snapshot: the deal's decisions branch anew (another realisation)");
                    }
                    n = new TNode(d);
                    if (parent == null) {
                        trie.root = n;
                    } else {
                        parent.next.put(parentIdx, n);
                    }
                }
                if (parent == null) {
                    rootPick = idx;
                }
                if (pendingSnap != null && n.snap == null) {
                    n.snap = pendingSnap;
                    trie.snapshots++;
                }
                pendingSnap = null;
                parent = n;
                parentIdx = idx;
            }
            return idx;
        }

        @Override
        public boolean outOfTree() {
            return !replaying() && real.outOfTree();
        }

        @Override
        public void leafPriors(float[] priors) {
            real.leafPriors(priors);
        }
    }

    public static boolean forced(DecisionRequest r) {
        if (r.getCandidatesCount() != 1) {
            return false;
        }
        if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY) {
            return true;
        }
        return r.getConstraints().getMax() >= 1 && !mayStop(r, List.of()) && fitting(r, List.of(0), List.of()).size() == 1;
    }

    /**
     * Whether the only legal answer is the empty selection: no candidate fits and stopping is allowed (12-07, G7: one
     * creature that could block only a menace attacker, which needs two). Nothing to choose, like {@link #forced}: a
     * search would fail every simulation, since the copy's engine does not ask a decision without a legal choice.
     */
    public static boolean nothingFits(DecisionRequest r) {
        if (r.getType() == DecisionType.DECISION_TYPE_PRIORITY || r.getCandidatesCount() == 0) {
            return false;
        }
        List<Integer> all = new java.util.ArrayList<>();
        for (int i = 0; i < r.getCandidatesCount(); i++) {
            all.add(i);
        }
        return mayStop(r, List.of()) && fitting(r, all, List.of()).isEmpty();
    }

    /** {@link #doneAllowed}, for the answer's own steps. */
    public static boolean mayStop(DecisionRequest r, List<Integer> chosen) {
        return chosen.size() >= r.getConstraints().getMin() && complete(r, chosen);
    }

    /** {@link #fitting}, for the answer's own steps. */
    public static List<Integer> fits(DecisionRequest r, List<Integer> remaining, List<Integer> chosen) {
        return fitting(r, remaining, chosen);
    }

    /**
     * Pair candidates (attack, block) still within their objects' limits; every other candidate. An object with a
     * minimum (menace: "two or more blockers") is completed before anything else is picked, and is started only when
     * enough fitting pairs remain to complete it, so a selection never dead-ends below a minimum (12-02: the shadow's
     * fill blocked Moonshadow with one creature and Forge refused it; in the tree the same dead end was "search failed").
     * Every legal selection is still reachable: its pairs only come in another order.
     */
    static List<Integer> fitting(DecisionRequest r, List<Integer> remaining, List<Integer> chosen) {
        Map<Long, Integer> max = new HashMap<>();
        Map<Long, Integer> min = new HashMap<>();
        for (PairLimit l : r.getConstraints().getPairLimitsList()) {
            if (l.getMax() > 0) {
                max.put(l.getId(), l.getMax());
            }
            if (l.getMinIfAny() > 1) {
                min.put(l.getId(), l.getMinIfAny());
            }
        }
        if (max.isEmpty() && min.isEmpty()) {
            return new ArrayList<>(remaining);
        }
        Map<Long, Integer> uses = uses(r, chosen);
        List<Integer> out = new ArrayList<>();
        for (int i : remaining) {
            boolean ok = true;
            for (long id : pairIds(r.getCandidates(i))) {
                Integer m = max.get(id);
                ok &= m == null || uses.getOrDefault(id, 0) < m;
            }
            if (ok) {
                out.add(i);
            }
        }
        if (min.isEmpty()) {
            return out;
        }
        // an object below its minimum: only the pairs that complete it
        for (Map.Entry<Long, Integer> e : min.entrySet()) {
            int u = uses.getOrDefault(e.getKey(), 0);
            if (u > 0 && u < e.getValue()) {
                List<Integer> completing = new ArrayList<>();
                for (int i : out) {
                    if (pairIds(r.getCandidates(i)).contains(e.getKey())) {
                        completing.add(i);
                    }
                }
                return completing;
            }
        }
        // starting an object with a minimum: only when enough fitting pairs with it remain (each pair uses another
        // partner, and partners are not taken by other pairs while it is being completed)
        List<Integer> startable = new ArrayList<>();
        for (int i : out) {
            boolean ok = true;
            for (long id : pairIds(r.getCandidates(i))) {
                Integer m = min.get(id);
                if (m != null && uses.getOrDefault(id, 0) == 0) {
                    int with = 0;
                    for (int j : out) {
                        with += pairIds(r.getCandidates(j)).contains(id) ? 1 : 0;
                    }
                    ok &= with >= m;
                }
            }
            if (ok) {
                startable.add(i);
            }
        }
        return startable;
    }

    /** Whether a selection may stop here: every required object is in a pair, every used object has its minimum. */
    static boolean complete(DecisionRequest r, List<Integer> chosen) {
        Map<Long, Integer> uses = uses(r, chosen);
        for (long id : r.getConstraints().getRequiredIdsList()) {
            if (uses.getOrDefault(id, 0) == 0) {
                return false;
            }
        }
        for (PairLimit l : r.getConstraints().getPairLimitsList()) {
            int u = uses.getOrDefault(l.getId(), 0);
            if (u > 0 && u < l.getMinIfAny()) {
                return false;
            }
        }
        return true;
    }

    private static Map<Long, Integer> uses(DecisionRequest r, List<Integer> chosen) {
        Map<Long, Integer> uses = new HashMap<>();
        for (int i : chosen) {
            for (long id : pairIds(r.getCandidates(i))) {
                uses.merge(id, 1, Integer::sum);
            }
        }
        return uses;
    }

    private static List<Long> pairIds(Candidate c) {
        if (c.hasAttack()) {
            List<Long> out = new ArrayList<>(List.of(c.getAttack().getAttackerId()));
            if (c.getAttack().getDefender().hasEntityId()) {
                out.add(c.getAttack().getDefender().getEntityId());
            }
            return out;
        }
        if (c.hasBlock()) {
            return List.of(c.getBlock().getBlockerId(), c.getBlock().getAttackerId());
        }
        return List.of();
    }

    /**
     * The phase handler's priority state, which {@code devModeSet} in the copier resets to the active player: the copy
     * must give priority to whoever has it in the shadow (the root seat), with the same first-priority player.
     */
    static final class PhaseState {
        private static final Field PRIORITY = field("pPlayerPriority");
        private static final Field FIRST = field("pFirstPriority");
        private static final Field GIVE = field("givePriorityToPlayer");

        private static Field field(String name) {
            try {
                Field f = PhaseHandler.class.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        /**
         * A combat declaration root: the shadow waits inside the declaration (a turn-based action at the start of the
         * step), which a copy cannot resume. The copy goes back to the step before, with first priority on the other
         * seat and none given, so Forge's loop moves on at once and starts the step again (the combat itself is copied:
         * no attackers yet for an attack root, the attackers for a block root).
         */
        static void rewindToDeclaration(Game copy) {
            PhaseHandler ph = copy.getPhaseHandler();
            forge.game.phase.PhaseType step = ph.getPhase();
            forge.game.phase.PhaseType before = step == forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS
                ? forge.game.phase.PhaseType.COMBAT_BEGIN : forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS;
            Player active = ph.getPlayerTurn();
            ph.devModeSet(before, active, false, ph.getTurn());
            try {
                PRIORITY.set(ph, active);
                FIRST.set(ph, active.getWeakestOpponent());
                GIVE.setBoolean(ph, false);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * The cleanup discard root ({@link #cleanupDiscard}): the shadow waits inside the cleanup step's first turn-based
         * action (discard to hand size, CR 514.1), before damage wears off and "until end of turn" effects end. The copy
         * goes back to the end step with priority passed and none given, so Forge's loop ends it at once (its end
         * handling only empties mana pools, already empty) and starts the cleanup step again, which asks the discard.
         */
        static void rewindToCleanup(Game copy) {
            PhaseHandler ph = copy.getPhaseHandler();
            if (ph.getPhase() != forge.game.phase.PhaseType.CLEANUP) {
                throw new IllegalStateException("cleanup discard root outside the cleanup step: " + ph.getPhase());
            }
            Player active = ph.getPlayerTurn();
            ph.devModeSet(forge.game.phase.PhaseType.END_OF_TURN, active, false, ph.getTurn());
            try {
                PRIORITY.set(ph, active);
                FIRST.set(ph, active.getWeakestOpponent());
                GIVE.setBoolean(ph, false);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        static void copy(Game from, Game to, GameCopier copier) {
            PhaseHandler a = from.getPhaseHandler();
            PhaseHandler b = to.getPhaseHandler();
            try {
                PRIORITY.set(b, copier.find((Player) PRIORITY.get(a)));
                FIRST.set(b, copier.find((Player) FIRST.get(a)));
                GIVE.setBoolean(b, GIVE.getBoolean(a));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
