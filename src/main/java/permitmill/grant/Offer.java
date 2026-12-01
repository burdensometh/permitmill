package permitmill.grant;

import permitmill.inventory.Units;
import permitmill.queue.Allocator;

import java.util.List;
import java.util.Objects;

/**
 * A live offer for one ticket. The chosen vector is the complete combination selected against
 * stock at offer time; that same vector is what the ledger reserved and what a claim leases.
 */
public record Offer(long ticketId, long offeredAt, long expiresAt, List<Units> chosen) {
    public Offer {
        Objects.requireNonNull(chosen, "chosen");
        chosen = List.copyOf(chosen);
        if (ticketId < 1 || offeredAt < 0 || expiresAt <= offeredAt || chosen.isEmpty()) {
            throw new IllegalArgumentException("invalid offer");
        }
    }

    public boolean expiredAt(long now) {
        return now >= expiresAt;
    }

    /** The actual vector deducted for this offer. */
    public Units units() {
        return Allocator.total(chosen);
    }
}
