package io.github.ku3h.sift.store;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * A file of the index, open for reading. Files are never changed once written, so any number of threads can read
 * one at once, each through its own {@link #cursor()}.
 *
 * <p>Don't interrupt a thread while it reads: Java closes a file channel when a thread blocked on it is
 * interrupted, and that would close the file for every reader.
 */
public final class IndexFile implements Closeable {
    /** Bytes a cursor reads at a time unless asked otherwise. */
    public static final int BUFFER_SIZE = 8 * 1024;

    private final String name;
    private final FileChannel channel;
    private final long length;

    private IndexFile(String name, FileChannel channel, long length) {
        this.name = name;
        this.channel = channel;
        this.length = length;
    }

    public static IndexFile open(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            return new IndexFile(path.getFileName().toString(), channel, channel.size());
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    public String name() {
        return name;
    }

    public long length() {
        return length;
    }

    /** A new reader at the start of the file, with the standard buffer size. */
    public FileIn cursor() {
        return cursor(BUFFER_SIZE);
    }

    /** A new reader at the start of the file. A small buffer suits short reads at scattered places. */
    public FileIn cursor(int bufferSize) {
        return new FileIn(name, channel, length, bufferSize);
    }

    /** Reads {@code count} bytes starting at a position into the array. */
    public void read(long position, byte[] bytes, int offset, int count) throws IOException {
        Objects.checkFromIndexSize(offset, count, bytes.length);
        if (position < 0 || count > length - position) {
            throw new CorruptIndexException("read of " + count + " bytes at " + position + " runs past the end", name);
        }
        ByteBuffer target = ByteBuffer.wrap(bytes, offset, count);
        long next = position;
        while (target.hasRemaining()) {
            int n = channel.read(target, next);
            if (n < 0) throw new CorruptIndexException("the file is shorter than expected", name);
            next += n;
        }
    }

    /** Reads {@code count} bytes starting at a position, into a new array. */
    public byte[] read(long position, int count) throws IOException {
        byte[] bytes = new byte[count];
        read(position, bytes, 0, count);
        return bytes;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    @Override
    public String toString() {
        return name;
    }
}
