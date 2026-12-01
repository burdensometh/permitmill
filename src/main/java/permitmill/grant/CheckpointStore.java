package permitmill.grant;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32C;

/**
 * Atomic, checksummed checkpoint file next to one journal. Any unreadable, torn, foreign or
 * inconsistent file is rejected, and callers fall back to replaying the whole journal.
 */
public final class CheckpointStore {
    private static final byte[] MAGIC = {'P', 'M', 'J', 'C', 1, 0, 0, 0};
    private static final int FRAME_HEADER = Integer.BYTES * 2;
    private static final int MAX_FILE = CheckpointCodec.MAX_PAYLOAD + FRAME_HEADER + MAGIC.length;

    private final Path file;

    public CheckpointStore(Path file) {
        if (file == null) {
            throw new IllegalArgumentException("checkpoint path is required");
        }
        this.file = file;
    }

    public Path path() {
        return file;
    }

    public static Path defaultPath(Path journal) {
        String name = journal.getFileName().toString();
        if (!name.endsWith(".pmj")) {
            return journal.resolveSibling(name + ".pmjc");
        }
        return journal.resolveSibling(name.substring(0, name.length() - 4) + ".pmjc");
    }

    /** Load and fully validate a checkpoint. A missing or unusable file rejects startup of the shortcut only. */
    public CheckpointPayload load() throws IOException {
        if (Files.notExists(file)) {
            return null;
        }
        long size = Files.size(file);
        if (size > MAX_FILE || size < MAGIC.length + FRAME_HEADER + 2) {
            throw new IOException("checkpoint file is outside its size bounds");
        }
        byte[] raw = Files.readAllBytes(file);
        for (int i = 0; i < MAGIC.length; i++) {
            if (raw[i] != MAGIC[i]) {
                throw new IOException("unrecognized checkpoint header");
            }
        }
        try (var in = new DataInputStream(new java.io.ByteArrayInputStream(raw, MAGIC.length,
                raw.length - MAGIC.length))) {
            int length = in.readInt();
            int expectedCrc = in.readInt();
            if (length < 2 || MAGIC.length + FRAME_HEADER + length != raw.length) {
                throw new IOException("checkpoint frame length does not match its file");
            }
            byte[] payload = new byte[length];
            in.readFully(payload);
            if (in.read() != -1 || expectedCrc != checksum(payload)) {
                throw new IOException("checkpoint frame is torn or corrupt");
            }
            return CheckpointCodec.decode(payload);
        }
    }

    /** Write a new snapshot to a temporary file, force it, then atomically replace any previous checkpoint. */
    public void write(CheckpointPayload payload) throws IOException {
        byte[] encoded = CheckpointCodec.encode(payload);
        var crc = new CRC32C();
        crc.update(encoded);
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".checkpoint-", ".tmp");
        try {
            try (var out = new BufferedOutputStream(
                    Files.newOutputStream(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
                out.write(MAGIC);
                writeInt(out, encoded.length);
                writeInt(out, (int) crc.getValue());
                out.write(encoded);
                out.flush();
            }
            try (var channel = FileChannel.open(temporary, StandardOpenOption.READ)) {
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var directory = FileChannel.open(parent, StandardOpenOption.READ)) {
                directory.force(true);
            }
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void writeInt(java.io.OutputStream out, int value) throws IOException {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static int checksum(byte[] bytes) {
        var crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }
}
