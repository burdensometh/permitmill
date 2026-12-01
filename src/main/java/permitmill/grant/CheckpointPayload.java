package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.journal.Journal;
import permitmill.lease.LeaseTable;
import permitmill.queue.WaitingRoom;
import permitmill.worker.ActionTable;

import java.util.Objects;

/** Immutable contents of one checkpoint: a bound journal position plus the full authority state. */
public record CheckpointPayload(Journal.Anchor anchor, long effectiveTime,
                                Ledger ledger, WaitingRoom queue, OfferTable offers,
                                LeaseTable leases, ActionTable attempts) {
    public CheckpointPayload {
        Objects.requireNonNull(anchor);
        Objects.requireNonNull(ledger);
        Objects.requireNonNull(queue);
        Objects.requireNonNull(offers);
        Objects.requireNonNull(leases);
        Objects.requireNonNull(attempts);
        if (effectiveTime < 0 || anchor.effectiveTime() != effectiveTime) {
            throw new IllegalArgumentException("checkpoint time does not match its anchor");
        }
    }
}
