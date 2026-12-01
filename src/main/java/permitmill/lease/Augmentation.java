package permitmill.lease;

import permitmill.inventory.Units;
import permitmill.queue.Ticket;

import java.util.Objects;

/**
 * Durable response for a keyed quantity augmentation of an active term. The term and deadline are
 * carried forward unchanged; {@code total} is the reservation after the addition was applied.
 */
public record Augmentation(long term, String key, Units addition, Units total, long effectiveAt, long expiresAt) {
    public record Key(long term, String key) {
        public Key {
            if (term < 1) {
                throw new IllegalArgumentException("invalid augmentation identity");
            }
            Ticket.checkIdentifier(key);
        }
    }

    public Augmentation {
        new Key(term, key);
        Objects.requireNonNull(addition);
        Objects.requireNonNull(total);
        if (addition.isEmpty() || !total.covers(addition)) {
            throw new IllegalArgumentException("invalid augmentation amount");
        }
        if (effectiveAt < 0 || expiresAt <= effectiveAt) {
            throw new IllegalArgumentException("invalid augmentation timing");
        }
    }

    public Key identity() {
        return new Key(term, key);
    }
}
