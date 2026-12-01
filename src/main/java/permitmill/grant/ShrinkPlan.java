package permitmill.grant;

import permitmill.inventory.CapacitySetting;
import permitmill.inventory.Units;
import permitmill.queue.Ticket;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * A durable shrink plan. The capacity settings are absolute targets for the named
 * resources and the term list is the ascending set chosen for cancellation.
 */
public record ShrinkPlan(String key, List<CapacitySetting> capacity, List<Long> terms, long effectiveAt) {
    /** The largest revocable candidate pool that a plan is guaranteed to evaluate exactly. */
    public static final int MAX_TERMS = ShrinkSolver.MAX_CANDIDATES;
    /** Reason recorded on every revocation that a shrink plan performs. */
    public static final String REASON = "shrink plan";

    public ShrinkPlan {
        Ticket.checkIdentifier(key);
        capacity = canonical(capacity);
        terms = List.copyOf(terms);
        if (capacity.isEmpty() || capacity.size() > Units.MAX_DIMENSIONS) {
            throw new IllegalArgumentException("invalid shrink capacity vector");
        }
        if (terms.size() > MAX_TERMS) {
            throw new IllegalArgumentException("shrink plan exceeds the revocable term limit");
        }
        long prior = 0;
        for (long term : terms) {
            if (term < 1 || term <= prior) {
                throw new IllegalArgumentException("shrink terms are not ascending");
            }
            prior = term;
        }
        if (effectiveAt < 0) {
            throw new IllegalArgumentException("invalid shrink effective time");
        }
    }

    /** Sort settings by resource and reject repeats so equal plans compare equal. */
    public static List<CapacitySetting> canonical(List<CapacitySetting> settings) {
        var sorted = new TreeMap<String, CapacitySetting>();
        for (CapacitySetting setting : settings) {
            if (sorted.putIfAbsent(setting.resource(), setting) != null) {
                throw new IllegalArgumentException("resource is repeated: " + setting.resource());
            }
        }
        return List.copyOf(new ArrayList<>(sorted.values()));
    }
}
