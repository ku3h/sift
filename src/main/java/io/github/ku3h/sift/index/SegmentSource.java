package io.github.ku3h.sift.index;

import java.io.IOException;

/**
 * What a new segment is written from: documents numbered from 0, and every term with its postings. The index in
 * memory is a source when it's flushed, and existing segments are sources when they're merged.
 */
interface SegmentSource {
    int maxDoc();

    int length(int doc, Field field);

    Document document(int doc) throws IOException;

    /** The source's terms in increasing order of their UTF-8 bytes. */
    TermCursor terms() throws IOException;

    interface TermCursor {
        /** Moves to the next term. False once there are no more. */
        boolean next() throws IOException;

        /** The current term in UTF-8. */
        byte[] term();

        /** The current term's postings in a field, deleted documents included, or null if the field lacks it. */
        Postings postings(Field field) throws IOException;
    }
}
