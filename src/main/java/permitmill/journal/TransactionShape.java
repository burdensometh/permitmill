package permitmill.journal;

import permitmill.lease.Lease;

/** Consistency rules for events that were forced together. */
final class TransactionShape {
    private TransactionShape() {
    }

    static void verify(Batch batch) {
        boolean hasMutation = false;
        boolean offered = false;
        boolean inventoryChange = batch.operation() == Batch.Operation.CAPACITY
            || batch.operation() == Batch.Operation.QUOTA;
        for (Event event : batch.events()) {
            if (event instanceof Event.Reserve) {
                offered = true;
                continue;
            }
            if (event instanceof Event.DropOffer
                    || event instanceof Event.EndLease end && end.reason() == Lease.End.EXPIRED) {
                if (hasMutation || offered) {
                    invalid("expiry sweep should precede mutations and offers");
                }
                continue;
            }
            if (event instanceof Event.FinishWork work) {
                switch (work.outcome()) {
                    case FENCED -> { }
                    case INTERRUPTED -> require(batch.operation() == Batch.Operation.REOPEN);
                    case SUCCEEDED, FAILED -> require(batch.operation() == Batch.Operation.FINISH_WORK);
                    case RUNNING -> invalid("work settlement should be terminal");
                }
                continue;
            }
            if (event instanceof Event.EndLease end && (end.reason() == Lease.End.WORK_SUCCEEDED
                    || end.reason() == Lease.End.WORK_FAILED)) {
                require(batch.operation() == Batch.Operation.FINISH_WORK);
                continue;
            }
            if (event instanceof Event.EndLease end && end.reason() == Lease.End.RELEASED) {
                require(batch.operation() == Batch.Operation.RELEASE
                    || batch.operation() == Batch.Operation.BATCH_RELEASE);
                hasMutation = true;
                continue;
            }
            if (hasMutation || offered && inventoryChange) {
                invalid("invalid position for request mutation");
            }
            require(batch.operation() == expectedOperation(event));
            hasMutation = true;
        }
    }

    private static Batch.Operation expectedOperation(Event event) {
        return switch (event) {
            case Event.Capacity ignored -> Batch.Operation.CAPACITY;
            case Event.Quota ignored -> Batch.Operation.QUOTA;
            case Event.Submit ignored -> Batch.Operation.SUBMIT;
            case Event.Claim ignored -> Batch.Operation.CLAIM;
            case Event.Renew ignored -> Batch.Operation.RENEW;
            case Event.EndLease ignored -> throw new IllegalStateException("lease ending is validated by its outcome");
            case Event.Revoke ignored -> Batch.Operation.REVOKE;
            case Event.StartWork ignored -> Batch.Operation.START_WORK;
            case Event.Reserve ignored -> throw new IllegalStateException("offer is an auxiliary event");
            case Event.DropOffer ignored -> throw new IllegalStateException("expiry is an auxiliary event");
            case Event.FinishWork ignored -> throw new IllegalStateException("work outcome is an auxiliary event");
        };
    }

    private static void require(boolean condition) {
        if (!condition) {
            invalid("event does not belong to the transaction operation");
        }
    }

    private static void invalid(String message) {
        throw new IllegalStateException(message);
    }
}
