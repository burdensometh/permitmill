package permitmill.lease;

/** One committed lease expiry notice, identified by the exact event that produced it. */
public record ExpiryNotice(ExpiryCursor cursor, long term, long request, String tenant, long expiresAt,
                           long effectiveAt) {
    public ExpiryNotice {
        if (cursor == null || term < 1 || request < 1 || tenant == null || tenant.isEmpty()
                || expiresAt < 0 || effectiveAt < expiresAt) {
            throw new IllegalArgumentException("invalid expiry notice");
        }
    }
}
