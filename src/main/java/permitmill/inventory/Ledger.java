package permitmill.inventory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class Ledger {
    public record Resource(long capacity, long occupied, long available, long debt) {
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

    public Ledger() {
        quotas = new QuotaBook();
        capacity = new TreeMap<>();
        occupied = new TreeMap<>();
        reservations = new LinkedHashMap<>();
    }

    private Ledger(QuotaBook quotas) {
        this.quotas = Objects.requireNonNull(quotas);
        capacity = new TreeMap<>();
        occupied = new TreeMap<>();
        reservations = new LinkedHashMap<>();
    }

    private Ledger(Ledger original) {
        quotas = original.quotas.copy();
        capacity = new TreeMap<>(original.capacity);
        occupied = new TreeMap<>(original.occupied);
        reservations = new LinkedHashMap<>(original.reservations);
    }

    public Ledger copy() {
        return new Ledger(this);
    }

    /** Rebuild a private stock ledger from a checkpoint snapshot. */
    public static Ledger restore(Iterable<Map.Entry<String, Long>> capacities,
                                 QuotaBook quotas,
                                 Iterable<Reservation> reservationList) {
        var restored = new Ledger(quotas);
        for (Map.Entry<String, Long> entry : capacities) {
            String name = entry.getKey();
            long limit = entry.getValue();
            Units.checkName(name);
            if (limit < 0 || limit > Units.MAX_QUANTITY) {
                throw new IllegalStateException("checkpoint capacity out of range");
            }
            if (!restored.capacity.containsKey(name) && restored.capacity.size() == Units.MAX_DIMENSIONS) {
                throw new IllegalStateException("checkpoint exceeds resource limit");
            }
            restored.capacity.put(name, limit);
        }
        for (Reservation reservation : reservationList) {
            if (restored.reservations.containsKey(reservation.ticketId())) {
                throw new IllegalStateException("duplicate checkpoint reservation");
            }
            restored.requireKnown(reservation.units());
            reservation.units().amounts().forEach((name, quantity) ->
                restored.occupied.merge(name, quantity, Long::sum));
            restored.reservations.put(reservation.ticketId(), reservation);
        }
        return restored;
    }

    public Iterable<Map.Entry<String, Long>> capacityEntries() {
        return List.copyOf(capacity.entrySet());
    }

    public Iterable<Reservation> reservationList() {
        return List.copyOf(reservations.values());
    }

    public QuotaBook quotaBook() {
        return quotas;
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

    public boolean canReserve(String tenant, Units units) {
        for (var requested : units.amounts().entrySet()) {
            var resource = info(requested.getKey());
            if (resource == null || requested.getValue() > resource.available()
                    || !quotas.permits(tenant, requested.getKey(), requested.getValue())) {
                return false;
            }
        }
        return true;
    }

    public void reserve(Reservation reservation) {
        if (reservations.containsKey(reservation.ticketId()) || !canReserve(reservation.tenant(), reservation.units())) {
            throw new IllegalStateException("reservation conflicts with capacity or identity");
        }
        reservation.units().amounts().forEach((name, quantity) -> occupied.merge(name, quantity, Long::sum));
        quotas.add(reservation);
        reservations.put(reservation.ticketId(), reservation);
    }

    /** An existing reservation remains valid when configured capacity shrinks. */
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

    public Resource info(String name) {
        Long limit = capacity.get(name);
        if (limit == null) {
            return null;
        }
        long held = occupied.getOrDefault(name, 0L);
        return new Resource(limit, held, Math.max(0, limit - held), Math.max(0, held - limit));
    }

    public Units available() {
        var totals = new TreeMap<String, Long>();
        capacity.forEach((name, limit) -> {
            long free = limit - occupied.getOrDefault(name, 0L);
            if (free > 0) {
                totals.put(name, free);
            }
        });
        return new Units(totals);
    }

    public Map<String, Resource> snapshot() {
        var resources = new LinkedHashMap<String, Resource>();
        capacity.keySet().forEach(name -> resources.put(name, info(name)));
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
    public void verify(Map<Long, Reservation> recorded) {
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
    }
}
