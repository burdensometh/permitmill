package permitmill.queue;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-tenant fast-lane occupancy. A tenant's lane usage is the count of its unclaimed
 * fast-lane offers plus its still-active fast-lane tenures, so claiming an offer does
 * not change the count. A tenant at the limit keeps its further fast-lane tickets
 * waiting while other tenants and regular-lane tickets remain eligible.
 */
public final class LaneUsage {
    public static final long FAST_LANE_LIMIT = 1;

    private final Map<String, Long> counts;

    public LaneUsage() {
        counts = new LinkedHashMap<>();
    }

    public void add(String tenant) {
        counts.merge(tenant, 1L, Long::sum);
    }

    public boolean admits(Ticket ticket) {
        return ticket.lane() != Ticket.Lane.FAST
            || counts.getOrDefault(ticket.tenant(), 0L) < FAST_LANE_LIMIT;
    }

    public void verify() {
        for (var entry : counts.entrySet()) {
            if (entry.getValue() > FAST_LANE_LIMIT) {
                throw new IllegalStateException("fast lane limit exceeded for " + entry.getKey());
            }
        }
    }
}
