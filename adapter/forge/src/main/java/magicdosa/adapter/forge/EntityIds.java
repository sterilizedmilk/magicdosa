package magicdosa.adapter.forge;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Entity IDs of one Forge game (design: protocol 엔티티 ID; Q4). One counter per game starting at 1.
 *
 * Forge keeps a card's id across zone changes, so every zone entry gets a new entity ID here (CR 400.7). Moves are
 * found by comparing each card's zone with the last one seen ({@link #sync}), which also catches moves Forge makes
 * without a zone event (opening hands). Moves found together are issued in ascending order of their previous IDs.
 * Game-thread only.
 */
final class EntityIds {
    private static final ZoneType[] PLAYER_ZONES = {
        ZoneType.Library, ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command,
    };

    /** A card's zone change. {@code prevId} is 0 for a new object (token), {@code to} null for an object that ceased. */
    record Move(Card card, long prevId, long newId, ZoneType from, ZoneType to) {}

    private record Tracked(long id, ZoneType zone, Card card) {}

    private long next = 1;
    private final Map<Integer, Tracked> cards = new HashMap<>();
    private final Map<Integer, Long> stackInstances = new HashMap<>();
    private final Map<Integer, Long> stackSources = new HashMap<>();
    /** Triggered abilities by Forge SpellAbility id: the ID issued when they triggered (design: 유발된 순간). */
    private final Map<Integer, Long> triggers = new HashMap<>();
    private final Map<Long, Long> prevOf = new HashMap<>();
    /** A token that ceased to exist: its last entity ID and its Forge card number. */
    private final Map<Long, Integer> ceased = new HashMap<>();

    /**
     * Protocol 26 (pre-gen0 audit B2): the secret that orders IDs issued where no order may carry information (the
     * cards a game starts with, a library's cards at a shuffle). Derived from the game seed by the session and never
     * sent: before, the first IDs followed the decklist (Forge's card IDs), so every hidden card's identity followed
     * from its ID.
     */
    private long salt;

    /**
     * Search snapshots (prototype, 2026-12-18): the IDs of the session this game was copied from, by Forge card number;
     * the first sync issues the cards' IDs in that order (a copy of a copy names objects in the order the first copy
     * did, so an object made since the first copy still comes after the older ones). Null: the salted order.
     */
    Map<Integer, Long> inheritedOrder;

    /**
     * Search snapshots: the abilities on the stack (this game's Forge stack instance ids) with the IDs the session copied
     * from gave them; the first sync issues their IDs in that order, right after the cards' (else they would be issued
     * as observations first meet them, top of the stack first, while from issued them as they triggered).
     */
    Map<Integer, Long> inheritedStack;

    void salt(long salt) {
        this.salt = salt;
    }

    /** A key that orders cards by nothing a seat can see (only the salt and Forge's card ID decide it). */
    long orderKey(int forgeId, long round) {
        return mix64(salt ^ mix64(forgeId * 0x9E3779B97F4A7C15L + round * 0xC2B2AE3D27D4EB4FL));
    }

    /** SplittableRandom's finaliser (MurmurHash3 fmix64 variant 13). */
    static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    long issue() {
        return next++;
    }

    /**
     * New IDs for cards that stay in their zone (a library at a shuffle, protocol 26): {@code assignment} gives each
     * card its new ID, issued by the caller ({@link #issue}) or taken from the real game (shadow). Returns the moves,
     * from and to the same zone.
     */
    List<Move> reissue(Map<Card, Long> assignment) {
        List<Move> out = new ArrayList<>();
        for (Map.Entry<Card, Long> e : assignment.entrySet()) {
            Card c = e.getKey();
            Tracked t = cards.get(c.getId());
            if (t == null) {
                continue;
            }
            long id = e.getValue();
            cards.put(c.getId(), new Tracked(id, t.zone(), c));
            prevOf.put(id, t.id());
            next = Math.max(next, id + 1);
            out.add(new Move(c, t.id(), id, t.zone(), t.zone()));
        }
        return out;
    }

    /**
     * Shadow game: {@code c} is the object the real game named {@code id} (a game rebuilt from a turn-start snapshot).
     * Call before the first {@link #sync}.
     */
    void adopt(Card c, long id) {
        cards.put(c.getId(), new Tracked(id, c.getZone() == null ? null : c.getZone().getZoneType(), c));
        next = Math.max(next, id + 1);
    }

