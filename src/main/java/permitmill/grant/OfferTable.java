package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.queue.Ticket;
import permitmill.queue.WaitingRoom;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class OfferTable {
    private final Map<Long, Offer> byTicket;

    public OfferTable() {
        byTicket = new LinkedHashMap<>();
    }

    private OfferTable(OfferTable previous) {
        byTicket = new LinkedHashMap<>(previous.byTicket);
    }

    public OfferTable copy() {
        return new OfferTable(this);
    }

    /** Rebuild live offers from a checkpoint snapshot, preserving insertion order. */
    public static OfferTable restore(Iterable<Offer> offers) {
        var restored = new OfferTable();
        for (Offer offer : offers) {
            if (restored.byTicket.putIfAbsent(offer.ticketId(), offer) != null) {
                throw new IllegalStateException("duplicate checkpoint offer");
            }
        }
        return restored;
    }

    Offer get(long ticket) {
        return byTicket.get(ticket);
    }

    List<Offer> current() {
        return List.copyOf(byTicket.values());
    }

    List<Long> due(long now) {
        var expired = new ArrayList<Long>();
        for (Offer offer : byTicket.values()) {
            if (offer.expiredAt(now)) {
                expired.add(offer.ticketId());
            }
        }
        return expired;
    }

    void reserve(Offer offer, long now, WaitingRoom queue, Ledger ledger) {
        Ticket ticket = queue.require(offer.ticketId());
        long window = offer.expiresAt() - offer.offeredAt();
        if (ticket.stage() != Ticket.Stage.WAITING || now != offer.offeredAt()
                || window > Authority.MAX_OFFER_MILLIS || byTicket.containsKey(ticket.id())) {
            throw new IllegalStateException("ineligible offer");
        }
        Ticket first = queue.nextEligible(ledger);
        if (!ticket.equals(first)) {
            throw new IllegalStateException("offer violates eligible queue order");
        }
        ledger.reserve(ticket.reservation());
        byTicket.put(ticket.id(), offer);
        queue.transition(ticket.id(), Ticket.Stage.OFFERED);
    }

    void expire(long ticket, long now, WaitingRoom queue, Ledger ledger) {
        Offer offer = get(ticket);
        if (offer == null || !offer.expiredAt(now)) {
            throw new IllegalStateException("cannot remove live or missing offer");
        }
        ledger.release(queue.require(ticket).reservation());
        queue.transition(ticket, Ticket.Stage.OFFER_EXPIRED);
        byTicket.remove(ticket);
    }

    Ticket accept(long id, long now, WaitingRoom queue, Ledger ledger) {
        Ticket ticket = queue.require(id);
        Offer offer = get(ticket.id());
        if (offer == null || offer.expiredAt(now)) {
            throw new IllegalStateException("cannot claim missing or expired offer");
        }
        ledger.requireReservation(ticket.reservation());
        byTicket.remove(ticket.id());
        queue.transition(ticket.id(), Ticket.Stage.CLAIMED);
        return ticket;
    }
}
