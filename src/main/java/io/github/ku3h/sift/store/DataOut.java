package io.github.ku3h.sift.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Writes numbers and text as bytes, in the forms every Sift file uses.
 *
 * <p>Whole numbers that are usually small are written as variable-length integers: 7 bits to a byte, lowest bits
 * first, with the top bit of each byte saying whether another byte follows. So 0 to 127 take one byte and 128 to
 * 16,383 take two. Fixed-size numbers are big-endian, and text is its length in UTF-8 bytes followed by the bytes.
 */
public abstract class DataOut {
    /** Writes the lowest 8 bits of the value. */
    public abstract void writeByte(int b) throws IOException;

    /** Writes {@code length} bytes of the array, starting at {@code offset}. */
    public abstract void writeBytes(byte[] bytes, int offset, int length) throws IOException;

    /** How many bytes have been written. */
    public abstract long position();

    public final void writeBytes(byte[] bytes) throws IOException {
        writeBytes(bytes, 0, bytes.length);
    }

    /** Writes a number from 0 up, in one to five bytes. */
    public final void writeVInt(int value) throws IOException {
        if (value < 0) throw new IllegalArgumentException("a variable-length int can't be negative: " + value);
        while ((value & ~0x7F) != 0) {
            writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        writeByte(value);
    }

    /** Writes a number from 0 up, in one to nine bytes. */
    public final void writeVLong(long value) throws IOException {
        if (value < 0) throw new IllegalArgumentException("a variable-length long can't be negative: " + value);
        while ((value & ~0x7FL) != 0) {
            writeByte((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        writeByte((int) value);
    }

    /** Writes four bytes, highest first. */
    public final void writeInt(int value) throws IOException {
        writeByte(value >>> 24);
        writeByte(value >>> 16);
        writeByte(value >>> 8);
        writeByte(value);
    }

    /** Writes eight bytes, highest first. */
    public final void writeLong(long value) throws IOException {
        writeInt((int) (value >>> 32));
        writeInt((int) value);
    }

    /** Writes text as its length in UTF-8 bytes, then the bytes. */
    public final void writeString(String text) throws IOException {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        writeVInt(utf8.length);
        writeBytes(utf8);
    }
}
