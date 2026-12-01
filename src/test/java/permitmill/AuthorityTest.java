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
        run("shrink plan clears joint debt with the fewest terms", AuthorityTest::shrinkMinimal);
        run("shrink plan covers several resource deficits jointly", AuthorityTest::shrinkJointDebt);
        run("shrink plan respects protected terms and live offers", AuthorityTest::shrinkExclusions);
        run("shrink plan breaks ties by lexicographic term list", AuthorityTest::shrinkTieBreak);
        run("shrink solver prefers the lexicographically first minimal cover", AuthorityTest::solverOrdering);
        run("shrink plan rejects the whole request when unsatisfiable", AuthorityTest::shrinkNoSolution);
        run("shrink plan with no debt revokes nothing", AuthorityTest::shrinkNoDebt);
        run("shrink plan fences in-flight work of a revoked term", AuthorityTest::shrinkFencesWork);
        run("shrink plan treats more than 16 candidates as a limit", AuthorityTest::shrinkCandidateLimit);
        run("shrink plan replays by key and survives reopen", AuthorityTest::shrinkReplay);
        run("exclusive writer, read-only verifier and truncated tail", AuthorityTest::journal);
        run("bad complete frame rejected without modifying bytes", AuthorityTest::corruptJournal);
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

    private static void shrinkMinimal(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 4);
            authority.capacity("io", 4);
            long first = claimReserved(authority, "a", "one", "cpu=2,io=1", 50);
            long second = claimReserved(authority, "a", "two", "cpu=2,io=1", 50);
            var plan = authority.shrink("s1", capacity("cpu=2,io=4"));
            // Both terms hold cpu=2,io=1. Occupied is cpu=4,io=2. Target cpu=2 leaves a
            // two-unit cpu deficit, which one term clears exactly; the smaller term wins.
            equal(List.of(first), plan.terms());
            equal(List.of(first), authority.audit().shrinkPlans().getFirst().terms());
            equal(Lease.End.REVOKED, authority.lease("a", first).end());
            equal(Lease.End.ACTIVE, authority.lease("a", second).end());
            equal(0L, authority.audit().inventory().get("cpu").debt());
            equal(0L, authority.audit().inventory().get("io").debt());
        }
    }

    private static void shrinkExclusions(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 3);
            long protectedTerm = claimReserved(authority, "a", "p", "cpu=1", 100);
            authority.protect(protectedTerm, true);
            // An unclaimed offer holds capacity but has no term, so it is never a
            // candidate: only the flexible claim can absorb the deficit.
            request(authority, "b", "offer", "cpu=1", 0, 100);
            long flexible = claimReserved(authority, "a", "f", "cpu=1", 100);
            var plan = authority.shrink("s", capacity("cpu=2"));
            equal(List.of(flexible), plan.terms());
            equal(Lease.End.REVOKED, authority.lease("a", flexible).end());
            equal(Lease.End.ACTIVE, authority.lease("a", protectedTerm).end());
            equal(0L, authority.audit().inventory().get("cpu").debt());
        }
    }

    private static void shrinkTieBreak(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 4);
            // Four identical holders; any single one clears a one-unit deficit, so the
            // smallest ascending term list is exactly the earliest term.
            long t1 = claimReserved(authority, "a", "1", "cpu=1", 100);
            long t2 = claimReserved(authority, "a", "2", "cpu=1", 100);
            long t3 = claimReserved(authority, "a", "3", "cpu=1", 100);
            long t4 = claimReserved(authority, "a", "4", "cpu=1", 100);
            equal(List.of(t1), authority.shrink("one", capacity("cpu=3")).terms());
            equal(List.of(t2), authority.shrink("two", capacity("cpu=2")).terms());
            equal(List.of(t3, t4), authority.shrink("three", capacity("cpu=0")).terms());
        }
    }

    private static void solverOrdering(Path file) throws Exception {
        // Deficit cpu=2, io=1. Minimal covers of size two include [1,4], [2,3], [2,4]
        // and [3,4]. The lexicographically smallest is [1,4]; its bitmask (indices 0 and
        // 3) is larger than [2,3]'s, so a mask-ordered scan would pick the wrong pair.
        var candidates = List.of(
            new permitmill.grant.ShrinkSolver.Candidate(1, Units.parse("io=1")),
            new permitmill.grant.ShrinkSolver.Candidate(2, Units.parse("cpu=1,io=1")),
            new permitmill.grant.ShrinkSolver.Candidate(3, Units.parse("cpu=1,io=1")),
            new permitmill.grant.ShrinkSolver.Candidate(4, Units.parse("cpu=2")));
        var capacity = java.util.Map.of("cpu", 0L, "io", 0L);
        var occupied = java.util.Map.of("cpu", 2L, "io", 1L);
        equal(List.of(1L, 4L), permitmill.grant.ShrinkSolver.solve(capacity, occupied, candidates));
    }

    private static void shrinkNoSolution(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 3);
            long protectedTerm = claimReserved(authority, "a", "p", "cpu=1", 100);
            authority.protect(protectedTerm, true);
            claimReserved(authority, "a", "x", "cpu=1", 100);
            long before = authority.audit().journal().seq();
            rejects(ApiFailure.class, () -> authority.shrink("fail", capacity("cpu=0")));
            // Nothing was committed: capacity, terms and journal sequence are unchanged.
            var after = authority.audit();
            equal(3L, after.inventory().get("cpu").capacity());
            equal(before, after.journal().seq());
            equal(List.of(), after.shrinkPlans());
            equal(Lease.End.ACTIVE, authority.lease("a", protectedTerm).end());
            equal(2L, after.inventory().get("cpu").occupied());
        }
    }

    private static void shrinkJointDebt(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 3);
            authority.capacity("io", 3);
            long small = claimReserved(authority, "a", "s", "cpu=1,io=1", 100);
            long big = claimReserved(authority, "a", "b", "cpu=2,io=2", 100);
            // Target cpu=1,io=1 puts both resources in debt by 2 cpu and 2 io. Only the
            // larger term covers both deficits at once, so it alone is the minimal plan.
            var plan = authority.shrink("joint", capacity("cpu=1,io=1"));
            equal(List.of(big), plan.terms());
            equal(Lease.End.REVOKED, authority.lease("a", big).end());
            equal(Lease.End.ACTIVE, authority.lease("a", small).end());
            var audit = authority.audit();
            equal(0L, audit.inventory().get("cpu").debt());
            equal(0L, audit.inventory().get("io").debt());
            // The surviving small term now holds exactly the requested capacity.
            equal(1L, audit.inventory().get("cpu").occupied());
            equal(1L, audit.inventory().get("io").occupied());
        }
    }


    private static void shrinkReplay(Path file) throws Exception {
        var clock = new FixtureClock(10);
        permitmill.grant.ShrinkPlan saved;
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 2);
            authority.capacity("io", 2);
            long t1 = claimReserved(authority, "a", "1", "cpu=1,io=1", 100);
            long t2 = claimReserved(authority, "a", "2", "cpu=1,io=1", 100);
            saved = authority.shrink("plan", capacity("cpu=0,io=2"));
            equal(List.of(t1, t2), saved.terms());
            equal(saved, authority.shrink("plan", capacity("io=2,cpu=0")));
            rejects(ApiFailure.class, () -> authority.shrink("plan", capacity("cpu=1,io=2")));
        }
        try (var again = open(file, clock)) {
            equal(saved, again.shrink("plan", capacity("cpu=0,io=2")));
            equal(saved.terms(), again.audit().shrinkPlans().getFirst().terms());
            equal(0L, again.audit().inventory().get("cpu").occupied());
            equal(0L, again.audit().inventory().get("cpu").debt());
        }
    }

    private static void shrinkFencesWork(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 1);
            long term = claimReserved(authority, "a", "busy", "cpu=1", 100);
            var attempt = authority.startWork("a", term, "running", ignored -> { });
            var plan = authority.shrink("cut", capacity("cpu=0"));
            equal(List.of(term), plan.terms());
            // Revocation fences the in-flight action and frees its capacity.
            equal(Attempt.Outcome.FENCED, authority.attempt("a", attempt.id()).outcome());
            equal(Lease.End.REVOKED, authority.lease("a", term).end());
            equal(0L, authority.audit().inventory().get("cpu").occupied());
        }
        // The fence and the plan replay together on reopen.
        var reopened = Authority.inspect(file);
        equal(Attempt.Outcome.FENCED, reopened.attempts().getFirst().outcome());
        equal(List.of(1L), reopened.shrinkPlans().getFirst().terms());
    }

    private static void shrinkNoDebt(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 4);
            long term = claimReserved(authority, "a", "hold", "cpu=2", 100);
            // Target leaves one spare unit, so no debt arises and no term is revoked.
            var plan = authority.shrink("roomy", capacity("cpu=3"));
            equal(List.of(), plan.terms());
            equal(Lease.End.ACTIVE, authority.lease("a", term).end());
            equal(3L, authority.audit().inventory().get("cpu").capacity());
            equal(0L, authority.audit().inventory().get("cpu").debt());
        }
        try (var again = open(file, new FixtureClock(10))) {
            equal(List.of(), again.shrink("roomy", capacity("cpu=3")).terms());
        }
    }

    private static void shrinkCandidateLimit(Path file) throws Exception {
        var clock = new FixtureClock(10);
        try (var authority = open(file, clock)) {
            authority.capacity("cpu", 17);
            for (int index = 0; index < 17; index++) {
                claimReserved(authority, "a", "t" + index, "cpu=1", 100);
            }
            long before = authority.audit().journal().seq();
            rejects(ApiFailure.class, () -> authority.shrink("over", capacity("cpu=16")));
            equal(before, authority.audit().journal().seq());
            equal(17L, authority.audit().inventory().get("cpu").occupied());
        }
    }

    private static long claimReserved(Authority authority, String tenant, String key, String resources, long duration)
            throws IOException {
        var ticket = request(authority, tenant, key, resources, 0, duration);
        return authority.claim(tenant, ticket.ticket().id()).lease().term();
    }

    private static List<permitmill.inventory.CapacitySetting> capacity(String vector) {
        return permitmill.inventory.CapacitySetting.parse(vector);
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
