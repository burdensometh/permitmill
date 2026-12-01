package permitmill.journal;

import permitmill.grant.Offer;
import permitmill.inventory.Units;
import permitmill.lease.Lease;
import permitmill.queue.Ticket;
import permitmill.worker.Attempt;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;

final class CodecV1 {
    static final int MAX_EVENTS = 8192;
    private static final int MAX_TEXT = 256;

    private CodecV1() {
    }

    static byte[] encode(Batch batch) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeLong(batch.seq());
            output.writeLong(batch.time());
            output.writeByte(operationCode(batch.operation()));
            output.writeInt(batch.events().size());
            for (Event event : batch.events()) {
                writeEvent(output, event);
            }
        }
        return bytes.toByteArray();
    }

    static Batch decode(byte[] bytes) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            long seq = input.readLong();
            long time = input.readLong();
            Batch.Operation operation = operation(input.readUnsignedByte());
            int count = input.readInt();
            if (count < 1 || count > MAX_EVENTS) {
                throw new IOException("invalid event count");
            }
            var events = new ArrayList<Event>(count);
            for (int i = 0; i < count; i++) {
                events.add(readEvent(input));
            }
            if (input.read() != -1) {
                throw new IOException("unexpected data after final event");
            }
            return new Batch(seq, time, operation, events);
        } catch (RuntimeException malformed) {
            throw new IOException("invalid version 1 event", malformed);
        }
    }

    private static void writeEvent(DataOutputStream out, Event event) throws IOException {
        switch (event) {
            case Event.Capacity change -> {
                out.writeByte(1);
                text(out, change.resource());
                out.writeLong(change.quantity());
            }
            case Event.Quota quota -> {
                out.writeByte(10);
                text(out, quota.tenant());
                text(out, quota.resource());
                out.writeLong(quota.limit());
            }
            case Event.Submit submitted -> {
                out.writeByte(2);
                Ticket ticket = submitted.ticket();
                out.writeLong(ticket.id());
                text(out, ticket.tenant());
                text(out, ticket.key());
                vector(out, ticket.requested());
                out.writeInt(ticket.priority());
                out.writeLong(ticket.duration());
                out.writeLong(ticket.enqueuedAt());
            }
            case Event.Reserve reserved -> {
                out.writeByte(3);
                Offer offer = reserved.offer();
                out.writeLong(offer.ticketId());
                out.writeLong(offer.offeredAt());
                out.writeLong(offer.expiresAt());
            }
            case Event.Claim claim -> {
                out.writeByte(4);
                out.writeLong(claim.ticket());
                out.writeLong(claim.term());
                out.writeLong(claim.expiresAt());
            }
            case Event.DropOffer drop -> {
                out.writeByte(5);
                out.writeLong(drop.ticket());
            }
            case Event.Renew renewal -> {
                out.writeByte(6);
                out.writeLong(renewal.term());
                text(out, renewal.key());
                out.writeLong(renewal.extension());
                out.writeLong(renewal.expiresAt());
            }
            case Event.EndLease end -> {
                out.writeByte(7);
                out.writeLong(end.term());
                out.writeByte(endCode(end.reason()));
                text(out, end.key());
            }
            case Event.Revoke revoke -> {
                out.writeByte(11);
                out.writeLong(revoke.term());
                text(out, revoke.key());
                text(out, revoke.reason());
            }
            case Event.Shrink shrink -> {
                out.writeByte(12);
                text(out, shrink.key());
                out.writeByte(shrink.capacity().size());
                for (var setting : shrink.capacity()) {
                    text(out, setting.resource());
                    out.writeLong(setting.quantity());
                }
                out.writeByte(shrink.terms().size());
                for (long term : shrink.terms()) {
                    out.writeLong(term);
                }
            }
            case Event.Protect protect -> {
                out.writeByte(13);
                out.writeLong(protect.term());
                out.writeBoolean(protect.protectedTerm());
            }
            case Event.StartWork start -> {
                out.writeByte(8);
                out.writeLong(start.attempt());
                out.writeLong(start.term());
                text(out, start.payload());
            }
            case Event.FinishWork finish -> {
                out.writeByte(9);
                out.writeLong(finish.attempt());
                out.writeByte(outcomeCode(finish.outcome()));
                text(out, finish.proof());
            }
        }
    }

    private static Event readEvent(DataInputStream input) throws IOException {
        return switch (input.readUnsignedByte()) {
            case 1 -> new Event.Capacity(text(input), input.readLong());
            case 2 -> new Event.Submit(new Ticket(input.readLong(), text(input), text(input),
                vector(input), input.readInt(), input.readLong(), input.readLong(), Ticket.Stage.WAITING));
            case 3 -> new Event.Reserve(new Offer(input.readLong(), input.readLong(), input.readLong()));
            case 4 -> new Event.Claim(input.readLong(), input.readLong(), input.readLong());
            case 5 -> new Event.DropOffer(input.readLong());
            case 6 -> new Event.Renew(input.readLong(), text(input), input.readLong(), input.readLong());
            case 7 -> new Event.EndLease(input.readLong(), end(input.readUnsignedByte()), text(input));
            case 8 -> new Event.StartWork(input.readLong(), input.readLong(), text(input));
            case 9 -> new Event.FinishWork(input.readLong(), outcome(input.readUnsignedByte()), text(input));
            case 10 -> new Event.Quota(text(input), text(input), input.readLong());
            case 11 -> new Event.Revoke(input.readLong(), text(input), text(input));
            case 12 -> shrink(input);
            case 13 -> new Event.Protect(input.readLong(), input.readBoolean());
            default -> throw new IOException("unknown event type");
        };
    }

    private static void text(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_TEXT) {
            throw new IOException("text exceeds frame limit");
        }
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    private static String text(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort();
        if (length > MAX_TEXT) {
            throw new IOException("text exceeds frame limit");
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static void vector(DataOutputStream output, Units units) throws IOException {
        output.writeByte(units.names().size());
        for (Map.Entry<String, Long> entry : units.amounts().entrySet()) {
            text(output, entry.getKey());
            output.writeLong(entry.getValue());
        }
    }

    private static Event shrink(DataInputStream input) throws IOException {
        String key = text(input);
        int dimension = input.readUnsignedByte();
        if (dimension < 1 || dimension > Units.MAX_DIMENSIONS) {
            throw new IOException("invalid shrink capacity size");
        }
        var capacity = new ArrayList<permitmill.inventory.CapacitySetting>(dimension);
        String previous = "";
        for (int i = 0; i < dimension; i++) {
            String resource = text(input);
            if (previous.compareTo(resource) >= 0) {
                throw new IOException("shrink capacity is not canonical");
            }
            capacity.add(new permitmill.inventory.CapacitySetting(resource, input.readLong()));
            previous = resource;
        }
        int count = input.readUnsignedByte();
        if (count > permitmill.grant.ShrinkPlan.MAX_TERMS) {
            throw new IOException("invalid shrink term count");
        }
        var terms = new ArrayList<Long>(count);
        long prior = 0;
        for (int i = 0; i < count; i++) {
            long term = input.readLong();
            if (term < 1 || term <= prior) {
                throw new IOException("shrink terms are not ascending");
            }
            terms.add(term);
            prior = term;
        }
        return new Event.Shrink(key, capacity, terms);
    }

    private static Units vector(DataInputStream input) throws IOException {
        int count = input.readUnsignedByte();
        if (count > Units.MAX_DIMENSIONS) {
            throw new IOException("invalid vector size");
        }
        var amounts = new TreeMap<String, Long>();
        String previous = "";
        for (int i = 0; i < count; i++) {
            String name = text(input);
            if (previous.compareTo(name) >= 0) {
                throw new IOException("resource vector is not canonical");
            }
            amounts.put(name, input.readLong());
            previous = name;
        }
        return new Units(amounts);
    }

    private static int operationCode(Batch.Operation value) {
        return switch (value) {
            case CAPACITY -> 1;
            case SUBMIT -> 2;
            case CLAIM -> 3;
            case RENEW -> 4;
            case RELEASE -> 5;
            case TICK -> 6;
            case START_WORK -> 7;
            case FINISH_WORK -> 8;
            case REOPEN -> 9;
            case QUOTA -> 10;
            case REVOKE -> 11;
            case SHRINK -> 12;
            case PROTECT -> 13;
        };
    }

    private static Batch.Operation operation(int code) throws IOException {
        return switch (code) {
            case 1 -> Batch.Operation.CAPACITY;
            case 2 -> Batch.Operation.SUBMIT;
            case 3 -> Batch.Operation.CLAIM;
            case 4 -> Batch.Operation.RENEW;
            case 5 -> Batch.Operation.RELEASE;
            case 6 -> Batch.Operation.TICK;
            case 7 -> Batch.Operation.START_WORK;
            case 8 -> Batch.Operation.FINISH_WORK;
            case 9 -> Batch.Operation.REOPEN;
            case 10 -> Batch.Operation.QUOTA;
            case 11 -> Batch.Operation.REVOKE;
            case 12 -> Batch.Operation.SHRINK;
            case 13 -> Batch.Operation.PROTECT;
            default -> throw new IOException("unknown operation");
        };
    }

    private static int endCode(Lease.End value) {
        return switch (value) {
            case ACTIVE, REVOKED -> throw new IllegalArgumentException("invalid generic lease outcome");
            case RELEASED -> 1;
            case EXPIRED -> 2;
            case WORK_SUCCEEDED -> 3;
            case WORK_FAILED -> 4;
        };
    }

    private static Lease.End end(int code) throws IOException {
        return switch (code) {
            case 1 -> Lease.End.RELEASED;
            case 2 -> Lease.End.EXPIRED;
            case 3 -> Lease.End.WORK_SUCCEEDED;
            case 4 -> Lease.End.WORK_FAILED;
            default -> throw new IOException("unknown lease outcome");
        };
    }

    private static int outcomeCode(Attempt.Outcome value) {
        return switch (value) {
            case RUNNING -> throw new IllegalArgumentException("running attempt cannot be finished");
            case SUCCEEDED -> 1;
            case FAILED -> 2;
            case FENCED -> 3;
            case INTERRUPTED -> 4;
        };
    }

    private static Attempt.Outcome outcome(int code) throws IOException {
        return switch (code) {
            case 1 -> Attempt.Outcome.SUCCEEDED;
            case 2 -> Attempt.Outcome.FAILED;
            case 3 -> Attempt.Outcome.FENCED;
            case 4 -> Attempt.Outcome.INTERRUPTED;
            default -> throw new IOException("unknown action outcome");
        };
    }
}
