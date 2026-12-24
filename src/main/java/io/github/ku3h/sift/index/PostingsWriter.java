package io.github.ku3h.sift.index;

import io.github.ku3h.sift.store.BytesOut;
import io.github.ku3h.sift.store.DataOut;
import java.io.IOException;

/**
 * Writes postings to a segment's postings and positions files, one term in one field at a time.
 *
 * <p>A term's entry in the postings file is a skip table followed by its documents. Each document is the gap from
 * the one before it, shifted left one bit, with the low bit set when the term occurs exactly once there (as it
 * does in most documents), and otherwise followed by how many times it occurs. So a nearby document with one
 * occurrence costs a single byte.
 *
 * <p>Every {@value #SKIP_INTERVAL} documents the skip table gets an entry: the last document so far, and where the
 * next document and its positions start. An AND query uses it to jump close to the document it wants instead of
 * reading every one before it. Entries are a fixed {@value #SKIP_ENTRY_BYTES} bytes so they can be binary searched
 * where they lie.
 *
 * <p>Positions go to their own file, since only phrase queries read them: each document's positions in order, each
 * one the gap from the one before.
 */
final class PostingsWriter {
    static final int SKIP_INTERVAL = 128;
    static final int SKIP_ENTRY_BYTES = 4 + 8 + 8;
    /** The highest document number a segment can hold, so a gap shifted left still fits in an int. */
    static final int MAX_DOC = (1 << 30) - 1;

    private final DataOut postings;
    private final DataOut positions;
    private final BytesOut docs = new BytesOut(256);
    private final BytesOut skips = new BytesOut(64);
    private long positionsStart;
    private int docCount;
    private int lastDoc;
    private int freq;
    private int positionCount;
    private int lastPosition;
    private boolean inTerm;

    PostingsWriter(DataOut postings, DataOut positions) {
        this.postings = postings;
        this.positions = positions;
    }

    void startTerm() {
        if (inTerm) throw new IllegalStateException("the last term wasn't finished");
        inTerm = true;
        docs.reset();
        skips.reset();
        positionsStart = positions.position();
        docCount = 0;
        freq = 0;
        positionCount = 0;
    }

    /** Starts a document. Documents come in increasing order, and each is followed by its {@code freq} positions. */
    void startDoc(int doc, int freq) throws IOException {
        if (!inTerm) throw new IllegalStateException("no term started");
        if (doc < 0 || doc > MAX_DOC || docCount > 0 && doc <= lastDoc) {
            throw new IllegalArgumentException("document " + doc + " out of order or out of range");
        }
        if (freq < 1) throw new IllegalArgumentException("a term occurs at least once in a document, not " + freq);
        checkPositions();
        if (docCount > 0 && docCount % SKIP_INTERVAL == 0) {
            skips.writeInt(lastDoc);
            skips.writeLong(docs.size());
            skips.writeLong(positions.position() - positionsStart);
        }
        int gap = docCount == 0 ? doc : doc - lastDoc;
        docs.writeVInt(gap << 1 | (freq == 1 ? 1 : 0));
        if (freq != 1) docs.writeVInt(freq);
        lastDoc = doc;
        docCount++;
        this.freq = freq;
        positionCount = 0;
        lastPosition = 0;
    }

    /** Adds the current document's next position. Positions come in increasing order. */
    void addPosition(int position) throws IOException {
        if (positionCount == freq) throw new IllegalStateException("more positions than the document's count");
        if (position < 0 || positionCount > 0 && position <= lastPosition) {
            throw new IllegalArgumentException("position " + position + " out of order");
        }
        positions.writeVInt(position - lastPosition);
        lastPosition = position;
        positionCount++;
    }

    /** Writes the term's entry and says where it is. A term needs at least one document. */
    TermMeta finishTerm() throws IOException {
        if (docCount == 0) throw new IllegalStateException("a term needs at least one document");
        checkPositions();
        long start = postings.position();
        skips.writeTo(postings);
        docs.writeTo(postings);
        inTerm = false;
        return new TermMeta(docCount, start, positionsStart);
    }

    private void checkPositions() {
        if (positionCount != freq) {
            throw new IllegalStateException("document " + lastDoc + " got " + positionCount + " of its " + freq + " positions");
        }
    }
}
