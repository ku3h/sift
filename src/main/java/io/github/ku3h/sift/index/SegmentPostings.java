package io.github.ku3h.sift.index;

import static io.github.ku3h.sift.index.PostingsWriter.SKIP_ENTRY_BYTES;
import static io.github.ku3h.sift.index.PostingsWriter.SKIP_INTERVAL;

import io.github.ku3h.sift.store.CorruptIndexException;
import io.github.ku3h.sift.store.FileIn;
import io.github.ku3h.sift.store.IndexFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;

/**
 * Reads one term's postings in one field from a segment, as written by {@link PostingsWriter}, skipping deleted
 * documents.
 *
 * <p>{@link #advance} looks in the skip table first: it gallops forward from the current block (1, 2, 4, 8 entries
 * ahead) until it passes the target, binary searches back, and jumps to the last block that ends before the target.
 * Short jumps stay cheap and long ones take a handful of reads.
 *
 * <p>Positions are read only when asked for. Until then the reader just counts how many it has passed, and skips
 * over them when a document's positions are wanted.
 *
 * <p>Nothing read is trusted: a document number that goes backwards or past the segment's end, a frequency the
 * writer would never write, or more positions than the file has left are damage, and throw
 * {@link CorruptIndexException} (wrapped, where the method can't throw it) before anything uses them.
 */
final class SegmentPostings implements Postings {
    private final IndexFile postingsFile;
    private final IndexFile positionsFile;
    private final DocBits deleted;
    private final int maxDoc;
    private final int docCount;
    private final long skipStart;
    private final int skipCount;
    private final long docsStart;
    private final long positionsStart;
    private final FileIn docs;
    private FileIn skipTable;
    private FileIn positions;

    private int doc = -1;
    private int freq;
    private int read; // documents read so far, deleted ones included
    private int base; // the last document read, which the next gap counts from
    private long positionsPointer; // where unread positions start
    private long pendingPositions; // positions between the pointer and the current document's
    private boolean positionsLoaded;
    private int[] positionBuffer = new int[8];

    /**
     * @param deleted the segment's deleted documents, or null if none are
     * @param maxDoc  how many documents the segment has, which every document number read must be below
     */
    SegmentPostings(IndexFile postingsFile, IndexFile positionsFile, TermMeta meta, DocBits deleted, int maxDoc) throws IOException {
        this.postingsFile = postingsFile;
        this.positionsFile = positionsFile;
        this.deleted = deleted;
        this.maxDoc = maxDoc;
        this.docCount = meta.docCount();
        this.skipStart = meta.postings();
        this.skipCount = (docCount - 1) / SKIP_INTERVAL;
        this.docsStart = skipStart + (long) skipCount * SKIP_ENTRY_BYTES;
        this.positionsStart = meta.positions();
        this.positionsPointer = positionsStart;
        // About three bytes a document, so a rare term doesn't read 8 KB to get a few bytes.
        this.docs = postingsFile.cursor(Math.clamp(docCount * 3L + 16, 64, IndexFile.BUFFER_SIZE));
        docs.seek(docsStart);
    }

    @Override
    public int doc() {
        return doc;
    }

    @Override
    public int nextDoc() {
        try {
            while (read < docCount) {
                if (!positionsLoaded) pendingPositions += freq;
                int code = docs.readVInt();
                int gap = code >>> 1;
                // Only the first document can be 0 after the last; none can reach past the segment's end.
                if (gap == 0 && read > 0 || gap >= maxDoc - base) {
                    throw new CorruptIndexException("document " + ((long) base + gap) + " is out of order or past " + maxDoc, docs);
                }
                freq = (code & 1) != 0 ? 1 : docs.readVInt();
                if (freq < 2 && (code & 1) == 0) throw new CorruptIndexException("a frequency of " + freq + " written in full", docs);
                base += gap;
                read++;
                positionsLoaded = false;
                if (deleted == null || !deleted.get(base)) return doc = base;
            }
            return doc = NO_MORE_DOCS;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public int advance(int target) {
        if (doc >= target) return doc;
        try {
            int block = read / SKIP_INTERVAL; // the block holding the next document to read
            if (block < skipCount && skipDoc(block) < target) {
                // Every document up to entry `low` is before the target; find the last entry where that holds.
                int low = block;
                int high = block + 1;
                for (int step = 1; high < skipCount && skipDoc(high) < target; step <<= 1) {
                    low = high;
                    high = low + step;
                }
                high = Math.min(high, skipCount);
                while (high - low > 1) {
                    int mid = (low + high) >>> 1;
                    if (skipDoc(mid) < target) low = mid;
                    else high = mid;
                }
                jumpPast(low);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        int found = nextDoc();
        while (found < target) found = nextDoc();
        return found;
    }

    /** The last document of a block, from its skip entry. */
    private int skipDoc(int entry) throws IOException {
        if (skipTable == null) skipTable = postingsFile.cursor(SKIP_ENTRY_BYTES * 32);
        skipTable.seek(skipStart + (long) entry * SKIP_ENTRY_BYTES);
        return skipTable.readInt();
    }

    /** Moves to the start of the block after the one a skip entry ends. */
    private void jumpPast(int entry) throws IOException {
        int last = skipDoc(entry);
        if (last < base || last >= maxDoc) throw new CorruptIndexException("skip entry " + entry + " says document " + last, skipTable);
        base = last;
        long docsOffset = skipTable.readLong();
        long positionsOffset = skipTable.readLong();
        docs.seek(docsStart + docsOffset);
        read = (entry + 1) * SKIP_INTERVAL;
        positionsPointer = positionsStart + positionsOffset;
        pendingPositions = 0;
        freq = 0;
        positionsLoaded = false;
    }

    @Override
    public int freq() {
        return freq;
    }

    @Override
    public int position(int i) {
        Objects.checkIndex(i, freq);
        if (!positionsLoaded) {
            try {
                loadPositions();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return positionBuffer[i];
    }

    private void loadPositions() throws IOException {
        if (positions == null) positions = positionsFile.cursor();
        positions.seek(positionsPointer);
        for (long skip = pendingPositions; skip > 0; skip--) positions.readVInt();
        // Each position takes a byte at least: a count past what's left of the file is damage, not an array to make.
        if (freq > positions.length() - positions.position()) {
            throw new CorruptIndexException(freq + " positions, but the file has " + (positions.length() - positions.position()) + " bytes left", positions);
        }
        if (positionBuffer.length < freq) positionBuffer = new int[Math.max(freq, positionBuffer.length * 2)];
        int position = 0;
        for (int i = 0; i < freq; i++) {
            int gap = positions.readVInt();
            if (gap == 0 && i > 0 || gap > Integer.MAX_VALUE - position) throw new CorruptIndexException("positions out of order", positions);
            position += gap;
            positionBuffer[i] = position;
        }
        positionsPointer = positions.position();
        pendingPositions = 0;
        positionsLoaded = true;
    }

    @Override
    public long cost() {
        return docCount;
    }
}
