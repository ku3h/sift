package io.github.ku3h.sift.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Reads what a {@link DataOut} wrote. A reader moves forward through its bytes and can {@link #seek} anywhere in
 * them. Bytes that can't be what a Sift writer produced (a number that runs on too long, text longer than what's
 * left) throw {@link CorruptIndexException} rather than being trusted.
 */
public abstract class DataIn {
    private final String name;

    /** @param name what's being read, for error messages: usually a file name */
    protected DataIn(String name) {
        this.name = name;
    }

    public abstract byte readByte() throws IOException;

    /** Reads exactly {@code length} bytes into the array, starting at {@code offset}. */
    public abstract void readBytes(byte[] bytes, int offset, int length) throws IOException;

    /** Where the next byte will be read from. */
    public abstract long position();

    /** Moves to a position from 0 to {@link #length()}. */
    public abstract void seek(long position) throws IOException;

    /** How many bytes there are to read in all. */
    public abstract long length();

    /** Reads a number written by {@link DataOut#writeVInt}. */
    public final int readVInt() throws IOException {
        byte b = readByte();
        if (b >= 0) return b;
        int value = b & 0x7F;
        for (int shift = 7; shift <= 28; shift += 7) {
            b = readByte();
            value |= (b & 0x7F) << shift;
            if (b >= 0) {
                if (shift == 28 && b > 0x07) throw new CorruptIndexException("variable-length int is too big", this);
                return value;
            }
        }
        throw new CorruptIndexException("variable-length int runs past 5 bytes", this);
    }

    /** Reads a number written by {@link DataOut#writeVLong}. */
    public final long readVLong() throws IOException {
        long value = 0;
        for (int shift = 0; shift <= 56; shift += 7) {
            byte b = readByte();
            value |= (long) (b & 0x7F) << shift;
            if (b >= 0) return value;
        }
        throw new CorruptIndexException("variable-length long runs past 9 bytes", this);
    }

    /** Reads four bytes, highest first. */
    public final int readInt() throws IOException {
        return (readByte() & 0xFF) << 24 | (readByte() & 0xFF) << 16 | (readByte() & 0xFF) << 8 | readByte() & 0xFF;
    }

    /** Reads eight bytes, highest first. */
    public final long readLong() throws IOException {
        return (long) readInt() << 32 | readInt() & 0xFFFFFFFFL;
    }

    /** Reads text written by {@link DataOut#writeString}. */
    public final String readString() throws IOException {
        int length = readVInt();
        if (length > length() - position()) throw new CorruptIndexException("text runs past the end", this);
        byte[] utf8 = new byte[length];
        readBytes(utf8, 0, length);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    /** Moves forward past {@code count} bytes. */
    public final void skipBytes(long count) throws IOException {
        seek(position() + count);
    }

    @Override
    public final String toString() {
        return name;
    }
}
