package permitmill.journal;

import permitmill.grant.Offer;
import permitmill.lease.Lease;
import permitmill.queue.Ticket;
import permitmill.worker.Attempt;

public sealed interface Event permits Event.Capacity, Event.Submit, Event.Reserve, Event.Claim,
        Event.DropOffer, Event.Renew, Event.EndLease, Event.StartWork, Event.FinishWork, Event.Quota, Event.Revoke,
        Event.Increment, Event.ExpireIncrement {
    record Capacity(String resource, long quantity) implements Event {
    }

    record Increment(String key, String resource, long quantity, long expiresAt) implements Event {
    }

    record ExpireIncrement(String key) implements Event {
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

    record StartWork(long attempt, long term, String payload) implements Event {
    }

    record FinishWork(long attempt, Attempt.Outcome outcome, String proof) implements Event {
    }
}
