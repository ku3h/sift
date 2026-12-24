package io.github.ku3h.sift.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Writes a {@link SortedTable}: keys in increasing order, each with a value.
 *
 * <p>Keys go in blocks of {@value SortedTable#BLOCK_SIZE}. Inside a block each key is written as how many bytes it
 * shares with the key before it plus the bytes that differ (front coding), so "search", "searched" and "searching"
 * cost 6, 2 and 3 bytes. Every block starts with a whole key. After the last block comes an index of each block's
 * first key and where the block starts, which a reader keeps in memory.
 */
public final class SortedTableWriter {
    private final DataOut out;
    private final List<byte[]> firstKeys = new ArrayList<>();
    private final List<Long> blockStarts = new ArrayList<>();
    private byte[] previous;
    private long count;
    private boolean finished;

    /** Writes the table from the output's current position on. */
    public SortedTableWriter(DataOut out) {
        this.out = out;
    }

    public void add(byte[] key, byte[] value) throws IOException {
        add(key, value, 0, value.length);
    }

    /** Adds a key, which must come after every key added before it in unsigned byte order. */
    public void add(byte[] key, byte[] value, int offset, int length) throws IOException {
        if (finished) throw new IllegalStateException("the table is finished");
        if (previous != null && Arrays.compareUnsigned(previous, key) >= 0) {
            throw new IllegalArgumentException("keys must be added in increasing order, each once");
        }
        int shared = 0;
        if (count % SortedTable.BLOCK_SIZE == 0) {
            firstKeys.add(key.clone());
            blockStarts.add(out.position());
        } else {
            shared = Arrays.mismatch(previous, key);
        }
        out.writeVInt(shared);
        out.writeVInt(key.length - shared);
        out.writeBytes(key, shared, key.length - shared);
        out.writeVInt(length);
        out.writeBytes(value, offset, length);
        previous = key.clone();
        count++;
    }

    /** How many keys have been added. */
    public long count() {
        return count;
    }

    /** Writes the block index and the table's last 16 bytes, which say where the index is. Call once, at the end. */
    public void finish() throws IOException {
        if (finished) throw new IllegalStateException("the table is finished");
        finished = true;
        long indexStart = out.position();
        out.writeVInt(firstKeys.size());
        for (int i = 0; i < firstKeys.size(); i++) {
            byte[] key = firstKeys.get(i);
            out.writeVInt(key.length);
            out.writeBytes(key);
            out.writeVLong(blockStarts.get(i));
        }
        out.writeLong(indexStart);
        out.writeLong(count);
    }
}
