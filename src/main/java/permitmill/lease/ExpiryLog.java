package permitmill.lease;

import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Read-only projection of committed journal events into the lease-expiry notice stream.
 *
 * <p>Each lease-expiry event is identified by its frame sequence and its one-based position inside
 * that frame. That pair is the event's stable cursor: it derives from the durable journal alone,
 * so a service that replays the same journal continues after a cursor produced elsewhere. Only
 * capacity release through lease expiry is recorded; renewal, owner release, work settlement,
 * administrative revocation and offer expiry never enter this stream.
 */
public final class ExpiryLog {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 1_000;

    private final NavigableMap<ExpiryCursor, ExpiryNotice> notices;
    private ExpiryCursor last;

    public ExpiryLog() {
        notices = new TreeMap<>();
        last = ExpiryCursor.START;
    }

    private ExpiryLog(ExpiryLog original) {
        notices = new TreeMap<>(original.notices);
        last = original.last;
    }

    public ExpiryLog copy() {
        return new ExpiryLog(this);
    }

    /** Records one committed lease-expiry event at the position it was forced. */
    public void record(ExpiryCursor cursor, Lease closed) {
        if (!closed.active() && closed.end() == Lease.End.EXPIRED) {
            var notice = new ExpiryNotice(cursor, closed.term(), closed.ticketId(), closed.tenant(),
                closed.expiresAt(), closed.endedAt());
            if (notices.putIfAbsent(cursor, notice) == null && last.compareTo(cursor) < 0) {
                last = cursor;
            }
        }
    }

    public ExpiryPage read(ExpiryCursor after, int limit) {
        ExpiryCursor from = after == null ? ExpiryCursor.START : after;
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("expiry read limit out of range");
        }
        var page = new ArrayList<ExpiryNotice>();
        boolean more = false;
        for (ExpiryNotice notice : notices.tailMap(from, false).values()) {
            if (page.size() == limit) {
                more = true;
                break;
            }
            page.add(notice);
        }
        ExpiryCursor next = page.isEmpty() ? from : page.get(page.size() - 1).cursor();
        return new ExpiryPage(from, next, more, page);
    }

    public ExpiryCursor last() {
        return last;
    }

    public int size() {
        return notices.size();
    }

    public static int defaultLimit() {
        return DEFAULT_LIMIT;
    }

    public static int maxLimit() {
        return MAX_LIMIT;
    }
}
