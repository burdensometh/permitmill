package permitmill.worker;

import permitmill.grant.Authority;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class Supervisor implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(Supervisor.class.getName());
    private static final Duration STOP_WAIT = Duration.ofSeconds(3);

    private final Authority authority;
    private final Map<Long, Process> processes = new ConcurrentHashMap<>();
    private final String javaBinary;
    private final String classpath;
    private final long delay;
    private volatile boolean closed;

    public Supervisor(Authority authority, long delay) {
        this.authority = authority;
        if (delay < 0 || delay > 5_000) {
            throw new IllegalArgumentException("worker delay out of range");
        }
        this.delay = delay;
        javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        classpath = System.getProperty("java.class.path");
    }

    public Attempt start(String tenant, long term, String payload) throws IOException {
        return authority.startWork(tenant, term, payload, this::launch);
    }

    private synchronized void launch(Attempt attempt) throws IOException {
        if (closed) {
            throw new IOException("worker is closed");
        }
        var builder = new ProcessBuilder(javaBinary, "-cp", classpath, ActionChild.class.getName(),
            Long.toString(attempt.id()), Long.toString(delay), attempt.payload());
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        var process = builder.start();
        processes.put(attempt.id(), process);
        process.onExit().whenComplete((exited, error) -> completed(attempt, process, error));
    }

    private void completed(Attempt attempt, Process process, Throwable error) {
        try (var stdout = process.getInputStream()) {
            String result = "";
            if (error == null && process.exitValue() == 0) {
                result = new String(stdout.readNBytes(128), StandardCharsets.US_ASCII).strip();
            }
            boolean valid = result.equals(ActionChild.digest(attempt.id(), attempt.payload()));
            if (!closed) {
                authority.finishWork(attempt.id(), valid, valid ? result : "");
            }
        } catch (IOException failure) {
            LOG.log(Level.WARNING, "could not persist action completion for attempt " + attempt.id(), failure);
        } finally {
            processes.remove(attempt.id(), process);
        }
    }

    public void cancelFenced(Iterable<Attempt> attempts) {
        for (Attempt attempt : attempts) {
            if (attempt.outcome() == Attempt.Outcome.FENCED) {
                Process process = processes.get(attempt.id());
                if (process != null && process.isAlive()) {
                    process.destroy();
                }
            }
        }
    }

    @Override
    public void close() {
        Map<Long, Process> current;
        synchronized (this) {
            closed = true;
            current = Map.copyOf(processes);
        }
        current.values().forEach(Process::destroy);
        long deadline = System.nanoTime() + STOP_WAIT.toNanos();
        for (Process process : current.values()) {
            try {
                process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
    }
}
