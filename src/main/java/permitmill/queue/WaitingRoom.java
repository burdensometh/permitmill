package permitmill.queue;

import permitmill.inventory.Ledger;
import permitmill.util.PersistentMap;

import java.util.ArrayList;
import java.util.List;

/**
 * Tickets, request keys and the waiting order. All indexes are structurally shared, so a
 * transaction snapshot is constant time and never walks settled tickets. Scheduling reads only the
 * waiting index, whose size is bounded by the ticket limit rather than by request history.
 */
public final class WaitingRoom {
    private record Slot(int priority, long id) implements Comparable<Slot> {
        @Override
        public int compareTo(Slot other) {
            int order = Integer.compare(other.priority, priority);
            return order == 0 ? Long.compare(id, other.id) : order;
        }
    }

    private PersistentMap<Long, Ticket> tickets;
    private PersistentMap<Ticket.RequestKey, Long> keys;
    private PersistentMap<Slot, Long> waiting;
    private long highId;

    public WaitingRoom() {
        tickets = PersistentMap.empty();
        keys = PersistentMap.empty();
        waiting = PersistentMap.empty();
        highId = 0;
    }

    private WaitingRoom(PersistentMap<Long, Ticket> tickets, PersistentMap<Ticket.RequestKey, Long> keys,
                        PersistentMap<Slot, Long> waiting, long highId) {
        this.tickets = tickets;
        this.keys = keys;
        this.waiting = waiting;
        this.highId = highId;
    }

    public WaitingRoom copy() {
        return new WaitingRoom(tickets, keys, waiting, highId);
    }

    public long nextId() {
        return Math.addExact(highId, 1);
    }

    public void submit(Ticket ticket) {
        if (ticket.id() != nextId() || keys.get(ticket.requestKey()) != null || ticket.stage() != Ticket.Stage.WAITING) {
            throw new IllegalStateException("invalid ticket sequence or duplicate request key");
        }
        keys = keys.put(ticket.requestKey(), ticket.id());
        tickets = tickets.put(ticket.id(), ticket);
        waiting = waiting.put(new Slot(ticket.priority(), ticket.id()), ticket.id());
        highId = ticket.id();
    }

    public Ticket get(long id) {
        return tickets.get(id);
    }

    public Ticket get(Ticket.RequestKey key) {
        Long id = keys.get(key);
        return id == null ? null : tickets.get(id);
    }

    public Ticket require(long id) {
        Ticket ticket = get(id);
        if (ticket == null) {
            throw new IllegalStateException("transaction refers to missing ticket " + id);
        }
        return ticket;
    }

    public void transition(long id, Ticket.Stage stage) {
        Ticket previous = require(id);
        Ticket next = previous.changeStage(stage);
        if (previous.stage() == Ticket.Stage.WAITING) {
            waiting = waiting.remove(new Slot(previous.priority(), previous.id()));
        }
        if (next.stage() == Ticket.Stage.WAITING) {
            waiting = waiting.put(new Slot(next.priority(), next.id()), next.id());
        }
        tickets = tickets.put(id, next);
    }

    public List<Ticket> waiting() {
        var result = new ArrayList<Ticket>();
        waiting.forEach((slot, id) -> result.add(tickets.get(id)));
        return List.copyOf(result);
    }

    public Ticket nextEligible(Ledger ledger) {
        Ticket found = null;
        for (Ticket ticket : waiting()) {
            if (eligible(ledger, ticket)) {
                found = ticket;
                break;
            }
        }
        return found;
    }

    public static boolean eligible(Ledger ledger, Ticket ticket) {
        return ledger.canReserve(ticket.tenant(), ticket.requested());
    }

    public int size() {
        return tickets.size();
    }

    public List<Ticket> all() {
        var result = new ArrayList<Ticket>();
        tickets.forEach((id, ticket) -> result.add(ticket));
        return List.copyOf(result);
    }
}
