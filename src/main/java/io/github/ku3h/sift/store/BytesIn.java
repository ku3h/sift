package io.github.ku3h.sift.store;

import java.util.Objects;

/** Reads bytes that are already in memory, such as a block of a file read in one go. */
public final class BytesIn extends DataIn {
    private final byte[] bytes;
    private final int start;
    private final int end;
    private int pos;

    public BytesIn(String name, byte[] bytes) {
        this(name, bytes, 0, bytes.length);
    }

    public BytesIn(String name, byte[] bytes, int offset, int length) {
        super(name);
        Objects.checkFromIndexSize(offset, length, bytes.length);
        this.bytes = bytes;
        this.start = offset;
        this.end = offset + length;
        this.pos = offset;
    }

    @Override
    public byte readByte() throws CorruptIndexException {
        if (pos == end) throw new CorruptIndexException("read past the end", this);
        return bytes[pos++];
    }

    @Override
    public void readBytes(byte[] target, int offset, int length) throws CorruptIndexException {
        Objects.checkFromIndexSize(offset, length, target.length);
        if (length > end - pos) throw new CorruptIndexException("read past the end", this);
        System.arraycopy(bytes, pos, target, offset, length);
        pos += length;
    }

    @Override
    public long position() {
        return pos - start;
    }

    @Override
    public void seek(long position) throws CorruptIndexException {
        if (position < 0 || position > end - start) throw new CorruptIndexException("seek to " + position + " is outside the data", this);
        pos = start + (int) position;
    }

    @Override
    public long length() {
        return end - start;
    }
}
