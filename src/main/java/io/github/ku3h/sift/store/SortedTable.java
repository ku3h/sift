package io.github.ku3h.sift.store;

import java.io.IOException;
import java.util.Arrays;

/**
 * Keys in increasing order, each with a value, read from a file written by a {@link SortedTableWriter}. Keys are
 * compared as unsigned bytes, which for UTF-8 text is the same as comparing code points.
 *
 * <p>Each block's first key stays in memory. Looking a key up is a binary search over those, then one read of the
 * block that could hold it and a scan of at most {@value #BLOCK_SIZE} keys.
 *
 * <p>The table must end where the file's footer begins. Safe to use from several threads at once.
 */
public final class SortedTable {
    /** Keys in a block. */
    public static final int BLOCK_SIZE = 64;
    private static final int TRAILER_LENGTH = 16;

    private final IndexFile file;
    private final byte[][] firstKeys;
    private final long[] blockStarts;
    private final long indexStart; // also where the last block ends
    private final long size;

    private SortedTable(IndexFile file, byte[][] firstKeys, long[] blockStarts, long indexStart, long size) {
        this.file = file;
        this.firstKeys = firstKeys;
        this.blockStarts = blockStarts;
        this.indexStart = indexStart;
        this.size = size;
    }

    /** Reads the table's block index. The file stays open; whoever opened it closes it. */
    public static SortedTable open(IndexFile file) throws IOException {
        long end = FileFormat.checkFooter(file);
        if (end < TRAILER_LENGTH) throw new CorruptIndexException("too short to hold a table", file);
        FileIn in = file.cursor();
        in.seek(end - TRAILER_LENGTH);
        long indexStart = in.readLong();
        long size = in.readLong();
        if (indexStart < 0 || indexStart > end - TRAILER_LENGTH || size < 0) {
            throw new CorruptIndexException("the table's index is out of place", file);
        }
        in.seek(indexStart);
        int blocks = in.readVInt();
        // Each block takes at least two bytes of the index, so a count that couldn't fit is caught before allocating.
        if (blocks != (size + BLOCK_SIZE - 1) / BLOCK_SIZE || blocks > end - indexStart) {
            throw new CorruptIndexException("wrong number of blocks", file);
        }
        byte[][] firstKeys = new byte[blocks][];
        long[] blockStarts = new long[blocks];
        for (int i = 0; i < blocks; i++) {
            int length = in.readVInt();
            if (length > in.length() - in.position()) throw new CorruptIndexException("key runs past the end", file);
            firstKeys[i] = new byte[length];
            in.readBytes(firstKeys[i], 0, length);
            blockStarts[i] = in.readVLong();
            boolean inOrder = i == 0 || blockStarts[i] > blockStarts[i - 1] && Arrays.compareUnsigned(firstKeys[i - 1], firstKeys[i]) < 0;
            if (!inOrder || blockStarts[i] >= indexStart) throw new CorruptIndexException("block " + i + " is out of place", file);
        }
        if (in.position() != end - TRAILER_LENGTH) throw new CorruptIndexException("the table's index has extra bytes", file);
        return new SortedTable(file, firstKeys, blockStarts, indexStart, size);
    }

    /** How many keys the table holds. */
    public long size() {
        return size;
    }

    /** The value stored with a key, or null if the table doesn't have the key. */
    public BytesIn get(byte[] key) throws IOException {
        int block = blockFor(key);
        if (block < 0) return null;
        long start = blockStarts[block];
        long end = block + 1 < blockStarts.length ? blockStarts[block + 1] : indexStart;
        if (end - start > Integer.MAX_VALUE) throw new CorruptIndexException("block " + block + " is too big", file);
        byte[] bytes = file.read(start, (int) (end - start));
        BytesIn in = new BytesIn(file.name(), bytes);
        byte[] current = new byte[0];
        while (in.position() < in.length()) {
            current = readKey(in, current);
            int valueLength = in.readVInt();
            int order = Arrays.compareUnsigned(current, key);
            if (order == 0) {
                if (valueLength > in.length() - in.position()) throw new CorruptIndexException("value runs past the end", file);
                return new BytesIn(file.name(), bytes, (int) in.position(), valueLength);
            }
            if (order > 0) return null;
            in.skipBytes(valueLength);
        }
        return null;
    }

    /** A cursor that walks every key and value in order. */
    public Cursor cursor() throws IOException {
        return new Cursor();
    }

    /** The last block whose first key is at or before the key, or -1 if the key comes before every block. */
    private int blockFor(byte[] key) {
        int low = 0;
        int high = firstKeys.length - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (Arrays.compareUnsigned(firstKeys[mid], key) <= 0) low = mid + 1;
            else high = mid - 1;
        }
        return high;
    }

    /** Reads the next key, built from the bytes it shares with the previous one plus its own. */
    private static byte[] readKey(DataIn in, byte[] previous) throws IOException {
        int shared = in.readVInt();
        int suffix = in.readVInt();
        if (shared > previous.length || suffix > in.length() - in.position()) {
            throw new CorruptIndexException("key doesn't fit", in);
        }
        byte[] key = new byte[shared + suffix];
        System.arraycopy(previous, 0, key, 0, shared);
        in.readBytes(key, shared, suffix);
        return key;
    }

    /** Walks the table from its first key to its last. Meant for one thread at a time. */
    public final class Cursor {
        private final FileIn in = file.cursor();
        private long remaining = size;
        private byte[] key = new byte[0];
        private byte[] value;

        private Cursor() throws IOException {
            if (size > 0) in.seek(blockStarts[0]);
        }

        /** Moves to the next key. False once every key has been seen. */
        public boolean next() throws IOException {
            if (remaining == 0) return false;
            key = readKey(in, key);
            int length = in.readVInt();
            if (length > in.length() - in.position()) throw new CorruptIndexException("value runs past the end", in);
            value = new byte[length];
            in.readBytes(value, 0, length);
            remaining--;
            return true;
        }

        /** The current key. Don't change the array. */
        public byte[] key() {
            return key;
        }

        /** The current key's value. */
        public BytesIn value() {
            return new BytesIn(file.name(), value);
        }
    }
}
