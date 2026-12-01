package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.journal.Batch;
import permitmill.journal.Event;
import permitmill.lease.Lease;
import permitmill.lease.LeaseTable;
import permitmill.queue.Ticket;
import permitmill.queue.WaitingRoom;
import permitmill.worker.ActionTable;
import permitmill.worker.Attempt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Applies the transaction protocol equally to drafts and original v1 replay. */
final class AuthorityState {
    final Ledger ledger;
    final WaitingRoom queue;
    final OfferTable offers;
    final LeaseTable leases;
    final ActionTable attempts;

    AuthorityState() {
        ledger = new Ledger();
        queue = new WaitingRoom();
        offers = new OfferTable();
        leases = new LeaseTable();
        attempts = new ActionTable();
    }

    private AuthorityState(AuthorityState original) {
        ledger = original.ledger.copy();
        queue = original.queue.copy();
        offers = original.offers.copy();
        leases = original.leases.copy();
        attempts = original.attempts.copy();
    }

    AuthorityState copy() {
        return new AuthorityState(this);
    }

    void replay(Batch batch) {
        for (Event event : batch.events()) {
            apply(batch.time(), batch.operation(), event);
        }
        verify(batch.time());
    }

    void apply(long time, Batch.Operation operation, Event event) {
        switch (event) {
            case Event.Capacity capacity -> {
                require(operation == Batch.Operation.CAPACITY, "capacity operation mismatch");
                ledger.configure(capacity.resource(), capacity.quantity());
            }
            case Event.Quota quota -> {
                require(operation == Batch.Operation.QUOTA, "quota operation mismatch");
                ledger.quota(quota.tenant(), quota.resource(), quota.limit());
            }
            case Event.Submit submitted -> {
                var ticket = submitted.ticket();
                require(operation == Batch.Operation.SUBMIT && ticket.enqueuedAt() == time, "submission metadata mismatch");
                ledger.requireKnown(ticket.requested());
                queue.submit(ticket);
            }
            case Event.Reserve reserved -> offers.reserve(reserved.offer(), time, queue, ledger);
            case Event.Claim claim -> {
                require(operation == Batch.Operation.CLAIM, "claim operation mismatch");
                var ticket = offers.accept(claim.ticket(), time, queue, ledger);
                leases.claim(ticket, claim.term(), time, claim.expiresAt());
            }
            case Event.DropOffer drop -> offers.expire(drop.ticket(), time, queue, ledger);
            case Event.Renew renewal -> {
                require(operation == Batch.Operation.RENEW, "renew operation mismatch");
                leases.renew(renewal.term(), renewal.key(), renewal.extension(), renewal.expiresAt(), time);
            }
            case Event.EndLease end -> end(time, operation, end);
            case Event.Revoke revoke -> {
                require(operation == Batch.Operation.REVOKE, "revocation operation mismatch");
                var lease = leases.revoke(revoke.term(), revoke.key(), revoke.reason(), time);
                ledger.release(queue.require(lease.ticketId()).reservation());
            }
            case Event.StartWork start -> {
                require(operation == Batch.Operation.START_WORK, "start operation mismatch");
                attempts.start(start.attempt(), leases.require(start.term()), start.payload(), time);
            }
            case Event.FinishWork finish -> finish(time, operation, finish);
        }
    }

    private void end(long time, Batch.Operation operation, Event.EndLease event) {
        switch (event.reason()) {
            case RELEASED -> require(operation == Batch.Operation.RELEASE, "release operation mismatch");
            case WORK_SUCCEEDED, WORK_FAILED -> {
                var action = attempts.forTerm(event.term());
                var expected = event.reason() == Lease.End.WORK_SUCCEEDED ? Attempt.Outcome.SUCCEEDED : Attempt.Outcome.FAILED;
                require(operation == Batch.Operation.FINISH_WORK && event.key().isEmpty()
                    && action != null && action.outcome() == expected && action.endedAt() == time,
                    "settlement has no matching work outcome");
            }
            case EXPIRED -> require(event.key().isEmpty(), "expiry cannot issue a release receipt");
            case ACTIVE, REVOKED -> throw new IllegalStateException("invalid end event outcome");
        }
        var ended = leases.close(event.term(), event.reason(), event.key(), time);
        ledger.release(queue.require(ended.ticketId()).reservation());
    }

