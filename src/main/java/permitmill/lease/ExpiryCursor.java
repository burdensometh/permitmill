package permitmill.lease;

import java.util.Objects;

/**
 * Stable position of one committed journal event: the transaction sequence and the one-based
 * position of the event inside that transaction. Both values come from the durable frame, so a
 * later service replaying the same journal derives identical cursors.
 */
public record ExpiryCursor(long sequence, int position) implements Comparable<ExpiryCursor> {
    public static final ExpiryCursor START = new ExpiryCursor(0, 0);

    public ExpiryCursor {
        if (sequence < 0 || position < 0 || (sequence == 0 && position != 0)) {
            throw new IllegalArgumentException("invalid expiry cursor");
        }
    }

    /** Parses the opaque form emitted by {@link #toString()}; an absent or "0" value means the start. */
    public static ExpiryCursor parse(String text) {
        if (text == null || text.isEmpty() || text.equals("0")) {
            return START;
        }
        int dot = text.indexOf('.');
        if (dot <= 0 || dot != text.lastIndexOf('.')) {
            throw new IllegalArgumentException("invalid expiry cursor");
        }
        try {
            long sequence = Long.parseLong(text.substring(0, dot));
            int position = Integer.parseInt(text.substring(dot + 1));
            return new ExpiryCursor(sequence, position);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("invalid expiry cursor");
        }
    }

    @Override
    public int compareTo(ExpiryCursor other) {
        Objects.requireNonNull(other);
        int order = Long.compare(sequence, other.sequence);
        return order != 0 ? order : Integer.compare(position, other.position);
    }

    @Override
    public String toString() {
        return sequence + "." + position;
    }
}
