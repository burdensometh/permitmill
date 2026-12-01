package permitmill;

import permitmill.grant.ApiFailure;
import permitmill.grant.Authority;
import permitmill.inventory.Units;
import permitmill.journal.FaultControl;
import permitmill.lease.FixtureClock;
import permitmill.lease.Lease;
import permitmill.queue.Slot;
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
        run("slot candidates fill each slot exactly once", AuthorityTest::slotPick);
        run("slot choices backtrack so later slots are not boxed out", AuthorityTest::slotBacktrack);
        run("multi-slot offers deduct the summed chosen vector", AuthorityTest::slotSum);
        run("infeasible high-priority ticket is skipped for a lower one", AuthorityTest::slotBypass);
        run("proof exposes original slots and the chosen vector", AuthorityTest::slotProof);
        run("chosen combination survives reopen and release", AuthorityTest::slotReopen);
        run("slot request validates shape and duplicates", AuthorityTest::slotValidation);
        run("bypassed slot ticket is offered once stock grows", AuthorityTest::slotBypassThenGrow);
        run("tenant quota counts the summed multi-slot vector", AuthorityTest::slotQuota);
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

    private static void slotPick(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 4);
            authority.capacity("io", 4);
            authority.capacity("gpu", 4);
            // First slot has two candidates; the first feasible is chosen (cpu before gpu).
            var view = authority.submit("a", "dual", slots("cpu=2|gpu=2;io=1"), 0, 100);
            equal(Ticket.Stage.OFFERED, view.ticket().stage());
            equal("cpu=2,io=1", view.ticket().requested().toString());
            equal(2, view.ticket().chosen().size());
            equal(Units.parse("cpu=2"), view.ticket().chosen().get(0));
            equal(Units.parse("io=1"), view.ticket().chosen().get(1));
            equal(2L, authority.audit().inventory().get("cpu").occupied());
            equal(1L, authority.audit().inventory().get("io").occupied());
            equal(0L, authority.audit().inventory().get("gpu").occupied());
        }
    }

    private static void slotBacktrack(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 2);
            // Greedy would take cpu=2 first and leave nothing for the second slot's cpu=1,
            // so the search must fall back to cpu=1 and then fill the second slot.
            var view = authority.submit("a", "back", slots("cpu=2|cpu=1;cpu=1"), 0, 100);
            equal(Ticket.Stage.OFFERED, view.ticket().stage());
            equal(Units.parse("cpu=1"), view.ticket().chosen().get(0));
            equal(Units.parse("cpu=1"), view.ticket().chosen().get(1));
            equal("cpu=2", view.ticket().requested().toString());
            equal(2L, authority.audit().inventory().get("cpu").occupied());
        }
    }

    private static void slotSum(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 3);
            authority.capacity("io", 3);
            // Two slots both pick cpu; the ledger must charge cpu twice.
            var view = authority.submit("a", "sum", slots("cpu=1;cpu=1|io=1"), 0, 100);
            equal(Ticket.Stage.OFFERED, view.ticket().stage());
            equal("cpu=2", view.ticket().requested().toString());
            equal(2L, authority.audit().inventory().get("cpu").occupied());
            var lease = authority.claim("a", view.ticket().id()).lease();
            equal(Units.parse("cpu=2"), lease.units());
            authority.release("a", lease.term(), "done");
            equal(0L, authority.audit().inventory().get("cpu").occupied());
            equal(0L, authority.audit().inventory().get("io").occupied());
        }
    }

    private static void slotBypass(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 1);
            authority.capacity("gpu", 0);
            authority.capacity("io", 0);
            // High priority wants cpu or gpu plus an io slot it can never fill; skip it.
            authority.submit("a", "high", slots("cpu=1|gpu=1;io=1"), 90, 100);
            var low = authority.submit("b", "low", slots("cpu=1"), 0, 100);
            equal(Ticket.Stage.OFFERED, low.ticket().stage());
            equal(1L, authority.audit().inventory().get("cpu").occupied());
            equal(List.of(1L), authority.audit().waiting());
            equal(List.of(2L), authority.audit().offers().stream().map(o -> o.ticketId()).toList());
        }
    }

    private static void slotProof(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 2);
            authority.capacity("io", 1);
            var view = authority.submit("a", "proof", slots("cpu=2|cpu=1;io=1"), 0, 100);
            var lease = authority.claim("a", view.ticket().id()).lease();
            var proof = authority.proof("a", lease.term());
            equal(2, proof.slots().size());
            equal(List.of(Units.parse("cpu=2"), Units.parse("cpu=1")), proof.slots().get(0).candidates());
            equal(List.of(Units.parse("io=1")), proof.slots().get(1).candidates());
            equal(List.of(Units.parse("cpu=2"), Units.parse("io=1")), proof.chosen());
            equal(Units.parse("cpu=2,io=1"), proof.held());
        }
    }

    private static void slotReopen(Path file) throws Exception {
        var clock = new FixtureClock(0);
        List<Units> chosen;
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 2);
            var view = authority.submit("a", "reopen", slots("cpu=2|cpu=1;cpu=1"), 0, 100);
            chosen = view.ticket().chosen();
            equal(List.of(Units.parse("cpu=1"), Units.parse("cpu=1")), chosen);
            authority.claim("a", view.ticket().id());
        }
        try (var again = open(file, clock)) {
            var ticket = again.request("a", 1).ticket();
            equal(chosen, ticket.chosen());
            equal("cpu=2", ticket.requested().toString());
            equal(2L, again.audit().inventory().get("cpu").occupied());
            again.release("a", 1, "end");
            equal(0L, again.audit().inventory().get("cpu").occupied());
        }
        var inspected = Authority.inspect(file);
        equal(Units.parse("cpu=2"), inspected.leases().getFirst().units());
        equal(Lease.End.RELEASED, inspected.leases().getFirst().end());
    }

    private static void slotValidation(Path file) throws Exception {
        rejects(IllegalArgumentException.class, () -> Slot.parseAll(""));
        rejects(IllegalArgumentException.class, () -> Slot.parseAll("cpu=1;"));
        rejects(IllegalArgumentException.class, () -> Slot.parseAll("cpu=1||io=1"));
        rejects(IllegalArgumentException.class, () -> Slot.parseAll("cpu=1|cpu=1"));
        equal(List.of(new Slot(List.of(Units.parse("cpu=1"), Units.parse("io=1")))), Slot.parseAll("cpu=1|io=1"));
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 1);
            rejects(IllegalArgumentException.class,
                () -> authority.submit("a", "unknown", slots("cpu=1;missing=1"), 0, 10));
        }
    }

    private static void slotBypassThenGrow(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 1);
            var high = authority.submit("a", "high", slots("cpu=1;cpu=1"), 90, 100);
            equal(Ticket.Stage.WAITING, high.ticket().stage());
            var low = authority.submit("b", "low", slots("cpu=2"), 0, 100);
            equal(Ticket.Stage.WAITING, low.ticket().stage());
            // Two units now fit the high ticket alone; it must win over the lower-priority one.
            authority.capacity("cpu", 3);
            equal(Ticket.Stage.OFFERED, authority.request("a", high.ticket().id()).ticket().stage());
            equal("cpu=2", authority.request("a", high.ticket().id()).ticket().requested().toString());
            equal(List.of(low.ticket().id()), authority.audit().waiting());
        }
    }

    private static void slotQuota(Path file) throws Exception {
        try (var authority = open(file, new FixtureClock(0))) {
            authority.capacity("cpu", 5);
            authority.quota("a", "cpu", 3);
            // Two slots each want cpu; the combined 4 exceeds the tenant ceiling of 3.
            var over = authority.submit("a", "over", slots("cpu=2;cpu=2"), 50, 100);
            equal(Ticket.Stage.WAITING, over.ticket().stage());
            var fits = authority.submit("a", "fits", slots("cpu=2;cpu=1"), 0, 100);
            equal(Ticket.Stage.OFFERED, fits.ticket().stage());
            equal("cpu=3", fits.ticket().requested().toString());
            equal(3L, authority.audit().quotas().get("a").get("cpu").occupied());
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

    private static Authority open(Path file, FixtureClock clock) throws IOException {
        return Authority.open(file, clock, 20, FaultControl.disabled());
    }

    private static Authority.RequestView request(Authority authority, String tenant, String key,
                                                 String resources, int priority, long ttl) throws IOException {
        return authority.submit(tenant, key, Units.parse(resources), priority, ttl);
    }

    private static List<Slot> slots(String text) {
        return Slot.parseAll(text);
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
