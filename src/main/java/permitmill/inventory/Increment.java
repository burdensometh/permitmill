package permitmill.inventory;

import permitmill.queue.Ticket;

import java.util.Objects;

/**
 * A durable, keyed capacity addition that is effective until its own exclusive deadline.
 * The key survives expiry so a retry of the same registration never adds units twice.
 */
public record Increment(String key, String resource, long quantity,
                        long registeredAt, long expiresAt, long expiredAt) {
    public Increment {
        Ticket.checkIdentifier(key);
        Units.checkName(resource);
        if (quantity < 1 || quantity > Units.MAX_QUANTITY || registeredAt < 0 || expiresAt <= registeredAt) {
            throw new IllegalArgumentException("invalid capacity increment");
        }
        if (expiredAt != -1 && expiredAt < expiresAt) {
            throw new IllegalArgumentException("invalid capacity increment expiry");
        }
    }

    public boolean active() {
        return expiredAt == -1;
    }

    public boolean dueAt(long now) {
        return active() && now >= expiresAt;
    }

    public boolean matches(String expectedResource, long expectedQuantity, long expectedDuration) {
        return resource.equals(expectedResource) && quantity == expectedQuantity
            && expiresAt - registeredAt == expectedDuration;
    }

    public Increment expireAt(long now) {
        if (!dueAt(now)) {
            throw new IllegalStateException("increment is not due for expiry");
        }
        return new Increment(key, resource, quantity, registeredAt, expiresAt, now);
    }

    public static Increment register(String key, String resource, long quantity, long now, long expiresAt) {
        Objects.requireNonNull(key);
        return new Increment(key, resource, quantity, now, expiresAt, -1);
    }
}
