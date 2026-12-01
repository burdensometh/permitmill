package permitmill.grant;

import permitmill.inventory.Units;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Chooses the smallest ascending set of active, revocable lease terms whose
 * cancellation removes every resource's capacity debt after a shrink.
 *
 * <p>Occupancy is fixed: offers and active leases hold capacity until they end, and
 * protected terms are excluded from the candidate set. Each candidate frees its
 * whole vector when cancelled. The solver searches all subsets of the candidates for
 * the smallest one whose vectors cover every residual deficit; ties are broken by the
 * lexicographic order of the ascending term list.</p>
 */
public final class ShrinkSolver {
    /** The largest candidate pool the exhaustive search will evaluate exactly. */
    public static final int MAX_CANDIDATES = 16;

    /** A candidate term and the capacity its cancellation would return. */
    public record Candidate(long term, Units units) {
    }

    private ShrinkSolver() {
    }

    /**
     * @param capacity  the requested absolute capacity per resource
     * @param occupied  current occupancy per resource
     * @param candidates active, revocable terms with their reserved vectors
     * @return the ascending, lexicographically first minimal term list, or null when
     *         no subset clears every deficit
     */
    public static List<Long> solve(Map<String, Long> capacity, Map<String, Long> occupied,
                            List<Candidate> candidates) {
        if (candidates.size() > MAX_CANDIDATES) {
            return null;
        }
        // Residual deficit per resource after reconfiguring capacity, ignoring any
        // cancellation: debt(resource) = max(0, occupied - requested capacity).
        var deficit = new TreeMap<String, Long>();
        for (var entry : capacity.entrySet()) {
            long over = occupied.getOrDefault(entry.getKey(), 0L) - entry.getValue();
            if (over > 0) {
                deficit.put(entry.getKey(), over);
            }
        }
        if (deficit.isEmpty()) {
            return List.of();
        }
        var ordered = new ArrayList<Candidate>(candidates);
        ordered.sort((left, right) -> Long.compare(left.term(), right.term()));
        int size = ordered.size();
        long bestMask = -1;
        int bestCount = Integer.MAX_VALUE;
        // Scan every subset once. Masks larger in cardinality than the current winner
        // cannot improve it, so they are skipped; equal-cardinality winners replace the
        // incumbent only when their ascending term list is lexicographically smaller.
        for (long mask = 1; mask < (1L << size); mask++) {
            int count = Long.bitCount(mask);
            if (count > bestCount) {
                continue;
            }
            if (!covers(ordered, mask, deficit)) {
                continue;
            }
            if (count < bestCount) {
                bestCount = count;
                bestMask = mask;
            } else if (lexicographicallyEarlier(ordered, mask, bestMask)) {
                bestMask = mask;
            }
        }
        if (bestMask < 0) {
            return null;
        }
        var terms = new ArrayList<Long>(bestCount);
        for (int index = 0; index < size; index++) {
            if ((bestMask & (1L << index)) != 0) {
                terms.add(ordered.get(index).term());
            }
        }
        return List.copyOf(terms);
    }

    private static boolean covers(List<Candidate> candidates, long mask, Map<String, Long> deficit) {
        var remaining = new TreeMap<>(deficit);
        for (int index = 0; index < candidates.size(); index++) {
            if ((mask & (1L << index)) == 0) {
                continue;
            }
            for (var entry : candidates.get(index).units().amounts().entrySet()) {
                remaining.computeIfPresent(entry.getKey(), (name, amount) -> {
                    long next = amount - entry.getValue();
                    return next > 0 ? next : null;
                });
            }
            if (remaining.isEmpty()) {
                return true;
            }
        }
        return remaining.isEmpty();
    }

    /** Compare the ascending term lists of two equal-cardinality masks. */
    private static boolean lexicographicallyEarlier(List<Candidate> candidates, long left, long right) {
        int index = 0;
        while (index < candidates.size()) {
            boolean inLeft = (left & (1L << index)) != 0;
            boolean inRight = (right & (1L << index)) != 0;
            if (inLeft != inRight) {
                return inLeft;
            }
            index++;
        }
        return false;
    }
}
