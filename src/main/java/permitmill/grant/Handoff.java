package permitmill.grant;

/**
 * A predictability guard for a higher-priority request that can only be satisfied
 * once one active lease releases its units. The recorded deadline is the lease
 * expiry that existed when the guard was established; that lease cannot be renewed
 * past it for as long as the guard holds.
 */
public record Handoff(long ticket, long term, long expiresAt) {
    public Handoff {
        if (ticket < 1 || term < 1 || expiresAt < 1) {
            throw new IllegalArgumentException("invalid handoff");
        }
    }
}
