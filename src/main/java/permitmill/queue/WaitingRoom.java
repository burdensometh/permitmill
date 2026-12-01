package permitmill.queue;

import permitmill.inventory.Ledger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class WaitingRoom {
    public static final Comparator<Ticket> ORDER = Comparator.comparingInt(Ticket::priority).reversed()
        .thenComparingLong(Ticket::id);

    private final LinkedHashMap<Long, Ticket> tickets;
    private final LinkedHashMap<Ticket.RequestKey, Long> keys;
    private long highId;

    public WaitingRoom() {
        tickets = new LinkedHashMap<>();
        keys = new LinkedHashMap<>();
    }

    private WaitingRoom(WaitingRoom previous) {
        tickets = new LinkedHashMap<>(previous.tickets);
        keys = new LinkedHashMap<>(previous.keys);
        highId = previous.highId;
    }

    public WaitingRoom copy() {
        return new WaitingRoom(this);
    }

    /** Rebuild the ticket index from a checkpoint snapshot, preserving insertion order. */
    public static WaitingRoom restore(Iterable<Ticket> orderedTickets, long highId) {
        var restored = new WaitingRoom();
        long expected = 0;
        for (Ticket ticket : orderedTickets) {
            expected++;
            if (ticket.id() != expected || restored.keys.containsKey(ticket.requestKey())) {
                throw new IllegalStateException("checkpoint ticket history is not contiguous");
            }
            restored.keys.put(ticket.requestKey(), ticket.id());
            restored.tickets.put(ticket.id(), ticket);
        }
        if (highId != expected) {
            throw new IllegalStateException("checkpoint ticket counter does not match history");
        }
        restored.highId = highId;
        return restored;
    }

    public List<Ticket> orderedAll() {
        return List.copyOf(tickets.values());
    }

    public long highestId() {
        return highId;
    }

    public long nextId() {
        return Math.addExact(highId, 1);
    }

    public void submit(Ticket ticket) {
        if (ticket.id() != nextId() || keys.containsKey(ticket.requestKey()) || ticket.stage() != Ticket.Stage.WAITING) {
            throw new IllegalStateException("invalid ticket sequence or duplicate request key");
        }
        keys.put(ticket.requestKey(), ticket.id());
        tickets.put(ticket.id(), ticket);
        highId = ticket.id();
    }

    public Ticket get(long id) {
        return tickets.get(id);
    }

    public Ticket get(Ticket.RequestKey key) {
        return tickets.get(keys.get(key));
    }

    public Ticket require(long id) {
        Ticket ticket = get(id);
        if (ticket == null) {
            throw new IllegalStateException("transaction refers to missing ticket " + id);
        }
        return ticket;
    }

    public void transition(long id, Ticket.Stage stage) {
        tickets.put(id, require(id).changeStage(stage));
    }

    public List<Ticket> waiting() {
        var result = new ArrayList<Ticket>();
        for (Ticket ticket : tickets.values()) {
            if (ticket.stage() == Ticket.Stage.WAITING) {
                result.add(ticket);
            }
        }
        result.sort(ORDER);
        return List.copyOf(result);
    }

    public Ticket nextEligible(Ledger ledger) {
        return waiting().stream().filter(ticket -> eligible(ledger, ticket)).findFirst().orElse(null);
    }

    public static boolean eligible(Ledger ledger, Ticket ticket) {
        return ledger.canReserve(ticket.tenant(), ticket.requested());
    }

    public Map<Long, Ticket> all() {
        return Collections.unmodifiableMap(tickets);
    }
}
