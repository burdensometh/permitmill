package permitmill.lease;

import permitmill.inventory.Units;
import permitmill.queue.Ticket;

import java.util.Objects;

public record Lease(long term, long ticketId, String tenant, Units units, long beganAt,
                    long expiresAt, long endedAt, End end) {
    public enum End {
        ACTIVE, RELEASED, EXPIRED, WORK_SUCCEEDED, WORK_FAILED, REVOKED
    }

    public Lease {
        Objects.requireNonNull(end);
        Ticket.checkIdentifier(tenant);
        Objects.requireNonNull(units);
        if (term < 1 || ticketId < 1 || units.isEmpty() || beganAt < 0 || expiresAt <= beganAt) {
            throw new IllegalArgumentException("invalid lease");
        }
        if (end == End.ACTIVE && endedAt != -1 || end != End.ACTIVE && endedAt < beganAt) {
            throw new IllegalArgumentException("invalid lease end");
        }
    }

    public static Lease claim(long term, Ticket ticket, long now) {
        return new Lease(term, ticket.id(), ticket.tenant(), ticket.requested(), now,
            Math.addExact(now, ticket.duration()), -1, End.ACTIVE);
    }

    public boolean active() {
        return end == End.ACTIVE;
    }

    public boolean usableAt(long now) {
        return active() && now < expiresAt;
    }

    public Lease renew(long now, long deadline) {
        if (!usableAt(now) || deadline <= expiresAt) {
            throw new IllegalStateException("renewal cannot advance this lease");
        }
        return new Lease(term, ticketId, tenant, units, beganAt, deadline, -1, End.ACTIVE);
    }

    /** Replace the held vector with a strictly larger total, keeping term identity and deadline. */
    public Lease grow(Units total) {
        if (!active() || !total.covers(units) || total.equals(units)) {
            throw new IllegalStateException("augmentation cannot change this lease");
        }
        return new Lease(term, ticketId, tenant, total, beganAt, expiresAt, -1, End.ACTIVE);
    }

    public Lease end(long now, End reason) {
        boolean validTime = reason == End.EXPIRED ? now >= expiresAt : now < expiresAt;
        if (!active() || reason == End.ACTIVE || !validTime) {
            throw new IllegalStateException("invalid terminal transition for " + term);
        }
        return new Lease(term, ticketId, tenant, units, beganAt, expiresAt, now, reason);
    }
}
