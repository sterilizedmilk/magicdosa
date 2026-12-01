package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.card.Card;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import magicdosa.adapter.forge.SideEffectReactions;
import magicdosa.adapter.forge.SideEffectReactions.Effect;
import magicdosa.agent.DeckFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Planning decision 6 (12-01): which cards of the four decks (main and sideboard) have an exception mana ability (its
 * side effects) and which react to such a side effect (rule 2: an empty-stack stop with only exception mana abilities
 * is asked when one of them is in a public zone). Read mechanically from the scripts; the list is printed for the
 * report.
 */
class SideEffectReactionsDeckTest {
    static final List<String> DECKS = List.of("IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck");

    @Test
    void fourDeckExceptionsAndReactors() throws Exception {
        Scenario.keys(); // initialises Forge
        Map<String, Set<Effect>> exceptions = new TreeMap<>();
        Map<String, Set<Effect>> reactors = new TreeMap<>();
        for (String file : DECKS) {
            Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), file));
            Set<String> names = new TreeSet<>();
            for (DeckSection sec : List.of(DeckSection.Main, DeckSection.Sideboard)) {
                if (deck.has(sec)) {
                    deck.get(sec).forEach(e -> names.add(e.getKey().getName()));
                }
            }
            Scenario s = new Scenario("reactions-" + file, 3, 0);
            s.seat(0).deck("Island", 60).library("Island", "Island", "Island");
            for (String n : names) {
                s.seat(0).deck(n, 1).hand(n);
            }
            s.seat(1).deck("Island", 60).library("Island", "Island").hand("Island");
            var built = s.build();
            for (Card c : built.game().getPlayers().get(0).getCardsIn(ZoneType.Hand)) {
                for (SpellAbility ma : c.getManaAbilities()) {
                    if (!magicdosa.adapter.forge.AgentPlayerController.manaOnly(ma)
                            && !magicdosa.adapter.forge.ManaSources.filterOnly(ma)) {
                        exceptions.computeIfAbsent(file + ": " + c.getName(), k -> EnumSet.noneOf(Effect.class))
                            .addAll(SideEffectReactions.effects(ma));
                    }
                }
                for (Effect e : Effect.values()) {
                    if (SideEffectReactions.reacts(c, e)) {
                        reactors.computeIfAbsent(file + ": " + c.getName(), k -> EnumSet.noneOf(Effect.class)).add(e);
                    }
                }
            }
        }
        System.out.println("DECISION6 exception mana abilities (side effects): " + exceptions);
        System.out.println("DECISION6 reactors (rule 2): " + reactors);
        assertEquals(EnumSet.of(Effect.LIFE), exceptions.get("IzzetProwess.dck: Fiery Islet"));
        // cards the oracle table does not map yet are not built (the Yawgmoth and Rakdos cards before deck-intro's table)
        if (exceptions.containsKey("Yawgmoth.dck: City of Brass")) {
            assertTrue(exceptions.get("Yawgmoth.dck: City of Brass").contains(Effect.DAMAGE), exceptions.toString());
        }
        if (exceptions.containsKey("Yawgmoth.dck: Gilded Goose")) {
            assertTrue(exceptions.get("Yawgmoth.dck: Gilded Goose").contains(Effect.SACRIFICE), exceptions.toString());
        }
    }
}
