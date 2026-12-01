package magicdosa.protocol;

/** Version numbers checked at game start (see the design doc, protocol section). Bump on every structural change. */
public final class Versions {
    /** Schema of the messages in proto/magicdosa/v1. */
    public static final int PROTOCOL = 31; // 31 (2026-12-02): SearchSkipReason STACK_NOT_COPYABLE, NO_ANCHOR (P4′ policy head where search cannot copy). 30 (2026-12-01): mana payment A′ (paid_source_ids, cost_after, ManaSourceCandidate.life)

    private Versions() {
    }
}
