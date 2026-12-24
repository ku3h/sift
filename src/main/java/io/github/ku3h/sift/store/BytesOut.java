package io.github.ku3h.sift.store;

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;

/** Writes into memory, growing as needed. Used to build a piece of a file before its size is known. */
public final class BytesOut extends DataOut {
    private static final int MAX_SIZE = Integer.MAX_VALUE - 8; // the most a Java array can safely hold

    private byte[] bytes;
    private int size;

    public BytesOut() {
        this(64);
    }

    public BytesOut(int capacity) {
        bytes = new byte[Math.max(1, capacity)];
    }

    @Override
    public void writeByte(int b) {
        if (size == bytes.length) grow(1);
        bytes[size++] = (byte) b;
    }

    @Override
    public void writeBytes(byte[] source, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, source.length);
        if (length > bytes.length - size) grow(length);
        System.arraycopy(source, offset, bytes, size, length);
        size += length;
    }

    @Override
    public long position() {
        return size;
    }

    /** How many bytes have been written. */
    public int size() {
        return size;
    }

    /** A copy of the bytes written so far. */
    public byte[] toByteArray() {
        return Arrays.copyOf(bytes, size);
    }

    /** Writes everything written so far to another output. */
    public void writeTo(DataOut out) throws IOException {
        out.writeBytes(bytes, 0, size);
    }

    /** Empties the buffer, keeping its memory for reuse. */
    public void reset() {
        size = 0;
    }

    private void grow(int more) {
        if (more > MAX_SIZE - size) throw new IllegalStateException("over 2 GB in one buffer");
        int wanted = (int) Math.min(MAX_SIZE, Math.max((long) size + more, 2L * bytes.length));
        bytes = Arrays.copyOf(bytes, wanted);
    }
}
