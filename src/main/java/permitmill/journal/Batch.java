package permitmill.journal;

import java.util.List;
import java.util.Objects;

public record Batch(long seq, long time, Operation operation, List<Event> events) {
    public enum Operation {
        CAPACITY, SUBMIT, CLAIM, RENEW, RELEASE, TICK, START_WORK, FINISH_WORK, REOPEN, QUOTA, REVOKE,
        INCREMENT, EXPIRE_INCREMENT
    }

    public Batch {
        if (seq < 1 || time < 0 || events.isEmpty() || events.size() > CodecV1.MAX_EVENTS) {
            throw new IllegalArgumentException("invalid transaction");
        }
        Objects.requireNonNull(operation);
        events = List.copyOf(events);
    }
}
