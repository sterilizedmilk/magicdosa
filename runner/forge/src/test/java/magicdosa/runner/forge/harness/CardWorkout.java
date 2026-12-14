package magicdosa.runner.forge.harness;

import com.google.common.eventbus.Subscribe;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.event.GameEventGameStarted;
import forge.game.event.GameEventShuffle;
import forge.game.player.Player;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import magicdosa.adapter.forge.ForgeGameSession;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Sideboard card workout (2026-12-14, user: "그냥 그게 패에 있고 시전할수 있는 게임을 만들어"; the standard check when cards
 * or decks are added, docs/card-pool-addition.md): a real game, played and logged exactly as production plays it, whose
 * start is arranged so that a card is in a seat's opening hand with the mana and the targets its effect needs.
 *
 * <p>A scenario file names, per seat (0 = deck0, 1 = deck1), cards for the opening hand, the battlefield and the
 * graveyard:
 * <pre>
 * card Murktide Regent                 # the card under test (reports only)
 * 0 hand Murktide Regent; Lightning Bolt
 * 0 battlefield Steam Vents; Steam Vents; Mountain
 * 0 graveyard Preordain; Mishra's Bauble
 * 1 battlefield Blood Crypt; Marsh Flats
 * </pre>
 * Every named card is one of that seat's dealt cards: taken from its library, or, when the 60 of this game has no copy
 * left (a sideboard card in game 1), from its sideboard, with a library card that no line names going to the sideboard in
 * exchange (so the 75 stays the deck's 75 and the 60 a sideboarded 60), and the seat's current deck (the 60 and 15 it
 * is told it plays) takes the same exchange. A card that is in neither is reported and left out. Hand cards go on top of the library in the order given, so the opening seven draws them. A mulligan's shuffle
 * (before turn 1) ends with them on top again, so every new seven has them too; which cards a London mulligan puts
 * back stays the seat's own choice. Battlefield cards enter untapped and without summoning sickness; graveyard cards
 * are put there.
 *
 * <p>Where: at {@link GameEventGameStarted}, after the zones are dealt and shuffled (and after sideboarding in games 2
 * and 3) and before the opening hands. The arrangement moves cards between zones without game actions (no triggers,
 * no replacement prompts, no events of ours), so it happens before the game-start snapshot the adapter takes on the
 * same event: Guava's event bus hands an event to the subscribers of its own class before those of its supertypes, and
 * the session subscribes to {@code GameEvent}. The snapshot, its privileged record and the shadow game (rebuilt from
 * the last turn-0 snapshot) all start from the arranged state; from there the game, its log and the shadow run as in
 * production. Each arranged game prints one {@code WORKOUT} line.
 *
 * <p>The mulligan re-arrangement works the same way: on {@link GameEventShuffle} this class reorders the library before
 * the session handles the event (it reads the order the shuffle left and re-identifies the library), so the log, the
 * privileged record and the shadow see that order as the shuffle's result. Only library order changes, as a shuffle
 * would. It prints one {@code WORKOUT ... mulligan} line per shuffle.
 *
 * <p>HeadToHead {@code -Dmagicdosa.workout=<scenario file>} applies it to every game of the run.
 */
public final class CardWorkout {
    /** What a seat gets: zone -> card names, in file order. */
    private final Map<Integer, Map<ZoneType, List<String>>> seats = new TreeMap<>();
    final String card;
    final String name;

    private CardWorkout(String name, String card) {
        this.name = name;
        this.card = card;
    }

    static CardWorkout read(Path file) throws Exception {
        String card = null;
        List<String[]> lines = new ArrayList<>();
        for (String raw : Files.readAllLines(file)) {
            String line = raw.replaceAll("#.*", "").strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("card ")) {
                card = line.substring(5).strip();
                continue;
            }
            String[] f = line.split("\\s+", 3);
            if (f.length != 3 || !f[0].matches("[01]")) {
                throw new IllegalArgumentException(file + ": expected '<seat 0|1> hand|battlefield|graveyard <cards>', got: " + raw);
            }
            lines.add(f);
        }
        CardWorkout w = new CardWorkout(file.getFileName().toString().replaceAll("\\.txt$", ""), card);
        for (String[] f : lines) {
            ZoneType zone = switch (f[1]) {
                case "hand" -> ZoneType.Hand;
                case "battlefield" -> ZoneType.Battlefield;
                case "graveyard" -> ZoneType.Graveyard;
                default -> throw new IllegalArgumentException(file + ": unknown zone " + f[1]);
            };
            List<String> names = w.seats.computeIfAbsent(Integer.parseInt(f[0]), k -> new EnumMap<>(ZoneType.class))
                .computeIfAbsent(zone, k -> new ArrayList<>());
            for (String n : f[2].split(";")) {
                if (!n.isBlank()) {
                    names.add(n.strip());
                }
            }
        }
        return w;
    }

    /** Subscribes the arrangement to {@code game} (call before the game starts: RandomGames' onGame hook). */
    void attach(Game game, ForgeGameSession session, String match) {
        String label = match + "-g" + (game.getMatch().getOutcomes().size() + 1);
        boolean[] arranged = {false};
        game.subscribeToEvents(new Object() {
            @Subscribe
            public void started(GameEventGameStarted e) {
                arrange(game, session, label);
                arranged[0] = true;
            }

            @Subscribe
            public void shuffled(GameEventShuffle e) {
                // a mulligan's shuffle (the dealing shuffles come before the arrangement, in-game ones after turn 0)
                if (arranged[0] && game.getPhaseHandler().getTurn() < 1) {
                    retop(game, session, game.getPlayer(e.player()), label);
                }
            }
        });
    }

    /** After a mulligan's shuffle: the seat's scenario hand cards back on top of its library, in file order. */
    private void retop(Game game, ForgeGameSession session, Player p, String label) {
        int seat = session.seat(p);
        List<String> hand = seats.getOrDefault(seat, Map.of()).getOrDefault(ZoneType.Hand, List.of());
        if (hand.isEmpty()) {
            return;
        }
        PlayerZone library = p.getZone(ZoneType.Library);
        List<Card> top = new ArrayList<>();
        for (String n : hand) {
            Card c = library.getCards().stream().filter(x -> x.getName().equals(n) && !top.contains(x)).findFirst()
                .orElse(null);
            if (c != null) {
                top.add(c);
            }
        }
        for (int i = top.size() - 1; i >= 0; i--) {
            library.remove(top.get(i));
            library.add(top.get(i), 0);
        }
        System.out.println("WORKOUT " + name + " " + label + ": mulligan, seat " + seat + " library top " + names(top));
    }

    private void arrange(Game game, ForgeGameSession session, String label) {
        StringBuilder report = new StringBuilder("WORKOUT " + name + " " + label + ":");
        for (Player p : game.getRegisteredPlayers()) {
            int seat = session.seat(p);
            Map<ZoneType, List<String>> want = seats.get(seat);
            if (want == null) {
                continue;
            }
            Set<String> named = new LinkedHashSet<>();
            want.values().forEach(named::addAll);
            PlayerZone library = p.getZone(ZoneType.Library);
            PlayerZone sideboard = p.getZone(ZoneType.Sideboard);
            List<String> swapped = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            Map<ZoneType, List<Card>> taken = new EnumMap<>(ZoneType.class);
            for (ZoneType zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard)) {
                for (String n : want.getOrDefault(zone, List.of())) {
                    Card c = first(library, n);
                    if (c == null) {
                        Card in = first(sideboard, n);
                        Card out = in == null ? null : library.getCards().stream()
                            .filter(x -> !x.isLand() && !named.contains(x.getName())).findFirst().orElse(null);
                        if (in == null || out == null) {
                            missing.add(n);
                            continue;
                        }
                        sideboard.remove(in);
                        library.remove(out);
                        sideboard.add(out);
                        // the same exchange in the seat's current deck (the 60 and 15 the agent is told it plays, and
                        // what the shadow builds from), as sideboarding between games does
                        Deck deck = p.getRegisteredPlayer().getDeck();
                        deck.getMain().remove((PaperCard) out.getPaperCard());
                        deck.getMain().add((PaperCard) in.getPaperCard());
                        if (deck.has(DeckSection.Sideboard)) {
                            deck.get(DeckSection.Sideboard).remove((PaperCard) in.getPaperCard());
                            deck.get(DeckSection.Sideboard).add((PaperCard) out.getPaperCard());
                        }
                        swapped.add(n + " for " + out.getName());
                        c = in;
                    } else {
                        library.remove(c);
                    }
                    taken.computeIfAbsent(zone, k -> new ArrayList<>()).add(c);
                }
            }
            List<Card> hand = taken.getOrDefault(ZoneType.Hand, List.of());
            for (int i = hand.size() - 1; i >= 0; i--) {
                library.add(hand.get(i), 0); // top of the library: the opening seven draws them in this order
            }
            for (Card c : taken.getOrDefault(ZoneType.Battlefield, List.of())) {
                p.getZone(ZoneType.Battlefield).add(c);
                c.setTapped(false);
                c.setSickness(false);
            }
            for (Card c : taken.getOrDefault(ZoneType.Graveyard, List.of())) {
                p.getZone(ZoneType.Graveyard).add(c);
            }
            report.append(" seat ").append(seat).append(" hand ").append(names(hand))
                .append(" battlefield ").append(names(taken.getOrDefault(ZoneType.Battlefield, List.of())))
                .append(" graveyard ").append(names(taken.getOrDefault(ZoneType.Graveyard, List.of())));
            if (!swapped.isEmpty()) {
                report.append(" swapped in ").append(swapped);
            }
            if (!missing.isEmpty()) {
                report.append(" MISSING ").append(missing);
            }
            report.append(';');
        }
        System.out.println(report);
    }

    private static Card first(PlayerZone zone, String name) {
        for (Card c : zone.getCards()) {
            if (c.getName().equals(name)) {
                return c;
            }
        }
        return null;
    }

    private static List<String> names(List<Card> cards) {
        return cards.stream().map(Card::getName).toList();
    }
}
