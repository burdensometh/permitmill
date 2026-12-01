package permitmill.queue;

/** Durable response for abandoning a request that has not received an offer. */
public record Cancellation(long ticket, String key, String reason, long effectiveAt) {
    public Cancellation {
        Ticket.checkIdentifier(key);
        reason = reason == null ? "" : reason;
        Ticket.checkReason(reason);
        if (ticket < 1 || effectiveAt < 0) {
            throw new IllegalArgumentException("invalid cancellation");
        }
    }
}
