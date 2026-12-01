package permitmill;

import permitmill.grant.ApiFailure;
import permitmill.grant.Authority;
import permitmill.inventory.Units;
import permitmill.journal.FaultControl;
import permitmill.lease.FixtureClock;
import permitmill.lease.Lease;
import permitmill.queue.Ticket;
import permitmill.worker.Attempt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

public final class AuthorityTest {
    private static int count;

    private AuthorityTest() {
    }

    public static void main(String[] args) throws Exception {
        run("canonical vector and input bounds", AuthorityTest::vectors);
        run("all small joint vectors use all or no capacity", AuthorityTest::exhaustive);
        run("priority, tie order and bypass of blocked ticket", AuthorityTest::priority);
        run("concurrent claim and competing capacity", AuthorityTest::competing);
        run("quota shrink and durable debt", AuthorityTest::quota);
        run("release receipts survive reopens", AuthorityTest::receipts);
        run("absolute expiry, renew key and term fencing", AuthorityTest::expiry);
        run("offer expiry hands off exactly once", AuthorityTest::offerExpiry);
        run("lease expiry during capacity update obeys new limit", AuthorityTest::expiryOnShrink);
        run("worker authorization, outcome and replay", AuthorityTest::worker);
        run("active work interrupted by reopen", AuthorityTest::interrupted);
        run("exclusive writer, read-only verifier and truncated tail", AuthorityTest::journal);
        run("bad complete frame rejected without modifying bytes", AuthorityTest::corruptJournal);
        run("batch release: one flush, per-item failures, idempotent retry and reopen", AuthorityTest::batchRelease);
        run("batch release shares one frame with the expiry sweep", AuthorityTest::batchReleaseSweep);
        System.out.printf("Passed %d authority tests%n", count);
    }

    private static void vectors(Path file) throws Exception {
        equal("cpu=1,io=2", Units.parse("io=2,cpu=1").toString());
        rejects(IllegalArgumentException.class, () -> Units.parse("cpu=1,cpu=2"));
        rejects(IllegalArgumentException.class, () -> Units.parse("cpu=0"));
        rejects(IllegalArgumentException.class, () -> Units.parse("cpu=1000000001"));
        rejects(IllegalArgumentException.class, () -> Units.parse("Cpu=1"));
        try (var authority = open(file, new FixtureClock(0))) {
            rejects(IllegalArgumentException.class, () -> request(authority, "a", "bad", "unknown=1", 0, 10));
            equal(0L, authority.audit().journal().seq());
        }
    }

    private static void exhaustive(Path file) throws Exception {
        for (int capCpu = 0; capCpu < 3; capCpu++) {
            for (int capIo = 0; capIo < 3; capIo++) {
                for (int cpu = 1; cpu <= 2; cpu++) {
                    for (int io = 1; io <= 2; io++) {
                        String name = String.format("%d-%d-%d-%d", capCpu, capIo, cpu, io);
                        try (var authority = open(file.resolveSibling(name), new FixtureClock(1))) {
                            authority.capacity("cpu", capCpu);
                            authority.capacity("io", capIo);
                            String units = "cpu=" + cpu + ",io=" + io;
                            var ticket = request(authority, "a", "joint", units, 0, 100);
                            boolean fits = cpu <= capCpu && io <= capIo;
                            equal(fits ? Ticket.Stage.OFFERED : Ticket.Stage.WAITING, ticket.ticket().stage());
                            equal(fits ? (long) cpu : 0L, authority.audit().inventory().get("cpu").occupied());
                            equal(fits ? (long) io : 0L, authority.audit().inventory().get("io").occupied());
                        }
                    }
                }
            }
        }
    }

