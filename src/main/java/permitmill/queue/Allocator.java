package permitmill.queue;

import permitmill.inventory.Ledger;
import permitmill.inventory.Units;

import java.util.ArrayList;
import java.util.List;

/**
 * Chooses one candidate per slot so the combined vector fits stock and tenant quota.
 *
 * <p>Slots are alternatives, not a preference for the smallest candidate, so a greedy choice can
 * box out a later slot. The search therefore backtracks through the candidate cross product in
 * slot order and candidate order and returns the first complete combination. That order is stable
 * across journal replays. When no complete combination fits the ticket is skipped, letting a
 * lower-priority or later eligible ticket be offered.</p>
 */
public final class Allocator {
    public record Allocation(List<Units> chosen, Units total) {
        public Allocation {
            chosen = List.copyOf(chosen);
        }
    }

    private Allocator() {
    }

    /** Returns the first feasible combination, or {@code null} when no complete combination fits. */
    public static Allocation choose(Ledger ledger, String tenant, List<Slot> slots) {
        if (slots.isEmpty() || slots.size() > Slot.MAX_SLOTS) {
            throw new IllegalArgumentException("request needs 1 to " + Slot.MAX_SLOTS + " slots");
        }
        var chosen = new ArrayList<Units>(slots.size());
        Units total = search(slots, 0, ledger.allowance(tenant), chosen);
        return total == null ? null : new Allocation(chosen, total);
    }

    private static Units search(List<Slot> slots, int index, Units budget, List<Units> chosen) {
        if (index == slots.size()) {
            return Units.EMPTY;
        }
        for (Units candidate : slots.get(index).candidates()) {
            if (!candidate.atMost(budget)) {
                continue;
            }
            chosen.add(candidate);
            Units rest = search(slots, index + 1, budget.minus(candidate), chosen);
            if (rest != null) {
                return candidate.plus(rest);
            }
            chosen.remove(chosen.size() - 1);
        }
        return null;
    }

    /** True when some complete combination of all slots fits; used by scheduler eligibility. */
    public static boolean feasible(Ledger ledger, String tenant, List<Slot> slots) {
        return choose(ledger, tenant, slots) != null;
    }

    public static Units total(List<Units> chosen) {
        Units sum = Units.EMPTY;
        for (Units units : chosen) {
            sum = sum.plus(units);
        }
        return sum;
    }
}
