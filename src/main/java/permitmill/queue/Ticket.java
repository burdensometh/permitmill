package permitmill.queue;

import permitmill.inventory.Ledger;
import permitmill.inventory.Units;

import java.util.Objects;
import java.util.regex.Pattern;

public record Ticket(long id, String tenant, String key, Units requested, int priority,
                     long duration, long enqueuedAt, Lane lane, Stage stage) {
    public enum Stage {
        WAITING, OFFERED, CLAIMED, OFFER_EXPIRED
    }

    /** Scheduling band: fast-lane tickets are offered before regular-lane ones. */
    public enum Lane {
        FAST, REGULAR
    }

    public static final long MIN_DURATION = 1;
    public static final long MAX_DURATION = 3_600_000;
    public static final int LOWEST_PRIORITY = -100;
    public static final int HIGHEST_PRIORITY = 100;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    public record RequestKey(String tenant, String key) {
        public RequestKey {
            checkIdentifier(tenant);
            checkIdentifier(key);
        }
    }

    public Ticket {
        new RequestKey(tenant, key);
        Objects.requireNonNull(requested);
        Objects.requireNonNull(lane);
        Objects.requireNonNull(stage);
        if (id < 1 || requested.isEmpty() || enqueuedAt < 0) {
            throw new IllegalArgumentException("invalid ticket");
        }
        if (priority < LOWEST_PRIORITY || priority > HIGHEST_PRIORITY) {
            throw new IllegalArgumentException("priority out of range");
        }
        checkDuration(duration);
    }

    public static void checkIdentifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("invalid identifier");
        }
    }

    public static void checkDuration(long value) {
        if (value < MIN_DURATION || value > MAX_DURATION) {
            throw new IllegalArgumentException("duration out of range");
        }
    }

    public RequestKey requestKey() {
        return new RequestKey(tenant, key);
    }

    public boolean matches(Units vector, int requestedPriority, long requestedDuration, Lane requestedLane) {
        return requested.equals(vector) && priority == requestedPriority && duration == requestedDuration
            && lane == requestedLane;
    }

    public Ticket changeStage(Stage next) {
        boolean allowed = switch (stage) {
            case WAITING -> next == Stage.OFFERED;
            case OFFERED -> next == Stage.CLAIMED || next == Stage.OFFER_EXPIRED;
            case CLAIMED, OFFER_EXPIRED -> false;
        };
        if (!allowed) {
            throw new IllegalStateException("invalid ticket transition from " + stage + " to " + next);
        }
        return new Ticket(id, tenant, key, requested, priority, duration, enqueuedAt, lane, next);
    }

    public Ledger.Reservation reservation() {
        return new Ledger.Reservation(id, tenant, requested);
    }
}
