package permitmill.journal;

import permitmill.grant.Offer;
import permitmill.inventory.Units;
import permitmill.lease.Lease;
import permitmill.queue.Ticket;
import permitmill.worker.Attempt;

public sealed interface Event permits Event.Capacity, Event.Submit, Event.Reserve, Event.Claim,
        Event.DropOffer, Event.Renew, Event.EndLease, Event.StartWork, Event.FinishWork, Event.Quota, Event.Revoke,
        Event.Augment {
    record Capacity(String resource, long quantity) implements Event {
    }

    record Quota(String tenant, String resource, long limit) implements Event {
    }

    record Submit(Ticket ticket) implements Event {
    }

    record Reserve(Offer offer) implements Event {
    }

    record Claim(long ticket, long term, long expiresAt) implements Event {
    }

    record DropOffer(long ticket) implements Event {
    }

    record Renew(long term, String key, long extension, long expiresAt) implements Event {
    }

    record EndLease(long term, Lease.End reason, String key) implements Event {
    }

    record Revoke(long term, String key, String reason) implements Event {
    }

    /** Grow an active term by a vector; the term and deadline are reused and the total is logged. */
    record Augment(long term, String key, Units addition, Units total) implements Event {
    }

    record StartWork(long attempt, long term, String payload) implements Event {
    }

    record FinishWork(long attempt, Attempt.Outcome outcome, String proof) implements Event {
    }
}
