package permitmill.inventory;

import java.util.Collections;
import java.util.LinkedHashMap;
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

    /**
     * One ticket's inventory facts, derived once from the ledger. The first-reservation entry
     * point and the claim of an offer created earlier both decide from this same result, and
     * release is checked against the same recorded reservation. The ticket number, tenant,
     * request vector, any reservation already recorded for the ticket, and the capacity and
     * quota figures (including debt) of every requested dimension are embedded, so a decision
     * can be audited without consulting mutable ledger state.
     */
    public record Assessment(long ticketId, String tenant, Units requested, Reservation existing,
                             Map<String, Resource> resources, Map<String, Quota> quotas) {
        public Assessment {
            Objects.requireNonNull(requested, "requested");
            Objects.requireNonNull(resources, "resources");
            Objects.requireNonNull(quotas, "quotas");
            if (ticketId < 1 || tenant == null || tenant.isEmpty() || requested.isEmpty()) {
                throw new IllegalArgumentException("invalid assessment");
            }
            resources = Collections.unmodifiableMap(new TreeMap<>(resources));
            quotas = Collections.unmodifiableMap(new TreeMap<>(quotas));
            if (!resources.keySet().equals(requested.names()) || !quotas.keySet().equals(requested.names())) {
                throw new IllegalArgumentException("assessment must describe exactly the requested dimensions");
            }
        }

        /** A new reservation needs no existing entry of its own and free capacity and quota in every dimension. */
        public boolean permitsReservation() {
            if (existing != null) {
                return false;
            }
            for (var amount : requested.amounts().entrySet()) {
                if (amount.getValue() > resources.get(amount.getKey()).available()) {
                    return false;
                }
                Long free = quotas.get(amount.getKey()).available();
                if (free != null && amount.getValue() > free) {
                    return false;
                }
            }
            return true;
        }

        /**
         * An existing reservation remains usable when capacity or quota shrinks, possibly into
         * debt: the recorded entry is what the ledger granted, so it is never re-priced.
         */
        public boolean confirmsReservation() {
            return existing != null && existing.equals(new Reservation(ticketId, tenant, requested));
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

    private Ledger(Ledger original) {
        quotas = original.quotas.copy();
        capacity = new TreeMap<>(original.capacity);
        occupied = new TreeMap<>(original.occupied);
        reservations = new LinkedHashMap<>(original.reservations);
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

    /**
     * Derive the single inventory judgement shared by first reservation, offer claim and
     * release. {@code ticketId} identifies the ticket the vector belongs to; the reservation
     * recorded for it, if any, is part of the result rather than a separate lookup.
     */
    public Assessment assess(long ticketId, String tenant, Units units) {
        var resources = new TreeMap<String, Resource>();
        var positions = new TreeMap<String, Quota>();
        for (String name : units.names()) {
            Resource info = info(name);
            if (info == null) {
                throw new IllegalArgumentException("unconfigured resource: " + name);
            }
            resources.put(name, info);
            positions.put(name, quotas.position(tenant, name));
        }
        return new Assessment(ticketId, tenant, units, reservations.get(ticketId), resources, positions);
    }

    public void reserve(Reservation reservation) {
        reserve(assess(reservation.ticketId(), reservation.tenant(), reservation.units()));
    }

    /** Commit a first reservation whose {@link Assessment} approved it. */
    public void reserve(Assessment approved) {
        if (!approved.permitsReservation()) {
            throw new IllegalStateException("reservation conflicts with capacity or identity");
        }
        var reservation = new Reservation(approved.ticketId(), approved.tenant(), approved.requested());
        reservation.units().amounts().forEach((name, quantity) -> occupied.merge(name, quantity, Long::sum));
        quotas.add(reservation);
        reservations.put(reservation.ticketId(), reservation);
    }

    /** An existing reservation remains valid when configured capacity shrinks. */
    public void requireReservation(Reservation expected) {
        Assessment assessment = assess(expected.ticketId(), expected.tenant(), expected.units());
        if (!assessment.confirmsReservation()) {
            throw new IllegalStateException("offer and inventory entry disagree");
        }
    }

    public void release(Reservation expected) {
        release(assess(expected.ticketId(), expected.tenant(), expected.units()));
    }

    /** Release the recorded reservation confirmed by {@link Assessment#confirmsReservation()}. */
    public void release(Assessment confirmed) {
        if (!confirmed.confirmsReservation()) {
            throw new IllegalStateException("offer and inventory entry disagree");
        }
        var expected = confirmed.existing();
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
