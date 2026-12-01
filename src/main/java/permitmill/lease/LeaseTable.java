package permitmill.lease;

import permitmill.queue.Ticket;
import permitmill.util.PersistentMap;

import java.util.ArrayList;
import java.util.List;

/**
 * Lease history and receipts. Settled terms are immutable and structurally shared across
 * transactions, so copying this table is constant time and an update rewrites only the path to the
 * changed term. Expiry reads an ordered index of active deadlines and visits only the due prefix.
 */
public final class LeaseTable {
    /** Active leases ordered by effective deadline, then term, so the sweep stops at the first live one. */
    private record Deadline(long expiresAt, long term) implements Comparable<Deadline> {
        @Override
        public int compareTo(Deadline other) {
            int order = Long.compare(expiresAt, other.expiresAt);
            return order == 0 ? Long.compare(term, other.term) : order;
        }
    }

    private PersistentMap<Long, Lease> terms;
    private PersistentMap<Deadline, Long> active;
    private PersistentMap<Long, Long> leasesByTicket;
    private PersistentMap<Receipt.Key, Receipt> receipts;
    private PersistentMap<Long, Revocation> revocations;
    private long highestTerm;

    public LeaseTable() {
        terms = PersistentMap.empty();
        active = PersistentMap.empty();
        leasesByTicket = PersistentMap.empty();
        receipts = PersistentMap.empty();
        revocations = PersistentMap.empty();
        highestTerm = 0;
    }

    private LeaseTable(PersistentMap<Long, Lease> terms, PersistentMap<Deadline, Long> active,
                       PersistentMap<Long, Long> leasesByTicket, PersistentMap<Receipt.Key, Receipt> receipts,
                       PersistentMap<Long, Revocation> revocations, long highestTerm) {
        this.terms = terms;
        this.active = active;
        this.leasesByTicket = leasesByTicket;
        this.receipts = receipts;
        this.revocations = revocations;
        this.highestTerm = highestTerm;
    }

    /** Shares all maps with the original; only subsequent updates allocate. */
    public LeaseTable copy() {
        return new LeaseTable(terms, active, leasesByTicket, receipts, revocations, highestTerm);
    }

    public long nextTerm() {
        return Math.addExact(highestTerm, 1);
    }

    public Lease get(long term) {
        return terms.get(term);
    }

    public Lease require(long term) {
        Lease lease = get(term);
        if (lease == null) {
            throw new IllegalStateException("missing lease " + term);
        }
        return lease;
    }

    public Lease findByTicket(long ticketId) {
        Long term = leasesByTicket.get(ticketId);
        return term == null ? null : terms.get(term);
    }

    public List<Lease> history() {
        var result = new ArrayList<Lease>();
        terms.forEach((term, lease) -> result.add(lease));
        return List.copyOf(result);
    }

    public List<Long> due(long now) {
        var result = new ArrayList<Long>();
        active.forEachWhile(deadline -> deadline.expiresAt() <= now, (deadline, term) -> result.add(term));
        return result;
    }

    public Lease claim(Ticket ticket, long term, long now, long deadline) {
        if (term != nextTerm()) {
            throw new IllegalStateException("lease term is out of sequence");
        }
        Lease lease = Lease.claim(term, ticket, now);
        if (lease.expiresAt() != deadline) {
            throw new IllegalStateException("claim expiry does not match ticket duration");
        }
        terms = terms.put(term, lease);
        active = active.put(new Deadline(lease.expiresAt(), term), term);
        leasesByTicket = leasesByTicket.put(ticket.id(), term);
        highestTerm = term;
        return lease;
    }

    public Receipt receipt(Receipt.Key id) {
        return receipts.get(id);
    }

    public int receiptCount() {
        return receipts.size() + revocations.size();
    }

    public long proposedDeadline(Lease lease, long now, long extension) {
        Ticket.checkDuration(extension);
        long deadline = Math.addExact(lease.expiresAt(), extension);
        if (deadline - now > Ticket.MAX_DURATION) {
            throw new IllegalArgumentException("renewal exceeds maximum remaining horizon");
        }
        return deadline;
    }

    public void renew(long term, String key, long extension, long deadline, long now) {
        Lease lease = require(term);
        if (proposedDeadline(lease, now, extension) != deadline) {
            throw new IllegalStateException("renewal deadline is invalid");
        }
        Lease next = lease.renew(now, deadline);
        record(new Receipt(term, Receipt.Kind.RENEW, key, extension, now, deadline, Lease.End.ACTIVE));
        terms = terms.put(term, next);
        active = active.remove(new Deadline(lease.expiresAt(), term));
        active = active.put(new Deadline(next.expiresAt(), term), term);
    }

    public Lease close(long term, Lease.End reason, String key, long now) {
        if (reason == Lease.End.REVOKED) {
            throw new IllegalStateException("use the revocation transaction");
        }
        Lease lease = require(term);
        Lease ended = lease.end(now, reason);
        if (reason == Lease.End.RELEASED) {
            record(new Receipt(term, Receipt.Kind.RELEASE, key, 0, now, ended.expiresAt(), reason));
        } else if (!key.isEmpty()) {
            throw new IllegalStateException("only owner release uses a receipt key");
        }
        terms = terms.put(term, ended);
        active = active.remove(new Deadline(lease.expiresAt(), term));
        return ended;
    }

    public Revocation revocation(long term) {
        return revocations.get(term);
    }

    public Lease revoke(long term, String key, String reason, long now) {
        Lease lease = require(term);
        Lease ended = lease.end(now, Lease.End.REVOKED);
        var result = new Revocation(term, key, reason, now, ended.expiresAt());
        if (revocations.get(term) != null) {
            throw new IllegalStateException("duplicate revocation receipt");
        }
        revocations = revocations.put(term, result);
        terms = terms.put(term, ended);
        active = active.remove(new Deadline(lease.expiresAt(), term));
        return ended;
    }

    private void record(Receipt receipt) {
        if (receipts.get(receipt.identity()) != null) {
            throw new IllegalStateException("duplicate settlement receipt");
        }
        receipts = receipts.put(receipt.identity(), receipt);
    }
}
