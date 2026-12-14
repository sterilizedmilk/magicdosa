package magicdosa.agent.search;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.ManaSources;
import magicdosa.protocol.v1.DerivedInputs;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibrarySummary;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.OpponentCastable;
import magicdosa.protocol.v1.Zone;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Encoder 10's observation-wide values (protocol 32, directive 2026-12-02 "입력 계산값 추가: 인코더 10"), read from a
 * Forge game that holds the request's state, like {@link CombatFeatures}; nothing here changes the game's rules state.
 * <ul>
 *   <li>Item 3, {@link LibrarySummary}: the viewer's library. The game's library holds the viewer's composition (its
 *       deck minus its cards seen elsewhere; a synchronised game samples the order, never the multiset), and the cards
 *       whose place the viewer knows are named by the observation ({@code GameObject.library_position}).</li>
 *   <li>Item 4, {@link OpponentCastable}: the opponent's hand cards the viewer knows, each judged against the opponent's
 *       public mana (its untapped sources and pool, the payment check {@link ManaSources#payable}), printed cost with
 *       X at 0; cost changes are left out and mark it approximate. Read without the opponent's controller (a
 *       synchronised game's opponent answers from the event record and may not be asked).</li>
 * </ul>
 */
public final class DerivedFeatures {
    private DerivedFeatures() {
    }

    private static final java.util.concurrent.atomic.AtomicLong FAILURES = new java.util.concurrent.atomic.AtomicLong();

    /** Failures so far (a part goes unset), over the JVM; measurement only. */
    public static long failures() {
        return FAILURES.get();
    }

    /** The derived inputs for {@code seat}'s request, or null when nothing could be read. */
    public static DerivedInputs inputs(Game game, int seat, magicdosa.protocol.v1.DecisionType type, Observation o,
                                       ForgeGameSession session) {
        List<Player> players = game.getRegisteredPlayers();
        if (seat < 0 || seat >= players.size()) {
            return null;
        }
        Player me = players.get(seat);
        DerivedInputs.Builder b = DerivedInputs.newBuilder();
        LibrarySummary lib = timed("features.library", () -> library(me, seat, o, session));
        if (lib != null) {
            b.setMyLibrary(lib);
        }
        Player opp = me.getWeakestOpponent();
        if (opp != null && session != null) {
            List<OpponentCastable> cast = timed("features.oppCastable",
                () -> opponentCastable(opp, players.indexOf(opp), o, session));
            if (cast != null) {
                b.addAllOpponentCastable(cast);
            }
        }
        if (opp != null) { // item 2: damage reach, the opponent's from public information only
            var mine = timed("features.reach", () -> DamageReachFeatures.reach(game, me, opp, type, o, session, false));
            if (mine != null) {
                b.setMyReach(mine);
            }
            var theirs = timed("features.reach", () -> DamageReachFeatures.reach(game, opp, me, type, o, session, true));
            if (theirs != null) {
                b.setOpponentReach(theirs);
            }
        }
        DerivedInputs out = b.build();
        return out.equals(DerivedInputs.getDefaultInstance()) ? null : out;
    }

    private static <T> T timed(String name, java.util.function.Supplier<T> f) {
        long t = magicdosa.agent.Timing.start();
        try {
            return f.get();
        } catch (RuntimeException e) {
            FAILURES.incrementAndGet();
            return null;
        } finally {
            magicdosa.agent.Timing.add(name, t);
        }
    }

    // ---- item 3: the library ----

    /** The viewer's library: size, lands and the chance the next draw is a land. */
    public static LibrarySummary library(Player me, int seat, Observation o, ForgeGameSession session) {
        List<Card> lib = new java.util.ArrayList<>(me.getCardsIn(ZoneType.Library));
        int lands = 0;
        for (Card c : lib) {
            if (c.isLand()) {
                lands++;
            }
        }
        LibrarySummary.Builder b = LibrarySummary.newBuilder().setCards(lib.size()).setLands(lands)
            .setNonlands(lib.size() - lands);
        if (lib.isEmpty()) {
            return b.build();
        }
        // the cards whose place the viewer knows are out of the draw's odds; a known top card decides it
        Set<Card> placed = new HashSet<>();
        Card top = null;
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() != Zone.ZONE_LIBRARY || g.getOwnerSeat() != seat || !g.hasLibraryPosition() || session == null) {
                continue;
            }
            Card c = session.cardOf(g.getId());
            if (c == null || !c.isInZone(ZoneType.Library)) {
                continue;
            }
            placed.add(c);
            if (g.getLibraryPosition().hasFromTop() && g.getLibraryPosition().getFromTop() == 0) {
                top = c;
            }
        }
        if (top != null) {
            return b.setNextKnown(true).setLandNext(top.isLand() ? 1f : 0f).build();
        }
        int pool = 0;
        int poolLands = 0;
        for (Card c : lib) {
            if (!placed.contains(c)) {
                pool++;
                poolLands += c.isLand() ? 1 : 0;
            }
        }
        return b.setLandNext(pool == 0 ? 0f : (float) poolLands / pool).build();
    }

    // ---- item 4: the opponent's known hand cards ----

    public static List<OpponentCastable> opponentCastable(Player opp, int oppSeat, Observation o, ForgeGameSession session) {
        List<OpponentCastable> out = new java.util.ArrayList<>();
        boolean costChanges = costChangesOnBattlefield(opp.getGame());
        for (GameObject g : o.getObjectsList()) {
            if (g.getZone() != Zone.ZONE_HAND || g.getOwnerSeat() != oppSeat || g.getOracleId().isEmpty()) {
                continue;
            }
            Card c = session.cardOf(g.getId());
            if (c == null || !c.isInZone(ZoneType.Hand) || c.isLand()) {
                continue;
            }
            SpellAbility sa = firstSpell(c);
            if (sa == null) {
                continue;
            }
            boolean approximate = costChanges || c.hasKeyword(Keyword.DELVE) || c.hasKeyword(Keyword.CONVOKE)
                || c.hasKeyword(Keyword.IMPROVISE) || c.hasKeyword(Keyword.AFFINITY) || c.getManaCost().getShardCount(
                    forge.card.mana.ManaCostShard.X) > 0;
            out.add(OpponentCastable.newBuilder().setId(g.getId()).setCastable(payable(opp, c, sa))
                .setApproximate(approximate).build());
        }
        // protocol 36 (encoder 11 item E2): its graveyard and exile cards, on public resources only
        out.addAll(session.zoneCasts(opp, costChanges));
        return out;
    }

    private static SpellAbility firstSpell(Card c) {
        for (SpellAbility sa : c.getAllSpellAbilities()) {
            if (sa.isSpell() && !sa.isLandAbility()) {
                return sa;
            }
        }
        return null;
    }

    /** Whether {@code c}'s printed mana cost (X at 0) is payable from {@code p}'s pool and untapped sources now. */
    static boolean payable(Player p, Card c, SpellAbility sa) {
        Player was = sa.getActivatingPlayer();
        try {
            sa.setActivatingPlayer(p);
            if (magicdosa.adapter.forge.CastLocks.locked(p, c, sa)) {
                return false; // encoder 13: a static forbids the cast now (Gaddock Teeg, Voice of Victory, High Noon)
            }
            forge.game.mana.ManaCostBeingPaid cost = new forge.game.mana.ManaCostBeingPaid(c.getManaCost());
            if (cost.isPaid()) {
                return true;
            }
            return ManaSources.payable(p, cost, sa, List.of(), List.of(), ManaSources.uses(p, sa),
                ManaSources.lifeBudget(p, sa, false));
        } finally {
            sa.setActivatingPlayer(was);
        }
    }

    /** Whether a static ability on the battlefield changes spell costs (left out of the check: approximate). */
    static boolean costChangesOnBattlefield(Game game) {
        for (Card c : game.getCardsIn(ZoneType.Battlefield)) {
            for (StaticAbility st : c.getStaticAbilities()) {
                String mode = st.getParam("Mode");
                if (mode != null && (mode.contains("ReduceCost") || mode.contains("RaiseCost") || mode.contains("SetCost")
                        || mode.contains("AlternativeCost"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
