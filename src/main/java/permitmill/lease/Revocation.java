package permitmill.lease;

import permitmill.queue.Ticket;

import java.util.regex.Pattern;

public record Revocation(long term, String key, String reason, long effectiveAt, long priorDeadline) {
    private static final Pattern REASON = Pattern.compile("[A-Za-z0-9 .,!?_:/-]{1,120}");

    public Revocation {
        Ticket.checkIdentifier(key);
        checkReason(reason);
        if (term < 1 || effectiveAt < 0 || priorDeadline <= effectiveAt) {
            throw new IllegalArgumentException("invalid revocation time or term");
        }
    }

    public static void checkReason(String reason) {
        if (reason == null || !REASON.matcher(reason).matches() || reason.isBlank()) {
            throw new IllegalArgumentException("invalid revocation reason");
        }
    }
}
