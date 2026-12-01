package permitmill.worker;

import permitmill.lease.Lease;
import permitmill.util.PersistentMap;

import java.util.ArrayList;
import java.util.List;

/**
 * Durable action identities belong to one lease term for their whole lifetime. The indexes are
 * structurally shared, so a transaction snapshot never copies settled attempts, and the running
 * index bounds the work needed to interrupt or count live actions.
 */
public final class ActionTable {
    private PersistentMap<Long, Attempt> byId;
    private PersistentMap<Long, Long> byTerm;
    private PersistentMap<Long, Attempt> active;
    private PersistentMap<Long, Attempt> fenced;
    private long highestId;

    public ActionTable() {
        byId = PersistentMap.empty();
        byTerm = PersistentMap.empty();
        active = PersistentMap.empty();
        fenced = PersistentMap.empty();
        highestId = 0;
    }

    private ActionTable(PersistentMap<Long, Attempt> byId, PersistentMap<Long, Long> byTerm,
                        PersistentMap<Long, Attempt> active, PersistentMap<Long, Attempt> fenced, long highestId) {
        this.byId = byId;
        this.byTerm = byTerm;
        this.active = active;
        this.fenced = fenced;
        this.highestId = highestId;
    }

    public ActionTable copy() {
        return new ActionTable(byId, byTerm, active, fenced, highestId);
    }

    public long nextId() {
        return Math.addExact(highestId, 1);
    }

    public Attempt get(long id) {
        return byId.get(id);
    }

    public Attempt forTerm(long term) {
        Long id = byTerm.get(term);
        return id == null ? null : byId.get(id);
    }

    public List<Attempt> history() {
        var result = new ArrayList<Attempt>();
        byId.forEach((id, attempt) -> result.add(attempt));
        return List.copyOf(result);
    }

    public List<Attempt> running() {
        return List.copyOf(active.values());
    }

    public int runningCount() {
        return active.size();
    }

    public List<Attempt> fenced() {
        return List.copyOf(fenced.values());
    }

    public void start(long id, Lease lease, String payload, long now) {
        if (id != nextId() || !lease.usableAt(now) || byTerm.get(lease.term()) != null) {
            throw new IllegalStateException("invalid attempt start");
        }
        Attempt attempt = Attempt.started(id, lease.term(), lease.tenant(), payload, now);
        byId = byId.put(id, attempt);
        byTerm = byTerm.put(lease.term(), id);
        active = active.put(id, attempt);
        highestId = id;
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
        Attempt settled = current.finish(now, outcome, proof);
        byId = byId.put(id, settled);
        active = active.remove(id);
        if (outcome == Attempt.Outcome.FENCED) {
            fenced = fenced.put(id, settled);
        }
    }

    public void verify() {
        var expectedActive = new ArrayList<Long>();
        var expectedFenced = new ArrayList<Long>();
        byId.forEach((id, attempt) -> {
            Long term = byTerm.get(attempt.term());
            if (!Long.valueOf(id).equals(term)) {
                throw new IllegalStateException("work term index disagrees");
            }
            if (attempt.running()) {
                expectedActive.add(id);
            }
            if (attempt.outcome() == Attempt.Outcome.FENCED) {
                expectedFenced.add(id);
            }
        });
        if (byId.size() != byTerm.size() || active.size() != expectedActive.size()
                || fenced.size() != expectedFenced.size()) {
            throw new IllegalStateException("work index totals disagree");
        }
        for (Long id : expectedActive) {
            if (active.get(id) == null) {
                throw new IllegalStateException("running index disagrees");
            }
        }
        for (Long id : expectedFenced) {
            if (fenced.get(id) == null) {
                throw new IllegalStateException("fenced index disagrees");
            }
        }
    }
}
