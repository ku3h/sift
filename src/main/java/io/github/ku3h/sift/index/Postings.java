package io.github.ku3h.sift.index;

/**
 * Walks the documents where a term occurs in one field, in increasing document order, with how often and where it
 * occurs in each.
 */
public interface Postings extends DocIterator {
    /** How many times the term occurs in the current document. */
    int freq();

    /** The position of the term's i-th occurrence in the current document (0 &lt;= i &lt; freq()), in increasing order. */
    int position(int i);
}
