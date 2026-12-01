package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.inventory.Units;
import permitmill.queue.Allocator;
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
        var chosen = offer.chosen();
        Allocator.Allocation expected = Allocator.choose(ledger, ticket.tenant(), ticket.slots());
        if (expected == null || !expected.chosen().equals(chosen)) {
            throw new IllegalStateException("offer does not match the feasible combination for its stock");
        }
        ledger.reserve(reservation(ticket, chosen));
        byTicket.put(ticket.id(), offer);
        queue.transition(ticket.id(), Ticket.Stage.OFFERED, chosen);
    }

    void expire(long ticket, long now, WaitingRoom queue, Ledger ledger) {
        Offer offer = get(ticket);
        if (offer == null || !offer.expiredAt(now)) {
            throw new IllegalStateException("cannot remove live or missing offer");
        }
        ledger.release(reservation(queue.require(ticket), offer.chosen()));
        queue.transition(ticket, Ticket.Stage.OFFER_EXPIRED);
        byTicket.remove(ticket);
    }

    Ticket accept(long id, long now, WaitingRoom queue, Ledger ledger) {
        Ticket ticket = queue.require(id);
        Offer offer = get(ticket.id());
        if (offer == null || offer.expiredAt(now)) {
            throw new IllegalStateException("cannot claim missing or expired offer");
        }
        if (!ticket.chosen().equals(offer.chosen())) {
            throw new IllegalStateException("offer and ticket allocation disagree");
        }
        ledger.requireReservation(reservation(ticket, offer.chosen()));
        byTicket.remove(ticket.id());
        queue.transition(ticket.id(), Ticket.Stage.CLAIMED);
        return ticket;
    }

    static Ledger.Reservation reservation(Ticket ticket, List<Units> chosen) {
        return new Ledger.Reservation(ticket.id(), ticket.tenant(), Allocator.total(chosen));
    }
}
