package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.inventory.Units;
import permitmill.journal.Batch;
import permitmill.journal.Event;
import permitmill.journal.FaultControl;
import permitmill.journal.Journal;
import permitmill.lease.ExpiryCursor;
import permitmill.lease.ExpiryLog;
import permitmill.lease.ExpiryPage;
import permitmill.lease.FixtureClock;
import permitmill.lease.Lease;
import permitmill.lease.Receipt;
import permitmill.lease.Revocation;
import permitmill.queue.Ticket;
import permitmill.queue.WaitingRoom;
import permitmill.worker.Attempt;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import static permitmill.journal.Batch.Operation;

public final class Authority implements AutoCloseable {
    public static final long MAX_OFFER_MILLIS = 300_000;
    private static final int MAX_TICKETS = 2048;
    private static final int MAX_RUNNING = 32;
    private static final int MAX_RENEW_RECEIPTS = 8192;

    public record RequestView(Ticket ticket, Offer offer, Lease lease, Attempt attempt) {
    }

    public record OccupancyProof(Lease lease, Units held, Attempt attempt, long effectiveAt, long journalSequence) {
        private OccupancyProof atSequence(long sequence) {
            return new OccupancyProof(lease, held, attempt, effectiveAt, sequence);
        }
    }

    public record Audit(long now, Journal.Metadata journal, Map<String, Ledger.Resource> inventory,
                        Map<String, Map<String, Ledger.Quota>> quotas, List<Long> waiting, List<Offer> offers, List<Lease> leases,
                        List<Attempt> attempts, int receipts, ExpiryCursor expiryCursor, int expiries) {
        private Audit withJournal(Journal.Metadata metadata) {
            return new Audit(now, metadata, inventory, quotas, waiting, offers, leases, attempts, receipts,
                expiryCursor, expiries);
        }
    }

    @FunctionalInterface
    public interface Start {
        void launch(Attempt attempt) throws IOException;
    }

    private final Journal journal;
    private final Clock clock;
    private final long offerWindow;
    private AuthorityState state;
    private long observedTime;
    private boolean unavailable;

    private Authority(Journal journal, AuthorityState state, Clock clock, long offerWindow) {
        this.journal = journal;
        this.state = state;
        this.clock = Objects.requireNonNull(clock);
        this.offerWindow = offerWindow;
        observedTime = journal.metadata().effectiveTime();
    }

