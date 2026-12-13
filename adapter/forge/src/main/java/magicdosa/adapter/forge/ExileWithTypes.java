package magicdosa.adapter.forge;

import forge.card.CardType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.cost.CostExile;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * An exile cost whose cards must have N or more card types among them ({@code +withTypesGE<N>}: Nethergoyf's escape,
 * "Exile any number of other cards from your graveyard with four or more card types among them").
 *
 * Forge checks the condition only over all the cards that could be exiled ({@code CostExile.canPay}), whatever the
 * number announced, so an X too small to reach N types (0 included) passes its check. Forge AI's payment
 * ({@code AiCostDecision} via {@code ComputerUtil.chooseExileFrom}) keeps {@code +withTypesGE4} in the card filter,
 * where it reads as a keyword no card has, and so finds no card at all: it can never pay the cost
 * ({@code docs/upstream-candidates.md} 30). Here: the amounts that can pay it, and a payment that does.
 */
final class ExileWithTypes {
    private ExileWithTypes() {}

    /** N of {@code +withTypesGE<N>}, or -1 if the cost has no such condition. */
    static int typesNeeded(CostExile cost) {
        String type = cost.getType();
        int at = type.indexOf("+withTypesGE");
        if (at < 0) {
            return -1;
        }
        return Integer.parseInt(type.substring(at + "+withTypesGE".length()).replaceAll("[^0-9].*$", ""));
    }

    /** The cost's card type without the condition. */
    static String cardType(CostExile cost) {
        return cost.getType().replaceAll("\\+withTypesGE[0-9]+", "");
    }

    /** The cards the payer may exile for the cost (as {@code CostExile.canPay} finds them, without the condition). */
    static CardCollection candidates(CostExile cost, SpellAbility ability, Player payer, boolean effect) {
        Card source = ability.getHostCard();
        CardCollection list = new CardCollection(cost.zoneRestriction != 1
            ? payer.getGame().getCardsIn(cost.from) : payer.getCardsIn(cost.from));
        list = CardLists.filter(list, CardPredicates.canExiledBy(ability, effect));
        return CardLists.getValidCards(list, cardType(cost).split(";"), payer, source, ability);
    }

    /** Whether {@code amount} cards of the cost can have {@code needed} types among them. */
    static boolean payable(CostExile cost, SpellAbility ability, Player payer, int amount) {
        int needed = typesNeeded(cost);
        if (needed < 0) {
            return true;
        }
        List<Card> list = candidates(cost, ability, payer, false);
        if (amount > list.size()) {
            return false;
        }
        int least = fewestCards(masks(list), 0, needed);
        return least >= 0 && least <= amount;
    }

    /**
     * {@code amount} cards of {@code preferred} with {@code needed} types among them: the cards are taken in the order
     * given, each one kept only if the rest can still be filled to reach the types; null if no choice can.
     */
    static List<Card> choose(List<Card> preferred, int needed, int amount) {
        int[] m = masks(preferred);
        if (amount > preferred.size()) {
            return null;
        }
        List<Card> chosen = new ArrayList<>();
        int union = 0;
        for (int i = 0; i < preferred.size() && chosen.size() < amount; i++) {
            int with = union | m[i];
            int slots = amount - chosen.size() - 1;
            int[] rest = Arrays.copyOfRange(m, i + 1, m.length);
            int more = fewestCards(rest, with, needed);
            if (more >= 0 && more <= slots && rest.length >= slots) {
                chosen.add(preferred.get(i));
                union = with;
            }
        }
        return chosen.size() == amount && Integer.bitCount(union) >= needed ? chosen : null;
    }

    /**
     * The cards of {@code left} that can be the next pick: with {@code chosen} and the picks after it ({@code amount} in
     * all), the {@code needed} types stay reachable.
     */
    static List<Card> feasible(List<Card> chosen, List<Card> left, int needed, int amount) {
        int have = 0;
        for (int m : masks(chosen)) {
            have |= m;
        }
        int[] lm = masks(left);
        int slots = amount - chosen.size() - 1;
        List<Card> out = new ArrayList<>();
        for (int i = 0; i < lm.length; i++) {
            int[] rest = new int[lm.length - 1];
            for (int j = 0, k = 0; j < lm.length; j++) {
                if (j != i) {
                    rest[k++] = lm[j];
                }
            }
            int more = fewestCards(rest, have | lm[i], needed);
            if (more >= 0 && more <= slots && rest.length >= slots) {
                out.add(left.get(i));
            }
        }
        return out;
    }

    private static int[] masks(List<Card> cards) {
        int[] out = new int[cards.size()];
        for (int i = 0; i < out.length; i++) {
            for (CardType.CoreType t : cards.get(i).getType().getCoreTypes()) {
                out[i] |= 1 << t.ordinal();
            }
        }
        return out;
    }

    /**
     * The fewest of {@code masks} whose types together with {@code have} make {@code needed} types; -1 if none do.
     * Breadth-first over the type sets reached (there are few card types).
     */
    static int fewestCards(int[] masks, int have, int needed) {
        if (Integer.bitCount(have) >= needed) {
            return 0;
        }
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        List<Integer> frontier = List.of(have);
        seen.add(have);
        for (int depth = 1; depth <= masks.length && !frontier.isEmpty(); depth++) {
            List<Integer> next = new ArrayList<>();
            for (int s : frontier) {
                for (int m : masks) {
                    int u = s | m;
                    if (Integer.bitCount(u) >= needed) {
                        return depth;
                    }
                    if (seen.add(u)) {
                        next.add(u);
                    }
                }
            }
            frontier = next;
        }
        return -1;
    }
}
