package permitmill.lease;

import java.util.List;

/** Bounded read of committed expiry notices that follow one cursor. */
public record ExpiryPage(ExpiryCursor after, ExpiryCursor next, boolean more, List<ExpiryNotice> notices) {
    public ExpiryPage {
        if (after == null || next == null || notices == null || next.compareTo(after) < 0) {
            throw new IllegalArgumentException("invalid expiry page");
        }
        notices = List.copyOf(notices);
    }
}
