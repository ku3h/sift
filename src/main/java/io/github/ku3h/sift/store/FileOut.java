package io.github.ku3h.sift.store;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.zip.CRC32C;

/**
 * Writes a new file from start to end, keeping a checksum (CRC-32C) of every byte.
 *
 * <p>{@link #finish()} ends the file with a footer holding that checksum and doesn't return until the file has
 * reached the disk (fsync). So a finished file is whole. A file that's closed without being finished was abandoned
 * part way, and whoever was writing it deletes it.
 */
public final class FileOut extends DataOut implements Closeable {
    private static final int BUFFER_SIZE = 64 * 1024;

    private final Path path;
    private final FileChannel channel;
    private final ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
    private final CRC32C checksum = new CRC32C();
    private long flushed;
    private boolean closed;

    private FileOut(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    /**
     * Forces a directory's list of names to disk, so files just created or renamed in it survive a power cut. Does
     * nothing on Windows, which can't open a directory to force it and journals renames on its own.
     */
    public static void syncDirectory(Path dir) throws IOException {
        if (WINDOWS) return;
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** Creates a new file. It's an error if one with that name already exists: Sift never overwrites a file. */
    public static FileOut create(Path path) throws IOException {
        return new FileOut(path, FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
    }

    public Path path() {
        return path;
    }

    @Override
    public void writeByte(int b) throws IOException {
        if (!buffer.hasRemaining()) flush();
        buffer.put((byte) b);
    }

    @Override
    public void writeBytes(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        while (length > 0) {
            if (!buffer.hasRemaining()) flush();
            int n = Math.min(length, buffer.remaining());
            buffer.put(bytes, offset, n);
            offset += n;
            length -= n;
        }
    }

    @Override
    public long position() {
        return flushed + buffer.position();
    }

    /** Ends the file with its footer, forces it to disk and closes it. */
    public void finish() throws IOException {
        writeInt(FileFormat.FOOTER_MAGIC);
        flush(); // the checksum now covers everything before it, footer magic included
        writeInt((int) checksum.getValue());
        flush();
        channel.force(true);
        closed = true;
        channel.close();
    }

    /** Closes the file. If it wasn't finished, it's incomplete and should be deleted. */
    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        channel.close();
    }

    private void flush() throws IOException {
        if (closed) throw new IOException("file is closed: " + path);
        buffer.flip();
        int length = buffer.remaining();
        checksum.update(buffer.duplicate());
        while (buffer.hasRemaining()) channel.write(buffer);
        flushed += length;
        buffer.clear();
    }
}
