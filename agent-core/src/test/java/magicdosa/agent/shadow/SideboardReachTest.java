package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;
import magicdosa.agent.DeckFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which cards of our decks (the four training decks and the retired ones the harnesses use) can reach a sideboard: only
 * then does a search copy keep the sideboards (copy-cost study 2026-12-01, item 1).
 */
class SideboardReachTest {
    private static final File DECKS = new File(System.getProperty("magicdosa.decks", "../../decks"));

    @Test
    void ourDecksReachTheSideboardOnlyThroughKaheeraAndDevoid() throws Exception {
        magicdosa.agent.ForgeTestSetup.keys();
        Map<String, Set<String>> reach = new TreeMap<>();
        for (String f : new String[] {"IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck",
                "retired/EsperBlink.dck", "retired/Broodscale.dck"}) {
            Deck d = DeckFiles.load(new File(DECKS, f));
            Set<String> names = new TreeSet<>();
            for (DeckSection s : new DeckSection[] {DeckSection.Main, DeckSection.Sideboard, DeckSection.Commander}) {
                if (d.has(s)) {
                    for (PaperCard pc : d.get(s).toFlatList()) {
                        if (SideboardReach.scriptReaches(pc.getRules())) {
                            names.add(pc.getName());
                        }
                    }
                }
            }
            reach.put(f, names);
        }
        System.out.println("sideboard reach: " + reach);
        assertEquals(Set.of(), reach.get("IzzetProwess.dck"));
        assertEquals(Set.of(), reach.get("Yawgmoth.dck"));
        assertEquals(Set.of(), reach.get("RakdosMidrange.dck"));
        assertEquals(Set.of(), reach.get("retired/EsperBlink.dck"));
        assertEquals(Set.of("Kaheera, the Orphanguard"), reach.get("AzoriousControl.dck"));
        assertTrue(reach.get("retired/Broodscale.dck").containsAll(Set.of("Thief of Existence", "Sowing Mycospawn")),
            reach.get("retired/Broodscale.dck").toString());
    }

    @Test
    void wishesKarnAndLessonsReach() throws Exception {
        magicdosa.agent.ForgeTestSetup.keys();
        var cards = forge.StaticData.instance().getCommonCards();
        for (String n : new String[] {"Burning Wish", "Karn, the Great Creator", "Academic Dispute", "Lurrus of the Dream-Den"}) {
            assertTrue(SideboardReach.scriptReaches(cards.getCard(n).getRules()), n);
        }
        for (String n : new String[] {"Lightning Bolt", "Murktide Regent", "Mystical Dispute", "Surgical Extraction"}) {
            assertFalse(SideboardReach.scriptReaches(cards.getCard(n).getRules()), n);
        }
    }
}
