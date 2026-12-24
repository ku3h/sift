package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.DocIterator;

/** Walks the documents that match a query, in order, and scores each one. */
interface Scorer extends DocIterator {
    /** The score of the current document. */
    double score();
}