    private static void priority(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 0);
            authority.capacity("io", 0);
            request(authority, "a", "blocked", "cpu=1,io=1", 50, 20);
            request(authority, "a", "low", "cpu=1", -1, 20);
            request(authority, "b", "old", "cpu=1", 1, 20);
            request(authority, "a", "new", "cpu=1", 1, 20);
            authority.capacity("cpu", 2);
            equal(List.of(3L, 4L), authority.audit().offers().stream().map(offer -> offer.ticketId()).toList());
            equal(List.of(1L, 2L), authority.audit().waiting());
        }
        equal(List.of(1L, 2L), Authority.inspect(file).waiting());
    }

    private static void competing(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(12));
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            authority.capacity("cpu", 1);
            authority.capacity("io", 1);
            var go = new CountDownLatch(1);
            var requests = new ArrayList<Callable<Authority.RequestView>>();
            for (String tenant : List.of("a", "b")) {
                requests.add(() -> {
                    go.await();
                    return request(authority, tenant, "same", "cpu=1,io=1", 0, 50);
                });
            }
            var first = threads.submit(requests.get(0));
            var second = threads.submit(requests.get(1));
            go.countDown();
            var both = List.of(first.get(), second.get());
            var offered = both.stream().filter(view -> view.offer() != null).toList();
            equal(1, offered.size());
            var winner = offered.getFirst().ticket();
            var claim = threads.submit(() -> authority.claim(winner.tenant(), winner.id()));
            var retry = threads.submit(() -> authority.claim(winner.tenant(), winner.id()));
            equal(claim.get().lease(), retry.get().lease());
            equal(1, authority.audit().leases().size());
            equal(1L, authority.audit().inventory().get("cpu").occupied());
        }
    }

    private static void quota(Path file) throws Exception {
        var clock = new FixtureClock(50);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 3);
            authority.capacity("io", 3);
            authority.quota("a", "cpu", 1);
            request(authority, "a", "offer", "cpu=1,io=1", 0, 200);
            var blocked = request(authority, "a", "block", "cpu=1,io=1", 20, 200);
            var other = request(authority, "b", "other", "cpu=1,io=1", 0, 200);
            equal(Ticket.Stage.WAITING, blocked.ticket().stage());
            equal(Ticket.Stage.OFFERED, other.ticket().stage());
            authority.quota("a", "cpu", 0);
            authority.capacity("cpu", 1);
            equal(1L, authority.audit().inventory().get("cpu").debt());
            equal(1L, authority.audit().quotas().get("a").get("cpu").debt());
            equal(Lease.End.ACTIVE, authority.claim("a", 1).lease().end());
        }
        try (var again = open(file, clock)) {
            equal(1L, again.audit().quotas().get("a").get("cpu").debt());
            equal(1L, again.audit().inventory().get("cpu").debt());
            again.release("a", 1, "release");
            again.capacity("cpu", 3);
            equal(Ticket.Stage.WAITING, again.request("a", 2).ticket().stage());
            again.quota("a", "cpu", -1);
            equal(Ticket.Stage.OFFERED, again.request("a", 2).ticket().stage());
        }
    }

    private static void receipts(Path file) throws Exception {
        var clock = new FixtureClock(100);
        permitmill.lease.Receipt saved;
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "one", "cpu=1", 0, 100);
            var lease = authority.claim("a", 1).lease();
            saved = authority.release("a", lease.term(), "end");
            equal(saved, authority.release("a", lease.term(), "end"));
            rejects(ApiFailure.class, () -> authority.release("a", lease.term(), "other"));
            equal(0L, authority.audit().inventory().get("cpu").occupied());
        }
        try (var authority = open(file, clock)) {
            equal(saved, authority.release("a", 1, "end"));
            equal(1, authority.audit().receipts());
            equal(0L, authority.audit().journal().flushes());
        }
    }

    private static void expiry(Path file) throws Exception {
        var clock = new FixtureClock(100);
        try (var authority = open(file, clock)) {
            authority.capacity("io", 1);
            request(authority, "a", "old", "io=1", 0, 10);
            var term = authority.claim("a", 1).lease().term();
            request(authority, "b", "next", "io=1", 1, 10);
            clock.advanceTo(109);
            var receipt = authority.renew("a", term, "r", 5);
            equal(115L, receipt.expiresAt());
            equal(receipt, authority.renew("a", term, "r", 5));
            rejects(ApiFailure.class, () -> authority.renew("a", term, "r", 6));
            clock.advanceTo(115);
            rejects(ApiFailure.class, () -> authority.renew("a", term, "late", 1));
            equal(receipt, authority.renew("a", term, "r", 5));
            equal(Lease.End.EXPIRED, authority.lease("a", term).end());
            equal(term + 1, authority.claim("b", 2).lease().term());
            rejects(ApiFailure.class, () -> authority.startWork("a", term, "expired", ignored -> {
                throw new AssertionError("expired work must not start");
            }));
        }
    }

    private static void offerExpiry(Path file) throws Exception {
        var clock = new FixtureClock(50);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "old", "cpu=1", 0, 100);
            request(authority, "b", "next", "cpu=1", 0, 100);
        }
        clock.advanceTo(70);
        try (var again = open(file, clock)) {
            equal(Ticket.Stage.OFFER_EXPIRED, again.request("a", 1).ticket().stage());
            rejects(ApiFailure.class, () -> again.claim("a", 1));
            equal(Ticket.Stage.OFFERED, again.request("b", 2).ticket().stage());
            equal(1L, again.audit().inventory().get("cpu").occupied());
        }
    }

    private static void expiryOnShrink(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "short", "cpu=1", 0, 5);
            authority.claim("a", 1);
            request(authority, "b", "waiting", "cpu=1", 0, 50);
            clock.advanceTo(15);
            authority.capacity("cpu", 0);
            equal(Ticket.Stage.WAITING, authority.request("b", 2).ticket().stage());
            equal(0L, authority.audit().inventory().get("cpu").occupied());
        }
        equal(List.of(2L), Authority.inspect(file).waiting());
    }

    private static void worker(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "work", "cpu=1", 0, 100);
            authority.claim("a", 1);
            int[] launches = {0};
            var launcher = (Authority.Start) ignored -> launches[0]++;
            rejects(ApiFailure.class, () -> authority.startWork("b", 1, "compute", launcher));
            var started = authority.startWork("a", 1, "compute", launcher);
            equal(started, authority.startWork("a", 1, "compute", launcher));
            equal(1, launches[0]);
            String proof = "ab".repeat(32);
            authority.finishWork(started.id(), true, proof);
            authority.finishWork(started.id(), false, "");
            equal(proof, authority.attempt("a", started.id()).proof());
            equal(Lease.End.WORK_SUCCEEDED, authority.lease("a", 1).end());
            equal(0L, authority.audit().inventory().get("cpu").occupied());
        }
        equal(Attempt.Outcome.SUCCEEDED, Authority.inspect(file).attempts().getFirst().outcome());
    }

    private static void interrupted(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "work", "cpu=1", 0, 100);
            authority.claim("a", 1);
            authority.startWork("a", 1, "dangling", ignored -> { });
        }
        try (var again = open(file, clock)) {
            equal(Attempt.Outcome.INTERRUPTED, again.attempt("a", 1).outcome());
            equal(Lease.End.ACTIVE, again.lease("a", 1).end());
            equal(1L, again.audit().inventory().get("cpu").occupied());
            again.release("a", 1, "release");
            equal(0L, again.audit().inventory().get("cpu").occupied());
        }
    }

    private static void journal(Path file) throws Exception {
        var clock = new FixtureClock(0);
        try (var active = open(file, clock)) {
            active.capacity("cpu", 1);
            rejects(IOException.class, () -> open(file, clock));
            rejects(IOException.class, () -> Authority.inspect(file));
        }
        long clean = Files.size(file);
        Files.write(file, new byte[]{0, 0, 0}, java.nio.file.StandardOpenOption.APPEND);
        equal(3L, Authority.inspect(file).journal().discardedTailBytes());
        equal(clean + 3, Files.size(file));
        try (var resumed = open(file, clock)) {
            equal(3L, resumed.audit().journal().discardedTailBytes());
            equal(clean, Files.size(file));
        }
    }

    private static void corruptJournal(Path file) throws Exception {
        try (var active = open(file, new FixtureClock(0))) {
            active.capacity("cpu", 1);
        }
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        rejects(IOException.class, () -> Authority.inspect(file));
        rejects(IOException.class, () -> open(file, new FixtureClock(0)));
        if (!Arrays.equals(bytes, Files.readAllBytes(file))) {
            throw new AssertionError("corrupt file was modified");
        }
    }

    private static void batchRelease(Path file) throws Exception {
        var clock = new FixtureClock(100);
        long[] terms = new long[3];
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 4);
            for (int index = 0; index < 3; index++) {
                var ticket = request(authority, "a", "lease-" + index, "cpu=1", 0, 100);
                terms[index] = authority.claim("a", ticket.ticket().id()).lease().term();
            }
            // A waiting ticket that must receive the freed units only after all releases settle.
            var waiting = request(authority, "b", "next", "cpu=3", 0, 100);
            equal(Ticket.Stage.WAITING, waiting.ticket().stage());
            long flushesBefore = authority.audit().journal().flushes();
            long seqBefore = authority.audit().journal().seq();

            var items = new ArrayList<Authority.ReleaseItem>();
            items.add(new Authority.ReleaseItem(terms[0], "k0"));
            items.add(new Authority.ReleaseItem(999L, "missing"));                 // unknown term -> 404
            items.add(new Authority.ReleaseItem(terms[1], "k1"));
            items.add(new Authority.ReleaseItem(terms[2], "k2"));
            var results = authority.releaseBatch("a", items);
            equal(4, results.size());
            equal(200, results.get(0).status());
            equal(404, results.get(1).status());
            equal("not_found", results.get(1).error());
            equal(200, results.get(2).status());
            equal(200, results.get(3).status());
            equal(terms[0], results.get(0).receipt().term());
            equal(Lease.End.RELEASED, results.get(0).receipt().outcome());

            // One frame, one force for the whole batch; one follow-up sweep-free audit changes nothing.
            equal(seqBefore + 1, authority.audit().journal().seq());
            equal(flushesBefore + 1, authority.audit().journal().flushes());

            // Freed capacity is re-offered in one serial-equivalent pass: b's waiting ticket now holds its
            // three units, while every alpha lease is terminally released; one unit stays free.
            var snapshot = authority.audit();
            equal(3L, snapshot.inventory().get("cpu").occupied());
            equal(Ticket.Stage.OFFERED, authority.request("b", waiting.ticket().id()).ticket().stage());
            equal(List.of(waiting.ticket().id()),
                snapshot.offers().stream().map(permitmill.grant.Offer::ticketId).toList());
            equal(List.of(Lease.End.RELEASED, Lease.End.RELEASED, Lease.End.RELEASED),
                snapshot.leases().stream().map(Lease::end).toList());

            // Retrying the whole batch with the same keys replays stored receipts and writes nothing.
            var retried = authority.releaseBatch("a", items);
            equal(results, retried);
            equal(seqBefore + 1, authority.audit().journal().seq());
            equal(flushesBefore + 1, authority.audit().journal().flushes());

            // A different key on an already released term conflicts, like the single release route.
            var conflict = authority.releaseBatch("a", List.of(new Authority.ReleaseItem(terms[0], "other")));
            equal(409, conflict.getFirst().status());
            equal(seqBefore + 1, authority.audit().journal().seq());

            // Tenant isolation: beta cannot settle alpha's active terms even inside a batch.
            var foreignLease = request(authority, "a", "guarded", "cpu=1", 0, 100);
            long guardedTerm = authority.claim("a", foreignLease.ticket().id()).lease().term();
            long seqBeforeForeign = authority.audit().journal().seq();
            var foreign = authority.releaseBatch("b", List.of(
                new Authority.ReleaseItem(guardedTerm, "intrude"), new Authority.ReleaseItem(999L, "absent")));
            equal(404, foreign.get(0).status());
            equal(404, foreign.get(1).status());
            equal(Lease.End.ACTIVE, authority.lease("a", guardedTerm).end());
            equal(seqBeforeForeign, authority.audit().journal().seq());

            // Input bounds for the batch itself.
            rejects(IllegalArgumentException.class, () -> authority.releaseBatch("a", List.of()));
            rejects(IllegalArgumentException.class,
                () -> authority.releaseBatch("a", List.of(new Authority.ReleaseItem(0L, "k"))));
            var oversized = new ArrayList<Authority.ReleaseItem>();
            for (int index = 0; index <= Authority.MAX_BATCH_RELEASES; index++) {
                oversized.add(new Authority.ReleaseItem(1L, "k" + index));
            }
            rejects(IllegalArgumentException.class, () -> authority.releaseBatch("a", oversized));
        }
        // Reopen: receipts survive, replays stay idempotent and the batch frame replays cleanly.
        try (var again = open(file, clock)) {
            equal(4L, again.audit().inventory().get("cpu").occupied());
            var replay = again.releaseBatch("a", List.of(
                new Authority.ReleaseItem(terms[0], "k0"),
                new Authority.ReleaseItem(terms[1], "k1"),
                new Authority.ReleaseItem(999L, "missing")));
            equal(200, replay.get(0).status());
            equal(200, replay.get(1).status());
            equal(404, replay.get(2).status());
            equal(0L, again.audit().journal().flushes());
        }
    }

    private static Authority open(Path file, FixtureClock clock) throws IOException {
        return Authority.open(file, clock, 20, FaultControl.disabled());
    }

    private static void batchReleaseSweep(Path file) throws Exception {
        var clock = new FixtureClock(100);
        long shortTerm;
        long longTerm;
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 2);
            var shortTicket = request(authority, "a", "short", "cpu=1", 0, 10);
            shortTerm = authority.claim("a", shortTicket.ticket().id()).lease().term();
            var longTicket = request(authority, "a", "long", "cpu=1", 0, 500);
            longTerm = authority.claim("a", longTicket.ticket().id()).lease().term();

            // The short lease expires first; the batch must sweep it before settling the long lease.
            clock.advanceTo(120);
            long flushesBefore = authority.audit().journal().flushes();
            var results = authority.releaseBatch("a", List.of(
                new Authority.ReleaseItem(shortTerm, "late"),
                new Authority.ReleaseItem(longTerm, "timely")));
            equal(409, results.get(0).status());
            equal(200, results.get(1).status());

            // Expiry and the accepted release are still a single forced frame.
            equal(flushesBefore + 1, authority.audit().journal().flushes());
            var snapshot = authority.audit();
            equal(List.of(Lease.End.EXPIRED, Lease.End.RELEASED),
                snapshot.leases().stream().map(Lease::end).toList());
            equal(0L, snapshot.inventory().get("cpu").occupied());

            // Reopening replays the mixed sweep-plus-batch frame through the same shape rules.
        }
        try (var again = open(file, clock)) {
            var replayed = again.releaseBatch("a", List.of(new Authority.ReleaseItem(longTerm, "timely")));
            equal(200, replayed.getFirst().status());
            equal(0L, again.audit().journal().flushes());
            equal(List.of(Lease.End.EXPIRED, Lease.End.RELEASED),
                again.audit().leases().stream().map(Lease::end).toList());
        }
    }

    private static Authority.RequestView request(Authority authority, String tenant, String key,
                                                 String resources, int priority, long ttl) throws IOException {
        return authority.submit(tenant, key, Units.parse(resources), priority, ttl);
    }

    private static void run(String name, Scenario scenario) throws Exception {
        var directory = Files.createTempDirectory("permitmill-test-");
        try {
            scenario.run(directory.resolve("journal"));
            count++;
            System.out.println("PASS " + name);
        } finally {
            try (var entries = Files.walk(directory)) {
                for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(entry);
                }
            }
        }
    }

    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("expected " + expected + " but got " + actual);
        }
    }

    private static void rejects(Class<? extends Exception> type, Operation operation) throws Exception {
        try {
            operation.run();
        } catch (Exception failed) {
            if (!type.isInstance(failed)) {
                throw new AssertionError("unexpected exception", failed);
            }
            return;
        }
        throw new AssertionError("expected " + type.getSimpleName());
    }

    @FunctionalInterface
    private interface Operation {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface Scenario {
        void run(Path journal) throws Exception;
    }
}
