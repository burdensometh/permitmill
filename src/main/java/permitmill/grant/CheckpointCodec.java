package permitmill.grant;

import permitmill.inventory.Ledger;
import permitmill.inventory.QuotaBook;
import permitmill.inventory.Units;
import permitmill.journal.Journal;
import permitmill.lease.Lease;
import permitmill.lease.LeaseTable;
import permitmill.lease.Receipt;
import permitmill.lease.Revocation;
import permitmill.queue.Ticket;
import permitmill.queue.WaitingRoom;
import permitmill.worker.ActionTable;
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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Binary snapshot format for a complete authority state bound to one journal position. */
final class CheckpointCodec {
    static final int MAX_PAYLOAD = 64 * 1024 * 1024;
    private static final int MAX_TEXT = 256;
    private static final byte SNAPSHOT_MAGIC = 'S';
    private static final int FORMAT = 1;

    private CheckpointCodec() {
    }

    static byte[] encode(CheckpointPayload payload) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(SNAPSHOT_MAGIC);
            out.writeByte(FORMAT);
            writeAnchor(out, payload);
            out.writeLong(payload.effectiveTime());
            writeLedger(out, payload.ledger());
            writeQueue(out, payload.queue());
            writeOffers(out, payload.offers());
            writeLeases(out, payload.leases());
            writeAttempts(out, payload.attempts());
        }
        byte[] encoded = bytes.toByteArray();
        if (encoded.length > MAX_PAYLOAD) {
            throw new IOException("checkpoint snapshot exceeds frame limit");
        }
        return encoded;
    }

    static CheckpointPayload decode(byte[] bytes) throws IOException {
        if (bytes.length < 2 || bytes[0] != SNAPSHOT_MAGIC || bytes[1] != FORMAT) {
            throw new IOException("unrecognized checkpoint format");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            in.readByte();
            in.readByte();
            var anchor = readAnchor(in);
            long effectiveTime = in.readLong();
            if (effectiveTime < 0 || effectiveTime != anchor.effectiveTime()) {
                throw new IOException("checkpoint time does not match its anchor");
            }
            var ledger = readLedger(in);
            var queue = readQueue(in);
            var offers = readOffers(in);
            var leases = readLeases(in);
            var attempts = readAttempts(in);
            if (in.read() != -1) {
                throw new IOException("unexpected data after checkpoint snapshot");
            }
            var state = AuthorityState.restore(ledger, queue, offers, leases, attempts, effectiveTime);
            return new CheckpointPayload(anchor, effectiveTime, state.ledger, state.queue,
                state.offers, state.leases, state.attempts);
        } catch (RuntimeException malformed) {
            throw new IOException("invalid checkpoint snapshot", malformed);
        }
    }

    private static void writeAnchor(DataOutputStream out, CheckpointPayload payload) throws IOException {
        var anchor = payload.anchor();
        out.writeLong(anchor.sequence());
        out.writeLong(anchor.effectiveTime());
        out.writeLong(anchor.offset());
        byte[] digest = anchor.prefixDigest();
        if (digest.length != 32) {
            throw new IOException("invalid journal digest length");
        }
        out.write(digest);
    }

    private static Journal.Anchor readAnchor(DataInputStream in) throws IOException {
        long sequence = in.readLong();
        long effectiveTime = in.readLong();
        long offset = in.readLong();
        byte[] digest = new byte[32];
        in.readFully(digest);
        return new Journal.Anchor(sequence, effectiveTime, offset, digest);
    }

    private static void writeLedger(DataOutputStream out, Ledger ledger) throws IOException {
        var capacities = ledger.capacityEntries();
        var reservations = ledger.reservationList();
        var quotas = ledger.quotaBook();
        var limits = quotas.limitEntries();
        var allocated = quotas.allocatedEntries();
        writeCount(out, capacities, 255, "resource count");
        for (Map.Entry<String, Long> entry : capacities) {
            text(out, entry.getKey());
            out.writeLong(entry.getValue());
        }
        writeCount(out, limits, 8192, "quota limit count");
        for (Map.Entry<QuotaBook.Key, Long> entry : limits) {
            text(out, entry.getKey().tenant());
            text(out, entry.getKey().resource());
            out.writeLong(entry.getValue());
        }
        writeCount(out, allocated, 8192, "quota occupancy count");
        for (Map.Entry<QuotaBook.Key, Long> entry : allocated) {
            text(out, entry.getKey().tenant());
            text(out, entry.getKey().resource());
            out.writeLong(entry.getValue());
        }
        writeCount(out, reservations, 8192, "reservation count");
        for (Ledger.Reservation reservation : reservations) {
            out.writeLong(reservation.ticketId());
            text(out, reservation.tenant());
            vector(out, reservation.units());
        }
    }

    private static Ledger readLedger(DataInputStream in) throws IOException {
        int capacityCount = readCount(in, 255);
        var capacities = new ArrayList<Map.Entry<String, Long>>(capacityCount);
        for (int i = 0; i < capacityCount; i++) {
            capacities.add(Map.entry(text(in), in.readLong()));
        }
        int limitCount = readCount(in, 8192);
        var limits = new ArrayList<Map.Entry<QuotaBook.Key, Long>>(limitCount);
        for (int i = 0; i < limitCount; i++) {
            String tenant = text(in);
            String resource = text(in);
            limits.add(Map.entry(new QuotaBook.Key(tenant, resource), in.readLong()));
        }
        int allocatedCount = readCount(in, 8192);
        var allocated = new ArrayList<Map.Entry<QuotaBook.Key, Long>>(allocatedCount);
        for (int i = 0; i < allocatedCount; i++) {
            String tenant = text(in);
            String resource = text(in);
            allocated.add(Map.entry(new QuotaBook.Key(tenant, resource), in.readLong()));
        }
        int reservationCount = readCount(in, 8192);
        var reservations = new ArrayList<Ledger.Reservation>(reservationCount);
        for (int i = 0; i < reservationCount; i++) {
            long ticketId = in.readLong();
            String tenant = text(in);
            reservations.add(new Ledger.Reservation(ticketId, tenant, vector(in)));
        }
        var quotas = QuotaBook.restore(limits, allocated);
        return Ledger.restore(capacities, quotas, reservations);
    }

    private static void writeQueue(DataOutputStream out, WaitingRoom queue) throws IOException {
        var tickets = queue.orderedAll();
        writeCount(out, tickets, 8192, "ticket count");
        for (Ticket ticket : tickets) {
            writeTicket(out, ticket);
        }
        out.writeLong(queue.highestId());
    }

    private static WaitingRoom readQueue(DataInputStream in) throws IOException {
        int count = readCount(in, 8192);
        var tickets = new ArrayList<Ticket>(count);
        for (int i = 0; i < count; i++) {
            tickets.add(readTicket(in));
        }
        long highId = in.readLong();
        return WaitingRoom.restore(tickets, highId);
    }

    private static void writeTicket(DataOutputStream out, Ticket ticket) throws IOException {
        out.writeLong(ticket.id());
        text(out, ticket.tenant());
        text(out, ticket.key());
        vector(out, ticket.requested());
        out.writeInt(ticket.priority());
        out.writeLong(ticket.duration());
        out.writeLong(ticket.enqueuedAt());
        out.writeByte(stageCode(ticket.stage()));
    }

    private static Ticket readTicket(DataInputStream in) throws IOException {
        long id = in.readLong();
        String tenant = text(in);
        String key = text(in);
        Units units = vector(in);
        int priority = in.readInt();
        long duration = in.readLong();
        long enqueuedAt = in.readLong();
        Ticket.Stage stage = stage(in.readUnsignedByte());
        return new Ticket(id, tenant, key, units, priority, duration, enqueuedAt, stage);
    }

    private static void writeOffers(DataOutputStream out, OfferTable offers) throws IOException {
        var current = offers.current();
        writeCount(out, current, 8192, "offer count");
        for (Offer offer : current) {
            out.writeLong(offer.ticketId());
            out.writeLong(offer.offeredAt());
            out.writeLong(offer.expiresAt());
        }
    }

    private static OfferTable readOffers(DataInputStream in) throws IOException {
        int count = readCount(in, 8192);
        var offers = new ArrayList<Offer>(count);
        for (int i = 0; i < count; i++) {
            offers.add(new Offer(in.readLong(), in.readLong(), in.readLong()));
        }
        return OfferTable.restore(offers);
    }

    private static void writeLeases(DataOutputStream out, LeaseTable table) throws IOException {
        var leases = table.history();
        writeCount(out, leases, 8192, "lease count");
        for (Lease lease : leases) {
            out.writeLong(lease.term());
            out.writeLong(lease.ticketId());
            text(out, lease.tenant());
            vector(out, lease.units());
            out.writeLong(lease.beganAt());
            out.writeLong(lease.expiresAt());
            out.writeLong(lease.endedAt());
            out.writeByte(endCode(lease.end()));
        }
        var receipts = table.receiptList();
        writeCount(out, receipts, 8192, "receipt count");
        for (Receipt receipt : receipts) {
            out.writeLong(receipt.term());
            out.writeByte(receipt.kind() == Receipt.Kind.RENEW ? 1 : 2);
            text(out, receipt.key());
            out.writeLong(receipt.argument());
            out.writeLong(receipt.effectiveAt());
            out.writeLong(receipt.expiresAt());
            out.writeByte(endCode(receipt.outcome()));
        }
        var revocations = table.revocationList();
        writeCount(out, revocations, 8192, "revocation count");
        for (Revocation revocation : revocations) {
            out.writeLong(revocation.term());
            text(out, revocation.key());
            text(out, revocation.reason());
            out.writeLong(revocation.effectiveAt());
            out.writeLong(revocation.priorDeadline());
        }
        out.writeLong(table.highestTerm());
    }

    private static LeaseTable readLeases(DataInputStream in) throws IOException {
        int leaseCount = readCount(in, 8192);
        var leases = new ArrayList<Lease>(leaseCount);
        for (int i = 0; i < leaseCount; i++) {
            long term = in.readLong();
            long ticketId = in.readLong();
            String tenant = text(in);
            Units units = vector(in);
            long beganAt = in.readLong();
            long expiresAt = in.readLong();
            long endedAt = in.readLong();
            Lease.End end = end(in.readUnsignedByte());
            leases.add(new Lease(term, ticketId, tenant, units, beganAt, expiresAt, endedAt, end));
        }
        int receiptCount = readCount(in, 8192);
        var receipts = new ArrayList<Receipt>(receiptCount);
        for (int i = 0; i < receiptCount; i++) {
            long term = in.readLong();
            Receipt.Kind kind = switch (in.readUnsignedByte()) {
                case 1 -> Receipt.Kind.RENEW;
                case 2 -> Receipt.Kind.RELEASE;
                default -> throw new IOException("unknown receipt kind");
            };
            String key = text(in);
            long argument = in.readLong();
            long effectiveAt = in.readLong();
            long expiresAt = in.readLong();
            Lease.End outcome = end(in.readUnsignedByte());
            receipts.add(new Receipt(term, kind, key, argument, effectiveAt, expiresAt, outcome));
        }
        int revocationCount = readCount(in, 8192);
        var revocations = new ArrayList<Revocation>(revocationCount);
        for (int i = 0; i < revocationCount; i++) {
            long term = in.readLong();
            String key = text(in);
            String reason = text(in);
            long effectiveAt = in.readLong();
            long priorDeadline = in.readLong();
            revocations.add(new Revocation(term, key, reason, effectiveAt, priorDeadline));
        }
        long highestTerm = in.readLong();
        return LeaseTable.restore(leases, receipts, revocations, highestTerm);
    }

    private static void writeAttempts(DataOutputStream out, ActionTable table) throws IOException {
        var attempts = table.history();
        writeCount(out, attempts, 8192, "attempt count");
        for (Attempt attempt : attempts) {
            out.writeLong(attempt.id());
            out.writeLong(attempt.term());
            text(out, attempt.tenant());
            text(out, attempt.payload());
            out.writeLong(attempt.startedAt());
            out.writeLong(attempt.endedAt());
            out.writeByte(outcomeCode(attempt.outcome()));
            text(out, attempt.proof());
        }
        out.writeLong(table.highestId());
    }

    private static ActionTable readAttempts(DataInputStream in) throws IOException {
        int count = readCount(in, 8192);
        var attempts = new ArrayList<Attempt>(count);
        for (int i = 0; i < count; i++) {
            long id = in.readLong();
            long term = in.readLong();
            String tenant = text(in);
            String payload = text(in);
            long startedAt = in.readLong();
            long endedAt = in.readLong();
            Attempt.Outcome outcome = outcome(in.readUnsignedByte());
            String proof = text(in);
            attempts.add(new Attempt(id, term, tenant, payload, startedAt, endedAt, outcome, proof));
        }
        long highestId = in.readLong();
        return ActionTable.restore(attempts, highestId);
    }

    private static int stageCode(Ticket.Stage stage) {
        return switch (stage) {
            case WAITING -> 1;
            case OFFERED -> 2;
            case CLAIMED -> 3;
            case OFFER_EXPIRED -> 4;
        };
    }

    private static Ticket.Stage stage(int code) throws IOException {
        return switch (code) {
            case 1 -> Ticket.Stage.WAITING;
            case 2 -> Ticket.Stage.OFFERED;
            case 3 -> Ticket.Stage.CLAIMED;
            case 4 -> Ticket.Stage.OFFER_EXPIRED;
            default -> throw new IOException("unknown ticket stage");
        };
    }

    private static int endCode(Lease.End value) {
        return switch (value) {
            case ACTIVE -> 0;
            case RELEASED -> 1;
            case EXPIRED -> 2;
            case WORK_SUCCEEDED -> 3;
            case WORK_FAILED -> 4;
            case REVOKED -> 5;
        };
    }

    private static Lease.End end(int code) throws IOException {
        return switch (code) {
            case 0 -> Lease.End.ACTIVE;
            case 1 -> Lease.End.RELEASED;
            case 2 -> Lease.End.EXPIRED;
            case 3 -> Lease.End.WORK_SUCCEEDED;
            case 4 -> Lease.End.WORK_FAILED;
            case 5 -> Lease.End.REVOKED;
            default -> throw new IOException("unknown lease outcome");
        };
    }

    private static int outcomeCode(Attempt.Outcome value) {
        return switch (value) {
            case RUNNING -> 1;
            case SUCCEEDED -> 2;
            case FAILED -> 3;
            case FENCED -> 4;
            case INTERRUPTED -> 5;
        };
    }

    private static Attempt.Outcome outcome(int code) throws IOException {
        return switch (code) {
            case 1 -> Attempt.Outcome.RUNNING;
            case 2 -> Attempt.Outcome.SUCCEEDED;
            case 3 -> Attempt.Outcome.FAILED;
            case 4 -> Attempt.Outcome.FENCED;
            case 5 -> Attempt.Outcome.INTERRUPTED;
            default -> throw new IOException("unknown action outcome");
        };
    }

    private static void text(DataOutputStream out, String value) throws IOException {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_TEXT) {
            throw new IOException("checkpoint text exceeds frame limit");
        }
        out.writeShort(encoded.length);
        out.write(encoded);
    }

    private static String text(DataInputStream in) throws IOException {
        int length = in.readUnsignedShort();
        if (length > MAX_TEXT) {
            throw new IOException("checkpoint text exceeds frame limit");
        }
        byte[] encoded = new byte[length];
        in.readFully(encoded);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(encoded)).toString();
    }

    private static void vector(DataOutputStream out, Units units) throws IOException {
        out.writeByte(units.names().size());
        for (Map.Entry<String, Long> entry : units.amounts().entrySet()) {
            text(out, entry.getKey());
            out.writeLong(entry.getValue());
        }
    }

    private static Units vector(DataInputStream in) throws IOException {
        int count = in.readUnsignedByte();
        if (count > Units.MAX_DIMENSIONS) {
            throw new IOException("invalid checkpoint vector size");
        }
        var amounts = new TreeMap<String, Long>();
        String previous = "";
        for (int i = 0; i < count; i++) {
            String name = text(in);
            if (previous.compareTo(name) >= 0) {
                throw new IOException("checkpoint resource vector is not canonical");
            }
            amounts.put(name, in.readLong());
            previous = name;
        }
        return new Units(amounts);
    }

    private static void writeCount(DataOutputStream out, Iterable<?> items, int max, String label) throws IOException {
        int count = 0;
        for (var ignored : items) {
            count++;
        }
        if (count > max) {
            throw new IOException(label + " exceeds checkpoint frame limit");
        }
        out.writeInt(count);
    }

    private static int readCount(DataInputStream in, int max) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > max) {
            throw new IOException("checkpoint collection count out of range");
        }
        return count;
    }
}
