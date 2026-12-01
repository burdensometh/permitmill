package permitmill.queue;

import permitmill.inventory.Ledger;
import permitmill.inventory.Units;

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

    /** Grow a claimed ticket's reserved vector after an augmentation; the stage and identity are kept. */
    public void grow(long id, Units total) {
        Ticket ticket = require(id);
        if (ticket.stage() != Ticket.Stage.CLAIMED || !total.covers(ticket.requested()) || total.equals(ticket.requested())) {
            throw new IllegalStateException("only a claimed ticket may grow");
        }
        tickets.put(id, ticket.withRequested(total));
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
