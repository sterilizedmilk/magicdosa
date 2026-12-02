package magicdosa.agent.shadow;

import forge.card.CardRules;
import forge.card.ICardFace;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether anything in a game can reach a sideboard (copy-cost study 2026-12-01, item 1): a card that fetches from outside
 * the game (wishes, Karn, learn), a companion, or a static ability that works in every zone (devoid). When nothing
 * does, a search copy can leave the sideboards out (they are 30 of about 150 cards a copy builds) without changing what
 * the copy plays. Decided from the card scripts, so a new deck needs no list: a card is a reach when one of its faces
 * names the sideboard, a companion, devoid, learn, an all-zones effect (other than one about casting the card itself) or
 * "outside the game".
 */
final class SideboardReach {
    private static final String[] SCRIPT_MARKS = {
        "Sideboard", "Companion", "Devoid", "$ Learn", "EffectZone$ All", "OutsideGame",
    };
    private static final Map<CardRules, Boolean> BY_RULES = new ConcurrentHashMap<>();
    private static final ZoneType[] ZONES = {
        ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Library, ZoneType.Exile, ZoneType.Command,
        ZoneType.Sideboard,
    };

    private SideboardReach() {}

    /** True if any card of the game (every player's zones, the sideboards included, and the stack) can reach a sideboard. */
    static boolean anyIn(Game game) {
        for (Player p : game.getPlayers()) {
            for (ZoneType z : ZONES) {
                for (Card c : p.getCardsIn(z)) {
                    if (reaches(c)) {
                        return true;
                    }
                }
            }
        }
        for (Card c : game.getStackZone().getCards()) {
            if (reaches(c)) {
                return true;
            }
        }
        return false;
    }

    /** A card's reach, from its script; a card without rules (an effect, a token without a script) by its own texts. */
    static boolean reaches(Card c) {
        IPaperCard pc = c.getPaperCard();
        CardRules rules = pc == null ? null : pc.getRules();
        if (rules != null) {
            return BY_RULES.computeIfAbsent(rules, SideboardReach::scriptReaches);
        }
        if (marked(c.getOracleText())) {
            return true;
        }
        for (String v : c.getSVars().values()) {
            if (marked(v)) {
                return true;
            }
        }
        return false;
    }

    static boolean scriptReaches(CardRules rules) {
        if (face(rules.getMainPart()) || face(rules.getOtherPart())) {
            return true;
        }
        if (rules.getSpecializeParts() != null) {
            for (ICardFace f : rules.getSpecializeParts().values()) {
                if (face(f)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean face(ICardFace f) {
        if (f == null) {
            return false;
        }
        if (f.getOracleText() != null && f.getOracleText().toLowerCase(java.util.Locale.ROOT).contains("outside the game")) {
            return true;
        }
        for (Iterable<String> lines : java.util.List.of(f.getAbilities(), f.getTriggers(), f.getStaticAbilities(),
                f.getReplacements(), f.getKeywords())) {
            for (String s : lines) {
                if (marked(s)) {
                    return true;
                }
            }
        }
        for (Map.Entry<String, String> v : f.getVariables()) {
            if (marked(v.getValue())) {
                return true;
            }
        }
        return false;
    }

    private static boolean marked(String s) {
        if (s == null) {
            return false;
        }
        for (String m : SCRIPT_MARKS) {
            if (s.contains(m) && !(m.equals("EffectZone$ All") && SELF_CAST.matcher(s).find())) {
                return true;
            }
        }
        return s.toLowerCase(java.util.Locale.ROOT).contains("outside the game");
    }

    /**
     * An all-zones static ability about casting the card itself (its own cost reduction or increase, an alternative or
     * optional cost, flash, "can't be cast"): read only when that card is cast, so from a sideboard it reaches nothing.
     */
    private static final java.util.regex.Pattern SELF_CAST = java.util.regex.Pattern.compile(
        "Mode\\$ (ReduceCost|RaiseCost|AlternativeCost|OptionalCost|CastWithFlash|CantBeCast)\\b.*(Card|Spell)\\.Self\\b"
            + "|(Card|Spell)\\.Self\\b.*Mode\\$ (ReduceCost|RaiseCost|AlternativeCost|OptionalCost|CastWithFlash|CantBeCast)\\b");
}