    /**
     * Shadow game with sampled hidden cards: {@code a} and {@code b} trade entity IDs (they also trade places, see
     * {@link ForgeGameSession#swapIdentity}).
     */
    void swap(Card a, Card b) {
        Tracked ta = cards.get(a.getId());
        Tracked tb = cards.get(b.getId());
        if (ta == null || tb == null) {
            return;
        }
        cards.put(a.getId(), new Tracked(tb.id(), tb.zone(), a));
        cards.put(b.getId(), new Tracked(ta.id(), ta.zone(), b));
    }

    /** Shadow game with sampled hidden cards: {@code b} (not tracked: from the sideboard) takes {@code a}'s ID. */
    void replace(Card a, Card b) {
        Tracked ta = cards.remove(a.getId());
        if (ta != null) {
            cards.put(b.getId(), new Tracked(ta.id(), ta.zone(), b));
        }
    }

    /** Shadow game: the next ID the real game will issue. */
    void continueFrom(long nextId) {
        next = Math.max(next, nextId);
    }

    long nextId() {
        return next;
    }

    /** Current entity ID of a card (0 when it has never been seen; call {@link #sync} first). */
    long idOf(Card c) {
        if (c == null) {
            return 0;
        }
        Tracked t = cards.get(c.getId());
        return t == null ? 0 : t.id();
    }

    /** The card that has entity ID {@code id} now, or null. */
    Card cardOf(long id) {
        for (Tracked t : cards.values()) {
            if (t.id() == id) {
                return t.card().getGame().getCardState(t.card());
            }
        }
        return null;
    }

    /**
     * The card that had entity ID {@code id} at any time: the card with that ID now, else the object it became through
     * its later zone changes (the IDs that name {@code id} as their previous ID), or null (a token that ceased).
     */
    Card cardOfFormer(long id) {
        long at = id;
        for (int guard = 0; guard < 10_000; guard++) {
            Card c = cardOf(at);
            if (c != null) {
                return c;
            }
            long later = 0;
            for (Map.Entry<Long, Long> e : prevOf.entrySet()) {
                if (e.getValue() == at) {
                    later = e.getKey();
                    break;
                }
            }
            if (later == 0) {
                return null;
            }
            at = later;
        }
        return null;
    }

    /**
     * The Forge card number of the object that had entity ID {@code id} at any time, a token that has ceased to exist
     * since included (a search copy made before it ceased still holds it under that number); -1 if unknown.
     */
    int cardNumberOfFormer(long id) {
        long at = id;
        for (int guard = 0; guard < 10_000; guard++) {
            Card c = cardOf(at);
            if (c != null) {
                return c.getId();
            }
            Integer gone = ceased.get(at);
            if (gone != null) {
                return gone;
            }
            long later = 0;
            for (Map.Entry<Long, Long> e : prevOf.entrySet()) {
                if (e.getValue() == at) {
                    later = e.getKey();
                    break;
                }
            }
            if (later == 0) {
                return -1;
            }
            at = later;
        }
        return -1;
    }

    /** Every tracked card (its current state) with its entity ID now. */
    void forEachCurrent(java.util.function.BiConsumer<Card, Long> each) {
        for (Tracked t : cards.values()) {
            each.accept(t.card().getGame().getCardState(t.card()), t.id());
        }
    }

    /** The ID the object had in its previous zone, 0 if none. */
    long prevIdOf(long id) {
        return prevOf.getOrDefault(id, 0L);
    }

    /** Every card currently in the game, in a fixed order (players, zones, zone order, then the stack). */
    static List<Card> allCards(Game game) {
        List<Card> out = new ArrayList<>();
        for (Player p : game.getRegisteredPlayers()) {
            for (ZoneType z : PLAYER_ZONES) {
                for (Card c : p.getCardsIn(z)) {
                    // Forge's effect cards ("... Effect" in the command zone) implement effects; they are not objects
                    if (z != ZoneType.Command || !c.isImmutable() || c.isEmblem()) {
                        out.add(c);
                    }
                }
            }
        }
        game.getStackZone().getCards().forEach(out::add);
        return out;
    }

    /** A card of a player's deck (not a token, not a copy of a spell): its first ID must not tell which card it is. */
    private static boolean initialCard(Card c) {
        return !c.isToken() && !c.isCopiedSpell() && !c.isImmutable();
    }

    /** The game's cards as {@link #sync} last listed them ({@link #allCards}), or null before the first sync. */
    private List<Card> lastAll;

    /**
     * {@link #allCards} as of the last {@link #sync}: the same list while no card has moved since (the caller's
     * reveal pass right after a sync; search cost 12-06, one walk of the game's cards instead of two per event).
     */
    List<Card> cardsAtLastSync() {
        return lastAll;
    }

