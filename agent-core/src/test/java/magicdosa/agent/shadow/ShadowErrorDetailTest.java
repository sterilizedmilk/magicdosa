package magicdosa.agent.shadow;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The detail a shadow error is logged with: the exception's class, message, causes and stack, bounded in size. */
class ShadowErrorDetailTest {

    @Test
    void theDetailNamesTheCausesAndStaysBounded() {
        RuntimeException e = new IllegalStateException("outer", new IllegalArgumentException("inner"));
        String d = ShadowGame.describe(e);
        assertTrue(d.startsWith("java.lang.IllegalStateException: outer\n"), d);
        assertTrue(d.contains("Caused by: java.lang.IllegalArgumentException: inner\n"), d);
        assertTrue(d.contains("    at magicdosa.agent.shadow.ShadowErrorDetailTest."), d);

        // a cycle of causes and a huge message do not make it unbounded
        RuntimeException a = new RuntimeException("x".repeat(50_000));
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        String big = ShadowGame.describe(a);
        assertTrue(big.length() <= ShadowGame.DESCRIBE_MAX_CHARS + 40, "length " + big.length());
        assertTrue(big.endsWith("... truncated"), big.substring(big.length() - 40));
    }
}
