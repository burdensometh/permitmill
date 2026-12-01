package permitmill.worker;

import permitmill.lease.Lease;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Durable action identities belong to one lease term for their whole lifetime. */
public final class ActionTable {
    private final Map<Long, Attempt> byId;
    private final Map<Long, Long> byTerm;
    private long highestId;
    private int running;

    public ActionTable() {
        byId = new LinkedHashMap<>();
        byTerm = new LinkedHashMap<>();
    }

    private ActionTable(ActionTable original) {
        byId = new LinkedHashMap<>(original.byId);
        byTerm = new LinkedHashMap<>(original.byTerm);
        highestId = original.highestId;
        running = original.running;
    }

    public ActionTable copy() {
        return new ActionTable(this);
    }

    /** Rebuild attempt history, the term index and running count from a checkpoint snapshot. */
    public static ActionTable restore(Iterable<Attempt> orderedAttempts, long highestId) {
        var restored = new ActionTable();
        long expected = 0;
        int running = 0;
        for (Attempt attempt : orderedAttempts) {
            expected++;
            if (attempt.id() != expected || restored.byId.putIfAbsent(attempt.id(), attempt) != null
                    || restored.byTerm.putIfAbsent(attempt.term(), attempt.id()) != null) {
                throw new IllegalStateException("checkpoint attempt history is not contiguous");
            }
            if (attempt.running()) {
                running++;
            }
        }
        if (highestId != expected) {
            throw new IllegalStateException("checkpoint attempt counter does not match history");
        }
        restored.highestId = highestId;
        restored.running = running;
        restored.verify();
        return restored;
    }

    public long highestId() {
        return highestId;
    }

    public long nextId() {
        return Math.addExact(highestId, 1);
    }

    public Attempt get(long id) {
        return byId.get(id);
    }

    public Attempt forTerm(long term) {
        return byId.get(byTerm.get(term));
    }

    public List<Attempt> history() {
        return List.copyOf(byId.values());
    }

    public List<Attempt> running() {
        var result = new ArrayList<Attempt>(running);
        for (Attempt attempt : byId.values()) {
            if (attempt.running()) {
                result.add(attempt);
            }
        }
        return result;
    }

    public int runningCount() {
        return running;
    }

    public List<Attempt> fenced() {
        return byId.values().stream().filter(attempt -> attempt.outcome() == Attempt.Outcome.FENCED).toList();
    }

    public void start(long id, Lease lease, String payload, long now) {
        if (id != nextId() || !lease.usableAt(now) || byTerm.containsKey(lease.term())) {
            throw new IllegalStateException("invalid attempt start");
        }
        Attempt attempt = Attempt.started(id, lease.term(), lease.tenant(), payload, now);
        byId.put(id, attempt);
        byTerm.put(lease.term(), id);
        highestId = id;
        running++;
    }

    public Attempt requireRunning(long id) {
        Attempt current = byId.get(id);
        if (current == null || !current.running()) {
            throw new IllegalStateException("cannot settle missing or terminal attempt");
        }
        return current;
    }

    public void finish(long id, Attempt.Outcome outcome, String proof, long now) {
        Attempt current = requireRunning(id);
        byId.put(id, current.finish(now, outcome, proof));
        running--;
    }

    public void verify() {
        if (running != running().size() || byId.size() != byTerm.size()) {
            throw new IllegalStateException("work index totals disagree");
        }
        for (Attempt attempt : byId.values()) {
            if (!Long.valueOf(attempt.id()).equals(byTerm.get(attempt.term()))) {
                throw new IllegalStateException("work term index disagrees");
            }
        }
    }
}
