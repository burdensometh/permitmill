package permitmill.queue;

import permitmill.inventory.Ledger;
import permitmill.inventory.Units;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A queued request. Each slot must be filled by exactly one of its candidates; the scheduler picks
 * a complete combination and records it as the chosen vector, which is what the request reserves,
 * leases and later settles. A request with one slot and one candidate is a plain vector.
 *
 * <p>A waiting ticket has no chosen vector yet. Once offered, every later stage keeps the chosen
 * combination so it survives journal replay and reopen.</p>
 */
public record Ticket(long id, String tenant, String key, List<Slot> slots, List<Units> chosen, int priority,
                     long duration, long enqueuedAt, Stage stage) {
    public enum Stage {
        WAITING, OFFERED, CLAIMED, OFFER_EXPIRED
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
        slots = Slot.validated(slots);
        Objects.requireNonNull(stage);
        if (id < 1 || enqueuedAt < 0) {
            throw new IllegalArgumentException("invalid ticket");
        }
        if (stage == Stage.WAITING) {
            if (chosen != null) {
                throw new IllegalArgumentException("a waiting ticket has no chosen vector");
            }
        } else {
            chosen = validateChosen(slots, chosen);
        }
        if (priority < LOWEST_PRIORITY || priority > HIGHEST_PRIORITY) {
            throw new IllegalArgumentException("priority out of range");
        }
        checkDuration(duration);
    }

    private static List<Units> validateChosen(List<Slot> slots, List<Units> chosen) {
        Objects.requireNonNull(chosen, "chosen");
        if (chosen.size() != slots.size()) {
            throw new IllegalArgumentException("chosen vector must fill every slot");
        }
        for (int i = 0; i < slots.size(); i++) {
            if (!slots.get(i).candidates().contains(chosen.get(i))) {
                throw new IllegalArgumentException("chosen vector is not a candidate of its slot");
            }
        }
        return List.copyOf(chosen);
    }

    /** A waiting ticket whose allocation has not been decided yet. */
    public static Ticket waiting(long id, String tenant, String key, List<Slot> slots, int priority,
                                 long duration, long enqueuedAt) {
        return new Ticket(id, tenant, key, slots, null, priority, duration, enqueuedAt, Stage.WAITING);
    }

    /** A plain request with one slot and one candidate. */
    public static Ticket waiting(long id, String tenant, String key, Units units, int priority,
                                 long duration, long enqueuedAt) {
        return waiting(id, tenant, key, List.of(Slot.plain(units)), priority, duration, enqueuedAt);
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

    /** The actual vector once a combination is chosen; unavailable while waiting. */
    public Units requested() {
        if (chosen == null) {
            throw new IllegalStateException("waiting ticket has no allocation");
        }
        return Allocator.total(chosen);
    }

    public boolean matches(List<Slot> requestedSlots, int requestedPriority, long requestedDuration) {
        return slots.equals(Slot.validated(requestedSlots)) && priority == requestedPriority
            && duration == requestedDuration;
    }

    public Ticket changeStage(Stage next) {
        return changeStage(next, chosen);
    }

    public Ticket changeStage(Stage next, List<Units> allocation) {
        boolean allowed = switch (stage) {
            case WAITING -> next == Stage.OFFERED;
            case OFFERED -> next == Stage.CLAIMED || next == Stage.OFFER_EXPIRED;
            case CLAIMED, OFFER_EXPIRED -> false;
        };
        if (!allowed) {
            throw new IllegalStateException("invalid ticket transition from " + stage + " to " + next);
        }
        return new Ticket(id, tenant, key, slots, allocation, priority, duration, enqueuedAt, next);
    }

    public Ledger.Reservation reservation() {
        return new Ledger.Reservation(id, tenant, requested());
    }
}
