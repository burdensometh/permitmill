package permitmill.worker;

import permitmill.queue.Ticket;

import java.util.Objects;
import java.util.regex.Pattern;

public record Attempt(long id, long term, String tenant, String payload, long startedAt, long endedAt,
                      Outcome outcome, String proof) {
    public enum Outcome {
        RUNNING, SUCCEEDED, FAILED, FENCED, INTERRUPTED
    }

    private static final Pattern PAYLOAD = Pattern.compile("[A-Za-z0-9 ._-]{1,80}");
    private static final Pattern PROOF = Pattern.compile("[a-f0-9]{64}");

    public Attempt {
        Ticket.checkIdentifier(tenant);
        checkPayload(payload);
        Objects.requireNonNull(proof);
        Objects.requireNonNull(outcome);
        if (id < 1 || term < 1 || startedAt < 0
                || (outcome == Outcome.RUNNING ? endedAt != -1 : endedAt < startedAt)
                || (outcome == Outcome.SUCCEEDED ? !PROOF.matcher(proof).matches() : !proof.isEmpty())) {
            throw new IllegalArgumentException("invalid action attempt");
        }
    }

    public static void checkPayload(String value) {
        if (value == null || !PAYLOAD.matcher(value).matches()) {
            throw new IllegalArgumentException("invalid action payload");
        }
    }

    public static Attempt started(long id, long term, String tenant, String payload, long time) {
        return new Attempt(id, term, tenant, payload, time, -1, Outcome.RUNNING, "");
    }

    public Attempt finish(long time, Outcome terminal, String evidence) {
        if (outcome != Outcome.RUNNING || terminal == Outcome.RUNNING) {
            throw new IllegalStateException("attempt is already terminal");
        }
        return new Attempt(id, term, tenant, payload, startedAt, time, terminal, evidence);
    }

    public boolean running() {
        return outcome == Outcome.RUNNING;
    }
}
