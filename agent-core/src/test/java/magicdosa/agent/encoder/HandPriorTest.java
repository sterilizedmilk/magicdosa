package magicdosa.agent.encoder;

import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.ColorSetMana;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Encoder 12 item 3: the opponent's hand prior per card (plan tests 1, 3, 4, 5, 6 and payability). */
class HandPriorTest {
    static final String BOLT = "4457ed35-7c10-48c8-9776-456485fdf070";        // {R}
    static final String PIERCE = "d64b0848-0193-4025-ba62-63ecd8fb9f50";      // {U}
    static final String FON = "ac2173f9-f223-440a-9231-fd98762bdc6f";         // {1}{U}{U}, pitch
    static final String BOSEIJU = "bf1341dd-41a3-49f6-87ec-63170dde4324";     // land
    static final String DISMEMBER = "fd74f8eb-0253-42dd-8277-186d4934da38";   // {1}{B/P}{B/P}
    static final String VERDICT = "0230de18-8d15-4cfa-9d42-7ccddd9f9570";     // {1}{W}{W}{U}, sideboard here
    static final String MURKTIDE = "7f993ac7-c2cd-413c-a106-2c051a77ebf6";    // delve

    private static CardCount count(String o, int n) {
        return CardCount.newBuilder().setOracleId(o).setCount(n).build();
    }

