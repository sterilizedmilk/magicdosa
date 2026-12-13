package magicdosa.agent.search;

import magicdosa.protocol.v1.AvailableMana;
import magicdosa.protocol.v1.ColorSetMana;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Encoder 12 item 2b: the most colours a payment can have, by Hall's condition over the colour sets. */
class ChoiceBoundsColoursTest {

    /** Sources by colour set: each string is one source's colours; the summary's amount of a set counts the sources meeting it. */
    private static AvailableMana of(String... sources) {
        AvailableMana.Builder b = AvailableMana.newBuilder().setTotal(sources.length);
        String colors = "WUBRG";
        for (int set = 1; set < 32; set++) {
            int n = 0;
            for (String s : sources) {
                for (char ch : s.toCharArray()) {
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
            if (n > 0) {
                b.addColorSets(ColorSetMana.newBuilder().setColors(name.toString()).setAmount(n));
            }
        }
        return b.build();
    }

    @Test
    void hallsConditionCountsDistinctColours() {
        assertEquals(1, ChoiceBounds.colours(of("W", "W", "W"), 3));
        assertEquals(3, ChoiceBounds.colours(of("W", "U", "B"), 3));
        assertEquals(2, ChoiceBounds.colours(of("W", "U", "B"), 2), "at most the mana paid");
        // two dual lands make at most two colours, though three colours appear
        assertEquals(2, ChoiceBounds.colours(of("WU", "WU", "B"), 2));
        assertEquals(3, ChoiceBounds.colours(of("WU", "WU", "B"), 5));
        assertEquals(2, ChoiceBounds.colours(of("WUB", "WUB"), 5), "two sources, two colours");
        assertEquals(5, ChoiceBounds.colours(of("WUBRG", "WUBRG", "WUBRG", "WUBRG", "WUBRG"), 5));
        assertEquals(0, ChoiceBounds.colours(of(), 4));
    }
}
