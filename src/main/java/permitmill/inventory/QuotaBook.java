package permitmill.inventory;

import permitmill.queue.Ticket;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Tenant-wide ceilings apply to all offered and active capacity. */
public final class QuotaBook {
    static final long UNLIMITED = -1;

    public record Key(String tenant, String resource) {
        public Key {
            Ticket.checkIdentifier(tenant);
            Units.checkName(resource);
        }
    }

    private final Map<Key, Long> limits;
    private final Map<Key, Long> allocated;

    QuotaBook() {
        limits = new LinkedHashMap<>();
        allocated = new LinkedHashMap<>();
    }

    private QuotaBook(QuotaBook original) {
        limits = new LinkedHashMap<>(original.limits);
        allocated = new LinkedHashMap<>(original.allocated);
    }

    QuotaBook copy() {
        return new QuotaBook(this);
    }

    /** Rebuild a quota book from a checkpoint snapshot. */
    public static QuotaBook restore(Iterable<Map.Entry<Key, Long>> configuredLimits,
                                    Iterable<Map.Entry<Key, Long>> allocated) {
        var restored = new QuotaBook();
        for (Map.Entry<Key, Long> entry : configuredLimits) {
            long limit = entry.getValue();
            if (limit < 0 || limit > Units.MAX_QUANTITY) {
                throw new IllegalStateException("checkpoint quota limit out of range");
            }
            restored.limits.put(entry.getKey(), limit);
        }
        for (Map.Entry<Key, Long> entry : allocated) {
            if (entry.getValue() <= 0) {
                throw new IllegalStateException("invalid checkpoint quota occupancy");
            }
            restored.allocated.put(entry.getKey(), entry.getValue());
        }
        return restored;
    }

    public Iterable<Map.Entry<Key, Long>> limitEntries() {
        return List.copyOf(limits.entrySet());
    }

    public Iterable<Map.Entry<Key, Long>> allocatedEntries() {
        return List.copyOf(allocated.entrySet());
    }

    void configure(Key key, long limit) {
        if (limit < UNLIMITED || limit > Units.MAX_QUANTITY) {
            throw new IllegalArgumentException("tenant resource limit out of range");
        }
        if (limit == UNLIMITED) {
            limits.remove(key);
        } else {
            limits.put(key, limit);
        }
    }

    long limit(Key key) {
        return limits.getOrDefault(key, UNLIMITED);
    }

    boolean permits(String tenant, String resource, long quantity) {
        var key = new Key(tenant, resource);
        Long cap = limits.get(key);
        return cap == null || quantity <= cap - allocated.getOrDefault(key, 0L);
    }

    void add(Ledger.Reservation reservation) {
        account(allocated, reservation, 1);
    }

    void remove(Ledger.Reservation reservation) {
        account(allocated, reservation, -1);
    }

    private static void account(Map<Key, Long> totals, Ledger.Reservation reservation, int direction) {
        reservation.units().amounts().forEach((resource, amount) -> {
            var key = new Key(reservation.tenant(), resource);
            long next = Math.addExact(totals.getOrDefault(key, 0L), amount * direction);
            if (next < 0) {
                throw new IllegalStateException("negative tenant occupancy");
            }
            if (next == 0) {
                totals.remove(key);
            } else {
                totals.put(key, next);
            }
        });
    }

    void verify(Iterable<Ledger.Reservation> reservations) {
        var expected = new LinkedHashMap<Key, Long>();
        for (var reservation : reservations) {
            account(expected, reservation, 1);
        }
        if (!allocated.equals(expected)) {
            throw new IllegalStateException("tenant occupancy does not match reservations");
        }
    }

    Map<String, Map<String, Ledger.Quota>> snapshot() {
        var report = new TreeMap<String, Map<String, Ledger.Quota>>();
        for (Key key : limits.keySet()) {
            put(report, key);
        }
        for (Key key : allocated.keySet()) {
            put(report, key);
        }
        report.replaceAll((tenant, positions) -> Collections.unmodifiableMap(positions));
        return Collections.unmodifiableMap(report);
    }

    private void put(Map<String, Map<String, Ledger.Quota>> report, Key key) {
        Long cap = limits.get(key);
        long held = allocated.getOrDefault(key, 0L);
        Long free = cap == null ? null : Math.max(0, cap - held);
        long debt = cap == null ? 0 : Math.max(0, held - cap);
        report.computeIfAbsent(key.tenant(), ignored -> new TreeMap<>())
            .put(key.resource(), new Ledger.Quota(cap, held, free, debt));
    }
}
