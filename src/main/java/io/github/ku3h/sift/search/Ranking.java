package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.Field;
import io.github.ku3h.sift.index.IndexReader;

/**
 * BM25F's math, tied to one index's numbers: how many documents it has and how long each field is on average.
 *
 * <p>A field's average length counts only the documents that have the field, as Lucene does. Otherwise pages
 * without a title would drag the average title down, and every real title would look long and score lower.
 */
final class Ranking {
    private final IndexReader index;
    private final Bm25 bm25;
    private final double[] averageLengths;

    Ranking(IndexReader index, Bm25 bm25) {
        this.index = index;
        this.bm25 = bm25;
        Field[] fields = Field.values();
        averageLengths = new double[fields.length];
        for (Field field : fields) {
            int docs = index.docsWithField(field);
            averageLengths[field.ordinal()] = docs == 0 ? 0 : (double) index.totalLength(field) / docs;
        }
    }

    double idf(String term) {
        return Bm25.idf(index.docCount(), index.docFreq(term));
    }

    /** One field's share of a term's combined count: how often it occurs there, weighted and adjusted for length. */
    double weightedFreq(int doc, Field field, int freq) {
        double average = averageLengths[field.ordinal()];
        if (average == 0) return 0; // no document has any terms in this field
        double b = bm25.b(field);
        double norm = (1 - b) + b * index.length(doc, field) / average;
        return bm25.weight(field) * freq / norm;
    }

    /**
     * The most a term this rare can score in any document: its score as the count grows without end, since
     * {@code freq * (k1 + 1) / (k1 + freq)} only ever approaches {@code k1 + 1}. A hair is added, so rounding can
     * never put a real score above it.
     */
    double maxScore(double idf) {
        return idf * (bm25.k1() + 1) * (1 + 1e-9);
    }

    /** A term's score in a document, from how rare it is and its combined count there. */
    double score(double idf, double freq) {
        if (freq == 0) return 0;
        double k1 = bm25.k1();
        return idf * freq * (k1 + 1) / (k1 + freq);
    }
}
