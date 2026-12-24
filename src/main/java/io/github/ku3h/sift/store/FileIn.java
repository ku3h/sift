package io.github.ku3h.sift.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Objects;

/**
 * Reads a file through a small buffer of its own, refilled with positional reads ({@code pread}). Many readers can
 * share one open file, each at its own place, from any number of threads, since a positional read never moves the
 * file's own position. The operating system's page cache does the real caching.
 *
 * <p>A reader is meant for one thread at a time. Get one from {@link IndexFile#cursor()}.
 */
public final class FileIn extends DataIn {
    private final FileChannel channel;
    private final long length;
    private final ByteBuffer buffer;
    private long bufferStart; // the file position of the buffer's first byte
    private int bufferLength; // how many bytes in the buffer are valid
    private long pos;

    FileIn(String name, FileChannel channel, long length, int bufferSize) {
        super(name);
        if (bufferSize < 1) throw new IllegalArgumentException("buffer size must be at least 1, not " + bufferSize);
        this.channel = channel;
        this.length = length;
        this.buffer = ByteBuffer.allocate(bufferSize);
    }

    @Override
    public byte readByte() throws IOException {
        long offset = pos - bufferStart;
        if (offset < 0 || offset >= bufferLength) {
            fill(pos);
            offset = 0;
        }
        pos++;
        return buffer.get((int) offset);
    }

    @Override
    public void readBytes(byte[] bytes, int offset, int count) throws IOException {
        Objects.checkFromIndexSize(offset, count, bytes.length);
        if (count > length - pos) throw new CorruptIndexException("read past the end of the file", this);
        while (count > 0) {
            long inBuffer = pos - bufferStart;
            if (inBuffer >= 0 && inBuffer < bufferLength) {
                int n = (int) Math.min(count, bufferLength - inBuffer);
                buffer.get((int) inBuffer, bytes, offset, n);
                pos += n;
                offset += n;
                count -= n;
            } else if (count >= buffer.capacity()) {
                ByteBuffer target = ByteBuffer.wrap(bytes, offset, count);
                readFully(target, pos);
                pos += count;
                return;
            } else {
                fill(pos);
            }
        }
    }

    @Override
    public long position() {
        return pos;
    }

    @Override
    public void seek(long position) throws CorruptIndexException {
        if (position < 0 || position > length) throw new CorruptIndexException("seek to " + position + " is outside the file", this);
        pos = position;
    }

    @Override
    public long length() {
        return length;
    }

    private void fill(long at) throws IOException {
        if (at >= length) throw new CorruptIndexException("read past the end of the file", this);
        int count = (int) Math.min(buffer.capacity(), length - at);
        buffer.clear().limit(count);
        readFully(buffer, at);
        bufferStart = at;
        bufferLength = count;
    }

    private void readFully(ByteBuffer target, long at) throws IOException {
        long next = at;
        while (target.hasRemaining()) {
            int n = channel.read(target, next);
            if (n < 0) throw new CorruptIndexException("the file is shorter than expected", this);
            next += n;
        }
    }
}
