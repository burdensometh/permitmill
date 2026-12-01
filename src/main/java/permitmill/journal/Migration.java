package permitmill.journal;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * One-way, whole-file upgrade of a complete version 1 journal into the standard-unit version 2
 * journal. The source file is never modified: the target is assembled in a sibling temporary file
 * and published with an atomic move.
 *
 * <p>Any framing defect, an incomplete final frame, an unknown legacy resource or a converted
 * quantity outside the supported range aborts the switch before the target is published, so the
 * original v1 file stays byte-for-byte readable.
 */
public final class Migration {
    private static final byte[] V1_MAGIC = {'P', 'M', 'J', 1};
    private static final int FRAME_HEADER = Integer.BYTES * 2;
    private static final int MIN_FRAME = 21;
    private static final int MAX_FRAME = 4 * 1024 * 1024;

    public record Result(int format, long sequence, long effectiveTime, int frames,
                         long sourceBytes, long targetBytes, Mapping mapping) {
    }

    private Migration() {
    }

    /**
     * Convert {@code source} (a complete v1 journal) into a v2 journal at {@code target} using
     * {@code mapping}. The supplied verifier replays every converted transaction before anything
     * is written, so an internally inconsistent conversion never reaches disk.
     */
    public static Result run(Path source, Path target, Mapping mapping, Journal.Replay verifier) throws IOException {
        if (mapping == null || verifier == null) {
            throw new IllegalArgumentException("mapping and verifier are required");
        }
        List<RawFrame> frames;
        long sourceBytes;
        try (FileChannel channel = FileChannel.open(source, StandardOpenOption.READ)) {
            FileLock lock;
            try {
                lock = channel.tryLock(0, Long.MAX_VALUE, true);
            } catch (OverlappingFileLockException active) {
                throw new IOException("journal already has a writer", active);
            }
            if (lock == null) {
                throw new IOException("journal already has a writer");
            }
            try (lock) {
                sourceBytes = channel.size();
                frames = scan(channel);
            }
        }

        List<Batch> converted = new ArrayList<>(frames.size());
        long expectedSeq = 0;
        long lastTime = 0;
        for (RawFrame frame : frames) {
            Batch original = CodecV1.decode(frame.body());
            Batch next = convert(original, mapping);
            if (next.seq() != expectedSeq + 1 || next.time() < lastTime) {
                throw new IOException("conversion would violate journal order");
            }
            TransactionShape.verify(next);
            verifier.apply(next);
            converted.add(next);
            expectedSeq = next.seq();
            lastTime = next.time();
        }

        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path normalizedSource = source.toAbsolutePath().normalize();
        if (!normalizedTarget.equals(normalizedSource) && Files.exists(target)) {
            throw new IOException("refusing to overwrite existing target journal: " + target);
        }
        Path temporary = Files.createTempFile(normalizedTarget.getParent(),
            ".permitmill-migration-" + normalizedTarget.getFileName() + "-", ".tmp");
        boolean published = false;
        long targetBytes;
        try {
            try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                writeAll(out, ByteBuffer.wrap(Journal.v2Header(mapping)));
                for (Batch batch : converted) {
                    byte[] body = CodecV1.encode(batch);
                    if (body.length > MAX_FRAME) {
                        throw new IOException("converted transaction exceeds frame limit");
                    }
                    var envelope = ByteBuffer.allocate(FRAME_HEADER + body.length);
                    envelope.putInt(body.length).putInt(checksum(body)).put(body).flip();
                    writeAll(out, envelope);
                }
                out.force(true);
                targetBytes = out.position();
            }
            try (var directory = FileChannel.open(normalizedTarget.getParent(), StandardOpenOption.READ)) {
                directory.force(true);
            }
            Files.move(temporary, normalizedTarget, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            published = true;
        } finally {
            if (!published) {
                Files.deleteIfExists(temporary);
            }
        }
        return new Result(2, expectedSeq, lastTime, converted.size(), sourceBytes, targetBytes, mapping);
    }

    private static List<RawFrame> scan(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size < Journal.HEADER_LENGTH) {
            throw new IOException("unrecognized journal header");
        }
        byte[] header = read(channel, 0, Journal.HEADER_LENGTH);
        if (!Arrays.equals(Arrays.copyOf(header, 4), V1_MAGIC)) {
            throw new IOException("source journal is not a version 1 journal");
        }
        var frames = new ArrayList<RawFrame>();
        long offset = Journal.HEADER_LENGTH;
        while (size - offset >= FRAME_HEADER) {
            ByteBuffer prefix = ByteBuffer.wrap(read(channel, offset, FRAME_HEADER));
            int length = prefix.getInt();
            int expectedCrc = prefix.getInt();
            if (length < MIN_FRAME || length > MAX_FRAME) {
                throw new IOException("invalid frame length at " + offset);
            }
            if (size - offset - FRAME_HEADER < length) {
                throw new IOException("journal has an incomplete final frame at " + offset
                    + "; reopen it under version 1 before migrating");
            }
            byte[] body = read(channel, offset + FRAME_HEADER, length);
            if (expectedCrc != checksum(body)) {
                throw new IOException("invalid frame checksum at " + offset);
            }
            frames.add(new RawFrame(offset, body));
            offset += FRAME_HEADER + length;
        }
        if (size != offset) {
            throw new IOException("journal has an incomplete final frame at " + offset
                + "; reopen it under version 1 before migrating");
        }
        return frames;
    }

    private static Batch convert(Batch batch, Mapping mapping) {
        var events = new ArrayList<Event>(batch.events().size());
        for (Event event : batch.events()) {
            events.add(convert(event, mapping));
        }
        return new Batch(batch.seq(), batch.time(), batch.operation(), events);
    }

    private static Event convert(Event event, Mapping mapping) {
        return switch (event) {
            case Event.Capacity change -> new Event.Capacity(standardName(change.resource(), mapping),
                mapping.scaleQuantity(change.resource(), change.quantity()));
            case Event.Quota quota -> new Event.Quota(quota.tenant(), standardName(quota.resource(), mapping),
                mapping.scaleQuantity(quota.resource(), quota.limit()));
            case Event.Submit submitted -> {
                var ticket = submitted.ticket();
                yield new Event.Submit(new permitmill.queue.Ticket(ticket.id(), ticket.tenant(), ticket.key(),
                    mapping.convert(ticket.requested()), ticket.priority(), ticket.duration(),
                    ticket.enqueuedAt(), ticket.stage()));
            }
            // Offers, claims, renewals, lease endings, revocations and work carry only IDs and
            // deadlines; the original numbers and deadlines remain directly reconcilable.
            default -> event;
        };
    }

    private static String standardName(String legacy, Mapping mapping) {
        for (Mapping.Entry entry : mapping.entries()) {
            if (entry.legacy().equals(legacy)) {
                return entry.standard();
            }
        }
        throw new IllegalArgumentException("no unit mapping for legacy resource: " + legacy);
    }

    private static int checksum(byte[] bytes) {
        var crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    private static byte[] read(FileChannel channel, long offset, int bytes) throws IOException {
        var buffer = ByteBuffer.allocate(bytes);
        while (buffer.hasRemaining()) {
            int count = channel.read(buffer, offset + buffer.position());
            if (count < 0) {
                throw new EOFException("incomplete read");
            }
        }
        return buffer.flip().array();
    }

    private static void writeAll(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private record RawFrame(long offset, byte[] body) {
    }
}
