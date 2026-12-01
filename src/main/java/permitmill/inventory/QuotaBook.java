package permitmill.inventory;

import permitmill.queue.Ticket;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Tenant-wide ceilings apply to all offered and active capacity. */
final class QuotaBook {
    static final long UNLIMITED = -1;

    record Key(String tenant, String resource) {
        Key {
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

    boolean permitsExcluding(String tenant, String resource, long quantity, Ledger.Reservation excluded) {
        var key = new Key(tenant, resource);
        Long cap = limits.get(key);
        if (cap == null) {
            return true;
        }
        long held = allocated.getOrDefault(key, 0L);
        if (excluded.tenant().equals(tenant)) {
            held -= excluded.units().get(resource);
        }
        return quantity <= cap - held;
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
