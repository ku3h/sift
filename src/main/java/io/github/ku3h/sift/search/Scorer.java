package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.DocIterator;

/** Walks the documents that match a query, in order, and scores each one. */
interface Scorer extends DocIterator {
    /** The score of the current document. */
    double score();

    /** The most {@link #score()} can ever be, for any document. WAND skips documents that can't reach the top with it. */
    double maxScore();
}
