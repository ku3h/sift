package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.Field;

/**
 * The settings of BM25F, the formula that ranks results.
 *
 * <p>BM25 scores a page for each search term from three things: how rare the term is across all pages (rare terms
 * count for more), how often it occurs in the page (each repeat adds less than the one before, which {@code k1}
 * controls), and how long the page is against the average (a mention in a short page counts for more, which
 * {@code b} controls). BM25F is the version for pages with several fields: each field's count is weighted and
 * adjusted for that field's length on its own, and the counts are added up before repeats are evened out.
 *
 * @param k1          how fast repeats of a term stop adding to its score: 0 means only "is it there" counts
 * @param titleWeight how much a match in the title counts
 * @param bodyWeight  how much a match in the body counts
 * @param titleB      how much the title's length matters, from 0 (not at all) to 1 (fully)
 * @param bodyB       how much the body's length matters, from 0 to 1
 */
public record Bm25(double k1, double titleWeight, double bodyWeight, double titleB, double bodyB) {
    /** The usual starting values (k1 = 1.2, b = 0.75), with a title match counting double. Not tuned yet. */
    public static final Bm25 DEFAULT = new Bm25(1.2, 2, 1, 0.75, 0.75);

    public Bm25 {
        if (!(k1 >= 0)) throw new IllegalArgumentException("k1 must be 0 or more, not " + k1);
        if (!(titleWeight >= 0 && bodyWeight >= 0)) throw new IllegalArgumentException("field weights must be 0 or more");
        if (!(titleB >= 0 && titleB <= 1 && bodyB >= 0 && bodyB <= 1)) {
            throw new IllegalArgumentException("b must be between 0 and 1");
        }
    }

    public double weight(Field field) {
        return switch (field) {
            case TITLE -> titleWeight;
            case BODY -> bodyWeight;
        };
    }

    public double b(Field field) {
        return switch (field) {
            case TITLE -> titleB;
            case BODY -> bodyB;
        };
    }

    /**
     * How rare a term is: ln(1 + (N - df + 0.5) / (df + 0.5)), for N documents of which df hold the term. Even a
     * term in every document scores a little above 0, never below.
     */
    public static double idf(int docCount, int docFreq) {
        return Math.log(1 + (docCount - docFreq + 0.5) / (docFreq + 0.5));
    }
}
