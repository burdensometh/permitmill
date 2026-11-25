package permitmill.lease;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

public final class FixtureClock extends Clock {
    public static final long MAX_EPOCH_MILLIS = 253_402_300_799_999L;
    private final AtomicLong time;
    private final ZoneId zone;

    public FixtureClock(long initial) {
        this(new AtomicLong(check(initial)), ZoneOffset.UTC);
    }

    private FixtureClock(AtomicLong time, ZoneId zone) {
        this.time = time;
        this.zone = Objects.requireNonNull(zone);
    }

    public long advanceTo(long next) {
        check(next);
        return time.updateAndGet(current -> {
            if (next < current) {
                throw new IllegalArgumentException("fixture time cannot move backward");
            }
            return next;
        });
    }

    private static long check(long value) {
        if (value < 0 || value > MAX_EPOCH_MILLIS) {
            throw new IllegalArgumentException("fixture time out of range");
        }
        return value;
    }

    @Override
    public long millis() {
        return time.get();
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(millis());
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId next) {
        return new FixtureClock(time, next);
    }
}
