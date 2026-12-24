package io.github.ku3h.sift.index;

import io.github.ku3h.sift.store.BytesIn;
import io.github.ku3h.sift.store.CorruptIndexException;
import io.github.ku3h.sift.store.FileFormat;
import io.github.ku3h.sift.store.FileIn;
import io.github.ku3h.sift.store.IndexFile;
import java.io.IOException;
import java.util.Objects;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Reads documents written by a {@link StoredFieldsWriter}. Safe to use from several threads at once. */
final class StoredFields {
    private final IndexFile file;
    private final int docCount;
    private final int[] firstDocs;
    private final long[] starts;
    private final int[] rawSizes;
    private final int[] compressedSizes;

    private StoredFields(IndexFile file, int docCount, int[] firstDocs, long[] starts, int[] rawSizes, int[] compressedSizes) {
        this.file = file;
        this.docCount = docCount;
        this.firstDocs = firstDocs;
        this.starts = starts;
        this.rawSizes = rawSizes;
        this.compressedSizes = compressedSizes;
    }

    /** Reads the block index of a stored fields file whose header has already been checked. */
    static StoredFields open(IndexFile file) throws IOException {
        long end = FileFormat.checkFooter(file);
        FileIn in = file.cursor();
        in.seek(end - 8);
        long indexStart = in.readLong();
        if (indexStart < 0 || indexStart > end - 8) throw new CorruptIndexException("the index is out of place", file);
        in.seek(indexStart);
        int docCount = in.readVInt();
        int blocks = in.readVInt();
        if (blocks > docCount || blocks > end - indexStart) throw new CorruptIndexException("wrong number of blocks", file);
        int[] firstDocs = new int[blocks];
        long[] starts = new long[blocks];
        int[] rawSizes = new int[blocks];
        int[] compressedSizes = new int[blocks];
        for (int i = 0; i < blocks; i++) {
            firstDocs[i] = in.readVInt();
            starts[i] = in.readVLong();
            rawSizes[i] = in.readVInt();
            compressedSizes[i] = in.readVInt();
            boolean inOrder = i == 0 ? firstDocs[0] == 0 : firstDocs[i] > firstDocs[i - 1];
            // Deflate can't make data more than 1,032 times bigger: a raw size past that is damage, not an array to make.
            boolean inflatable = rawSizes[i] <= compressedSizes[i] * 1032L + 64;
            if (!inOrder || !inflatable || firstDocs[i] >= docCount || starts[i] + compressedSizes[i] > indexStart) {
                throw new CorruptIndexException("block " + i + " is out of place", file);
            }
        }
        if (in.position() != end - 8) throw new CorruptIndexException("the index has extra bytes", file);
        return new StoredFields(file, docCount, firstDocs, starts, rawSizes, compressedSizes);
    }

    int docCount() {
        return docCount;
    }

    Document document(int doc) throws IOException {
        Objects.checkIndex(doc, docCount);
        int block = blockOf(doc);
        byte[] raw = inflate(block);
        BytesIn in = new BytesIn(file.name(), raw);
        for (int skip = doc - firstDocs[block]; skip > 0; skip--) {
            for (int field = 0; field < 3; field++) in.skipBytes(in.readVInt());
        }
        return new Document(in.readString(), in.readString(), in.readString());
    }

    private int blockOf(int doc) {
        int low = 0;
        int high = firstDocs.length - 1;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (firstDocs[mid] <= doc) low = mid;
            else high = mid - 1;
        }
        return low;
    }

    private byte[] inflate(int block) throws IOException {
        byte[] compressed = file.read(starts[block], compressedSizes[block]);
        byte[] raw = new byte[rawSizes[block]];
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            int filled = 0;
            while (filled < raw.length) {
                int n = inflater.inflate(raw, filled, raw.length - filled);
                if (n == 0) throw new CorruptIndexException("block " + block + " inflates to too few bytes", file);
                filled += n;
            }
            return raw;
        } catch (DataFormatException e) {
            throw new CorruptIndexException("block " + block + " doesn't inflate: " + e.getMessage(), file);
        } finally {
            inflater.end();
        }
    }
}
