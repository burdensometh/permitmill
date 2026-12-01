package permitmill.inventory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class Ledger {
    public record Resource(long capacity, long occupied, long available, long debt) {
    }

    /** Audit view that lets resident capacity, remaining increments and debt be reconciled. */
    public record Stock(long resident, long increments, long capacity, long occupied, long available, long debt) {
    }

    public record Quota(Long limit, long occupied, Long available, long debt) {
    }

    public record Reservation(long ticketId, String tenant, Units units) {
        public Reservation {
            if (ticketId < 1 || tenant.isEmpty() || units.isEmpty()) {
                throw new IllegalArgumentException("invalid reservation");
            }
        }
    }

    private final QuotaBook quotas;
    private final TreeMap<String, Long> capacity;
    private final TreeMap<String, Long> occupied;
    private final LinkedHashMap<Long, Reservation> reservations;
    private final LinkedHashMap<String, Increment> increments;

    public Ledger() {
        quotas = new QuotaBook();
        capacity = new TreeMap<>();
        occupied = new TreeMap<>();
        reservations = new LinkedHashMap<>();
        increments = new LinkedHashMap<>();
    }

    private Ledger(Ledger original) {
        quotas = original.quotas.copy();
        capacity = new TreeMap<>(original.capacity);
        occupied = new TreeMap<>(original.occupied);
        reservations = new LinkedHashMap<>(original.reservations);
        increments = new LinkedHashMap<>(original.increments);
    }

    public Ledger copy() {
        return new Ledger(this);
    }

    public void configure(String resource, long limit) {
        Units.checkName(resource);
        if (limit < 0 || limit > Units.MAX_QUANTITY) {
            throw new IllegalArgumentException("capacity out of range");
        }
        if (!capacity.containsKey(resource) && capacity.size() == Units.MAX_DIMENSIONS) {
            throw new IllegalArgumentException("resource limit reached");
        }
        capacity.put(resource, limit);
    }

    public boolean has(String resource) {
        return capacity.containsKey(resource);
    }

    public void requireKnown(Units units) {
        for (String name : units.names()) {
            if (!has(name)) {
                throw new IllegalArgumentException("unconfigured resource: " + name);
            }
        }
    }

    public void quota(String tenant, String resource, long limit) {
        if (!has(resource)) {
            throw new IllegalArgumentException("unconfigured resource: " + resource);
        }
        quotas.configure(new QuotaBook.Key(tenant, resource), limit);
    }

    public long quotaLimit(String tenant, String resource) {
        return quotas.limit(new QuotaBook.Key(tenant, resource));
    }

    public Map<String, Map<String, Quota>> quotaSnapshot() {
        return quotas.snapshot();
    }

    public Increment increment(String key) {
        return increments.get(key);
    }

    public List<Increment> increments() {
        return List.copyOf(increments.values());
    }

    /** Register one keyed addition that becomes effective immediately and ends at its own deadline. */
    public void register(Increment increment, long now) {
        if (!has(increment.resource())) {
            throw new IllegalArgumentException("unconfigured resource: " + increment.resource());
        }
        if (increments.containsKey(increment.key())) {
            throw new IllegalStateException("duplicate capacity increment key");
        }
        if (increment.registeredAt() != now) {
            throw new IllegalStateException("increment is not effective at registration time");
        }
        increments.put(increment.key(), increment);
    }

    public List<String> incrementsDue(long now) {
        var due = new ArrayList<String>();
        for (Increment increment : increments.values()) {
            if (increment.dueAt(now)) {
                due.add(increment.key());
            }
        }
        return due;
    }

    public void expire(String key, long now) {
        Increment current = increments.get(key);
        if (current == null) {
            throw new IllegalStateException("missing capacity increment " + key);
        }
        increments.put(key, current.expireAt(now));
    }

    /** Addition that is still live at {@code now}; expired but unswept entries do not count. */
    public long increments(String resource, long now) {
        long total = 0;
        for (Increment increment : increments.values()) {
            if (increment.active() && now < increment.expiresAt() && increment.resource().equals(resource)) {
                total = Math.addExact(total, increment.quantity());
            }
        }
        return total;
    }

    public boolean canReserve(String tenant, Units units, long now) {        for (var requested : units.amounts().entrySet()) {
            var resource = info(requested.getKey(), now);
            if (resource == null || requested.getValue() > resource.available()
                    || !quotas.permits(tenant, requested.getKey(), requested.getValue())) {
                return false;
            }
        }
        return true;
    }

    public void reserve(Reservation reservation, long now) {
        if (reservations.containsKey(reservation.ticketId())
                || !canReserve(reservation.tenant(), reservation.units(), now)) {
            throw new IllegalStateException("reservation conflicts with capacity or identity");
        }
        reservation.units().amounts().forEach((name, quantity) -> occupied.merge(name, quantity, Long::sum));
        quotas.add(reservation);
        reservations.put(reservation.ticketId(), reservation);
    }

    /** An existing reservation remains valid when configured capacity or a live increment shrinks. */
    public void requireReservation(Reservation expected) {
        if (!Objects.equals(reservations.get(expected.ticketId()), expected)) {
            throw new IllegalStateException("offer and inventory entry disagree");
        }
    }

    public void release(Reservation expected) {
        requireReservation(expected);
        expected.units().amounts().forEach((name, amount) -> {
            long remaining = occupied.getOrDefault(name, 0L) - amount;
            if (remaining < 0) {
                throw new IllegalStateException("negative occupancy");
            }
            if (remaining == 0) {
                occupied.remove(name);
            } else {
                occupied.put(name, remaining);
            }
        });
        quotas.remove(expected);
        reservations.remove(expected.ticketId());
    }

    public Resource info(String name, long now) {
        Long resident = capacity.get(name);
        if (resident == null) {
            return null;
        }
        Stock stock = stock(name, now);
        return new Resource(stock.capacity(), stock.occupied(), stock.available(), stock.debt());
    }

    public Stock stock(String name, long now) {
        Long resident = capacity.get(name);
        if (resident == null) {
            return null;
        }
        long bonus = increments(name, now);
        long capacityNow = Math.addExact(resident, bonus);
        long held = occupied.getOrDefault(name, 0L);
        return new Stock(resident, bonus, capacityNow, held, Math.max(0, capacityNow - held), Math.max(0, held - capacityNow));
    }

    public Units available(long now) {
        var totals = new TreeMap<String, Long>();
        capacity.forEach((name, resident) -> {
            long free = resident + increments(name, now) - occupied.getOrDefault(name, 0L);
            if (free > 0) {
                totals.put(name, free);
            }
        });
        return new Units(totals);
    }

    /** Resident totals plus live increments and the resulting debt, for the audit endpoint. */
    public Map<String, Stock> stocks(long now) {
        var resources = new LinkedHashMap<String, Stock>();
        capacity.keySet().forEach(name -> resources.put(name, stock(name, now)));
        return Collections.unmodifiableMap(resources);
    }

    public Map<String, Resource> snapshot(long now) {
        var resources = new LinkedHashMap<String, Resource>();
        capacity.keySet().forEach(name -> resources.put(name, info(name, now)));
        return Collections.unmodifiableMap(resources);
    }

    public Units proof(Reservation expected, boolean active) {
        if (active) {
            requireReservation(expected);
            return expected.units();
        }
        if (reservations.containsKey(expected.ticketId())) {
            throw new IllegalStateException("terminal lease still occupies capacity");
        }
        return Units.EMPTY;
    }

    /** Rebuild an independent proof used during recovery and at the audit endpoint. */
    public void verify(Map<Long, Reservation> recorded, long now) {
        quotas.verify(recorded.values());
        if (!recorded.equals(reservations)) {
            throw new IllegalStateException("reservation set does not match grants and leases");
        }
        var totals = new TreeMap<String, Long>();
        for (Reservation reservation : recorded.values()) {
            requireKnown(reservation.units());
            reservation.units().amounts().forEach((name, quantity) -> totals.merge(name, quantity, Math::addExact));
        }
        if (!totals.equals(occupied)) {
            throw new IllegalStateException("resource occupancy does not match reservations");
        }
        for (Increment increment : increments.values()) {
            if (!has(increment.resource())) {
                throw new IllegalStateException("increment refers to an unconfigured resource");
            }
            if (increment.active() && increment.registeredAt() > now) {
                throw new IllegalStateException("increment starts in the future");
            }
            if (!increment.active() && increment.expiredAt() > now) {
                throw new IllegalStateException("increment expired in the future");
            }
            if (increment.active() && increment.registeredAt() > increment.expiresAt()) {
                throw new IllegalStateException("increment has an invalid term");
            }
        }
    }
}
