package io.github.ku3h.sift.index;

import io.github.ku3h.sift.store.BytesOut;
import io.github.ku3h.sift.store.DataOut;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;

/**
 * Writes documents' URLs, titles and text, compressed with DEFLATE in blocks of about
 * {@value #BLOCK_BYTES} bytes. Pages of text compress to around a third of their size, and a block is small
 * enough that fetching one document only inflates a few others with it.
 *
 * <p>After the blocks comes an index: the number of documents, then each block's first document, where it starts,
 * and its size before and after compression. The file's last 8 bytes say where the index starts.
 */
final class StoredFieldsWriter {
    static final int BLOCK_BYTES = 32 * 1024;

    private final DataOut out;
    private final BytesOut block = new BytesOut(BLOCK_BYTES + 1024);
    private final BytesOut compressed = new BytesOut(BLOCK_BYTES);
    private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    private final byte[] chunk = new byte[8 * 1024];
    private final List<long[]> blocks = new ArrayList<>(); // first document, start, raw size, compressed size
    private int docCount;
    private int blockStart;

    StoredFieldsWriter(DataOut out) {
        this.out = out;
    }

    void add(Document document) throws IOException {
        block.writeString(document.url());
        block.writeString(document.title());
        block.writeString(document.body());
        docCount++;
        if (block.size() >= BLOCK_BYTES) flushBlock();
    }

    /** Writes the last block and the index. Call once, at the end. */
    void finish() throws IOException {
        try {
            flushBlock();
            long indexStart = out.position();
            out.writeVInt(docCount);
            out.writeVInt(blocks.size());
            for (long[] entry : blocks) {
                out.writeVInt((int) entry[0]);
                out.writeVLong(entry[1]);
                out.writeVInt((int) entry[2]);
                out.writeVInt((int) entry[3]);
            }
            out.writeLong(indexStart);
        } finally {
            deflater.end();
        }
    }

    private void flushBlock() throws IOException {
        if (docCount == blockStart) return;
        byte[] raw = block.toByteArray();
        deflater.reset();
        deflater.setInput(raw);
        deflater.finish();
        compressed.reset();
        while (!deflater.finished()) {
            int n = deflater.deflate(chunk);
            compressed.writeBytes(chunk, 0, n);
        }
        blocks.add(new long[] {blockStart, out.position(), raw.length, compressed.size()});
        compressed.writeTo(out);
        block.reset();
        blockStart = docCount;
    }
}
