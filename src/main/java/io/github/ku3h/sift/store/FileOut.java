package io.github.ku3h.sift.store;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
    private static final int REPLACE_ATTEMPTS = 200; // about two seconds of waiting, at most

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

    /**
     * Renames a file in one step, replacing the file already at {@code to}. Windows refuses to replace a file while
     * anyone has it open, even for a moment, and readers open the commit file briefly to see which commit is the
     * latest. So on Windows a refusal means waiting a millisecond or so and trying again, for about two seconds.
     */
    public static void replace(Path from, Path to) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (FileSystemException e) {
                // "access denied", or the plain kind that means the file is in use; never a missing file and the like
                boolean inUse = e instanceof AccessDeniedException || e.getClass() == FileSystemException.class;
                if (!WINDOWS || !inUse || attempt == REPLACE_ATTEMPTS) throw e;
            }
            try {
                Thread.sleep(Math.min(attempt, 10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while waiting to replace " + to);
            }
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
