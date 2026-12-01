package permitmill.grant.http;

import permitmill.grant.Authority;
import permitmill.grant.Offer;
import permitmill.inventory.Increment;
import permitmill.inventory.Ledger;
import permitmill.journal.Journal;
import permitmill.lease.Lease;
import permitmill.lease.Receipt;
import permitmill.lease.Revocation;
import permitmill.worker.Attempt;

import java.util.Map;
import java.util.TreeMap;

import static permitmill.grant.http.Json.object;

public final class Representation {
    private Representation() {
    }

    public static Map<String, Object> request(Authority.RequestView view) {
        var ticket = view.ticket();
        return object("id", ticket.id(), "tenant", ticket.tenant(), "key", ticket.key(), "units", ticket.requested().amounts(),
            "priority", ticket.priority(), "durationMillis", ticket.duration(), "enqueuedAt", ticket.enqueuedAt(),
            "stage", ticket.stage().name(), "offer", offer(view.offer()), "lease", lease(view.lease()),
            "attempt", attempt(view.attempt()));
    }

    public static Map<String, Object> lease(Lease lease) {
        if (lease == null) {
            return null;
        }
        return object("term", lease.term(), "request", lease.ticketId(), "tenant", lease.tenant(), "units",
            lease.units().amounts(), "beganAt", lease.beganAt(), "expiresAt", lease.expiresAt(), "endedAt",
            lease.active() ? null : lease.endedAt(), "outcome", lease.end().name());
    }

    private static Map<String, Object> offer(Offer offer) {
        if (offer == null) {
            return null;
        }
        return object("request", offer.ticketId(), "offeredAt", offer.offeredAt(), "expiresAt", offer.expiresAt());
    }

    public static Map<String, Object> attempt(Attempt attempt) {
        if (attempt == null) {
            return null;
        }
        return object("id", attempt.id(), "term", attempt.term(), "tenant", attempt.tenant(), "startedAt",
            attempt.startedAt(), "endedAt", attempt.running() ? null : attempt.endedAt(), "outcome",
            attempt.outcome().name(), "proof", attempt.proof());
    }

    public static Map<String, Object> receipt(Receipt receipt) {
        return object("term", receipt.term(), "kind", receipt.kind().name(), "key", receipt.key(),
            "argument", receipt.argument(), "effectiveAt", receipt.effectiveAt(), "expiresAt", receipt.expiresAt(),
            "outcome", receipt.outcome().name());
    }

    public static Map<String, Object> proof(Authority.OccupancyProof proof) {
        return object("lease", lease(proof.lease()), "heldUnits", proof.held().amounts(),
            "attempt", attempt(proof.attempt()), "effectiveAt", proof.effectiveAt(),
            "journalSequence", proof.journalSequence());
    }

    public static Map<String, Object> revocation(Revocation receipt) {
        return object("term", receipt.term(), "key", receipt.key(), "reason", receipt.reason(),
            "effectiveAt", receipt.effectiveAt(), "priorDeadline", receipt.priorDeadline(), "outcome", "REVOKED");
    }

    public static Map<String, Object> audit(Authority.Audit audit) {
        return object("now", audit.now(), "journal", journal(audit.journal()), "inventory", inventory(audit.stocks()),
            "stock", stock(audit.stocks()),
            "increments", audit.increments().stream().map(item -> increment(item, audit.now())).toList(),
            "quotas", quotas(audit.quotas()), "waiting", audit.waiting(),
            "offers", audit.offers().stream().map(Representation::offer).toList(),
            "leases", audit.leases().stream().map(Representation::lease).toList(),
            "attempts", audit.attempts().stream().map(Representation::attempt).toList(), "receipts", audit.receipts());
    }

    /** Status is the effective state at {@code now}: a due entry stops granting before its sweep is journaled. */
    public static Map<String, Object> increment(Increment increment, long now) {
        boolean active = increment.active() && now < increment.expiresAt();
        return object("key", increment.key(), "resource", increment.resource(), "quantity", increment.quantity(),
            "registeredAt", increment.registeredAt(), "expiresAt", increment.expiresAt(),
            "status", active ? "ACTIVE" : "EXPIRED");
    }

    public static Map<String, Object> journal(Journal.Metadata metadata) {
        return object("format", 1, "sequence", metadata.seq(), "effectiveTime", metadata.effectiveTime(),
            "validBytes", metadata.validBytes(), "discardedTailBytes", metadata.discardedTailBytes(),
            "sessionFlushes", metadata.flushes());
    }

    private static Map<String, Object> quotas(Map<String, Map<String, Ledger.Quota>> input) {
        var result = new TreeMap<String, Object>();
        input.forEach((tenant, resources) -> {
            var positions = new TreeMap<String, Object>();
            resources.forEach((resource, value) -> positions.put(resource, object("limit", value.limit(),
                "occupied", value.occupied(), "available", value.available(), "debt", value.debt())));
            result.put(tenant, positions);
        });
        return result;
    }

    private static Map<String, Object> inventory(Map<String, Ledger.Stock> stocks) {
        var result = new TreeMap<String, Object>();
        stocks.forEach((name, value) -> result.put(name,
            object("capacity", value.capacity(), "occupied", value.occupied(),
                "available", value.available(), "debt", value.debt())));
        return result;
    }

    /** Full reconciliation of resident capacity, remaining increments and debt per resource. */
    private static Map<String, Object> stock(Map<String, Ledger.Stock> stocks) {
        var result = new TreeMap<String, Object>();
        stocks.forEach((name, value) -> result.put(name,
            object("resident", value.resident(), "increments", value.increments(), "capacity", value.capacity(),
                "occupied", value.occupied(), "available", value.available(), "debt", value.debt())));
        return result;
    }
}
