package io.github.ku3h.sift.index;

/**
 * Where one term's postings in one field are on disk.
 *
 * @param docCount  how many documents the term occurs in, in this field
 * @param postings  where its entry starts in the postings file
 * @param positions where its positions start in the positions file
 */
record TermMeta(int docCount, long postings, long positions) {
}