    private static Vocab vocab() throws Exception {
        StringBuilder b = new StringBuilder("#version 1\n");
        for (String o : List.of(PIERCE, BOLT, FON, BOSEIJU, DISMEMBER, VERDICT, MURKTIDE)) {
            b.append("card\t").append(o).append('\n');
        }
        return Vocab.read(new java.io.ByteArrayInputStream(b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /**
     * Seat 1's main: 4 Bolt, 4 Pierce, 2 Force of Negation, 10 Boseiju (20 cards, a test pool); sideboard 2 Verdict.
     * Seen: one Bolt on the battlefield, one Boseiju in the graveyard. Hidden: {@code hand} hand cards and the rest of
     * the 20 in the library.
     */
    private static Observation.Builder observation(int game, int hand, AvailableMana oppMana) {
        Observation.Builder o = Observation.newBuilder().setViewerSeat(0)
            .setMatch(MatchContext.newBuilder().setGameNumber(game)
                .addPlayers(MatchPlayer.newBuilder().setSeat(0))
                .addPlayers(MatchPlayer.newBuilder().setSeat(1).addMain(count(BOLT, 4)).addMain(count(PIERCE, 4))
                    .addMain(count(FON, 2)).addMain(count(BOSEIJU, 10)).addSideboard(count(VERDICT, 2))))
            .setGame(GameGlobal.newBuilder().setTurn(3).setActiveSeat(0))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(20))
            .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(20));
        long id = 100;
        o.addObjects(obj(id++, Zone.ZONE_BATTLEFIELD, BOLT));
        o.addObjects(obj(id++, Zone.ZONE_GRAVEYARD, BOSEIJU));
        for (int i = 0; i < hand; i++) {
            o.addObjects(obj(id++, Zone.ZONE_HAND, ""));
        }
        for (int i = 0; i < 18 - hand; i++) {
            o.addObjects(obj(id++, Zone.ZONE_LIBRARY, ""));
        }
        if (oppMana != null) {
            o.setOpponentAvailableMana(oppMana);
        }
        return o;
    }

    private static GameObject obj(long id, Zone z, String oracle) {
        return GameObject.newBuilder().setId(id).setZone(z).setOwnerSeat(1).setControllerSeat(1).setOracleId(oracle).build();
    }

    /** A summary from sources, each the colours it can make (one mana each): every colour set's Hall amount. */
    private static AvailableMana sources(String... sources) {
        AvailableMana.Builder b = AvailableMana.newBuilder().setTotal(sources.length);
        String colors = "WUBRG";
        for (int set = 1; set < 32; set++) {
            int n = 0;
            for (String src : sources) {
                for (char ch : src.toCharArray()) {
                    if ((set >> colors.indexOf(ch) & 1) != 0) {
                        n++;
                        break;
                    }
                }
            }
            StringBuilder name = new StringBuilder();
            for (int k = 0; k < 5; k++) {
                if ((set >> k & 1) != 0) {
                    name.append(colors.charAt(k));
                }
            }
            b.addColorSets(ColorSetMana.newBuilder().setColors(name.toString()).setAmount(n));
        }
        return b.build();
    }

    private static AvailableMana mana(int total, String... sets) {
        AvailableMana.Builder b = AvailableMana.newBuilder().setTotal(total);
        for (String s : sets) {
            String[] p = s.split("=");
            b.addColorSets(ColorSetMana.newBuilder().setColors(p[0]).setAmount(Integer.parseInt(p[1])));
        }
        return b.build();
    }

    private static HandPrior.Name name(HandPrior.Prior p, String oracle) {
        return p.names().stream().filter(n -> n.oracleId().equals(oracle)).findFirst().orElse(null);
    }

    private static float col(HandPrior.Name n, String c) {
        return n.feat()[HandPrior.COLUMNS.indexOf(c)];
    }

    @Test
    void gameOneIsTheMainDeckExactly() throws Exception {
        HandPrior.Prior p = HandPrior.of(observation(1, 5, null).build(), 0, vocab());
        assertEquals(5, p.hidden());
        assertEquals(18, p.pool(), "20 minus the two seen");
        assertEquals(p.unknownObjects(), p.pool(), "game 1: the pool is exactly the unknown objects");
        assertEquals(0f, p.global()[HandPrior.GLOBAL.indexOf("e12_hand_approx")]);
        assertEquals(0f, p.global()[HandPrior.GLOBAL.indexOf("e12_hand_pool75")]);
        assertEquals(null, name(p, VERDICT), "no sideboard card in game 1");
        // remaining copies sum to the pool; expected copies h * r / M (clipped at 2: Boseiju's 2.5)
        double sum = 0;
        for (HandPrior.Name n : p.names()) {
            sum += col(n, "e12_prior_remaining") * 4;
        }
        assertEquals(17.0, sum, 1e-5, "Boseiju's 9 clipped at 8");
        assertEquals(5.0 * 3 / 18 / 2, col(name(p, BOLT), "e12_prior_exp"), 1e-6);
        assertEquals(1f, col(name(p, BOSEIJU), "e12_prior_exp"), "clipped at 2 copies");
        assertEquals(3 / 4f, col(name(p, BOLT), "e12_prior_remaining"), 1e-6f);
        assertEquals(1f, col(name(p, BOSEIJU), "e12_prior_land"));
        assertEquals(1f, col(name(p, BOLT), "e12_prior_uniform"));
    }

    @Test
    void laterGamesUseTheSeventyFiveApproximately() throws Exception {
        HandPrior.Prior p = HandPrior.of(observation(2, 5, null).build(), 0, vocab());
        assertEquals(20, p.pool());
        assertEquals(1f, p.global()[HandPrior.GLOBAL.indexOf("e12_hand_approx")]);
        assertEquals(1f, p.global()[HandPrior.GLOBAL.indexOf("e12_hand_pool75")]);
        assertEquals(1f, col(name(p, VERDICT), "e12_prior_sideboard_only"));
        assertEquals(0f, col(name(p, BOLT), "e12_prior_sideboard_only"));
    }

    @Test
    void hypergeometricMatchesEnumeration() {
        // every h-subset of m cards, r of them copies of the name
        for (int m = 1; m <= 9; m++) {
            for (int r = 0; r <= m; r++) {
                for (int h = 0; h <= m; h++) {
                    int all = 0;
                    int with = 0;
                    for (int set = 0; set < 1 << m; set++) {
                        if (Integer.bitCount(set) != h) {
                            continue;
                        }
                        all++;
                        if ((set & ((1 << r) - 1)) != 0) {
                            with++;
                        }
                    }
                    assertEquals((double) with / all, HandPrior.any(m, r, h), 1e-12, m + " " + r + " " + h);
                }
            }
        }
    }

    @Test
    void hiddenOrderAndIdsChangeNothing() throws Exception {
        Vocab v = vocab();
        Observation o = observation(1, 5, mana(2, "U=2")).build();
        // plan test 1: DecisionRequest has no privileged field (hidden state is logged apart, PrivilegedRecord), so the
        // encoder cannot read it; the hidden hand's true identities are swapped below with no effect
        float[] a = new Encoder(v).encode(DecisionRequest.newBuilder().setSeat(0)
            .setType(DecisionType.DECISION_TYPE_PRIORITY).setObservation(o).build()).global();
        assertTrue(a[Encoder.globalColumn("e12_hand_known")] > 0);
        // the hidden objects in another order and with other IDs
        List<GameObject> objs = new ArrayList<>(o.getObjectsList());
        Collections.shuffle(objs, new Random(7));
        Observation.Builder shuffled = o.toBuilder().clearObjects();
        long id = 900;
        for (GameObject g : objs) {
            shuffled.addObjects(g.getOracleId().isEmpty() ? g.toBuilder().setId(id++).build() : g);
        }
        HandPrior.Prior p1 = HandPrior.of(o, 0, v);
        HandPrior.Prior p2 = HandPrior.of(shuffled.build(), 0, v);
        assertEquals(p1.names().size(), p2.names().size());
        for (int i = 0; i < p1.names().size(); i++) {
            assertEquals(p1.names().get(i).oracleId(), p2.names().get(i).oracleId());
            assertArrayEquals(p1.names().get(i).feat(), p2.names().get(i).feat());
        }
        assertArrayEquals(p1.global(), p2.global());
        // names in vocabulary order
        for (int i = 1; i < p1.names().size(); i++) {
            assertTrue(p1.names().get(i - 1).card() <= p1.names().get(i).card());
        }
    }

    @Test
    void aRevealedHandCardLeavesThePoolAndFaceDownExileStaysUnknown() throws Exception {
        Observation.Builder o = observation(1, 5, null);
        // one hand card revealed (Thoughtseize): a Force of Negation; one library card exiled face down
        for (int i = 0; i < o.getObjectsCount(); i++) {
            GameObject g = o.getObjects(i);
            if (g.getZone() == Zone.ZONE_HAND) {
                o.setObjects(i, g.toBuilder().setOracleId(FON));
                break;
            }
        }
        for (int i = 0; i < o.getObjectsCount(); i++) {
            GameObject g = o.getObjects(i);
            if (g.getZone() == Zone.ZONE_LIBRARY) {
                o.setObjects(i, g.toBuilder().setZone(Zone.ZONE_EXILE).setFaceDown(true));
                break;
            }
        }
        HandPrior.Prior p = HandPrior.of(o.build(), 0, vocab());
        assertEquals(4, p.hidden());
        assertEquals(17, p.pool());
        assertEquals(17, p.unknownObjects(), "the face-down card is still unknown");
        assertEquals(1 / 4f, col(name(p, FON), "e12_prior_remaining"), 1e-6f);
    }

    @Test
    void payabilityFromTheOpponentsMana() throws Exception {
        Vocab v = vocab();
        // two blue sources: Pierce payable, Bolt not, Force of Negation by its pitch (approximate), Boseiju a land
        HandPrior.Prior p = HandPrior.of(observation(1, 5, sources("U", "U")).build(), 0, v);
        assertEquals(1f, col(name(p, PIERCE), "e12_prior_now"));
        assertEquals(0f, col(name(p, PIERCE), "e12_prior_now_approx"));
        assertEquals(0f, col(name(p, BOLT), "e12_prior_now"));
        assertEquals(1f, col(name(p, FON), "e12_prior_now"), "pitch with another hidden card");
        assertEquals(1f, col(name(p, FON), "e12_prior_now_approx"));
        assertEquals(0f, col(name(p, BOSEIJU), "e12_prior_now"));
        // Phyrexian symbols with life; delve approximate
        HandPrior.CardCosts.Row dismember = HandPrior.CardCosts.get(DISMEMBER);
        assertEquals(HandPrior.YES, HandPrior.payable(dismember, sources("B"), 20, 3));
        assertEquals(HandPrior.NO, HandPrior.payable(dismember, sources("B"), 4, 3), "4 life cannot pay 4");
        assertEquals(HandPrior.NO_APPROX, HandPrior.payable(HandPrior.CardCosts.get(MURKTIDE), sources("U", "U"), 20, 3));
        // {W}{W}{U} needs three of W, W, U among the sources
        assertEquals(HandPrior.NO, HandPrior.payable("{1}{W}{W}{U}", sources("WU", "WU", "B", "B"), 20));
        assertEquals(HandPrior.YES, HandPrior.payable("{1}{W}{W}{U}", sources("WU", "WU", "WB", "B"), 20));
        // no opponent mana recorded: not payable, approximate
        HandPrior.Prior none = HandPrior.of(observation(1, 5, null).build(), 0, v);
        assertEquals(0f, col(name(none, PIERCE), "e12_prior_now"));
        assertEquals(1f, col(name(none, PIERCE), "e12_prior_now_approx"));
    }

    /** Placement B (user 12-13): one deck token per name in group 8 with its columns; other deck tokens carry zeros. */
    @Test
    void thePriorIsDeckTokensOfGroupEight() throws Exception {
        Vocab v = vocab();
        Observation o = observation(1, 5, mana(2, "U=2")).build();
        Encoder.Encoded e = new Encoder(v).encode(DecisionRequest.newBuilder().setSeat(0)
            .setType(DecisionType.DECISION_TYPE_PRIORITY).setObservation(o).build());
        HandPrior.Prior p = HandPrior.of(o, 0, v);
        int w = Encoder.DECK.size();
        assertEquals(HandPrior.COLUMNS, Encoder.DECK);
        assertEquals(e.deckCard().length * w, e.deckFeat().length);
        List<Integer> prior = new ArrayList<>();
        for (int i = 0; i < e.deckGroup().length; i++) {
            if (e.deckGroup()[i] == Encoder.OPP_HAND_PRIOR) {
                prior.add(i);
            } else {
                for (int c = 0; c < w; c++) {
                    assertEquals(0f, e.deckFeat()[i * w + c], "deck token " + i + " of group " + e.deckGroup()[i]);
                }
            }
        }
        assertEquals(p.names().size(), prior.size());
        assertTrue(prior.size() > 0);
        for (int k = 0; k < prior.size(); k++) {
            int i = prior.get(k);
            HandPrior.Name n = p.names().get(k);
            assertEquals(n.card(), e.deckCard()[i]);
            assertEquals(Math.round(n.feat()[0] * 4), e.deckCount()[i]);
            assertArrayEquals(n.feat(), java.util.Arrays.copyOfRange(e.deckFeat(), i * w, (i + 1) * w));
        }
        // Bolt: 4 in the pool, one seen
        HandPrior.Name bolt = name(p, BOLT);
        assertEquals(3, Math.round(bolt.feat()[0] * 4));
    }
}
