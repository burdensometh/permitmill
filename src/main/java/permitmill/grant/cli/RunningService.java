package permitmill.grant.cli;

import permitmill.grant.Authority;
import permitmill.grant.CheckpointStore;
import permitmill.grant.http.HttpGateway;
import permitmill.grant.http.IdentityFile;
import permitmill.worker.Supervisor;

import java.io.IOException;
import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

final class RunningService implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RunningService.class.getName());
    private final Authority authority;
    private final Supervisor worker;
    private final HttpGateway gateway;
    private final ScheduledExecutorService ticker;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final CountDownLatch ended = new CountDownLatch(1);

    private RunningService(Authority authority, Supervisor worker, HttpGateway gateway) {
        this.authority = authority;
        this.worker = worker;
        this.gateway = gateway;
        ticker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("permitmill-maintenance").factory());
    }

    static RunningService open(Options options) throws IOException {
        var identities = IdentityFile.load(options.identities());
        Clock clock = options.fixtureClock() != null ? options.fixtureClock() : Clock.systemUTC();
        var authority = Authority.open(options.journal(), clock, options.offerMillis(), options.fault(),
            new CheckpointStore(options.checkpoint()), options.checkpointEvery());
        var worker = new Supervisor(authority, options.workerDelay());
        try {
            var gateway = new HttpGateway(options.address(), authority, worker, identities, options.fixtureClock());
            return new RunningService(authority, worker, gateway);
        } catch (IOException | RuntimeException failure) {
            worker.close();
            try {
                authority.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    int start() {
        gateway.start();
        ticker.scheduleWithFixedDelay(this::maintain, 100, 100, TimeUnit.MILLISECONDS);
        return gateway.port();
    }

    void await() throws InterruptedException {
        ended.await();
    }

    private void maintain() {
        if (!authority.ready()) {
            return;
        }
        try {
            worker.cancelFenced(authority.tick());
        } catch (IOException | RuntimeException failure) {
            LOG.log(Level.WARNING, "scheduled expiry check failed", failure);
        }
    }

    @Override
    public void close() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        try {
            gateway.close();
            ticker.shutdownNow();
            worker.close();
            authority.close();
        } catch (IOException failure) {
            LOG.log(Level.SEVERE, "could not close journal", failure);
        } finally {
            ended.countDown();
        }
    }
}