    /** Finds every zone change since the last call and issues new IDs for them. */
    List<Move> sync(Game game) {
        record Pending(Card card, long prevId, ZoneType from, ZoneType to, int forgeId) {}
        List<Pending> pending = new ArrayList<>();
        // Forge card numbers are small per-game counters: a bit set, not a set of boxed integers (search cost 12-06:
        // this method runs at every game event of every search copy)
        java.util.BitSet present = new java.util.BitSet();
        List<Card> all = allCards(game);
        lastAll = all;
        for (Card c : all) {
            present.set(c.getId());
            ZoneType zone = c.getZone() == null ? null : c.getZone().getZoneType();
            Tracked t = cards.get(c.getId());
            if (t == null) {
                pending.add(new Pending(c, 0, null, zone, c.getId()));
            } else if (t.zone() != zone) {
                pending.add(new Pending(c, t.id(), t.zone(), zone, c.getId()));
            } else if (t.card() != c) {
                cards.put(c.getId(), new Tracked(t.id(), zone, c)); // Forge replaced the object in place (LKI copy)
            }
        }
        for (Map.Entry<Integer, Tracked> e : cards.entrySet()) { // read only: the pending moves are applied below
            Tracked t = e.getValue();
            // A card found in no zone is between zones (Forge fires events mid-move); only tokens cease to exist.
            if (!present.get(e.getKey()) && t.card().isToken()) {
                pending.add(new Pending(t.card(), t.id(), t.zone(), null, e.getKey()));
            }
        }
        // Q4: moves found together are issued by ascending previous ID. New objects: the cards a game starts with
        // (protocol 26) in an order that carries no information (orderKey), other new objects (tokens, spell copies)
        // in Forge's creation order
        Map<Integer, Long> inherited = inheritedOrder;
        inheritedOrder = null; // the first sync only
        pending.sort(Comparator.comparingLong((Pending p) -> p.prevId() == 0 ? Long.MAX_VALUE : p.prevId())
            .thenComparingLong((Pending p) -> p.prevId() == 0 && inherited != null
                ? inherited.getOrDefault(p.forgeId(), Long.MAX_VALUE) : 0)
            .thenComparingInt((Pending p) -> p.prevId() == 0 && initialCard(p.card()) ? 0 : 1)
            .thenComparingLong((Pending p) -> p.prevId() == 0 && initialCard(p.card()) ? orderKey(p.forgeId(), 0) : 0)
            .thenComparingInt(Pending::forgeId));
        List<Move> moves = new ArrayList<>();
        Map<Integer, Long> stackOrder = inherited == null ? null : inheritedStack;
        inheritedStack = null;
        for (Pending p : pending) {
            if (p.to() == null) {
                cards.remove(p.forgeId());
                ceased.put(p.prevId(), p.forgeId());
                moves.add(new Move(p.card(), p.prevId(), 0, p.from(), null));
                continue;
            }
            long id = issue();
            cards.put(p.forgeId(), new Tracked(id, p.to(), p.card()));
            if (p.prevId() != 0) {
                prevOf.put(id, p.prevId());
            }
            moves.add(new Move(p.card(), p.prevId(), id, p.from(), p.to()));
        }
        if (stackOrder != null) {
            stackOrder.entrySet().stream().sorted(Map.Entry.comparingByValue())
                .forEach(e -> stackInstances.computeIfAbsent(e.getKey(), k -> issue()));
        }
        return moves;
    }

    /**
     * ID of an ability instance on the stack: a triggered ability keeps the ID it got when it triggered, other
     * abilities get one the first time they are seen.
     */
    long abilityId(SpellAbilityStackInstance si) {
        return stackInstances.computeIfAbsent(si.getId(), k -> {
            Long triggered = triggers.get(si.getSpellAbility().getId());
            return triggered != null ? triggered : issue();
        });
    }

    /** Issues the ID of a triggered ability that just triggered. */
    long trigger(SpellAbility sa) {
        return triggers.computeIfAbsent(sa.getId(), k -> issue());
    }

    boolean hasTriggerId(SpellAbility sa) {
        return triggers.containsKey(sa.getId());
    }

    long triggerId(SpellAbility sa) {
        return triggers.getOrDefault(sa.getId(), 0L);
    }

    boolean hasAbilityId(SpellAbilityStackInstance si) {
        return stackInstances.containsKey(si.getId());
    }

    /** Remembers the source ID an ability was put on the stack with (it keeps it after the source moves). */
    void setSource(SpellAbilityStackInstance si, long sourceId) {
        stackSources.putIfAbsent(si.getId(), sourceId);
    }

    long sourceOf(SpellAbilityStackInstance si, long fallback) {
        return stackSources.getOrDefault(si.getId(), fallback);
    }
}
