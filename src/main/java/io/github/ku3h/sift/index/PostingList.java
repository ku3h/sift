package io.github.ku3h.sift.index;

import java.util.Objects;

/** One term's postings in one field, built up as documents are added in order. */
final class PostingList {
    private final IntArray docs = new IntArray(2);
    private final IntArray freqs = new IntArray(2);
    private final IntArray firstPositions = new IntArray(2); // where each document's positions start
    private final IntArray positions = new IntArray(2);

    /** Records one occurrence. Documents come in increasing order, and so do positions within a document. */
    void add(int doc, int position) {
        int last = docs.size() - 1;
        if (last >= 0 && docs.get(last) == doc) {
            freqs.set(last, freqs.get(last) + 1);
        } else {
            docs.add(doc);
            freqs.add(1);
            firstPositions.add(positions.size());
        }
        positions.add(position);
    }

    Postings cursor() {
        return new Cursor();
    }

    private final class Cursor implements Postings {
        private int index = -1;
        private int doc = -1;

        @Override
        public int doc() {
            return doc;
        }

        @Override
        public int nextDoc() {
            if (doc == NO_MORE_DOCS) return doc;
            index++;
            return doc = index < docs.size() ? docs.get(index) : NO_MORE_DOCS;
        }

        @Override
        public int advance(int target) {
            if (doc >= target) return doc;
            // Binary search for the first document at or after the target, past the current one.
            int low = index + 1;
            int high = docs.size();
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (docs.get(mid) < target) low = mid + 1;
                else high = mid;
            }
            index = low;
            return doc = index < docs.size() ? docs.get(index) : NO_MORE_DOCS;
        }

        @Override
        public int freq() {
            return freqs.get(index);
        }

        @Override
        public int position(int i) {
            return positions.get(firstPositions.get(index) + Objects.checkIndex(i, freq()));
        }

        @Override
        public long cost() {
            return docs.size();
        }
    }
}
