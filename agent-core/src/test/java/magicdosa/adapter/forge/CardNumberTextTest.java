package magicdosa.adapter.forge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Leak re-audit L2: engine text sent to agent-core (effect descriptions, prompts, option labels) carries no Forge card
 * numbers, which follow the decklist and stay with a card through zone changes that give it new entity IDs.
 */
class CardNumberTextTest {

    @Test
    void forgeCardNumbersAreLeftOut() {
        assertEquals("Teferi, Time Raveler's Effect", ForgeGameSession.withoutCardNumbers("Teferi, Time Raveler (37)'s Effect"));
        assertEquals("No More Lies", ForgeGameSession.withoutCardNumbers("No More Lies (118)"));
        assertEquals("Exile Quantum Riddler at the beginning of the next end step.",
            ForgeGameSession.withoutCardNumbers("Exile Quantum Riddler (244) at the beginning of the next end step."));
        assertEquals("Warped Quantum Riddler", ForgeGameSession.withoutCardNumbers("Warped Quantum Riddler (244)"));
        assertEquals("Choose a mode (1 or 2)", ForgeGameSession.withoutCardNumbers("Choose a mode (1 or 2)"));
        assertEquals("", ForgeGameSession.withoutCardNumbers(""));
        assertEquals(null, ForgeGameSession.withoutCardNumbers(null));
    }
}
