package permitmill.lease;

import permitmill.queue.Ticket;

/** Durable response for a mutation keyed by lease term and request key. */
public record Receipt(long term, Kind kind, String key, long argument, long effectiveAt,
                      long expiresAt, Lease.End outcome) {
    public enum Kind {
        RENEW, RELEASE
    }

    public record Key(long term, Kind kind, String value) implements Comparable<Key> {
        public Key {
            if (term < 1 || kind == null) {
                throw new IllegalArgumentException("invalid receipt identity");
            }
            Ticket.checkIdentifier(value);
        }

        @Override
        public int compareTo(Key other) {
            int order = Long.compare(term, other.term);
            if (order == 0) {
                order = kind.compareTo(other.kind);
            }
            return order == 0 ? value.compareTo(other.value) : order;
        }
    }

    public Receipt {
        new Key(term, kind, key);
        if (effectiveAt < 0 || expiresAt < 1 || outcome == null) {
            throw new IllegalArgumentException("invalid receipt");
        }
    }

    public Key identity() {
        return new Key(term, kind, key);
    }
}
