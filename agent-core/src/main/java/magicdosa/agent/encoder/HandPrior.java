package magicdosa.agent.encoder;

import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.Zone;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Encoder 12 item 3: the opponent's hand prior per card name, from the deciding seat's observation alone (user 12-13:
 * the per-card prior of the design's belief row, in the slots a belief module fills later). The hidden hand is the
 * opponent's {@code h} hidden hand cards drawn uniformly without replacement from the {@code M} cards of its pool the
 * viewer has not seen this game; the pool is the registered main deck in game 1 (sideboarding is illegal before game 1,
 * exact) and main + sideboard in games 2 and 3 (approximate: 15 of them are not in the deck). Each name the pool has left
 * gets its remaining copies, P(at least one in hand), the expected copies in hand, and whether its printed cost (or a
 * zero-mana alternative) is payable from the opponent's public mana ({@code card-costs.tsv}). Names in vocabulary-index
 * order, never in an order a hidden fact could set. Nothing here reads privileged data.
 */
public final class HandPrior {
    private HandPrior() {
    }

    /** Experiment switch (off): game 1 on the 75 too, as games 2 and 3. */
    public static volatile boolean POOL_75_IN_GAME_1 = Boolean.getBoolean("magicdosa.encoder.handPool75Game1");

    /** The pool rule in use, for the shard metadata ({@code hand_pool_rule}). */
    public static String poolRule() {
        return POOL_75_IN_GAME_1 ? "75-all-games" : "main60-game1-75-later";
    }

    /** Per-name columns, all {@code e12_prior_*} (the belief module writes the same slots). */
    public static final List<String> COLUMNS = List.of("e12_prior_remaining", "e12_prior_any", "e12_prior_exp",
        "e12_prior_now", "e12_prior_now_approx", "e12_prior_land", "e12_prior_sideboard_only", "e12_prior_uniform");

    /** Global columns ({@link Encoder#GLOBAL}). */
    public static final List<String> GLOBAL = List.of("e12_hand_known", "e12_hand_hidden", "e12_hand_pool",
        "e12_hand_pool75", "e12_hand_approx");

    /** One name: its vocabulary card index, oracle_id and the {@link #COLUMNS} values. */
    public record Name(int card, String oracleId, float[] feat) {}

    /** The prior: names in vocabulary order, the global values, and the counts behind them. */
    public record Prior(List<Name> names, float[] global, int hidden, int pool, int unknownObjects, boolean pool75) {}

    /** The prior of {@code viewer}'s opponent, or one with no names when the observation has no opponent pool. */
    public static Prior of(Observation o, int viewer, Vocab vocab) {
        int opp = -1;
        MatchPlayer mp = null;
        for (MatchPlayer p : o.getMatch().getPlayersList()) {
            if (p.getSeat() != viewer) {
                opp = p.getSeat();
                mp = p;
                break;
            }
        }
        float[] g = new float[GLOBAL.size()];
        if (mp == null || mp.getMainCount() == 0) {
            return new Prior(List.of(), g, 0, 0, 0, false);
        }
        boolean pool75 = o.getMatch().getGameNumber() > 1 || POOL_75_IN_GAME_1;
        Map<String, Integer> pool = new TreeMap<>();
        java.util.Set<String> main = new java.util.HashSet<>();
        for (CardCount c : mp.getMainList()) {
            pool.merge(c.getOracleId(), c.getCount(), Integer::sum);
            main.add(c.getOracleId());
        }
        if (pool75) {
            for (CardCount c : mp.getSideboardList()) {
                pool.merge(c.getOracleId(), c.getCount(), Integer::sum);
            }
        }
        // what the viewer sees of the opponent's cards this game, and how many of them it cannot name
        Map<String, Integer> seen = new HashMap<>();
        int hidden = 0;
        int unknown = 0;
        for (GameObject x : o.getObjectsList()) {
            if (x.getOwnerSeat() != opp || x.getToken() || x.getZone() == Zone.ZONE_OUTSIDE_GAME
                    || x.getZone() == Zone.ZONE_NONE) {
                continue;
            }
            boolean named = !x.getOracleId().isEmpty() && !x.getCopy() && !x.getFaceDown();
            if (named) {
                seen.merge(x.getOracleId(), 1, Integer::sum);
            } else {
                unknown++;
                if (x.getZone() == Zone.ZONE_HAND) {
                    hidden++;
                }
            }
        }
        Map<String, Integer> remaining = new TreeMap<>();
        int m = 0;
        for (Map.Entry<String, Integer> e : pool.entrySet()) {
            int r = Math.max(0, e.getValue() - seen.getOrDefault(e.getKey(), 0));
            if (r > 0) {
                remaining.put(e.getKey(), r);
                m += r;
            }
        }
        boolean approx = pool75 || m != unknown;
        g[GLOBAL.indexOf("e12_hand_known")] = hidden > 0 && m > 0 ? 1 : 0;
        g[GLOBAL.indexOf("e12_hand_hidden")] = Math.min(14, hidden) / 7f;
        g[GLOBAL.indexOf("e12_hand_pool")] = Math.min(150, m) / 75f;
        g[GLOBAL.indexOf("e12_hand_pool75")] = pool75 ? 1 : 0;
        g[GLOBAL.indexOf("e12_hand_approx")] = approx ? 1 : 0;

        AvailableMana mana = o.hasOpponentAvailableMana() ? o.getOpponentAvailableMana() : null;
        int life = 0;
        for (PlayerState p : o.getPlayersList()) {
            if (p.getSeat() == opp) {
                life = p.getLife();
            }
        }
        List<Name> names = new ArrayList<>();
        for (Map.Entry<String, Integer> e : remaining.entrySet()) {
            int r = e.getValue();
            float[] f = new float[COLUMNS.size()];
            f[0] = Math.min(8, r) / 4f;
            if (hidden > 0 && m > 0) {
                f[1] = (float) any(m, r, hidden);
                f[2] = (float) Math.min(2.0, (double) hidden * r / m) / 2f;
            }
            CardCosts.Row cost = CardCosts.get(e.getKey());
            if (cost == null) {
                f[4] = 1; // not in the cost table: payability unknown
            } else if (cost.land()) {
                f[5] = 1;
            } else {
                int now = payable(cost, mana, life, hidden);
                f[3] = now == YES || now == YES_APPROX ? 1 : 0;
                f[4] = now == YES_APPROX || now == NO_APPROX || mana == null || mana.getApproximate() ? 1 : 0;
            }
            f[6] = pool75 && !main.contains(e.getKey()) ? 1 : 0;
            f[7] = 1;
            names.add(new Name(vocab.card(e.getKey()), e.getKey(), f));
        }
        names.sort(Comparator.comparingInt(Name::card).thenComparing(Name::oracleId));
        return new Prior(List.copyOf(names), g, hidden, m, unknown, pool75);
    }

    /** P(at least one of {@code r} copies among {@code h} cards drawn from {@code m}) = 1 - C(m-r, h) / C(m, h). */
    static double any(int m, int r, int h) {
        if (h <= 0 || r <= 0) {
            return 0;
        }
        if (h > m - r) {
            return 1;
        }
        double none = 1;
        for (int k = 0; k < h; k++) {
            none *= (double) (m - r - k) / (m - k);
        }
        return 1 - none;
    }

    /** {@link #payable(CardCosts.Row, AvailableMana, int, int)}: not payable now. */
    static final int NO = 0;
    /** Payable now, as exactly as the cost and the mana summary go. */
    static final int YES = 1;
    /** Payable now only by an approximation. */
    static final int YES_APPROX = 2;
    /** Not payable by the printed cost, but a cost change the summary cannot see (delve, convoke, ...) may make it so. */
    static final int NO_APPROX = 3;

    /**
     * Whether a card is payable from the opponent's mana summary: by a printed cost (X at 0, colourless symbols as
     * generic, Phyrexian symbols with life), or a zero-mana alternative (an alternative mana cost; exiling another card
     * from hand counts when the hand has another hidden card, approximately). Delve, convoke, affinity and a
     * self-reduction make the answer approximate.
     */
    static int payable(CardCosts.Row cost, AvailableMana mana, int life, int hidden) {
        boolean changes = cost.flags().stream().anyMatch(f -> !f.equals("x"));
        int best = NO;
        for (String c : cost.costs()) {
            int p = payable(c, mana, life);
            if (p == YES && !changes) {
                return YES;
            }
            if (p != NO) {
                best = YES_APPROX;
            }
        }
        for (String alt : cost.alts()) {
            if (alt.startsWith("mana:") && payable(alt.substring(5), mana, life) == YES) {
                return YES;
            }
            if (alt.equals("pitch") && hidden >= 2) {
                best = YES_APPROX; // another card in hand to exile, its colour unknown
            }
        }
        if (best == NO && (changes || cost.alts().contains("other"))) {
            return NO_APPROX;
        }
        return best;
    }

    /** A brace cost ({@code {2}{U}{U}}) against the mana summary: 0 no, 1 yes, 2 yes with an approximation. */
    static int payable(String cost, AvailableMana mana, int life) {
        if (mana == null) {
            return 0;
        }
        int generic = 0;
        List<Integer> pips = new ArrayList<>(); // allowed colour bits per coloured symbol
        int lifeCost = 0;
        boolean approx = false;
        for (String sym : symbols(cost)) {
            if (sym.matches("[0-9]+")) {
                generic += Integer.parseInt(sym);
            } else if (sym.equals("X")) {
                approx = true;
            } else if (sym.equals("C")) {
                generic++;
                approx = true;
            } else if (sym.endsWith("/P")) {
                lifeCost += 2; // a Phyrexian symbol paid with life
            } else if (sym.startsWith("2/")) {
                generic += 2;
                approx = true;
            } else {
                int bits = 0;
                for (String part : sym.split("/")) {
                    int k = "WUBRG".indexOf(part);
                    if (k >= 0) {
                        bits |= 1 << k;
                    }
                }
                if (bits == 0) {
                    return 0;
                }
                pips.add(bits);
            }
        }
        if (lifeCost > 0 && life <= lifeCost) {
            return 0;
        }
        if (mana.getTotal() < generic + pips.size()) {
            return 0;
        }
        int[] most = new int[32];
        for (var s : mana.getColorSetsList()) {
            int bits = 0;
            for (char ch : s.getColors().toUpperCase(java.util.Locale.ROOT).toCharArray()) {
                int k = "WUBRG".indexOf(ch);
                if (k >= 0) {
                    bits |= 1 << k;
                }
            }
            most[bits] = Math.max(most[bits], s.getAmount());
        }
        for (int t = 1; t < 32; t++) {
            int need = 0;
            for (int p : pips) {
                if ((p & ~t) == 0) {
                    need++;
                }
            }
            if (need > most[t]) {
                return 0;
            }
        }
        return approx ? YES_APPROX : YES;
    }

    /** The symbols of a brace cost, without braces. */
    static List<String> symbols(String cost) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while ((i = cost.indexOf('{', i)) >= 0) {
            int j = cost.indexOf('}', i);
            if (j < 0) {
                break;
            }
            out.add(cost.substring(i + 1, j));
            i = j + 1;
        }
        return out;
    }

    /** Forge's land flag for a deck-list card (card-costs.tsv), or null for a card not in the table. */
    public static Boolean isLand(String oracleId) {
        CardCosts.Row r = CardCosts.get(oracleId);
        return r == null ? null : r.land();
    }

    /** {@code card-costs.tsv}: printed costs of the deck lists' cards (runner/forge tools.CardCostBuilder). */
    static final class CardCosts {
        record Row(boolean land, List<String> costs, List<String> alts, Set<String> flags) {}

        private static final Map<String, Row> ROWS = load();

        static Row get(String oracleId) {
            return ROWS.get(oracleId);
        }

        private static Map<String, Row> load() {
            Map<String, Row> rows = new HashMap<>();
            try (InputStream in = HandPrior.class.getResourceAsStream("card-costs.tsv")) {
                if (in == null) {
                    throw new IOException("card-costs.tsv missing from agent-core's resources");
                }
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.isBlank() || line.startsWith("#")) {
                        continue;
                    }
                    String[] f = line.split("\t", -1);
                    rows.put(f[0], new Row(f[2].equals("1"), split(f[3], "\\|"), split(f[4], ";"),
                        Set.copyOf(split(f[5], ","))));
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return rows;
        }

        private static List<String> split(String s, String sep) {
            return s.isEmpty() ? List.of() : List.of(s.split(sep));
        }
    }
}
