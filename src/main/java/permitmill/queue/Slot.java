package permitmill.queue;

import permitmill.inventory.Units;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * One reserved position that must be filled in full by exactly one listed candidate.
 * Candidates are ordered and the scheduler prefers the earliest feasible one.
 */
public record Slot(List<Units> candidates) {
    public static final int MAX_SLOTS = 8;
    public static final int MAX_CANDIDATES_PER_SLOT = 16;
    public static final int MAX_CANDIDATES = 64;
    public static final int MAX_COMBINATIONS = 4096;

    public Slot {
        Objects.requireNonNull(candidates, "candidates");
        if (candidates.isEmpty() || candidates.size() > MAX_CANDIDATES_PER_SLOT) {
            throw new IllegalArgumentException("slot needs 1 to " + MAX_CANDIDATES_PER_SLOT + " candidates");
        }
        var copy = new ArrayList<Units>(candidates.size());
        for (Units candidate : candidates) {
            Objects.requireNonNull(candidate, "candidate");
            if (candidate.isEmpty()) {
                throw new IllegalArgumentException("slot candidate must not be empty");
            }
            if (copy.contains(candidate)) {
                throw new IllegalArgumentException("slot candidate is repeated");
            }
            copy.add(candidate);
        }
        candidates = List.copyOf(copy);
    }

    public static Slot plain(Units units) {
        return new Slot(List.of(units));
    }

    /** Validates the joint shape of all slots: slot count, candidate totals and combined cross product. */
    public static List<Slot> validated(List<Slot> slots) {
        Objects.requireNonNull(slots, "slots");
        if (slots.isEmpty() || slots.size() > MAX_SLOTS) {
            throw new IllegalArgumentException("request needs 1 to " + MAX_SLOTS + " slots");
        }
        int total = 0;
        long combinations = 1;
        for (Slot slot : slots) {
            Objects.requireNonNull(slot, "slot");
            total = Math.addExact(total, slot.candidates().size());
            combinations = Math.multiplyExact(combinations, slot.candidates().size());
        }
        if (total > MAX_CANDIDATES) {
            throw new IllegalArgumentException("request lists too many candidates");
        }
        if (combinations > MAX_COMBINATIONS) {
            throw new IllegalArgumentException("slot candidates form too many combinations");
        }
        return List.copyOf(slots);
    }

    /**
     * Parses {@code candidate|candidate;candidate} where each candidate is a {@link Units} vector.
     * A semicolon starts the next slot and a vertical bar starts the next candidate.
     */
    public static List<Slot> parseAll(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("missing field: slots");
        }
        var slots = new ArrayList<Slot>();
        for (String slotText : text.split(";", -1)) {
            if (slotText.isEmpty()) {
                throw new IllegalArgumentException("slot must not be empty");
            }
            var candidates = new ArrayList<Units>();
            for (String candidateText : slotText.split("\\|", -1)) {
                if (candidateText.isEmpty()) {
                    throw new IllegalArgumentException("slot candidate must not be empty");
                }
                var candidate = Units.parse(candidateText);
                if (candidate.isEmpty()) {
                    throw new IllegalArgumentException("slot candidate must not be empty");
                }
                candidates.add(candidate);
            }
            slots.add(new Slot(candidates));
        }
        return validated(slots);
    }

    @Override
    public String toString() {
        var text = new StringBuilder();
        for (Units candidate : candidates) {
            if (!text.isEmpty()) {
                text.append('|');
            }
            text.append(candidate);
        }
        return text.toString();
    }
}
