package permitmill.journal;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

public final class FaultControl {
    public enum Boundary {
        BEFORE_APPEND, MID_FRAME, AFTER_FORCE
    }

    @FunctionalInterface
    public interface Exit {
        void terminate(int code);
    }

    private final Batch.Operation operation;
    private final Boundary boundary;
    private final Exit exit;
    private final AtomicBoolean armed;

    private FaultControl(Batch.Operation operation, Boundary boundary, Exit exit) {
        this.operation = operation;
        this.boundary = boundary;
        this.exit = exit;
        armed = new AtomicBoolean(operation != null);
    }

    public static FaultControl disabled() {
        return new FaultControl(null, null, ignored -> { });
    }

    public static FaultControl fixture(Batch.Operation operation, Boundary boundary) {
        return new FaultControl(Objects.requireNonNull(operation), Objects.requireNonNull(boundary),
            code -> Runtime.getRuntime().halt(code));
    }

    boolean triggers(Batch current, Boundary point) {
        return current.operation() == operation && point == boundary && armed.compareAndSet(true, false);
    }

    void stop(Batch batch, Boundary point) {
        System.err.printf("permitmill fixture halt operation=%s boundary=%s seq=%d%n",
            batch.operation(), point, batch.seq());
        System.err.flush();
        exit.terminate(80 + point.ordinal());
        throw new IllegalStateException("fault exit unexpectedly returned");
    }
}
