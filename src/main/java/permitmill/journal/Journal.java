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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32C;

/** Single writer durable log. Opening rejects corrupt complete frames; v1 and v2 headers are both readable. */
public final class Journal implements AutoCloseable {
    static final byte[] V1_HEADER = {'P', 'M', 'J', 1, 0, 0, 0, 0};
    private static final byte[] MAGIC = {'P', 'M', 'J'};
    static final int HEADER_LENGTH = 8;
    private static final int FRAME_HEADER = Integer.BYTES * 2;
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MIN_FRAME = 21;
    private static final int MAX_HEADER_BLOCK = 64 * 1024;

    @FunctionalInterface
    public interface Replay {
        void apply(Batch batch);
    }

    public record Metadata(long seq, long effectiveTime, long validBytes, long discardedTailBytes, long flushes,
                           int format, List<Mapping.Entry> unitMapping) {
        public Metadata(long seq, long effectiveTime, long validBytes, long discardedTailBytes, long flushes) {
            this(seq, effectiveTime, validBytes, discardedTailBytes, flushes, 1, List.of());
        }
    }

    private final FileChannel channel;
    private final FileLock lock;
    private final FaultControl fault;
    private final int format;
    private final List<Mapping.Entry> unitMapping;
    private final long frameOffset;
    private long seq;
    private long time;
    private long tail;
    private long validBytes;
    private long flushes;
    private boolean failed;

    private Journal(FileChannel channel, FileLock lock, FaultControl fault, int format,
                    List<Mapping.Entry> unitMapping, long frameOffset) {
        this.channel = channel;
        this.lock = lock;
        this.fault = fault;
        this.format = format;
        this.unitMapping = unitMapping;
        this.frameOffset = frameOffset;
    }

    /**
     * Build the version 2 header: the fixed eight-byte {@code PMJ 2 0 0 0 0 0} prefix followed by
     * a self-describing mapping block. The block opens with its own big-endian int length, then an
     * int entry count and one length-prefixed legacy/standard name pair plus multiplier per entry.
     */
    public static byte[] v2Header(Mapping mapping) {
        Objects.requireNonNull(mapping);
        var block = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(block)) {
            out.writeInt(mapping.entries().size());
            for (Mapping.Entry entry : mapping.entries()) {
                writeHeaderText(out, entry.legacy());
                writeHeaderText(out, entry.standard());
                out.writeLong(entry.multiplier());
            }
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] blockBytes = block.toByteArray();
        if (blockBytes.length > MAX_HEADER_BLOCK) {
            throw new IllegalArgumentException("unit mapping header block is too large");
        }
        var header = ByteBuffer.allocate(HEADER_LENGTH + Integer.BYTES + blockBytes.length);
        header.put(MAGIC).put((byte) 2).put(new byte[4]); // fixed prefix, reserved bytes zero
        header.putInt(blockBytes.length).put(blockBytes);
        return header.array();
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
            var header = readHeader(channel);
            var journal = new Journal(channel, lock, fault, header.format(), header.mapping(), header.frameOffset());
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
                var header = readHeader(channel);
                var journal = new Journal(channel, lock, FaultControl.disabled(), header.format(),
                    header.mapping(), header.frameOffset());
                journal.scan(apply, false);
                return journal.metadata();
            }
        }
    }

    private record Header(int format, List<Mapping.Entry> mapping, long frameOffset) {
    }

    private static Header readHeader(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size == 0) {
            // A brand-new file gets the version 1 header written during the first scan.
            return new Header(1, List.of(), HEADER_LENGTH);
        }
        if (size < HEADER_LENGTH) {
            throw new IOException("unrecognized journal header");
        }
        ByteBuffer prefix = ByteBuffer.wrap(read(channel, 0, HEADER_LENGTH));
        byte[] magic = new byte[3];
        prefix.get(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new IOException("unrecognized journal header");
        }
        int version = prefix.get() & 0xff;
        return switch (version) {
            case 1 -> {
                if (prefix.getInt() != 0) {
                    throw new IOException("version 1 journal cannot carry a header block");
                }
                yield new Header(1, List.of(), HEADER_LENGTH);
            }
            case 2 -> {
                if (size < HEADER_LENGTH + Integer.BYTES) {
                    throw new IOException("invalid version 2 unit mapping header");
                }
                int blockLength = ByteBuffer.wrap(read(channel, HEADER_LENGTH, Integer.BYTES)).getInt();
                long frameOffset = HEADER_LENGTH + Integer.BYTES + blockLength;
                if (blockLength <= Integer.BYTES || blockLength > MAX_HEADER_BLOCK || size < frameOffset) {
                    throw new IOException("invalid version 2 unit mapping header");
                }
                yield new Header(2, readMapping(channel, HEADER_LENGTH + Integer.BYTES, blockLength), frameOffset);
            }
            default -> throw new IOException("unsupported journal version: " + version);
        };
    }

    private static List<Mapping.Entry> readMapping(FileChannel channel, long blockOffset, int blockLength)
            throws IOException {
        ByteBuffer block = ByteBuffer.wrap(read(channel, blockOffset, blockLength));
        int count = block.getInt();
        if (count < 1 || count > 32) {
            throw new IOException("invalid unit mapping entry count");
        }
        var entries = new ArrayList<Mapping.Entry>(count);
        for (int i = 0; i < count; i++) {
            String legacy = readHeaderText(block);
            String standard = readHeaderText(block);
            long multiplier = block.getLong();
            try {
                entries.add(new Mapping.Entry(legacy, standard, multiplier));
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid unit mapping header: " + invalid.getMessage(), invalid);
            }
        }
        if (block.hasRemaining()) {
            throw new IOException("unit mapping header has trailing bytes");
        }
        try {
            return List.copyOf(new Mapping(entries).entries());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid unit mapping header: " + invalid.getMessage(), invalid);
        }
    }

    private static void writeHeaderText(java.io.DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length > 255) {
            throw new IllegalArgumentException("header text is too long");
        }
        out.writeByte(bytes.length);
        out.write(bytes);
    }

    private static String readHeaderText(ByteBuffer buffer) throws IOException {
        int length = buffer.get() & 0xff;
        if (length == 0 || buffer.remaining() < length) {
            throw new IOException("truncated unit mapping header");
        }
        byte[] bytes = new byte[length];
        buffer.get(bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private void scan(Replay apply, boolean writable) throws IOException {
        long size = channel.size();
        long offset = frameOffset;
        if (size == 0 && writable) {
            channel.position(0);
            writeAll(ByteBuffer.wrap(V1_HEADER));
            channel.force(true);
            size = V1_HEADER.length;
            offset = V1_HEADER.length;
        }
        if (size < frameOffset) {
            throw new IOException("unrecognized journal header");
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

    public int format() {
        return format;
    }

    public List<Mapping.Entry> unitMapping() {
        return unitMapping;
    }

    public Metadata metadata() {
        return new Metadata(seq, time, validBytes, tail, flushes, format, unitMapping);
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
