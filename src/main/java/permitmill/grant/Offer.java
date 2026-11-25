package permitmill.grant;

public record Offer(long ticketId, long offeredAt, long expiresAt) {
    public Offer {
        if (ticketId < 1 || offeredAt < 0 || expiresAt <= offeredAt) {
            throw new IllegalArgumentException("invalid offer");
        }
    }

    public boolean expiredAt(long now) {
        return now >= expiresAt;
    }
}
