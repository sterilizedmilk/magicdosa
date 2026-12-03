package magicdosa.adapter.forge;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.zone.ZoneType;

import java.util.List;

/**
 * "Exile ... until this leaves the battlefield" (Seam Rip). Forge keeps the exiled cards in the host's until-leaves list
 * and returns them by a command on the host, a closure over the game that made it. A game made anew (a search copy, a
 * shadow rebuilt from a snapshot) gets the link here: the cards in the host's list, their exiled-with link, and a
 * command that, when the host leaves, puts each card still in exile back where it was taken from.
 */
public final class UntilLeaves {
    private UntilLeaves() {
    }

    /** Links {@code held} (in exile) to {@code host}; {@code origins}: per card, the zone it returns to. */
    public static void link(Game game, Card host, List<Card> held, List<ZoneType> origins) {
        if (held.isEmpty()) {
            return;
        }
        for (Card c : held) {
            host.addUntilLeavesBattlefield(c);
            c.setExiledWith(host);
            c.setExiledBy(host.getController());
        }
        List<Card> cards = List.copyOf(held);
        List<ZoneType> to = List.copyOf(origins);
        host.addLeavesPlayCommand(new forge.GameCommand() {
            private static final long serialVersionUID = 1L;

            @Override
            public void run() {
                for (int i = 0; i < cards.size(); i++) {
                    Card c = game.getCardState(cards.get(i), null);
                    if (c == null || !c.isInZone(ZoneType.Exile) || !host.getUntilLeavesBattlefield().contains(c)) {
                        continue;
                    }
                    game.getAction().moveTo(to.get(i), c, null, null);
                }
            }
        });
    }
}
