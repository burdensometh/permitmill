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

    public record Metadata(long seq, long effectiveTime, long validBytes, long discardedTailBytes, long flushes) {
    }

    private final FileChannel channel;
    private final FileLock lock;
    private final FaultControl fault;
    private long seq;
    private long time;
    private long tail;
    private long validBytes;
    private long flushes;
    private boolean failed;

    private Journal(FileChannel channel, FileLock lock, FaultControl fault) {
        this.channel = channel;
        this.lock = lock;
        this.fault = fault;
    }

    public static Journal open(Path file, FaultControl fault, Replay apply) throws IOException {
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
            var journal = new Journal(channel, lock, fault);
            journal.scan(apply, true);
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
                var journal = new Journal(channel, lock, FaultControl.disabled());
                journal.scan(apply, false);
                return journal.metadata();
            }
        }
    }

    private void scan(Replay apply, boolean writable) throws IOException {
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
        long offset = HEADER.length;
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
        return new Metadata(seq, time, validBytes, tail, flushes);
    }

    private ByteBuffer read(long offset, int bytes) throws IOException {
        var buffer = ByteBuffer.allocate(bytes);
        while (buffer.hasRemaining()) {
            int count = channel.read(buffer, offset + buffer.position());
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
