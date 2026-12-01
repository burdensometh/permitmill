package permitmill;

import permitmill.grant.ApiFailure;
import permitmill.grant.Authority;
import permitmill.grant.CheckpointPayload;
import permitmill.grant.CheckpointStore;
import permitmill.inventory.Units;
import permitmill.journal.FaultControl;
import permitmill.journal.Journal;
import permitmill.lease.FixtureClock;
import permitmill.lease.Lease;
import permitmill.queue.Ticket;
import permitmill.worker.Attempt;

import java.io.IOException;
import java.nio.ByteBuffer;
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
        run("checkpoint resume matches a complete replay", AuthorityTest::checkpointResume);
        run("torn and foreign checkpoints fall back to full recovery", AuthorityTest::checkpointRejected);
        run("automatic checkpoints bound the skipped prefix", AuthorityTest::automaticCheckpoint);
        run("checkpoint preserves interrupted work and receipt history", AuthorityTest::checkpointInterrupted);
        run("mispositioned anchor replays the whole journal", AuthorityTest::checkpointMispositioned);
        run("checkpoint recovery truncates a torn later frame", AuthorityTest::checkpointTornTail);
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

    private static void checkpointResume(Path file) throws Exception {
        var clock = new FixtureClock(100);
        var store = new CheckpointStore(file.resolveSibling("snapshot.pmjc"));
        try (var authority = open(file, clock, store, 0)) {
            authority.capacity("cpu", 3);
            authority.capacity("io", 2);
            authority.quota("a", "cpu", 2);
            request(authority, "a", "one", "cpu=1,io=1", 0, 1000);
            var lease = authority.claim("a", 1).lease();
            authority.renew("a", lease.term(), "r", 100);
            request(authority, "b", "two", "cpu=1,io=1", 0, 1000);
            request(authority, "a", "three", "cpu=2", 0, 1000);
            authority.startWork("a", 1, "running", ignored -> { });
        }
        // Baseline: the state a normal full replay reaches once REOPEN has interrupted dangling work.
        Authority.Audit baseline;
        try (var reference = open(file, clock, store, 0)) {
            baseline = reference.audit();
        }
        var result = Authority.checkpoint(file, store);
        equal(result.sequence(), baseline.journal().seq());
        equal(result.offset(), baseline.journal().validBytes());
        equal(result.skippedTransactions(), baseline.journal().seq());
        try (var resumed = open(file, clock, store, 0)) {
            var audit = resumed.audit();
            assertStateEquals(baseline, audit);
            equal(result.sequence(), audit.journal().skippedTransactions());
            equal(result.sequence(), audit.journal().checkpointSeq());
            equal(result.offset(), audit.journal().checkpointOffset());
            equal(0L, audit.journal().flushes());
            // The original renew receipt survives the shortcut and stays idempotent (no new frame).
            long before = audit.journal().seq();
            var renewed = resumed.renew("a", 1, "r", 100);
            equal(renewed, resumed.renew("a", 1, "r", 100));
            equal(before, resumed.audit().journal().seq());
            equal(baseline.receipts(), resumed.audit().receipts());
            // New transactions continue the journal sequence directly after the anchor.
            var release = resumed.release("a", 1, "done");
            equal(release, resumed.release("a", 1, "done"));
            equal(before + 1, resumed.audit().journal().seq());
            // Releasing term 1 hands its units to the waiting ticket 2.
            equal(Ticket.Stage.OFFERED, resumed.request("b", 2).ticket().stage());
            equal(1L, resumed.audit().inventory().get("io").occupied());
            // The next term and ticket ids continue from the checkpointed counters.
            var next = resumed.claim("b", 2).lease();
            equal(2L, next.term());
        }
        // The original log stays intact: an offline inspection still reads every frame.
        equal(baseline.journal().seq() + 2, Authority.inspect(file).journal().seq());
        equal(Authority.inspect(file).leases(), Authority.inspect(file).leases());
    }

    private static void checkpointRejected(Path file) throws Exception {
        var clock = new FixtureClock(50);
        var store = new CheckpointStore(file.resolveSibling("snapshot.pmjc"));
        try (var authority = open(file, clock, store, 0)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "mine", "cpu=1", 0, 100);
            authority.claim("a", 1);
        }
        Authority.Audit baseline;
        try (var reference = open(file, clock, store, 0)) {
            baseline = reference.audit();
        }
        Authority.checkpoint(file, store);

        // A checkpoint captured against a different journal must not bind to this one.
        var other = Files.createTempDirectory("permitmill-foreign-");
        try {
            var foreignStore = new CheckpointStore(other.resolve("foreign.pmjc"));
            try (var foreign = open(other.resolve("journal"), clock, foreignStore, 0)) {
                foreign.capacity("io", 4);
                request(foreign, "z", "alien", "io=2", 0, 100);
            }
            Authority.checkpoint(other.resolve("journal"), foreignStore);
            Files.copy(foreignStore.path(), store.path(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (var resumed = open(file, clock, store, 0)) {
                var audit = resumed.audit();
                assertStateEquals(baseline, audit);
                equal(0L, audit.journal().skippedTransactions());
                equal(1L, resumed.lease("a", 1).term());
            }

            // A half-written checkpoint file is ignored and the journal is fully replayed.
            Authority.checkpoint(file, store);
            byte[] written = Files.readAllBytes(store.path());
            Files.write(store.path(), Arrays.copyOf(written, written.length / 2));
            try (var resumed = open(file, clock, store, 0)) {
                assertStateEquals(baseline, resumed.audit());
                equal(0L, resumed.audit().journal().skippedTransactions());
            }

            // A fully present but checksum-corrupt checkpoint is likewise rejected.
            Files.write(store.path(), written);
            byte[] corrupt = written.clone();
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(store.path(), corrupt);
            try (var resumed = open(file, clock, store, 0)) {
                assertStateEquals(baseline, resumed.audit());
                equal(0L, resumed.audit().journal().skippedTransactions());
            }
        } finally {
            try (var entries = Files.walk(other)) {
                for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(entry);
                }
            }
        }
    }

    private static void automaticCheckpoint(Path file) throws Exception {
        var clock = new FixtureClock(10);
        var store = new CheckpointStore(file.resolveSibling("snapshot.pmjc"));
        try (var authority = open(file, clock, store, 3)) {
            authority.capacity("cpu", 4);
            request(authority, "a", "t1", "cpu=1", 0, 100);
            request(authority, "a", "t2", "cpu=1", 0, 100);
            request(authority, "a", "t3", "cpu=1", 0, 100);
            request(authority, "b", "t4", "cpu=1", 0, 100);
        }
        // The interval fires on the REOPEN batch at sequence 3 and publishes a bound checkpoint.
        CheckpointPayload persisted = store.load();
        equal(3L, persisted.anchor().sequence());
        try (var resumed = open(file, clock, store, 3)) {
            var audit = resumed.audit();
            equal(3L, audit.journal().skippedTransactions());
            equal(3L, audit.journal().checkpointSeq());
            // Continuing to transact still hits the interval and advances the checkpoint.
            resumed.capacity("cpu", 5);
            request(resumed, "a", "t5", "cpu=1", 0, 100);
            equal(6L, store.load().anchor().sequence());
        }
        // A full replay of the same log reaches the identical final state.
        Authority.Audit fullReplay = Authority.inspect(file);
        try (var again = open(file, clock, store, 3)) {
            assertStateEquals(fullReplay, again.audit());
        }
    }

    private static void checkpointInterrupted(Path file) throws Exception {
        var clock = new FixtureClock(10);
        var store = new CheckpointStore(file.resolveSibling("snapshot.pmjc"));
        try (var authority = open(file, clock, store, 0)) {
            authority.capacity("cpu", 1);
            request(authority, "a", "work", "cpu=1", 0, 500);
            authority.claim("a", 1);
            authority.startWork("a", 1, "dangling", ignored -> { });
        }
        // Reopen once so the running work is durably interrupted, then checkpoint that state.
        Authority.Audit baseline;
        try (var again = open(file, clock, store, 0)) {
            equal(Attempt.Outcome.INTERRUPTED, again.attempt("a", 1).outcome());
            baseline = again.audit();
        }
        Authority.checkpoint(file, store);
        try (var resumed = open(file, clock, store, 0)) {
            assertStateEquals(baseline, resumed.audit());
            equal(Attempt.Outcome.INTERRUPTED, resumed.attempt("a", 1).outcome());
            equal(Lease.End.ACTIVE, resumed.lease("a", 1).end());
            equal(1L, resumed.audit().inventory().get("cpu").occupied());
            var release = resumed.release("a", 1, "release");
            equal(release, resumed.release("a", 1, "release"));
            equal(0L, resumed.audit().inventory().get("cpu").occupied());
        }
    }

    private static void checkpointMispositioned(Path file) throws Exception {
        var clock = new FixtureClock(20);
        var store = new CheckpointStore(file.resolveSibling("snapshot.pmjc"));
        try (var authority = open(file, clock, store, 0)) {
            authority.capacity("cpu", 2);
            request(authority, "a", "one", "cpu=1", 0, 100);
            request(authority, "a", "two", "cpu=1", 0, 100);
        }
        Authority.Audit baseline;
        try (var reference = open(file, clock, store, 0)) {
            baseline = reference.audit();
        }
        Authority.checkpoint(file, store);
        CheckpointPayload valid = store.load();

        // Forge an anchor whose digest still matches a real prefix but whose offset is inside a frame.
        long inside = valid.anchor().offset() - 4;
        byte[] digest = Journal.prefixDigest(file, inside);
        var forged = new CheckpointPayload(new Journal.Anchor(valid.anchor().sequence(),
            valid.anchor().effectiveTime(), inside, digest), valid.effectiveTime(), valid.ledger(),
            valid.queue(), valid.offers(), valid.leases(), valid.attempts());
        store.write(forged);
        try (var resumed = open(file, clock, store, 0)) {
            assertStateEquals(baseline, resumed.audit());
            equal(0L, resumed.audit().journal().skippedTransactions());
        }

        // An anchor beyond the end of the journal also triggers a complete replay.
        store.write(valid);
        long beyond = Files.size(file) + 16;
        var beyondAnchor = new CheckpointPayload(new Journal.Anchor(valid.anchor().sequence(),
            valid.anchor().effectiveTime(), beyond, new byte[32]), valid.effectiveTime(), valid.ledger(),
            valid.queue(), valid.offers(), valid.leases(), valid.attempts());
        store.write(beyondAnchor);
        try (var resumed = open(file, clock, store, 0)) {
            assertStateEquals(baseline, resumed.audit());
            equal(0L, resumed.audit().journal().skippedTransactions());
        }

        // A mid-frame offset placed exactly at a truncated EOF must still be rejected.
        store.write(valid);
        long mid = valid.anchor().offset() - 4;
        byte[] truncated = Files.readAllBytes(file);
        Path shortened = file.resolveSibling("shortened.pmj");
        Files.write(shortened, Arrays.copyOf(truncated, (int) mid));
        var shortStore = new CheckpointStore(shortened.resolveSibling("shortened.pmjc"));
        byte[] midDigest = Journal.prefixDigest(shortened, mid);
        shortStore.write(new CheckpointPayload(new Journal.Anchor(valid.anchor().sequence(),
            valid.anchor().effectiveTime(), mid, midDigest), valid.effectiveTime(), valid.ledger(),
            valid.queue(), valid.offers(), valid.leases(), valid.attempts()));
        try (var resumed = open(shortened, clock, shortStore, 0)) {
            equal(0L, resumed.audit().journal().skippedTransactions());
        }

        // A correct boundary and digest with a lied sequence under-reports skipped work and is rejected.
        store.write(valid);
        var liedSequence = new CheckpointPayload(new Journal.Anchor(1, valid.anchor().effectiveTime(),
            valid.anchor().offset(), valid.anchor().prefixDigest()), valid.effectiveTime(), valid.ledger(),
            valid.queue(), valid.offers(), valid.leases(), valid.attempts());
        store.write(liedSequence);
        try (var resumed = open(file, clock, store, 0)) {
            assertStateEquals(baseline, resumed.audit());
            equal(0L, resumed.audit().journal().skippedTransactions());
        }

        // A correct boundary and digest with a fabricated effective time is rejected.
        store.write(valid);
        var liedTime = new CheckpointPayload(new Journal.Anchor(valid.anchor().sequence(),
            valid.anchor().effectiveTime() - 1, valid.anchor().offset(), valid.anchor().prefixDigest()),
            valid.anchor().effectiveTime() - 1, valid.ledger(), valid.queue(), valid.offers(),
            valid.leases(), valid.attempts());
        store.write(liedTime);
        try (var resumed = open(file, clock, store, 0)) {
            assertStateEquals(baseline, resumed.audit());
            equal(0L, resumed.audit().journal().skippedTransactions());
        }
    }

    private static void checkpointTornTail(Path file) throws Exception {
        var clock = new FixtureClock(30);
        var store = new CheckpointStore(file.resolveSibling("snapshot.pmjc"));
        try (var authority = open(file, clock, store, 0)) {
            authority.capacity("cpu", 2);
            request(authority, "a", "one", "cpu=1", 0, 100);
        }
        Authority.Audit baseline;
        try (var reference = open(file, clock, store, 0)) {
            baseline = reference.audit();
        }
        Authority.checkpoint(file, store);
        long anchorOffset = store.load().anchor().offset();

        // A later complete transaction lands after the checkpoint, then a torn frame is appended.
        try (var resumed = open(file, clock, store, 0)) {
            request(resumed, "a", "two", "cpu=1", 0, 100);
        }
        long cleanSize = Files.size(file);
        // A frame header that promises more bytes than remain is a torn (incomplete) final frame.
        var tornHeader = ByteBuffer.allocate(8).putInt(120).putInt(0).array();
        Files.write(file, tornHeader, java.nio.file.StandardOpenOption.APPEND);
        var torn = Authority.inspect(file);
        equal(8L, torn.journal().discardedTailBytes());
        equal(cleanSize + 8, Files.size(file));

        // Shortcut recovery keeps the checkpoint binding, replays the later good frame and drops the torn tail.
        try (var resumed = open(file, clock, store, 0)) {
            var audit = resumed.audit();
            equal(anchorOffset, audit.journal().checkpointOffset());
            equal(store.load().anchor().sequence(), audit.journal().checkpointSeq());
            equal(8L, audit.journal().discardedTailBytes());
            equal(cleanSize, Files.size(file));
            // Both the checkpointed ticket and the later one survive skipping the old prefix.
            equal(1L, resumed.request("a", 1).ticket().id());
            equal(Ticket.Stage.OFFERED, resumed.request("a", 2).ticket().stage());
        }
    }

    private static void assertStateEquals(Authority.Audit expected, Authority.Audit actual) {
        equal(expected.inventory(), actual.inventory());
        equal(expected.quotas(), actual.quotas());
        equal(expected.waiting(), actual.waiting());
        equal(expected.offers(), actual.offers());
        equal(expected.leases(), actual.leases());
        equal(expected.attempts(), actual.attempts());
        equal(expected.receipts(), actual.receipts());
    }

    private static Authority open(Path file, FixtureClock clock) throws IOException {
        return Authority.open(file, clock, 20, FaultControl.disabled());
    }

    private static Authority open(Path file, FixtureClock clock, CheckpointStore store, long every) throws IOException {
        return Authority.open(file, clock, 20, FaultControl.disabled(), store, every);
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