    private void finish(long time, Batch.Operation operation, Event.FinishWork event) {
        Attempt current = attempts.requireRunning(event.attempt());
        Lease lease = leases.require(current.term());
        switch (event.outcome()) {
            case SUCCEEDED, FAILED -> require(operation == Batch.Operation.FINISH_WORK && lease.usableAt(time),
                "work cannot settle outside its term");
            case INTERRUPTED -> require(operation == Batch.Operation.REOPEN && lease.usableAt(time), "unexpected interruption");
            case FENCED -> require(!lease.active() || time >= lease.expiresAt(), "cannot fence work during active tenure");
            case RUNNING -> throw new IllegalStateException("work outcome must be terminal");
        }
        attempts.finish(event.attempt(), event.outcome(), event.proof(), time);
    }

    /**
     * The active handoffs, derived from current state. A waiting ticket is protected
     * against each active lease that outranks it is a blocker for: releasing exactly
     * that one lease would let the ticket reserve, while the ticket cannot reserve now.
     * The boundary is that lease's current expiry, so it is reproduced identically on
     * replay and moves only when conditions change enough to require a fresh evaluation
     * (the ticket becomes an offer, or its release no longer helps).
     */
    List<Handoff> handoffs(long time) {
        var result = new ArrayList<Handoff>();
        for (Ticket waiter : queue.waiting()) {
            result.addAll(handoffs(waiter, time));
        }
        return List.copyOf(result);
    }

    /** The handoffs protecting one waiting ticket, or an empty list if it has none. */
    List<Handoff> handoffs(Ticket waiter, long time) {
        if (waiter.stage() != Ticket.Stage.WAITING || WaitingRoom.eligible(ledger, waiter)) {
            return List.of();
        }
        var result = new ArrayList<Handoff>();
        for (Lease lease : leases.history()) {
            if (lease.usableAt(time) && waiter.priority() > queue.require(lease.ticketId()).priority()
                    && ledger.canReserveExcluding(waiter.tenant(), waiter.requested(),
                        queue.require(lease.ticketId()).reservation())) {
                result.add(new Handoff(waiter.id(), lease.term(), lease.expiresAt()));
            }
        }
        return List.copyOf(result);
    }

    /** The handoff boundary protecting a term, or {@code -1} when the term is free to renew. */
    long handoffDeadline(long term, long time) {
        long deadline = -1;
        for (Handoff handoff : handoffs(time)) {
            if (handoff.term() == term) {
                deadline = deadline < 0 ? handoff.expiresAt() : Math.min(deadline, handoff.expiresAt());
            }
        }
        return deadline;
    }

    void verify(long time) {
        var reservations = new LinkedHashMap<Long, Ledger.Reservation>();
        for (var offer : offers.current()) {
            Ticket ticket = queue.require(offer.ticketId());
            require(ticket.stage() == Ticket.Stage.OFFERED && !offer.expiredAt(time), "offer/ticket or timing mismatch");
            reservations.put(ticket.id(), ticket.reservation());
        }
        var claimed = new LinkedHashMap<Long, Lease>();
        for (var lease : leases.history()) {
            var ticket = queue.require(lease.ticketId());
            require(ticket.stage() == Ticket.Stage.CLAIMED && lease.tenant().equals(ticket.tenant())
                && lease.units().equals(ticket.requested()) && claimed.putIfAbsent(ticket.id(), lease) == null,
                "lease/ticket mismatch");
            if (lease.active()) {
                require(lease.usableAt(time), "expired lease remains active");
                reservations.put(ticket.id(), ticket.reservation());
            }
            if (lease.end() == Lease.End.REVOKED) {
                var receipt = leases.revocation(lease.term());
                require(receipt != null && receipt.effectiveAt() == lease.endedAt(), "revocation receipt is missing");
            }
        }
        for (var ticket : queue.all().values()) {
            require((ticket.stage() == Ticket.Stage.OFFERED) == (offers.get(ticket.id()) != null)
                && (ticket.stage() == Ticket.Stage.CLAIMED) == claimed.containsKey(ticket.id()), "ticket has no matching offer or lease");
        }
        ledger.verify(reservations);
        require(queue.nextEligible(ledger) == null, "eligible waiting ticket was never offered");
        attempts.verify();
        for (var attempt : attempts.history()) {
            Lease lease = leases.require(attempt.term());
            require(attempt.tenant().equals(lease.tenant()), "attempt/lease identity mismatch");
            if (attempt.running()) {
                require(lease.usableAt(time), "running work without active lease");
            } else if (attempt.outcome() == Attempt.Outcome.SUCCEEDED || attempt.outcome() == Attempt.Outcome.FAILED) {
                Lease.End expected = attempt.outcome() == Attempt.Outcome.SUCCEEDED ? Lease.End.WORK_SUCCEEDED : Lease.End.WORK_FAILED;
                require(lease.end() == expected && lease.endedAt() == attempt.endedAt(), "settlement is incomplete");
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
