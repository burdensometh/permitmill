package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.queue.Ticket;
import permitmill.queue.WaitingRoom;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class OfferTable {
    private final Map<Long, Offer> byTicket;

    OfferTable() {
        byTicket = new LinkedHashMap<>();
    }

    private OfferTable(OfferTable previous) {
        byTicket = new LinkedHashMap<>(previous.byTicket);
    }

    OfferTable copy() {
        return new OfferTable(this);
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
        Ledger.Assessment assessment = ledger.assess(ticket.id(), ticket.tenant(), ticket.requested());
        if (!assessment.permitsReservation()) {
            throw new IllegalStateException("offer exceeds free capacity or quota");
        }
        ledger.reserve(assessment);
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
        // The reservation granted when the offer was created is the decision input, so shrinking
        // stock or quota cannot invalidate a legitimate claim.
        Ledger.Assessment assessment = ledger.assess(ticket.id(), ticket.tenant(), ticket.requested());
        if (!assessment.confirmsReservation()) {
            throw new IllegalStateException("offer and inventory entry disagree");
        }
        byTicket.remove(ticket.id());
        queue.transition(ticket.id(), Ticket.Stage.CLAIMED);
        return ticket;
    }
}