    public static Authority open(Path file, Clock clock, long offerWindow, FaultControl fault) throws IOException {
        if (offerWindow < 1 || offerWindow > MAX_OFFER_MILLIS) {
            throw new IllegalArgumentException("offer window out of range");
        }
        var state = new AuthorityState();
        Journal journal = Journal.open(file, fault, state::replay);
        var result = new Authority(journal, state, clock, offerWindow);
        try {
            result.transact(Operation.REOPEN, tx -> {
                tx.state.attempts.running()
                    .forEach(attempt -> tx.add(new Event.FinishWork(attempt.id(), Attempt.Outcome.INTERRUPTED, "")));
                return null;
            });
            return result;
        } catch (IOException | RuntimeException failure) {
            try {
                journal.close();
            } catch (IOException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    public synchronized RequestView submit(String tenant, String key, Units requested, int priority, long duration)
            throws IOException {
        var identity = new Ticket.RequestKey(tenant, key);
        return transact(Operation.SUBMIT, tx -> {
            Ticket existing = tx.state.queue.get(identity);
            if (existing != null) {
                if (!existing.matches(requested, priority, duration)) {
                    throw ApiFailure.conflict("request key was already used with different parameters");
                }
                return tx.view(existing.id());
            }
            if (tx.state.queue.all().size() >= MAX_TICKETS) {
                throw ApiFailure.limit("ticket history limit reached");
            }
            tx.state.ledger.requireKnown(requested);
            long id = tx.state.queue.nextId();
            tx.add(new Event.Submit(new Ticket(id, tenant, key, requested, priority, duration, tx.time, Ticket.Stage.WAITING)));
            tx.schedule();
            return tx.view(id);
        });
    }

    public synchronized RequestView request(String tenant, long id) throws IOException {
        return transact(Operation.TICK, tx -> {
            tx.ownedTicket(tenant, id);
            return tx.view(id);
        });
    }

    public synchronized RequestView claim(String tenant, long id) throws IOException {
        return transact(Operation.CLAIM, tx -> {
            Ticket ticket = tx.ownedTicket(tenant, id);
            if (ticket.stage() == Ticket.Stage.CLAIMED) {
                return tx.view(id);
            }
            if (ticket.stage() != Ticket.Stage.OFFERED) {
                throw ApiFailure.conflict("request has no current offer");
            }
            long term = tx.state.leases.nextTerm();
            tx.add(new Event.Claim(id, term, Math.addExact(tx.time, ticket.duration())));
            return tx.view(id);
        });
    }

    public synchronized void capacity(String name, long quantity) throws IOException {
        transact(Operation.CAPACITY, tx -> {
            var previous = tx.state.ledger.info(name);
            if (previous == null || previous.capacity() != quantity) {
                tx.add(new Event.Capacity(name, quantity));
            }
            tx.schedule();
            return null;
        });
    }

    public synchronized void quota(String tenant, String resource, long limit) throws IOException {
        transact(Operation.QUOTA, tx -> {
            if (!tx.state.ledger.has(resource) || tx.state.ledger.quotaLimit(tenant, resource) != limit) {
                tx.add(new Event.Quota(tenant, resource, limit));
            }
            tx.schedule();
            return null;
        });
    }

    public synchronized Receipt renew(String tenant, long term, String key, long extension) throws IOException {
        Ticket.checkDuration(extension);
        var identity = new Receipt.Key(term, Receipt.Kind.RENEW, key);
        return transact(Operation.RENEW, tx -> {
            Lease lease = tx.ownedLease(tenant, term);
            Receipt previous = tx.state.leases.receipt(identity);
            if (previous != null) {
                if (previous.argument() != extension) {
                    throw ApiFailure.conflict("renewal key was already used with different parameters");
                }
                return previous;
            }
            if (!lease.usableAt(tx.time)) {
                throw ApiFailure.conflict("lease is no longer active");
            }
            if (tx.state.leases.receiptCount() >= MAX_RENEW_RECEIPTS) {
                throw ApiFailure.limit("renewal receipt history limit reached");
            }
            long deadline;
            try {
                deadline = tx.state.leases.proposedDeadline(lease, tx.time, extension);
            } catch (IllegalArgumentException invalid) {
                throw ApiFailure.conflict(invalid.getMessage());
            }
            tx.add(new Event.Renew(term, key, extension, deadline));
            return tx.state.leases.receipt(identity);
        });
    }

    public synchronized Receipt release(String tenant, long term, String key) throws IOException {
        var identity = new Receipt.Key(term, Receipt.Kind.RELEASE, key);
        return transact(Operation.RELEASE, tx -> {
            Lease lease = tx.ownedLease(tenant, term);
            Receipt previous = tx.state.leases.receipt(identity);
            if (previous != null) {
                return previous;
            }
            if (!lease.usableAt(tx.time)) {
                throw ApiFailure.conflict("lease is no longer active");
            }
            tx.closeLease(term, Lease.End.RELEASED, key);
            tx.schedule();
            return tx.state.leases.receipt(identity);
        });
    }

    public synchronized Revocation revoke(long term, String key, String reason) throws IOException {
        Ticket.checkIdentifier(key);
        Revocation.checkReason(reason);
        return transact(Operation.REVOKE, tx -> {
            Lease lease = tx.state.leases.get(term);
            if (lease == null) {
                throw ApiFailure.notFound("lease was not found");
            }
            Revocation previous = tx.state.leases.revocation(term);
            if (previous != null && previous.key().equals(key)) {
                if (!previous.reason().equals(reason)) {
                    throw ApiFailure.conflict("revocation key was already used with a different reason");
                }
                return previous;
            }
            if (!lease.usableAt(tx.time)) {
                throw ApiFailure.conflict("lease is no longer active");
            }
            tx.add(new Event.Revoke(term, key, reason));
            tx.fenceWork(term);
            tx.schedule();
            return tx.state.leases.revocation(term);
        });
    }

    public synchronized Lease lease(String tenant, long term) throws IOException {
        return transact(Operation.TICK, tx -> tx.ownedLease(tenant, term));
    }

    public synchronized OccupancyProof proof(String tenant, long term) throws IOException {
        return transact(Operation.TICK, tx -> {
            Lease lease = tx.ownedLease(tenant, term);
            Ticket ticket = tx.state.queue.require(lease.ticketId());
            Units held = tx.state.ledger.proof(ticket.reservation(), lease.usableAt(tx.time));
            return new OccupancyProof(lease, held, tx.state.attempts.forTerm(term), tx.time, 0);
        }).atSequence(journal.metadata().seq());
    }

    /**
     * Reads committed lease-expiry notices strictly after {@code after}, up to {@code limit}.
     *
     * <p>The call is a read of already forced journal state: it appends nothing, so expiry notices
     * for the current clock are produced only by a service transaction that committed them. A
     * cursor names a durable event, so any service over the same journal continues from it.
     */
    public synchronized ExpiryPage expiries(ExpiryCursor after, int limit) throws IOException {
        if (limit < 1 || limit > ExpiryLog.maxLimit()) {
            throw new IllegalArgumentException("expiry read limit out of range");
        }
        if (unavailable) {
            throw new IOException("authority is unavailable; reopen is required");
        }
        return state.expiries.read(after, limit);
    }

    public synchronized Attempt startWork(String tenant, long term, String payload, Start launcher) throws IOException {
        Attempt.checkPayload(payload);
        var launch = transact(Operation.START_WORK, tx -> {
            Lease lease = tx.ownedLease(tenant, term);
            Attempt previous = tx.state.attempts.forTerm(term);
            if (previous != null) {
                if (!previous.payload().equals(payload)) {
                    throw ApiFailure.conflict("lease already has a different action");
                }
                return new Launch(previous, false);
            }
            if (!lease.usableAt(tx.time)) {
                throw ApiFailure.conflict("lease is no longer active");
            }
            if (tx.state.attempts.runningCount() >= MAX_RUNNING) {
                throw ApiFailure.limit("worker capacity is full");
            }
            long id = tx.state.attempts.nextId();
            tx.add(new Event.StartWork(id, term, payload));
            return new Launch(tx.state.attempts.get(id), true);
        });
        if (launch.fresh()) {
            Attempt attempt = launch.attempt();
            if (clock.millis() >= state.leases.require(term).expiresAt()) {
                tick();
                return state.attempts.get(attempt.id());
            }
            try {
                launcher.launch(attempt);
            } catch (IOException unable) {
                try {
                    finishWork(attempt.id(), false, "");
                } catch (IOException settlement) {
                    unable.addSuppressed(settlement);
                }
                throw unable;
            }
        }
        return launch.attempt();
    }

    private record Launch(Attempt attempt, boolean fresh) {
    }

    public synchronized Attempt attempt(String tenant, long id) throws IOException {
        return transact(Operation.TICK, tx -> {
            Attempt attempt = tx.state.attempts.get(id);
            if (attempt == null || !attempt.tenant().equals(tenant)) {
                throw ApiFailure.notFound("action attempt was not found");
            }
            return attempt;
        });
    }

    public synchronized void finishWork(long id, boolean success, String proof) throws IOException {
        transact(Operation.FINISH_WORK, tx -> {
            Attempt attempt = tx.state.attempts.get(id);
            if (attempt != null && attempt.running()) {
                var outcome = success ? Attempt.Outcome.SUCCEEDED : Attempt.Outcome.FAILED;
                tx.add(new Event.FinishWork(id, outcome, success ? proof : ""));
                tx.closeLease(attempt.term(), success ? Lease.End.WORK_SUCCEEDED : Lease.End.WORK_FAILED, "");
                tx.schedule();
            }
            return null;
        });
    }

    public synchronized List<Attempt> tick() throws IOException {
        return transact(Operation.TICK, tx -> tx.state.attempts.fenced());
    }

    public synchronized Audit advanceFixtureClock(long time) throws IOException {
        if (!(clock instanceof FixtureClock fixture)) {
            throw new IllegalStateException("the authority does not use a fixture clock");
        }
        if (time < observedTime) {
            throw new IllegalArgumentException("fixture time cannot precede the journal clock");
        }
        fixture.advanceTo(time);
        return audit();
    }

    public synchronized boolean ready() {
        return !unavailable;
    }

    public synchronized Audit audit() throws IOException {
        return transact(Operation.TICK, tx -> snapshot(tx.state, tx.time, null)).withJournal(journal.metadata());
    }

    public static Audit inspect(Path file) throws IOException {
        var recovered = new AuthorityState();
        var metadata = Journal.inspect(file, recovered::replay);
        return snapshot(recovered, metadata.effectiveTime(), metadata);
    }

    /**
     * Reads the committed expiry notice stream from a journal without taking the writer role, so a
     * newly connected reader resumes after a cursor produced by any earlier service.
     */
    public static ExpiryPage inspectExpiries(Path file, ExpiryCursor after, int limit) throws IOException {
        if (limit < 1 || limit > ExpiryLog.maxLimit()) {
            throw new IllegalArgumentException("expiry read limit out of range");
        }
        var recovered = new AuthorityState();
        Journal.inspect(file, recovered::replay);
        return recovered.expiries.read(after, limit);
    }

    private static Audit snapshot(AuthorityState state, long time, Journal.Metadata metadata) {
        state.verify(time);
        return new Audit(time, metadata, state.ledger.snapshot(), state.ledger.quotaSnapshot(),
            state.queue.waiting().stream().map(Ticket::id).toList(), state.offers.current(),
            state.leases.history(), state.attempts.history(), state.leases.receiptCount(),
            state.expiries.last(), state.expiries.size());
    }

    private <T> T transact(Operation operation, Function<Transaction, T> body) throws IOException {
        if (unavailable) {
            throw new IOException("authority is unavailable; reopen is required");
        }
        observedTime = Math.max(observedTime, clock.millis());
        long sequence = Math.addExact(journal.metadata().seq(), 1);
        var tx = new Transaction(state.copy(), operation, observedTime, sequence);
        tx.sweep(operation != Operation.CAPACITY && operation != Operation.QUOTA);
        T result;
        try {
            result = body.apply(tx);
        } catch (ApiFailure | IllegalArgumentException failure) {
            var maintenance = new Transaction(state.copy(), Operation.TICK, observedTime, sequence);
            maintenance.sweep(true);
            publish(maintenance);
            throw failure;
        }
        publish(tx);
        return result;
    }

    private void publish(Transaction tx) throws IOException {
        if (!tx.events.isEmpty()) {
            if (tx.sequence != Math.addExact(journal.metadata().seq(), 1)) {
                throw new IOException("transaction sequence changed before commit");
            }
            try {
                journal.append(new Batch(tx.sequence, tx.time, tx.operation, tx.events));
            } catch (IOException failure) {
                unavailable = true;
                throw failure;
            }
            state = tx.state;
        }
    }

    @Override
    public synchronized void close() throws IOException {
        unavailable = true;
        journal.close();
    }

    private final class Transaction {
        private final AuthorityState state;
        private final Operation operation;
        private final long time;
        private final long sequence;
        private final List<Event> events = new ArrayList<>();

        private Transaction(AuthorityState state, Operation operation, long time, long sequence) {
            this.state = state;
            this.operation = operation;
            this.time = time;
            this.sequence = sequence;
        }

        void add(Event event) {
            state.apply(time, operation, event, new ExpiryCursor(sequence, events.size() + 1));
            events.add(event);
        }

        void sweep(boolean promote) {
            var expiredOffers = state.offers.due(time);
            for (long id : expiredOffers) {
                add(new Event.DropOffer(id));
            }
            var expiredLeases = state.leases.due(time);
            for (long term : expiredLeases) {
                closeLease(term, Lease.End.EXPIRED, "");
            }
            if (promote && (!expiredOffers.isEmpty() || !expiredLeases.isEmpty())) {
                schedule();
            }
        }

        void schedule() {
            // Evaluate candidates against the diminishing quantity, following priority then ticket ID.
            for (Ticket ticket : state.queue.waiting()) {
                if (WaitingRoom.eligible(state.ledger, ticket)) {
                    long deadline = Math.addExact(time, offerWindow);
                    add(new Event.Reserve(new Offer(ticket.id(), time, deadline)));
                }
            }
        }

        void closeLease(long term, Lease.End reason, String key) {
            add(new Event.EndLease(term, reason, key));
            fenceWork(term);
        }

        void fenceWork(long term) {
            Attempt attempt = state.attempts.forTerm(term);
            if (attempt != null && attempt.running()) {
                add(new Event.FinishWork(attempt.id(), Attempt.Outcome.FENCED, ""));
            }
        }

        Ticket ownedTicket(String tenant, long id) {
            Ticket ticket = state.queue.get(id);
            if (ticket == null || !ticket.tenant().equals(tenant)) {
                throw ApiFailure.notFound("request was not found");
            }
            return ticket;
        }

        Lease ownedLease(String tenant, long term) {
            Lease lease = state.leases.get(term);
            if (lease == null || !lease.tenant().equals(tenant)) {
                throw ApiFailure.notFound("lease was not found");
            }
            return lease;
        }

        RequestView view(long id) {
            Lease lease = state.leases.findByTicket(id);
            Attempt attempt = lease == null ? null : state.attempts.forTerm(lease.term());
            return new RequestView(state.queue.require(id), state.offers.get(id), lease, attempt);
        }
    }
}
