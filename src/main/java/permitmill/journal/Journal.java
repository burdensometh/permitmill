package permitmill.journal;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32C;

/** Single writer durable v1 log. Opening rejects corrupt complete frames. */
public final class Journal implements AutoCloseable {
    private static final byte[] HEADER = {'P', 'M', 'J', 1, 0, 0, 0, 0};
    private static final int FRAME_HEADER = Integer.BYTES * 2;
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MIN_FRAME = 21;

    @FunctionalInterface
    public interface Replay {
        void apply(Batch batch);
    }

    /** Verified position a checkpoint state snapshot may resume after. */
    public record Anchor(long sequence, long effectiveTime, long offset, byte[] prefixDigest) {
        public Anchor {
            Objects.requireNonNull(prefixDigest);
            if (sequence < 1 || offset < HEADER.length || prefixDigest.length != 32) {
                throw new IllegalArgumentException("invalid journal anchor");
            }
            prefixDigest = prefixDigest.clone();
        }

        @Override
        public byte[] prefixDigest() {
            return prefixDigest.clone();
        }
    }

    public record Metadata(long seq, long effectiveTime, long validBytes, long discardedTailBytes, long flushes,
                           long checkpointSeq, long checkpointOffset, long skippedTransactions) {
        public Metadata(long seq, long effectiveTime, long validBytes, long discardedTailBytes, long flushes) {
            this(seq, effectiveTime, validBytes, discardedTailBytes, flushes, 0, 0, 0);
        }
    }

    private final FileChannel channel;
    private final FileLock lock;
    private final FaultControl fault;
    private long seq;
    private long time;
    private long tail;
    private long validBytes;
    private long flushes;
    private final long checkpointSeq;
    private final long checkpointOffset;
    private boolean failed;

    private Journal(FileChannel channel, FileLock lock, FaultControl fault, long checkpointSeq, long checkpointOffset) {
        this.channel = channel;
        this.lock = lock;
        this.fault = fault;
        this.checkpointSeq = checkpointSeq;
        this.checkpointOffset = checkpointOffset;
    }

    public static Journal open(Path file, FaultControl fault, Replay apply) throws IOException {
        return open(file, fault, apply, null);
    }

