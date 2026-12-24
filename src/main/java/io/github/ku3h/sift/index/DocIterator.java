package io.github.ku3h.sift.index;

/**
 * Walks a set of documents in increasing order of document number.
 *
 * <p>An iterator starts before the first document, where {@link #doc()} is -1. It only moves forward, and once the
 * documents run out it stays at {@link #NO_MORE_DOCS}.
 */
public interface DocIterator {
    /** The document number after the last one: the iterator is finished. */
    int NO_MORE_DOCS = Integer.MAX_VALUE;

    /** The current document: -1 before the first move, {@link #NO_MORE_DOCS} after the last. */
    int doc();

    /** Moves to the next document and returns it. */
    int nextDoc();

    /** Moves to the first document at or after the target and returns it. If it's there or past it already, it stays put. */
    int advance(int target);

    /** About how many documents this walks in all, so a search can start from its rarest part. */
    long cost();
}
