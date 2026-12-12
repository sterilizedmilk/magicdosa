package magicdosa.agent.search;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Measurement only (search-efficiency study 2026-12-12): what each simulation of one search did. A tool sets
 * {@link #ACTIVE} around a search it runs on its own thread and reads {@link #sims} afterwards; null in play, and then
 * every hook is a single null check. Nothing here is read by a decision.
 * <ul>
 *   <li>the deal: the other seat's dealt hand, its instant-speed cards, and at the root the unseen pool and the other
 *       seat's untapped mana sources;</li>
 *   <li>what the other seat did before the leaf (spells cast and abilities activated, from Forge's events, so Forge AI's
 *       own play out of the tree counts too; blockers declared), and which dealt hand cards left the hand;</li>
 *   <li>wall time per part: root copy, deal, re-running the tree path (play start to the tree exit), the new step and the
 *       out-of-tree play to the leaf, and the network's evaluations by caller.</li>
 * </ul>
 */
public final class SearchProbe {
    /** The probe of the search running now; null in play. */
    public static volatile SearchProbe ACTIVE;

    /** One simulation. Times are System.nanoTime marks (0 when not reached). */
    public static final class Sim {
        public String arm;
        public int round = -1;
        public int indexInRound = -1;
        public long tBegin;
        public long tCopied;
        public long tDealt;
        public long tPlay;
        /** The walk reached the root decision (after a turn-start anchor's replay to the root). */
        public long tRoot;
        Game copy;
        int oppSeatAt;
        public long tExit;
        public long tEnd;
        /** Network nanos by part: while still in the tree (priors of tree nodes, cut), at the exit / leaf, other. */
        public long netTree;
        public long netLeaf;
        public long netOther;
        public int netCalls;
        public int treeSteps = -1;
        public boolean created;
        public double value = Double.NaN;
        public String failure;
        public String leafKind = "";
        /** The other seat's dealt hand: names, "*" marking an instant-speed card. */
        public final List<String> oppHand = new ArrayList<>();
        public int oppHandInstant;
        final Set<Integer> oppHandIds = new HashSet<>();
        /** The other seat's actions before the leaf, in order ("cast X [hand]", "activated X", "blocked 2"). */
        public final List<String> oppActions = Collections.synchronizedList(new ArrayList<>());
        /** Of those: spells or abilities whose card was in the dealt hand. */
        public int oppHiddenActions;
        public int oppCasts;
        public int oppActivations;
        public int oppBlocks;
        /** Dealt hand cards out of the other seat's hand at the leaf, by where they are. */
        public final List<String> hiddenLeft = new ArrayList<>();
        /** Each dealt hand card's first move out of the hand, "name->zone" (Stack: cast; Exile: often a pitch cost). */
        public final List<String> handMoves = Collections.synchronizedList(new ArrayList<>());
        final Set<Integer> moved = new HashSet<>();
        /** Times the other seat held priority before the leaf (each a Forge AI decision that reads its whole hand). */
        public int oppPriority;
        /** Lands the other seat played (from its hand). */
        public int oppLands;
        /** Spells the root seat cast (names; a discard / reveal spell looks at the dealt hand). */
        public final List<String> rootCasts = Collections.synchronizedList(new ArrayList<>());
    }

    public final List<Sim> sims = new ArrayList<>();
    Sim cur;
    /** Root: the other seat, its untapped mana sources, the unseen pool (other seat's hand + library slots dealt). */
    public int oppSeat = -1;
    public int oppUntappedMana = -1;
    public int oppHandSize = -1;
    public int poolSize = -1;
    public int poolInstant = -1;
    public final List<String> poolInstantNames = new ArrayList<>();
    public String rootTurnOwner = "";
    public String rootPhase = "";

    static Sim current() {
        SearchProbe p = ACTIVE;
        return p == null ? null : p.cur;
    }

    /** IsMcts: a simulation starts. */
    static void begin(String arm, int round, int indexInRound) {
        SearchProbe p = ACTIVE;
        if (p == null) {
            return;
        }
        Sim s = new Sim();
        s.arm = arm;
        s.round = round;
        s.indexInRound = indexInRound;
        s.tBegin = System.nanoTime();
        p.cur = s;
        p.sims.add(s);
    }

    /** IsMcts: the simulation's value (or failure) and its tree steps. */
    static void end(double value, int treeSteps, boolean created, String failure) {
        Sim s = current();
        if (s == null) {
            return;
        }
        s.tEnd = System.nanoTime();
        s.value = value;
        s.treeSteps = treeSteps;
        s.created = created;
        s.failure = failure;
        ACTIVE.cur = null;
    }

    static void exit() {
        Sim s = current();
        if (s != null && s.tExit == 0) {
            s.tExit = System.nanoTime();
        }
    }

    static void leaf(String kind) {
        Sim s = current();
        if (s != null) {
            s.leafKind = s.leafKind.isEmpty() ? kind : s.leafKind + "+" + kind;
        }
    }

    static void copied() {
        Sim s = current();
        if (s != null) {
            s.tCopied = System.nanoTime();
        }
    }

    static boolean instantSpeed(Card c) {
        return c.isInstant() || c.hasKeyword(forge.game.keyword.Keyword.FLASH);
    }

    /** ForgeSearchGame.deal, once per search: the other seat's unseen pool (cards it deals among hand and library). */
    static void pool(int seat, List<Card> pool) {
        SearchProbe p = ACTIVE;
        if (p == null || p.poolSize >= 0) {
            return;
        }
        p.poolSize = pool.size();
        p.poolInstant = 0;
        for (Card c : pool) {
            if (instantSpeed(c)) {
                p.poolInstant++;
                p.poolInstantNames.add(c.getName());
            }
        }
    }

    /** ForgeSearchGame.determinize after the deal: root facts (first time), the other seat's dealt hand, the listener. */
    static void dealt(Game source, Game copy, int rootSeat) {
        SearchProbe p = ACTIVE;
        Sim s = p == null ? null : p.cur;
        if (s == null) {
            return;
        }
        s.tDealt = System.nanoTime();
        s.copy = copy;
        s.oppSeatAt = 1 - rootSeat;
        copy.subscribeToEvents(new Listener(s, copy.getRegisteredPlayers().get(1 - rootSeat).getView()));
    }

    /**
     * IsMcts: the walk reached the root decision (a copy from a turn-start anchor first replays the recorded steps up to
     * the root). Root facts (first time), the other seat's hand as dealt and held at the root; events count from here.
     */
    static void rootReached() {
        SearchProbe p = ACTIVE;
        Sim s = p == null ? null : p.cur;
        if (s == null || s.copy == null || s.tRoot != 0) {
            return;
        }
        s.tRoot = System.nanoTime();
        Game copy = s.copy;
        Player po = copy.getRegisteredPlayers().get(s.oppSeatAt);
        if (p.oppSeat < 0) {
            p.oppSeat = s.oppSeatAt;
            int mana = 0;
            for (Card c : po.getCardsIn(ZoneType.Battlefield)) {
                if (c.isUntapped() && !c.getManaAbilities().isEmpty()) {
                    mana++;
                }
            }
            p.oppUntappedMana = mana;
            p.oppHandSize = po.getCardsIn(ZoneType.Hand).size();
            p.rootTurnOwner = copy.getPhaseHandler().getPlayerTurn() == po ? "opp" : "root";
            p.rootPhase = String.valueOf(copy.getPhaseHandler().getPhase());
        }
        for (Card c : po.getCardsIn(ZoneType.Hand)) {
            boolean i = instantSpeed(c);
            s.oppHand.add(c.getName() + (i ? "*" : "") + "(" + c.getCMC() + ")");
            s.oppHandIds.add(c.getId());
            s.oppHandInstant += i ? 1 : 0;
        }
    }

    static void playStart() {
        Sim s = current();
        if (s != null) {
            s.tPlay = System.nanoTime();
        }
    }

    /** ForgeSearchGame, the simulation over (leaf or end): dealt hand cards that left the other seat's hand. */
    static void leafState(Game copy) {
        Sim s = current();
        if (s == null) {
            return;
        }
        s.copy = null;
        for (int id : s.oppHandIds) {
            Card c = copy.findById(id);
            if (c == null) {
                s.hiddenLeft.add("gone");
            } else if (!c.isInZone(ZoneType.Hand)) {
                s.hiddenLeft.add(c.getName() + "->" + (c.getZone() == null ? "?" : c.getZone().getZoneType()));
            }
        }
    }

    /** The network as {@code caller} asks it, timed into the current simulation. */
    static magicdosa.agent.model.Evaluator timed(String caller, magicdosa.agent.model.Evaluator e) {
        if (ACTIVE == null) {
            return e;
        }
        return new magicdosa.agent.model.Evaluator() {
            @Override
            public Evaluation evaluate(magicdosa.protocol.v1.DecisionRequest request, List<Integer> candidates,
                                       List<Integer> chosen) {
                long t = System.nanoTime();
                try {
                    return e.evaluate(request, candidates, chosen);
                } finally {
                    Sim s = current();
                    if (s != null) {
                        long d = System.nanoTime() - t;
                        s.netCalls++;
                        if (caller.equals("tree prior")) {
                            s.netTree += d;
                        } else if (caller.equals("exit") || caller.equals("cut") || caller.equals("boundary")
                                || caller.equals("combat") || caller.equals("root-view leaf")) {
                            s.netLeaf += d;
                        } else {
                            s.netOther += d;
                        }
                    }
                }
            }

            @Override
            public void close() {
                // the search does not own the network
            }
        };
    }

    /** Forge's events of one copy: the other seat's spells, activations and blocks. */
    public static final class Listener {
        private final Sim s;
        private final forge.game.player.PlayerView opp;

        Listener(Sim s, forge.game.player.PlayerView opp) {
            this.s = s;
            this.opp = opp;
        }

        @com.google.common.eventbus.Subscribe
        public void cast(forge.game.event.GameEventSpellAbilityCast e) {
            if (s.tRoot == 0) {
                return; // the anchor's replay up to the root
            }
            if (e.si() == null || e.si().isTrigger() || e.si().getActivatingPlayer() == null) {
                return;
            }
            if (e.si().getActivatingPlayer().getId() != opp.getId()) {
                if (e.sa().isSpell() && e.sa().getHostCard() != null) {
                    s.rootCasts.add(e.sa().getHostCard().getName());
                }
                return;
            }
            var host = e.sa().getHostCard();
            boolean hidden = host != null && s.oppHandIds.contains(host.getId());
            boolean spell = e.sa().isSpell();
            synchronized (s) {
                if (spell) {
                    s.oppCasts++;
                } else {
                    s.oppActivations++;
                }
                if (hidden) {
                    s.oppHiddenActions++;
                }
            }
            s.oppActions.add((spell ? "cast " : "activated ") + (host == null ? "?" : host.getName()) + (hidden ? " [hand]" : ""));
        }

        @com.google.common.eventbus.Subscribe
        public void priority(forge.game.event.GameEventPlayerPriority e) {
            if (s.tRoot == 0) {
                return; // the anchor's replay up to the root
            }
            if (e.priority() != null && e.priority().getId() == opp.getId()) {
                synchronized (s) {
                    s.oppPriority++;
                }
            }
        }

        @com.google.common.eventbus.Subscribe
        public void land(forge.game.event.GameEventLandPlayed e) {
            if (s.tRoot == 0) {
                return; // the anchor's replay up to the root
            }
            if (e.player() != null && e.player().getId() == opp.getId()) {
                synchronized (s) {
                    s.oppLands++;
                }
            }
        }

        @com.google.common.eventbus.Subscribe
        public void zone(forge.game.event.GameEventCardChangeZone e) {
            if (s.tRoot == 0) {
                return; // the anchor's replay up to the root
            }
            if (e.card() == null || e.from() == null || e.from().zoneType() != ZoneType.Hand
                    || !s.oppHandIds.contains(e.card().getId())) {
                return;
            }
            synchronized (s) {
                if (!s.moved.add(e.card().getId())) {
                    return;
                }
            }
            s.handMoves.add(e.card().getName() + "->" + (e.to() == null ? "?" : e.to().zoneType()));
        }

        @com.google.common.eventbus.Subscribe
        public void blocks(forge.game.event.GameEventBlockersDeclared e) {
            if (s.tRoot == 0) {
                return; // the anchor's replay up to the root
            }
            if (e.defendingPlayer() == null || e.defendingPlayer().getId() != opp.getId()) {
                return;
            }
            int n = 0;
            for (var m : e.blockers().values()) {
                n += m.size();
            }
            if (n > 0) {
                synchronized (s) {
                    s.oppBlocks++;
                }
                s.oppActions.add("blocked " + n);
            }
        }
    }
}
