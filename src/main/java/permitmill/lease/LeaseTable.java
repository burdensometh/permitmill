package permitmill.lease;

import permitmill.queue.Ticket;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class LeaseTable {
    private final Map<Long, Lease> terms;
    private final Map<Receipt.Key, Receipt> receipts;
    private final Map<Long, Revocation> revocations;
    private long highestTerm;

    public LeaseTable() {
        terms = new LinkedHashMap<>();
        receipts = new LinkedHashMap<>();
        revocations = new LinkedHashMap<>();
    }

    private LeaseTable(LeaseTable original) {
        terms = new LinkedHashMap<>(original.terms);
        receipts = new LinkedHashMap<>(original.receipts);
        revocations = new LinkedHashMap<>(original.revocations);
        highestTerm = original.highestTerm;
    }

    public LeaseTable copy() {
        return new LeaseTable(this);
    }

    /** Rebuild terms, receipts, revocations and the term counter from a checkpoint snapshot. */
    public static LeaseTable restore(Iterable<Lease> orderedLeases, Iterable<Receipt> receipts,
                                     Iterable<Revocation> revocations, long highestTerm) {
        var restored = new LeaseTable();
        long expected = 0;
        for (Lease lease : orderedLeases) {
            expected++;
            if (lease.term() != expected || restored.terms.putIfAbsent(lease.term(), lease) != null) {
                throw new IllegalStateException("checkpoint lease history is not contiguous");
            }
        }
        if (highestTerm != expected) {
            throw new IllegalStateException("checkpoint term counter does not match history");
        }
        restored.highestTerm = highestTerm;
        for (Receipt receipt : receipts) {
            if (restored.receipts.putIfAbsent(receipt.identity(), receipt) != null) {
                throw new IllegalStateException("duplicate checkpoint receipt");
            }
        }
        for (Revocation revocation : revocations) {
            if (restored.revocations.putIfAbsent(revocation.term(), revocation) != null) {
                throw new IllegalStateException("duplicate checkpoint revocation");
            }
        }
        return restored;
    }

    public List<Receipt> receiptList() {
        return List.copyOf(receipts.values());
    }

    public List<Revocation> revocationList() {
        return List.copyOf(revocations.values());
    }

    public long highestTerm() {
        return highestTerm;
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
        for (Lease lease : terms.values()) {
            if (lease.ticketId() == ticketId) {
                return lease;
            }
        }
        return null;
    }

    public List<Lease> history() {
        return List.copyOf(terms.values());
    }

    public List<Long> due(long now) {
        var result = new ArrayList<Long>();
        for (Lease lease : terms.values()) {
            if (lease.active() && now >= lease.expiresAt()) {
                result.add(lease.term());
            }
        }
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
        terms.put(term, lease);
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
        terms.put(term, next);
    }

    public Lease close(long term, Lease.End reason, String key, long now) {
        if (reason == Lease.End.REVOKED) {
            throw new IllegalStateException("use the revocation transaction");
        }
        Lease ended = require(term).end(now, reason);
        if (reason == Lease.End.RELEASED) {
            record(new Receipt(term, Receipt.Kind.RELEASE, key, 0, now, ended.expiresAt(), reason));
        } else if (!key.isEmpty()) {
            throw new IllegalStateException("only owner release uses a receipt key");
        }
        terms.put(term, ended);
        return ended;
    }

    public Revocation revocation(long term) {
        return revocations.get(term);
    }

    public Lease revoke(long term, String key, String reason, long now) {
        Lease ended = require(term).end(now, Lease.End.REVOKED);
        var result = new Revocation(term, key, reason, now, ended.expiresAt());
        if (revocations.putIfAbsent(term, result) != null) {
            throw new IllegalStateException("duplicate revocation receipt");
        }
        terms.put(term, ended);
        return ended;
    }

    private void record(Receipt receipt) {
        if (receipts.putIfAbsent(receipt.identity(), receipt) != null) {
            throw new IllegalStateException("duplicate settlement receipt");
        }
    }
}
