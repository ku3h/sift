package io.github.ku3h.sift.index;

/**
 * What a search needs from an index. Document numbers run from 0 to {@code docCount() - 1}.
 *
 * <p>The index in memory is the first kind. Segments on disk will be the second, read the same way.
 */
public interface IndexReader {
    /** How many documents there are. */
    int docCount();

    /** How many terms a field holds across all documents, for the field's average length. */
    long totalLength(Field field);

    /** How many documents have at least one term in the field. */
    int docsWithField(Field field);

    /** How many terms one document's field holds. */
    int length(int doc, Field field);

    /** How many documents contain the term, in any field. */
    int docFreq(String term);

    /** A new cursor over the term's postings in a field, or null if no document has the term there. */
    Postings postings(Field field, String term);

    /** A stored document. */
    Document document(int doc);
}
