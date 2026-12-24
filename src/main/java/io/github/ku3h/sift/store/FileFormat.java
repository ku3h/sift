package io.github.ku3h.sift.store;

import java.io.IOException;
import java.util.zip.CRC32C;

/**
 * The header and footer every Sift file has.
 *
 * <p>The header says what the file is: the magic number "SIFT", the kind of file, the format version and an id. A
 * segment's files all carry the segment's id, so a file can't be mistaken for one from another segment that happens
 * to have the same name. The footer is a second magic number and a CRC-32C checksum of everything before it. A
 * missing footer means the file was cut short; a wrong checksum means its bytes changed after it was written.
 */
public final class FileFormat {
    /** "SIFT" in ASCII. */
    public static final int MAGIC = 0x53494654;
    public static final int FOOTER_MAGIC = ~MAGIC;
    /** The footer magic and the checksum. */
    public static final int FOOTER_LENGTH = 8;
    /** The format this version of Sift writes, and the only one it reads. */
    public static final int VERSION = 1;

    private FileFormat() {
    }

    public static void writeHeader(DataOut out, String type, long id) throws IOException {
        out.writeInt(MAGIC);
        out.writeString(type);
        out.writeVInt(VERSION);
        out.writeLong(id);
    }

    /** Reads a header, checks it starts the expected kind of file, and returns the id written in it. */
    public static long readHeader(DataIn in, String type) throws IOException {
        if (in.length() < 4 || in.readInt() != MAGIC) throw new CorruptIndexException("not a Sift file", in);
        String found = in.readString();
        if (!found.equals(type)) throw new CorruptIndexException("expected a " + type + " file, not " + found, in);
        int version = in.readVInt();
        if (version != VERSION) {
            throw new CorruptIndexException("format version " + version + ", but this Sift reads version " + VERSION, in);
        }
        return in.readLong();
    }

    /**
     * Checks that the file ends with a footer, reading only its last 8 bytes, and returns where the file's content
     * ends and the footer begins.
     */
    public static long checkFooter(IndexFile file) throws IOException {
        if (file.length() < FOOTER_LENGTH) throw new CorruptIndexException("too short to be a Sift file", file);
        long footer = file.length() - FOOTER_LENGTH;
        FileIn in = file.cursor(FOOTER_LENGTH);
        in.seek(footer);
        if (in.readInt() != FOOTER_MAGIC) throw new CorruptIndexException("no footer: the file was cut short", file);
        return footer;
    }

    /** Reads the whole file and checks it against its checksum. */
    public static void verifyChecksum(IndexFile file) throws IOException {
        long covered = checkFooter(file) + 4; // everything before the checksum itself
        CRC32C crc = new CRC32C();
        byte[] chunk = new byte[64 * 1024];
        for (long at = 0; at < covered; ) {
            int n = (int) Math.min(chunk.length, covered - at);
            file.read(at, chunk, 0, n);
            crc.update(chunk, 0, n);
            at += n;
        }
        FileIn in = file.cursor(4);
        in.seek(covered);
        if (in.readInt() != (int) crc.getValue()) {
            throw new CorruptIndexException("checksum doesn't match: the file changed after it was written", file);
        }
    }
}