    public static Journal open(Path file, FaultControl fault, Replay apply, Anchor anchor) throws IOException {
        Objects.requireNonNull(fault);
        Objects.requireNonNull(apply);
        boolean newFile = Files.notExists(file);
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
            StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("journal already has a writer");
            }
            long checkpointSeq = 0;
            long checkpointOffset = 0;
            if (anchor != null) {
                validateAnchor(channel, anchor);
                checkpointSeq = anchor.sequence();
                checkpointOffset = anchor.offset();
            }
            var journal = new Journal(channel, lock, fault, checkpointSeq, checkpointOffset);
            journal.scan(apply, true, anchor);
            if (newFile) {
                try (var directory = FileChannel.open(file.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
                    directory.force(true);
                }
            }
            return journal;
        } catch (IOException | RuntimeException problem) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                problem.addSuppressed(closeFailure);
            }
            if (problem instanceof OverlappingFileLockException) {
                throw new IOException("journal already has a writer", problem);
            }
            throw problem;
        }
    }

    public static Metadata inspect(Path file, Replay apply) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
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
                var journal = new Journal(channel, lock, FaultControl.disabled(), 0, 0);
                journal.scan(apply, false, null);
                return journal.metadata();
            }
        }
    }

    /** SHA-256 over the durable journal prefix (header plus complete frames). */
    public static byte[] prefixDigest(Path file, long length) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return digest(channel, length);
        }
    }

    private static byte[] digest(FileChannel channel, long length) throws IOException {
        if (length < 0 || length > channel.size()) {
            throw new IOException("journal digest range is outside the file");
        }
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 digest is unavailable", missing);
        }
        var buffer = ByteBuffer.allocate(64 * 1024);
        long remaining = length;
        long position = 0;
        while (remaining > 0) {
            buffer.clear().limit((int) Math.min(buffer.capacity(), remaining));
            int count = channel.read(buffer, position);
            if (count < 0) {
                throw new EOFException("incomplete journal digest read");
            }
            sha.update(buffer.flip());
            position += count;
            remaining -= count;
        }
        return sha.digest();
    }

    /**
     * Prove an anchor binds to a real, complete journal prefix: the offset is an exact frame
     * boundary, the prefix holds exactly anchor.sequence() contiguous frames ending at the
     * anchor's effective time, and the bytes hash to the recorded digest. This rejects a
     * mid-frame or end-of-file lie and a fabricated sequence or time, not just a foreign digest.
     */
    private static void validateAnchor(FileChannel channel, Anchor anchor) throws IOException {
        long size = channel.size();
        long offset = anchor.offset();
        if (offset < HEADER.length || offset > size) {
            throw new IOException("checkpoint anchor is outside the journal");
        }
        if (!Arrays.equals(read(channel, 0, HEADER.length).array(), HEADER)) {
            throw new IOException("unrecognized journal header");
        }
        long boundary = HEADER.length;
        long counted = 0;
        long lastTime = -1;
        while (boundary < offset) {
            if (offset - boundary < FRAME_HEADER) {
                throw new IOException("checkpoint anchor is not a frame boundary");
            }
            ByteBuffer envelope = read(channel, boundary, FRAME_HEADER);
            int length = envelope.getInt();
            int expectedCrc = envelope.getInt();
            if (length < MIN_FRAME || length > MAX_FRAME) {
                throw new IOException("invalid frame length at " + boundary);
            }
            long next = boundary + FRAME_HEADER + (long) length;
            if (next > offset) {
                throw new IOException("checkpoint anchor is not a frame boundary");
            }
            byte[] bytes = read(channel, boundary + FRAME_HEADER, length).array();
            if (expectedCrc != checksum(bytes)) {
                throw new IOException("invalid frame checksum at " + boundary);
            }
            Batch batch = CodecV1.decode(bytes);
            counted++;
            if (batch.seq() != counted || batch.time() < lastTime) {
                throw new IOException("checkpoint anchor prefix is not a contiguous journal");
            }
            lastTime = batch.time();
            boundary = next;
        }
        if (boundary != offset) {
            throw new IOException("checkpoint anchor is not a frame boundary");
        }
        if (counted != anchor.sequence() || lastTime != anchor.effectiveTime()) {
            throw new IOException("checkpoint anchor sequence or time does not match its journal prefix");
        }
        if (!Arrays.equals(digest(channel, offset), anchor.prefixDigest())) {
            throw new IOException("checkpoint does not bind to this journal");
        }
    }

    private void scan(Replay apply, boolean writable, Anchor anchor) throws IOException {
        long size = channel.size();
        if (size == 0 && writable) {
            channel.position(0);
            writeAll(ByteBuffer.wrap(HEADER));
            channel.force(true);
            size = HEADER.length;
        }
        if (size < HEADER.length || !Arrays.equals(read(0, HEADER.length).array(), HEADER)) {
            throw new IOException("unrecognized journal header");
        }
        long offset;
        if (anchor != null) {
            // The anchor was already proven to be a frame boundary matching its prefix in open().
            offset = anchor.offset();
            seq = anchor.sequence();
            time = anchor.effectiveTime();
        } else {
            offset = HEADER.length;
        }
        while (size - offset >= FRAME_HEADER) {
            ByteBuffer prefix = read(offset, FRAME_HEADER);
            int length = prefix.getInt();
            int expectedCrc = prefix.getInt();
            if (length < MIN_FRAME || length > MAX_FRAME) {
                throw new IOException("invalid frame length at " + offset);
            }
            if (size - offset - FRAME_HEADER < length) {
                break;
            }
            byte[] bytes = read(offset + FRAME_HEADER, length).array();
            if (expectedCrc != checksum(bytes)) {
                throw new IOException("invalid frame checksum at " + offset);
            }
            try {
                Batch batch = CodecV1.decode(bytes);
                if (batch.seq() != seq + 1 || batch.time() < time) {
                    throw new IllegalStateException("sequence or time moves backward");
                }
                TransactionShape.verify(batch);
                apply.apply(batch);
                seq = batch.seq();
                time = batch.time();
            } catch (IOException | RuntimeException invalid) {
                throw new IOException("invalid transaction at " + offset + ": " + invalid.getMessage(), invalid);
            }
            offset += FRAME_HEADER + length;
        }
        tail = size - offset;
        if (tail > 0 && writable) {
            channel.truncate(offset);
            channel.force(true);
        }
        validBytes = offset;
        channel.position(offset);
    }

    public void append(Batch batch) throws IOException {
        if (failed) {
            throw new IOException("journal is unavailable; reopen is required");
        }
        if (batch.seq() != seq + 1 || batch.time() < time) {
            throw new IllegalArgumentException("append would violate journal order");
        }
        TransactionShape.verify(batch);
        byte[] bytes = CodecV1.encode(batch);
        if (bytes.length > MAX_FRAME) {
            throw new IOException("transaction exceeds frame limit");
        }
        checkFault(batch, FaultControl.Boundary.BEFORE_APPEND);
        var envelope = ByteBuffer.allocate(FRAME_HEADER + bytes.length);
        envelope.putInt(bytes.length).putInt(checksum(bytes)).put(bytes).flip();
        try {
            if (fault.triggers(batch, FaultControl.Boundary.MID_FRAME)) {
                envelope.limit(FRAME_HEADER + bytes.length / 2);
                writeAll(envelope);
                channel.force(true);
                fault.stop(batch, FaultControl.Boundary.MID_FRAME);
            }
            writeAll(envelope);
            channel.force(true);
            flushes++;
            checkFault(batch, FaultControl.Boundary.AFTER_FORCE);
        } catch (IOException | RuntimeException issue) {
            failed = true;
            throw issue;
        }
        validBytes += FRAME_HEADER + bytes.length;
        seq = batch.seq();
        time = batch.time();
    }

    private void checkFault(Batch batch, FaultControl.Boundary boundary) {
        if (fault.triggers(batch, boundary)) {
            fault.stop(batch, boundary);
        }
    }

    public Metadata metadata() {
        return new Metadata(seq, time, validBytes, tail, flushes, checkpointSeq, checkpointOffset, checkpointSeq);
    }

    private ByteBuffer read(long offset, int bytes) throws IOException {
        return read(channel, offset, bytes);
    }

    private static ByteBuffer read(FileChannel source, long offset, int bytes) throws IOException {
        var buffer = ByteBuffer.allocate(bytes);
        while (buffer.hasRemaining()) {
            int count = source.read(buffer, offset + buffer.position());
            if (count < 0) {
                throw new EOFException("incomplete read");
            }
        }
        return buffer.flip();
    }

    private void writeAll(ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static int checksum(byte[] bytes) {
        var crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
